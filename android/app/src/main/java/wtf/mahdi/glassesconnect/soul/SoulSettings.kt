package wtf.mahdi.glassesconnect.soul

import android.content.SharedPreferences
import java.net.URI

/**
 * Strategy when the primary text LLM does not natively support image inputs (`llmSupportsVision == false`).
 * - [DIRECT_PERSONA]: Vision model answers directly using the persona prompt.
 * - [DESCRIBE_THEN_PERSONA]: Vision model produces a concise objective description, then primary LLM replies in persona.
 */
enum class VisionFallbackMode(val wireValue: String) {
    DIRECT_PERSONA("direct_persona"),
    DESCRIBE_THEN_PERSONA("describe_then_persona");

    companion object {
        fun fromName(raw: String?): VisionFallbackMode {
            val normalized = raw?.trim().orEmpty()
            return entries.firstOrNull {
                it.name.equals(normalized, ignoreCase = true) ||
                    it.wireValue.equals(normalized, ignoreCase = true)
            } ?: DIRECT_PERSONA
        }
    }
}

/**
 * Standalone TTS backend selector (v2: strictly 4 providers; legacy `"azure"` auto-migrates to [ANDROID_TTS]).
 * Defaults to [ANDROID_TTS] so the app speaks out-of-the-box without requiring a TTS API key.
 */
enum class SoulTtsProvider(val wireValue: String) {
    MIMO("mimo"),
    BREEZEBLUE("breezeblue"),
    CUSTOM_HTTP("custom_http"),
    ANDROID_TTS("android_tts");

    companion object {
        fun fromName(raw: String?): SoulTtsProvider {
            val normalized = raw?.trim().orEmpty()
            if (normalized.equals("OPENAI_HTTP", ignoreCase = true)) return CUSTOM_HTTP
            if (normalized.equals("azure", ignoreCase = true)) return ANDROID_TTS
            return entries.firstOrNull {
                it.name.equals(normalized, ignoreCase = true) ||
                    it.wireValue.equals(normalized, ignoreCase = true)
            } ?: ANDROID_TTS
        }
    }
}

/**
 * Request/response wire format for [SoulTtsProvider.CUSTOM_HTTP].
 */
enum class CustomTtsFormat(val wireValue: String) {
    OPENAI_SPEECH("openai_speech"),
    GPTSOVITS("gptsovits"),
    FISH_SPEECH("fish_speech"),
    GENERIC_JSON("generic_json");

    companion object {
        fun fromName(raw: String?): CustomTtsFormat {
            val normalized = raw?.trim().orEmpty()
            return entries.firstOrNull {
                it.name.equals(normalized, ignoreCase = true) ||
                    it.wireValue.equals(normalized, ignoreCase = true)
            } ?: OPENAI_SPEECH
        }
    }
}

/**
 * Built-in provider preset metadata for ASR and LLM configuration screens.
 */
data class ProviderPreset(
    val id: String,
    val label: String,
    val baseUrl: String,
    val model: String,
    val supportsVision: Boolean = false,
    val note: String = "",
)

/**
 * Shared standalone GlassSoul v2 configuration contract persisted to [SharedPreferences].
 *
 * All preference keys use the `"soul_"` prefix so they coexist safely with glasses voice interaction
 * parameters inside the `"glasses"` preferences file.
 */
