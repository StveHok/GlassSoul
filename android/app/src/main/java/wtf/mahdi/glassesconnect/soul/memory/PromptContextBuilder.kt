package wtf.mahdi.glassesconnect.soul.memory

import java.util.TimeZone

/**
 * Deterministic, strictly character-budgeted hot-path system prompt builder (zero extra LLM calls).
 *
 * Assembles:
 * 1. Persona prompt + spoken style + Glasses 1-3 sentence / zero-Markdown / tool-honesty rules.
 * 2. Local datetime + `AffectEngine` soft-gating `affectLine`.
 * 3. Compacted `user_profile.md` & `persona_notes.md` digest.
 * 4. Decay-weighted FTS top-K recalled memories (including visual capture timestamps).
 * 5. Dynamic `extraSections` (todos, reminders, morning dream fragment, PC confirmations).
 */
class PromptContextBuilder(
    private val store: SoulDataStore? = null,
    private val memoryEnabled: Boolean = true,
    private val recallTopK: Int = 6,
    private val defaultCharBudget: Int = 4000,
    private val timeZone: TimeZone = TimeZone.getDefault(),
) {
    fun buildSystemPrompt(
        persona: PersonaRecord,
        transcript: String,
        nowMs: Long = System.currentTimeMillis(),
        affectLine: String = "",
        extraSections: List<String> = emptyList(),
        charBudget: Int = defaultCharBudget,
        memoryEnabledOverride: Boolean? = null,
        recallTopKOverride: Int? = null,
    ): String {
        val budget = charBudget.coerceAtLeast(64)
        val useMemory = memoryEnabledOverride ?: memoryEnabled
        val topK = (recallTopKOverride ?: recallTopK).coerceAtLeast(0)

        // 1. Core persona + glasses spoken rules
        val coreParts = ArrayList<String>(3)
        if (persona.systemPrompt.isNotBlank()) {
            coreParts.add(persona.systemPrompt.trim())
        }
        if (persona.speakingStyle.isNotBlank() && persona.speakingStyle.trim() !in persona.systemPrompt) {
            coreParts.add("【口语风格】\n${persona.speakingStyle.trim()}")
        }
        coreParts.add(GLASSES_SPOKEN_RULES)
        val personaSection = coreParts.joinToString("\n\n")

        // 2. Local datetime + affectLine
        val localStamp = SoulModelUtils.formatLocalShortDateTime(nowMs, timeZone)
        val weekday = SoulModelUtils.weekdayZh(nowMs, timeZone)
        val timeLines = ArrayList<String>(2)
        timeLines.add("【当前时间与状态】\n当前本地时间：$localStamp（$weekday）")
        val cleanAffect = affectLine.trim()
        if (persona.moodEnabled && cleanAffect.isNotEmpty()) {
            timeLines.add(cleanAffect)
        }
        val timeSection = timeLines.joinToString("\n")

        // 3. Markdown profile & persona notes digest
        val activeStore = store
        val profileSection = if (useMemory && activeStore != null) {
            val blocks = ArrayList<String>(2)
            runCatching {
                compactMarkdownDigest(activeStore.getMarkdownDoc(MarkdownMemoryMerger.FILE_USER_PROFILE).content)
            }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { blocks.add(it) }
            runCatching {
                compactMarkdownDigest(activeStore.getMarkdownDoc(MarkdownMemoryMerger.FILE_PERSONA_NOTES).content)
            }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { blocks.add(it) }
            if (blocks.isNotEmpty()) "【用户画像与助手笔记】\n${blocks.joinToString("\n\n")}" else ""
        } else {
            ""
        }

        // 4. Decay-weighted FTS top-K recalled memories (with visual capture times)
        val recallSection = if (useMemory && activeStore != null && topK > 0 && transcript.isNotBlank()) {
            val recalled = activeStore.recallMemories(query = transcript, topK = topK, nowMs = nowMs)
            if (recalled.isNotEmpty()) {
                val lines = recalled.map { formatMemoryLine(it, timeZone) }
                "【相关长期记忆】\n${lines.joinToString("\n")}"
            } else {
                ""
            }
        } else {
            ""
        }

        // 5. Extra dynamic sections
        val extraSection = extraSections.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")

        // Deterministic strict budget allocation (matching PC `context_builder.py`)
        val sep = "\n\n"
        val baseCore = "$personaSection$sep$timeSection"
        if (baseCore.length >= budget) {
            if (timeSection.length + sep.length + 32 <= budget) {
                val personaBudget = budget - timeSection.length - sep.length
                return "${truncateText(personaSection, personaBudget)}$sep$timeSection"
            }
            return truncateText(baseCore, budget)
        }

        var remaining = budget - baseCore.length
        var allocatedExtra = ""
        var allocatedRecall = ""
        var allocatedProfile = ""

        val optionalCount = listOf(extraSection, recallSection, profileSection).count { it.isNotEmpty() }
        if (optionalCount > 0 && remaining > sep.length + 16) {
            if (extraSection.isNotEmpty()) {
                val others = (if (recallSection.isNotEmpty()) 1 else 0) + (if (profileSection.isNotEmpty()) 1 else 0)
                val cap = if (others == 0) {
                    remaining - sep.length
                } else {
                    maxOf(120, (remaining * 0.40).toInt()).coerceAtMost(remaining - sep.length)
                }
                if (cap > 0) {
                    allocatedExtra = truncateText(extraSection, cap)
                    remaining -= sep.length + allocatedExtra.length
                }
            }

            if (recallSection.isNotEmpty() && remaining > sep.length + 16) {
                val cap = if (profileSection.isEmpty()) {
                    remaining - sep.length
                } else {
                    maxOf(120, (remaining * 0.60).toInt()).coerceAtMost(remaining - sep.length)
                }
                if (cap > 0) {
                    allocatedRecall = truncateText(recallSection, cap)
                    remaining -= sep.length + allocatedRecall.length
                }
            }

            if (profileSection.isNotEmpty() && remaining > sep.length + 16) {
                val cap = remaining - sep.length
                if (cap > 0) {
                    allocatedProfile = truncateText(profileSection, cap)
                    remaining -= sep.length + allocatedProfile.length
                }
            }
        }

        val finalSections = ArrayList<String>(5).apply {
            add(personaSection)
            add(timeSection)
            if (allocatedProfile.isNotEmpty()) add(allocatedProfile)
            if (allocatedRecall.isNotEmpty()) add(allocatedRecall)
            if (allocatedExtra.isNotEmpty()) add(allocatedExtra)
        }
        val assembled = finalSections.joinToString(sep)
        return if (assembled.length > budget) truncateText(assembled, budget) else assembled
    }

    companion object {
        val GLASSES_SPOKEN_RULES: String = """
【眼镜语音播报规范】
1. 回复将直接转为蓝牙眼镜语音朗读，日常回复保持 1 到 3 句自然口语短句；严禁输出 Markdown 语法、代码块、星号、项目符号列表、表情符号以及括号动作或内心戏。
2. 未收到真实工具成功回执前，绝不声称已记录长期记忆、已设置提醒、已操作电脑文件或已查过网页。
        """.trimIndent()

        private val EMPTY_BULLET_RE = Regex("^[-*•]\\s*[^：:]{1,24}[：:]\\s*$")

        private val KIND_LABELS = mapOf(
            MemoryRecord.KIND_FACT to "事实",
            MemoryRecord.KIND_PREFERENCE to "偏好",
            MemoryRecord.KIND_EPISODE to "经历",
            MemoryRecord.KIND_VISUAL to "视觉记忆",
        )

        internal fun truncateText(text: String, maxChars: Int): String {
            if (maxChars <= 0) return ""
            if (text.length <= maxChars) return text
            if (maxChars == 1) return "…"
            return text.substring(0, maxChars - 1).trimEnd() + "…"
        }

        internal fun compactMarkdownDigest(raw: String): String {
            val kept = ArrayList<String>()
            for (line in raw.lines()) {
                val s = line.trim()
                if (s.isEmpty() || EMPTY_BULLET_RE.matches(s)) continue
                kept.add(s)
            }
            val pruned = ArrayList<String>(kept.size)
            for (i in kept.indices) {
                val line = kept[i]
                if (line.startsWith("#")) {
                    var hasBody = false
                    for (j in (i + 1) until kept.size) {
                        if (kept[j].startsWith("#")) break
                        hasBody = true
                        break
                    }
                    if (!hasBody) continue
                }
                pruned.add(line)
            }
            return pruned.joinToString("\n")
        }

        internal fun formatMemoryLine(hit: RecalledMemory, timeZone: TimeZone): String {
            val item = hit.memory
            if (item.kind == MemoryRecord.KIND_VISUAL) {
                val capMs = if (hit.capturedAtMs > 0L) hit.capturedAtMs else item.createdAtMs
                val capDisplay = SoulModelUtils.formatLocalShortDateTime(capMs, timeZone)
                val locSuffix = if (hit.locationHint.isNotBlank() && hit.locationHint !in item.content) {
                    "（位置：${hit.locationHint}）"
                } else {
                    ""
                }
                val timePart = if (capDisplay.isNotEmpty()) " | 拍摄时间：$capDisplay" else ""
                return "- [视觉记忆$timePart] ${item.content}$locSuffix"
            }
            val label = KIND_LABELS[item.kind] ?: item.kind
            val refMs = if (item.updatedAtMs > 0L) item.updatedAtMs else item.createdAtMs
            val datePart = SoulModelUtils.formatLocalShortDateTime(refMs, timeZone)
            val meta = if (datePart.isNotEmpty()) "$label | $datePart" else label
            return "- [$meta] ${item.content}"
        }
    }
}
