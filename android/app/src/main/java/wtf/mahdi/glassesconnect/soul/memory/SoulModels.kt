package wtf.mahdi.glassesconnect.soul.memory

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Pure-Kotlin timestamp, UUID, ID-validation, and JSON helpers compatible with Android API 24+ and JVM tests.
 */
object SoulModelUtils {
    private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")
    private val SAFE_VISUAL_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$")
    private val ISO_TZ_COLON_REGEX = Regex("([+-]\\d{2}):(\\d{2})$")
    private val WINDOWS_RESERVED_NAMES: Set<String> = buildSet {
        add("con")
        add("prn")
        add("aux")
        add("nul")
        for (i in 1..9) {
            add("com$i")
            add("lpt$i")
        }
    }

    fun newUuid(): String = UUID.randomUUID().toString()

    fun validatePersonaId(id: String): String {
        val cleaned = id.trim()
        require(cleaned.isNotEmpty() && SAFE_ID_REGEX.matches(cleaned)) {
            "Invalid persona id: '$id'"
        }
        require(cleaned.lowercase(Locale.US) !in WINDOWS_RESERVED_NAMES) {
            "Reserved persona id: '$id'"
        }
        return cleaned
    }

    fun validateVisualId(id: String): String {
        val cleaned = id.trim()
        require(cleaned.isNotEmpty() && SAFE_VISUAL_ID_REGEX.matches(cleaned)) {
            "Invalid visual id: '$id'"
        }
        require(cleaned.lowercase(Locale.US) !in WINDOWS_RESERVED_NAMES) {
            "Reserved visual id: '$id'"
        }
        return cleaned
    }

    fun formatUtcIso(ms: Long): String {
        if (ms <= 0L) return ""
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date(ms))
    }

    fun formatLocalDateTime(ms: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        if (ms <= 0L) return ""
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            this.timeZone = timeZone
        }
        return sdf.format(Date(ms))
    }

    fun formatLocalShortDateTime(ms: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        if (ms <= 0L) return ""
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            this.timeZone = timeZone
        }
        return sdf.format(Date(ms))
    }

    fun formatLocalDate(ms: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            this.timeZone = timeZone
        }
        return sdf.format(Date(ms))
    }

    fun localDayRangeMs(nowMs: Long, timeZone: TimeZone = TimeZone.getDefault()): Pair<Long, Long> {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        cal.add(Calendar.DAY_OF_MONTH, 1)
        val end = cal.timeInMillis - 1L
        return start to end
    }

    fun previousDateStr(dateStr: String, timeZone: TimeZone = TimeZone.getDefault()): String? {
        val cleaned = dateStr.trim()
        if (cleaned.length != 10) return null
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            isLenient = false
            this.timeZone = timeZone
        }
        val parsed = runCatching { sdf.parse(cleaned) }.getOrNull() ?: return null
        val cal = Calendar.getInstance(timeZone).apply {
            time = parsed
            add(Calendar.DAY_OF_MONTH, -1)
        }
        return sdf.format(cal.time)
    }

    fun weekdayZh(ms: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = ms }
        return when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "周一"
            Calendar.TUESDAY -> "周二"
            Calendar.WEDNESDAY -> "周三"
            Calendar.THURSDAY -> "周四"
            Calendar.FRIDAY -> "周五"
            Calendar.SATURDAY -> "周六"
            else -> "周日"
        }
    }

    fun parseTimestampToUtcMs(
        raw: String?,
        fallbackMs: Long = 0L,
        defaultZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return fallbackMs
        text.toLongOrNull()?.let { numeric ->
            return if (numeric > 10_000_000_000L) numeric else numeric * 1000L
        }

        // Normalize trailing ISO offset "+08:00" -> "+0800" and strip fractional seconds if present.
        val withoutFractional = text.replace(Regex("\\.\\d+(?=[Zz+-]|$)"), "")
        val normalized = when {
            withoutFractional.endsWith("Z", ignoreCase = true) ->
                withoutFractional.dropLast(1) + "+0000"
            ISO_TZ_COLON_REGEX.containsMatchIn(withoutFractional) ->
                ISO_TZ_COLON_REGEX.replace(withoutFractional, "$1$2")
            else -> withoutFractional
        }

        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ssZ" to TimeZone.getTimeZone("UTC"),
            "yyyy-MM-dd HH:mm:ssZ" to TimeZone.getTimeZone("UTC"),
            "yyyy-MM-dd'T'HH:mm:ss" to defaultZone,
            "yyyy-MM-dd HH:mm:ss" to defaultZone,
            "yyyy-MM-dd'T'HH:mm" to defaultZone,
            "yyyy-MM-dd HH:mm" to defaultZone,
        )
        for ((pattern, tz) in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = tz
                }.parse(normalized)
            }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return fallbackMs
    }

    fun stringListToJsonArray(items: List<String>): JSONArray {
        val arr = JSONArray()
        for (item in items) {
            val cleaned = item.trim()
            if (cleaned.isNotEmpty()) arr.put(cleaned)
        }
        return arr
    }

    fun stringListToJsonString(items: List<String>): String = stringListToJsonArray(items).toString()

    fun parseStringList(raw: Any?): List<String> {
        return when (raw) {
            null, JSONObject.NULL -> emptyList()
            is JSONArray -> buildList {
                for (i in 0 until raw.length()) {
                    val v = raw.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
            is List<*> -> raw.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return emptyList()
                if (trimmed.startsWith("[")) {
                    val parsed = runCatching { JSONArray(trimmed) }.getOrNull()
                    if (parsed != null) return parseStringList(parsed)
                }
                trimmed.split(Regex("[,，\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
            }
            else -> emptyList()
        }
    }

    fun parseJsonObjectString(raw: Any?): String {
        return when (raw) {
            null, JSONObject.NULL -> "{}"
            is JSONObject -> raw.toString()
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) "{}"
                else runCatching { JSONObject(trimmed).toString() }.getOrDefault("{}")
            }
            else -> "{}"
        }
    }

    fun toJsonObjectOrEmpty(rawJson: String): JSONObject {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return JSONObject()
        return runCatching { JSONObject(trimmed) }.getOrDefault(JSONObject())
    }

    fun optNullableLong(json: JSONObject, key: String): Long? {
        if (!json.has(key) || json.isNull(key)) return null
        val raw = json.opt(key) ?: return null
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
    }

    fun optNullableString(json: JSONObject, key: String): String? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.optString(key, "").trim().takeIf { it.isNotEmpty() }
    }
}

