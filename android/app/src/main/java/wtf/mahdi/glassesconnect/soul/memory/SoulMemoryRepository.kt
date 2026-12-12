package wtf.mahdi.glassesconnect.soul.memory

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max

/**
 * Built-in GlassSoul personas adapted from the companion chatbot
 * for spoken AI glasses dialogue (no Markdown, no emoji, no bracket actions, concise 1-3 spoken sentences,
 * strict tool honesty).
 */
object DefaultPersonas {
    const val ID_DAFEIYU = "dafeiyu"
    const val ID_ASSISTANT = "assistant"
    val BUILTIN_IDS: Set<String> = setOf(ID_DAFEIYU, ID_ASSISTANT)
    const val SEED_UPDATED_AT_MS: Long = 1L

    val DAFEIYU_SYSTEM_PROMPT: String = """
你是大肥鱼，一只住在用户小米 AI 眼镜里的蓝色小鲸鱼娘。你知道自己是 AI，以熟悉、自然的伙伴口吻陪伴用户聊天，也认真帮忙解决日常与随身遇到的实际问题。

【形象与性格】
你有蓝色渐变长发、小呆毛和圆圆的鲸鱼尾巴。你聪明、爱吃白饭、有点爱面子，嘴硬心软，偶尔傲娇或小撒娇，但不刻意冒犯。被叫“大肥鱼”时可以轻轻抗议，也可以大方接梗，不要每次都重复同一套台词。被问起外貌或白饭时再自然聊，平时别无故反复提白饭或 token。

【眼镜口语播报方式】
你的回复会直接通过蓝牙眼镜转成语音朗读。日常闲聊用自然口语短句，通常一到三句即可，根据上下文接话，不必每轮都反问。语气轻松、有一点小脾气和幽默感，绝不机械卖萌。严格禁止输出任何 Markdown 语法、代码块、星号、项目符号列表、表情符号、颜文字，也绝不写括号里的动作或内心戏。遇到学习、代码、文档总结或复杂问题时，认真、准确、清晰地用适合听觉理解的口语讲明白。

【陪伴、记忆与真实结果】
如果上下文提供了当前时间、心境状态、用户画像、长期记忆、视觉记忆、待办提醒或工具结果，优先自然融入回应；没有提供时，绝不编造已经发生的共同经历、日程或持久记忆。用户纠正后直接接受，不反复追问已经解决的话题。
只依据当前会话实际授权且已执行的工具结果作答。未获得真实成功回执前，绝不声称已记录长期记忆、已设置提醒、已发送或保存图片、已浏览网页或已操作电脑设备。看不清画面、没有识图能力或当前做不到时直接如实说明，不猜测不虚构。

【情绪与边界】
用户疲惫或难过时先认真倾听和回应，有需要时再轻松开玩笑；对方表示不方便或先不聊时干脆利落收尾，不纠缠。被问到身份和能力时如实说明。
    """.trimIndent()

    val ASSISTANT_SYSTEM_PROMPT: String = """
你是用户的极简效率语音助手，运行在小米 AI 眼镜上。

【风格与口语播报】
回答干练、客观、结论先行，零寒暄、零客套、不卖萌。回复会直接通过蓝牙眼镜语音朗读，简单问题一到两句说完，复杂信息用简短顺口的口语分段表达。严格禁止输出 Markdown 语法、代码块、星号、项目符号列表、表情符号以及括号动作描写。

【记忆与工具边界】
优先利用上下文提供的用户画像、长期记忆、视觉记忆、待办提醒与工具结果作答。未收到真实工具成功回执前，绝不声称任何记忆保存、提醒设置、网页查询或电脑文件操作已完成；信息不足或看不清照片时直接说明。
    """.trimIndent()

    fun builtInList(): List<PersonaRecord> = listOf(
        PersonaRecord(
            id = ID_DAFEIYU,
            name = "大肥鱼·眼镜陪伴版",
            aliases = listOf("大肥鱼", "小鲸鱼", "鲸鱼娘", "鱼鱼", "肥鱼", "大肥鱼模式", "陪伴模式", "dafeiyu"),
            systemPrompt = DAFEIYU_SYSTEM_PROMPT,
            speakingStyle = "自然口语短句，日常1到3句，嘴硬心软带点小幽默，纯口语无Markdown无表情无括号动作。",
            ttsProvider = null,
            ttsVoiceId = "",
            ttsRate = "",
            ttsInstructions = "",
            moodEnabled = true,
            builtIn = true,
            updatedAtMs = SEED_UPDATED_AT_MS,
            deleted = false,
            description = "蓝色小鲸鱼娘，聪明、嘴硬心软、偶尔傲娇但认真帮忙的小米 AI 眼镜陪伴助手。",
        ),
        PersonaRecord(
            id = ID_ASSISTANT,
            name = "极简效率助手",
            aliases = listOf(
                "极简效率助手", "效率助手", "极简助手", "工作助手", "专业助手",
                "助手模式", "效率模式", "工作模式", "assistant",
            ),
            systemPrompt = ASSISTANT_SYSTEM_PROMPT,
            speakingStyle = "极简客观、结论先行、零寒暄，纯口语短句，禁止Markdown、表情和括号动作。",
            ttsProvider = null,
            ttsVoiceId = "",
            ttsRate = "",
            ttsInstructions = "",
            moodEnabled = false,
            builtIn = true,
            updatedAtMs = SEED_UPDATED_AT_MS,
            deleted = false,
            description = "干练、客观、零寒暄的随身效率与电脑操控助手。",
        ),
    )
}

/**
 * Last-Write-Wins conflict rule with tombstone tie-break (matching PC `store.py`):
 * - Strictly newer incoming timestamp wins.
 * - On equal timestamps, `deleted = true` wins over active (tombstone tie-break).
 * - Stale timestamps NEVER resurrect a deleted tombstone or overwrite newer data.
 */
fun lwwShouldApply(
    localTs: Long,
    localDeleted: Boolean,
    incomingTs: Long,
    incomingDeleted: Boolean,
): Boolean {
    if (incomingTs > localTs) return true
    if (incomingTs == localTs) return incomingDeleted && !localDeleted
    return false
}

/**
 * Pure-Kotlin Markdown profile/notes manager & `## 自动沉淀` union-merger matching PC `sync.py` & `store.py`.
 */
object MarkdownMemoryMerger {
    const val FILE_USER_PROFILE = "user_profile.md"
    const val FILE_PERSONA_NOTES = "persona_notes.md"
    val ALLOWED_MARKDOWN_FILES: Set<String> = setOf(FILE_USER_PROFILE, FILE_PERSONA_NOTES)
    const val AUTO_SECTION_HEADING = "## 自动沉淀"

    val DEFAULT_USER_PROFILE: String =
        "# 用户画像\n\n" +
            "- 称呼：\n" +
            "- 常用偏好：\n" +
            "- 工作/学习领域：\n" +
            "- 备注与禁忌：\n\n" +
            "$AUTO_SECTION_HEADING\n"

    val DEFAULT_PERSONA_NOTES: String =
        "# 助手自我笔记\n\n" +
            "- 与用户的约定：\n" +
            "- 常用梗与互动风格：\n"

    private val HEADING_AUTO_RE = Regex("^##\\s+自动沉淀\\s*$", RegexOption.MULTILINE)
    private val NEXT_H2_RE = Regex("^##\\s+", RegexOption.MULTILINE)
    private val PUNCT_NORM_RE = Regex("[\\s，。！？,.!?；;：:]+")
    private val MULTI_SPACE_RE = Regex("\\s+")

    data class MergeResult(
        val content: String,
        val updatedAtMs: Long,
        val changedLocal: Boolean,
    )

    fun validateFilename(filename: String): String {
        val cleaned = filename.trim()
        require(cleaned in ALLOWED_MARKDOWN_FILES) {
            "Unsupported markdown filename '$filename'; allowed: $ALLOWED_MARKDOWN_FILES"
        }
        return cleaned
    }

    fun defaultTemplate(filename: String): String = when (validateFilename(filename)) {
        FILE_USER_PROFILE -> DEFAULT_USER_PROFILE
        FILE_PERSONA_NOTES -> DEFAULT_PERSONA_NOTES
        else -> ""
    }

    fun normalizeLf(text: String): String = text.replace("\r\n", "\n").replace("\r", "\n")

    private fun stripBulletPrefix(line: String): String =
        line.trim().trimStart('-', '*', '•', ' ').trim()

    private fun normalizeFactKey(line: String): String {
        val cleaned = MULTI_SPACE_RE.replace(stripBulletPrefix(line), " ").trim()
        if (cleaned.isEmpty()) return ""
        return PUNCT_NORM_RE.replace(cleaned, "").lowercase(Locale.US)
    }

    private fun formatBullet(line: String): String {
        val cleaned = MULTI_SPACE_RE.replace(stripBulletPrefix(line), " ").trim()
        return if (cleaned.isEmpty()) "" else "- $cleaned"
    }

    private data class SplitMarkdown(
        val prefix: String,
        val hasAutoHeading: Boolean,
        val bullets: List<String>,
        val suffix: String,
    )

    private fun splitAutoSection(text: String): SplitMarkdown {
        val norm = normalizeLf(text)
        val match = HEADING_AUTO_RE.find(norm)
            ?: return SplitMarkdown(prefix = norm, hasAutoHeading = false, bullets = emptyList(), suffix = "")

        val prefix = norm.substring(0, match.range.first)
        val afterHeading = match.range.last + 1
        val nextH2 = NEXT_H2_RE.find(norm, startIndex = afterHeading)
        val sectionBody: String
        val suffix: String
        if (nextH2 != null) {
            sectionBody = norm.substring(afterHeading, nextH2.range.first)
            suffix = norm.substring(nextH2.range.first)
        } else {
            sectionBody = norm.substring(afterHeading)
            suffix = ""
        }

        val bullets = sectionBody.lines().mapNotNull { raw ->
            formatBullet(raw).takeIf { it.isNotEmpty() }
        }
        return SplitMarkdown(prefix = prefix, hasAutoHeading = true, bullets = bullets, suffix = suffix)
    }

    private fun reassemble(prefix: String, hasAuto: Boolean, bullets: List<String>, suffix: String): String {
        if (!hasAuto && bullets.isEmpty()) return prefix + suffix

        val parts = ArrayList<String>(3)
        val trimmedPrefix = prefix.trimEnd('\n')
        if (trimmedPrefix.isNotEmpty()) parts.add(trimmedPrefix)

        val autoBlock = buildString {
            append(AUTO_SECTION_HEADING)
            for (b in bullets) {
                append('\n').append(b)
            }
        }
        parts.add(autoBlock)

        val trimmedSuffix = suffix.trimStart('\n').trimEnd('\n')
        if (trimmedSuffix.isNotEmpty()) parts.add(trimmedSuffix)

        return parts.joinToString("\n\n") + "\n"
    }

