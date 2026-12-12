package wtf.mahdi.glassesconnect.soul

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class SoulSettingsTest {
    private fun fakePrefs(backing: MutableMap<String, Any?> = linkedMapOf()): SharedPreferences {
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            val a = args ?: emptyArray()
            when (method.name) {
                "putString", "putBoolean", "putInt", "putLong", "putFloat", "putStringSet" -> {
                    val key = a[0] as String
                    val value = a[1]
                    if (value == null) backing.remove(key) else backing[key] = value
                    editor
                }
                "remove" -> {
                    backing.remove(a[0] as String)
                    editor
                }
                "clear" -> {
                    backing.clear()
                    editor
                }
                "commit" -> true
                "apply" -> null
                else -> editor
            }
        } as SharedPreferences.Editor

        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            val a = args ?: emptyArray()
            when (method.name) {
                "getString" -> (backing[a[0] as String] as? String) ?: a[1]
                "getBoolean" -> (backing[a[0] as String] as? Boolean) ?: a[1]
                "getInt" -> (backing[a[0] as String] as? Int) ?: a[1]
                "getLong" -> (backing[a[0] as String] as? Long) ?: a[1]
                "getFloat" -> (backing[a[0] as String] as? Float) ?: a[1]
                "contains" -> backing.containsKey(a[0] as String)
                "getAll" -> HashMap(backing)
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
    }

    @Test
    fun defaultsMatchGlassSoulV2Spec() {
        val fresh = SoulSettings.load(fakePrefs())

        // ASR defaults
        assertEquals("https://api.siliconflow.cn/v1", fresh.asrBaseUrl)
        assertEquals("", fresh.asrApiKey)
        assertEquals("FunAudioLLM/SenseVoiceSmall", fresh.asrModel)
        assertEquals("zh", fresh.asrLanguage)

        // LLM defaults (strictly 2 presets: DeepSeek + OpenAI-compat)
        assertEquals(SoulSettings.LLM_PROVIDER_DEEPSEEK, fresh.llmProviderId)
        assertEquals("https://api.deepseek.com/v1", fresh.llmBaseUrl)
        assertEquals("", fresh.llmApiKey)
        assertEquals("deepseek-chat", fresh.llmModel)
        assertFalse(fresh.llmSupportsVision)
        assertEquals(2, SoulSettings.LLM_PRESETS.size)
        assertEquals(
            listOf(SoulSettings.LLM_PROVIDER_DEEPSEEK, SoulSettings.LLM_PROVIDER_OPENAI_COMPAT),
            SoulSettings.LLM_PRESETS.map { it.id },
        )

        // Vision defaults (pure custom, blank model by default)
        assertEquals("", fresh.visionBaseUrl)
        assertEquals("", fresh.visionApiKey)
        assertEquals("", fresh.visionModel)
        assertEquals(VisionFallbackMode.DIRECT_PERSONA, fresh.visionFallbackMode)
        assertFalse(fresh.isVisionConfigured)

        // TTS defaults (strictly 4 providers: MIMO / BREEZEBLUE / CUSTOM_HTTP / ANDROID_TTS)
        assertEquals(
            listOf(
                SoulTtsProvider.MIMO,
                SoulTtsProvider.BREEZEBLUE,
                SoulTtsProvider.CUSTOM_HTTP,
                SoulTtsProvider.ANDROID_TTS,
            ),
            SoulTtsProvider.entries,
        )
        assertEquals(SoulTtsProvider.ANDROID_TTS, fresh.ttsProvider)
        assertTrue(fresh.isTtsConfigured)
        assertEquals("", fresh.mimoApiKey)
        assertEquals("mimo_default", fresh.mimoVoice)
        assertTrue(fresh.mimoStreamingPcm)
        assertEquals(
            listOf("mimo_default", "冰糖", "茉莉", "苏打", "白桦", "Mia", "Chloe"),
            SoulSettings.MIMO_PRESET_VOICES,
        )
        assertEquals("", fresh.breezeBlueVoiceId)
        assertEquals("breeze-tts-2", fresh.breezeBlueModelId)
        assertEquals("zh", fresh.breezeBlueLanguage)
        assertEquals("", fresh.breezeBlueInstructions)
        assertEquals(CustomTtsFormat.OPENAI_SPEECH, fresh.customTtsFormat)
        assertEquals("tts-1", fresh.customTtsModel)
        assertEquals("default", fresh.customTtsVoice)

        // Memory / Diary / Emotion / Usage defaults
        assertEquals("dafeiyu", fresh.activePersonaId)
        assertTrue(fresh.memoryEnabled)
        assertTrue(fresh.memoryAutoExtract)
        assertTrue(fresh.nightlyDiaryEnabled)
        assertEquals(23, fresh.nightlyDiaryHour)
        assertTrue(fresh.emotionEnabled)
        assertTrue(fresh.emotionDrivesTts)
        assertEquals("", fresh.weatherDefaultCity)
        assertEquals("", fresh.webSearchTavilyKey)
        assertEquals(10_000, fresh.tokensPerRiceBowl)

        // Proactive defaults
        assertTrue(fresh.proactiveEnabled)
        assertEquals("08:30", fresh.morningGreetingTime)
        assertEquals("22:30", fresh.eveningGreetingTime)
        assertTrue(fresh.idleChitChatEnabled)
        assertEquals(4, fresh.dailyProactiveCap)
        assertEquals(23, fresh.dndStartHour)
        assertEquals(7, fresh.dndEndHour)
        assertTrue(fresh.proactiveAutoListen)
        assertTrue(fresh.requireWearForProactive)
        assertEquals(15, fresh.lowBatteryAlertThreshold)
        assertTrue(fresh.wearGreetingEnabled)
        assertTrue(fresh.rainAlertEnabled)

        // Optional PC plugin defaults
        assertFalse(fresh.pcPluginEnabled)
        assertEquals("", fresh.pcPluginUrl)
        assertEquals("", fresh.pcPluginToken)
        assertEquals("", fresh.pcPluginName)
        assertTrue(fresh.pcSyncEnabled)
        assertEquals(0L, fresh.pcLastSyncMs)
        assertFalse(fresh.isPcPluginConfigured)
    }

    @Test
    fun breezeBlueRequiresUserVoiceOrPersonaOverride() {
        val base = SoulSettings(ttsProvider = SoulTtsProvider.BREEZEBLUE, breezeBlueApiKey = "example")
        assertFalse(base.isTtsConfigured)
        assertFalse(base.hasBreezeBlueVoice(" "))
        assertTrue(base.hasBreezeBlueVoice("example-persona"))
        assertTrue(base.copy(breezeBlueVoiceId = "example-global").isTtsConfigured)
        assertFalse(base.copy(breezeBlueApiKey = "").hasBreezeBlueVoice("example-persona"))
    }

    @Test
    fun saveAndLoadRoundTripsEveryV2Field() {
        val prefs = fakePrefs()
        val custom = SoulSettings(
            asrBaseUrl = "https://api.groq.com/openai/v1",
            asrApiKey = "gsk-asr-123",
            asrModel = "whisper-large-v3-turbo",
            asrLanguage = "en",
            llmProviderId = SoulSettings.LLM_PROVIDER_OPENAI_COMPAT,
            llmBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            llmApiKey = "sk-llm-456",
            llmModel = "qwen-vl-plus",
            llmSupportsVision = true,
            visionBaseUrl = "https://api.openai.com/v1",
            visionApiKey = "sk-vis-789",
            visionModel = "gpt-4o-mini",
            visionFallbackMode = VisionFallbackMode.DESCRIBE_THEN_PERSONA,
            ttsProvider = SoulTtsProvider.MIMO,
            mimoApiKey = "mimo-key-99",
            mimoVoice = "茉莉",
            mimoStreamingPcm = false,
            breezeBlueApiKey = "bb-key-1",
            breezeBlueVoiceId = "voc_custom_voice",
            breezeBlueModelId = "breeze-tts-2-pro",
            breezeBlueLanguage = "en",
            breezeBlueInstructions = "温柔轻快",
            customTtsUrl = "http://192.168.1.9:9880/tts",
            customTtsFormat = CustomTtsFormat.GPTSOVITS,
            customTtsApiKey = "tts-tok",
            customTtsModel = "sovits-v2",
            customTtsVoice = "dafeiyu",
            customTtsRefAudio = "/ref/sample.wav",
            customTtsExtraJson = """{"speed":1.05}""",
            activePersonaId = "assistant_min",
            memoryEnabled = false,
            memoryAutoExtract = false,
            nightlyDiaryEnabled = false,
            nightlyDiaryHour = 22,
            emotionEnabled = false,
            emotionDrivesTts = false,
            weatherDefaultCity = "上海",
            webSearchTavilyKey = "tvly-xyz",
            tokensPerRiceBowl = 25_000,
            proactiveEnabled = false,
            morningGreetingTime = "7:05",
            eveningGreetingTime = "21:45",
            idleChitChatEnabled = false,
            dailyProactiveCap = 8,
            dndStartHour = 22,
            dndEndHour = 8,
            proactiveAutoListen = false,
            requireWearForProactive = false,
            lowBatteryAlertThreshold = 20,
            wearGreetingEnabled = false,
            rainAlertEnabled = false,
            pcPluginEnabled = true,
            pcPluginUrl = "http://192.168.1.20:8765/",
            pcPluginToken = "pc-secret-token",
            pcPluginName = "Workstation-PC",
            pcSyncEnabled = false,
            pcLastSyncMs = 1_765_432_100_000L,
        )

        custom.save(prefs)
        val loaded = SoulSettings.load(prefs)

        assertEquals(custom.copy(morningGreetingTime = "07:05"), loaded)
        assertTrue(loaded.isPcPluginConfigured)
        assertEquals("http://192.168.1.20:8765", loaded.normalizedPcPluginUrl)
        assertTrue(loaded.isStandaloneReady)
        assertTrue(loaded.isTtsConfigured)
    }

    @Test
    fun migratesLegacyAzureAndAssistantModeAndAutoDetectsOpenAiCompatLlm() {
        val backing = linkedMapOf<String, Any?>(
            "soul_assistant_mode" to "LEGACY_GATEWAY",
            "soul_tts_provider" to "azure",
            "soul_azure_key" to "az-old-secret",
            "soul_azure_region" to "eastasia",
            "soul_azure_voice" to "zh-CN-XiaoxiaoNeural",
            "soul_azure_rate" to "+5%",
            // Legacy non-DeepSeek LLM (no soul_llm_provider_id saved yet!)
            "soul_llm_base_url" to "https://openrouter.ai/api/v1",
            "soul_llm_api_key" to "or-keep-my-key",
            "soul_llm_model" to "anthropic/claude-3.7-sonnet",
            "soul_llm_supports_vision" to true,
        )
        val loaded = SoulSettings.load(fakePrefs(backing))

        // Legacy Azure migrates cleanly to ANDROID_TTS and scrubs all soul_azure_* & soul_assistant_mode keys
        assertEquals(SoulTtsProvider.ANDROID_TTS, loaded.ttsProvider)
        assertEquals(SoulTtsProvider.ANDROID_TTS, SoulTtsProvider.fromName("AZURE"))
        assertEquals(SoulTtsProvider.ANDROID_TTS, SoulTtsProvider.fromName("azure"))
        assertFalse(backing.containsKey("soul_assistant_mode"))
        assertFalse(backing.containsKey("soul_azure_key"))
        assertFalse(backing.containsKey("soul_azure_region"))
        assertFalse(backing.containsKey("soul_azure_voice"))
        assertFalse(backing.containsKey("soul_azure_rate"))
        assertEquals(SoulTtsProvider.ANDROID_TTS.name, backing["soul_tts_provider"])

        // Existing non-DeepSeek LLM config is auto-detected as openai_compat WITHOUT losing URL/Key/Model
        assertEquals(SoulSettings.LLM_PROVIDER_OPENAI_COMPAT, loaded.llmProviderId)
        assertEquals("https://openrouter.ai/api/v1", loaded.llmBaseUrl)
        assertEquals("or-keep-my-key", loaded.llmApiKey)
        assertEquals("anthropic/claude-3.7-sonnet", loaded.llmModel)
        assertTrue(loaded.llmSupportsVision)
    }

    @Test
    fun switchLlmProviderAndBaseUrlChangePreventCrossHostKeyLeak() {
        val deepseek = SoulSettings(
            llmProviderId = SoulSettings.LLM_PROVIDER_DEEPSEEK,
            llmBaseUrl = "https://api.deepseek.com/v1",
            llmApiKey = "sk-deepseek-secret",
            llmModel = "deepseek-chat",
        )
        // Switching DeepSeek -> OpenAI-compat clears DeepSeek API key so it cannot leak to another host
        val switchedToCompat = deepseek.switchLlmProvider(SoulSettings.LLM_PROVIDER_OPENAI_COMPAT)
        assertEquals(SoulSettings.LLM_PROVIDER_OPENAI_COMPAT, switchedToCompat.llmProviderId)
        assertEquals("", switchedToCompat.llmApiKey)
        assertEquals("", switchedToCompat.llmBaseUrl)
        assertEquals("", switchedToCompat.llmModel)

        // Changing origin via withLlmBaseUrlSafe clears API key; keeping same origin preserves API key
        val compatWithKey = switchedToCompat.copy(
            llmBaseUrl = "https://api.openai.com/v1",
            llmApiKey = "sk-openai-123",
            llmModel = "gpt-4o-mini",
        )
        val sameOriginEdit = compatWithKey.withLlmBaseUrlSafe("https://api.openai.com/v1/")
        assertEquals("sk-openai-123", sameOriginEdit.llmApiKey)

        val crossHostEdit = compatWithKey.withLlmBaseUrlSafe("https://api.moonshot.cn/v1")
        assertEquals("", crossHostEdit.llmApiKey)
        assertEquals("https://api.moonshot.cn/v1", crossHostEdit.llmBaseUrl)

        // Switching back to DeepSeek from OpenAI-compat clears the OpenAI key and restores DeepSeek defaults
        val backToDeepSeek = compatWithKey.switchLlmProvider(SoulSettings.LLM_PROVIDER_DEEPSEEK)
        assertEquals(SoulSettings.LLM_PROVIDER_DEEPSEEK, backToDeepSeek.llmProviderId)
        assertEquals(SoulSettings.DEFAULT_LLM_BASE_URL, backToDeepSeek.llmBaseUrl)
        assertEquals(SoulSettings.DEFAULT_LLM_MODEL, backToDeepSeek.llmModel)
        assertEquals("", backToDeepSeek.llmApiKey)
        assertFalse(backToDeepSeek.llmSupportsVision)
    }

    @Test
    fun clearingOrPartiallyEditingAnEndpointDropsThePreviousCredential() {
        val current = SoulSettings(llmBaseUrl = "https://one.example/v1", llmApiKey = "old")
        for (intermediate in listOf("", "https://", "invalid")) {
            val edited = current.withLlmBaseUrlSafe(intermediate).withLlmBaseUrlSafe("https://two.example/v1")
            assertEquals("", edited.llmApiKey)
        }
    }

    @Test
    fun endpointEditsRetainKeysOnlyForSameOriginAndTrackImplicitVisionChanges() {
        val old = "https://one.example/v1"
        assertEquals("key", SoulSettings.credentialAfterUrlEdit(old, "https://ONE.example:443/v2", "key"))
        for (next in listOf("http://one.example", "https://one.example:8765", "https://two.example")) {
            assertEquals("", SoulSettings.credentialAfterUrlEdit(old, next, "key"))
        }
        val settings = SoulSettings(
            llmBaseUrl = old, llmSupportsVision = true, asrBaseUrl = "https://two.example/v1",
            asrApiKey = "", visionBaseUrl = "", visionApiKey = "vision",
        )
        val withAsr = settings.copy(asrApiKey = "asr")
        assertEquals(old, settings.fallbackVisionBaseUrl)
        assertEquals(withAsr.asrBaseUrl, withAsr.fallbackVisionBaseUrl)
        assertEquals("", SoulSettings.credentialAfterUrlEdit(
            settings.fallbackVisionBaseUrl, withAsr.fallbackVisionBaseUrl, settings.visionApiKey,
        ))
    }

    @Test
    fun clampsOutOfRangeNumericValuesAndInvalidEnumsOrTimes() {
        val backing = linkedMapOf<String, Any?>(
            "soul_vision_fallback_mode" to "describe_then_persona",
            "soul_tts_provider" to "OPENAI_HTTP",
            "soul_mimo_voice_mode" to "VOICE_DESIGN",
            "soul_custom_tts_format" to "fish_speech",
            "soul_nightly_diary_hour" to 99,
            "soul_tokens_per_rice_bowl" to 5,
            "soul_morning_greeting_time" to "25:99",
            "soul_evening_greeting_time" to "not-a-time",
            "soul_daily_proactive_cap" to -4,
            "soul_dnd_start_hour" to -1,
            "soul_dnd_end_hour" to 30,
            "soul_low_battery_alert_threshold" to 90,
            "soul_pc_last_sync_ms" to -100L,
        )

        val loaded = SoulSettings.load(fakePrefs(backing))
        assertEquals(VisionFallbackMode.DESCRIBE_THEN_PERSONA, loaded.visionFallbackMode)
        assertEquals(SoulTtsProvider.CUSTOM_HTTP, loaded.ttsProvider)
        assertEquals("mimo_default", loaded.mimoVoice)
        assertEquals(CustomTtsFormat.FISH_SPEECH, loaded.customTtsFormat)
        assertEquals(23, loaded.nightlyDiaryHour)
        assertEquals(SoulSettings.MIN_TOKENS_PER_RICE_BOWL, loaded.tokensPerRiceBowl)
        assertEquals(SoulSettings.DEFAULT_MORNING_GREETING_TIME, loaded.morningGreetingTime)
        assertEquals(SoulSettings.DEFAULT_EVENING_GREETING_TIME, loaded.eveningGreetingTime)
        assertEquals(0, loaded.dailyProactiveCap)
        assertEquals(0, loaded.dndStartHour)
        assertEquals(23, loaded.dndEndHour)
        assertEquals(SoulSettings.MAX_LOW_BATTERY_THRESHOLD, loaded.lowBatteryAlertThreshold)
        assertEquals(0L, loaded.pcLastSyncMs)
    }

    @Test
    fun serviceSwitchesKeepIndependentVoicePreferencesAndDoNotRemigrateExplicitBingtang() {
        val prefs = fakePrefs()
        val draft = SoulSettings.load(prefs).copy(
            mimoApiKey = "mi-test",
            mimoVoice = "冰糖", mimoStreamingPcm = false, breezeBlueApiKey = "bb-test",
            customTtsUrl = "https://example.test/speech", customTtsApiKey = "custom-test",
            customTtsVoice = "vv", breezeBlueVoiceId = "custom-bb",
        )
        for (service in listOf(SoulTtsProvider.MIMO, SoulTtsProvider.BREEZEBLUE,
            SoulTtsProvider.CUSTOM_HTTP, SoulTtsProvider.ANDROID_TTS, SoulTtsProvider.MIMO)) {
            draft.copy(ttsProvider = service).save(prefs)
            val loaded = SoulSettings.load(prefs)
            assertEquals(service, loaded.ttsProvider)
            assertEquals("冰糖", loaded.mimoVoice)
            assertFalse(loaded.mimoStreamingPcm)
            assertEquals("mi-test", loaded.mimoApiKey)
            assertEquals("bb-test", loaded.breezeBlueApiKey)
            assertEquals("custom-test", loaded.customTtsApiKey)
            assertEquals("vv", loaded.customTtsVoice)
            assertEquals("custom-bb", loaded.breezeBlueVoiceId)
        }
        SoulSettings.load(prefs).copy(mimoVoice = "茉莉").save(prefs)
        assertEquals("茉莉", SoulSettings.load(prefs).mimoVoice)
        assertFalse(SoulSettings.load(prefs).mimoStreamingPcm)
    }

    @Test
    fun mimoUpgradesOldDesignWithoutRestoringItsInactivePreset() {
        for (mode in listOf("VOICE_DESIGN", "voice_design", "PRESET")) {
            val backing = linkedMapOf<String, Any?>(
                "soul_mimo_voice_mode" to mode,
                "soul_mimo_voice" to "冰糖",
                "soul_mimo_voice_design_prompt" to "旧声线",
                "soul_mimo_style_instructions" to "旧风格",
                "soul_mimo_streaming_pcm" to false,
            )
            val prefs = fakePrefs(backing)
            repeat(2) {
                val settings = SoulSettings.load(prefs)
                assertEquals(if (mode == "PRESET") "冰糖" else "mimo_default", settings.mimoVoice)
                assertFalse(settings.mimoStreamingPcm)
            }
            assertFalse(prefs.contains("soul_mimo_voice_mode"))
            assertFalse(prefs.contains("soul_mimo_voice_design_prompt"))
            assertFalse(prefs.contains("soul_mimo_style_instructions"))
        }
    }

    @Test
    fun mimoRequiresKeyAndFallsBackToOfficialDefault() {
        val settings = SoulSettings(ttsProvider = SoulTtsProvider.MIMO, mimoApiKey = "mi-test")
        assertFalse(settings.copy(mimoApiKey = " ").isTtsConfigured)
        for (value in listOf("", "  ", "unknown")) {
            val clean = settings.copy(mimoVoice = value).sanitized()
            assertTrue(clean.isTtsConfigured)
            assertEquals("mimo_default", clean.mimoVoice)
        }
    }

    @Test
    fun visionFallbackResolutionAndReuseLabelsAreConsistent() {
        // Blank visionModel by default -> isVisionConfigured is false until user sets a visionModel or enables llmSupportsVision
        val blankVision = SoulSettings(
            asrBaseUrl = "https://api.siliconflow.cn/v1",
            asrApiKey = "sf-key",
            llmBaseUrl = "https://api.deepseek.com/v1",
            llmApiKey = "ds-key",
            llmSupportsVision = false,
            visionModel = "",
        )
        assertEquals("https://api.siliconflow.cn/v1", blankVision.effectiveVisionBaseUrl)
        assertEquals("sf-key", blankVision.effectiveVisionApiKey)
        assertEquals("", blankVision.effectiveVisionModel)
        assertFalse(blankVision.isVisionConfigured)
        assertTrue(blankVision.visionReuseSourceLabel().contains("ASR"))

        // Filling custom visionModel reuses same-origin ASR endpoint & key cleanly
        val customModelReuseAsr = blankVision.copy(visionModel = "Qwen/Qwen2.5-VL-7B-Instruct")
        assertEquals("https://api.siliconflow.cn/v1", customModelReuseAsr.effectiveVisionBaseUrl)
        assertEquals("sf-key", customModelReuseAsr.effectiveVisionApiKey)
        assertEquals("Qwen/Qwen2.5-VL-7B-Instruct", customModelReuseAsr.effectiveVisionModel)
        assertTrue(customModelReuseAsr.isVisionConfigured)

        // Native multimodal LLM routes vision directly to primary LLM, overriding stale vision fallback fields
        val multimodal = customModelReuseAsr.copy(
            llmSupportsVision = true,
            llmBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            llmApiKey = "qwen-key",
            llmModel = "qwen-vl-plus",
            visionBaseUrl = "https://stale.example.com/v1",
            visionApiKey = "stale-vis-key",
            visionModel = "stale-vl-model",
        )
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", multimodal.effectiveVisionBaseUrl)
        assertEquals("qwen-key", multimodal.effectiveVisionApiKey)
        assertEquals("qwen-vl-plus", multimodal.effectiveVisionModel)
        assertTrue(multimodal.isVisionConfigured)
        assertTrue(multimodal.visionReuseSourceLabel().contains("原生识图"))

        // Blank visionBaseUrl + blank asrApiKey must NOT cross-wire llmApiKey to SiliconFlow asrBaseUrl
        val noAsrKey = SoulSettings(
            asrBaseUrl = "https://api.siliconflow.cn/v1",
            asrApiKey = "",
            llmBaseUrl = "https://api.deepseek.com/v1",
            llmApiKey = "ds-key",
            llmSupportsVision = false,
            visionModel = "custom-vl",
        )
        assertEquals("https://api.deepseek.com/v1", noAsrKey.effectiveVisionBaseUrl)
        assertEquals("ds-key", noAsrKey.effectiveVisionApiKey)
        assertTrue(noAsrKey.visionReuseSourceLabel().contains("LLM"))

        // Third-party visionBaseUrl with blank visionApiKey must NOT leak llmApiKey or asrApiKey
        val thirdPartyNoKey = SoulSettings(
            asrBaseUrl = "https://api.siliconflow.cn/v1",
            asrApiKey = "sf-key",
            llmBaseUrl = "https://api.deepseek.com/v1",
            llmApiKey = "ds-key",
            llmSupportsVision = false,
            visionBaseUrl = "https://api.openai.com/v1",
            visionApiKey = "",
            visionModel = "gpt-4o-mini",
        )
        assertEquals("https://api.openai.com/v1", thirdPartyNoKey.effectiveVisionBaseUrl)
        assertEquals("", thirdPartyNoKey.effectiveVisionApiKey)
        assertFalse(thirdPartyNoKey.isVisionConfigured)
        assertTrue(thirdPartyNoKey.visionReuseSourceLabel().contains("API Key"))

        // Explicit visionApiKey wins over matching provider key when llmSupportsVision == false
        val explicitVisionKey = thirdPartyNoKey.copy(visionApiKey = "sk-openai-vis")
        assertEquals("https://api.openai.com/v1", explicitVisionKey.effectiveVisionBaseUrl)
        assertEquals("sk-openai-vis", explicitVisionKey.effectiveVisionApiKey)
        assertTrue(explicitVisionKey.isVisionConfigured)
        assertTrue(explicitVisionKey.visionReuseSourceLabel().contains("独立"))

        // Same provider for ASR and LLM where only llmApiKey is set falls through to llmApiKey
        val sharedHostLlmOnly = SoulSettings(
            asrBaseUrl = "https://api.siliconflow.cn/v1",
            asrApiKey = "",
            llmBaseUrl = "https://api.siliconflow.cn/v1/",
            llmApiKey = "sf-llm-only",
            llmSupportsVision = false,
            visionBaseUrl = "https://API.SILICONFLOW.CN/v1",
            visionApiKey = "",
            visionModel = "Qwen/Qwen2.5-VL-7B-Instruct",
        )
        assertEquals("https://API.SILICONFLOW.CN/v1", sharedHostLlmOnly.effectiveVisionBaseUrl)
        assertEquals("sf-llm-only", sharedHostLlmOnly.effectiveVisionApiKey)
        assertTrue(sharedHostLlmOnly.isVisionConfigured)

        // Built-in presets include expected defaults
        assertTrue(SoulSettings.ASR_PRESETS.any { it.baseUrl == SoulSettings.DEFAULT_ASR_BASE_URL })
        assertTrue(SoulSettings.LLM_PRESETS.any { it.baseUrl == SoulSettings.DEFAULT_LLM_BASE_URL })

        // parseHourMinute edge checks
        assertEquals(8 to 30, SoulSettings.parseHourMinute("08:30"))
        assertNull(SoulSettings.parseHourMinute("24:00"))
        assertNull(SoulSettings.parseHourMinute("abc"))
    }
}
