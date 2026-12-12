package wtf.mahdi.glassesconnect.soul.memory

import android.content.SharedPreferences
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

/**
 * Persistence slot tracking which morning dates already delivered yesterday's dream fragment
 * so a dream is mentioned at most once per morning greeting.
 */
interface DreamDeliveryStore {
    fun hasDelivered(dateStr: String): Boolean
    fun markDelivered(dateStr: String)
}

class InMemoryDreamDeliveryStore : DreamDeliveryStore {
    private val delivered = HashSet<String>()

    @Synchronized
    override fun hasDelivered(dateStr: String): Boolean = dateStr.trim() in delivered

    @Synchronized
    override fun markDelivered(dateStr: String) {
        val clean = dateStr.trim()
        if (clean.isNotEmpty()) delivered.add(clean)
    }
}

class SharedPrefsDreamDeliveryStore(
    private val prefs: SharedPreferences,
) : DreamDeliveryStore {
    override fun hasDelivered(dateStr: String): Boolean =
        prefs.getString(KEY_LAST_DELIVERED_DATE, "") == dateStr.trim()

    override fun markDelivered(dateStr: String) {
        prefs.edit().putString(KEY_LAST_DELIVERED_DATE, dateStr.trim()).apply()
    }

    companion object {
        private const val KEY_LAST_DELIVERED_DATE = "soul_last_morning_dream_date"
    }
}

/**
 * Summary returned by [NightlyConsolidator.runNightlyPatrol].
 */
data class NightlyPatrolResult(
    val dateStr: String,
    val deduplicatedCount: Int,
    val decayUpdatedCount: Int,
    val diaryEntry: DiaryEntryRecord,
    val usedOfflineFallback: Boolean,
)

/**
 * Nightly "sleep consolidation" worker & First-Person 《镜灵日记》 + dream fragment generator.
 *
 * 1. Deduplicates near-identical recent non-visual memories (`Jaccard >= 0.72`).
 * 2. Updates temporal `decayScore` on all active memories via [FtsTokenizer.computeDecayScore].
 * 3. Summarizes today's visual memories/photos, completed todos, dialogue highlights, and rice bowls
 *    into a 100-200 char playful First-Person 《镜灵日记》 + short `dreamFragment` (with graceful offline fallback).
 * 4. Exposes [getLatestDreamFragmentForMorning] so the next morning greeting mentions yesterday's dream once.
 */