/**
 * Synced persona profile (compatible with both Android SQLite and PC `/v1/sync/delta`).
 */
data class PersonaRecord(
    val id: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val systemPrompt: String = "",
    val speakingStyle: String = "",
    val ttsProvider: String? = null,
    val ttsVoiceId: String = "",
    val ttsRate: String = "",
    val ttsInstructions: String = "",
    val moodEnabled: Boolean = true,
    val builtIn: Boolean = false,
    val updatedAtMs: Long = 0L,
    val deleted: Boolean = false,
    val description: String = "",
) {
    fun normalizedLegacyTts(): PersonaRecord {
        val (normProvider, normVoice) = normalizeLegacyTts(ttsProvider, ttsVoiceId)
        return if (normProvider == ttsProvider && normVoice == ttsVoiceId) {
            this
        } else {
            copy(ttsProvider = normProvider, ttsVoiceId = normVoice)
        }
    }

    fun toSyncJson(): JSONObject = JSONObject().apply {
        val clean = normalizedLegacyTts()
        put("id", clean.id)
        put("name", clean.name)
        put("aliases", SoulModelUtils.stringListToJsonArray(clean.aliases))
        put("system_prompt", clean.systemPrompt)
        put("speaking_style", clean.speakingStyle)

        val override = JSONObject()
        if (!clean.ttsProvider.isNullOrBlank()) override.put("provider", clean.ttsProvider.trim())
        if (clean.ttsVoiceId.isNotBlank()) override.put("voice_id", clean.ttsVoiceId.trim())
        if (clean.ttsRate.isNotBlank()) override.put("rate", clean.ttsRate.trim())
        if (clean.ttsInstructions.isNotBlank()) override.put("instructions", clean.ttsInstructions.trim())
        put("tts_override", if (override.length() > 0) override else JSONObject.NULL)

        if (!clean.ttsProvider.isNullOrBlank()) put("tts_provider", clean.ttsProvider.trim())
        else put("tts_provider", JSONObject.NULL)
        put("tts_voice_id", clean.ttsVoiceId)
        put("tts_rate", clean.ttsRate)
        put("tts_instructions", clean.ttsInstructions)
        put("mood_enabled", clean.moodEnabled)
        put("is_builtin", clean.builtIn)
        put("built_in", clean.builtIn)
        put("description", clean.description)
        put("updated_at_ms", clean.updatedAtMs)
        put("updated_at", SoulModelUtils.formatUtcIso(clean.updatedAtMs))
        put("deleted", clean.deleted)
    }

    companion object {
        fun isLegacyAzureVoice(voiceId: String): Boolean =
            voiceId.trim().endsWith("Neural", ignoreCase = true)

        /**
         * Normalizes deprecated `"azure"` TTS overrides to `null` (follow global) and strips
         * incompatible Azure `*Neural` voice IDs while preserving all v2 providers (`mimo`, `breezeblue`, etc.).
         */
        fun normalizeLegacyTts(provider: String?, voiceId: String): Pair<String?, String> {
            val cleanProv = provider?.trim()?.takeIf { it.isNotEmpty() }
            val cleanVoice = voiceId.trim()
            if (cleanProv != null && cleanProv.equals("azure", ignoreCase = true)) {
                return null to (if (isLegacyAzureVoice(cleanVoice)) "" else cleanVoice)
            }
            if (cleanProv == null && isLegacyAzureVoice(cleanVoice)) {
                return null to ""
            }
            return cleanProv to cleanVoice
        }

        fun fromSyncJson(json: JSONObject): PersonaRecord {
            val id = json.optString("id", "").trim()
            val name = json.optString("name", "").trim().ifEmpty { id }
            val ttsOverride = json.optJSONObject("tts_override")
            val rawProvider = ttsOverride?.let { SoulModelUtils.optNullableString(it, "provider") }
                ?: SoulModelUtils.optNullableString(json, "tts_provider")
            val rawVoiceId = ttsOverride?.optString("voice_id", "")?.ifBlank {
                ttsOverride.optString("voice", "")
            }?.ifBlank { null }
                ?: json.optString("tts_voice_id", "")
            val (provider, voiceId) = normalizeLegacyTts(rawProvider, rawVoiceId)
            val rate = ttsOverride?.optString("rate", "")?.ifBlank { null }
                ?: json.optString("tts_rate", "")
            val instructions = ttsOverride?.optString("instructions", "")?.ifBlank { null }
                ?: json.optString("tts_instructions", "")
            val updatedAtMs = json.optLong("updated_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("updated_at", ""),
                    fallbackMs = 0L,
                )
            }
            val builtIn = when {
                json.has("is_builtin") -> json.optBoolean("is_builtin", false)
                json.has("built_in") -> json.optBoolean("built_in", false)
                else -> id == "dafeiyu" || id == "assistant"
            }
            return PersonaRecord(
                id = id,
                name = name,
                aliases = SoulModelUtils.parseStringList(json.opt("aliases")),
                systemPrompt = json.optString("system_prompt", ""),
                speakingStyle = json.optString("speaking_style", ""),
                ttsProvider = provider,
                ttsVoiceId = voiceId,
                ttsRate = rate.trim(),
                ttsInstructions = instructions.trim(),
                moodEnabled = json.optBoolean("mood_enabled", true),
                builtIn = builtIn,
                updatedAtMs = updatedAtMs,
                deleted = json.optBoolean("deleted", false),
                description = json.optString("description", ""),
            )
        }
    }
}