data class SoulSettings(
    // ASR (OpenAI-compatible /audio/transcriptions)
    val asrBaseUrl: String = DEFAULT_ASR_BASE_URL,
    val asrApiKey: String = "",
    val asrModel: String = DEFAULT_ASR_MODEL,
    val asrLanguage: String = DEFAULT_ASR_LANGUAGE,

    // Primary LLM (strictly DeepSeek or generic OpenAI-compatible)
    val llmProviderId: String = LLM_PROVIDER_DEEPSEEK,
    val llmBaseUrl: String = DEFAULT_LLM_BASE_URL,
    val llmApiKey: String = "",
    val llmModel: String = DEFAULT_LLM_MODEL,
    val llmSupportsVision: Boolean = false,

    // Vision fallback (pure custom when llmSupportsVision == false; blank model by default)
    val visionBaseUrl: String = "",
    val visionApiKey: String = "",
    val visionModel: String = DEFAULT_VISION_MODEL,
    val visionFallbackMode: VisionFallbackMode = VisionFallbackMode.DIRECT_PERSONA,

    // TTS (MIMO / BREEZEBLUE / CUSTOM_HTTP / ANDROID_TTS)
    val ttsProvider: SoulTtsProvider = SoulTtsProvider.ANDROID_TTS,
    val mimoApiKey: String = "",
    val mimoVoice: String = DEFAULT_MIMO_VOICE,
    val mimoStreamingPcm: Boolean = true,
    val breezeBlueApiKey: String = "",
    val breezeBlueVoiceId: String = DEFAULT_BREEZEBLUE_VOICE_ID,
    val breezeBlueModelId: String = DEFAULT_BREEZEBLUE_MODEL_ID,
    val breezeBlueLanguage: String = DEFAULT_BREEZEBLUE_LANGUAGE,
    val breezeBlueInstructions: String = "",
    val customTtsUrl: String = "",
    val customTtsFormat: CustomTtsFormat = CustomTtsFormat.OPENAI_SPEECH,
    val customTtsApiKey: String = "",
    val customTtsModel: String = DEFAULT_CUSTOM_TTS_MODEL,
    val customTtsVoice: String = DEFAULT_CUSTOM_TTS_VOICE,
    val customTtsRefAudio: String = "",
    val customTtsExtraJson: String = "",

    // Memory / Diary / Emotion / Usage / Phone tools
    val activePersonaId: String = DEFAULT_PERSONA_ID,
    val memoryEnabled: Boolean = true,
    val memoryAutoExtract: Boolean = true,
    val nightlyDiaryEnabled: Boolean = true,
    val nightlyDiaryHour: Int = DEFAULT_NIGHTLY_DIARY_HOUR,
    val emotionEnabled: Boolean = true,
    val emotionDrivesTts: Boolean = true,
    val weatherDefaultCity: String = "",
    val webSearchTavilyKey: String = "",
    val tokensPerRiceBowl: Int = DEFAULT_TOKENS_PER_RICE_BOWL,

    // Proactive companion & strict anti-embarrassment guard
    val proactiveEnabled: Boolean = true,
    val morningGreetingTime: String = DEFAULT_MORNING_GREETING_TIME,
    val eveningGreetingTime: String = DEFAULT_EVENING_GREETING_TIME,
    val idleChitChatEnabled: Boolean = true,
    val dailyProactiveCap: Int = DEFAULT_DAILY_PROACTIVE_CAP,
    val dndStartHour: Int = DEFAULT_DND_START_HOUR,
    val dndEndHour: Int = DEFAULT_DND_END_HOUR,
    val proactiveAutoListen: Boolean = true,
    val requireWearForProactive: Boolean = true,
    val lowBatteryAlertThreshold: Int = DEFAULT_LOW_BATTERY_THRESHOLD,
    val wearGreetingEnabled: Boolean = true,
    val rainAlertEnabled: Boolean = true,

    // Optional PC plugin & bidirectional sync
    val pcPluginEnabled: Boolean = false,
    val pcPluginUrl: String = "",
    val pcPluginToken: String = "",
    val pcPluginName: String = "",
    val pcSyncEnabled: Boolean = true,
    val pcLastSyncMs: Long = 0L,
) {
    val isAsrConfigured: Boolean
        get() = asrBaseUrl.isNotBlank() && asrApiKey.isNotBlank() && asrModel.isNotBlank()

    val isLlmConfigured: Boolean
        get() = llmBaseUrl.isNotBlank() && llmApiKey.isNotBlank() && llmModel.isNotBlank()

    val isStandaloneReady: Boolean
        get() = isAsrConfigured && isLlmConfigured

    // Track the fallback endpoint even while native vision hides its form.
    internal val fallbackVisionBaseUrl: String
        get() = visionBaseUrl.trim().ifBlank {
            if (asrBaseUrl.isNotBlank() && asrApiKey.isNotBlank()) asrBaseUrl.trim() else llmBaseUrl.trim()
        }

    val effectiveVisionBaseUrl: String
        get() = if (llmSupportsVision) llmBaseUrl.trim() else fallbackVisionBaseUrl

    val effectiveVisionApiKey: String
        get() {
            if (llmSupportsVision) return cleanApiKey(llmApiKey)
            val explicit = cleanApiKey(visionApiKey)
            if (explicit.isNotBlank()) return explicit
            val targetOrigin = normalizedUrlOrigin(effectiveVisionBaseUrl) ?: return ""
            val asrOrigin = normalizedUrlOrigin(asrBaseUrl)
            if (asrOrigin != null && targetOrigin == asrOrigin && asrApiKey.isNotBlank()) {
                return cleanApiKey(asrApiKey)
            }
            val llmOrigin = normalizedUrlOrigin(llmBaseUrl)
            if (llmOrigin != null && targetOrigin == llmOrigin && llmApiKey.isNotBlank()) {
                return cleanApiKey(llmApiKey)
            }
            return ""
        }

    val effectiveVisionModel: String
        get() = if (llmSupportsVision) {
            llmModel.trim()
        } else {
            visionModel.trim()
        }

    val isVisionConfigured: Boolean
        get() = effectiveVisionBaseUrl.isNotBlank() &&
            effectiveVisionApiKey.isNotBlank() &&
            effectiveVisionModel.isNotBlank()

    /**
     * Human-readable explanation of where the vision endpoint and API key come from (for UI transparency).
     */
    fun visionReuseSourceLabel(): String {
        if (llmSupportsVision) {
            return if (isLlmConfigured) {
                "已启用主模型原生识图（复用主对话模型与密钥）"
            } else {
                "已启用主模型原生识图（请先配置主对话模型与密钥）"
            }
        }
        if (visionApiKey.isNotBlank()) {
            return if (visionBaseUrl.isNotBlank()) {
                "使用自定义视觉地址与独立 API Key"
            } else {
                "使用默认同源地址与独立视觉 API Key"
            }
        }
        val targetOrigin = normalizedUrlOrigin(effectiveVisionBaseUrl)
        if (targetOrigin != null) {
            if (normalizedUrlOrigin(asrBaseUrl) == targetOrigin && asrApiKey.isNotBlank()) {
                return "已同源自动复用语音识别 (ASR) 的 API Key"
            }
            if (normalizedUrlOrigin(llmBaseUrl) == targetOrigin && llmApiKey.isNotBlank()) {
                return "已同源自动复用主对话模型 (LLM) 的 API Key"
            }
        }
        return if (visionBaseUrl.isNotBlank()) {
            "当前为独立视觉域名，不跨域名复用密钥，请填写专属 API Key"
        } else {
            "尚未配置自定义视觉模型与密钥"
        }
    }

    fun hasBreezeBlueVoice(overrideId: String? = null): Boolean =
        breezeBlueApiKey.isNotBlank() && (!overrideId.isNullOrBlank() || breezeBlueVoiceId.isNotBlank())

    val isTtsConfigured: Boolean
        get() = when (ttsProvider) {
            SoulTtsProvider.MIMO -> mimoApiKey.isNotBlank()
            SoulTtsProvider.BREEZEBLUE -> hasBreezeBlueVoice()
            SoulTtsProvider.CUSTOM_HTTP -> customTtsUrl.isNotBlank()
            SoulTtsProvider.ANDROID_TTS -> true
        }

    val isPcPluginConfigured: Boolean
        get() = pcPluginEnabled && pcPluginUrl.isNotBlank() && pcPluginToken.isNotBlank()

    val normalizedPcPluginUrl: String
        get() = pcPluginUrl.trim().trimEnd('/')

    /**
     * Safely switches between [LLM_PROVIDER_DEEPSEEK] and [LLM_PROVIDER_OPENAI_COMPAT],
     * clearing `llmApiKey` whenever switching across different API hosts to prevent credential leaks.
     */
    fun switchLlmProvider(targetProviderId: String): SoulSettings {
        val target = normalizeLlmProviderId(targetProviderId, fallbackBaseUrl = "")
        if (target == llmProviderId) return this
        return if (target == LLM_PROVIDER_DEEPSEEK) {
            val sameOrigin = normalizedUrlOrigin(llmBaseUrl) == normalizedUrlOrigin(DEFAULT_LLM_BASE_URL)
            copy(
                llmProviderId = LLM_PROVIDER_DEEPSEEK,
                llmBaseUrl = DEFAULT_LLM_BASE_URL,
                llmApiKey = if (sameOrigin) llmApiKey else "",
                llmModel = if (llmModel.trim().startsWith("deepseek", ignoreCase = true)) {
                    llmModel.trim()
                } else {
                    DEFAULT_LLM_MODEL
                },
                llmSupportsVision = false,
            )
        } else {
            val wasDeepSeek = isDeepSeekBaseUrl(llmBaseUrl)
            copy(
                llmProviderId = LLM_PROVIDER_OPENAI_COMPAT,
                llmBaseUrl = if (wasDeepSeek) "" else llmBaseUrl.trim(),
                llmApiKey = if (wasDeepSeek) "" else llmApiKey,
                llmModel = if (wasDeepSeek) "" else llmModel.trim(),
            )
        }
    }

    /** Clear the previous credential even when a URL is erased before pasting its replacement. */
    fun withLlmBaseUrlSafe(newBaseUrl: String): SoulSettings {
        val trimmed = newBaseUrl.trim()
        val nextProvider = if (isDeepSeekBaseUrl(trimmed)) LLM_PROVIDER_DEEPSEEK else LLM_PROVIDER_OPENAI_COMPAT
        return copy(
            llmProviderId = nextProvider,
            llmBaseUrl = trimmed,
            llmApiKey = credentialAfterUrlEdit(llmBaseUrl, trimmed, llmApiKey),
        )
    }

    /** Returns a copy with all bounded numeric fields clamped and HH:mm time strings validated. */
    fun sanitized(): SoulSettings {
        val trimmedLlmUrl = chatBaseUrl(llmBaseUrl)
        val trimmedLlmModel = llmModel.trim()
        val resolvedProviderId = when {
            trimmedLlmUrl.isNotEmpty() && !isDeepSeekBaseUrl(trimmedLlmUrl) -> LLM_PROVIDER_OPENAI_COMPAT
            llmProviderId.trim().equals(LLM_PROVIDER_OPENAI_COMPAT, ignoreCase = true) -> LLM_PROVIDER_OPENAI_COMPAT
            llmProviderId.trim().equals(LLM_PROVIDER_DEEPSEEK, ignoreCase = true) -> LLM_PROVIDER_DEEPSEEK
            else -> inferLlmProviderId(trimmedLlmUrl)
        }
        val finalLlmUrl = if (resolvedProviderId == LLM_PROVIDER_DEEPSEEK) {
            trimmedLlmUrl.ifBlank { DEFAULT_LLM_BASE_URL }
        } else {
            trimmedLlmUrl
        }
        val finalLlmModel = if (resolvedProviderId == LLM_PROVIDER_DEEPSEEK) {
            trimmedLlmModel.ifBlank { DEFAULT_LLM_MODEL }
        } else {
            trimmedLlmModel
        }
        return copy(
            asrBaseUrl = asrBaseUrl.trim().ifBlank { DEFAULT_ASR_BASE_URL },
            asrApiKey = cleanApiKey(asrApiKey),
            asrModel = asrModel.trim().ifBlank { DEFAULT_ASR_MODEL },
            asrLanguage = asrLanguage.trim().ifBlank { DEFAULT_ASR_LANGUAGE },
            llmProviderId = resolvedProviderId,
            llmBaseUrl = finalLlmUrl,
            llmApiKey = cleanApiKey(llmApiKey),
            llmModel = finalLlmModel,
            visionBaseUrl = visionBaseUrl.trim(),
            visionApiKey = cleanApiKey(visionApiKey),
            visionModel = visionModel.trim(),
            mimoApiKey = cleanApiKey(mimoApiKey),
            mimoVoice = normalizeMimoVoice(mimoVoice),
            breezeBlueApiKey = cleanApiKey(breezeBlueApiKey),
            breezeBlueVoiceId = breezeBlueVoiceId.trim().ifBlank { DEFAULT_BREEZEBLUE_VOICE_ID },
            breezeBlueModelId = breezeBlueModelId.trim().ifBlank { DEFAULT_BREEZEBLUE_MODEL_ID },
            breezeBlueLanguage = breezeBlueLanguage.trim().ifBlank { DEFAULT_BREEZEBLUE_LANGUAGE },
            breezeBlueInstructions = breezeBlueInstructions.trim(),
            customTtsUrl = customTtsUrl.trim(),
            customTtsApiKey = cleanApiKey(customTtsApiKey),
            customTtsModel = customTtsModel.trim().ifBlank { DEFAULT_CUSTOM_TTS_MODEL },
            customTtsVoice = customTtsVoice.trim().ifBlank { DEFAULT_CUSTOM_TTS_VOICE },
            customTtsRefAudio = customTtsRefAudio.trim(),
            customTtsExtraJson = customTtsExtraJson.trim(),
            activePersonaId = activePersonaId.trim().ifBlank { DEFAULT_PERSONA_ID },
            nightlyDiaryHour = nightlyDiaryHour.coerceIn(MIN_HOUR, MAX_HOUR),
            tokensPerRiceBowl = tokensPerRiceBowl.coerceIn(MIN_TOKENS_PER_RICE_BOWL, MAX_TOKENS_PER_RICE_BOWL),
            morningGreetingTime = sanitizeHourMinute(morningGreetingTime, DEFAULT_MORNING_GREETING_TIME),
            eveningGreetingTime = sanitizeHourMinute(eveningGreetingTime, DEFAULT_EVENING_GREETING_TIME),
            dailyProactiveCap = dailyProactiveCap.coerceIn(MIN_DAILY_PROACTIVE_CAP, MAX_DAILY_PROACTIVE_CAP),
            dndStartHour = dndStartHour.coerceIn(MIN_HOUR, MAX_HOUR),
            dndEndHour = dndEndHour.coerceIn(MIN_HOUR, MAX_HOUR),
            lowBatteryAlertThreshold = lowBatteryAlertThreshold.coerceIn(
                MIN_LOW_BATTERY_THRESHOLD,
                MAX_LOW_BATTERY_THRESHOLD,
            ),
            pcLastSyncMs = pcLastSyncMs.coerceAtLeast(0L),
        )
    }

    fun save(prefs: SharedPreferences) {
        val clean = sanitized()
        prefs.edit()
            // Remove deprecated v1 keys
            .remove(K_LEGACY_ASSISTANT_MODE)
            .remove(K_LEGACY_AZURE_KEY)
            .remove(K_LEGACY_AZURE_REGION)
            .remove(K_LEGACY_AZURE_VOICE)
            .remove(K_LEGACY_AZURE_RATE)
            // ASR
            .putString(K_ASR_BASE_URL, clean.asrBaseUrl)
            .putString(K_ASR_API_KEY, clean.asrApiKey)
            .putString(K_ASR_MODEL, clean.asrModel)
            .putString(K_ASR_LANGUAGE, clean.asrLanguage)
            // LLM
            .putString(K_LLM_PROVIDER_ID, clean.llmProviderId)
            .putString(K_LLM_BASE_URL, clean.llmBaseUrl)
            .putString(K_LLM_API_KEY, clean.llmApiKey)
            .putString(K_LLM_MODEL, clean.llmModel)
            .putBoolean(K_LLM_SUPPORTS_VISION, clean.llmSupportsVision)
            // Vision fallback
            .putString(K_VISION_BASE_URL, clean.visionBaseUrl)
            .putString(K_VISION_API_KEY, clean.visionApiKey)
            .putString(K_VISION_MODEL, clean.visionModel)
            .putString(K_VISION_FALLBACK_MODE, clean.visionFallbackMode.name)
            // TTS
            .putString(K_TTS_PROVIDER, clean.ttsProvider.name)
            .putString(K_MIMO_API_KEY, clean.mimoApiKey)
            .putString(K_MIMO_VOICE, clean.mimoVoice)
            .putBoolean(K_MIMO_STREAMING_PCM, clean.mimoStreamingPcm)
            .putString(K_BREEZEBLUE_API_KEY, clean.breezeBlueApiKey)
            .putString(K_BREEZEBLUE_VOICE_ID, clean.breezeBlueVoiceId)
            .putString(K_BREEZEBLUE_MODEL_ID, clean.breezeBlueModelId)
            .putString(K_BREEZEBLUE_LANGUAGE, clean.breezeBlueLanguage)
            .putString(K_BREEZEBLUE_INSTRUCTIONS, clean.breezeBlueInstructions)
            .putString(K_CUSTOM_TTS_URL, clean.customTtsUrl)
            .putString(K_CUSTOM_TTS_FORMAT, clean.customTtsFormat.name)
            .putString(K_CUSTOM_TTS_API_KEY, clean.customTtsApiKey)
            .putString(K_CUSTOM_TTS_MODEL, clean.customTtsModel)
            .putString(K_CUSTOM_TTS_VOICE, clean.customTtsVoice)
            .putString(K_CUSTOM_TTS_REF_AUDIO, clean.customTtsRefAudio)
            .putString(K_CUSTOM_TTS_EXTRA_JSON, clean.customTtsExtraJson)
            // Memory / Diary / Emotion / Usage / Tools
            .putString(K_ACTIVE_PERSONA_ID, clean.activePersonaId)
            .putBoolean(K_MEMORY_ENABLED, clean.memoryEnabled)
            .putBoolean(K_MEMORY_AUTO_EXTRACT, clean.memoryAutoExtract)
            .putBoolean(K_NIGHTLY_DIARY_ENABLED, clean.nightlyDiaryEnabled)
            .putInt(K_NIGHTLY_DIARY_HOUR, clean.nightlyDiaryHour)
            .putBoolean(K_EMOTION_ENABLED, clean.emotionEnabled)
            .putBoolean(K_EMOTION_DRIVES_TTS, clean.emotionDrivesTts)
            .putString(K_WEATHER_DEFAULT_CITY, clean.weatherDefaultCity)
            .putString(K_WEB_SEARCH_TAVILY_KEY, clean.webSearchTavilyKey)
            .putInt(K_TOKENS_PER_RICE_BOWL, clean.tokensPerRiceBowl)
            // Proactive
            .putBoolean(K_PROACTIVE_ENABLED, clean.proactiveEnabled)
            .putString(K_MORNING_GREETING_TIME, clean.morningGreetingTime)
            .putString(K_EVENING_GREETING_TIME, clean.eveningGreetingTime)
            .putBoolean(K_IDLE_CHIT_CHAT_ENABLED, clean.idleChitChatEnabled)
            .putInt(K_DAILY_PROACTIVE_CAP, clean.dailyProactiveCap)
            .putInt(K_DND_START_HOUR, clean.dndStartHour)
            .putInt(K_DND_END_HOUR, clean.dndEndHour)
            .putBoolean(K_PROACTIVE_AUTO_LISTEN, clean.proactiveAutoListen)
            .putBoolean(K_REQUIRE_WEAR_FOR_PROACTIVE, clean.requireWearForProactive)
            .putInt(K_LOW_BATTERY_ALERT_THRESHOLD, clean.lowBatteryAlertThreshold)
            .putBoolean(K_WEAR_GREETING_ENABLED, clean.wearGreetingEnabled)
            .putBoolean(K_RAIN_ALERT_ENABLED, clean.rainAlertEnabled)
            // Optional PC plugin
            .putBoolean(K_PC_PLUGIN_ENABLED, clean.pcPluginEnabled)
            .putString(K_PC_PLUGIN_URL, clean.pcPluginUrl)
            .putString(K_PC_PLUGIN_TOKEN, clean.pcPluginToken)
            .putString(K_PC_PLUGIN_NAME, clean.pcPluginName)
            .putBoolean(K_PC_SYNC_ENABLED, clean.pcSyncEnabled)
            .putLong(K_PC_LAST_SYNC_MS, clean.pcLastSyncMs)
            .apply()
    }

    companion object {
        // Single-token API keys can wrap when copied from a browser or a chat app.
        // Keep invalid/multiple credentials visible for correction, never log or send them.
        private val bearerPrefix = Regex("""^Bearer\s+""", RegexOption.IGNORE_CASE)
        private val pastedSecondKey = Regex("""\s+(?:sk-|Bearer\s+)""", RegexOption.IGNORE_CASE)
        fun cleanApiKey(raw: String): String {
            val value = raw.filterNot { it.category == CharCategory.FORMAT }
                .trim().replaceFirst(bearerPrefix, "")
            if (pastedSecondKey.containsMatchIn(value)) return value
            return value.filterNot { it.isWhitespace() }
        }
        fun requestApiKey(raw: String): String = cleanApiKey(raw).also { key ->
            require(key.all { it in '!'..'~' }) { "API Key 格式无效，请只粘贴一条完整密钥。" }
        }

        // This gateway returns an empty HTTP 200 on its unversioned chat route.
        // Keep custom paths and other gateways (including unversioned local servers) unchanged.
        internal fun chatBaseUrl(raw: String): String {
            val value = raw.trim()
            val path = value.trimEnd('/')
            if (normalizedUrlOrigin(path) != "https://slb-v1.api.fan:443") return value
            val uri = URI(path)
            if (uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null) return value
            return when (uri.rawPath) {
                "", "/chat/completions" -> "https://slb-v1.api.fan/v1"
                else -> value
            }
        }

        // LLM provider IDs
        const val LLM_PROVIDER_DEEPSEEK = "deepseek"
        const val LLM_PROVIDER_OPENAI_COMPAT = "openai_compat"

        // Default values
        const val DEFAULT_ASR_BASE_URL = "https://api.siliconflow.cn/v1"
        const val DEFAULT_ASR_MODEL = "FunAudioLLM/SenseVoiceSmall"
        const val DEFAULT_ASR_LANGUAGE = "zh"

        const val DEFAULT_LLM_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_LLM_MODEL = "deepseek-chat"

        const val DEFAULT_VISION_MODEL = ""

        const val DEFAULT_MIMO_VOICE = "mimo_default"
        val MIMO_PRESET_VOICES = listOf(
            DEFAULT_MIMO_VOICE, "冰糖", "茉莉", "苏打", "白桦", "Mia", "Chloe",
        )

        fun normalizeMimoVoice(raw: String?): String =
            raw?.trim()?.takeIf { it in MIMO_PRESET_VOICES } ?: DEFAULT_MIMO_VOICE

        const val DEFAULT_BREEZEBLUE_VOICE_ID = ""
        const val DEFAULT_BREEZEBLUE_MODEL_ID = "breeze-tts-2"
        const val DEFAULT_BREEZEBLUE_LANGUAGE = "zh"

        const val DEFAULT_CUSTOM_TTS_MODEL = "tts-1"
        const val DEFAULT_CUSTOM_TTS_VOICE = "default"

        const val DEFAULT_PERSONA_ID = "dafeiyu"
        const val DEFAULT_NIGHTLY_DIARY_HOUR = 23
        const val DEFAULT_TOKENS_PER_RICE_BOWL = 10_000

        const val DEFAULT_MORNING_GREETING_TIME = "08:30"
        const val DEFAULT_EVENING_GREETING_TIME = "22:30"
        const val DEFAULT_DAILY_PROACTIVE_CAP = 4
        const val DEFAULT_DND_START_HOUR = 23
        const val DEFAULT_DND_END_HOUR = 7
        const val DEFAULT_LOW_BATTERY_THRESHOLD = 15

        // Numeric bounds
        const val MIN_HOUR = 0
        const val MAX_HOUR = 23
        const val MIN_TOKENS_PER_RICE_BOWL = 100
        const val MAX_TOKENS_PER_RICE_BOWL = 1_000_000
        const val MIN_DAILY_PROACTIVE_CAP = 0
        const val MAX_DAILY_PROACTIVE_CAP = 24
        const val MIN_LOW_BATTERY_THRESHOLD = 5
        const val MAX_LOW_BATTERY_THRESHOLD = 50

        // SharedPreferences keys (namespaced with "soul_")
        private const val K_ASR_BASE_URL = "soul_asr_base_url"
        private const val K_ASR_API_KEY = "soul_asr_api_key"
        private const val K_ASR_MODEL = "soul_asr_model"
        private const val K_ASR_LANGUAGE = "soul_asr_language"
        private const val K_LLM_PROVIDER_ID = "soul_llm_provider_id"
        private const val K_LLM_BASE_URL = "soul_llm_base_url"
        private const val K_LLM_API_KEY = "soul_llm_api_key"
        private const val K_LLM_MODEL = "soul_llm_model"
        private const val K_LLM_SUPPORTS_VISION = "soul_llm_supports_vision"
        private const val K_VISION_BASE_URL = "soul_vision_base_url"
        private const val K_VISION_API_KEY = "soul_vision_api_key"
        private const val K_VISION_MODEL = "soul_vision_model"
        private const val K_VISION_FALLBACK_MODE = "soul_vision_fallback_mode"
        private const val K_TTS_PROVIDER = "soul_tts_provider"
        private const val K_MIMO_API_KEY = "soul_mimo_api_key"
        private const val K_MIMO_VOICE_MODE = "soul_mimo_voice_mode"
        private const val K_MIMO_VOICE = "soul_mimo_voice"
        private const val K_MIMO_VOICE_DESIGN_PROMPT = "soul_mimo_voice_design_prompt"
        private const val K_MIMO_STYLE_INSTRUCTIONS = "soul_mimo_style_instructions"
        private const val K_MIMO_STREAMING_PCM = "soul_mimo_streaming_pcm"
        private const val K_BREEZEBLUE_API_KEY = "soul_breezeblue_api_key"
        private const val K_BREEZEBLUE_VOICE_ID = "soul_breezeblue_voice_id"
        private const val K_BREEZEBLUE_MODEL_ID = "soul_breezeblue_model_id"
        private const val K_BREEZEBLUE_LANGUAGE = "soul_breezeblue_language"
        private const val K_BREEZEBLUE_INSTRUCTIONS = "soul_breezeblue_instructions"
        private const val K_CUSTOM_TTS_URL = "soul_custom_tts_url"
        private const val K_CUSTOM_TTS_FORMAT = "soul_custom_tts_format"
        private const val K_CUSTOM_TTS_API_KEY = "soul_custom_tts_api_key"
        private const val K_CUSTOM_TTS_MODEL = "soul_custom_tts_model"
        private const val K_CUSTOM_TTS_VOICE = "soul_custom_tts_voice"
        private const val K_CUSTOM_TTS_REF_AUDIO = "soul_custom_tts_ref_audio"
        private const val K_CUSTOM_TTS_EXTRA_JSON = "soul_custom_tts_extra_json"
        private const val K_ACTIVE_PERSONA_ID = "soul_active_persona_id"
        private const val K_MEMORY_ENABLED = "soul_memory_enabled"
        private const val K_MEMORY_AUTO_EXTRACT = "soul_memory_auto_extract"
        private const val K_NIGHTLY_DIARY_ENABLED = "soul_nightly_diary_enabled"
        private const val K_NIGHTLY_DIARY_HOUR = "soul_nightly_diary_hour"
        private const val K_EMOTION_ENABLED = "soul_emotion_enabled"
        private const val K_EMOTION_DRIVES_TTS = "soul_emotion_drives_tts"
        private const val K_WEATHER_DEFAULT_CITY = "soul_weather_default_city"
        private const val K_WEB_SEARCH_TAVILY_KEY = "soul_web_search_tavily_key"
        private const val K_TOKENS_PER_RICE_BOWL = "soul_tokens_per_rice_bowl"
        private const val K_PROACTIVE_ENABLED = "soul_proactive_enabled"
        private const val K_MORNING_GREETING_TIME = "soul_morning_greeting_time"
        private const val K_EVENING_GREETING_TIME = "soul_evening_greeting_time"
        private const val K_IDLE_CHIT_CHAT_ENABLED = "soul_idle_chit_chat_enabled"
        private const val K_DAILY_PROACTIVE_CAP = "soul_daily_proactive_cap"
        private const val K_DND_START_HOUR = "soul_dnd_start_hour"
        private const val K_DND_END_HOUR = "soul_dnd_end_hour"
        private const val K_PROACTIVE_AUTO_LISTEN = "soul_proactive_auto_listen"
        private const val K_REQUIRE_WEAR_FOR_PROACTIVE = "soul_require_wear_for_proactive"
        private const val K_LOW_BATTERY_ALERT_THRESHOLD = "soul_low_battery_alert_threshold"
        private const val K_WEAR_GREETING_ENABLED = "soul_wear_greeting_enabled"
        private const val K_RAIN_ALERT_ENABLED = "soul_rain_alert_enabled"
        private const val K_PC_PLUGIN_ENABLED = "soul_pc_plugin_enabled"
        private const val K_PC_PLUGIN_URL = "soul_pc_plugin_url"
        private const val K_PC_PLUGIN_TOKEN = "soul_pc_plugin_token"
        private const val K_PC_PLUGIN_NAME = "soul_pc_plugin_name"
        private const val K_PC_SYNC_ENABLED = "soul_pc_sync_enabled"
        private const val K_PC_LAST_SYNC_MS = "soul_pc_last_sync_ms"

        internal fun savePcSyncTime(prefs: SharedPreferences, timeMs: Long) {
            prefs.edit().putLong(K_PC_LAST_SYNC_MS, timeMs).apply()
        }

        // Deprecated v1 keys stripped automatically during upgrade load/save
        private const val K_LEGACY_ASSISTANT_MODE = "soul_assistant_mode"
        private const val K_LEGACY_AZURE_KEY = "soul_azure_key"
        private const val K_LEGACY_AZURE_REGION = "soul_azure_region"
        private const val K_LEGACY_AZURE_VOICE = "soul_azure_voice"
        private const val K_LEGACY_AZURE_RATE = "soul_azure_rate"

        /** Built-in cloud ASR presets (domestic direct & global OpenAI-compatible). */
        val ASR_PRESETS: List<ProviderPreset> = listOf(
            ProviderPreset(
                id = "siliconflow",
                label = "硅基流动 (SenseVoiceSmall 免费)",
                baseUrl = "https://api.siliconflow.cn/v1",
                model = "FunAudioLLM/SenseVoiceSmall",
                note = "国内直连，中文识别快且免费",
            ),
            ProviderPreset(
                id = "openai",
                label = "OpenAI Whisper",
                baseUrl = "https://api.openai.com/v1",
                model = "whisper-1",
                note = "通用多语言识别",
            ),
            ProviderPreset(
                id = "groq",
                label = "Groq Whisper Turbo",
                baseUrl = "https://api.groq.com/openai/v1",
                model = "whisper-large-v3-turbo",
                note = "极速云端 Whisper",
            ),
            ProviderPreset(
                id = "custom",
                label = "自定义兼容端点",
                baseUrl = "",
                model = "",
                note = "任何兼容 /audio/transcriptions 的服务",
            ),
        )

        /** Built-in primary LLM presets (v2: strictly DeepSeek + OpenAI-compatible). */
        val LLM_PRESETS: List<ProviderPreset> = listOf(
            ProviderPreset(
                id = LLM_PROVIDER_DEEPSEEK,
                label = "DeepSeek",
                baseUrl = DEFAULT_LLM_BASE_URL,
                model = DEFAULT_LLM_MODEL,
                supportsVision = false,
                note = "国内直连，高性价比，支持余额查询（可手动改为 deepseek-reasoner）",
            ),
            ProviderPreset(
                id = LLM_PROVIDER_OPENAI_COMPAT,
                label = "兼容 OpenAI",
                baseUrl = "",
                model = "",
                supportsVision = false,
                note = "任意兼容 /chat/completions 的模型服务（通义/硅基/Kimi/OpenAI/本地等）",
            ),
        )

        /** Trims whitespace and trailing slashes from an API base URL for normalized comparison. */
        fun normalizeBaseUrl(raw: String?): String = raw?.trim()?.trimEnd('/').orEmpty()

        internal fun credentialAfterUrlEdit(previous: String, next: String, credential: String): String {
            if (previous.trim() == next.trim() || credential.isEmpty()) return credential
            val origin = normalizedUrlOrigin(previous) ?: return ""
            return if (origin == normalizedUrlOrigin(next)) credential else ""
        }

        /** Returns `"scheme://host:port"` for strict same-origin credential checks, or `null` if invalid. */
        fun normalizedUrlOrigin(raw: String?): String? {
            val clean = raw?.trim().orEmpty()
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

        /** Checks whether [baseUrl] points to official DeepSeek API host (`api.deepseek.com`). */
        fun isDeepSeekBaseUrl(baseUrl: String?): Boolean {
            val clean = baseUrl?.trim().orEmpty()
            if (clean.isEmpty()) return false
            val host = runCatching { URI(clean).host?.lowercase().orEmpty() }.getOrDefault("")
            return host == "api.deepseek.com"
        }

        /** Infers [LLM_PROVIDER_DEEPSEEK] vs [LLM_PROVIDER_OPENAI_COMPAT] from an existing base URL. */
        fun inferLlmProviderId(baseUrl: String?): String {
            val clean = baseUrl?.trim().orEmpty()
            return if (clean.isEmpty() || isDeepSeekBaseUrl(clean)) {
                LLM_PROVIDER_DEEPSEEK
            } else {
                LLM_PROVIDER_OPENAI_COMPAT
            }
        }

        internal fun normalizeLlmProviderId(raw: String?, fallbackBaseUrl: String?): String {
            val cleaned = raw?.trim().orEmpty()
            return when {
                cleaned.equals(LLM_PROVIDER_DEEPSEEK, ignoreCase = true) -> LLM_PROVIDER_DEEPSEEK
                cleaned.equals(LLM_PROVIDER_OPENAI_COMPAT, ignoreCase = true) -> LLM_PROVIDER_OPENAI_COMPAT
                else -> inferLlmProviderId(fallbackBaseUrl)
            }
        }

        /** Parses an `"HH:mm"` string into `(hour, minute)`, or returns `null` if invalid. */
        fun parseHourMinute(raw: String?): Pair<Int, Int>? {
            val parts = raw?.trim()?.split(':') ?: return null
            if (parts.size != 2) return null
            val hour = parts[0].toIntOrNull() ?: return null
            val minute = parts[1].toIntOrNull() ?: return null
            if (hour !in 0..23 || minute !in 0..59) return null
            return hour to minute
        }

        /** Normalizes valid `"H:m"` / `"HH:mm"` into `"HH:mm"`, falling back to [fallback] when invalid. */
        fun sanitizeHourMinute(raw: String?, fallback: String): String {
            val parsed = parseHourMinute(raw) ?: return fallback
            return "%02d:%02d".format(parsed.first, parsed.second)
        }

        fun load(prefs: SharedPreferences): SoulSettings {
            val rawTtsProvider = prefs.getString(K_TTS_PROVIDER, null)
            val wasLegacyAzure = rawTtsProvider?.trim()?.equals("azure", ignoreCase = true) == true
            val hasDeprecatedKeys = prefs.contains(K_LEGACY_ASSISTANT_MODE) ||
                prefs.contains(K_LEGACY_AZURE_KEY) ||
                prefs.contains(K_LEGACY_AZURE_REGION) ||
                prefs.contains(K_LEGACY_AZURE_VOICE) ||
                prefs.contains(K_LEGACY_AZURE_RATE)
            if (wasLegacyAzure || hasDeprecatedKeys) {
                prefs.edit().apply {
                    remove(K_LEGACY_ASSISTANT_MODE)
                    remove(K_LEGACY_AZURE_KEY)
                    remove(K_LEGACY_AZURE_REGION)
                    remove(K_LEGACY_AZURE_VOICE)
                    remove(K_LEGACY_AZURE_RATE)
                    if (wasLegacyAzure) {
                        putString(K_TTS_PROVIDER, SoulTtsProvider.ANDROID_TTS.name)
                    }
                }.apply()
            }

            val storedLlmBaseUrl = prefs.getString(K_LLM_BASE_URL, null)?.trim()
            val storedLlmModel = prefs.getString(K_LLM_MODEL, null)?.trim()
            val storedProviderId = prefs.getString(K_LLM_PROVIDER_ID, null)?.trim()
            val resolvedProviderId = normalizeLlmProviderId(storedProviderId, storedLlmBaseUrl)

            val llmBaseUrl = when {
                !storedLlmBaseUrl.isNullOrEmpty() -> storedLlmBaseUrl
                resolvedProviderId == LLM_PROVIDER_DEEPSEEK -> DEFAULT_LLM_BASE_URL
                else -> ""
            }
            val llmModel = when {
                !storedLlmModel.isNullOrEmpty() -> storedLlmModel
                resolvedProviderId == LLM_PROVIDER_DEEPSEEK -> DEFAULT_LLM_MODEL
                else -> ""
            }

            // Voice design also stored an inactive preset. Never revive that hidden choice.
            val oldMode = prefs.getString(K_MIMO_VOICE_MODE, null)
            val preset = if (oldMode.equals("voice_design", ignoreCase = true)) {
                DEFAULT_MIMO_VOICE
            } else {
                normalizeMimoVoice(prefs.getString(K_MIMO_VOICE, null))
            }
            if (oldMode != null || prefs.contains(K_MIMO_VOICE_DESIGN_PROMPT) || prefs.contains(K_MIMO_STYLE_INSTRUCTIONS)) {
                prefs.edit()
                    .putString(K_MIMO_VOICE, preset)
                    .remove(K_MIMO_VOICE_MODE)
                    .remove(K_MIMO_VOICE_DESIGN_PROMPT)
                    .remove(K_MIMO_STYLE_INSTRUCTIONS)
                    .apply()
            }
            return SoulSettings(
                // ASR
                asrBaseUrl = prefs.getString(K_ASR_BASE_URL, null)
                    ?.ifBlank { DEFAULT_ASR_BASE_URL } ?: DEFAULT_ASR_BASE_URL,
                asrApiKey = prefs.getString(K_ASR_API_KEY, "").orEmpty(),
                asrModel = prefs.getString(K_ASR_MODEL, null)
                    ?.ifBlank { DEFAULT_ASR_MODEL } ?: DEFAULT_ASR_MODEL,
                asrLanguage = prefs.getString(K_ASR_LANGUAGE, null)
                    ?.ifBlank { DEFAULT_ASR_LANGUAGE } ?: DEFAULT_ASR_LANGUAGE,
                // LLM
                llmProviderId = resolvedProviderId,
                llmBaseUrl = llmBaseUrl,
                llmApiKey = prefs.getString(K_LLM_API_KEY, "").orEmpty(),
                llmModel = llmModel,
                llmSupportsVision = prefs.getBoolean(K_LLM_SUPPORTS_VISION, false),
                // Vision fallback
                visionBaseUrl = prefs.getString(K_VISION_BASE_URL, "").orEmpty(),
                visionApiKey = prefs.getString(K_VISION_API_KEY, "").orEmpty(),
                visionModel = prefs.getString(K_VISION_MODEL, "").orEmpty(),
                visionFallbackMode = VisionFallbackMode.fromName(prefs.getString(K_VISION_FALLBACK_MODE, null)),
                // TTS
                ttsProvider = SoulTtsProvider.fromName(rawTtsProvider),
                mimoApiKey = prefs.getString(K_MIMO_API_KEY, "").orEmpty(),
                mimoVoice = preset,
                mimoStreamingPcm = prefs.getBoolean(K_MIMO_STREAMING_PCM, true),
                breezeBlueApiKey = prefs.getString(K_BREEZEBLUE_API_KEY, "").orEmpty(),
                breezeBlueVoiceId = prefs.getString(K_BREEZEBLUE_VOICE_ID, null)
                    ?.ifBlank { DEFAULT_BREEZEBLUE_VOICE_ID } ?: DEFAULT_BREEZEBLUE_VOICE_ID,
                breezeBlueModelId = prefs.getString(K_BREEZEBLUE_MODEL_ID, null)
                    ?.ifBlank { DEFAULT_BREEZEBLUE_MODEL_ID } ?: DEFAULT_BREEZEBLUE_MODEL_ID,
                breezeBlueLanguage = prefs.getString(K_BREEZEBLUE_LANGUAGE, null)
                    ?.ifBlank { DEFAULT_BREEZEBLUE_LANGUAGE } ?: DEFAULT_BREEZEBLUE_LANGUAGE,
                breezeBlueInstructions = prefs.getString(K_BREEZEBLUE_INSTRUCTIONS, "").orEmpty(),
                customTtsUrl = prefs.getString(K_CUSTOM_TTS_URL, "").orEmpty(),
                customTtsFormat = CustomTtsFormat.fromName(prefs.getString(K_CUSTOM_TTS_FORMAT, null)),
                customTtsApiKey = prefs.getString(K_CUSTOM_TTS_API_KEY, "").orEmpty(),
                customTtsModel = prefs.getString(K_CUSTOM_TTS_MODEL, null)
                    ?.ifBlank { DEFAULT_CUSTOM_TTS_MODEL } ?: DEFAULT_CUSTOM_TTS_MODEL,
                customTtsVoice = prefs.getString(K_CUSTOM_TTS_VOICE, null)
                    ?.ifBlank { DEFAULT_CUSTOM_TTS_VOICE } ?: DEFAULT_CUSTOM_TTS_VOICE,
                customTtsRefAudio = prefs.getString(K_CUSTOM_TTS_REF_AUDIO, "").orEmpty(),
                customTtsExtraJson = prefs.getString(K_CUSTOM_TTS_EXTRA_JSON, "").orEmpty(),
                // Memory / Diary / Emotion / Usage / Tools
                activePersonaId = prefs.getString(K_ACTIVE_PERSONA_ID, null)
                    ?.ifBlank { DEFAULT_PERSONA_ID } ?: DEFAULT_PERSONA_ID,
                memoryEnabled = prefs.getBoolean(K_MEMORY_ENABLED, true),
                memoryAutoExtract = prefs.getBoolean(K_MEMORY_AUTO_EXTRACT, true),
                nightlyDiaryEnabled = prefs.getBoolean(K_NIGHTLY_DIARY_ENABLED, true),
                nightlyDiaryHour = prefs.getInt(K_NIGHTLY_DIARY_HOUR, DEFAULT_NIGHTLY_DIARY_HOUR),
                emotionEnabled = prefs.getBoolean(K_EMOTION_ENABLED, true),
                emotionDrivesTts = prefs.getBoolean(K_EMOTION_DRIVES_TTS, true),
                weatherDefaultCity = prefs.getString(K_WEATHER_DEFAULT_CITY, "").orEmpty(),
                webSearchTavilyKey = prefs.getString(K_WEB_SEARCH_TAVILY_KEY, "").orEmpty(),
                tokensPerRiceBowl = prefs.getInt(K_TOKENS_PER_RICE_BOWL, DEFAULT_TOKENS_PER_RICE_BOWL),
                // Proactive
                proactiveEnabled = prefs.getBoolean(K_PROACTIVE_ENABLED, true),
                morningGreetingTime = prefs.getString(K_MORNING_GREETING_TIME, DEFAULT_MORNING_GREETING_TIME).orEmpty(),
                eveningGreetingTime = prefs.getString(K_EVENING_GREETING_TIME, DEFAULT_EVENING_GREETING_TIME).orEmpty(),
                idleChitChatEnabled = prefs.getBoolean(K_IDLE_CHIT_CHAT_ENABLED, true),
                dailyProactiveCap = prefs.getInt(K_DAILY_PROACTIVE_CAP, DEFAULT_DAILY_PROACTIVE_CAP),
                dndStartHour = prefs.getInt(K_DND_START_HOUR, DEFAULT_DND_START_HOUR),
                dndEndHour = prefs.getInt(K_DND_END_HOUR, DEFAULT_DND_END_HOUR),
                proactiveAutoListen = prefs.getBoolean(K_PROACTIVE_AUTO_LISTEN, true),
                requireWearForProactive = prefs.getBoolean(K_REQUIRE_WEAR_FOR_PROACTIVE, true),
                lowBatteryAlertThreshold = prefs.getInt(
                    K_LOW_BATTERY_ALERT_THRESHOLD,
                    DEFAULT_LOW_BATTERY_THRESHOLD,
                ),
                wearGreetingEnabled = prefs.getBoolean(K_WEAR_GREETING_ENABLED, true),
                rainAlertEnabled = prefs.getBoolean(K_RAIN_ALERT_ENABLED, true),
                // Optional PC plugin
                pcPluginEnabled = prefs.getBoolean(K_PC_PLUGIN_ENABLED, false),
                pcPluginUrl = prefs.getString(K_PC_PLUGIN_URL, "").orEmpty(),
                pcPluginToken = prefs.getString(K_PC_PLUGIN_TOKEN, "").orEmpty(),
                pcPluginName = prefs.getString(K_PC_PLUGIN_NAME, "").orEmpty(),
                pcSyncEnabled = prefs.getBoolean(K_PC_SYNC_ENABLED, true),
                pcLastSyncMs = prefs.getLong(K_PC_LAST_SYNC_MS, 0L),
            ).sanitized()
        }
    }
}
