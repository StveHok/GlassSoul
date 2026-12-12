package wtf.mahdi.glassesconnect.soul.tts

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import wtf.mahdi.glassesconnect.soul.CustomTtsFormat
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.SoulTtsProvider
import wtf.mahdi.glassesconnect.soul.llm.cleanTextForVoice
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Synthesized speech audio clip ready for `AudioClipPlayer.enqueue()`.
 */
data class TtsAudio(
    val bytes: ByteArray,
    val mimeType: String,
    val latencyMs: Long,
    val provider: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TtsAudio) return false
        return bytes.contentEquals(other.bytes) &&
            mimeType == other.mimeType &&
            latencyMs == other.latencyMs &&
            provider == other.provider
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + latencyMs.hashCode()
        result = 31 * result + provider.hashCode()
        return result
    }
}

/**
 * Optional per-persona TTS override (e.g. binding 大肥鱼 to a specific BreezeBlue voice & vocal style).
 */
data class PersonaTtsOverride(
    val provider: SoulTtsProvider? = null,
    val voiceId: String = "",
    val rate: String = "",
    val instructions: String = "",
)

/**
 * Unified text-to-speech backend interface.
 */
interface TtsProvider {
    val name: String
    fun synthesize(text: String, toneHint: String = ""): TtsAudio
    fun close() {}
}

private val MIME_ALIASES = mapOf(
    "audio/mp3" to "audio/mpeg",
    "audio/x-mpeg" to "audio/mpeg",
    "audio/x-wav" to "audio/wav",
    "audio/wave" to "audio/wav",
    "audio/vnd.wave" to "audio/wav",
    "audio/x-flac" to "audio/flac",
)

internal fun scrubSecret(text: String, secret: String): String {
    if (text.isEmpty() || secret.isEmpty()) return text
    return text.replace(secret, "***")
}

