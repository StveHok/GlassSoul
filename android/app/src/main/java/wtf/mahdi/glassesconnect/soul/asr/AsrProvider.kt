package wtf.mahdi.glassesconnect.soul.asr

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import wtf.mahdi.glassesconnect.soul.SoulSettings
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Output of a speech-to-text transcription call.
 */
data class AsrResult(
    val text: String,
    val latencyMs: Long,
    val audioSeconds: Double,
)

/**
 * Pluggable ASR interface (cloud OpenAI-compatible today; clean slot for offline `sherpa-onnx` later).
 */
interface AsrProvider {
    fun transcribe(wavBytes: ByteArray, language: String = "zh"): AsrResult
}

/**
 * Parsed RIFF/WAVE PCM header metadata.
 */
data class WavInfo(
    val channels: Int,
    val sampleRate: Int,
    val bitsPerSample: Int,
    val dataOffset: Int,
    val dataLength: Int,
) {
    val bytesPerSecond: Double
        get() = sampleRate.toDouble() * channels.toDouble() * (bitsPerSample / 8.0)

    val durationSeconds: Double
        get() = if (bytesPerSecond > 0.0) dataLength.toDouble() / bytesPerSecond else 0.0
}

private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "::1")

private val LANGUAGE_ALIASES = mapOf(
    "chinese" to "zh",
    "mandarin" to "zh",
    "simplified chinese" to "zh",
    "traditional chinese" to "zh",
    "zh-cn" to "zh",
    "zh-tw" to "zh",
    "zh-hk" to "zh",
    "zh-hans" to "zh",
    "zh-hant" to "zh",
    "中文" to "zh",
    "汉语" to "zh",
    "普通话" to "zh",
    "简体中文" to "zh",
    "繁体中文" to "zh",
    "国语" to "zh",
    "cantonese" to "yue",
    "粤语" to "yue",
    "english" to "en",
    "英文" to "en",
    "英语" to "en",
    "japanese" to "ja",
    "日语" to "ja",
    "korean" to "ko",
    "韩语" to "ko",
    "german" to "de",
    "德语" to "de",
    "french" to "fr",
    "法语" to "fr",
    "spanish" to "es",
    "西班牙语" to "es",
)