class NightlyConsolidator(
    private val store: SoulDataStore,
    private val dreamDeliveryStore: DreamDeliveryStore = InMemoryDreamDeliveryStore(),
    private val timeZone: TimeZone = TimeZone.getDefault(),
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
) {
    fun runNightlyPatrol(
        nowMs: Long = System.currentTimeMillis(),
        persona: PersonaRecord = DefaultPersonas.builtInList().first(),
        todayTurns: List<String> = emptyList(),
        todayRiceBowls: Double = 0.0,
        moodSnapshotJson: String = "{}",
        llmJsonFn: ((prompt: String) -> String?)? = null,
    ): NightlyPatrolResult {
        val dateStr = SoulModelUtils.formatLocalDate(nowMs, timeZone)
        val (dayStartMs, dayEndMs) = SoulModelUtils.localDayRangeMs(nowMs, timeZone)

        // 1. Sleep consolidation: deduplicate near-identical recent memories (Jaccard >= 0.72)
        val deduplicatedCount = deduplicateRecentMemories(nowMs)

        // 2. Update temporal decayScore across all surviving active memories
        val decayUpdatedCount = updateTemporalDecayScores(nowMs)

        // 3. Collect today's real context (visuals, completed todos, dialogue highlights, rice bowls)
        val todayVisuals = store.listVisualMemoriesInRange(dayStartMs, dayEndMs)
        val todayCompletedTodos = store.listTodos(includeCompleted = true, limit = 100)
            .filter { todo ->
                todo.completed && (todo.completedAtMs ?: todo.updatedAtMs) in dayStartMs..dayEndMs
            }
        val cleanTurns = todayTurns.map { it.trim() }.filter { it.isNotEmpty() }.take(10)
        val safeRiceBowls = todayRiceBowls.coerceAtLeast(0.0)
        val cleanMoodJson = SoulModelUtils.parseJsonObjectString(moodSnapshotJson)

        val statsJson = JSONObject().apply {
            put("turns_count", cleanTurns.size)
            put("rice_bowls", String.format(Locale.US, "%.1f", safeRiceBowls).toDouble())
            put("photos_count", todayVisuals.size)
            put("completed_todos_count", todayCompletedTodos.size)
            put("deduplicated_memories", deduplicatedCount)
            put("decay_updated_memories", decayUpdatedCount)
        }.toString()

        // 4. Generate First-Person 《镜灵日记》 + dreamFragment via LLM (or graceful offline template)
        var title = ""
        var body = ""
        var dreamFragment = ""
        var usedFallback = false

        if (llmJsonFn != null) {
            val prompt = buildDiaryPrompt(
                dateStr = dateStr,
                persona = persona,
                visuals = todayVisuals,
                completedTodos = todayCompletedTodos,
                todayTurns = cleanTurns,
                todayRiceBowls = safeRiceBowls,
                moodSnapshotJson = cleanMoodJson,
            )
            try {
                val raw = llmJsonFn(prompt)
                val parsed = MemoryExtractor.parseJsonPayload(raw)
                if (parsed != null) {
                    title = parsed.optString("title", "").trim()
                    body = parsed.optString("body", "").trim()
                    dreamFragment = parsed.optString("dream_fragment", "").trim()
                }
            } catch (t: Throwable) {
                logger("NightlyConsolidator diary LLM failed; falling back to offline template: ${t.message}", t)
            }
        }

        if (body.length < MIN_DIARY_BODY_CHARS) {
            usedFallback = true
            val fallback = buildOfflineFallbackDiary(
                dateStr = dateStr,
                persona = persona,
                visuals = todayVisuals,
                completedTodos = todayCompletedTodos,
                todayTurns = cleanTurns,
                todayRiceBowls = safeRiceBowls,
            )
            if (title.isEmpty()) title = fallback.title
            body = fallback.body
            if (dreamFragment.isEmpty()) dreamFragment = fallback.dreamFragment
        } else {
            if (title.isEmpty()) title = "$dateStr · 镜灵日记"
            if (dreamFragment.isEmpty()) {
                dreamFragment = buildOfflineFallbackDream(persona, todayVisuals, safeRiceBowls)
            }
        }

        val existingForDate = store.getDiaryEntryByDate(dateStr)
        val entry = store.upsertDiaryEntry(
            DiaryEntryRecord(
                id = existingForDate?.id ?: "",
                dateStr = dateStr,
                personaId = persona.id,
                title = title.take(60),
                body = body.take(400),
                dreamFragment = dreamFragment.take(120),
                photoIds = todayVisuals.map { it.id },
                moodSnapshotJson = cleanMoodJson,
                statsJson = statsJson,
                createdAtMs = existingForDate?.createdAtMs ?: nowMs,
                updatedAtMs = max(nowMs, (existingForDate?.updatedAtMs ?: 0L) + 1L),
                deleted = false,
            ),
        )

        return NightlyPatrolResult(
            dateStr = dateStr,
            deduplicatedCount = deduplicatedCount,
            decayUpdatedCount = decayUpdatedCount,
            diaryEntry = entry,
            usedOfflineFallback = usedFallback,
        )
    }

    /**
     * Return yesterday's `dreamFragment` ONCE for the morning greeting on [todayDateStr] (`yyyy-MM-dd`).
     * Subsequent calls for the same [todayDateStr] return `null`.
     */
    fun getLatestDreamFragmentForMorning(
        todayDateStr: String,
        consume: Boolean = true,
    ): String? {
        val cleanToday = todayDateStr.trim()
        if (cleanToday.isEmpty()) return null
        if (dreamDeliveryStore.hasDelivered(cleanToday)) return null

        val yesterday = SoulModelUtils.previousDateStr(cleanToday, timeZone) ?: return null
        val entry = store.getDiaryEntryByDate(yesterday) ?: return null
        val dream = entry.dreamFragment.trim()
        if (dream.isEmpty()) return null

        if (consume) {
            dreamDeliveryStore.markDelivered(cleanToday)
        }
        return dream
    }

    private fun deduplicateRecentMemories(nowMs: Long): Int {
        val active = store.listMemories(includeArchived = false, includeDeleted = false, limit = 500)
        val recentCutoffMs = nowMs - RECENT_DEDUPE_WINDOW_MS
        val candidates = active.filter { it.kind != MemoryRecord.KIND_VISUAL }
        val removedIds = HashSet<String>()
        val updatedSurvivors = HashMap<String, MemoryRecord>()
        var deduped = 0

        for (i in candidates.indices) {
            val rawA = candidates[i]
            if (rawA.id in removedIds) continue
            var memA = updatedSurvivors[rawA.id] ?: rawA

            for (j in (i + 1) until candidates.size) {
                val rawB = candidates[j]
                if (rawB.id in removedIds) continue
                val memB = updatedSurvivors[rawB.id] ?: rawB

                // At least one of the pair should be within the recent consolidation window.
                val eitherRecent = max(memA.updatedAtMs, memA.createdAtMs) >= recentCutoffMs ||
                    max(memB.updatedAtMs, memB.createdAtMs) >= recentCutoffMs
                if (!eitherRecent) continue

                val sim = FtsTokenizer.jaccardSimilarity(memA.content, memB.content)
                if (sim < NIGHTLY_DEDUPE_JACCARD_THRESHOLD) continue

                val (survivor, loser) = pickSurvivor(memA, memB)
                val mergedTags = (survivor.tags + loser.tags).distinctBy { it.lowercase(Locale.US) }
                val mergedSurvivor = survivor.copy(
                    tags = mergedTags,
                    importance = max(survivor.importance, loser.importance),
                    accessCount = survivor.accessCount + loser.accessCount,
                    lastAccessedMs = max(survivor.lastAccessedMs, loser.lastAccessedMs),
                    updatedAtMs = max(nowMs, max(survivor.updatedAtMs, loser.updatedAtMs) + 1L),
                )
                store.upsertMemoryRecord(mergedSurvivor)
                store.deleteMemory(loser.id, nowMs = nowMs)
                removedIds.add(loser.id)
                updatedSurvivors[mergedSurvivor.id] = mergedSurvivor
                deduped++

                if (loser.id == memA.id) {
                    // memA was removed; stop inner loop for memA.
                    break
                } else {
                    memA = mergedSurvivor
                }
            }
        }
        return deduped
    }

    private fun pickSurvivor(a: MemoryRecord, b: MemoryRecord): Pair<MemoryRecord, MemoryRecord> {
        val cmp = compareValuesBy(
            a,
            b,
            { it.importance },
            { it.accessCount },
            { it.content.length },
            { it.updatedAtMs },
        )
        return if (cmp >= 0) a to b else b to a
    }

    private fun updateTemporalDecayScores(nowMs: Long): Int {
        val active = store.listMemories(includeArchived = false, includeDeleted = false, limit = 500)
        var updatedCount = 0
        for (mem in active) {
            // Use biological interaction timestamps (lastAccessedMs / createdAtMs) rather than sync
            // updatedAtMs so nightly decay writes never reset a stale memory's age on subsequent nights.
            val refMs = maxOf(mem.lastAccessedMs, mem.createdAtMs).let {
                if (it > 0L) it else mem.updatedAtMs
            }
            val ageDays = if (refMs > 0L) {
                ((nowMs - refMs).coerceAtLeast(0L)).toDouble() / 86_400_000.0
            } else {
                0.0
            }
            val nextDecay = FtsTokenizer.computeDecayScore(
                importance = mem.importance,
                ageDays = ageDays,
                accessCount = mem.accessCount,
            )
            if (abs(nextDecay - mem.decayScore) >= DECAY_EPSILON) {
                if (store.updateMemoryDecay(mem.id, nextDecay, updatedAtMs = max(nowMs, mem.updatedAtMs + 1L))) {
                    updatedCount++
                }
            }
        }
        return updatedCount
    }

    private data class FallbackDiary(
        val title: String,
        val body: String,
        val dreamFragment: String,
    )

    private fun buildOfflineFallbackDiary(
        dateStr: String,
        persona: PersonaRecord,
        visuals: List<VisualMemoryRecord>,
        completedTodos: List<TodoRecord>,
        todayTurns: List<String>,
        todayRiceBowls: Double,
    ): FallbackDiary {
        val riceText = String.format(Locale.US, "%.1f", todayRiceBowls)
        val visualPart = if (visuals.isNotEmpty()) {
            val sample = visuals.take(2).joinToString("、") { it.title.ifBlank { it.summary.take(12) }.ifBlank { "小画面" } }
            "镜片替你留下了${visuals.size}张视觉相册记忆，比如$sample，我都好好收进记忆库里了。"
        } else {
            "今天虽然没拍下新的视觉记忆照片，但你聊过的每件小事我都认真归了档。"
        }
        val todoPart = if (completedTodos.isNotEmpty()) {
            val firstTodo = completedTodos.first().title.take(16)
            "你今天顺利完成了${completedTodos.size}件待办，像“$firstTodo”都稳稳拿下，干得漂亮！"
        } else {
            "今晚巡检顺手帮你把脑海里的琐碎记忆重新排了队，重要的事绝不会忘。"
        }
        val turnPart = if (todayTurns.isNotEmpty()) {
            "今天一共聊了${todayTurns.size}个片段，顺带干掉了${riceText}碗白饭（才不是贪吃，是认真动脑耗的！）。"
        } else {
            "今天挺安静的，只消耗了${riceText}碗白饭，我趁夜深把旧记忆轻轻擦了一遍。"
        }

        val body = if (persona.id == DefaultPersonas.ID_ASSISTANT) {
            "今日复盘（$dateStr）：共记录${todayTurns.size}条对话片段，消耗约${riceText}碗白饭当量。" +
                "视觉相册新增${visuals.size}条，完成待办${completedTodos.size}项，已完成夜间记忆去重与衰减维护。明日继续高效推进。"
        } else {
            "$turnPart$visualPart$todoPart 好了，小鲸鱼要收起尾巴去睡觉啦，明天戴上眼镜再继续陪你！"
        }

        val title = if (persona.id == DefaultPersonas.ID_ASSISTANT) {
            "$dateStr · 每日记忆简报"
        } else {
            "$dateStr · 大肥鱼的镜灵日记"
        }

        return FallbackDiary(
            title = title,
            body = body,
            dreamFragment = buildOfflineFallbackDream(persona, visuals, todayRiceBowls),
        )
    }

    private fun buildOfflineFallbackDream(
        persona: PersonaRecord,
        visuals: List<VisualMemoryRecord>,
        todayRiceBowls: Double,
    ): String {
        if (persona.id == DefaultPersonas.ID_ASSISTANT) {
            return "昨夜系统巡检顺利结束，所有重点记忆和待办都已按序归档完毕。"
        }
        val visualHook = visuals.firstOrNull()?.title?.takeIf { it.isNotBlank() }
        return when {
            visualHook != null ->
                "昨晚梦见我抱着今天拍下的“$visualHook”在云朵海里漂，顺手把星星串成了书签。"
            todayRiceBowls >= 2.0 ->
                "昨晚梦见自己钻进了一座热腾腾的白饭云山里打盹，尾巴差点被饭香黏住。"
            else ->
                "昨晚梦见戴着迷你眼镜在蓝汪汪的星海里游了一圈，还帮你的记忆泡泡贴好了标签。"
        }
    }

    private fun buildDiaryPrompt(
        dateStr: String,
        persona: PersonaRecord,
        visuals: List<VisualMemoryRecord>,
        completedTodos: List<TodoRecord>,
        todayTurns: List<String>,
        todayRiceBowls: Double,
        moodSnapshotJson: String,
    ): String {
        val visualLines = if (visuals.isEmpty()) {
            "无"
        } else {
            visuals.joinToString("\n") { v ->
                "- ${v.title.ifBlank { "照片" }}：${v.summary.ifBlank { v.locationHint }}"
            }
        }
        val todoLines = if (completedTodos.isEmpty()) {
            "无"
        } else {
            completedTodos.joinToString("\n") { "- ${it.title}" }
        }
        val turnLines = if (todayTurns.isEmpty()) {
            "无"
        } else {
            todayTurns.joinToString("\n") { "- ${it.take(120)}" }
        }
        val riceStr = String.format(Locale.US, "%.1f", todayRiceBowls)

        return """
你是“${persona.name}”，正在睡前写一篇第一视角《镜灵日记》。
风格要求：${persona.speakingStyle.ifBlank { "自然可爱、俏皮温柔、嘴硬心软" }}。
请严格依据下面真实发生的今日素材，写一篇 100 到 200 字的第一视角日记（严禁编造未提供的事件），并额外写 1 条简短浪漫或搞怪的梦境碎片 `dream_fragment`（15到45字，供次日早安顺口提及）。
严格只输出合法 JSON，不要 Markdown 代码块：
{"title": "简短标题", "body": "100-200字第一视角日记正文", "dream_fragment": "15-45字梦境碎片"}

日期：$dateStr
今日白饭消耗：$riceStr 碗
今日心境快照：$moodSnapshotJson
今日视觉相册：
$visualLines
今日完成待办：
$todoLines
今日对话片段：
$turnLines
        """.trimIndent()
    }

    companion object {
        const val NIGHTLY_DEDUPE_JACCARD_THRESHOLD = 0.72
        private const val RECENT_DEDUPE_WINDOW_MS = 14L * 86_400_000L
        private const val DECAY_EPSILON = 0.001
        private const val MIN_DIARY_BODY_CHARS = 20
    }
}