private fun urlEncodeSegment(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

/**
 * Detects audio MIME type from HTTP Content-Type header or binary magic bytes.
 */
fun detectAudioMimeType(
    contentTypeHeader: String?,
    audioBytes: ByteArray,
    fallback: String = "audio/mpeg",
): String {
    val ct = contentTypeHeader.orEmpty().substringBefore(';').trim().lowercase()
    if (ct.startsWith("audio/")) {
        return MIME_ALIASES[ct] ?: ct
    }
    if (audioBytes.size >= 12 &&
        audioBytes[0] == 'R'.code.toByte() &&
        audioBytes[1] == 'I'.code.toByte() &&
        audioBytes[2] == 'F'.code.toByte() &&
        audioBytes[3] == 'F'.code.toByte() &&
        audioBytes[8] == 'W'.code.toByte() &&
        audioBytes[9] == 'A'.code.toByte() &&
        audioBytes[10] == 'V'.code.toByte() &&
        audioBytes[11] == 'E'.code.toByte()
    ) {
        return "audio/wav"
    }
    if (audioBytes.size >= 4 &&
        audioBytes[0] == 'O'.code.toByte() &&
        audioBytes[1] == 'g'.code.toByte() &&
        audioBytes[2] == 'g'.code.toByte() &&
        audioBytes[3] == 'S'.code.toByte()
    ) {
        return "audio/ogg"
    }
    if (audioBytes.size >= 4 &&
        audioBytes[0] == 'f'.code.toByte() &&
        audioBytes[1] == 'L'.code.toByte() &&
        audioBytes[2] == 'a'.code.toByte() &&
        audioBytes[3] == 'C'.code.toByte()
    ) {
        return "audio/flac"
    }
    if ((audioBytes.size >= 3 &&
            audioBytes[0] == 'I'.code.toByte() &&
            audioBytes[1] == 'D'.code.toByte() &&
            audioBytes[2] == '3'.code.toByte()) ||
        (audioBytes.size >= 2 &&
            (audioBytes[0].toInt() and 0xFF) == 0xFF &&
            (audioBytes[1].toInt() and 0xE0) == 0xE0)
    ) {
        return "audio/mpeg"
    }
    if (audioBytes.size >= 8 &&
        audioBytes[4] == 'f'.code.toByte() &&
        audioBytes[5] == 't'.code.toByte() &&
        audioBytes[6] == 'y'.code.toByte() &&
        audioBytes[7] == 'p'.code.toByte()
    ) {
        return "audio/mp4"
    }
    return fallback
}

/**
 * Merges base BreezeBlue instructions, persona-specific instructions, and live emotion `toneHint`.
 */
fun mergeBreezeBlueInstructions(
    baseInstructions: String,
    personaInstructions: String,
    toneHint: String,
    emotionDrivesTts: Boolean,
): String {
    val parts = LinkedHashSet<String>()
    baseInstructions.trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
    personaInstructions.trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
    if (emotionDrivesTts) {
        toneHint.trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
    }
    return parts.joinToString("；")
}

/**
 * 1. BreezeBlue Developer API TTS provider (`POST https://api.breeze.blue/v1/text-to-speech/{voiceId}?output_format=mp3`).
 */
class BreezeBlueTtsProvider(
    private val client: OkHttpClient,
    private val apiKey: String,
    private val voiceId: String = SoulSettings.DEFAULT_BREEZEBLUE_VOICE_ID,
    private val modelId: String = SoulSettings.DEFAULT_BREEZEBLUE_MODEL_ID,
    private val languageCode: String = SoulSettings.DEFAULT_BREEZEBLUE_LANGUAGE,
    private val baseInstructions: String = "",
    private val personaInstructions: String = "",
    private val emotionDrivesTts: Boolean = true,
    private val outputFormat: String = "mp3",
    private val baseUrl: String = DEFAULT_BASE_URL,
) : TtsProvider {
    override val name: String = "breezeblue"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    val endpoint: String
        get() {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val encodedVoice = urlEncodeSegment(voiceId.trim())
            val encodedFmt = urlEncodeSegment(outputFormat.trim().lowercase().ifEmpty { "mp3" })
            return "$cleanBase/$encodedVoice?output_format=$encodedFmt"
        }

    override fun synthesize(text: String, toneHint: String): TtsAudio {
        val key = SoulSettings.requestApiKey(apiKey)
        val voice = voiceId.trim()
        if (key.isEmpty()) throw IllegalStateException("BreezeBlue API key is not configured")
        if (voice.isEmpty()) throw IllegalStateException("BreezeBlue voiceId is not configured")

        val t0 = System.nanoTime()
        val spoken = cleanTextForVoice(text).ifEmpty { "好的。" }
        val mergedInstructions = mergeBreezeBlueInstructions(
            baseInstructions = baseInstructions,
            personaInstructions = personaInstructions,
            toneHint = toneHint,
            emotionDrivesTts = emotionDrivesTts,
        )

        val body = JSONObject()
            .put("text", spoken)
            .put("model_id", modelId.trim().ifEmpty { SoulSettings.DEFAULT_BREEZEBLUE_MODEL_ID })
            .put("language_code", languageCode.trim().ifEmpty { SoulSettings.DEFAULT_BREEZEBLUE_LANGUAGE })
        if (mergedInstructions.isNotEmpty()) {
            body.put("instructions", mergedInstructions)
        }

        val req = Request.Builder()
            .url(endpoint)
            .post(body.toString().toRequestBody(jsonMediaType))
            .header("xi-api-key", key)
            .header("Content-Type", "application/json")
            .build()

        try {
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    throw IOException("BreezeBlue TTS authentication failed (HTTP ${resp.code}); verify BreezeBlue API key.")
                }
                if (resp.code == 429) {
                    throw IOException("BreezeBlue TTS rate/quota limit reached (HTTP 429).")
                }
                if (!resp.isSuccessful) {
                    val snippet = scrubSecret(resp.body?.string().orEmpty().take(240).trim(), key)
                    throw IOException("BreezeBlue TTS HTTP ${resp.code}: ${snippet.ifEmpty { "unknown error" }}")
                }

                val rawCt = resp.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                if (!rawCt.startsWith("audio/")) {
                    val snippet = scrubSecret(resp.body?.string().orEmpty().take(240).trim(), key)
                    throw IOException(
                        "BreezeBlue TTS returned non-audio content-type '${rawCt.ifEmpty { "missing" }}': " +
                            snippet.ifEmpty { "unexpected payload" },
                    )
                }

                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) throw IOException("BreezeBlue TTS returned empty audio payload")

                val mime = if (rawCt == "audio/mp3") "audio/mpeg" else rawCt
                val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                return TtsAudio(bytes = bytes, mimeType = mime, latencyMs = latencyMs, provider = name)
            }
        } catch (e: IOException) {
            val safe = scrubSecret(e.message.orEmpty(), key)
            if (safe != e.message) throw IOException(safe)
            throw e
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.breeze.blue/v1/text-to-speech"
    }
}

