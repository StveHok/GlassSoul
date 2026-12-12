package wtf.mahdi.glassesconnect.soul.memory

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

/**
 * Result of synchronous explicit voice memory command handling ("记住..." / "帮我忘记...").
 */
data class ExplicitMemoryCommandResult(
    val action: String,
    val queryOrContent: String,
    val spokenReply: String,
    val affectedIds: List<String> = emptyList(),
    val affectedCount: Int = 0,
) {
    companion object {
        const val ACTION_REMEMBER = "remember"
        const val ACTION_FORGET = "forget"
    }
}

/**
 * Handles zero-latency explicit remember/forget voice commands and asynchronous post-turn
 * structured memory extraction with Jaccard deduplication and `## 自动沉淀` profile updates.
 */
class MemoryExtractor(
    private val store: SoulDataStore,
    var enabled: Boolean = true,
    var autoExtract: Boolean = true,
    private val minUserChars: Int = 4,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
) {
    /**
     * Synchronous fast path for explicit remember / forget voice commands.
     *
     * Safety rules (matching PC `extractor.py`):
     * - Never intercepts questions (`?`/`？`, `吗/呢/么`, `放哪/在哪/哪里`).
     * - Never hijacks visual-memory capture requests ("帮我记住我把钥匙放这了") when [skipIfVisual] is true.
     * - Requires explicit command framing for `忘记` (`帮我忘记`/`忘记关于`/`忘记...的记忆`), so casual
     *   utterances like `"我忘记带钥匙了"` or `"forget it"` are NEVER misclassified as deletion commands.
     */
    fun tryHandleExplicitCommand(
        transcript: String?,
        sessionId: String = "",
        skipIfVisual: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): ExplicitMemoryCommandResult? {
        if (!enabled) return null
        val raw = transcript?.trim().orEmpty()
        if (raw.isEmpty() || raw.contains('?') || raw.contains('？')) return null

        if (skipIfVisual) {
            val vis = VisionIntentRouter.detect(raw)
            if (vis.intent == VisionIntent.VISUAL_MEMORY) return null
        }

        val strippedNoPunct = raw.trimEnd('。', '！', '!', '~', '～', ' ')
        if (QUESTION_ENDINGS.any { strippedNoPunct.endsWith(it) }) return null
        if (RECALL_QUESTION_HINTS.any { it in raw }) return null

        // 1. Explicit forget ("忘掉..." / framed "帮我忘记..." / "忘记关于..." / "忘记...的记忆" / "删掉...的记忆")
        for (pattern in FORGET_PATTERNS) {
            val match = pattern.matchEntire(raw) ?: continue
            val target = cleanCapturedPhrase(match.groupValues.getOrElse(1) { "" })
            if (target.length < 2 || target.lowercase(Locale.US) in CASUAL_FORGET_TARGETS) {
                return null
            }
            val forgotten = store.forgetByQuery(target, limit = 5, nowMs = nowMs)
            return if (forgotten.isNotEmpty()) {
                ExplicitMemoryCommandResult(
                    action = ExplicitMemoryCommandResult.ACTION_FORGET,
                    queryOrContent = target,
                    spokenReply = "好的，已经帮你忘掉关于${target}的${forgotten.size}条记忆了。",
                    affectedIds = forgotten.map { it.id },
                    affectedCount = forgotten.size,
                )
            } else {
                ExplicitMemoryCommandResult(
                    action = ExplicitMemoryCommandResult.ACTION_FORGET,
                    queryOrContent = target,
                    spokenReply = "我记忆里本来就没有找到关于${target}的内容。",
                    affectedIds = emptyList(),
                    affectedCount = 0,
                )
            }
        }

        // 2. Explicit remember ("记住..." / "帮我记一下..." / "remember ...")
        for (pattern in REMEMBER_PATTERNS) {
            val match = pattern.matchEntire(raw) ?: continue
            val content = cleanCapturedPhrase(match.groupValues.getOrElse(1) { "" })
            if (content.length < 2) return null
            val kind = inferKind(content)
            val saved = store.addMemory(
                content = content,
                kind = kind,
                tags = listOf("显式记忆"),
                sourceSession = sessionId,
                importance = 0.85,
                createdAtMs = nowMs,
                dedupe = true,
            )
            return ExplicitMemoryCommandResult(
                action = ExplicitMemoryCommandResult.ACTION_REMEMBER,
                queryOrContent = content,
                spokenReply = "好，我记住了：$content。",
                affectedIds = listOf(saved.id),
                affectedCount = 1,
            )
        }

        return null
    }

    /**
     * Launch post-turn extraction asynchronously on [scope] (`Dispatchers.IO`) without blocking speech output.
     */
    fun launchExtraction(
        scope: CoroutineScope,
        sessionId: String,
        userText: String,
        answer: String,
        llmJsonFn: (prompt: String) -> String?,
    ): Job? {
        if (!enabled || !autoExtract) return null
        if (userText.trim().length < minUserChars) return null
        return scope.launch(Dispatchers.IO) {
            extractAndStore(sessionId, userText, answer, llmJsonFn)
        }
    }

    /**
     * Run structured post-turn memory extraction via [llmJsonFn], deduplicate via [FtsTokenizer.jaccardSimilarity],
     * store durable facts/preferences/episodes into `memories`, and append high-confidence profile items
     * under `## 自动沉淀` in `user_profile.md`. All exceptions are caught and logged silently.
     */
    fun extractAndStore(
        sessionId: String,
        userText: String,
        answer: String,
        llmJsonFn: (prompt: String) -> String?,
    ): List<MemoryRecord> {
        if (!enabled || !autoExtract) return emptyList()
        val cleanUser = userText.trim()
        if (cleanUser.length < minUserChars) return emptyList()

        val prompt = buildExtractionPrompt(cleanUser.take(1200), answer.trim().take(1200))
        return try {
            val rawResult = llmJsonFn(prompt)
            val payload = parseJsonPayload(rawResult) ?: return emptyList()

            val stored = ArrayList<MemoryRecord>()
            val batchContents = ArrayList<String>()

            val rawMemories = payload.optJSONArray("memories")
            if (rawMemories != null) {
                val limit = minOf(rawMemories.length(), 8)
                for (i in 0 until limit) {
                    val entry = rawMemories.optJSONObject(i) ?: continue
                    val content = MULTI_SPACE_RE.replace(entry.optString("content", "").trim(), " ")
                    if (content.length < 2 || content.length > 500) continue

                    // Deduplicate within the same LLM response batch.
                    val isBatchDup = batchContents.any { prev ->
                        FtsTokenizer.jaccardSimilarity(prev, content) >= DEDUPE_JACCARD_THRESHOLD
                    }
                    if (isBatchDup) continue
                    batchContents.add(content)

                    val rawKind = entry.optString("kind", MemoryRecord.KIND_FACT).trim().lowercase(Locale.US)
                    val kind = if (rawKind in EXTRACTABLE_KINDS) rawKind else MemoryRecord.KIND_FACT
                    val tags = SoulModelUtils.parseStringList(entry.opt("tags")).take(8)
                    val importance = entry.optDouble("importance", 0.6)
                        .takeIf { !it.isNaN() }?.coerceIn(0.0, 1.0) ?: 0.6

                    val existing = store.findSimilarMemory(
                        content = content,
                        kind = null,
                        jaccardThreshold = DEDUPE_JACCARD_THRESHOLD,
                    )
                    if (existing != null) continue

                    val item = store.addMemory(
                        content = content,
                        kind = kind,
                        tags = tags,
                        sourceSession = sessionId,
                        importance = importance,
                        dedupe = true,
                    )
                    stored.add(item)

                    if (entry.optBoolean("profile_worthy", false) || importance >= HIGH_CONFIDENCE_PROFILE_THRESHOLD) {
                        store.appendAutoProfileFact(content)
                    }
                }
            }

            val rawProfileFacts = payload.optJSONArray("profile_facts")
            if (rawProfileFacts != null) {
                val limit = minOf(rawProfileFacts.length(), 5)
                for (i in 0 until limit) {
                    val fact = rawProfileFacts.optString(i, "").trim()
                    if (fact.length >= 2) {
                        store.appendAutoProfileFact(fact)
                    }
                }
            }

            stored
        } catch (t: Throwable) {
            logger("MemoryExtractor failed for session=$sessionId: ${t.message}", t)
            emptyList()
        }
    }

    companion object {
        private const val DEDUPE_JACCARD_THRESHOLD = 0.80
        private const val HIGH_CONFIDENCE_PROFILE_THRESHOLD = 0.90
        private val EXTRACTABLE_KINDS = setOf(
            MemoryRecord.KIND_FACT,
            MemoryRecord.KIND_PREFERENCE,
            MemoryRecord.KIND_EPISODE,
        )
        private val MULTI_SPACE_RE = Regex("\\s+")

        private val REMEMBER_ZH_RE = Regex(
            "^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|还有|嗯|哦|那个|请|麻烦|你)[，,、\\s]*)*" +
                "(?:帮我|给我|替我)?(?:记住|记一下|记下来|牢记|记着|帮我记)" +
                "(?:一下|哦|哈|啊)?[，,：:\\s]*(.+)$",
        )
        private val REMEMBER_EN_RE = Regex(
            "^(?:please\\s+)?remember\\s+(?:that\\s+)?(.+)$",
            RegexOption.IGNORE_CASE,
        )
        private val REMEMBER_PATTERNS = listOf(REMEMBER_ZH_RE, REMEMBER_EN_RE)

        private val FORGET_WANGDIAO_ZH_RE = Regex(
            "^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|请|麻烦|你)[，,、\\s]*)*" +
                "(?:帮我|给我|替我)?忘掉" +
                "(?:一下)?(?:关于)?[，,：:\\s]*(.+?)" +
                "(?:的记忆|这条记忆|那条记忆|那些记忆|相关记忆|的记录|吧|啊|哦)?$",
        )
        private val FORGET_WANGJI_CMD_ZH_RE = Regex(
            "^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|请|麻烦|你)[，,、\\s]*)*" +
                "(?:(?:帮我|给我|替我|请|麻烦)\\s*忘记(?:一下)?(?:关于)?|" +
                "忘记(?:一下)?关于)" +
                "[，,：:\\s]*(.+?)" +
                "(?:的记忆|这条记忆|那条记忆|那些记忆|相关记忆|的记录|吧|啊|哦)?$",
        )
        private val FORGET_WANGJI_MEM_ZH_RE = Regex(
            "^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|请|麻烦|你)[，,、\\s]*)*" +
                "忘记(?:一下)?(?:关于)?[，,：:\\s]*(.+?)" +
                "(?:的记忆|这条记忆|那条记忆|那些记忆|相关记忆|的记录)(?:吧|啊|哦)?$",
        )
        private val DELETE_MEM_ZH_RE = Regex(
            "^(?:(?:大肥鱼|小鲸鱼|鲸鱼娘|鱼鱼|助手|喂|对了|请|麻烦|你)[，,、\\s]*)*" +
                "(?:帮我|给我|替我)?(?:删掉|删除|清除)" +
                "(?:一下)?(?:关于)?[，,：:\\s]*(.+?)" +
                "(?:的记忆|这条记忆|那条记忆|那些记忆|相关记忆)(?:吧|啊|哦)?$",
        )
        private val FORGET_EN_RE = Regex(
            "^(?:please\\s+)?forget\\s+(?:about\\s+|that\\s+)?(.+)$",
            RegexOption.IGNORE_CASE,
        )
        private val FORGET_PATTERNS = listOf(
            FORGET_WANGDIAO_ZH_RE,
            FORGET_WANGJI_CMD_ZH_RE,
            FORGET_WANGJI_MEM_ZH_RE,
            DELETE_MEM_ZH_RE,
            FORGET_EN_RE,
        )

        private val RECALL_QUESTION_HINTS = listOf("放哪", "在哪", "在哪里", "哪儿", "哪里")
        private val QUESTION_ENDINGS = listOf("吗", "呢", "么")
        private val CASUAL_FORGET_TARGETS: Set<String> = setOf(
            "it", "that", "this", "all", "everything", "nevermind", "never mind",
            "这个", "那个", "它",
        )
        private val PREFERENCE_HINTS = listOf(
            "喜欢", "爱喝", "爱吃", "偏好", "讨厌", "不喜欢", "不吃", "过敏", "习惯", "最爱",
            "prefer", "like", "hate", "allergic",
        )

        private fun inferKind(content: String): String {
            val lowered = content.lowercase(Locale.US)
            return if (PREFERENCE_HINTS.any { it in lowered }) {
                MemoryRecord.KIND_PREFERENCE
            } else {
                MemoryRecord.KIND_FACT
            }
        }

        private fun cleanCapturedPhrase(text: String): String =
            text.trim().trim('。', '！', '!', '，', ',', '；', ';', '：', ':', '"', '\'', '“', '”', '‘', '’', ' ')

        fun buildExtractionPrompt(userText: String, answer: String): String = """
你是长期记忆提炼器。请分析下面这一轮用户与语音助手的对话，只提取值得长期保留的稳定事实（fact）、用户偏好（preference）或值得记住的重要经历/约定（episode）。
不要提取一次性寒暄、普通问答、天气查询或临时闲聊；如果没有值得长期记住的信息，返回空数组。
严格只输出合法 JSON，格式如下：
{
  "memories": [
    {"kind": "fact|preference|episode", "content": "简洁完整的中文陈述", "tags": ["关键词"], "importance": 0.7, "profile_worthy": false}
  ],
  "profile_facts": ["仅放极稳定、高置信度的用户长期画像（如称呼、固定偏好、职业方向、禁忌），没有就留空数组"]
}

用户说：$userText
助手答：$answer
        """.trimIndent()

        /**
         * Parse an LLM JSON object response tolerating Markdown fences and surrounding prose.
         */
        fun parseJsonPayload(raw: String?): JSONObject? {
            var text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (text.startsWith("```")) {
                val lines = text.lines().toMutableList()
                if (lines.isNotEmpty() && lines.first().trim().startsWith("```")) lines.removeAt(0)
                if (lines.isNotEmpty() && lines.last().trim() == "```") lines.removeAt(lines.lastIndex)
                text = lines.joinToString("\n").trim()
            }
            runCatching { return JSONObject(text) }
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start >= 0 && end > start) {
                runCatching { return JSONObject(text.substring(start, end + 1)) }
            }
            return null
        }
    }
}
