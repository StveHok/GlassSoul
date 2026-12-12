package wtf.mahdi.glassesconnect.ai

import android.content.SharedPreferences

/**
 * Primary GlassSoul dialogue, ASR, vision, and TTS are configured in [wtf.mahdi.glassesconnect.soul.SoulSettings].
 */
data class AiSettings(
    /** Play 0.1s soft cue when submitting audio and low cue when exiting continuous chat. */
    val uploadCueEnabled: Boolean = true,
    /** VAD silence duration (ms) before ending speech and submitting, 700..2000 ms. */
    val vadEndSilenceMs: Int = DEFAULT_VAD_END_SILENCE_MS,
    /** Tap glasses temple (cmd=2) during listening to submit speech immediately. */
    val templeTapSendEnabled: Boolean = true,
    /** Automatically reopen glasses mic after each reply for hands-free follow-ups. */
    val continuousChatEnabled: Boolean = true,
    /** Silence duration (seconds) before silently exiting continuous chat follow-up listening, 3..12 s. */
    val followUpTimeoutS: Int = DEFAULT_FOLLOW_UP_TIMEOUT_S,
) {
    fun save(prefs: SharedPreferences) = prefs.edit()
        .putBoolean(K_UPLOAD_CUE, uploadCueEnabled)
        .putInt(K_VAD_END_SILENCE_MS, vadEndSilenceMs.coerceIn(MIN_VAD_END_SILENCE_MS, MAX_VAD_END_SILENCE_MS))
        .putBoolean(K_TEMPLE_TAP_SEND, templeTapSendEnabled)
        .putBoolean(K_CONTINUOUS_CHAT, continuousChatEnabled)
        .putInt(K_FOLLOW_UP_TIMEOUT_S, followUpTimeoutS.coerceIn(MIN_FOLLOW_UP_TIMEOUT_S, MAX_FOLLOW_UP_TIMEOUT_S))
        .remove(K_LEGACY_GW_URL)
        .remove(K_LEGACY_GW_TOKEN)
        .remove(K_LEGACY_STREAMING_REPLY)
        .remove(K_LEGACY_VISION)
        .apply()

    companion object {
        const val DEFAULT_VAD_END_SILENCE_MS = 1_000
        const val MIN_VAD_END_SILENCE_MS = 700
        const val MAX_VAD_END_SILENCE_MS = 2_000

        const val DEFAULT_FOLLOW_UP_TIMEOUT_S = 5
        const val MIN_FOLLOW_UP_TIMEOUT_S = 3
        const val MAX_FOLLOW_UP_TIMEOUT_S = 12

        private const val K_UPLOAD_CUE = "ai_upload_cue"
        private const val K_VAD_END_SILENCE_MS = "ai_vad_end_silence_ms"
        private const val K_TEMPLE_TAP_SEND = "ai_temple_tap_send"
        private const val K_CONTINUOUS_CHAT = "ai_continuous_chat"
        private const val K_FOLLOW_UP_TIMEOUT_S = "ai_follow_up_timeout_s"

        // Deprecated v1 keys cleaned automatically on load/save
        private const val K_LEGACY_GW_URL = "gateway_url"
        private const val K_LEGACY_GW_TOKEN = "gateway_token"
        private const val K_LEGACY_STREAMING_REPLY = "ai_streaming_reply"
        private const val K_LEGACY_VISION = "ai_vision_model"

        fun load(prefs: SharedPreferences): AiSettings {
            val retired = listOf("gemini_key", "ai_live_model", "ai_voice", "ai_language", "ai_instructions", "translate_target")
            if (retired.any(prefs::contains)) {
                prefs.edit().apply { retired.forEach { remove(it) } }.apply()
            }
            if (prefs.contains(K_LEGACY_GW_URL) ||
                prefs.contains(K_LEGACY_GW_TOKEN) ||
                prefs.contains(K_LEGACY_STREAMING_REPLY) ||
                prefs.contains(K_LEGACY_VISION)
            ) {
                prefs.edit()
                    .remove(K_LEGACY_GW_URL)
                    .remove(K_LEGACY_GW_TOKEN)
                    .remove(K_LEGACY_STREAMING_REPLY)
                    .remove(K_LEGACY_VISION)
                    .apply()
            }
            return AiSettings(
                uploadCueEnabled = prefs.getBoolean(K_UPLOAD_CUE, true),
                vadEndSilenceMs = prefs.getInt(K_VAD_END_SILENCE_MS, DEFAULT_VAD_END_SILENCE_MS)
                    .coerceIn(MIN_VAD_END_SILENCE_MS, MAX_VAD_END_SILENCE_MS),
                templeTapSendEnabled = prefs.getBoolean(K_TEMPLE_TAP_SEND, true),
                continuousChatEnabled = prefs.getBoolean(K_CONTINUOUS_CHAT, true),
                followUpTimeoutS = prefs.getInt(K_FOLLOW_UP_TIMEOUT_S, DEFAULT_FOLLOW_UP_TIMEOUT_S)
                    .coerceIn(MIN_FOLLOW_UP_TIMEOUT_S, MAX_FOLLOW_UP_TIMEOUT_S),
            )
        }
    }
}