/**
 * 2. Generic Custom HTTP TTS provider (`OPENAI_SPEECH`, `GPTSOVITS`, `FISH_SPEECH`, `GENERIC_JSON`).
 */
class CustomHttpTtsProvider(
    private val client: OkHttpClient,
    private val url: String,
    private val format: CustomTtsFormat = CustomTtsFormat.OPENAI_SPEECH,
    private val apiKey: String = "",
    private val model: String = SoulSettings.DEFAULT_CUSTOM_TTS_MODEL,
    private val voice: String = SoulSettings.DEFAULT_CUSTOM_TTS_VOICE,
    private val refAudio: String = "",
    private val extraJson: String = "",
    private val language: String = "zh",
) : TtsProvider {
    override val name: String = "custom_http"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    internal fun resolveEndpoint(): String {
        val raw = url.trim()
        if (raw.isEmpty() || (!raw.startsWith("http://") && !raw.startsWith("https://"))) {
            throw IllegalArgumentException(
                "Custom HTTP TTS URL is not configured or invalid (must start with http:// or https://)",
            )
        }
        return if (format == CustomTtsFormat.OPENAI_SPEECH && raw.trimEnd('/').endsWith("/v1")) {
            "${raw.trimEnd('/')}/audio/speech"
        } else {
            raw
        }
    }

    internal fun buildPayload(spoken: String): JSONObject {
        val body = when (format) {
            CustomTtsFormat.OPENAI_SPEECH -> JSONObject()
                .put("model", model.trim().ifEmpty { SoulSettings.DEFAULT_CUSTOM_TTS_MODEL })
                .put("voice", voice.trim().ifEmpty { SoulSettings.DEFAULT_CUSTOM_TTS_VOICE })
                .put("input", spoken)
                .put("response_format", "mp3")

            CustomTtsFormat.GPTSOVITS -> JSONObject()
                .put("text", spoken)
                .put("text_lang", language.trim().ifEmpty { "zh" })
                .put("ref_audio_path", refAudio.trim())
                .put("prompt_text", "")
                .put("prompt_lang", language.trim().ifEmpty { "zh" })

            CustomTtsFormat.FISH_SPEECH -> JSONObject()
                .put("text", spoken)
                .put("format", "mp3")
                .apply {
                    val v = voice.trim()
                    if (v.isNotEmpty() && v != "default") put("reference_id", v)
                    val ref = refAudio.trim()
                    if (ref.isNotEmpty()) put("reference_audio", ref)
                }

            CustomTtsFormat.GENERIC_JSON -> JSONObject()
                .put("text", spoken)
                .apply {
                    voice.trim().takeIf { it.isNotEmpty() }?.let { put("voice", it) }
                    model.trim().takeIf { it.isNotEmpty() }?.let { put("model", it) }
                    refAudio.trim().takeIf { it.isNotEmpty() }?.let { put("ref_audio", it) }
                }
        }

        val extraTrim = extraJson.trim()
        if (extraTrim.isNotEmpty()) {
            val extraObj = try {
                JSONObject(extraTrim)
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid customTtsExtraJson: must be a valid JSON object", e)
            }
            val keys = extraObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                body.put(k, extraObj.get(k))
            }
        }
        return body
    }

    override fun synthesize(text: String, toneHint: String): TtsAudio {
        val endpoint = resolveEndpoint()
        val key = SoulSettings.requestApiKey(apiKey)
        val t0 = System.nanoTime()
        val spoken = cleanTextForVoice(text).ifEmpty { "好的。" }
        val payload = buildPayload(spoken)

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .header("Content-Type", "application/json")
        if (key.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $key")
        }

        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    throw IOException("Custom HTTP TTS authentication failed (HTTP ${resp.code}).")
                }
                if (!resp.isSuccessful) {
                    val snippet = scrubSecret(resp.body?.string().orEmpty().take(240).trim(), key)
                    throw IOException("Custom HTTP TTS HTTP ${resp.code} (${format.wireValue}): ${snippet.ifEmpty { "unknown error" }}")
                }

                val rawCt = resp.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                if (rawCt.startsWith("text/") || rawCt == "application/json") {
                    val snippet = scrubSecret(resp.body?.string().orEmpty().take(240).trim(), key)
                    throw IOException(
                        "Custom HTTP TTS returned non-audio content-type '$rawCt': ${snippet.ifEmpty { "unexpected payload" }}",
                    )
                }

                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) throw IOException("Custom HTTP TTS returned empty audio payload")

                val defaultMime = if (format == CustomTtsFormat.GPTSOVITS) "audio/wav" else "audio/mpeg"
                val mime = detectAudioMimeType(rawCt, bytes, fallback = defaultMime)
                val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                return TtsAudio(bytes = bytes, mimeType = mime, latencyMs = latencyMs, provider = name)
            }
        } catch (e: IOException) {
            val safe = scrubSecret(e.message.orEmpty(), key)
            if (safe != e.message) throw IOException(safe)
            throw e
        }
    }
}