private fun readLeU16(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readLeS16(bytes: ByteArray, offset: Int): Int {
    val unsigned = readLeU16(bytes, offset)
    return if (unsigned >= 0x8000) unsigned - 0x10000 else unsigned
}

private fun readLeI32(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private fun writeLe16(out: ByteArrayOutputStream, value: Int) {
    out.write(value and 0xFF)
    out.write((value ushr 8) and 0xFF)
}

private fun writeLe32(out: ByteArrayOutputStream, value: Int) {
    out.write(value and 0xFF)
    out.write((value ushr 8) and 0xFF)
    out.write((value ushr 16) and 0xFF)
    out.write((value ushr 24) and 0xFF)
}

private fun asciiAt(bytes: ByteArray, offset: Int, expected: String): Boolean {
    if (offset < 0 || offset + expected.length > bytes.size) return false
    for (i in expected.indices) {
        if (bytes[offset + i].toInt().toChar() != expected[i]) return false
    }
    return true
}

/**
 * Parses a standard PCM RIFF/WAVE header, safely skipping extra metadata chunks (`LIST`, `fact`, `JUNK`).
 */
fun parseWavHeader(wavBytes: ByteArray): WavInfo? {
    if (wavBytes.size < 44) return null
    if (!asciiAt(wavBytes, 0, "RIFF") || !asciiAt(wavBytes, 8, "WAVE")) return null

    var audioFormat = -1
    var channels = 0
    var sampleRate = 0
    var bitsPerSample = 0
    var dataOffset = -1
    var dataLength = 0

    var pos = 12
    while (pos + 8 <= wavBytes.size) {
        val chunkSize = readLeI32(wavBytes, pos + 4)
        if (chunkSize < 0) return null
        val chunkDataStart = pos + 8
        val available = (wavBytes.size - chunkDataStart).coerceAtLeast(0)

        when {
            asciiAt(wavBytes, pos, "fmt ") -> {
                if (chunkSize < 16 || available < 16) return null
                audioFormat = readLeU16(wavBytes, chunkDataStart)
                channels = readLeU16(wavBytes, chunkDataStart + 2)
                sampleRate = readLeI32(wavBytes, chunkDataStart + 4)
                bitsPerSample = readLeU16(wavBytes, chunkDataStart + 14)
            }
            asciiAt(wavBytes, pos, "data") -> {
                dataOffset = chunkDataStart
                dataLength = min(chunkSize, available)
                break
            }
        }

        val paddedSize = chunkSize.toLong() + (chunkSize.toLong() and 1L)
        val nextPosLong = chunkDataStart.toLong() + paddedSize
        if (nextPosLong <= pos.toLong() || nextPosLong > wavBytes.size.toLong()) break
        pos = nextPosLong.toInt()
    }

    if (audioFormat != 1 || channels <= 0 || sampleRate <= 0) return null
    if (bitsPerSample != 8 && bitsPerSample != 16 && bitsPerSample != 32) return null
    if (dataOffset < 0) return null

    return WavInfo(
        channels = channels,
        sampleRate = sampleRate,
        bitsPerSample = bitsPerSample,
        dataOffset = dataOffset,
        dataLength = dataLength,
    )
}

/**
 * Computes exact audio duration in seconds from WAV header, or estimates assuming 16kHz 16-bit mono PCM.
 */
fun estimateWavDurationSeconds(wavBytes: ByteArray): Double {
    if (wavBytes.isEmpty()) return 0.0
    val info = parseWavHeader(wavBytes)
    if (info != null) return info.durationSeconds
    val payloadBytes = (wavBytes.size - 44).coerceAtLeast(0)
    return payloadBytes.toDouble() / 32_000.0
}

/**
 * Encodes 16-bit signed mono PCM samples into a canonical 44-byte header RIFF/WAVE payload.
 */
fun encodePcm16MonoWav(samples: ShortArray, sampleRate: Int = 16_000): ByteArray {
    val dataSize = samples.size * 2
    val out = ByteArrayOutputStream(44 + dataSize)
    out.write("RIFF".toByteArray(Charsets.US_ASCII))
    writeLe32(out, 36 + dataSize)
    out.write("WAVE".toByteArray(Charsets.US_ASCII))
    out.write("fmt ".toByteArray(Charsets.US_ASCII))
    writeLe32(out, 16) // PCM fmt chunk size
    writeLe16(out, 1) // PCM format
    writeLe16(out, 1) // mono
    writeLe32(out, sampleRate)
    writeLe32(out, sampleRate * 2) // byte rate
    writeLe16(out, 2) // block align
    writeLe16(out, 16) // bits per sample
    out.write("data".toByteArray(Charsets.US_ASCII))
    writeLe32(out, dataSize)
    for (s in samples) {
        writeLe16(out, s.toInt())
    }
    return out.toByteArray()
}

/**
 * Peak-normalizes quiet glasses PCM WAV bytes (e.g. -45 dBFS mSBC mic recordings) before cloud ASR,
 * matching Python `normalize_quiet_wav_bytes` without amplifying dead silence or clipping loud speech.
 */
fun normalizeQuietWavBytes(
    wavBytes: ByteArray,
    targetPeak: Float = 0.65f,
    maxGain: Float = 30.0f,
    silenceFloor: Float = 0.0008f,
): ByteArray {
    val info = parseWavHeader(wavBytes) ?: return wavBytes
    val bytesPerSample = info.bitsPerSample / 8
    val frameBytes = bytesPerSample * info.channels
    if (frameBytes <= 0 || info.dataLength < frameBytes) return wavBytes

    val frameCount = info.dataLength / frameBytes
    val mono = FloatArray(frameCount)
    var peak = 0.0f

    var offset = info.dataOffset
    for (frameIdx in 0 until frameCount) {
        var acc = 0.0f
        for (ch in 0 until info.channels) {
            val sample = when (info.bitsPerSample) {
                16 -> readLeS16(wavBytes, offset) / 32768.0f
                8 -> ((wavBytes[offset].toInt() and 0xFF) - 128) / 128.0f
                32 -> readLeI32(wavBytes, offset) / 2147483648.0f
                else -> 0.0f
            }
            acc += sample
            offset += bytesPerSample
        }
        val m = acc / info.channels
        mono[frameIdx] = m
        val a = abs(m)
        if (a > peak) peak = a
    }

    if (peak < silenceFloor || peak >= targetPeak) {
        return wavBytes
    }

    val gain = min(targetPeak / peak, maxGain)
    val boosted = ShortArray(frameCount) { idx ->
        val scaled = (mono[idx] * gain).coerceIn(-1.0f, 1.0f)
        (scaled * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
    }
    return encodePcm16MonoWav(boosted, sampleRate = info.sampleRate)
}

/**
 * Normalizes user language hints (e.g., `"zh-CN"`, `"中文"`, `"auto"`) to ISO language codes.
 * Returns `null` for blank or `"auto"` so the ASR provider auto-detects language.
 */
fun normalizeAsrLanguage(raw: String?): String? {
    val cleaned = raw?.trim()?.lowercase().orEmpty()
    if (cleaned.isEmpty() || cleaned in setOf("auto", "自动", "自动检测")) return null
    LANGUAGE_ALIASES[cleaned]?.let { return it }
    val hyphen = cleaned.replace('_', '-')
    LANGUAGE_ALIASES[hyphen]?.let { return it }
    val base = hyphen.substringBefore('-')
    LANGUAGE_ALIASES[base]?.let { return it }
    if (base.length in 2..3 && base.all { it in 'a'..'z' }) return base
    return null
}

private fun resolveAsrEndpoint(baseUrl: String): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    if (trimmed.isEmpty()) {
        throw IllegalStateException("ASR base URL is not configured")
    }
    if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
        throw IllegalArgumentException("Invalid ASR base URL: must start with http:// or https://")
    }
    return if (trimmed.endsWith("/audio/transcriptions")) {
        trimmed
    } else {
        "$trimmed/audio/transcriptions"
    }
}

private fun isLoopbackEndpoint(url: String): Boolean = try {
    val host = URI(url).host?.trim()?.lowercase().orEmpty()
    host in LOCAL_HOSTS
} catch (_: Exception) {
    false
}

private fun scrubSecret(text: String, secret: String): String {
    if (text.isEmpty() || secret.isEmpty()) return text
    return text.replace(secret, "***")
}

/**
 * OpenAI-compatible cloud ASR client (`POST {asrBaseUrl}/audio/transcriptions`).
 * Works out-of-the-box with SiliconFlow (`FunAudioLLM/SenseVoiceSmall`), OpenAI Whisper, and Groq.
 */
class OpenAiCompatAsrProvider(
    private val client: OkHttpClient,
    private val settingsProvider: () -> SoulSettings,
) : AsrProvider {

    override fun transcribe(wavBytes: ByteArray, language: String): AsrResult {
        if (wavBytes.isEmpty()) {
            return AsrResult(text = "", latencyMs = 0L, audioSeconds = 0.0)
        }

        val wavInfo = parseWavHeader(wavBytes)
        val audioSeconds = wavInfo?.durationSeconds ?: estimateWavDurationSeconds(wavBytes)
        if (wavInfo != null && audioSeconds < 0.01) {
            return AsrResult(text = "", latencyMs = 0L, audioSeconds = audioSeconds)
        }

        val settings = settingsProvider()
        val endpoint = resolveAsrEndpoint(settings.asrBaseUrl)
        val apiKey = SoulSettings.requestApiKey(settings.asrApiKey)
        val model = settings.asrModel.trim()

        if (model.isEmpty()) {
            throw IllegalStateException("ASR model is not configured")
        }
        if (apiKey.isEmpty() && !isLoopbackEndpoint(endpoint)) {
            throw IllegalStateException("ASR API key is not configured")
        }

        val normalizedWav = normalizeQuietWavBytes(wavBytes)
        val effectiveLanguage = normalizeAsrLanguage(language.ifBlank { settings.asrLanguage })

        val multipartBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "turn.wav",
                normalizedWav.toRequestBody("audio/wav".toMediaType()),
            )
            .addFormDataPart("model", model)

        if (effectiveLanguage != null) {
            multipartBuilder.addFormDataPart("language", effectiveLanguage)
        }

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(multipartBuilder.build())
            .header("Accept", "application/json")
        if (apiKey.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        val t0 = System.nanoTime()
        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    throw IOException(
                        "ASR authentication failed (HTTP ${resp.code}); verify ASR API key and model '$model'.",
                    )
                }
                if (resp.code == 429) {
                    throw IOException("ASR rate/quota limit reached (HTTP 429) for model '$model'.")
                }
                if (!resp.isSuccessful) {
                    val snippet = scrubSecret(rawBody.take(240).trim(), apiKey)
                    throw IOException(
                        "ASR HTTP ${resp.code} ($model): ${snippet.ifEmpty { "unknown error" }}",
                    )
                }

                val text = extractTranscribedText(rawBody)
                val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                return AsrResult(
                    text = text,
                    latencyMs = latencyMs,
                    audioSeconds = audioSeconds,
                )
            }
        } catch (e: IOException) {
            val safeMsg = scrubSecret(e.message.orEmpty(), apiKey)
            if (safeMsg != e.message) {
                throw IOException(safeMsg)
            }
            throw e
        }
    }

    private fun extractTranscribedText(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("{")) {
            val json = JSONObject(trimmed)
            if (!json.has("text") || json.isNull("text")) "" else json.optString("text", "").trim()
        } else {
            trimmed
        }
    }
}
