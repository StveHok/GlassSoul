package wtf.mahdi.glassesconnect.soul.usage

import org.json.JSONArray
import org.json.JSONObject
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.llm.LlmUsage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Single usage ledger event (`asr`, `llm`, `vision`, `tts`, `diary`).
 * Schema mirrors the SQLite `usage_ledger` table so stores are interchangeable.
 */
data class UsageEntry(
    val id: String = UUID.randomUUID().toString(),
    val dateStr: String,
    val kind: String,
    val model: String,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val audioSeconds: Double = 0.0,
    val chars: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val totalTokens: Int
        get() = (promptTokens + completionTokens).coerceAtLeast(0)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("date_str", dateStr)
        .put("kind", kind)
        .put("model", model)
        .put("prompt_tokens", promptTokens)
        .put("completion_tokens", completionTokens)
        .put("audio_seconds", audioSeconds)
        .put("chars", chars)
        .put("created_at_ms", createdAtMs)

    companion object {
        private fun optNonNullString(obj: JSONObject, key: String): String =
            if (!obj.has(key) || obj.isNull(key)) "" else obj.optString(key, "")

        fun fromJson(obj: JSONObject): UsageEntry = UsageEntry(
            id = optNonNullString(obj, "id").ifBlank { UUID.randomUUID().toString() },
            dateStr = optNonNullString(obj, "date_str"),
            kind = optNonNullString(obj, "kind"),
            model = optNonNullString(obj, "model"),
            promptTokens = obj.optInt("prompt_tokens", 0).coerceAtLeast(0),
            completionTokens = obj.optInt("completion_tokens", 0).coerceAtLeast(0),
            audioSeconds = obj.optDouble("audio_seconds", 0.0).coerceAtLeast(0.0),
            chars = obj.optInt("chars", 0).coerceAtLeast(0),
            createdAtMs = obj.optLong("created_at_ms", 0L).coerceAtLeast(0L),
        )
    }
}

/**
 * Aggregated token, ASR, TTS, and playful "rice bowl" consumption summary for a day or month.
 */
data class DailyUsageSummary(
    val dateStr: String,
    val totalTokens: Int,
    val promptTokens: Int,
    val completionTokens: Int,
    val riceBowls: Double,
    val asrSeconds: Double,
    val ttsChars: Int,
    val turnsCount: Int,
)

/**
 * Persistence abstraction for [UsageLedger] (JSON-backed today; SQLite-backed adapter pluggable in Wave 3).
 */
interface UsageStore {
    fun append(entry: UsageEntry)
    fun listByDate(dateStr: String): List<UsageEntry>
    fun listByMonth(yearMonth: String): List<UsageEntry>
    fun listAll(): List<UsageEntry>
}

/**
 * Thread-safe in-memory [UsageStore] for pure-JVM unit tests.
 */
class InMemoryUsageStore : UsageStore {
    private val lock = Any()
    private val entries = mutableListOf<UsageEntry>()

    override fun append(entry: UsageEntry) {
        synchronized(lock) { entries.add(entry) }
    }

    override fun listByDate(dateStr: String): List<UsageEntry> = synchronized(lock) {
        entries.filter { it.dateStr == dateStr }
    }

    override fun listByMonth(yearMonth: String): List<UsageEntry> = synchronized(lock) {
        entries.filter { it.dateStr.startsWith(yearMonth) }
    }

    override fun listAll(): List<UsageEntry> = synchronized(lock) {
        entries.toList()
    }
}

/**
 * Lightweight, thread-safe JSON file persistence for [UsageLedger] with zero SQLite coupling.
 */
class JsonFileUsageStore(
    private val file: File,
    private val maxEntries: Int = 5_000,
) : UsageStore {
    private val lock = Any()
    private var loaded = false
    private val cache = mutableListOf<UsageEntry>()

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!file.exists() || !file.isFile) return
        try {
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                cache.add(UsageEntry.fromJson(obj))
            }
        } catch (_: Exception) {
            // Corrupt or truncated file: start clean rather than crashing the assistant
            cache.clear()
        }
    }

    private fun persistLocked() {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val arr = JSONArray()
        for (entry in cache) {
            arr.put(entry.toJson())
        }
        val content = arr.toString()
        val tmp = File(parent ?: File("."), "${file.name}.tmp")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                if (file.exists()) {
                    file.delete()
                }
                if (!tmp.renameTo(file)) {
                    file.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        } finally {
            if (tmp.exists() && tmp.absolutePath != file.absolutePath) {
                runCatching { tmp.delete() }
            }
        }
    }

    override fun append(entry: UsageEntry) {
        synchronized(lock) {
            ensureLoadedLocked()
            cache.add(entry)
            val limit = maxEntries.coerceAtLeast(1)
            if (cache.size > limit) {
                cache.subList(0, cache.size - limit).clear()
            }
            persistLocked()
        }
    }

    override fun listByDate(dateStr: String): List<UsageEntry> = synchronized(lock) {
        ensureLoadedLocked()
        cache.filter { it.dateStr == dateStr }
    }

    override fun listByMonth(yearMonth: String): List<UsageEntry> = synchronized(lock) {
        ensureLoadedLocked()
        cache.filter { it.dateStr.startsWith(yearMonth) }
    }

    override fun listAll(): List<UsageEntry> = synchronized(lock) {
        ensureLoadedLocked()
        cache.toList()
    }
}