/**
 * Prefers IPv4 ahead of IPv6 for dual-stack hosts so OkHttp 4.x (which lacks RFC 8305 Happy Eyeballs)
 * does not stall for the full connect timeout on blackholed carrier/Wi-Fi IPv6 routes to overseas CDNs
 * (such as Cloudflare / api.breeze.blue), while seamlessly preserving IPv6-only hosts.
 */
object Ipv4FirstDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        return sortIpv4First(Dns.SYSTEM.lookup(hostname))
    }

    internal fun sortIpv4First(addresses: List<InetAddress>): List<InetAddress> {
        if (addresses.size <= 1) return addresses
        val ipv4 = ArrayList<InetAddress>(addresses.size)
        val other = ArrayList<InetAddress>(addresses.size)
        for (addr in addresses) {
            if (addr is Inet4Address) ipv4.add(addr) else other.add(addr)
        }
        if (ipv4.isEmpty() || other.isEmpty()) return addresses
        ipv4.addAll(other)
        return ipv4
    }
}

/**
 * 4. Zero-config offline Android system TTS provider using `TextToSpeech.synthesizeToFile()` -> WAV bytes,
 * allowing output to flow through `AudioClipPlayer` (Bluetooth A2DP routing + audio ducking).
 */
class AndroidSystemTtsProvider(
    context: Context,
    private val languageTag: String = "zh-CN",
    private val speechRate: Float = 1.0f,
    private val initTimeoutMs: Long = 5_000L,
    private val synthTimeoutMs: Long = 15_000L,
) : TtsProvider {
    override val name: String = "android_tts"

    private val appContext = context.applicationContext
    private val initLock = Any()
    private val synthLock = Any()

    @Volatile
    private var closed = false
    private var engine: TextToSpeech? = null
    private val activeLatch = AtomicReference<CountDownLatch?>(null)

    /** Best-effort background warmup so the first spoken sentence does not wait for engine bind. */
    fun prewarm(): Boolean = runCatching {
        ensureEngine()
        true
    }.getOrDefault(false)

    private fun invalidateEngine() {
        synchronized(initLock) {
            engine?.let { tts ->
                runCatching { tts.stop() }
                runCatching { tts.shutdown() }
            }
            engine = null
        }
    }

    private fun initTtsInstance(enginePackage: String?): Pair<TextToSpeech?, Int> {
        val latch = CountDownLatch(1)
        val initStatus = AtomicReference(TextToSpeech.ERROR)
        val ttsRef = AtomicReference<TextToSpeech?>(null)
        val createErr = AtomicReference<Throwable?>(null)

        val createAction = Runnable {
            try {
                val listener = TextToSpeech.OnInitListener { status ->
                    initStatus.set(status)
                    latch.countDown()
                }
                val instance = if (enginePackage.isNullOrBlank()) {
                    TextToSpeech(appContext, listener)
                } else {
                    TextToSpeech(appContext, listener, enginePackage)
                }
                ttsRef.set(instance)
            } catch (t: Throwable) {
                createErr.set(t)
                latch.countDown()
            }
        }

        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val isOnNonMainThread = runCatching { Looper.myLooper() != mainLooper }.getOrDefault(false)
        if (mainLooper != null && isOnNonMainThread) {
            Handler(mainLooper).post(createAction)
        } else {
            createAction.run()
        }

        val finished = latch.await(initTimeoutMs, TimeUnit.MILLISECONDS)
        val tts = ttsRef.get()
        if (createErr.get() != null) {
            runCatching { tts?.shutdown() }
            return null to TextToSpeech.ERROR
        }
        if (!finished) {
            runCatching { tts?.shutdown() }
            return null to INIT_TIMEOUT_SENTINEL
        }
        val status = initStatus.get()
        if (status != TextToSpeech.SUCCESS || tts == null) {
            runCatching { tts?.shutdown() }
            return null to status
        }
        return tts to TextToSpeech.SUCCESS
    }

    private fun discoverInstalledTtsEngines(): List<String> = runCatching {
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        @Suppress("DEPRECATION")
        val services = appContext.packageManager.queryIntentServices(intent, 0)
        services.mapNotNull { it.serviceInfo?.packageName?.trim()?.takeIf { pkg -> pkg.isNotEmpty() } }
            .distinct()
    }.getOrDefault(emptyList())

    private fun ensureEngine(): TextToSpeech {
        synchronized(initLock) {
            if (closed) throw IllegalStateException("AndroidSystemTtsProvider is already closed")
            engine?.let { return it }

            var (tts, lastStatus) = initTtsInstance(null)
            val discovered = if (tts == null) discoverInstalledTtsEngines() else emptyList()
            if (tts == null && discovered.isNotEmpty()) {
                for (pkg in discovered) {
                    if (closed) break
                    val (candidate, status) = initTtsInstance(pkg)
                    lastStatus = status
                    if (candidate != null) {
                        tts = candidate
                        break
                    }
                }
            }

            if (tts == null) {
                if (lastStatus == INIT_TIMEOUT_SENTINEL) {
                    throw IOException("Android TextToSpeech initialization timed out after ${initTimeoutMs}ms")
                }
                val hint = if (discovered.isEmpty()) {
                    "未检测到系统 TTS 引擎，请在手机「系统设置 -> 语言与输入法/无障碍 -> 文字转语音」安装或启用语音引擎（如小爱语音/讯飞/MultiTTS）"
                } else {
                    "已尝试引擎=${discovered.joinToString(",")} 均初始化失败，请检查系统 TTS 语音包是否已下载"
                }
                throw IOException("Android TextToSpeech initialization failed (status=$lastStatus; $hint)")
            }

            val requested = Locale.forLanguageTag(languageTag.ifBlank { "zh-CN" })
            val candidates = listOf(requested, Locale.SIMPLIFIED_CHINESE, Locale.CHINESE, Locale.getDefault()).distinct()
            for (loc in candidates) {
                val res = runCatching { tts.setLanguage(loc) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
                if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                    break
                }
            }
            runCatching { tts.setSpeechRate(speechRate.coerceIn(0.5f, 2.0f)) }
            engine = tts
            return tts
        }
    }

    override fun synthesize(text: String, toneHint: String): TtsAudio {
        val spoken = cleanTextForVoice(text).ifEmpty { "好的。" }
        val t0 = System.nanoTime()

        synchronized(synthLock) {
            if (closed) throw IOException("AndroidSystemTtsProvider is closed")
            val tts = ensureEngine()
            val utteranceId = "gs_${UUID.randomUUID()}"
            val outFile = File(appContext.cacheDir, "$utteranceId.wav")
            val doneLatch = CountDownLatch(1)
            val errRef = AtomicReference<String?>(null)
            activeLatch.set(doneLatch)

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}

                override fun onDone(id: String?) {
                    if (id == utteranceId) doneLatch.countDown()
                }

                override fun onStop(id: String?, interrupted: Boolean) {
                    if (id == utteranceId) {
                        errRef.set("Android TTS synthesis stopped (interrupted=$interrupted)")
                        doneLatch.countDown()
                    }
                }

                @Deprecated("Deprecated in Android API 21")
                override fun onError(id: String?) {
                    if (id == utteranceId) {
                        errRef.set("Android TTS synthesis error")
                        doneLatch.countDown()
                    }
                }

                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId) {
                        errRef.set("Android TTS synthesis error (code=$errorCode)")
                        doneLatch.countDown()
                    }
                }
            })

            try {
                val params = Bundle()
                val queueStatus = tts.synthesizeToFile(spoken, params, outFile, utteranceId)
                if (queueStatus != TextToSpeech.SUCCESS) {
                    invalidateEngine()
                    throw IOException("Android TTS synthesizeToFile failed to start (status=$queueStatus)")
                }
                if (!doneLatch.await(synthTimeoutMs, TimeUnit.MILLISECONDS)) {
                    invalidateEngine()
                    throw IOException("Android TTS synthesis timed out after ${synthTimeoutMs}ms")
                }
                if (closed) {
                    throw IOException("Android TTS closed during synthesis")
                }
                errRef.get()?.let {
                    invalidateEngine()
                    throw IOException(it)
                }
                if (!outFile.exists() || outFile.length() == 0L) {
                    invalidateEngine()
                    throw IOException("Android TTS produced empty audio file")
                }
                val wavBytes = outFile.readBytes()
                val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                return TtsAudio(
                    bytes = wavBytes,
                    mimeType = "audio/wav",
                    latencyMs = latencyMs,
                    provider = name,
                )
            } finally {
                activeLatch.compareAndSet(doneLatch, null)
                runCatching { outFile.delete() }
            }
        }
    }

    override fun close() {
        synchronized(initLock) {
            closed = true
            activeLatch.getAndSet(null)?.countDown()
            engine?.let { tts ->
                runCatching { tts.stop() }
                runCatching { tts.shutdown() }
            }
            engine = null
        }
    }

    companion object {
        private const val INIT_TIMEOUT_SENTINEL = Int.MIN_VALUE
    }
}