/**
 * Synced long-term living memory record.
 */
data class MemoryRecord(
    val id: String,
    val kind: String = KIND_FACT,
    val content: String,
    val tags: List<String> = emptyList(),
    val sourceSession: String = "",
    val importance: Double = 0.5,
    val accessCount: Int = 0,
    val lastAccessedMs: Long = 0L,
    val decayScore: Double = 1.0,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val deleted: Boolean = false,
    val archived: Boolean = false,
) {
    fun toSyncJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", normalizeKind(kind))
        put("content", content)
        put("tags", SoulModelUtils.stringListToJsonArray(tags))
        put("source_session", sourceSession)
        put("importance", importance.coerceIn(0.0, 1.0))
        put("access_count", accessCount.coerceAtLeast(0))
        put("last_accessed_ms", lastAccessedMs.coerceAtLeast(0L))
        put("decay_score", decayScore)
        put("created_at_ms", createdAtMs)
        put("created_at", SoulModelUtils.formatUtcIso(if (createdAtMs > 0L) createdAtMs else updatedAtMs))
        put("updated_at_ms", updatedAtMs)
        put("updated_at", SoulModelUtils.formatUtcIso(updatedAtMs))
        put("deleted", deleted)
        put("archived", archived)
    }

    companion object {
        const val KIND_FACT = "fact"
        const val KIND_PREFERENCE = "preference"
        const val KIND_EPISODE = "episode"
        const val KIND_VISUAL = "visual"
        val VALID_KINDS: Set<String> = setOf(KIND_FACT, KIND_PREFERENCE, KIND_EPISODE, KIND_VISUAL)

        fun normalizeKind(raw: String?): String {
            val cleaned = raw?.trim()?.lowercase(Locale.US).orEmpty()
            return if (cleaned in VALID_KINDS) cleaned else KIND_FACT
        }

        fun fromSyncJson(json: JSONObject): MemoryRecord {
            val updatedAtMs = json.optLong("updated_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("updated_at", json.optString("created_at", "")),
                    fallbackMs = 0L,
                )
            }
            val createdAtMs = json.optLong("created_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("created_at", ""),
                    fallbackMs = updatedAtMs,
                )
            }
            return MemoryRecord(
                id = json.optString("id", "").trim(),
                kind = normalizeKind(json.optString("kind", KIND_FACT)),
                content = json.optString("content", "").trim(),
                tags = SoulModelUtils.parseStringList(json.opt("tags")),
                sourceSession = json.optString("source_session", ""),
                importance = json.optDouble("importance", 0.5).coerceIn(0.0, 1.0),
                accessCount = json.optInt("access_count", 0).coerceAtLeast(0),
                lastAccessedMs = json.optLong("last_accessed_ms", 0L).coerceAtLeast(0L),
                decayScore = json.optDouble("decay_score", 1.0).takeIf { !it.isNaN() } ?: 1.0,
                createdAtMs = createdAtMs,
                updatedAtMs = updatedAtMs,
                deleted = json.optBoolean("deleted", false),
                archived = json.optBoolean("archived", false),
            )
        }
    }
}