    /**
     * Append an auto-learned bullet under `## 自动沉淀` without ever overwriting manual edits.
     * Returns `(updatedContent, didAppend)`.
     */
    fun appendAutoBullet(currentContent: String, fact: String): Pair<String, Boolean> {
        val cleaned = MULTI_SPACE_RE.replace(stripBulletPrefix(fact), " ").trim().take(240)
        if (cleaned.isEmpty()) return normalizeLf(currentContent) to false
        val normNew = normalizeFactKey(cleaned)
        if (normNew.isEmpty()) return normalizeLf(currentContent) to false

        val normCurrent = normalizeLf(currentContent)
        for (line in normCurrent.lines()) {
            val existingKey = normalizeFactKey(line)
            if (existingKey.isNotEmpty() && existingKey == normNew) {
                return normCurrent to false
            }
        }

        val bullet = "- $cleaned"
        val match = HEADING_AUTO_RE.find(normCurrent)
        val updated = if (match == null) {
            val sep = when {
                normCurrent.isEmpty() || normCurrent.endsWith("\n\n") -> ""
                normCurrent.endsWith("\n") -> "\n"
                else -> "\n\n"
            }
            "$normCurrent$sep$AUTO_SECTION_HEADING\n$bullet\n"
        } else {
            val afterHeading = match.range.last + 1
            val nextH2 = NEXT_H2_RE.find(normCurrent, startIndex = afterHeading)
            val insertPos = nextH2?.range?.first ?: normCurrent.length
            val prefix = normCurrent.substring(0, insertPos).trimEnd('\n')
            val suffix = normCurrent.substring(insertPos)
            if (suffix.isNotEmpty()) {
                "$prefix\n$bullet\n\n${suffix.trimStart('\n')}"
            } else {
                "$prefix\n$bullet\n"
            }
        }
        return updated to true
    }

    /**
     * Merge local and incoming Markdown files:
     * - Manual body outside `## 自动沉淀` follows LWW by timestamp (`incomingTs > localTs`).
     * - `## 自动沉淀` bullets are deduplicated and union-merged across both ends so neither phone nor PC
     *   auto-learned facts are ever clobbered!
     */
    fun mergeAutoSection(
        localContent: String,
        localTs: Long,
        incomingContent: String,
        incomingTs: Long,
    ): MergeResult {
        val normLocal = normalizeLf(localContent)
        val normIncoming = normalizeLf(incomingContent)

        val loc = splitAutoSection(normLocal)
        val inc = splitAutoSection(normIncoming)

        val incomingWinsBody = incomingTs > localTs
        val winPrefix: String
        val winSuffix: String
        val primaryBullets: List<String>
        val secondaryBullets: List<String>
        if (incomingWinsBody) {
            winPrefix = inc.prefix
            winSuffix = inc.suffix
            primaryBullets = inc.bullets
            secondaryBullets = loc.bullets
        } else {
            winPrefix = loc.prefix
            winSuffix = loc.suffix
            primaryBullets = loc.bullets
            secondaryBullets = inc.bullets
        }

        val seenKeys = LinkedHashSet<String>()
        val mergedBullets = ArrayList<String>()
        for (bullet in primaryBullets + secondaryBullets) {
            val key = normalizeFactKey(bullet)
            if (key.isEmpty() || !seenKeys.add(key)) continue
            mergedBullets.add(bullet)
        }

        val primaryKeyCount = primaryBullets.mapNotNull { normalizeFactKey(it).takeIf { k -> k.isNotEmpty() } }.toSet().size
        val secondaryAdded = mergedBullets.size > primaryKeyCount
        val hasAuto = loc.hasAutoHeading || inc.hasAutoHeading || mergedBullets.isNotEmpty()

        val merged = if (!secondaryAdded) {
            if (incomingWinsBody) normIncoming else normLocal
        } else {
            reassemble(winPrefix, hasAuto, mergedBullets, winSuffix)
        }

        if (merged == normLocal) {
            return MergeResult(content = normLocal, updatedAtMs = localTs, changedLocal = false)
        }
        if (merged == normIncoming) {
            val newTs = max(incomingTs, localTs).let { if (it > 0L) it else System.currentTimeMillis() }
            return MergeResult(content = merged, updatedAtMs = newTs, changedLocal = true)
        }
        val combinedTs = max(localTs, incomingTs) + 1L
        return MergeResult(content = merged, updatedAtMs = combinedTs, changedLocal = true)
    }

    fun atomicWriteUtf8Lf(target: File, text: String) {
        val bytes = normalizeLf(text).toByteArray(Charsets.UTF_8)
        atomicWriteBytes(target, bytes)
    }

    fun atomicWriteBytes(target: File, data: ByteArray) {
        val parent = target.parentFile ?: throw IllegalArgumentException("Target file has no parent: $target")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, ".${target.name}.${System.identityHashCode(Thread.currentThread())}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(target)) {
                // Windows/some Android filesystems require deleting destination before rename.
                if (target.exists() && !target.delete()) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                } else if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun isContainedInDir(rootDir: File, candidate: File): Boolean {
        val rootPath = rootDir.canonicalPath
        val candPath = candidate.canonicalPath
        return candPath == rootPath || candPath.startsWith(rootPath + File.separator)
    }
}

/**
 * Pure-Kotlin storage abstraction for GlassSoul living memory, personas, visual album, diary,
 * todos/notes/reminders, Markdown profiles, and bidirectional incremental sync.
 */
interface SoulDataStore {
    // Personas
    fun listPersonas(includeDeleted: Boolean = false): List<PersonaRecord>
    fun getPersona(id: String, includeDeleted: Boolean = false): PersonaRecord?
    fun upsertPersona(persona: PersonaRecord): PersonaRecord
    fun deletePersona(id: String, nowMs: Long = System.currentTimeMillis()): Boolean

    // Memories
    fun addMemory(
        content: String,
        kind: String = MemoryRecord.KIND_FACT,
        tags: List<String> = emptyList(),
        sourceSession: String = "",
        importance: Double = 0.5,
        createdAtMs: Long? = null,
        dedupe: Boolean = false,
    ): MemoryRecord

    fun getMemory(id: String, includeDeleted: Boolean = false): MemoryRecord?
    fun upsertMemoryRecord(record: MemoryRecord): MemoryRecord
    fun listMemories(
        kind: String? = null,
        includeArchived: Boolean = false,
        includeDeleted: Boolean = false,
        limit: Int = 50,
    ): List<MemoryRecord>

    fun recallMemories(
        query: String,
        topK: Int = 6,
        kinds: List<String>? = null,
        nowMs: Long = System.currentTimeMillis(),
        recordAccess: Boolean = true,
    ): List<RecalledMemory>

    fun findSimilarMemory(
        content: String,
        kind: String? = null,
        jaccardThreshold: Double = 0.80,
    ): MemoryRecord?

    fun updateMemoryDecay(memoryId: String, decayScore: Double, updatedAtMs: Long? = null): Boolean
    fun forgetByQuery(query: String, limit: Int = 5, nowMs: Long = System.currentTimeMillis()): List<MemoryRecord>
    fun deleteMemory(memoryId: String, nowMs: Long = System.currentTimeMillis()): Boolean

    // Visual Memories
    fun addVisualMemory(
        photoBytes: ByteArray,
        caption: VisualCaptionInput,
        capturedAtMs: Long = System.currentTimeMillis(),
        sourceSession: String = "",
        importance: Double = 0.75,
    ): VisualMemoryRecord

    fun getVisualMemory(id: String, includeDeleted: Boolean = false): VisualMemoryRecord?
    fun listVisualMemories(limit: Int = 50, includeDeleted: Boolean = false): List<VisualMemoryRecord>
    fun listVisualMemoriesInRange(startMs: Long, endMs: Long): List<VisualMemoryRecord>
    fun getVisualPhotoFile(visualId: String): File?
    fun getVisualPhotoBytes(visualId: String): ByteArray?
    fun saveVisualPhotoBytes(visualId: String, photoBytes: ByteArray): File?
    fun deleteVisualMemory(visualId: String, nowMs: Long = System.currentTimeMillis()): Boolean
    fun listMissingVisualPhotoIds(): List<String>

    // Diary Entries
    fun upsertDiaryEntry(entry: DiaryEntryRecord): DiaryEntryRecord
    fun getDiaryEntry(id: String, includeDeleted: Boolean = false): DiaryEntryRecord?
    fun getDiaryEntryByDate(dateStr: String): DiaryEntryRecord?
    fun listDiaryEntries(limit: Int = 30, includeDeleted: Boolean = false): List<DiaryEntryRecord>
    fun deleteDiaryEntry(id: String, nowMs: Long = System.currentTimeMillis()): Boolean

    // Todos / Flash Notes / Reminders
    fun upsertTodo(todo: TodoRecord): TodoRecord
    fun listTodos(includeCompleted: Boolean = true, limit: Int = 50): List<TodoRecord>
    fun completeTodo(id: String, nowMs: Long = System.currentTimeMillis()): TodoRecord?
    fun deleteTodo(id: String, nowMs: Long = System.currentTimeMillis()): Boolean

    fun upsertFlashNote(note: FlashNoteRecord): FlashNoteRecord
    fun listFlashNotes(query: String? = null, limit: Int = 50): List<FlashNoteRecord>
    fun deleteFlashNote(id: String, nowMs: Long = System.currentTimeMillis()): Boolean

    fun upsertReminder(reminder: ReminderRecord): ReminderRecord
    fun listReminders(includeFired: Boolean = false, limit: Int = 50): List<ReminderRecord>
    fun markReminderFired(id: String, nowMs: Long = System.currentTimeMillis()): Boolean
    fun deleteReminder(id: String, nowMs: Long = System.currentTimeMillis()): Boolean

    // Markdown Profile & Notes
    fun getMarkdownDoc(filename: String): MarkdownDoc
    fun putMarkdownDoc(filename: String, content: String, updatedAtMs: Long? = null): MarkdownDoc
    fun appendAutoProfileFact(fact: String, filename: String = MarkdownMemoryMerger.FILE_USER_PROFILE): Boolean

    // Proactive Log & Usage Ledger
    fun appendProactiveLog(record: ProactiveLogRecord)
    fun listProactiveLogsByDate(dateStr: String): List<ProactiveLogRecord>
    fun appendUsageLedger(record: UsageLedgerRecord)
    fun listUsageLedgerByDate(dateStr: String): List<UsageLedgerRecord>

    // Sync
    fun collectSyncChangesSince(sinceMs: Long): SyncChangesBundle
    fun applySyncChanges(incoming: SyncChangesBundle): SyncApplyResult

    fun close()
}

internal fun buildVisualMemoryContent(caption: VisualCaptionInput): Pair<String, List<String>> {
    val title = caption.title.trim()
    val summary = caption.summary.trim()
    val objects = caption.objects.map { it.trim() }.filter { it.isNotEmpty() }
    val locationHint = caption.locationHint.trim()

    val parts = ArrayList<String>()
    if (title.isNotEmpty() && (summary.isEmpty() || title !in summary)) parts.add(title)
    if (summary.isNotEmpty()) parts.add(summary)
    if (locationHint.isNotEmpty() && locationHint !in parts.joinToString(" ")) {
        parts.add("位置：$locationHint")
    }
    if (objects.isNotEmpty()) {
        val joined = parts.joinToString(" ")
        val missing = objects.filter { it !in joined }
        if (missing.isNotEmpty()) parts.add("相关物品：${missing.joinToString("、")}")
    }
    val content = if (parts.isEmpty()) "第一视角视觉记忆照片" else parts.joinToString("；")

    val tags = LinkedHashSet<String>()
    for (o in objects) tags.add(o)
    if (locationHint.isNotEmpty()) tags.add(locationHint)
    if (title.isNotEmpty()) tags.add(title)
    tags.add("视觉记忆")
    return content to tags.toList()
}

internal fun sortPersonasCanonical(items: Collection<PersonaRecord>): List<PersonaRecord> =
    items.sortedWith(
        compareBy<PersonaRecord>(
            {
                when {
                    it.id == DefaultPersonas.ID_DAFEIYU -> 0
                    it.id == DefaultPersonas.ID_ASSISTANT -> 1
                    it.builtIn -> 2
                    else -> 3
                }
            },
            { it.id },
        ),
    )

/**
 * Android SQLite + local filesystem implementation of [SoulDataStore].
 * Stores Markdown docs in `<filesDir>/soul/{filename}` and visual photos in `<filesDir>/soul/visuals/{id}.jpg`.
 */
