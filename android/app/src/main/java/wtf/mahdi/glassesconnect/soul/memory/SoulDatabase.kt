package wtf.mahdi.glassesconnect.soul.memory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper

/**
 * Android on-device SQLite + FTS4 database (`glasssoul.db`, WAL mode, API 24+ safe).
 *
 * Uses explicit UPDATE-then-INSERT inside transactions (avoiding SQLite 3.24+ UPSERT syntax so
 * `minSdk = 24` devices run reliably without triggering accidental `ON DELETE CASCADE`).
 */
class SoulDatabase(
    context: Context,
    dbName: String = DEFAULT_DB_NAME,
) : SQLiteOpenHelper(context.applicationContext, dbName, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
        runCatching {
            db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS personas (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                aliases_json TEXT NOT NULL DEFAULT '[]',
                system_prompt TEXT NOT NULL DEFAULT '',
                speaking_style TEXT NOT NULL DEFAULT '',
                tts_provider TEXT,
                tts_voice_id TEXT NOT NULL DEFAULT '',
                tts_rate TEXT NOT NULL DEFAULT '',
                tts_instructions TEXT NOT NULL DEFAULT '',
                mood_enabled INTEGER NOT NULL DEFAULT 1,
                built_in INTEGER NOT NULL DEFAULT 0,
                description TEXT NOT NULL DEFAULT '',
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_personas_updated_ms ON personas(updated_at_ms)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                content TEXT NOT NULL,
                tags_json TEXT NOT NULL DEFAULT '[]',
                source_session TEXT NOT NULL DEFAULT '',
                importance REAL NOT NULL DEFAULT 0.5,
                access_count INTEGER NOT NULL DEFAULT 0,
                last_accessed_ms INTEGER NOT NULL DEFAULT 0,
                decay_score REAL NOT NULL DEFAULT 1.0,
                created_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0,
                archived INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_memories_active_kind ON memories(deleted, archived, kind, updated_at_ms DESC)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_updated_ms ON memories(updated_at_ms)")

        // FTS4 is guaranteed available across every Android API 24+ OEM build.
        db.execSQL(
            "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts4(memory_id, tokens)",
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS visual_memories (
                id TEXT PRIMARY KEY,
                memory_id TEXT NOT NULL,
                photo_relpath TEXT NOT NULL,
                title TEXT NOT NULL DEFAULT '',
                summary TEXT NOT NULL DEFAULT '',
                objects_json TEXT NOT NULL DEFAULT '[]',
                location_hint TEXT NOT NULL DEFAULT '',
                captured_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(memory_id) REFERENCES memories(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_visual_memories_captured ON visual_memories(captured_at_ms DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_visual_memories_memory_id ON visual_memories(memory_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_visual_memories_updated_ms ON visual_memories(updated_at_ms)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS diary_entries (
                id TEXT PRIMARY KEY,
                date_str TEXT NOT NULL,
                persona_id TEXT NOT NULL DEFAULT '',
                title TEXT NOT NULL DEFAULT '',
                body TEXT NOT NULL DEFAULT '',
                dream_fragment TEXT NOT NULL DEFAULT '',
                photo_ids_json TEXT NOT NULL DEFAULT '[]',
                mood_snapshot_json TEXT NOT NULL DEFAULT '{}',
                stats_json TEXT NOT NULL DEFAULT '{}',
                created_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_diary_entries_date ON diary_entries(deleted, date_str DESC, created_at_ms DESC)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_diary_entries_updated_ms ON diary_entries(updated_at_ms)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS todos (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                due_at_ms INTEGER,
                priority TEXT NOT NULL DEFAULT 'normal',
                completed INTEGER NOT NULL DEFAULT 0,
                completed_at_ms INTEGER,
                created_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_todos_updated_ms ON todos(updated_at_ms)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS flash_notes (
                id TEXT PRIMARY KEY,
                content TEXT NOT NULL,
                tags_json TEXT NOT NULL DEFAULT '[]',
                created_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_flash_notes_updated_ms ON flash_notes(updated_at_ms)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS reminders (
                id TEXT PRIMARY KEY,
                message TEXT NOT NULL,
                trigger_at_ms INTEGER NOT NULL,
                repeat_rule TEXT NOT NULL DEFAULT '',
                fired INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_reminders_due ON reminders(deleted, fired, trigger_at_ms ASC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_reminders_updated_ms ON reminders(updated_at_ms)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS proactive_log (
                id TEXT PRIMARY KEY,
                date_str TEXT NOT NULL,
                kind TEXT NOT NULL,
                message TEXT NOT NULL DEFAULT '',
                responded INTEGER NOT NULL DEFAULT 0,
                blocked_reason TEXT NOT NULL DEFAULT '',
                created_at_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_proactive_log_date ON proactive_log(date_str, created_at_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS markdown_meta (
                filename TEXT PRIMARY KEY,
                updated_at_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS usage_ledger (
                id TEXT PRIMARY KEY,
                date_str TEXT NOT NULL,
                kind TEXT NOT NULL,
                model TEXT NOT NULL DEFAULT '',
                prompt_tokens INTEGER NOT NULL DEFAULT 0,
                completion_tokens INTEGER NOT NULL DEFAULT 0,
                audio_seconds REAL NOT NULL DEFAULT 0.0,
                chars INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_usage_ledger_date ON usage_ledger(date_str, created_at_ms DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Normalize legacy Azure persona TTS overrides to follow global and clear *Neural voice IDs.
            db.execSQL(
                """
                UPDATE personas
                SET tts_provider = NULL,
                    tts_voice_id = CASE WHEN LOWER(tts_voice_id) LIKE '%neural' THEN '' ELSE tts_voice_id END
                WHERE LOWER(COALESCE(tts_provider, '')) = 'azure'
                """.trimIndent(),
            )
            db.execSQL(
                """
                UPDATE personas
                SET tts_voice_id = ''
                WHERE tts_provider IS NULL AND LOWER(tts_voice_id) LIKE '%neural'
                """.trimIndent(),
            )
        }
    }

    fun <T> inTransaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    // ---------------------------------------------------------------------
    // Personas
    // ---------------------------------------------------------------------

    fun upsertPersona(db: SQLiteDatabase, persona: PersonaRecord) {
        val clean = persona.normalizedLegacyTts()
        val cv = ContentValues().apply {
            put("id", clean.id)
            put("name", clean.name)
            put("aliases_json", SoulModelUtils.stringListToJsonString(clean.aliases))
            put("system_prompt", clean.systemPrompt)
            put("speaking_style", clean.speakingStyle)
            if (clean.ttsProvider.isNullOrBlank()) putNull("tts_provider") else put("tts_provider", clean.ttsProvider)
            put("tts_voice_id", clean.ttsVoiceId)
            put("tts_rate", clean.ttsRate)
            put("tts_instructions", clean.ttsInstructions)
            put("mood_enabled", if (clean.moodEnabled) 1 else 0)
            put("built_in", if (clean.builtIn) 1 else 0)
            put("description", clean.description)
            put("updated_at_ms", clean.updatedAtMs)
            put("deleted", if (clean.deleted) 1 else 0)
        }
        val updated = db.update("personas", cv, "id = ?", arrayOf(clean.id))
        if (updated == 0) {
            db.insertOrThrow("personas", null, cv)
        }
    }

    fun getPersona(id: String, includeDeleted: Boolean = false): PersonaRecord? {
        val sql = buildString {
            append("SELECT * FROM personas WHERE id = ?")
            if (!includeDeleted) append(" AND deleted = 0")
        }
        return readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            if (c.moveToFirst()) cursorToPersona(c) else null
        }
    }

    fun listPersonas(includeDeleted: Boolean = false): List<PersonaRecord> {
        val sql = if (includeDeleted) {
            "SELECT * FROM personas ORDER BY id ASC"
        } else {
            "SELECT * FROM personas WHERE deleted = 0 ORDER BY id ASC"
        }
        return readableDatabase.rawQuery(sql, null).use { c ->
            buildList {
                while (c.moveToNext()) add(cursorToPersona(c))
            }
        }
    }

    // ---------------------------------------------------------------------
    // Memories + FTS4
    // ---------------------------------------------------------------------

    fun upsertMemory(db: SQLiteDatabase, record: MemoryRecord) {
        val cv = ContentValues().apply {
            put("id", record.id)
            put("kind", MemoryRecord.normalizeKind(record.kind))
            put("content", record.content)
            put("tags_json", SoulModelUtils.stringListToJsonString(record.tags))
            put("source_session", record.sourceSession)
            put("importance", record.importance.coerceIn(0.0, 1.0))
            put("access_count", record.accessCount.coerceAtLeast(0))
            put("last_accessed_ms", record.lastAccessedMs.coerceAtLeast(0L))
            put("decay_score", record.decayScore)
            put("created_at_ms", record.createdAtMs)
            put("updated_at_ms", record.updatedAtMs)
            put("deleted", if (record.deleted) 1 else 0)
            put("archived", if (record.archived) 1 else 0)
        }
        val updated = db.update("memories", cv, "id = ?", arrayOf(record.id))
        if (updated == 0) {
            db.insertOrThrow("memories", null, cv)
        }

        db.delete("memories_fts", "memory_id = ?", arrayOf(record.id))
        if (!record.deleted && !record.archived) {
            val combined = if (record.tags.isEmpty()) {
                record.content
            } else {
                "${record.content} ${record.tags.joinToString(" ")}"
            }
            val tokens = FtsTokenizer.tokenizeForFts(combined)
            val ftsCv = ContentValues().apply {
                put("memory_id", record.id)
                put("tokens", tokens)
            }
            db.insert("memories_fts", null, ftsCv)
        }
    }

    fun getMemory(id: String, includeDeleted: Boolean = false): MemoryRecord? {
        val sql = buildString {
            append("SELECT * FROM memories WHERE id = ?")
            if (!includeDeleted) append(" AND deleted = 0")
        }
        return readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            if (c.moveToFirst()) cursorToMemory(c) else null
        }
    }

    fun listMemories(
        kind: String? = null,
        includeArchived: Boolean = false,
        includeDeleted: Boolean = false,
        limit: Int = 50,
    ): List<MemoryRecord> {
        if (limit <= 0) return emptyList()
        val args = ArrayList<String>()
        val sql = buildString {
            append("SELECT * FROM memories WHERE 1=1")
            if (!includeDeleted) append(" AND deleted = 0")
            if (!includeArchived) append(" AND archived = 0")
            if (!kind.isNullOrBlank()) {
                append(" AND kind = ?")
                args.add(MemoryRecord.normalizeKind(kind))
            }
            append(" ORDER BY updated_at_ms DESC, id DESC LIMIT ?")
            args.add(limit.toString())
        }
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            buildList {
                while (c.moveToNext()) add(cursorToMemory(c))
            }
        }
    }

    data class MemoryCandidateRow(
        val memory: MemoryRecord,
        val visualId: String = "",
        val visualCapturedAtMs: Long = 0L,
        val visualLocationHint: String = "",
    )

    /**
     * FTS4 candidate fetch with automatic `LIKE` fallback when [query] yields no FTS tokens or
     * if an OEM SQLite build rejects a MATCH expression.
     */
    fun searchMemoryCandidates(
        query: String,
        kinds: List<String>? = null,
        limit: Int = 48,
    ): List<MemoryCandidateRow> {
        if (limit <= 0) return emptyList()
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        val validKinds = kinds?.map { MemoryRecord.normalizeKind(it) }?.distinct().orEmpty()
        val ftsQuery = FtsTokenizer.buildFtsQuery(cleanQuery)
        if (ftsQuery.isNotEmpty()) {
            val ftsRows = runCatching { queryMemoriesByFts(ftsQuery, validKinds, limit) }.getOrNull()
            if (ftsRows != null && ftsRows.isNotEmpty()) {
                return ftsRows
            }
        }
        return queryMemoriesByLike(cleanQuery, validKinds, limit)
    }

    private fun queryMemoriesByFts(
        ftsQuery: String,
        validKinds: List<String>,
        limit: Int,
    ): List<MemoryCandidateRow> {
        val args = ArrayList<String>().apply { add(ftsQuery) }
        val sql = buildString {
            append(
                """
                SELECT DISTINCT
                    m.id, m.kind, m.content, m.tags_json, m.source_session,
                    m.importance, m.access_count, m.last_accessed_ms, m.decay_score,
                    m.created_at_ms, m.updated_at_ms, m.deleted, m.archived,
                    v.id AS v_id, v.captured_at_ms AS v_captured_at_ms, v.location_hint AS v_location_hint
                FROM memories_fts
                JOIN memories m ON m.id = memories_fts.memory_id
                LEFT JOIN visual_memories v ON v.memory_id = m.id AND v.deleted = 0
                WHERE memories_fts.tokens MATCH ?
                  AND m.deleted = 0
                  AND m.archived = 0
                """.trimIndent(),
            )
            if (validKinds.isNotEmpty()) {
                append(" AND m.kind IN (${validKinds.joinToString(",") { "?" }})")
                args.addAll(validKinds)
            }
            append(" ORDER BY m.updated_at_ms DESC LIMIT ?")
            args.add(limit.toString())
        }
        return try {
            readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
                readCandidateRows(c)
            }
        } catch (_: SQLiteException) {
            emptyList()
        }
    }

    private fun queryMemoriesByLike(
        rawQuery: String,
        validKinds: List<String>,
        limit: Int,
    ): List<MemoryCandidateRow> {
        val terms = FtsTokenizer.extractQueryTerms(rawQuery).orderedTerms
            .ifEmpty { listOf(rawQuery) }
            .take(6)
        val args = ArrayList<String>()
        val sql = buildString {
            append(
                """
                SELECT
                    m.id, m.kind, m.content, m.tags_json, m.source_session,
                    m.importance, m.access_count, m.last_accessed_ms, m.decay_score,
                    m.created_at_ms, m.updated_at_ms, m.deleted, m.archived,
                    v.id AS v_id, v.captured_at_ms AS v_captured_at_ms, v.location_hint AS v_location_hint
                FROM memories m
                LEFT JOIN visual_memories v ON v.memory_id = m.id AND v.deleted = 0
                WHERE m.deleted = 0 AND m.archived = 0
                """.trimIndent(),
            )
            if (validKinds.isNotEmpty()) {
                append(" AND m.kind IN (${validKinds.joinToString(",") { "?" }})")
                args.addAll(validKinds)
            }
            append(" AND (")
            terms.forEachIndexed { idx, term ->
                if (idx > 0) append(" OR ")
                append("m.content LIKE ? OR m.tags_json LIKE ?")
                val pattern = "%$term%"
                args.add(pattern)
                args.add(pattern)
            }
            append(") ORDER BY m.updated_at_ms DESC LIMIT ?")
            args.add(limit.toString())
        }
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            readCandidateRows(c)
        }
    }

    private fun readCandidateRows(c: Cursor): List<MemoryCandidateRow> {
        val seen = HashSet<String>()
        return buildList {
            while (c.moveToNext()) {
                val mem = cursorToMemory(c)
                if (!seen.add(mem.id)) continue
                val vidIdx = c.getColumnIndex("v_id")
                val capIdx = c.getColumnIndex("v_captured_at_ms")
                val locIdx = c.getColumnIndex("v_location_hint")
                add(
                    MemoryCandidateRow(
                        memory = mem,
                        visualId = if (vidIdx >= 0 && !c.isNull(vidIdx)) c.getString(vidIdx) else "",
                        visualCapturedAtMs = if (capIdx >= 0 && !c.isNull(capIdx)) c.getLong(capIdx) else 0L,
                        visualLocationHint = if (locIdx >= 0 && !c.isNull(locIdx)) c.getString(locIdx) else "",
                    ),
                )
            }
        }
    }

    fun recordMemoryAccess(db: SQLiteDatabase, memoryIds: List<String>, accessMs: Long) {
        if (memoryIds.isEmpty()) return
        for (id in memoryIds) {
            db.execSQL(
                "UPDATE memories SET access_count = access_count + 1, last_accessed_ms = ? WHERE id = ? AND deleted = 0",
                arrayOf<Any>(accessMs, id),
            )
        }
    }

    // ---------------------------------------------------------------------
    // Visual Memories
    // ---------------------------------------------------------------------

    fun upsertVisualMemory(db: SQLiteDatabase, record: VisualMemoryRecord) {
        val cv = ContentValues().apply {
            put("id", record.id)
            put("memory_id", record.memoryId)
            put("photo_relpath", record.photoRelPath)
            put("title", record.title)
            put("summary", record.summary)
            put("objects_json", SoulModelUtils.stringListToJsonString(record.objects))
            put("location_hint", record.locationHint)
            put("captured_at_ms", record.capturedAtMs)
            put("updated_at_ms", record.updatedAtMs)
            put("deleted", if (record.deleted) 1 else 0)
        }
        val updated = db.update("visual_memories", cv, "id = ?", arrayOf(record.id))
        if (updated == 0) {
            db.insertOrThrow("visual_memories", null, cv)
        }
    }

    fun getVisualMemory(id: String, includeDeleted: Boolean = false): VisualMemoryRecord? {
        val sql = buildString {
            append("SELECT * FROM visual_memories WHERE id = ?")
            if (!includeDeleted) append(" AND deleted = 0")
        }
        return readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            if (c.moveToFirst()) cursorToVisual(c) else null
        }
    }

    fun listVisualMemories(limit: Int = 50, includeDeleted: Boolean = false): List<VisualMemoryRecord> {
        if (limit <= 0) return emptyList()
        val sql = if (includeDeleted) {
            "SELECT * FROM visual_memories ORDER BY captured_at_ms DESC, id DESC LIMIT ?"
        } else {
            """
            SELECT v.* FROM visual_memories v
            LEFT JOIN memories m ON m.id = v.memory_id
            WHERE v.deleted = 0 AND (m.deleted IS NULL OR m.deleted = 0)
            ORDER BY v.captured_at_ms DESC, v.id DESC LIMIT ?
            """.trimIndent()
        }
        return readableDatabase.rawQuery(sql, arrayOf(limit.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(cursorToVisual(c))
            }
        }
    }

    fun listVisualMemoriesByMemoryId(memoryId: String): List<VisualMemoryRecord> =
        readableDatabase.rawQuery(
            "SELECT * FROM visual_memories WHERE memory_id = ?",
            arrayOf(memoryId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(cursorToVisual(c))
            }
        }

    fun listVisualMemoriesInRange(startMs: Long, endMs: Long): List<VisualMemoryRecord> =
        readableDatabase.rawQuery(
            """
            SELECT v.* FROM visual_memories v
            LEFT JOIN memories m ON m.id = v.memory_id
            WHERE v.deleted = 0 AND (m.deleted IS NULL OR m.deleted = 0)
              AND v.captured_at_ms >= ? AND v.captured_at_ms <= ?
            ORDER BY v.captured_at_ms ASC, v.id ASC
            """.trimIndent(),
            arrayOf(startMs.toString(), endMs.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(cursorToVisual(c))
            }
        }

    // ---------------------------------------------------------------------
    // Diary Entries
    // ---------------------------------------------------------------------

    fun upsertDiaryEntry(db: SQLiteDatabase, entry: DiaryEntryRecord) {
        val cv = ContentValues().apply {
            put("id", entry.id)
            put("date_str", entry.dateStr)
            put("persona_id", entry.personaId)
            put("title", entry.title)
            put("body", entry.body)
            put("dream_fragment", entry.dreamFragment)
            put("photo_ids_json", SoulModelUtils.stringListToJsonString(entry.photoIds))
            put("mood_snapshot_json", SoulModelUtils.parseJsonObjectString(entry.moodSnapshotJson))
            put("stats_json", SoulModelUtils.parseJsonObjectString(entry.statsJson))
            put("created_at_ms", entry.createdAtMs)
            put("updated_at_ms", entry.updatedAtMs)
            put("deleted", if (entry.deleted) 1 else 0)
        }
        val updated = db.update("diary_entries", cv, "id = ?", arrayOf(entry.id))
        if (updated == 0) {
            db.insertOrThrow("diary_entries", null, cv)
        }
    }

    fun getDiaryEntry(id: String, includeDeleted: Boolean = false): DiaryEntryRecord? {
        val sql = buildString {
            append("SELECT * FROM diary_entries WHERE id = ?")
            if (!includeDeleted) append(" AND deleted = 0")
        }
        return readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            if (c.moveToFirst()) cursorToDiary(c) else null
        }
    }

    fun getDiaryEntryByDate(dateStr: String): DiaryEntryRecord? =
        readableDatabase.rawQuery(
            "SELECT * FROM diary_entries WHERE date_str = ? AND deleted = 0 ORDER BY updated_at_ms DESC LIMIT 1",
            arrayOf(dateStr),
        ).use { c ->
            if (c.moveToFirst()) cursorToDiary(c) else null
        }

    fun listDiaryEntries(limit: Int = 30, includeDeleted: Boolean = false): List<DiaryEntryRecord> {
        if (limit <= 0) return emptyList()
        val where = if (includeDeleted) "" else "WHERE deleted = 0"
        return readableDatabase.rawQuery(
            "SELECT * FROM diary_entries $where ORDER BY date_str DESC, created_at_ms DESC, id DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(cursorToDiary(c))
            }
        }
    }

    // ---------------------------------------------------------------------
    // Todos / Flash Notes / Reminders
    // ---------------------------------------------------------------------

    fun upsertTodo(db: SQLiteDatabase, todo: TodoRecord) {
        val cv = ContentValues().apply {
            put("id", todo.id)
            put("title", todo.title)
            if (todo.dueAtMs != null) put("due_at_ms", todo.dueAtMs) else putNull("due_at_ms")
            put("priority", TodoRecord.normalizePriority(todo.priority))
            put("completed", if (todo.completed) 1 else 0)
            if (todo.completedAtMs != null) put("completed_at_ms", todo.completedAtMs) else putNull("completed_at_ms")
            put("created_at_ms", todo.createdAtMs)
            put("updated_at_ms", todo.updatedAtMs)
            put("deleted", if (todo.deleted) 1 else 0)
        }
        val updated = db.update("todos", cv, "id = ?", arrayOf(todo.id))
        if (updated == 0) {
            db.insertOrThrow("todos", null, cv)
        }
    }

    fun getTodo(id: String, includeDeleted: Boolean = false): TodoRecord? {
        val sql = buildString {
            append("SELECT * FROM todos WHERE id = ?")
            if (!includeDeleted) append(" AND deleted = 0")
        }
        return readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            if (c.moveToFirst()) cursorToTodo(c) else null
        }
    }

    fun listTodos(includeCompleted: Boolean = true, limit: Int = 50): List<TodoRecord> {
        if (limit <= 0) return emptyList()
        val sql = if (includeCompleted) {
            "SELECT * FROM todos WHERE deleted = 0 ORDER BY completed ASC, updated_at_ms DESC LIMIT ?"
        } else {
            "SELECT * FROM todos WHERE deleted = 0 AND completed = 0 ORDER BY updated_at_ms DESC LIMIT ?"
        }
        return readableDatabase.rawQuery(sql, arrayOf(limit.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(cursorToTodo(c))
            }
        }
    }

    fun upsertFlashNote(db: SQLiteDatabase, note: FlashNoteRecord) {
        val cv = ContentValues().apply {
            put("id", note.id)
            put("content", note.content)
            put("tags_json", SoulModelUtils.stringListToJsonString(note.tags))
            put("created_at_ms", note.createdAtMs)
            put("updated_at_ms", note.updatedAtMs)
            put("deleted", if (note.deleted) 1 else 0)
        }
        val updated = db.update("flash_notes", cv, "id = ?", arrayOf(note.id))
        if (updated == 0) {
            db.insertOrThrow("flash_notes", null, cv)
        }
    }

    fun getFlashNote(id: String, includeDeleted: Boolean = false): FlashNoteRecord? {
        val sql = buildString {
            append("SELECT * FROM flash_notes WHERE id = ?")
            if (!includeDeleted) append(" AND deleted = 0")
        }
        return readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            if (c.moveToFirst()) cursorToFlashNote(c) else null
        }
    }

    fun listFlashNotes(query: String? = null, limit: Int = 50): List<FlashNoteRecord> {
        if (limit <= 0) return emptyList()
        val q = query?.trim().orEmpty()
        return if (q.isEmpty()) {
            readableDatabase.rawQuery(
                "SELECT * FROM flash_notes WHERE deleted = 0 ORDER BY created_at_ms DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                buildList { while (c.moveToNext()) add(cursorToFlashNote(c)) }
            }
        } else {
            val like = "%$q%"
            readableDatabase.rawQuery(
                "SELECT * FROM flash_notes WHERE deleted = 0 AND (content LIKE ? OR tags_json LIKE ?) ORDER BY created_at_ms DESC LIMIT ?",
                arrayOf(like, like, limit.toString()),
            ).use { c ->
                buildList { while (c.moveToNext()) add(cursorToFlashNote(c)) }
            }
        }
    }

    fun upsertReminder(db: SQLiteDatabase, reminder: ReminderRecord) {
        val cv = ContentValues().apply {
            put("id", reminder.id)
            put("message", reminder.message)
            put("trigger_at_ms", reminder.triggerAtMs)
            put("repeat_rule", reminder.repeatRule)
            put("fired", if (reminder.fired) 1 else 0)
            put("created_at_ms", reminder.createdAtMs)
            put("updated_at_ms", reminder.updatedAtMs)
            put("deleted", if (reminder.deleted) 1 else 0)
        }
        val updated = db.update("reminders", cv, "id = ?", arrayOf(reminder.id))
        if (updated == 0) {
            db.insertOrThrow("reminders", null, cv)
        }
    }

    fun getReminder(id: String, includeDeleted: Boolean = false): ReminderRecord? {
        val sql = buildString {
            append("SELECT * FROM reminders WHERE id = ?")
            if (!includeDeleted) append(" AND deleted = 0")
        }
        return readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            if (c.moveToFirst()) cursorToReminder(c) else null
        }
    }

    fun listReminders(includeFired: Boolean = false, limit: Int = 50): List<ReminderRecord> {
        if (limit <= 0) return emptyList()
        val sql = if (includeFired) {
            "SELECT * FROM reminders WHERE deleted = 0 ORDER BY trigger_at_ms ASC LIMIT ?"
        } else {
            "SELECT * FROM reminders WHERE deleted = 0 AND fired = 0 ORDER BY trigger_at_ms ASC LIMIT ?"
        }
        return readableDatabase.rawQuery(sql, arrayOf(limit.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(cursorToReminder(c))
            }
        }
    }

    // ---------------------------------------------------------------------
    // Markdown Meta, Proactive Log, Usage Ledger
    // ---------------------------------------------------------------------

    fun getMarkdownUpdatedAtMs(filename: String): Long =
        readableDatabase.rawQuery(
            "SELECT updated_at_ms FROM markdown_meta WHERE filename = ?",
            arrayOf(filename),
        ).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    fun setMarkdownUpdatedAtMs(db: SQLiteDatabase, filename: String, updatedAtMs: Long) {
        val cv = ContentValues().apply {
            put("filename", filename)
            put("updated_at_ms", updatedAtMs.coerceAtLeast(0L))
        }
        val updated = db.update("markdown_meta", cv, "filename = ?", arrayOf(filename))
        if (updated == 0) {
            db.insertOrThrow("markdown_meta", null, cv)
        }
    }

    fun appendProactiveLog(db: SQLiteDatabase, record: ProactiveLogRecord) {
        val cv = ContentValues().apply {
            put("id", record.id)
            put("date_str", record.dateStr)
            put("kind", record.kind)
            put("message", record.message)
            put("responded", if (record.responded) 1 else 0)
            put("blocked_reason", record.blockedReason)
            put("created_at_ms", record.createdAtMs)
        }
        val updated = db.update("proactive_log", cv, "id = ?", arrayOf(record.id))
        if (updated == 0) {
            db.insertOrThrow("proactive_log", null, cv)
        }
    }

    fun listProactiveLogsByDate(dateStr: String): List<ProactiveLogRecord> =
        readableDatabase.rawQuery(
            "SELECT * FROM proactive_log WHERE date_str = ? ORDER BY created_at_ms DESC",
            arrayOf(dateStr),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        ProactiveLogRecord(
                            id = c.getString(c.getColumnIndexOrThrow("id")),
                            dateStr = c.getString(c.getColumnIndexOrThrow("date_str")),
                            kind = c.getString(c.getColumnIndexOrThrow("kind")),
                            message = c.getString(c.getColumnIndexOrThrow("message")),
                            responded = c.getInt(c.getColumnIndexOrThrow("responded")) != 0,
                            blockedReason = c.getString(c.getColumnIndexOrThrow("blocked_reason")),
                            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                        ),
                    )
                }
            }
        }

    fun appendUsageLedger(db: SQLiteDatabase, record: UsageLedgerRecord) {
        val cv = ContentValues().apply {
            put("id", record.id)
            put("date_str", record.dateStr)
            put("kind", record.kind)
            put("model", record.model)
            put("prompt_tokens", record.promptTokens)
            put("completion_tokens", record.completionTokens)
            put("audio_seconds", record.audioSeconds)
            put("chars", record.chars)
            put("created_at_ms", record.createdAtMs)
        }
        val updated = db.update("usage_ledger", cv, "id = ?", arrayOf(record.id))
        if (updated == 0) {
            db.insertOrThrow("usage_ledger", null, cv)
        }
    }

    fun listUsageLedgerByDate(dateStr: String): List<UsageLedgerRecord> =
        readableDatabase.rawQuery(
            "SELECT * FROM usage_ledger WHERE date_str = ? ORDER BY created_at_ms DESC",
            arrayOf(dateStr),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        UsageLedgerRecord(
                            id = c.getString(c.getColumnIndexOrThrow("id")),
                            dateStr = c.getString(c.getColumnIndexOrThrow("date_str")),
                            kind = c.getString(c.getColumnIndexOrThrow("kind")),
                            model = c.getString(c.getColumnIndexOrThrow("model")),
                            promptTokens = c.getInt(c.getColumnIndexOrThrow("prompt_tokens")),
                            completionTokens = c.getInt(c.getColumnIndexOrThrow("completion_tokens")),
                            audioSeconds = c.getDouble(c.getColumnIndexOrThrow("audio_seconds")),
                            chars = c.getInt(c.getColumnIndexOrThrow("chars")),
                            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                        ),
                    )
                }
            }
        }

    // ---------------------------------------------------------------------
    // Tombstone-aware Incremental Sync Queries
    // ---------------------------------------------------------------------

    fun getChangesSince(
        sinceMs: Long,
        markdownReader: (String) -> String = { "" },
    ): SyncChangesBundle {
        val threshold = sinceMs.coerceAtLeast(0L).toString()
        val db = readableDatabase

        val personas = db.rawQuery(
            "SELECT * FROM personas WHERE updated_at_ms > ? ORDER BY updated_at_ms ASC, id ASC",
            arrayOf(threshold),
        ).use { c -> buildList { while (c.moveToNext()) add(cursorToPersona(c)) } }

        val memories = db.rawQuery(
            "SELECT * FROM memories WHERE updated_at_ms > ? ORDER BY updated_at_ms ASC, id ASC",
            arrayOf(threshold),
        ).use { c -> buildList { while (c.moveToNext()) add(cursorToMemory(c)) } }

        val visuals = db.rawQuery(
            "SELECT * FROM visual_memories WHERE updated_at_ms > ? ORDER BY updated_at_ms ASC, id ASC",
            arrayOf(threshold),
        ).use { c -> buildList { while (c.moveToNext()) add(cursorToVisual(c)) } }

        val diaries = db.rawQuery(
            "SELECT * FROM diary_entries WHERE updated_at_ms > ? ORDER BY updated_at_ms ASC, id ASC",
            arrayOf(threshold),
        ).use { c -> buildList { while (c.moveToNext()) add(cursorToDiary(c)) } }

        val todos = db.rawQuery(
            "SELECT * FROM todos WHERE updated_at_ms > ? ORDER BY updated_at_ms ASC, id ASC",
            arrayOf(threshold),
        ).use { c -> buildList { while (c.moveToNext()) add(cursorToTodo(c)) } }

        val notes = db.rawQuery(
            "SELECT * FROM flash_notes WHERE updated_at_ms > ? ORDER BY updated_at_ms ASC, id ASC",
            arrayOf(threshold),
        ).use { c -> buildList { while (c.moveToNext()) add(cursorToFlashNote(c)) } }

        val reminders = db.rawQuery(
            "SELECT * FROM reminders WHERE updated_at_ms > ? ORDER BY updated_at_ms ASC, id ASC",
            arrayOf(threshold),
        ).use { c -> buildList { while (c.moveToNext()) add(cursorToReminder(c)) } }

        val markdownDocs = linkedMapOf<String, MarkdownDoc>()
        db.rawQuery(
            "SELECT filename, updated_at_ms FROM markdown_meta WHERE updated_at_ms > ? ORDER BY filename ASC",
            arrayOf(threshold),
        ).use { c ->
            while (c.moveToNext()) {
                val fname = c.getString(0)
                val ts = c.getLong(1)
                if (fname in MarkdownMemoryMerger.ALLOWED_MARKDOWN_FILES) {
                    markdownDocs[fname] = MarkdownDoc(
                        filename = fname,
                        content = markdownReader(fname),
                        updatedAtMs = ts,
                    )
                }
            }
        }

        return SyncChangesBundle(
            personas = personas,
            memories = memories,
            visualMemories = visuals,
            diaryEntries = diaries,
            todos = todos,
            flashNotes = notes,
            reminders = reminders,
            markdownDocs = markdownDocs,
        )
    }

    // ---------------------------------------------------------------------
    // Cursor Mappers
    // ---------------------------------------------------------------------

    private fun cursorToPersona(c: Cursor): PersonaRecord {
        val providerIdx = c.getColumnIndexOrThrow("tts_provider")
        return PersonaRecord(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            name = c.getString(c.getColumnIndexOrThrow("name")),
            aliases = SoulModelUtils.parseStringList(c.getString(c.getColumnIndexOrThrow("aliases_json"))),
            systemPrompt = c.getString(c.getColumnIndexOrThrow("system_prompt")),
            speakingStyle = c.getString(c.getColumnIndexOrThrow("speaking_style")),
            ttsProvider = if (c.isNull(providerIdx)) null else c.getString(providerIdx),
            ttsVoiceId = c.getString(c.getColumnIndexOrThrow("tts_voice_id")),
            ttsRate = c.getString(c.getColumnIndexOrThrow("tts_rate")),
            ttsInstructions = c.getString(c.getColumnIndexOrThrow("tts_instructions")),
            moodEnabled = c.getInt(c.getColumnIndexOrThrow("mood_enabled")) != 0,
            builtIn = c.getInt(c.getColumnIndexOrThrow("built_in")) != 0,
            updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
            deleted = c.getInt(c.getColumnIndexOrThrow("deleted")) != 0,
            description = c.getString(c.getColumnIndexOrThrow("description")),
        ).normalizedLegacyTts()
    }

    private fun cursorToMemory(c: Cursor): MemoryRecord = MemoryRecord(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        kind = c.getString(c.getColumnIndexOrThrow("kind")),
        content = c.getString(c.getColumnIndexOrThrow("content")),
        tags = SoulModelUtils.parseStringList(c.getString(c.getColumnIndexOrThrow("tags_json"))),
        sourceSession = c.getString(c.getColumnIndexOrThrow("source_session")),
        importance = c.getDouble(c.getColumnIndexOrThrow("importance")),
        accessCount = c.getInt(c.getColumnIndexOrThrow("access_count")),
        lastAccessedMs = c.getLong(c.getColumnIndexOrThrow("last_accessed_ms")),
        decayScore = c.getDouble(c.getColumnIndexOrThrow("decay_score")),
        createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
        updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
        deleted = c.getInt(c.getColumnIndexOrThrow("deleted")) != 0,
        archived = c.getInt(c.getColumnIndexOrThrow("archived")) != 0,
    )

    private fun cursorToVisual(c: Cursor): VisualMemoryRecord = VisualMemoryRecord(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        memoryId = c.getString(c.getColumnIndexOrThrow("memory_id")),
        photoRelPath = c.getString(c.getColumnIndexOrThrow("photo_relpath")),
        title = c.getString(c.getColumnIndexOrThrow("title")),
        summary = c.getString(c.getColumnIndexOrThrow("summary")),
        objects = SoulModelUtils.parseStringList(c.getString(c.getColumnIndexOrThrow("objects_json"))),
        locationHint = c.getString(c.getColumnIndexOrThrow("location_hint")),
        capturedAtMs = c.getLong(c.getColumnIndexOrThrow("captured_at_ms")),
        updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
        deleted = c.getInt(c.getColumnIndexOrThrow("deleted")) != 0,
    )

    private fun cursorToDiary(c: Cursor): DiaryEntryRecord = DiaryEntryRecord(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        dateStr = c.getString(c.getColumnIndexOrThrow("date_str")),
        personaId = c.getString(c.getColumnIndexOrThrow("persona_id")),
        title = c.getString(c.getColumnIndexOrThrow("title")),
        body = c.getString(c.getColumnIndexOrThrow("body")),
        dreamFragment = c.getString(c.getColumnIndexOrThrow("dream_fragment")),
        photoIds = SoulModelUtils.parseStringList(c.getString(c.getColumnIndexOrThrow("photo_ids_json"))),
        moodSnapshotJson = c.getString(c.getColumnIndexOrThrow("mood_snapshot_json")),
        statsJson = c.getString(c.getColumnIndexOrThrow("stats_json")),
        createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
        updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
        deleted = c.getInt(c.getColumnIndexOrThrow("deleted")) != 0,
    )

    private fun cursorToTodo(c: Cursor): TodoRecord {
        val dueIdx = c.getColumnIndexOrThrow("due_at_ms")
        val compIdx = c.getColumnIndexOrThrow("completed_at_ms")
        return TodoRecord(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            dueAtMs = if (c.isNull(dueIdx)) null else c.getLong(dueIdx),
            priority = c.getString(c.getColumnIndexOrThrow("priority")),
            completed = c.getInt(c.getColumnIndexOrThrow("completed")) != 0,
            completedAtMs = if (c.isNull(compIdx)) null else c.getLong(compIdx),
            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
            updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
            deleted = c.getInt(c.getColumnIndexOrThrow("deleted")) != 0,
        )
    }

    private fun cursorToFlashNote(c: Cursor): FlashNoteRecord = FlashNoteRecord(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        content = c.getString(c.getColumnIndexOrThrow("content")),
        tags = SoulModelUtils.parseStringList(c.getString(c.getColumnIndexOrThrow("tags_json"))),
        createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
        updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
        deleted = c.getInt(c.getColumnIndexOrThrow("deleted")) != 0,
    )

    private fun cursorToReminder(c: Cursor): ReminderRecord = ReminderRecord(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        message = c.getString(c.getColumnIndexOrThrow("message")),
        triggerAtMs = c.getLong(c.getColumnIndexOrThrow("trigger_at_ms")),
        repeatRule = c.getString(c.getColumnIndexOrThrow("repeat_rule")),
        fired = c.getInt(c.getColumnIndexOrThrow("fired")) != 0,
        createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
        updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
        deleted = c.getInt(c.getColumnIndexOrThrow("deleted")) != 0,
    )

    companion object {
        const val DEFAULT_DB_NAME = "glasssoul.db"
        const val DB_VERSION = 2
    }
}