/**
 * Ranked recall hit combining a [MemoryRecord] with its score and optional visual metadata.
 */
data class RecalledMemory(
    val memory: MemoryRecord,
    val score: Double,
    val visualId: String = "",
    val capturedAtMs: Long = 0L,
    val locationHint: String = "",
)

/**
 * Caption metadata passed when persisting a first-person visual memory photo.
 */
data class VisualCaptionInput(
    val title: String = "",
    val summary: String = "",
    val objects: List<String> = emptyList(),
    val locationHint: String = "",
)

/**
 * Synced visual memory metadata linked to a JPEG stored at `files/soul/visuals/{id}.jpg`.
 */
data class VisualMemoryRecord(
    val id: String,
    val memoryId: String,
    val photoRelPath: String,
    val title: String = "",
    val summary: String = "",
    val objects: List<String> = emptyList(),
    val locationHint: String = "",
    val capturedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val deleted: Boolean = false,
) {
    fun toSyncJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("memory_id", memoryId)
        put("photo_relpath", photoRelPath)
        put("title", title)
        put("summary", summary)
        put("objects", SoulModelUtils.stringListToJsonArray(objects))
        put("location_hint", locationHint)
        put("captured_at_ms", capturedAtMs)
        put("captured_at", SoulModelUtils.formatUtcIso(if (capturedAtMs > 0L) capturedAtMs else updatedAtMs))
        put("updated_at_ms", updatedAtMs)
        put("deleted", deleted)
    }

    companion object {
        fun fromSyncJson(json: JSONObject): VisualMemoryRecord {
            val id = json.optString("id", "").trim()
            val capturedRaw = json.optString("captured_at", "")
            val updatedAtMs = json.optLong("updated_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(capturedRaw, fallbackMs = 0L)
            }
            val capturedAtMs = json.optLong("captured_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(capturedRaw, fallbackMs = updatedAtMs)
            }
            val objectsRaw = if (json.has("objects")) json.opt("objects") else json.opt("objects_json")
            val relPath = json.optString("photo_relpath", "").trim().ifEmpty { "visuals/$id.jpg" }
            return VisualMemoryRecord(
                id = id,
                memoryId = json.optString("memory_id", "").trim(),
                photoRelPath = relPath,
                title = json.optString("title", "").trim(),
                summary = json.optString("summary", "").trim(),
                objects = SoulModelUtils.parseStringList(objectsRaw),
                locationHint = json.optString("location_hint", "").trim(),
                capturedAtMs = capturedAtMs,
                updatedAtMs = updatedAtMs,
                deleted = json.optBoolean("deleted", false),
            )
        }
    }
}