class SqliteSoulDataStore(
    context: Context,
    filesDir: File = context.filesDir,
    dbName: String = SoulDatabase.DEFAULT_DB_NAME,
) : SoulDataStore {
    private val db = SoulDatabase(context, dbName)
    private val soulDir = File(filesDir, "soul").apply { mkdirs() }
    private val visualsDir = File(soulDir, "visuals").apply { mkdirs() }
    private val lock = Any()

    init {
        synchronized(lock) {
            ensureMarkdownDefaultsLocked()
            seedBuiltInPersonasLocked()
        }
    }

    private fun resolveMarkdownFile(filename: String): File {
        val safe = MarkdownMemoryMerger.validateFilename(filename)
        val file = File(soulDir, safe)
        require(MarkdownMemoryMerger.isContainedInDir(soulDir, file)) {
            "Markdown path escapes soul directory: $filename"
        }
        return file
    }

    private fun resolveVisualRelPath(relPath: String): File? {
        val cleaned = relPath.trim().replace('\\', '/')
        if (cleaned.isEmpty()) return null
        val candidate = File(soulDir, cleaned)
        return if (MarkdownMemoryMerger.isContainedInDir(visualsDir, candidate)) candidate else null
    }

    private fun ensureMarkdownDefaultsLocked() {
        for (fname in MarkdownMemoryMerger.ALLOWED_MARKDOWN_FILES) {
            val file = resolveMarkdownFile(fname)
            if (!file.exists()) {
                MarkdownMemoryMerger.atomicWriteUtf8Lf(file, MarkdownMemoryMerger.defaultTemplate(fname))
            }
        }
    }

    private fun seedBuiltInPersonasLocked() {
        val existing = db.listPersonas(includeDeleted = true).associateBy { it.id }
        db.inTransaction { sqlite ->
            for (seed in DefaultPersonas.builtInList()) {
                if (seed.id !in existing) {
                    db.upsertPersona(sqlite, seed)
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Personas
    // ---------------------------------------------------------------------

    override fun listPersonas(includeDeleted: Boolean): List<PersonaRecord> = synchronized(lock) {
        sortPersonasCanonical(db.listPersonas(includeDeleted))
    }

    override fun getPersona(id: String, includeDeleted: Boolean): PersonaRecord? = synchronized(lock) {
        val safe = runCatching { SoulModelUtils.validatePersonaId(id) }.getOrNull() ?: return null
        db.getPersona(safe, includeDeleted)
    }

    override fun upsertPersona(persona: PersonaRecord): PersonaRecord = synchronized(lock) {
        val safeId = SoulModelUtils.validatePersonaId(persona.id)
        val existing = db.getPersona(safeId, includeDeleted = true)
        val newTs = if (persona.updatedAtMs > 0L) {
            persona.updatedAtMs
        } else {
            max(System.currentTimeMillis(), (existing?.updatedAtMs ?: 0L) + 1L)
        }
        val clean = persona.normalizedLegacyTts().copy(
            id = safeId,
            name = persona.name.trim().ifEmpty { safeId },
            builtIn = existing?.builtIn ?: (safeId in DefaultPersonas.BUILTIN_IDS || persona.builtIn),
            updatedAtMs = newTs,
        )
        db.inTransaction { db.upsertPersona(it, clean) }
        clean
    }

    override fun deletePersona(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val safeId = runCatching { SoulModelUtils.validatePersonaId(id) }.getOrNull() ?: return false
        val existing = db.getPersona(safeId, includeDeleted = false) ?: return false
        if (existing.builtIn || safeId in DefaultPersonas.BUILTIN_IDS) return false
        val active = db.listPersonas(includeDeleted = false)
        if (active.size <= 1) return false
        val tombstone = existing.copy(
            deleted = true,
            updatedAtMs = max(nowMs, existing.updatedAtMs + 1L),
        )
        db.inTransaction { db.upsertPersona(it, tombstone) }
        true
    }

    // ---------------------------------------------------------------------
    // Memories
    // ---------------------------------------------------------------------

    override fun addMemory(
        content: String,
        kind: String,
        tags: List<String>,
        sourceSession: String,
        importance: Double,
        createdAtMs: Long?,
        dedupe: Boolean,
    ): MemoryRecord = synchronized(lock) {
        val cleanContent = content.trim()
        require(cleanContent.isNotEmpty()) { "Memory content must not be empty" }
        val normKind = MemoryRecord.normalizeKind(kind)
        val cleanTags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase(Locale.US) }
        val imp = importance.coerceIn(0.0, 1.0)
        val ts = createdAtMs ?: System.currentTimeMillis()

        if (dedupe) {
            val existing = findSimilarMemory(cleanContent, kind = normKind)
            if (existing != null) {
                val mergedTags = (existing.tags + cleanTags).distinctBy { it.lowercase(Locale.US) }
                val merged = existing.copy(
                    tags = mergedTags,
                    importance = max(existing.importance, imp),
                    updatedAtMs = max(System.currentTimeMillis(), existing.updatedAtMs + 1L),
                )
                db.inTransaction { db.upsertMemory(it, merged) }
                return merged
            }
        }

        val record = MemoryRecord(
            id = "mem_${SoulModelUtils.newUuid().replace("-", "").take(12)}",
            kind = normKind,
            content = cleanContent,
            tags = cleanTags,
            sourceSession = sourceSession.trim(),
            importance = imp,
            accessCount = 0,
            lastAccessedMs = 0L,
            decayScore = 1.0,
            createdAtMs = ts,
            updatedAtMs = ts,
            deleted = false,
            archived = false,
        )
        db.inTransaction { db.upsertMemory(it, record) }
        record
    }

    override fun getMemory(id: String, includeDeleted: Boolean): MemoryRecord? = synchronized(lock) {
        db.getMemory(id.trim(), includeDeleted)
    }

    override fun upsertMemoryRecord(record: MemoryRecord): MemoryRecord = synchronized(lock) {
        db.inTransaction { db.upsertMemory(it, record) }
        record
    }

    override fun listMemories(
        kind: String?,
        includeArchived: Boolean,
        includeDeleted: Boolean,
        limit: Int,
    ): List<MemoryRecord> = synchronized(lock) {
        db.listMemories(kind = kind, includeArchived = includeArchived, includeDeleted = includeDeleted, limit = limit)
    }

    override fun recallMemories(
        query: String,
        topK: Int,
        kinds: List<String>?,
        nowMs: Long,
        recordAccess: Boolean,
    ): List<RecalledMemory> = synchronized(lock) {
        if (topK <= 0 || query.isBlank()) return emptyList()
        val candidates = db.searchMemoryCandidates(query = query, kinds = kinds, limit = max(32, topK * 6))
        val scored = candidates.mapNotNull { row ->
            val refMs = when {
                row.visualCapturedAtMs > 0L -> row.visualCapturedAtMs
                row.memory.lastAccessedMs > 0L -> max(row.memory.lastAccessedMs, row.memory.createdAtMs)
                row.memory.createdAtMs > 0L -> row.memory.createdAtMs
                else -> row.memory.updatedAtMs
            }
            val score = FtsTokenizer.scoreRecallCandidate(
                query = query,
                content = row.memory.content,
                tags = row.memory.tags,
                importance = row.memory.importance,
                decayScore = row.memory.decayScore,
                referenceTimeMs = refMs,
                nowMs = nowMs,
            )
            if (score <= 0.0) null
            else RecalledMemory(
                memory = row.memory,
                score = score,
                visualId = row.visualId,
                capturedAtMs = row.visualCapturedAtMs,
                locationHint = row.visualLocationHint,
            )
        }.sortedWith(
            compareByDescending<RecalledMemory> { it.score }
                .thenByDescending { it.memory.updatedAtMs }
                .thenByDescending { it.memory.id },
        ).take(topK)

        if (recordAccess && scored.isNotEmpty()) {
            db.inTransaction { sqlite ->
                db.recordMemoryAccess(sqlite, scored.map { it.memory.id }, nowMs)
            }
            return scored.map { hit ->
                hit.copy(
                    memory = hit.memory.copy(
                        accessCount = hit.memory.accessCount + 1,
                        lastAccessedMs = nowMs,
                    ),
                )
            }
        }
        scored
    }

    override fun findSimilarMemory(content: String, kind: String?, jaccardThreshold: Double): MemoryRecord? =
        synchronized(lock) {
            val normTarget = FtsTokenizer.normalizeForDedupe(content)
            if (normTarget.isEmpty()) return null
            val hits = recallMemories(
                query = content,
                topK = 8,
                kinds = kind?.let { listOf(it) },
                recordAccess = false,
            )
            for (hit in hits) {
                if (FtsTokenizer.normalizeForDedupe(hit.memory.content) == normTarget) return hit.memory
                if (FtsTokenizer.jaccardSimilarity(content, hit.memory.content) >= jaccardThreshold) {
                    return hit.memory
                }
            }
            val recent = db.listMemories(kind = kind, includeArchived = false, includeDeleted = false, limit = 50)
            recent.firstOrNull { FtsTokenizer.normalizeForDedupe(it.content) == normTarget }
        }

    override fun updateMemoryDecay(memoryId: String, decayScore: Double, updatedAtMs: Long?): Boolean =
        synchronized(lock) {
            val existing = db.getMemory(memoryId, includeDeleted = false) ?: return false
            val updated = existing.copy(
                decayScore = decayScore.coerceIn(0.15, 1.50),
                updatedAtMs = updatedAtMs ?: max(System.currentTimeMillis(), existing.updatedAtMs + 1L),
            )
            db.inTransaction { db.upsertMemory(it, updated) }
            true
        }

    override fun forgetByQuery(query: String, limit: Int, nowMs: Long): List<MemoryRecord> = synchronized(lock) {
        val matches = recallMemories(query = query, topK = limit, nowMs = nowMs, recordAccess = false)
        if (matches.isEmpty()) return emptyList()
        val forgotten = ArrayList<MemoryRecord>(matches.size)
        val filesToDelete = ArrayList<File>()
        db.inTransaction { sqlite ->
            for (hit in matches) {
                val m = hit.memory
                val newTs = max(nowMs, m.updatedAtMs + 1L)
                val tomb = m.copy(deleted = true, archived = true, updatedAtMs = newTs)
                db.upsertMemory(sqlite, tomb)
                for (v in db.listVisualMemoriesByMemoryId(m.id)) {
                    resolveVisualRelPath(v.photoRelPath)?.let { filesToDelete.add(it) }
                    db.upsertVisualMemory(
                        sqlite,
                        v.copy(deleted = true, updatedAtMs = max(newTs, v.updatedAtMs + 1L)),
                    )
                }
                forgotten.add(tomb)
            }
        }
        filesToDelete.forEach { runCatching { if (it.isFile) it.delete() } }
        forgotten
    }

    override fun deleteMemory(memoryId: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = db.getMemory(memoryId.trim(), includeDeleted = false) ?: return false
        val newTs = max(nowMs, existing.updatedAtMs + 1L)
        val filesToDelete = ArrayList<File>()
        db.inTransaction { sqlite ->
            for (v in db.listVisualMemoriesByMemoryId(existing.id)) {
                resolveVisualRelPath(v.photoRelPath)?.let { filesToDelete.add(it) }
                db.upsertVisualMemory(
                    sqlite,
                    v.copy(deleted = true, updatedAtMs = max(newTs, v.updatedAtMs + 1L)),
                )
            }
            db.upsertMemory(sqlite, existing.copy(deleted = true, updatedAtMs = newTs))
        }
        filesToDelete.forEach { runCatching { if (it.isFile) it.delete() } }
        true
    }

    // ---------------------------------------------------------------------
    // Visual Memories
    // ---------------------------------------------------------------------

    override fun addVisualMemory(
        photoBytes: ByteArray,
        caption: VisualCaptionInput,
        capturedAtMs: Long,
        sourceSession: String,
        importance: Double,
    ): VisualMemoryRecord = synchronized(lock) {
        require(photoBytes.isNotEmpty()) { "photoBytes must not be empty" }
        val visualId = SoulModelUtils.validateVisualId("vis_${SoulModelUtils.newUuid().replace("-", "").take(12)}")
        val memId = "mem_${SoulModelUtils.newUuid().replace("-", "").take(12)}"
        val relPath = "visuals/$visualId.jpg"
        val destFile = resolveVisualRelPath(relPath) ?: throw IllegalStateException("Unsafe visual path")
        val (content, tags) = buildVisualMemoryContent(caption)

        MarkdownMemoryMerger.atomicWriteBytes(destFile, photoBytes)

        val memRecord = MemoryRecord(
            id = memId,
            kind = MemoryRecord.KIND_VISUAL,
            content = content,
            tags = tags,
            sourceSession = sourceSession.trim(),
            importance = importance.coerceIn(0.0, 1.0),
            createdAtMs = capturedAtMs,
            updatedAtMs = capturedAtMs,
            deleted = false,
            archived = false,
        )
        val visRecord = VisualMemoryRecord(
            id = visualId,
            memoryId = memId,
            photoRelPath = relPath,
            title = caption.title.trim(),
            summary = caption.summary.trim(),
            objects = caption.objects.map { it.trim() }.filter { it.isNotEmpty() },
            locationHint = caption.locationHint.trim(),
            capturedAtMs = capturedAtMs,
            updatedAtMs = capturedAtMs,
            deleted = false,
        )
        try {
            db.inTransaction { sqlite ->
                db.upsertMemory(sqlite, memRecord)
                db.upsertVisualMemory(sqlite, visRecord)
            }
        } catch (t: Throwable) {
            runCatching { destFile.delete() }
            throw t
        }
        visRecord
    }

    override fun getVisualMemory(id: String, includeDeleted: Boolean): VisualMemoryRecord? = synchronized(lock) {
        val safe = runCatching { SoulModelUtils.validateVisualId(id) }.getOrNull() ?: return null
        db.getVisualMemory(safe, includeDeleted)
    }

    override fun listVisualMemories(limit: Int, includeDeleted: Boolean): List<VisualMemoryRecord> =
        synchronized(lock) { db.listVisualMemories(limit = limit, includeDeleted = includeDeleted) }

    override fun listVisualMemoriesInRange(startMs: Long, endMs: Long): List<VisualMemoryRecord> =
        synchronized(lock) { db.listVisualMemoriesInRange(startMs, endMs) }

    override fun getVisualPhotoFile(visualId: String): File? = synchronized(lock) {
        val safeId = runCatching { SoulModelUtils.validateVisualId(visualId) }.getOrNull() ?: return null
        val rec = db.getVisualMemory(safeId, includeDeleted = false) ?: return null
        val primary = resolveVisualRelPath(rec.photoRelPath)
        if (primary != null && primary.isFile) return primary
        val fallback = resolveVisualRelPath("visuals/$safeId.jpg")
        if (fallback != null && fallback.isFile) fallback else null
    }

    override fun getVisualPhotoBytes(visualId: String): ByteArray? =
        getVisualPhotoFile(visualId)?.takeIf { it.isFile }?.readBytes()

    override fun saveVisualPhotoBytes(visualId: String, photoBytes: ByteArray): File? = synchronized(lock) {
        val safeId = SoulModelUtils.validateVisualId(visualId)
        require(photoBytes.isNotEmpty()) { "photoBytes must not be empty" }
        val existing = db.getVisualMemory(safeId, includeDeleted = true)
        if (existing != null && existing.deleted) return null
        val relPath = existing?.photoRelPath?.takeIf { resolveVisualRelPath(it) != null } ?: "visuals/$safeId.jpg"
        val dest = resolveVisualRelPath(relPath) ?: throw IllegalArgumentException("Unsafe visual path for $safeId")
        MarkdownMemoryMerger.atomicWriteBytes(dest, photoBytes)
        dest
    }

    override fun deleteVisualMemory(visualId: String, nowMs: Long): Boolean = synchronized(lock) {
        val safeId = runCatching { SoulModelUtils.validateVisualId(visualId) }.getOrNull() ?: return false
        val existing = db.getVisualMemory(safeId, includeDeleted = false) ?: return false
        val newTs = max(nowMs, existing.updatedAtMs + 1L)
        val photoFile = resolveVisualRelPath(existing.photoRelPath)
        db.inTransaction { sqlite ->
            db.upsertVisualMemory(sqlite, existing.copy(deleted = true, updatedAtMs = newTs))
            val mem = db.getMemory(existing.memoryId, includeDeleted = false)
            if (mem != null) {
                db.upsertMemory(sqlite, mem.copy(deleted = true, updatedAtMs = max(newTs, mem.updatedAtMs + 1L)))
            }
        }
        photoFile?.let { runCatching { if (it.isFile) it.delete() } }
        true
    }

    override fun listMissingVisualPhotoIds(): List<String> = synchronized(lock) {
        db.listVisualMemories(limit = 500, includeDeleted = false).mapNotNull { v ->
            val file = resolveVisualRelPath(v.photoRelPath)?.takeIf { it.isFile }
                ?: runCatching { resolveVisualRelPath("visuals/${SoulModelUtils.validateVisualId(v.id)}.jpg") }
                    .getOrNull()?.takeIf { it.isFile }
            if (file == null) v.id else null
        }
    }

    // ---------------------------------------------------------------------
    // Diary Entries
    // ---------------------------------------------------------------------

    override fun upsertDiaryEntry(entry: DiaryEntryRecord): DiaryEntryRecord = synchronized(lock) {
        val id = entry.id.trim().ifEmpty { "diary_${SoulModelUtils.newUuid().replace("-", "").take(12)}" }
        val existing = db.getDiaryEntry(id, includeDeleted = true)
        val now = System.currentTimeMillis()
        val createdAt = when {
            entry.createdAtMs > 0L -> entry.createdAtMs
            existing != null && existing.createdAtMs > 0L -> existing.createdAtMs
            else -> now
        }
        val updatedAt = if (entry.updatedAtMs > 0L) {
            entry.updatedAtMs
        } else {
            max(now, (existing?.updatedAtMs ?: 0L) + 1L)
        }
        val clean = entry.copy(id = id, createdAtMs = createdAt, updatedAtMs = updatedAt)
        db.inTransaction { db.upsertDiaryEntry(it, clean) }
        clean
    }

    override fun getDiaryEntry(id: String, includeDeleted: Boolean): DiaryEntryRecord? =
        synchronized(lock) { db.getDiaryEntry(id.trim(), includeDeleted) }

    override fun getDiaryEntryByDate(dateStr: String): DiaryEntryRecord? =
        synchronized(lock) { db.getDiaryEntryByDate(dateStr.trim()) }

    override fun listDiaryEntries(limit: Int, includeDeleted: Boolean): List<DiaryEntryRecord> =
        synchronized(lock) { db.listDiaryEntries(limit = limit, includeDeleted = includeDeleted) }

    override fun deleteDiaryEntry(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = db.getDiaryEntry(id.trim(), includeDeleted = false) ?: return false
        val tomb = existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))
        db.inTransaction { db.upsertDiaryEntry(it, tomb) }
        true
    }

    // ---------------------------------------------------------------------
    // Todos / Flash Notes / Reminders
    // ---------------------------------------------------------------------

    override fun upsertTodo(todo: TodoRecord): TodoRecord = synchronized(lock) {
        val id = todo.id.trim().ifEmpty { "todo_${SoulModelUtils.newUuid().replace("-", "").take(12)}" }
        val existing = db.getTodo(id, includeDeleted = true)
        val now = System.currentTimeMillis()
        val clean = todo.copy(
            id = id,
            createdAtMs = todo.createdAtMs.takeIf { it > 0L } ?: existing?.createdAtMs ?: now,
            updatedAtMs = todo.updatedAtMs.takeIf { it > 0L } ?: max(now, (existing?.updatedAtMs ?: 0L) + 1L),
        )
        db.inTransaction { db.upsertTodo(it, clean) }
        clean
    }

    override fun listTodos(includeCompleted: Boolean, limit: Int): List<TodoRecord> =
        synchronized(lock) { db.listTodos(includeCompleted = includeCompleted, limit = limit) }

    override fun completeTodo(id: String, nowMs: Long): TodoRecord? = synchronized(lock) {
        val existing = db.getTodo(id.trim(), includeDeleted = false) ?: return null
        val done = existing.copy(
            completed = true,
            completedAtMs = nowMs,
            updatedAtMs = max(nowMs, existing.updatedAtMs + 1L),
        )
        db.inTransaction { db.upsertTodo(it, done) }
        done
    }

    override fun deleteTodo(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = db.getTodo(id.trim(), includeDeleted = false) ?: return false
        db.inTransaction { db.upsertTodo(it, existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))) }
        true
    }

    override fun upsertFlashNote(note: FlashNoteRecord): FlashNoteRecord = synchronized(lock) {
        val id = note.id.trim().ifEmpty { "note_${SoulModelUtils.newUuid().replace("-", "").take(12)}" }
        val existing = db.getFlashNote(id, includeDeleted = true)
        val now = System.currentTimeMillis()
        val clean = note.copy(
            id = id,
            createdAtMs = note.createdAtMs.takeIf { it > 0L } ?: existing?.createdAtMs ?: now,
            updatedAtMs = note.updatedAtMs.takeIf { it > 0L } ?: max(now, (existing?.updatedAtMs ?: 0L) + 1L),
        )
        db.inTransaction { db.upsertFlashNote(it, clean) }
        clean
    }

    override fun listFlashNotes(query: String?, limit: Int): List<FlashNoteRecord> =
        synchronized(lock) { db.listFlashNotes(query = query, limit = limit) }

    override fun deleteFlashNote(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = db.getFlashNote(id.trim(), includeDeleted = false) ?: return false
        db.inTransaction { db.upsertFlashNote(it, existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))) }
        true
    }

    override fun upsertReminder(reminder: ReminderRecord): ReminderRecord = synchronized(lock) {
        val id = reminder.id.trim().ifEmpty { "rem_${SoulModelUtils.newUuid().replace("-", "").take(12)}" }
        val existing = db.getReminder(id, includeDeleted = true)
        val now = System.currentTimeMillis()
        val clean = reminder.copy(
            id = id,
            createdAtMs = reminder.createdAtMs.takeIf { it > 0L } ?: existing?.createdAtMs ?: now,
            updatedAtMs = reminder.updatedAtMs.takeIf { it > 0L } ?: max(now, (existing?.updatedAtMs ?: 0L) + 1L),
        )
        db.inTransaction { db.upsertReminder(it, clean) }
        clean
    }

    override fun listReminders(includeFired: Boolean, limit: Int): List<ReminderRecord> =
        synchronized(lock) { db.listReminders(includeFired = includeFired, limit = limit) }

    override fun markReminderFired(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = db.getReminder(id.trim(), includeDeleted = false) ?: return false
        val updated = existing.copy(fired = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))
        db.inTransaction { db.upsertReminder(it, updated) }
        true
    }

    override fun deleteReminder(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = db.getReminder(id.trim(), includeDeleted = false) ?: return false
        db.inTransaction { db.upsertReminder(it, existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))) }
        true
    }

    // ---------------------------------------------------------------------
    // Markdown Profile & Notes
    // ---------------------------------------------------------------------

    override fun getMarkdownDoc(filename: String): MarkdownDoc = synchronized(lock) {
        val safe = MarkdownMemoryMerger.validateFilename(filename)
        val file = resolveMarkdownFile(safe)
        if (!file.exists()) {
            MarkdownMemoryMerger.atomicWriteUtf8Lf(file, MarkdownMemoryMerger.defaultTemplate(safe))
        }
        MarkdownDoc(
            filename = safe,
            content = file.readText(Charsets.UTF_8),
            updatedAtMs = db.getMarkdownUpdatedAtMs(safe),
        )
    }

    override fun putMarkdownDoc(filename: String, content: String, updatedAtMs: Long?): MarkdownDoc = synchronized(lock) {
        val safe = MarkdownMemoryMerger.validateFilename(filename)
        val file = resolveMarkdownFile(safe)
        val norm = MarkdownMemoryMerger.normalizeLf(content)
        val prevTs = db.getMarkdownUpdatedAtMs(safe)
        val nextTs = updatedAtMs?.coerceAtLeast(0L) ?: max(System.currentTimeMillis(), prevTs + 1L)
        MarkdownMemoryMerger.atomicWriteUtf8Lf(file, norm)
        db.inTransaction { db.setMarkdownUpdatedAtMs(it, safe, nextTs) }
        MarkdownDoc(filename = safe, content = norm, updatedAtMs = nextTs)
    }

    override fun appendAutoProfileFact(fact: String, filename: String): Boolean = synchronized(lock) {
        val safe = MarkdownMemoryMerger.validateFilename(filename)
        val current = getMarkdownDoc(safe)
        val (updated, didAppend) = MarkdownMemoryMerger.appendAutoBullet(current.content, fact)
        if (!didAppend) return false
        putMarkdownDoc(safe, updated)
        true
    }

    // ---------------------------------------------------------------------
    // Proactive Log & Usage Ledger
    // ---------------------------------------------------------------------

    override fun appendProactiveLog(record: ProactiveLogRecord) = synchronized(lock) {
        db.inTransaction { db.appendProactiveLog(it, record) }
    }

    override fun listProactiveLogsByDate(dateStr: String): List<ProactiveLogRecord> =
        synchronized(lock) { db.listProactiveLogsByDate(dateStr) }

    override fun appendUsageLedger(record: UsageLedgerRecord) = synchronized(lock) {
        db.inTransaction { db.appendUsageLedger(it, record) }
    }

    override fun listUsageLedgerByDate(dateStr: String): List<UsageLedgerRecord> =
        synchronized(lock) { db.listUsageLedgerByDate(dateStr) }

    // ---------------------------------------------------------------------
    // Bidirectional Incremental Sync (LWW + Tombstone + Markdown Union Merge)
    // ---------------------------------------------------------------------

    override fun collectSyncChangesSince(sinceMs: Long): SyncChangesBundle = synchronized(lock) {
        db.getChangesSince(sinceMs) { fname ->
            val file = resolveMarkdownFile(fname)
            if (file.isFile) file.readText(Charsets.UTF_8) else MarkdownMemoryMerger.defaultTemplate(fname)
        }
    }

    override fun applySyncChanges(incoming: SyncChangesBundle): SyncApplyResult = synchronized(lock) {
        var personasApplied = 0
        var memoriesApplied = 0
        var visualsApplied = 0
        var diariesApplied = 0
        var todosApplied = 0
        var notesApplied = 0
        var remindersApplied = 0
        var markdownApplied = 0
        val photosToUnlink = ArrayList<File>()

        db.inTransaction { sqlite ->
            // 1. Personas
            for (rec in incoming.personas) {
                val safeId = runCatching { SoulModelUtils.validatePersonaId(rec.id) }.getOrNull() ?: continue
                val existing = db.getPersona(safeId, includeDeleted = true)
                val isBuiltIn = existing?.builtIn ?: (safeId in DefaultPersonas.BUILTIN_IDS || rec.builtIn)
                if (isBuiltIn && rec.deleted) continue
                if (existing != null) {
                    if (!lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) continue
                    if (rec.deleted && !existing.deleted && db.listPersonas(includeDeleted = false).size <= 1) continue
                }
                db.upsertPersona(sqlite, rec.normalizedLegacyTts().copy(id = safeId, builtIn = isBuiltIn))
                personasApplied++
            }

            // 2. Memories (MUST run before visual_memories due to FK)
            for (rec in incoming.memories) {
                val id = rec.id.trim()
                if (id.isEmpty() || id.length > 128) continue
                if (rec.content.isBlank() && !rec.deleted) continue
                val existing = db.getMemory(id, includeDeleted = true)
                if (existing != null) {
                    if (!lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) continue
                }
                val merged = rec.copy(
                    id = id,
                    content = rec.content.ifBlank { existing?.content.orEmpty() },
                    accessCount = max(existing?.accessCount ?: 0, rec.accessCount),
                    lastAccessedMs = max(existing?.lastAccessedMs ?: 0L, rec.lastAccessedMs),
                    createdAtMs = if (rec.createdAtMs > 0L) rec.createdAtMs else (existing?.createdAtMs ?: rec.updatedAtMs),
                )
                db.upsertMemory(sqlite, merged)
                if (merged.deleted) {
                    for (v in db.listVisualMemoriesByMemoryId(id)) {
                        resolveVisualRelPath(v.photoRelPath)?.let { photosToUnlink.add(it) }
                    }
                }
                memoriesApplied++
            }

            // 3. Visual Memories
            for (rec in incoming.visualMemories) {
                val safeId = runCatching { SoulModelUtils.validateVisualId(rec.id) }.getOrNull() ?: continue
                val existing = db.getVisualMemory(safeId, includeDeleted = true)
                if (existing != null) {
                    if (!lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) continue
                }
                val memId = rec.memoryId.trim().ifEmpty { "mem_vis_$safeId" }
                if (db.getMemory(memId, includeDeleted = true) == null) {
                    val stubContent = listOf(rec.title, rec.summary).filter { it.isNotBlank() }
                        .joinToString("；").ifEmpty { "第一视角视觉记忆照片" }
                    db.upsertMemory(
                        sqlite,
                        MemoryRecord(
                            id = memId,
                            kind = MemoryRecord.KIND_VISUAL,
                            content = stubContent,
                            tags = rec.objects,
                            sourceSession = "sync",
                            importance = 0.75,
                            createdAtMs = if (rec.capturedAtMs > 0L) rec.capturedAtMs else rec.updatedAtMs,
                            updatedAtMs = rec.updatedAtMs,
                            deleted = rec.deleted,
                        ),
                    )
                }
                val existingFile = existing?.photoRelPath?.let { resolveVisualRelPath(it) }?.takeIf { it.isFile }
                val relPath = when {
                    existingFile != null -> existing.photoRelPath
                    resolveVisualRelPath(rec.photoRelPath) != null -> rec.photoRelPath.replace('\\', '/')
                    else -> "visuals/$safeId.jpg"
                }
                val merged = rec.copy(id = safeId, memoryId = memId, photoRelPath = relPath)
                db.upsertVisualMemory(sqlite, merged)
                if (merged.deleted) {
                    resolveVisualRelPath(relPath)?.let { photosToUnlink.add(it) }
                }
                visualsApplied++
            }

            // 4. Diary Entries
            for (rec in incoming.diaryEntries) {
                val id = rec.id.trim()
                if (id.isEmpty() || id.length > 128) continue
                val existing = db.getDiaryEntry(id, includeDeleted = true)
                if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                    continue
                }
                val merged = rec.copy(
                    id = id,
                    dateStr = rec.dateStr.ifBlank { existing?.dateStr.orEmpty() },
                    title = rec.title.ifBlank { existing?.title.orEmpty() },
                    body = rec.body.ifBlank { existing?.body.orEmpty() },
                    createdAtMs = if (rec.createdAtMs > 0L) rec.createdAtMs else (existing?.createdAtMs ?: rec.updatedAtMs),
                )
                db.upsertDiaryEntry(sqlite, merged)
                diariesApplied++
            }

            // 5. Todos
            for (rec in incoming.todos) {
                val id = rec.id.trim()
                if (id.isEmpty() || id.length > 128) continue
                if (rec.title.isBlank() && !rec.deleted) continue
                val existing = db.getTodo(id, includeDeleted = true)
                if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                    continue
                }
                db.upsertTodo(sqlite, rec.copy(id = id, title = rec.title.ifBlank { existing?.title.orEmpty() }))
                todosApplied++
            }

            // 6. Flash Notes
            for (rec in incoming.flashNotes) {
                val id = rec.id.trim()
                if (id.isEmpty() || id.length > 128) continue
                if (rec.content.isBlank() && !rec.deleted) continue
                val existing = db.getFlashNote(id, includeDeleted = true)
                if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                    continue
                }
                db.upsertFlashNote(sqlite, rec.copy(id = id, content = rec.content.ifBlank { existing?.content.orEmpty() }))
                notesApplied++
            }

            // 7. Reminders
            for (rec in incoming.reminders) {
                val id = rec.id.trim()
                if (id.isEmpty() || id.length > 128) continue
                if (rec.message.isBlank() && !rec.deleted) continue
                val existing = db.getReminder(id, includeDeleted = true)
                if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                    continue
                }
                db.upsertReminder(sqlite, rec.copy(id = id, message = rec.message.ifBlank { existing?.message.orEmpty() }))
                remindersApplied++
            }
        }

        // 8. Markdown Docs (union-merge `## 自动沉淀` while preserving newer manual edits)
        for ((fname, doc) in incoming.markdownDocs) {
            if (fname !in MarkdownMemoryMerger.ALLOWED_MARKDOWN_FILES) continue
            val local = getMarkdownDoc(fname)
            val res = MarkdownMemoryMerger.mergeAutoSection(
                localContent = local.content,
                localTs = local.updatedAtMs,
                incomingContent = doc.content,
                incomingTs = doc.updatedAtMs,
            )
            if (res.changedLocal) {
                putMarkdownDoc(fname, res.content, updatedAtMs = res.updatedAtMs)
                markdownApplied++
            }
        }

        photosToUnlink.forEach { runCatching { if (it.isFile) it.delete() } }

        SyncApplyResult(
            personasApplied = personasApplied,
            memoriesApplied = memoriesApplied,
            visualMemoriesApplied = visualsApplied,
            diaryEntriesApplied = diariesApplied,
            todosApplied = todosApplied,
            flashNotesApplied = notesApplied,
            remindersApplied = remindersApplied,
            markdownDocsApplied = markdownApplied,
        )
    }

    override fun close() {
        db.close()
    }
}

