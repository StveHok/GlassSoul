package wtf.mahdi.glassesconnect.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One question and answer. [session] groups turns of one conversation session (follow-ups share context). */
data class AiTurn(
    val time: Long,
    val session: Long,
    val question: String,
    val answer: String,
    /** take_photo or phone-attached image (files/ai-images), shown with the turn. */
    val photo: String? = null,
    /** capture_photo ran: a full-size photo went to the glasses storage / Gallery. */
    val captured: Boolean = false,
    /** Why the turn ended without a full answer. */
    val error: String? = null,
    /** Turn origin: [SOURCE_GLASSES], [SOURCE_TEXT], or [SOURCE_PROACTIVE]. */
    val source: String = SOURCE_GLASSES,
    /** Persona active when this turn was generated (e.g. `"dafeiyu"`). */
    val personaId: String = "",
    /** Compact summary of tools called during this turn (e.g. `"get_weather, add_todo"`). */
    val toolSummary: String = "",
    /** True if this turn saved a persistent first-person visual memory photo. */
    val visualMemorySaved: Boolean = false,
) {
    companion object {
        const val SOURCE_GLASSES = "glasses"
        const val SOURCE_TEXT = "text"
        const val SOURCE_PROACTIVE = "proactive"
    }
}

/** Local conversation history (files/ai-history.json), newest last, at most [MAX] turns. */
class AiHistory(private val file: File) {
    private val _turns = MutableStateFlow(load())
    val turns: StateFlow<List<AiTurn>> = _turns.asStateFlow()

    @Synchronized
    fun add(turn: AiTurn) {
        val all = _turns.value + turn
        val dropped = all.dropLast(MAX)
        dropped.forEach { t -> deleteEphemeralPhoto(t.photo) }
        _turns.value = all.takeLast(MAX)
        save()
    }

    @Synchronized
    fun clear() {
        _turns.value.forEach { t -> deleteEphemeralPhoto(t.photo) }
        _turns.value = emptyList()
        save()
    }

    private fun deleteEphemeralPhoto(path: String?) {
        if (path.isNullOrBlank()) return
        val f = File(path)
        // Only delete temporary AI chat attachments in ai-images; never delete persistent soul/visuals photos.
        if (f.parentFile?.name == "ai-images") {
            runCatching { f.delete() }
        }
    }

    private fun save() {
        val arr = JSONArray()
        _turns.value.forEach { t ->
            arr.put(
                JSONObject()
                    .put("time", t.time)
                    .put("session", t.session)
                    .put("q", t.question)
                    .put("a", t.answer)
                    .put("photo", t.photo)
                    .put("captured", t.captured)
                    .put("error", t.error)
                    .put("source", t.source)
                    .put("persona_id", t.personaId)
                    .put("tool_summary", t.toolSummary)
                    .put("visual_memory_saved", t.visualMemorySaved),
            )
        }
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(arr.toString())
        }
    }

    private fun load(): List<AiTurn> = runCatching {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            AiTurn(
                time = o.getLong("time"),
                session = o.optLong("session"),
                question = optCleanString(o, "q"),
                answer = optCleanString(o, "a"),
                photo = optCleanString(o, "photo").ifEmpty { null },
                captured = o.optBoolean("captured", false),
                error = optCleanString(o, "error").ifEmpty { null },
                source = optCleanString(o, "source").ifEmpty { AiTurn.SOURCE_GLASSES },
                personaId = optCleanString(o, "persona_id"),
                toolSummary = optCleanString(o, "tool_summary"),
                visualMemorySaved = o.optBoolean("visual_memory_saved", false),
            )
        }
    }.getOrDefault(emptyList())

    private fun optCleanString(obj: JSONObject, key: String): String =
        if (!obj.has(key) || obj.isNull(key)) "" else obj.optString(key, "")

    companion object {
        const val MAX = 400
    }
}