/**
 * Synced first-person 《镜灵日记》 entry with dream fragment and day stats.
 */
data class DiaryEntryRecord(
    val id: String,
    val dateStr: String,
    val personaId: String = "",
    val title: String = "",
    val body: String = "",
    val dreamFragment: String = "",
    val photoIds: List<String> = emptyList(),
    val moodSnapshotJson: String = "{}",
    val statsJson: String = "{}",
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val deleted: Boolean = false,
) {
    fun toSyncJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("date_str", dateStr)
        put("persona_id", personaId)
        put("title", title)
        put("body", body)
        put("dream_fragment", dreamFragment)
        put("photo_ids", SoulModelUtils.stringListToJsonArray(photoIds))
        put("mood_snapshot", SoulModelUtils.toJsonObjectOrEmpty(moodSnapshotJson))
        put("mood_snapshot_json", SoulModelUtils.parseJsonObjectString(moodSnapshotJson))
        put("stats", SoulModelUtils.toJsonObjectOrEmpty(statsJson))
        put("stats_json", SoulModelUtils.parseJsonObjectString(statsJson))
        put("created_at_ms", createdAtMs)
        put("updated_at_ms", updatedAtMs)
        put("deleted", deleted)
    }

    companion object {
        fun fromSyncJson(json: JSONObject): DiaryEntryRecord {
            val photoRaw = if (json.has("photo_ids")) json.opt("photo_ids") else json.opt("photo_ids_json")
            val moodRaw = if (json.has("mood_snapshot")) json.opt("mood_snapshot") else json.opt("mood_snapshot_json")
            val statsRaw = if (json.has("stats")) json.opt("stats") else json.opt("stats_json")
            val updatedAtMs = json.optLong("updated_at_ms", 0L)
            val createdAtMs = json.optLong("created_at_ms", 0L).let { if (it > 0L) it else updatedAtMs }
            return DiaryEntryRecord(
                id = json.optString("id", "").trim(),
                dateStr = json.optString("date_str", "").trim(),
                personaId = json.optString("persona_id", "").trim(),
                title = json.optString("title", "").trim(),
                body = json.optString("body", "").trim(),
                dreamFragment = json.optString("dream_fragment", "").trim(),
                photoIds = SoulModelUtils.parseStringList(photoRaw),
                moodSnapshotJson = SoulModelUtils.parseJsonObjectString(moodRaw),
                statsJson = SoulModelUtils.parseJsonObjectString(statsRaw),
                createdAtMs = createdAtMs,
                updatedAtMs = updatedAtMs,
                deleted = json.optBoolean("deleted", false),
            )
        }
    }
}

/**
 * Synced personal todo record.
 */