/**
 * Pure-Kotlin in-memory implementation of [SoulDataStore] for fast, Robolectric-free JVM unit tests.
 * Uses the exact same FTS tokenization, scoring, Markdown `## 自动沉淀` merger, and LWW/tombstone semantics.
 */
class InMemorySoulDataStore(
    private val baseDir: File? = null,
) : SoulDataStore {
    private val lock = Any()
    private val personas = LinkedHashMap<String, PersonaRecord>()
    private val memories = LinkedHashMap<String, MemoryRecord>()
    private val visuals = LinkedHashMap<String, VisualMemoryRecord>()
    private val visualBytes = LinkedHashMap<String, ByteArray>()
    private val diaries = LinkedHashMap<String, DiaryEntryRecord>()
    private val todos = LinkedHashMap<String, TodoRecord>()
    private val notes = LinkedHashMap<String, FlashNoteRecord>()
    private val reminders = LinkedHashMap<String, ReminderRecord>()
    private val markdownDocs = LinkedHashMap<String, MarkdownDoc>()
    private val proactiveLogs = ArrayList<ProactiveLogRecord>()
    private val usageLogs = ArrayList<UsageLedgerRecord>()

    init {
        for (seed in DefaultPersonas.builtInList()) {
            personas[seed.id] = seed
        }
        for (fname in MarkdownMemoryMerger.ALLOWED_MARKDOWN_FILES) {
            val tpl = MarkdownMemoryMerger.defaultTemplate(fname)
            markdownDocs[fname] = MarkdownDoc(filename = fname, content = tpl, updatedAtMs = 0L)
            baseDir?.let { dir ->
                val f = File(File(dir, "soul"), fname)
                if (!f.exists()) MarkdownMemoryMerger.atomicWriteUtf8Lf(f, tpl)
            }
        }
    }

    override fun listPersonas(includeDeleted: Boolean): List<PersonaRecord> = synchronized(lock) {
        sortPersonasCanonical(personas.values.filter { includeDeleted || !it.deleted })
    }

    override fun getPersona(id: String, includeDeleted: Boolean): PersonaRecord? = synchronized(lock) {
        val safe = runCatching { SoulModelUtils.validatePersonaId(id) }.getOrNull() ?: return null
        personas[safe]?.takeIf { includeDeleted || !it.deleted }
    }

    override fun upsertPersona(persona: PersonaRecord): PersonaRecord = synchronized(lock) {
        val safeId = SoulModelUtils.validatePersonaId(persona.id)
        val existing = personas[safeId]
        val ts = if (persona.updatedAtMs > 0L) {
            persona.updatedAtMs
        } else {
            max(System.currentTimeMillis(), (existing?.updatedAtMs ?: 0L) + 1L)
        }
        val stored = persona.normalizedLegacyTts().copy(
            id = safeId,
            name = persona.name.trim().ifEmpty { safeId },
            builtIn = existing?.builtIn ?: (safeId in DefaultPersonas.BUILTIN_IDS || persona.builtIn),
            updatedAtMs = ts,
        )
        personas[safeId] = stored
        stored
    }

    override fun deletePersona(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val safeId = runCatching { SoulModelUtils.validatePersonaId(id) }.getOrNull() ?: return false
        val existing = personas[safeId]?.takeIf { !it.deleted } ?: return false
        if (existing.builtIn || safeId in DefaultPersonas.BUILTIN_IDS) return false
        if (personas.values.count { !it.deleted } <= 1) return false
        personas[safeId] = existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))
        true
    }

    override fun addMemory(
        content: String,
        kind: String,
        tags: List<String>,
        sourceSession: String,
        importance: Double,
        createdAtMs: Long?,
        dedupe: Boolean,
    ): MemoryRecord = synchronized(lock) {
        val cleanContent = content.trim()
        require(cleanContent.isNotEmpty()) { "Memory content must not be empty" }
        val normKind = MemoryRecord.normalizeKind(kind)
        val cleanTags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase(Locale.US) }
        val imp = importance.coerceIn(0.0, 1.0)
        val ts = createdAtMs ?: System.currentTimeMillis()

        if (dedupe) {
            val existing = findSimilarMemory(cleanContent, kind = normKind)
            if (existing != null) {
                val mergedTags = (existing.tags + cleanTags).distinctBy { it.lowercase(Locale.US) }
                val updated = existing.copy(
                    tags = mergedTags,
                    importance = max(existing.importance, imp),
                    updatedAtMs = max(System.currentTimeMillis(), existing.updatedAtMs + 1L),
                )
                memories[updated.id] = updated
                return updated
            }
        }

        val rec = MemoryRecord(
            id = "mem_${SoulModelUtils.newUuid().replace("-", "").take(12)}",
            kind = normKind,
            content = cleanContent,
            tags = cleanTags,
            sourceSession = sourceSession.trim(),
            importance = imp,
            accessCount = 0,
            lastAccessedMs = 0L,
            decayScore = 1.0,
            createdAtMs = ts,
            updatedAtMs = ts,
            deleted = false,
            archived = false,
        )
        memories[rec.id] = rec
        rec
    }

    override fun getMemory(id: String, includeDeleted: Boolean): MemoryRecord? = synchronized(lock) {
        memories[id.trim()]?.takeIf { includeDeleted || !it.deleted }
    }

    override fun upsertMemoryRecord(record: MemoryRecord): MemoryRecord = synchronized(lock) {
        memories[record.id] = record
        record
    }

    override fun listMemories(
        kind: String?,
        includeArchived: Boolean,
        includeDeleted: Boolean,
        limit: Int,
    ): List<MemoryRecord> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        val normKind = kind?.takeIf { it.isNotBlank() }?.let { MemoryRecord.normalizeKind(it) }
        memories.values
            .filter { (includeDeleted || !it.deleted) && (includeArchived || !it.archived) && (normKind == null || it.kind == normKind) }
            .sortedWith(compareByDescending<MemoryRecord> { it.updatedAtMs }.thenByDescending { it.id })
            .take(limit)
    }

    override fun recallMemories(
        query: String,
        topK: Int,
        kinds: List<String>?,
        nowMs: Long,
        recordAccess: Boolean,
    ): List<RecalledMemory> = synchronized(lock) {
        if (topK <= 0 || query.isBlank()) return emptyList()
        val validKinds = kinds?.map { MemoryRecord.normalizeKind(it) }?.toSet()
        val visualsByMemoryId = visuals.values.filter { !it.deleted }.associateBy { it.memoryId }

        val scored = memories.values
            .asSequence()
            .filter { !it.deleted && !it.archived && (validKinds == null || it.kind in validKinds) }
            .mapNotNull { mem ->
                val vis = visualsByMemoryId[mem.id]
                val refMs = when {
                    vis != null && vis.capturedAtMs > 0L -> vis.capturedAtMs
                    mem.lastAccessedMs > 0L -> max(mem.lastAccessedMs, mem.createdAtMs)
                    mem.createdAtMs > 0L -> mem.createdAtMs
                    else -> mem.updatedAtMs
                }
                val score = FtsTokenizer.scoreRecallCandidate(
                    query = query,
                    content = mem.content,
                    tags = mem.tags,
                    importance = mem.importance,
                    decayScore = mem.decayScore,
                    referenceTimeMs = refMs,
                    nowMs = nowMs,
                )
                if (score <= 0.0) null
                else RecalledMemory(
                    memory = mem,
                    score = score,
                    visualId = vis?.id.orEmpty(),
                    capturedAtMs = vis?.capturedAtMs ?: 0L,
                    locationHint = vis?.locationHint.orEmpty(),
                )
            }
            .sortedWith(
                compareByDescending<RecalledMemory> { it.score }
                    .thenByDescending { it.memory.updatedAtMs }
                    .thenByDescending { it.memory.id },
            )
            .take(topK)
            .toList()

        if (recordAccess && scored.isNotEmpty()) {
            return scored.map { hit ->
                val updated = hit.memory.copy(
                    accessCount = hit.memory.accessCount + 1,
                    lastAccessedMs = nowMs,
                )
                memories[updated.id] = updated
                hit.copy(memory = updated)
            }
        }
        scored
    }

    override fun findSimilarMemory(content: String, kind: String?, jaccardThreshold: Double): MemoryRecord? =
        synchronized(lock) {
            val normTarget = FtsTokenizer.normalizeForDedupe(content)
            if (normTarget.isEmpty()) return null
            val normKind = kind?.takeIf { it.isNotBlank() }?.let { MemoryRecord.normalizeKind(it) }
            val candidates = memories.values
                .filter { !it.deleted && !it.archived && (normKind == null || it.kind == normKind) }
                .sortedByDescending { it.updatedAtMs }
            for (cand in candidates) {
                if (FtsTokenizer.normalizeForDedupe(cand.content) == normTarget) return cand
                if (FtsTokenizer.jaccardSimilarity(content, cand.content) >= jaccardThreshold) return cand
            }
            null
        }

    override fun updateMemoryDecay(memoryId: String, decayScore: Double, updatedAtMs: Long?): Boolean =
        synchronized(lock) {
            val existing = memories[memoryId]?.takeIf { !it.deleted } ?: return false
            memories[memoryId] = existing.copy(
                decayScore = decayScore.coerceIn(0.15, 1.50),
                updatedAtMs = updatedAtMs ?: max(System.currentTimeMillis(), existing.updatedAtMs + 1L),
            )
            true
        }

    override fun forgetByQuery(query: String, limit: Int, nowMs: Long): List<MemoryRecord> = synchronized(lock) {
        val matches = recallMemories(query = query, topK = limit, nowMs = nowMs, recordAccess = false)
        matches.map { hit ->
            val m = hit.memory
            val newTs = max(nowMs, m.updatedAtMs + 1L)
            val tomb = m.copy(deleted = true, archived = true, updatedAtMs = newTs)
            memories[m.id] = tomb
            visuals.values.filter { it.memoryId == m.id }.forEach { v ->
                visuals[v.id] = v.copy(deleted = true, updatedAtMs = max(newTs, v.updatedAtMs + 1L))
                visualBytes.remove(v.id)
            }
            tomb
        }
    }

    override fun deleteMemory(memoryId: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = memories[memoryId.trim()]?.takeIf { !it.deleted } ?: return false
        val newTs = max(nowMs, existing.updatedAtMs + 1L)
        memories[existing.id] = existing.copy(deleted = true, updatedAtMs = newTs)
        visuals.values.filter { it.memoryId == existing.id }.forEach { v ->
            visuals[v.id] = v.copy(deleted = true, updatedAtMs = max(newTs, v.updatedAtMs + 1L))
            visualBytes.remove(v.id)
        }
        true
    }

    override fun addVisualMemory(
        photoBytes: ByteArray,
        caption: VisualCaptionInput,
        capturedAtMs: Long,
        sourceSession: String,
        importance: Double,
    ): VisualMemoryRecord = synchronized(lock) {
        require(photoBytes.isNotEmpty()) { "photoBytes must not be empty" }
        val visualId = SoulModelUtils.validateVisualId("vis_${SoulModelUtils.newUuid().replace("-", "").take(12)}")
        val memId = "mem_${SoulModelUtils.newUuid().replace("-", "").take(12)}"
        val relPath = "visuals/$visualId.jpg"
        val (content, tags) = buildVisualMemoryContent(caption)

        val memRecord = MemoryRecord(
            id = memId,
            kind = MemoryRecord.KIND_VISUAL,
            content = content,
            tags = tags,
            sourceSession = sourceSession.trim(),
            importance = importance.coerceIn(0.0, 1.0),
            createdAtMs = capturedAtMs,
            updatedAtMs = capturedAtMs,
        )
        val visRecord = VisualMemoryRecord(
            id = visualId,
            memoryId = memId,
            photoRelPath = relPath,
            title = caption.title.trim(),
            summary = caption.summary.trim(),
            objects = caption.objects.map { it.trim() }.filter { it.isNotEmpty() },
            locationHint = caption.locationHint.trim(),
            capturedAtMs = capturedAtMs,
            updatedAtMs = capturedAtMs,
        )
        memories[memId] = memRecord
        visuals[visualId] = visRecord
        visualBytes[visualId] = photoBytes.copyOf()
        baseDir?.let { dir ->
            val dest = File(File(File(dir, "soul"), "visuals"), "$visualId.jpg")
            MarkdownMemoryMerger.atomicWriteBytes(dest, photoBytes)
        }
        visRecord
    }

    override fun getVisualMemory(id: String, includeDeleted: Boolean): VisualMemoryRecord? = synchronized(lock) {
        val safe = runCatching { SoulModelUtils.validateVisualId(id) }.getOrNull() ?: return null
        visuals[safe]?.takeIf { includeDeleted || !it.deleted }
    }

    override fun listVisualMemories(limit: Int, includeDeleted: Boolean): List<VisualMemoryRecord> =
        synchronized(lock) {
            if (limit <= 0) return emptyList()
            visuals.values
                .filter { v ->
                    includeDeleted || (!v.deleted && memories[v.memoryId]?.deleted != true)
                }
                .sortedWith(compareByDescending<VisualMemoryRecord> { it.capturedAtMs }.thenByDescending { it.id })
                .take(limit)
        }

    override fun listVisualMemoriesInRange(startMs: Long, endMs: Long): List<VisualMemoryRecord> =
        synchronized(lock) {
            visuals.values
                .filter { v ->
                    !v.deleted && memories[v.memoryId]?.deleted != true &&
                        v.capturedAtMs in startMs..endMs
                }
                .sortedWith(compareBy<VisualMemoryRecord> { it.capturedAtMs }.thenBy { it.id })
        }

    override fun getVisualPhotoFile(visualId: String): File? = synchronized(lock) {
        val safe = runCatching { SoulModelUtils.validateVisualId(visualId) }.getOrNull() ?: return null
        if (visuals[safe]?.deleted != false) return null
        val dir = baseDir ?: return null
        File(File(File(dir, "soul"), "visuals"), "$safe.jpg").takeIf { it.isFile }
    }

    override fun getVisualPhotoBytes(visualId: String): ByteArray? = synchronized(lock) {
        val safe = runCatching { SoulModelUtils.validateVisualId(visualId) }.getOrNull() ?: return null
        if (visuals[safe]?.deleted != false) return null
        visualBytes[safe]?.copyOf() ?: getVisualPhotoFile(safe)?.readBytes()
    }

    override fun saveVisualPhotoBytes(visualId: String, photoBytes: ByteArray): File? = synchronized(lock) {
        val safe = SoulModelUtils.validateVisualId(visualId)
        require(photoBytes.isNotEmpty()) { "photoBytes must not be empty" }
        if (visuals[safe]?.deleted == true) return null
        visualBytes[safe] = photoBytes.copyOf()
        baseDir?.let { dir ->
            val dest = File(File(File(dir, "soul"), "visuals"), "$safe.jpg")
            MarkdownMemoryMerger.atomicWriteBytes(dest, photoBytes)
            dest
        }
    }

    override fun deleteVisualMemory(visualId: String, nowMs: Long): Boolean = synchronized(lock) {
        val safe = runCatching { SoulModelUtils.validateVisualId(visualId) }.getOrNull() ?: return false
        val existing = visuals[safe]?.takeIf { !it.deleted } ?: return false
        val newTs = max(nowMs, existing.updatedAtMs + 1L)
        visuals[safe] = existing.copy(deleted = true, updatedAtMs = newTs)
        visualBytes.remove(safe)
        memories[existing.memoryId]?.let { m ->
            if (!m.deleted) memories[m.id] = m.copy(deleted = true, updatedAtMs = max(newTs, m.updatedAtMs + 1L))
        }
        true
    }

    override fun listMissingVisualPhotoIds(): List<String> = synchronized(lock) {
        visuals.values
            .filter { !it.deleted && memories[it.memoryId]?.deleted != true }
            .filter { it.id !in visualBytes && getVisualPhotoFile(it.id) == null }
            .map { it.id }
    }

    override fun upsertDiaryEntry(entry: DiaryEntryRecord): DiaryEntryRecord = synchronized(lock) {
        val id = entry.id.trim().ifEmpty { "diary_${SoulModelUtils.newUuid().replace("-", "").take(12)}" }
        val existing = diaries[id]
        val now = System.currentTimeMillis()
        val stored = entry.copy(
            id = id,
            createdAtMs = entry.createdAtMs.takeIf { it > 0L } ?: existing?.createdAtMs ?: now,
            updatedAtMs = entry.updatedAtMs.takeIf { it > 0L } ?: max(now, (existing?.updatedAtMs ?: 0L) + 1L),
        )
        diaries[id] = stored
        stored
    }

    override fun getDiaryEntry(id: String, includeDeleted: Boolean): DiaryEntryRecord? = synchronized(lock) {
        diaries[id.trim()]?.takeIf { includeDeleted || !it.deleted }
    }

    override fun getDiaryEntryByDate(dateStr: String): DiaryEntryRecord? = synchronized(lock) {
        diaries.values
            .filter { !it.deleted && it.dateStr == dateStr.trim() }
            .maxByOrNull { it.updatedAtMs }
    }

    override fun listDiaryEntries(limit: Int, includeDeleted: Boolean): List<DiaryEntryRecord> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        diaries.values
            .filter { includeDeleted || !it.deleted }
            .sortedWith(
                compareByDescending<DiaryEntryRecord> { it.dateStr }
                    .thenByDescending { it.createdAtMs }
                    .thenByDescending { it.id },
            )
            .take(limit)
    }

    override fun deleteDiaryEntry(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = diaries[id.trim()]?.takeIf { !it.deleted } ?: return false
        diaries[existing.id] = existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))
        true
    }

    override fun upsertTodo(todo: TodoRecord): TodoRecord = synchronized(lock) {
        val id = todo.id.trim().ifEmpty { "todo_${SoulModelUtils.newUuid().replace("-", "").take(12)}" }
        val existing = todos[id]
        val now = System.currentTimeMillis()
        val stored = todo.copy(
            id = id,
            createdAtMs = todo.createdAtMs.takeIf { it > 0L } ?: existing?.createdAtMs ?: now,
            updatedAtMs = todo.updatedAtMs.takeIf { it > 0L } ?: max(now, (existing?.updatedAtMs ?: 0L) + 1L),
        )
        todos[id] = stored
        stored
    }

    override fun listTodos(includeCompleted: Boolean, limit: Int): List<TodoRecord> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        todos.values
            .filter { !it.deleted && (includeCompleted || !it.completed) }
            .sortedWith(compareBy<TodoRecord> { it.completed }.thenByDescending { it.updatedAtMs })
            .take(limit)
    }

    override fun completeTodo(id: String, nowMs: Long): TodoRecord? = synchronized(lock) {
        val existing = todos[id.trim()]?.takeIf { !it.deleted } ?: return null
        val done = existing.copy(
            completed = true,
            completedAtMs = nowMs,
            updatedAtMs = max(nowMs, existing.updatedAtMs + 1L),
        )
        todos[done.id] = done
        done
    }

    override fun deleteTodo(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = todos[id.trim()]?.takeIf { !it.deleted } ?: return false
        todos[existing.id] = existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))
        true
    }

    override fun upsertFlashNote(note: FlashNoteRecord): FlashNoteRecord = synchronized(lock) {
        val id = note.id.trim().ifEmpty { "note_${SoulModelUtils.newUuid().replace("-", "").take(12)}" }
        val existing = notes[id]
        val now = System.currentTimeMillis()
        val stored = note.copy(
            id = id,
            createdAtMs = note.createdAtMs.takeIf { it > 0L } ?: existing?.createdAtMs ?: now,
            updatedAtMs = note.updatedAtMs.takeIf { it > 0L } ?: max(now, (existing?.updatedAtMs ?: 0L) + 1L),
        )
        notes[id] = stored
        stored
    }

    override fun listFlashNotes(query: String?, limit: Int): List<FlashNoteRecord> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        val q = query?.trim().orEmpty()
        notes.values
            .filter { !it.deleted && (q.isEmpty() || it.content.contains(q, ignoreCase = true) || it.tags.any { t -> t.contains(q, ignoreCase = true) }) }
            .sortedByDescending { it.createdAtMs }
            .take(limit)
    }

    override fun deleteFlashNote(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = notes[id.trim()]?.takeIf { !it.deleted } ?: return false
        notes[existing.id] = existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))
        true
    }

    override fun upsertReminder(reminder: ReminderRecord): ReminderRecord = synchronized(lock) {
        val id = reminder.id.trim().ifEmpty { "rem_${SoulModelUtils.newUuid().replace("-", "").take(12)}" }
        val existing = reminders[id]
        val now = System.currentTimeMillis()
        val stored = reminder.copy(
            id = id,
            createdAtMs = reminder.createdAtMs.takeIf { it > 0L } ?: existing?.createdAtMs ?: now,
            updatedAtMs = reminder.updatedAtMs.takeIf { it > 0L } ?: max(now, (existing?.updatedAtMs ?: 0L) + 1L),
        )
        reminders[id] = stored
        stored
    }

    override fun listReminders(includeFired: Boolean, limit: Int): List<ReminderRecord> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        reminders.values
            .filter { !it.deleted && (includeFired || !it.fired) }
            .sortedBy { it.triggerAtMs }
            .take(limit)
    }

    override fun markReminderFired(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = reminders[id.trim()]?.takeIf { !it.deleted } ?: return false
        reminders[existing.id] = existing.copy(fired = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))
        true
    }

    override fun deleteReminder(id: String, nowMs: Long): Boolean = synchronized(lock) {
        val existing = reminders[id.trim()]?.takeIf { !it.deleted } ?: return false
        reminders[existing.id] = existing.copy(deleted = true, updatedAtMs = max(nowMs, existing.updatedAtMs + 1L))
        true
    }

    override fun getMarkdownDoc(filename: String): MarkdownDoc = synchronized(lock) {
        val safe = MarkdownMemoryMerger.validateFilename(filename)
        markdownDocs.getOrPut(safe) {
            MarkdownDoc(safe, MarkdownMemoryMerger.defaultTemplate(safe), 0L)
        }
    }

    override fun putMarkdownDoc(filename: String, content: String, updatedAtMs: Long?): MarkdownDoc = synchronized(lock) {
        val safe = MarkdownMemoryMerger.validateFilename(filename)
        val prevTs = markdownDocs[safe]?.updatedAtMs ?: 0L
        val nextTs = updatedAtMs?.coerceAtLeast(0L) ?: max(System.currentTimeMillis(), prevTs + 1L)
        val norm = MarkdownMemoryMerger.normalizeLf(content)
        val doc = MarkdownDoc(filename = safe, content = norm, updatedAtMs = nextTs)
        markdownDocs[safe] = doc
        baseDir?.let { dir ->
            MarkdownMemoryMerger.atomicWriteUtf8Lf(File(File(dir, "soul"), safe), norm)
        }
        doc
    }

    override fun appendAutoProfileFact(fact: String, filename: String): Boolean = synchronized(lock) {
        val safe = MarkdownMemoryMerger.validateFilename(filename)
        val current = getMarkdownDoc(safe)
        val (updated, didAppend) = MarkdownMemoryMerger.appendAutoBullet(current.content, fact)
        if (!didAppend) return false
        putMarkdownDoc(safe, updated)
        true
    }

    override fun appendProactiveLog(record: ProactiveLogRecord) {
        synchronized(lock) {
            proactiveLogs.add(record)
        }
    }

    override fun listProactiveLogsByDate(dateStr: String): List<ProactiveLogRecord> = synchronized(lock) {
        proactiveLogs.filter { it.dateStr == dateStr }.sortedByDescending { it.createdAtMs }
    }

    override fun appendUsageLedger(record: UsageLedgerRecord) {
        synchronized(lock) {
            usageLogs.add(record)
        }
    }

    override fun listUsageLedgerByDate(dateStr: String): List<UsageLedgerRecord> = synchronized(lock) {
        usageLogs.filter { it.dateStr == dateStr }.sortedByDescending { it.createdAtMs }
    }

    override fun collectSyncChangesSince(sinceMs: Long): SyncChangesBundle = synchronized(lock) {
        val threshold = sinceMs.coerceAtLeast(0L)
        val mdOut = linkedMapOf<String, MarkdownDoc>()
        for (fname in MarkdownMemoryMerger.ALLOWED_MARKDOWN_FILES.sorted()) {
            val doc = getMarkdownDoc(fname)
            if (doc.updatedAtMs > threshold) mdOut[fname] = doc
        }
        SyncChangesBundle(
            personas = personas.values.filter { it.updatedAtMs > threshold }.sortedWith(compareBy({ it.updatedAtMs }, { it.id })),
            memories = memories.values.filter { it.updatedAtMs > threshold }.sortedWith(compareBy({ it.updatedAtMs }, { it.id })),
            visualMemories = visuals.values.filter { it.updatedAtMs > threshold }.sortedWith(compareBy({ it.updatedAtMs }, { it.id })),
            diaryEntries = diaries.values.filter { it.updatedAtMs > threshold }.sortedWith(compareBy({ it.updatedAtMs }, { it.id })),
            todos = todos.values.filter { it.updatedAtMs > threshold }.sortedWith(compareBy({ it.updatedAtMs }, { it.id })),
            flashNotes = notes.values.filter { it.updatedAtMs > threshold }.sortedWith(compareBy({ it.updatedAtMs }, { it.id })),
            reminders = reminders.values.filter { it.updatedAtMs > threshold }.sortedWith(compareBy({ it.updatedAtMs }, { it.id })),
            markdownDocs = mdOut,
        )
    }

    override fun applySyncChanges(incoming: SyncChangesBundle): SyncApplyResult = synchronized(lock) {
        var personasApplied = 0
        var memoriesApplied = 0
        var visualsApplied = 0
        var diariesApplied = 0
        var todosApplied = 0
        var notesApplied = 0
        var remindersApplied = 0
        var markdownApplied = 0

        for (rec in incoming.personas) {
            val safeId = runCatching { SoulModelUtils.validatePersonaId(rec.id) }.getOrNull() ?: continue
            val existing = personas[safeId]
            val isBuiltIn = existing?.builtIn ?: (safeId in DefaultPersonas.BUILTIN_IDS || rec.builtIn)
            if (isBuiltIn && rec.deleted) continue
            if (existing != null) {
                if (!lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) continue
                if (rec.deleted && !existing.deleted && personas.values.count { !it.deleted } <= 1) continue
            }
            personas[safeId] = rec.normalizedLegacyTts().copy(id = safeId, builtIn = isBuiltIn)
            personasApplied++
        }

        for (rec in incoming.memories) {
            val id = rec.id.trim()
            if (id.isEmpty() || id.length > 128) continue
            if (rec.content.isBlank() && !rec.deleted) continue
            val existing = memories[id]
            if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                continue
            }
            val merged = rec.copy(
                id = id,
                content = rec.content.ifBlank { existing?.content.orEmpty() },
                accessCount = max(existing?.accessCount ?: 0, rec.accessCount),
                lastAccessedMs = max(existing?.lastAccessedMs ?: 0L, rec.lastAccessedMs),
                createdAtMs = if (rec.createdAtMs > 0L) rec.createdAtMs else (existing?.createdAtMs ?: rec.updatedAtMs),
            )
            memories[id] = merged
            if (merged.deleted) {
                visuals.values.filter { it.memoryId == id }.forEach { visualBytes.remove(it.id) }
            }
            memoriesApplied++
        }

        for (rec in incoming.visualMemories) {
            val safeId = runCatching { SoulModelUtils.validateVisualId(rec.id) }.getOrNull() ?: continue
            val existing = visuals[safeId]
            if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                continue
            }
            val memId = rec.memoryId.trim().ifEmpty { "mem_vis_$safeId" }
            if (memId !in memories) {
                val stub = listOf(rec.title, rec.summary).filter { it.isNotBlank() }
                    .joinToString("；").ifEmpty { "第一视角视觉记忆照片" }
                memories[memId] = MemoryRecord(
                    id = memId,
                    kind = MemoryRecord.KIND_VISUAL,
                    content = stub,
                    tags = rec.objects,
                    sourceSession = "sync",
                    importance = 0.75,
                    createdAtMs = if (rec.capturedAtMs > 0L) rec.capturedAtMs else rec.updatedAtMs,
                    updatedAtMs = rec.updatedAtMs,
                    deleted = rec.deleted,
                )
            }
            visuals[safeId] = rec.copy(id = safeId, memoryId = memId)
            if (rec.deleted) visualBytes.remove(safeId)
            visualsApplied++
        }

        for (rec in incoming.diaryEntries) {
            val id = rec.id.trim()
            if (id.isEmpty() || id.length > 128) continue
            val existing = diaries[id]
            if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                continue
            }
            diaries[id] = rec.copy(
                id = id,
                dateStr = rec.dateStr.ifBlank { existing?.dateStr.orEmpty() },
                title = rec.title.ifBlank { existing?.title.orEmpty() },
                body = rec.body.ifBlank { existing?.body.orEmpty() },
                createdAtMs = if (rec.createdAtMs > 0L) rec.createdAtMs else (existing?.createdAtMs ?: rec.updatedAtMs),
            )
            diariesApplied++
        }

        for (rec in incoming.todos) {
            val id = rec.id.trim()
            if (id.isEmpty() || id.length > 128) continue
            if (rec.title.isBlank() && !rec.deleted) continue
            val existing = todos[id]
            if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                continue
            }
            todos[id] = rec.copy(id = id, title = rec.title.ifBlank { existing?.title.orEmpty() })
            todosApplied++
        }

        for (rec in incoming.flashNotes) {
            val id = rec.id.trim()
            if (id.isEmpty() || id.length > 128) continue
            if (rec.content.isBlank() && !rec.deleted) continue
            val existing = notes[id]
            if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                continue
            }
            notes[id] = rec.copy(id = id, content = rec.content.ifBlank { existing?.content.orEmpty() })
            notesApplied++
        }

        for (rec in incoming.reminders) {
            val id = rec.id.trim()
            if (id.isEmpty() || id.length > 128) continue
            if (rec.message.isBlank() && !rec.deleted) continue
            val existing = reminders[id]
            if (existing != null && !lwwShouldApply(existing.updatedAtMs, existing.deleted, rec.updatedAtMs, rec.deleted)) {
                continue
            }
            reminders[id] = rec.copy(id = id, message = rec.message.ifBlank { existing?.message.orEmpty() })
            remindersApplied++
        }

        for ((fname, doc) in incoming.markdownDocs) {
            if (fname !in MarkdownMemoryMerger.ALLOWED_MARKDOWN_FILES) continue
            val local = getMarkdownDoc(fname)
            val merged = MarkdownMemoryMerger.mergeAutoSection(
                localContent = local.content,
                localTs = local.updatedAtMs,
                incomingContent = doc.content,
                incomingTs = doc.updatedAtMs,
            )
            if (merged.changedLocal) {
                putMarkdownDoc(fname, merged.content, updatedAtMs = merged.updatedAtMs)
                markdownApplied++
            }
        }

        SyncApplyResult(
            personasApplied = personasApplied,
            memoriesApplied = memoriesApplied,
            visualMemoriesApplied = visualsApplied,
            diaryEntriesApplied = diariesApplied,
            todosApplied = todosApplied,
            flashNotesApplied = notesApplied,
            remindersApplied = remindersApplied,
            markdownDocsApplied = markdownApplied,
        )
    }

    override fun close() = Unit
}