private fun normalizedUrlOrigin(rawUrl: String): String? {
    val clean = rawUrl.trim()
    if (clean.isEmpty()) return null
    val uri = runCatching { URI(clean) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
    val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    val port = when {
        uri.port != -1 -> uri.port
        scheme == "https" -> 443
        else -> 80
    }
    return "$scheme://$host:$port"
}

/**
 * Factory creating the active [TtsProvider] from [SoulSettings] + optional [PersonaTtsOverride].
 */
object TtsProviderFactory {
    internal fun resolveCustomTtsApiKey(settings: SoulSettings): String {
        val explicit = settings.customTtsApiKey.trim()
        if (explicit.isNotEmpty()) return explicit
        val targetOrigin = normalizedUrlOrigin(settings.customTtsUrl) ?: return ""
        if (normalizedUrlOrigin(settings.asrBaseUrl) == targetOrigin && settings.asrApiKey.isNotBlank()) {
            return settings.asrApiKey.trim()
        }
        if (normalizedUrlOrigin(settings.llmBaseUrl) == targetOrigin && settings.llmApiKey.isNotBlank()) {
            return settings.llmApiKey.trim()
        }
        return ""
    }

    fun create(
        settings: SoulSettings,
        client: OkHttpClient,
        personaOverride: PersonaTtsOverride? = null,
        context: Context? = null,
        fallbackToAndroidOnMissingConfig: Boolean = true,
    ): TtsProvider {
        val effectiveProvider = personaOverride?.provider ?: settings.ttsProvider
        val overrideVoice = personaOverride?.voiceId?.trim().orEmpty()
        val overrideInstructions = listOfNotNull(
            personaOverride?.instructions?.trim()?.takeIf { it.isNotEmpty() },
            personaOverride?.rate?.trim()?.takeIf { it.isNotEmpty() }?.let { "语速调整为 $it" },
        ).joinToString("，")

        return when (effectiveProvider) {
            SoulTtsProvider.MIMO -> {
                val missingConfig = settings.mimoApiKey.isBlank()
                if (missingConfig && fallbackToAndroidOnMissingConfig && context != null) {
                    AndroidSystemTtsProvider(context)
                } else {
                    MimoTtsProvider(
                        client = client,
                        apiKey = settings.mimoApiKey,
                        voice = overrideVoice.takeIf { it in SoulSettings.MIMO_PRESET_VOICES } ?: settings.mimoVoice,
                        rate = personaOverride?.rate.orEmpty(),
                        emotionDrivesTts = settings.emotionDrivesTts,
                        supportsPcmStreaming = settings.mimoStreamingPcm,
                    )
                }
            }

            SoulTtsProvider.BREEZEBLUE -> {
                if (!settings.hasBreezeBlueVoice(overrideVoice) && fallbackToAndroidOnMissingConfig && context != null) {
                    AndroidSystemTtsProvider(context)
                } else {
                    BreezeBlueTtsProvider(
                        client = client,
                        apiKey = settings.breezeBlueApiKey,
                        voiceId = overrideVoice.ifEmpty { settings.breezeBlueVoiceId },
                        modelId = settings.breezeBlueModelId,
                        languageCode = settings.breezeBlueLanguage,
                        baseInstructions = settings.breezeBlueInstructions,
                        personaInstructions = overrideInstructions,
                        emotionDrivesTts = settings.emotionDrivesTts,
                    )
                }
            }

            SoulTtsProvider.CUSTOM_HTTP -> {
                if (settings.customTtsUrl.isBlank() && fallbackToAndroidOnMissingConfig && context != null) {
                    AndroidSystemTtsProvider(context)
                } else {
                    CustomHttpTtsProvider(
                        client = client,
                        url = settings.customTtsUrl,
                        format = settings.customTtsFormat,
                        apiKey = resolveCustomTtsApiKey(settings),
                        model = settings.customTtsModel,
                        voice = overrideVoice.ifEmpty { settings.customTtsVoice },
                        refAudio = settings.customTtsRefAudio,
                        extraJson = settings.customTtsExtraJson,
                        language = settings.asrLanguage,
                    )
                }
            }

            SoulTtsProvider.ANDROID_TTS -> {
                requireNotNull(context) {
                    "Android Context is required for SoulTtsProvider.ANDROID_TTS"
                }
                AndroidSystemTtsProvider(context)
            }
        }
    }
}