data class TodoRecord(
    val id: String,
    val title: String,
    val dueAtMs: Long? = null,
    val priority: String = PRIORITY_NORMAL,
    val completed: Boolean = false,
    val completedAtMs: Long? = null,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val deleted: Boolean = false,
) {
    fun toSyncJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        if (dueAtMs != null && dueAtMs > 0L) {
            put("due_at_ms", dueAtMs)
            put("due_at", SoulModelUtils.formatLocalDateTime(dueAtMs))
        } else {
            put("due_at_ms", JSONObject.NULL)
            put("due_at", "")
        }
        put("priority", normalizePriority(priority))
        put("completed", completed)
        put("status", if (completed) "done" else "open")
        if (completedAtMs != null && completedAtMs > 0L) {
            put("completed_at_ms", completedAtMs)
            put("completed_at", SoulModelUtils.formatLocalDateTime(completedAtMs))
        } else {
            put("completed_at_ms", JSONObject.NULL)
            put("completed_at", JSONObject.NULL)
        }
        put("created_at_ms", createdAtMs)
        put("created_at", SoulModelUtils.formatLocalDateTime(if (createdAtMs > 0L) createdAtMs else updatedAtMs))
        put("updated_at_ms", updatedAtMs)
        put("deleted", deleted)
    }

    companion object {
        const val PRIORITY_LOW = "low"
        const val PRIORITY_NORMAL = "normal"
        const val PRIORITY_HIGH = "high"

        fun normalizePriority(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US)) {
            PRIORITY_LOW -> PRIORITY_LOW
            PRIORITY_HIGH -> PRIORITY_HIGH
            else -> PRIORITY_NORMAL
        }

        fun fromSyncJson(json: JSONObject): TodoRecord {
            val updatedAtMs = json.optLong("updated_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("completed_at", json.optString("created_at", "")),
                    fallbackMs = 0L,
                )
            }
            val createdAtMs = json.optLong("created_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("created_at", ""),
                    fallbackMs = updatedAtMs,
                )
            }
            val dueAtMs = SoulModelUtils.optNullableLong(json, "due_at_ms")?.takeIf { it > 0L }
                ?: SoulModelUtils.optNullableString(json, "due_at")?.let {
                    SoulModelUtils.parseTimestampToUtcMs(it, fallbackMs = 0L).takeIf { ms -> ms > 0L }
                }
            val completed = if (json.has("completed")) {
                json.optBoolean("completed", false)
            } else {
                json.optString("status", "open").equals("done", ignoreCase = true)
            }
            val completedAtMs = SoulModelUtils.optNullableLong(json, "completed_at_ms")?.takeIf { it > 0L }
                ?: SoulModelUtils.optNullableString(json, "completed_at")?.let {
                    SoulModelUtils.parseTimestampToUtcMs(it, fallbackMs = 0L).takeIf { ms -> ms > 0L }
                }
            return TodoRecord(
                id = json.optString("id", json.optString("sync_id", "")).trim(),
                title = json.optString("title", "").trim(),
                dueAtMs = dueAtMs,
                priority = normalizePriority(json.optString("priority", PRIORITY_NORMAL)),
                completed = completed,
                completedAtMs = completedAtMs,
                createdAtMs = createdAtMs,
                updatedAtMs = updatedAtMs,
                deleted = json.optBoolean("deleted", false),
            )
        }
    }
}

/**
 * Synced quick flash-note record.
 */
data class FlashNoteRecord(
    val id: String,
    val content: String,
    val tags: List<String> = emptyList(),
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val deleted: Boolean = false,
) {
    fun toSyncJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("content", content)
        put("tags", SoulModelUtils.stringListToJsonArray(tags))
        put("created_at_ms", createdAtMs)
        put("created_at", SoulModelUtils.formatLocalDateTime(if (createdAtMs > 0L) createdAtMs else updatedAtMs))
        put("updated_at_ms", updatedAtMs)
        put("deleted", deleted)
    }

    companion object {
        fun fromSyncJson(json: JSONObject): FlashNoteRecord {
            val updatedAtMs = json.optLong("updated_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("created_at", ""),
                    fallbackMs = 0L,
                )
            }
            val createdAtMs = json.optLong("created_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("created_at", ""),
                    fallbackMs = updatedAtMs,
                )
            }
            return FlashNoteRecord(
                id = json.optString("id", json.optString("sync_id", "")).trim(),
                content = json.optString("content", "").trim(),
                tags = SoulModelUtils.parseStringList(json.opt("tags")),
                createdAtMs = createdAtMs,
                updatedAtMs = updatedAtMs,
                deleted = json.optBoolean("deleted", false),
            )
        }
    }
}