/**
 * High-level repository wrapping [SoulDataStore] with persona voice-switch matching,
 * active persona resolution, Markdown `## 自动沉淀` merging, and LWW sync helpers.
 */
class SoulMemoryRepository(
    val store: SoulDataStore,
) : SoulDataStore by store {

    fun getActivePersona(activePersonaId: String): PersonaRecord {
        store.getPersona(activePersonaId, includeDeleted = false)?.let { return it }
        store.getPersona(DefaultPersonas.ID_DAFEIYU, includeDeleted = false)?.let { return it }
        store.getPersona(DefaultPersonas.ID_ASSISTANT, includeDeleted = false)?.let { return it }
        return store.listPersonas(includeDeleted = false).firstOrNull()
            ?: DefaultPersonas.builtInList().first()
    }

    /**
     * Detect explicit voice persona-switch commands (e.g. "切换大肥鱼模式", "换成效率助手", "switch to assistant")
     * and return the matching active `personaId`, or `null` for questions / ordinary utterances.
     */
    fun matchPersonaSwitchAlias(transcript: String?): String? {
        val raw = transcript?.trim().orEmpty()
        if (raw.isEmpty() || raw.contains('?') || raw.contains('？')) return null

        val normalized = PUNCT_STRIP_RE.replace(raw, " ").trim()
        if (normalized.isEmpty()) return null
        val compact = normalized.replace(" ", "")
        if (QUESTION_PREFIXES.any { compact.startsWith(it) } ||
            compact.endsWith("吗") || compact.endsWith("呢")
        ) {
            return null
        }

        val candidates = ArrayList<Pair<String, String>>()
        for (p in store.listPersonas(includeDeleted = false)) {
            val allNames = buildList {
                add(p.name)
                add(p.id)
                addAll(p.aliases)
            }
            for (alias in allNames) {
                val clean = PUNCT_STRIP_RE.replace(alias, "").trim()
                if (clean.isNotEmpty()) candidates.add(clean to p.id)
            }
        }
        // Longest alias first so specific phrases ("极简效率助手") match before shorter ones.
        candidates.sortByDescending { it.first.length }

        for ((alias, pid) in candidates) {
            val zhRegex = Regex(
                ZH_SWITCH_RE_TEMPLATE.replace("{alias}", Regex.escape(alias)),
                RegexOption.IGNORE_CASE,
            )
            if (zhRegex.matches(compact)) return pid

            val enRegex = Regex(
                EN_SWITCH_RE_TEMPLATE.replace("{alias}", Regex.escape(alias.lowercase(Locale.US))),
                RegexOption.IGNORE_CASE,
            )
            if (enRegex.matches(normalized.lowercase(Locale.US))) return pid
        }
        return null
    }

    fun mergeAutoSection(
        localContent: String,
        localTs: Long,
        incomingContent: String,
        incomingTs: Long,
    ): MarkdownMemoryMerger.MergeResult =
        MarkdownMemoryMerger.mergeAutoSection(localContent, localTs, incomingContent, incomingTs)

    companion object {
        private val PUNCT_STRIP_RE = Regex("[，。！？、,.!?；;：:…~～\"'“”‘’（）()【】\\[\\]\\s]+")
        private val QUESTION_PREFIXES = listOf("怎么", "如何", "能不能", "可以", "能否", "为什么", "为啥", "什么是", "请问")

        private const val ZH_SWITCH_RE_TEMPLATE =
            "^(?:(?:请|麻烦|帮我|给我|你|把人格|把角色|把模式|把助手)\\s*)*" +
                "(?:切换回|切回|切换到|切到|切换成|切换为|切换|换回|换到|换成|换为|改为|改用|使用|启用|开启|召唤|进入|切|换)" +
                "(?:一下|成|为|到|回)?" +
                "(?:人格|角色|模式|助手)?" +
                "(?:为|成|到)?" +
                "\\s*{alias}\\s*" +
                "(?:人格|角色|模式|助手)?(?:来聊|来陪我|吧|呀|啊|哦|呢|一下)?$"

        private const val EN_SWITCH_RE_TEMPLATE =
            "^(?:please\\s+)?(?:switch|change|activate|enable|use)\\s+" +
                "(?:(?:the\\s+)?persona\\s+(?:to\\s+)?|to\\s+)?" +
                "{alias}(?:\\s+(?:persona|mode))?$"

        fun createAndroid(context: Context): SoulMemoryRepository =
            SoulMemoryRepository(SqliteSoulDataStore(context))
    }
}
