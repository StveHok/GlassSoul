package wtf.mahdi.glassesconnect.soul.tts

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.llm.cleanTextForVoice
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Telemetry summary returned by [StreamingPcmTtsProvider.synthesizePcmStream].
 */
data class TtsStreamSummary(
    val provider: String,
    val sampleRateHz: Int,
    val totalBytes: Long,
    val chunkCount: Int,
    val firstChunkLatencyMs: Long,
    val totalLatencyMs: Long,
    val cancelled: Boolean = false,
)

/**
 * True-streaming PCM16 TTS provider capable of emitting decoded raw PCM chunks directly to `PcmPlayer`
 * without waiting for the full sentence audio file to finish generating.
 */
interface StreamingPcmTtsProvider : TtsProvider {
    val pcmSampleRateHz: Int
    val supportsPcmStreaming: Boolean
        get() = true

    fun synthesizePcmStream(
        text: String,
        toneHint: String = "",
        onPcmChunk: (ByteArray) -> Unit,
        cancelSignal: AtomicBoolean,
    ): TtsStreamSummary

    /** Immediately cancels any active in-flight HTTP calls for instant barge-in interruption. */
    fun cancelActive() {}
}

/**
 * Stateful 16-bit PCM odd-byte carry aligner: if an incremental chunk has an odd number of bytes,
 * carries the trailing byte forward and prepends it to the next chunk so 16-bit sample frames never drift.
 */
internal class OddBytePcmAligner {
    private var carryByte: Byte? = null

    fun align(raw: ByteArray): ByteArray {
        if (raw.isEmpty()) return ByteArray(0)
        val combined = if (carryByte != null) {
            val c = carryByte!!
            carryByte = null
            ByteArray(raw.size + 1).also { out ->
                out[0] = c
                System.arraycopy(raw, 0, out, 1, raw.size)
            }
        } else {
            raw
        }

        if (combined.size == 1) {
            carryByte = combined[0]
            return ByteArray(0)
        }
        return if (combined.size % 2 != 0) {
            carryByte = combined[combined.lastIndex]
            combined.copyOf(combined.size - 1)
        } else {
            combined
        }
    }

    fun reset() {
        carryByte = null
    }
}

/**
 * Xiaomi MiMo-V2.5-TTS provider (`POST https://api.xiaomimimo.com/v1/chat/completions`).
 *
 * Uses official voices for both WAV clips and PCM16 streaming.
 * True SSE streaming (`stream = true`) reads `choices[0].delta.audio.data` incrementally with
 *   odd-byte PCM16 alignment, instant OkHttp `Call.cancel()` on cancellation, and API key scrubbing.
 */