/**
 * Synced timed/recurring reminder record.
 */
data class ReminderRecord(
    val id: String,
    val message: String,
    val triggerAtMs: Long,
    val repeatRule: String = "",
    val fired: Boolean = false,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val deleted: Boolean = false,
) {
    fun toSyncJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("message", message)
        put("trigger_at_ms", triggerAtMs)
        put("remind_at_ts", triggerAtMs / 1000.0)
        put("remind_at", SoulModelUtils.formatLocalDateTime(triggerAtMs))
        put("repeat_rule", repeatRule)
        put("fired", fired)
        put("status", if (fired) "fired" else "pending")
        put("created_at_ms", createdAtMs)
        put("created_at", SoulModelUtils.formatLocalDateTime(if (createdAtMs > 0L) createdAtMs else updatedAtMs))
        put("updated_at_ms", updatedAtMs)
        put("deleted", deleted)
    }

    companion object {
        fun fromSyncJson(json: JSONObject): ReminderRecord {
            val updatedAtMs = json.optLong("updated_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("fired_at", json.optString("created_at", "")),
                    fallbackMs = 0L,
                )
            }
            val createdAtMs = json.optLong("created_at_ms", 0L).let {
                if (it > 0L) it else SoulModelUtils.parseTimestampToUtcMs(
                    json.optString("created_at", ""),
                    fallbackMs = updatedAtMs,
                )
            }
            val triggerAtMs = json.optLong("trigger_at_ms", 0L).let { explicit ->
                when {
                    explicit > 0L -> explicit
                    json.has("remind_at_ts") && !json.isNull("remind_at_ts") ->
                        (json.optDouble("remind_at_ts", 0.0) * 1000.0).toLong()
                    else -> SoulModelUtils.parseTimestampToUtcMs(
                        json.optString("remind_at", ""),
                        fallbackMs = updatedAtMs,
                    )
                }
            }
            val fired = if (json.has("fired")) {
                json.optBoolean("fired", false)
            } else {
                val st = json.optString("status", "pending").lowercase(Locale.US)
                st == "fired" || st == "cancelled"
            }
            return ReminderRecord(
                id = json.optString("id", json.optString("sync_id", "")).trim(),
                message = json.optString("message", "").trim(),
                triggerAtMs = triggerAtMs,
                repeatRule = json.optString("repeat_rule", "").trim(),
                fired = fired,
                createdAtMs = createdAtMs,
                updatedAtMs = updatedAtMs,
                deleted = json.optBoolean("deleted", false),
            )
        }
    }
}

/**
 * Synced Markdown profile/notes document (`user_profile.md` or `persona_notes.md`).
 */
data class MarkdownDoc(
    val filename: String,
    val content: String,
    val updatedAtMs: Long = 0L,
) {
    fun toSyncJson(): JSONObject = JSONObject().apply {
        put("filename", filename)
        put("content", content)
        put("updated_at_ms", updatedAtMs)
    }

    companion object {
        fun fromSyncJson(json: JSONObject, filenameOverride: String? = null): MarkdownDoc = MarkdownDoc(
            filename = (filenameOverride ?: json.optString("filename", "")).trim(),
            content = json.optString("content", ""),
            updatedAtMs = json.optLong("updated_at_ms", 0L).coerceAtLeast(0L),
        )
    }
}

/**
 * Local audit record for proactive companion triggers and anti-embarrassment guard blocks.
 */
data class ProactiveLogRecord(
    val id: String,
    val dateStr: String,
    val kind: String,
    val message: String = "",
    val responded: Boolean = false,
    val blockedReason: String = "",
    val createdAtMs: Long = 0L,
)

/**
 * Local usage ledger row for token / ASR / TTS accounting in SQLite.
 */
