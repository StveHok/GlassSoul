package wtf.mahdi.glassesconnect.ai

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class AiSettingsTest {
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
        val fresh = AiSettings.load(fakePrefs())
        assertTrue(fresh.uploadCueEnabled)
        assertEquals(1_000, fresh.vadEndSilenceMs)
        assertTrue(fresh.templeTapSendEnabled)
        assertTrue(fresh.continuousChatEnabled)
        assertEquals(5, fresh.followUpTimeoutS)
    }

    @Test
    fun saveAndLoadPersistsVoiceInteractionFields() {
        val prefs = fakePrefs()
        val custom = AiSettings(
            uploadCueEnabled = false,
            vadEndSilenceMs = 1_500,
            templeTapSendEnabled = false,
            continuousChatEnabled = false,
            followUpTimeoutS = 8,
        )
        custom.save(prefs)
        val loaded = AiSettings.load(prefs)
        assertFalse(loaded.uploadCueEnabled)
        assertEquals(1_500, loaded.vadEndSilenceMs)
        assertFalse(loaded.templeTapSendEnabled)
        assertFalse(loaded.continuousChatEnabled)
        assertEquals(8, loaded.followUpTimeoutS)
    }

    @Test
    fun loadClearsLegacyGatewayAndUnusedV1Preferences() {
        val backing = linkedMapOf<String, Any?>(
            "gateway_url" to "https://legacy-gw.example.com:18443",
            "gateway_token" to "legacy-tok-secret",
            "ai_streaming_reply" to false,
            "ai_vision_model" to "gemini-2.5-flash",
            "ai_vad_end_silence_ms" to 1_300,
            "gemini_key" to "keep-gemini-live-key",
        )
        val loaded = AiSettings.load(fakePrefs(backing))
        assertEquals(1_300, loaded.vadEndSilenceMs)

        assertFalse(backing.containsKey("gemini_key"))
        // Legacy gateway & v1-only keys MUST be removed automatically on load
        assertFalse(backing.containsKey("gateway_url"))
        assertFalse(backing.containsKey("gateway_token"))
        assertFalse(backing.containsKey("ai_streaming_reply"))
        assertFalse(backing.containsKey("ai_vision_model"))
    }

    @Test
    fun loadClampsOutOfRangeSliderValues() {
        val backing = linkedMapOf<String, Any?>(
            "ai_vad_end_silence_ms" to 200,
            "ai_follow_up_timeout_s" to 99,
        )
        val loadedLowHigh = AiSettings.load(fakePrefs(backing))
        assertEquals(AiSettings.MIN_VAD_END_SILENCE_MS, loadedLowHigh.vadEndSilenceMs)
        assertEquals(AiSettings.MAX_FOLLOW_UP_TIMEOUT_S, loadedLowHigh.followUpTimeoutS)

        val backing2 = linkedMapOf<String, Any?>(
            "ai_vad_end_silence_ms" to 9_999,
            "ai_follow_up_timeout_s" to 1,
        )
        val loadedHighLow = AiSettings.load(fakePrefs(backing2))
        assertEquals(AiSettings.MAX_VAD_END_SILENCE_MS, loadedHighLow.vadEndSilenceMs)
        assertEquals(AiSettings.MIN_FOLLOW_UP_TIMEOUT_S, loadedHighLow.followUpTimeoutS)
    }
}