class MimoTtsProvider(
    private val client: OkHttpClient,
    private val apiKey: String,
    private val voice: String = SoulSettings.DEFAULT_MIMO_VOICE,
    private val rate: String = "",
    private val emotionDrivesTts: Boolean = true,
    override val supportsPcmStreaming: Boolean = true,
    private val endpoint: String = DEFAULT_ENDPOINT,
) : StreamingPcmTtsProvider {
    override val name: String = "mimo"
    override val pcmSampleRateHz: Int = SAMPLE_RATE_HZ

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val activeCalls = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())

    internal fun buildUserPrompt(toneHint: String): String {
        val parts = LinkedHashSet<String>()
        rate.trim().takeIf { RATE.matches(it) }?.let { parts.add("语速调整为 $it") }
        if (emotionDrivesTts) {
            toneHint.trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        }
        return if (parts.isEmpty()) {
            DEFAULT_PRESET_STYLE_PROMPT
        } else {
            parts.joinToString("；")
        }
    }

    internal fun buildRequestPayload(
        spokenText: String,
        toneHint: String,
        audioFormat: String,
    ): JSONObject {
        val audioObj = JSONObject().put("format", audioFormat)
        audioObj.put("voice", SoulSettings.normalizeMimoVoice(voice))

        val messages = JSONArray()
            .put(JSONObject().put("role", "user").put("content", buildUserPrompt(toneHint)))
            .put(JSONObject().put("role", "assistant").put("content", spokenText))

        return JSONObject()
            .put("model", MODEL_PRESET)
            .put("stream", audioFormat == FORMAT_PCM16)
            .put("audio", audioObj)
            .put("messages", messages)
    }

    override fun synthesizePcmStream(
        text: String,
        toneHint: String,
        onPcmChunk: (ByteArray) -> Unit,
        cancelSignal: AtomicBoolean,
    ): TtsStreamSummary {
        val key = validateConfig()
        val t0 = System.nanoTime()
        if (cancelSignal.get()) {
            return TtsStreamSummary(
                provider = name,
                sampleRateHz = pcmSampleRateHz,
                totalBytes = 0L,
                chunkCount = 0,
                firstChunkLatencyMs = -1L,
                totalLatencyMs = 0L,
                cancelled = true,
            )
        }

        val spoken = cleanTextForVoice(text).ifEmpty { "好的。" }
        val payload = buildRequestPayload(spoken, toneHint, FORMAT_PCM16)
        val req = buildHttpRequest(payload, key)
        val call = client.newCall(req)
        activeCalls.add(call)

        val aligner = OddBytePcmAligner()
        var totalBytes = 0L
        var chunkCount = 0
        var firstChunkMs = -1L
        var cancelled = false

        try {
            if (cancelSignal.get()) {
                call.cancel()
                cancelled = true
            } else {
                call.execute().use { resp ->
                    validateHttpResponse(resp, key)
                    val source = resp.body?.source() ?: throw IOException("MiMo TTS returned empty response body")
                    while (true) {
                        if (cancelSignal.get()) {
                            call.cancel()
                            cancelled = true
                            break
                        }
                        val line = source.readUtf8Line() ?: break
                        if (cancelSignal.get()) {
                            call.cancel()
                            cancelled = true
                            break
                        }
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith(":")) continue
                        if (!trimmed.startsWith("data:")) continue
                        val data = trimmed.removePrefix("data:").trim()
                        if (data.isEmpty()) continue
                        if (data == "[DONE]") break

                        val rawBytes = extractAudioBytes(data, key) ?: continue
                        val aligned = aligner.align(rawBytes)
                        if (aligned.isEmpty()) continue

                        if (firstChunkMs < 0L) {
                            firstChunkMs = elapsedMs(t0)
                        }
                        totalBytes += aligned.size
                        chunkCount++
                        onPcmChunk(aligned)

                        if (cancelSignal.get()) {
                            call.cancel()
                            cancelled = true
                            break
                        }
                    }
                }
            }
        } catch (e: IOException) {
            if (cancelSignal.get() || call.isCanceled()) {
                cancelled = true
            } else {
                val safe = scrubSecret(e.message.orEmpty(), key)
                if (safe != e.message) throw IOException(safe)
                throw e
            }
        } finally {
            activeCalls.remove(call)
            aligner.reset()
        }

        if (!cancelled && totalBytes == 0L) {
            throw IOException("MiMo TTS returned empty PCM16 audio stream")
        }

        return TtsStreamSummary(
            provider = name,
            sampleRateHz = pcmSampleRateHz,
            totalBytes = totalBytes,
            chunkCount = chunkCount,
            firstChunkLatencyMs = firstChunkMs,
            totalLatencyMs = elapsedMs(t0),
            cancelled = cancelled,
        )
    }

    override fun synthesize(text: String, toneHint: String): TtsAudio {
        val key = validateConfig()
        val t0 = System.nanoTime()
        val spoken = cleanTextForVoice(text).ifEmpty { "好的。" }
        // MP3 SSE events may be standalone encoded files with their own delay/padding.
        val payload = buildRequestPayload(spoken, toneHint, FORMAT_WAV)
        val call = client.newCall(buildHttpRequest(payload, key))
        activeCalls.add(call)
        try {
            call.execute().use { resp ->
                validateHttpResponse(resp, key)
                val json = resp.body?.string() ?: throw IOException("MiMo 未返回合成结果")
                val bytes = extractAudioBytes(json, key)
                    ?: throw IOException("MiMo 未返回音频")
                if (bytes.size <= 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                    String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") {
                    throw IOException("MiMo 返回的 WAV 音频无效")
                }
                return TtsAudio(bytes = bytes, mimeType = "audio/wav", latencyMs = elapsedMs(t0), provider = name)
            }
        } finally {
            activeCalls.remove(call)
        }
    }

    override fun cancelActive() {
        for (call in activeCalls) {
            runCatching { call.cancel() }
        }
    }

    override fun close() {
        cancelActive()
    }

    private fun validateConfig(): String {
        val key = SoulSettings.requestApiKey(apiKey)
        if (key.isEmpty()) throw IllegalStateException("MiMo API key is not configured")
        return key
    }

    private fun buildHttpRequest(payload: JSONObject, key: String): Request =
        Request.Builder()
            .url(endpoint.trim().ifEmpty { DEFAULT_ENDPOINT })
            .post(payload.toString().toRequestBody(jsonMediaType))
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .header("Accept", if (payload.optBoolean("stream")) "text/event-stream" else "application/json")
            .build()

    private fun validateHttpResponse(resp: okhttp3.Response, key: String) {
        if (resp.code == 401 || resp.code == 403) {
            throw IOException("MiMo TTS authentication failed (HTTP ${resp.code}); verify MiMo API key.")
        }
        if (resp.code == 429) {
            throw IOException("MiMo TTS rate/quota limit reached (HTTP 429).")
        }
        if (!resp.isSuccessful) {
            val snippet = scrubSecret(resp.body?.string().orEmpty().take(240).trim(), key)
            throw IOException("MiMo TTS HTTP ${resp.code}: ${snippet.ifEmpty { "unknown error" }}")
        }
    }

    private fun extractAudioBytes(data: String, key: String): ByteArray? {
        val root = try {
            JSONObject(data)
        } catch (e: Exception) {
            throw IOException("MiMo 返回了无效的音频响应")
        }
        root.optJSONObject("error")?.let { errObj ->
            val msg = errObj.optString("message", "").ifBlank { errObj.toString() }
            throw IOException("MiMo TTS stream error: ${scrubSecret(msg.take(240), key)}")
        }
        val choices = root.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        val first = choices.optJSONObject(0) ?: return null
        val deltaAudio = first.optJSONObject("delta")?.optJSONObject("audio")
            ?: first.optJSONObject("message")?.optJSONObject("audio")
            ?: return null
        if (deltaAudio.isNull("data")) return null
        val b64 = deltaAudio.optString("data", "").trim()
        if (b64.isEmpty()) return null
        val decoded = b64.decodeBase64()?.toByteArray()
            ?: throw IOException("MiMo TTS returned invalid Base64 audio payload")
        return decoded
    }

    private fun elapsedMs(startNano: Long): Long = ((System.nanoTime() - startNano) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.xiaomimimo.com/v1/chat/completions"
        const val MODEL_PRESET = "mimo-v2.5-tts"
        const val FORMAT_PCM16 = "pcm16"
        const val FORMAT_WAV = "wav"
        const val SAMPLE_RATE_HZ = 24_000
        private val RATE = Regex("""[+-]?[0-9]{1,3}%""")
        private const val DEFAULT_PRESET_STYLE_PROMPT = "请用自然清晰的口语朗读。"
    }
}