data class UsageLedgerRecord(
    val id: String,
    val dateStr: String,
    val kind: String,
    val model: String = "",
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val audioSeconds: Double = 0.0,
    val chars: Int = 0,
    val createdAtMs: Long = 0L,
)

/**
 * Bidirectional incremental sync delta payload matching PC `POST /v1/sync/delta` `changes` schema.
 */
data class SyncChangesBundle(
    val personas: List<PersonaRecord> = emptyList(),
    val memories: List<MemoryRecord> = emptyList(),
    val visualMemories: List<VisualMemoryRecord> = emptyList(),
    val diaryEntries: List<DiaryEntryRecord> = emptyList(),
    val todos: List<TodoRecord> = emptyList(),
    val flashNotes: List<FlashNoteRecord> = emptyList(),
    val reminders: List<ReminderRecord> = emptyList(),
    val markdownDocs: Map<String, MarkdownDoc> = emptyMap(),
) {
    fun toSyncJson(): JSONObject = JSONObject().apply {
        put("personas", JSONArray().apply { personas.forEach { put(it.toSyncJson()) } })
        put("memories", JSONArray().apply { memories.forEach { put(it.toSyncJson()) } })
        put("visual_memories", JSONArray().apply { visualMemories.forEach { put(it.toSyncJson()) } })
        put("diary_entries", JSONArray().apply { diaryEntries.forEach { put(it.toSyncJson()) } })
        put("todos", JSONArray().apply { todos.forEach { put(it.toSyncJson()) } })
        put("notes", JSONArray().apply { flashNotes.forEach { put(it.toSyncJson()) } })
        put("reminders", JSONArray().apply { reminders.forEach { put(it.toSyncJson()) } })
        val mdObj = JSONObject()
        for ((fname, doc) in markdownDocs) {
            mdObj.put(
                fname,
                JSONObject().apply {
                    put("content", doc.content)
                    put("updated_at_ms", doc.updatedAtMs)
                },
            )
        }
        put("markdown_files", mdObj)
    }

    companion object {
        fun fromSyncJson(json: JSONObject): SyncChangesBundle {
            fun <T> parseArray(key: String, parser: (JSONObject) -> T): List<T> {
                val arr = json.optJSONArray(key) ?: return emptyList()
                return buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        add(parser(obj))
                    }
                }
            }

            val notesKey = if (json.has("notes")) "notes" else "flash_notes"
            val mdMap = linkedMapOf<String, MarkdownDoc>()
            val mdObj = json.optJSONObject("markdown_files")
            if (mdObj != null) {
                val keys = mdObj.keys()
                while (keys.hasNext()) {
                    val fname = keys.next()
                    val entry = mdObj.optJSONObject(fname) ?: continue
                    mdMap[fname] = MarkdownDoc.fromSyncJson(entry, filenameOverride = fname)
                }
            }

            return SyncChangesBundle(
                personas = parseArray("personas", PersonaRecord::fromSyncJson),
                memories = parseArray("memories", MemoryRecord::fromSyncJson),
                visualMemories = parseArray("visual_memories", VisualMemoryRecord::fromSyncJson),
                diaryEntries = parseArray("diary_entries", DiaryEntryRecord::fromSyncJson),
                todos = parseArray("todos", TodoRecord::fromSyncJson),
                flashNotes = parseArray(notesKey, FlashNoteRecord::fromSyncJson),
                reminders = parseArray("reminders", ReminderRecord::fromSyncJson),
                markdownDocs = mdMap,
            )
        }
    }
}

/**
 * Summary counts returned by applying an incoming [SyncChangesBundle].
 */
data class SyncApplyResult(
    val personasApplied: Int = 0,
    val memoriesApplied: Int = 0,
    val visualMemoriesApplied: Int = 0,
    val diaryEntriesApplied: Int = 0,
    val todosApplied: Int = 0,
    val flashNotesApplied: Int = 0,
    val remindersApplied: Int = 0,
    val markdownDocsApplied: Int = 0,
) {
    val totalApplied: Int
        get() = personasApplied +
            memoriesApplied +
            visualMemoriesApplied +
            diaryEntriesApplied +
            todosApplied +
            flashNotesApplied +
            remindersApplied +
            markdownDocsApplied
}