/**
 * Tracks daily/monthly ASR audio, LLM/vision/diary tokens, TTS characters, and converts token spend
 * into playful "rice bowls" ("大肥鱼今天干了 X.X 碗白饭").
 */
class UsageLedger(
    private val store: UsageStore,
    private val tokensPerRiceBowlProvider: () -> Int = { SoulSettings.DEFAULT_TOKENS_PER_RICE_BOWL },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val timeZone: TimeZone = TimeZone.getDefault(),
) {
    fun dateStrFor(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = timeZone
        return fmt.format(Date(epochMs))
    }

    fun monthStrFor(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM", Locale.US)
        fmt.timeZone = timeZone
        return fmt.format(Date(epochMs))
    }

    fun record(
        kind: String,
        model: String,
        promptTokens: Int = 0,
        completionTokens: Int = 0,
        audioSeconds: Double = 0.0,
        chars: Int = 0,
        createdAtMs: Long = clockMs(),
    ): UsageEntry {
        val entry = UsageEntry(
            id = UUID.randomUUID().toString(),
            dateStr = dateStrFor(createdAtMs),
            kind = kind.trim().lowercase(Locale.US),
            model = model.trim(),
            promptTokens = promptTokens.coerceAtLeast(0),
            completionTokens = completionTokens.coerceAtLeast(0),
            audioSeconds = audioSeconds.coerceAtLeast(0.0),
            chars = chars.coerceAtLeast(0),
            createdAtMs = createdAtMs,
        )
        store.append(entry)
        return entry
    }

    fun recordAsr(model: String, audioSeconds: Double, createdAtMs: Long = clockMs()): UsageEntry =
        record(kind = KIND_ASR, model = model, audioSeconds = audioSeconds, createdAtMs = createdAtMs)

    fun recordLlm(
        model: String,
        usage: LlmUsage,
        kind: String = KIND_LLM,
        createdAtMs: Long = clockMs(),
    ): UsageEntry = record(
        kind = kind,
        model = model,
        promptTokens = usage.promptTokens,
        completionTokens = usage.completionTokens,
        createdAtMs = createdAtMs,
    )

    fun recordTts(provider: String, chars: Int, createdAtMs: Long = clockMs()): UsageEntry =
        record(kind = KIND_TTS, model = provider, chars = chars, createdAtMs = createdAtMs)

    fun getDailySummary(dateStr: String = dateStrFor(clockMs())): DailyUsageSummary =
        aggregate(dateStr, store.listByDate(dateStr))

    fun getMonthlySummary(yearMonth: String = monthStrFor(clockMs())): DailyUsageSummary =
        aggregate(yearMonth, store.listByMonth(yearMonth))

    fun computeRiceBowls(totalTokens: Int): Double {
        val denom = tokensPerRiceBowlProvider()
            .coerceIn(SoulSettings.MIN_TOKENS_PER_RICE_BOWL, SoulSettings.MAX_TOKENS_PER_RICE_BOWL)
        return totalTokens.coerceAtLeast(0).toDouble() / denom.toDouble()
    }

    fun formatRiceBowlHeadline(summary: DailyUsageSummary = getDailySummary()): String {
        val bowlsText = String.format(Locale.US, "%.1f", summary.riceBowls)
        return "今天干了 $bowlsText 碗白饭（共 ${summary.totalTokens} tokens，${summary.turnsCount} 轮对话）"
    }

    private fun aggregate(periodLabel: String, entries: List<UsageEntry>): DailyUsageSummary {
        var prompt = 0
        var completion = 0
        var asrSeconds = 0.0
        var ttsChars = 0
        var turns = 0

        for (e in entries) {
            prompt += e.promptTokens
            completion += e.completionTokens
            asrSeconds += e.audioSeconds
            ttsChars += e.chars
            if (e.kind == KIND_LLM) {
                turns++
            }
        }
        val total = prompt + completion
        return DailyUsageSummary(
            dateStr = periodLabel,
            totalTokens = total,
            promptTokens = prompt,
            completionTokens = completion,
            riceBowls = computeRiceBowls(total),
            asrSeconds = asrSeconds,
            ttsChars = ttsChars,
            turnsCount = turns,
        )
    }

    companion object {
        const val KIND_ASR = "asr"
        const val KIND_LLM = "llm"
        const val KIND_VISION = "vision"
        const val KIND_TTS = "tts"
        const val KIND_DIARY = "diary"
    }
}
