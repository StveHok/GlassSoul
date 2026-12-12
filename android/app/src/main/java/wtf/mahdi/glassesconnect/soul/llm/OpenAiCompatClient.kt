package wtf.mahdi.glassesconnect.soul.llm

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.VisionFallbackMode
import java.io.IOException
import java.net.URI
import kotlin.math.ceil

/**
 * Single conversation message passed to [OpenAiCompatClient].
 */
data class ChatMessage(
    val role: String,
    val content: String? = null,
    val imageBytes: ByteArray? = null,
    val toolCalls: List<ToolCallSpec> = emptyList(),
    val toolCallId: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChatMessage) return false
        return role == other.role &&
            content == other.content &&
            imageBytes.contentEquals(other.imageBytes) &&
            toolCalls == other.toolCalls &&
            toolCallId == other.toolCallId
    }

    override fun hashCode(): Int {
        var result = role.hashCode()
        result = 31 * result + (content?.hashCode() ?: 0)
        result = 31 * result + (imageBytes?.contentHashCode() ?: 0)
        result = 31 * result + toolCalls.hashCode()
        result = 31 * result + (toolCallId?.hashCode() ?: 0)
        return result
    }
}

/**
 * Structured OpenAI function tool call emitted by an assistant turn.
 */
data class ToolCallSpec(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

/**
 * Result of executing one tool call.
 */
data class ToolResultPayload(
    val toolCallId: String,
    val name: String,
    val resultJson: String,
)

/**
 * Token accounting for an LLM or vision call.
 */
data class LlmUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val estimated: Boolean = false,
) {
    val totalTokens: Int
        get() = promptTokens + completionTokens

    operator fun plus(other: LlmUsage): LlmUsage = LlmUsage(
        promptTokens = promptTokens + other.promptTokens,
        completionTokens = completionTokens + other.completionTokens,
        estimated = estimated || other.estimated,
    )
}

/**
 * Unified output of a text or photo LLM turn.
 */
data class LlmTurnResult(
    val answer: String,
    val needPhoto: Boolean = false,
    val photoQuestion: String = "",
    val pendingConfirmationId: String = "",
    val toolTrace: List<String> = emptyList(),
    val usage: LlmUsage = LlmUsage(),
    val latencyMs: Long = 0L,
    val rawResponse: String = "",
)

/**
 * Non-streaming JSON completion result (for background memory extraction & nightly diary generation).
 */
data class JsonCompletionResult(
    val content: String,
    val usage: LlmUsage,
    val latencyMs: Long,
)

/**
 * Structured first-person visual memory caption extracted from a glasses photo.
 */
data class VisualCaption(
    val title: String,
    val summary: String,
    val objects: List<String> = emptyList(),
    val locationHint: String = "",
)

private val FENCED_CODE_RE = Regex("```[\\s\\S]*?```")
private val INLINE_CODE_RE = Regex("`([^`]+)`")
private val MD_LINK_RE = Regex("\\[([^\\]]+)\\]\\((?:[^)]+)\\)")
private val URL_RE = Regex("https?://\\S+")
private val HEADING_RE = Regex("(?m)^\\s*#{1,6}\\s*")
private val BULLET_RE = Regex("(?m)^\\s*[-*•]\\s+")
private val BOLD_ITALIC_RE = Regex("(\\*\\*|__|\\*|~~)")
private val MULTINEWLINE_RE = Regex("\\n+")
private val DUP_SENT_PUNCT_RE = Regex("[。！？!?]{2,}")
private val MULTISPACE_RE = Regex("[ \\t]+")
private val NEED_PHOTO_RE = Regex("^\\s*\\[NEED_PHOTO]\\s*(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "::1")

private const val NEED_PHOTO_PREFIX = "[need_photo]"

private const val OBJECTIVE_VISION_PROMPT =
    "你是客观的第一视角视觉描述器。" +
        "请用简洁清晰的中文客观描述照片中的主要物体、文字内容、场景位置和关键细节（不超过150字）。" +
        "不要寒暄，不要扮演角色，不要猜测看不清的内容。"

private const val VISUAL_MEMORY_CAPTION_SYSTEM_PROMPT =
    "你是严谨的第一视角视觉记忆提炼器。" +
        "请观察附带的眼镜拍摄图片并结合用户备注，严格只输出一个合法 JSON 对象，" +
        "不要 Markdown 代码块、不要多余说明文字：" +
        "{\"title\":\"不超过16字的简短标题\"," +
        "\"summary\":\"1到2句客观画面摘要，突出物品及摆放位置\"," +
        "\"objects\":[\"主要物体1\",\"主要物体2\"]," +
        "\"location_hint\":\"具体摆放或场景位置线索，如玄关鞋柜上、书桌左上角\"}"

private const val CONFIRMATION_TOOL_INSTRUCTION =
    "上述高危操作已进入待确认状态，尚未执行。" +
        "请立即用自然简洁的1到2句口语向用户复述操作计划，并提醒用户说“确认执行”或“取消”。" +
        "不要声称操作已完成，也不要再调用工具。"

/**
 * Strips Markdown formatting, code fences, URLs, and emoji clutter so replies sound natural on glasses speakers.
 */
fun cleanTextForVoice(text: String): String {
    if (text.isEmpty()) return ""
    var s = text.replace("\r\n", "\n").replace("\r", "\n")
    s = FENCED_CODE_RE.replace(s, " ")
    s = MD_LINK_RE.replace(s, "$1")
    s = URL_RE.replace(s, "")
    s = INLINE_CODE_RE.replace(s, "$1")
    s = HEADING_RE.replace(s, "")
    s = BULLET_RE.replace(s, "")
    s = BOLD_ITALIC_RE.replace(s, "")
    s = stripEmojiClutter(s)
    s = MULTINEWLINE_RE.replace(s, "。")
    s = DUP_SENT_PUNCT_RE.replace(s, "。")
    s = MULTISPACE_RE.replace(s, " ").trim()
    return s
}

private fun stripEmojiClutter(input: String): String {
    val sb = StringBuilder(input.length)
    var i = 0
    while (i < input.length) {
        val cp = Character.codePointAt(input, i)
        val charCount = Character.charCount(cp)
        val isEmoji = (cp in 0x1F300..0x1FAFF) ||
            (cp in 0x1F000..0x1F2FF) ||
            (cp in 0x2600..0x27BF) ||
            cp == 0xFE0F ||
            cp == 0xFE0E ||
            cp == 0x200D ||
            cp == 0x20E3
        if (!isEmoji) {
            sb.appendCodePoint(cp)
        }
        i += charCount
    }
    return sb.toString()
}

private fun safeOptString(obj: JSONObject, key: String): String {
    if (!obj.has(key) || obj.isNull(key)) return ""
    return obj.optString(key, "")
}

/**
 * Checks if the assistant output begins with the `[NEED_PHOTO]` protocol marker.
 */
fun parseNeedPhotoMarker(responseText: String, fallbackQuestion: String): Pair<Boolean, String> {
    val match = NEED_PHOTO_RE.matchEntire(responseText.trim()) ?: return false to ""
    val detail = match.groupValues[1].trim()
    val firstLine = detail.lineSequence().firstOrNull()?.trim().orEmpty()
    return true to firstLine.ifEmpty { fallbackQuestion }
}

/**
 * Parses a structured [VisualCaption] from raw (pre-voice-cleaning) vision model output.
 */
fun parseVisualMemoryCaption(rawText: String, userHint: String = ""): VisualCaption {
    var cleaned = rawText.trim()
    if (cleaned.startsWith("```")) {
        val lines = cleaned.lines().toMutableList()
        if (lines.isNotEmpty() && lines.first().trim().startsWith("```")) {
            lines.removeAt(0)
        }
        if (lines.isNotEmpty() && lines.last().trim() == "```") {
            lines.removeAt(lines.lastIndex)
        }
        cleaned = lines.joinToString("\n").trim()
    }

    val candidates = mutableListOf(cleaned)
    val firstBrace = cleaned.indexOf('{')
    val lastBrace = cleaned.lastIndexOf('}')
    if (firstBrace != -1 && lastBrace > firstBrace) {
        val extracted = cleaned.substring(firstBrace, lastBrace + 1)
        if (extracted != cleaned) candidates.add(extracted)
    }

    var parsed: JSONObject? = null
    for (cand in candidates) {
        if (cand.isBlank()) continue
        try {
            parsed = JSONObject(cand)
            break
        } catch (_: Exception) {
            // Try next candidate
        }
    }

    val hintClean = userHint.trim()
    if (parsed != null) {
        val rawTitle = safeOptString(parsed, "title").trim()
        val rawSummary = safeOptString(parsed, "summary").trim()
        val locationHint = safeOptString(parsed, "location_hint").trim()

        val objects = mutableListOf<String>()
        val rawObjects = parsed.opt("objects")
        when (rawObjects) {
            is JSONArray -> {
                for (i in 0 until rawObjects.length()) {
                    if (rawObjects.isNull(i)) continue
                    val item = rawObjects.optString(i, "").trim()
                    if (item.isNotEmpty() && item !in objects) objects.add(item)
                }
            }
            is String -> {
                rawObjects.replace('、', ',').replace('，', ',').split(',').forEach { part ->
                    val item = part.trim()
                    if (item.isNotEmpty() && item !in objects) objects.add(item)
                }
            }
        }

        val summary = rawSummary.ifEmpty { hintClean.ifEmpty { rawTitle.ifEmpty { "已记录当前眼前画面。" } } }
        val title = rawTitle.ifEmpty {
            hintClean.take(16).ifEmpty { summary.take(16) }.ifEmpty { "视觉记忆" }
        }
        return VisualCaption(
            title = title,
            summary = summary,
            objects = objects,
            locationHint = locationHint,
        )
    }

    val fallbackSummary = cleanTextForVoice(cleaned).ifEmpty { hintClean }.ifEmpty { "已记录当前眼前画面。" }
    val fallbackTitle = hintClean.take(16).ifEmpty { fallbackSummary.take(16) }.ifEmpty { "视觉记忆" }
    return VisualCaption(
        title = fallbackTitle,
        summary = fallbackSummary,
        objects = emptyList(),
        locationHint = "",
    )
}

/**
 * Heuristic token estimator used when an OpenAI-compatible provider omits `usage` in SSE streams.
 */
fun estimateTokenCount(text: String): Int {
    if (text.isBlank()) return 0
    var cjkCount = 0
    var otherCount = 0
    for (ch in text) {
        val code = ch.code
        if (code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0x3000..0x303F || code in 0xFF00..0xFFEF) {
            cjkCount++
        } else {
            otherCount++
        }
    }
    return (cjkCount + ceil(otherCount / 4.0).toInt()).coerceAtLeast(1)
}

/**
 * Streaming prefix filter that holds back initial characters while they could still form `[NEED_PHOTO]`,
 * ensuring zero false-start TTS audio when the model requests a glasses photo.
 */
internal class NeedPhotoStreamFilter(private val suppressNeedPhoto: Boolean) {
    private enum class State { INIT, MAYBE_MARKER, PLAIN, SUPPRESSED }

    private var state = if (suppressNeedPhoto) State.INIT else State.PLAIN
    private val buf = StringBuilder()

    val isSuppressed: Boolean
        get() = state == State.SUPPRESSED

    fun feed(delta: String): String {
        if (delta.isEmpty()) return ""
        if (state == State.SUPPRESSED) return ""
        if (state == State.PLAIN) return delta

        val out = StringBuilder()
        var i = 0
        while (i < delta.length) {
            val ch = delta[i++]
            when (state) {
                State.SUPPRESSED -> break
                State.PLAIN -> {
                    out.append(ch)
                    if (i < delta.length) out.append(delta, i, delta.length)
                    break
                }
                State.INIT -> {
                    if (buf.isEmpty() && ch.isWhitespace()) continue
                    buf.append(ch)
                    val lower = buf.toString().lowercase()
                    if (NEED_PHOTO_PREFIX.startsWith(lower)) {
                        if (lower.length >= NEED_PHOTO_PREFIX.length) {
                            buf.setLength(0)
                            state = State.SUPPRESSED
                            break
                        }
                        state = State.MAYBE_MARKER
                    } else {
                        out.append(buf)
                        buf.setLength(0)
                        state = State.PLAIN
                    }
                }
                State.MAYBE_MARKER -> {
                    buf.append(ch)
                    val lower = buf.toString().lowercase()
                    when {
                        lower == NEED_PHOTO_PREFIX -> {
                            buf.setLength(0)
                            state = State.SUPPRESSED
                            break
                        }
                        NEED_PHOTO_PREFIX.startsWith(lower) -> {
                            // Keep buffering
                        }
                        else -> {
                            out.append(buf)
                            buf.setLength(0)
                            state = State.PLAIN
                        }
                    }
                }
            }
        }
        return out.toString()
    }

    fun flush(): String {
        if ((state == State.INIT || state == State.MAYBE_MARKER) && buf.isNotEmpty()) {
            val pending = buf.toString()
            buf.setLength(0)
            if (pending.lowercase().startsWith(NEED_PHOTO_PREFIX)) {
                state = State.SUPPRESSED
                return ""
            }
            state = State.PLAIN
            return pending
        }
        return ""
    }
}

private data class EndpointConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
)

private data class CompletionRoundResult(
    val content: String,
    val toolCalls: List<ToolCallSpec>,
    val finishReason: String,
    val usage: LlmUsage,
    val emittedAny: Boolean,
)

/**
 * Pure-Kotlin OpenAI-compatible `/chat/completions` client with:
 * - SSE streaming + `stream_options.include_usage` (with automatic token estimation fallback),
 * - `reasoning_content` filtering (`deepseek-reasoner`),
 * - `[NEED_PHOTO]` stream prefix suppression,
 * - OpenAI Function Calling loop (max 4 rounds) + `pending_confirmation` short-circuiting,
 * - Dual-mode vision fallback (`DIRECT_PERSONA` and `DESCRIBE_THEN_PERSONA`),
 * - Structured JSON completion & visual memory caption extraction.
 */
class OpenAiCompatClient(
    private val client: OkHttpClient,
    private val maxToolRounds: Int = 4,
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Runs a streaming text turn with optional function-calling tool loop.
     */
    fun runTextTurnStream(
        settings: SoulSettings,
        systemPrompt: String,
        history: List<ChatMessage> = emptyList(),
        userText: String,
        allowNeedPhoto: Boolean = true,
        toolsJson: JSONArray? = null,
        toolExecutor: ((name: String, argsJson: String) -> String)? = null,
        onTextChunk: ((String) -> Unit)? = null,
    ): LlmTurnResult {
        val endpoint = EndpointConfig(
            baseUrl = settings.llmBaseUrl.trim(),
            apiKey = settings.llmApiKey.trim(),
            model = settings.llmModel.trim(),
        )
        return executeTurnLoop(
            endpoint = endpoint,
            systemPrompt = systemPrompt,
            history = history,
            userText = userText,
            imageBytes = null,
            allowNeedPhoto = allowNeedPhoto,
            toolsJson = toolsJson,
            toolExecutor = toolExecutor,
            onTextChunk = onTextChunk,
            emptyAnswerFallback = "这条回复没有可朗读的文字。",
        )
    }

    /**
     * Runs a streaming photo turn using either the native multimodal primary LLM or the configured vision fallback.
     */
    fun runPhotoTurnStream(
        settings: SoulSettings,
        systemPrompt: String,
        history: List<ChatMessage> = emptyList(),
        userText: String,
        photoQuestion: String = "",
        jpegBytes: ByteArray,
        toolsJson: JSONArray? = null,
        toolExecutor: ((name: String, argsJson: String) -> String)? = null,
        photoLog: ((String) -> Unit)? = null,
        onTextChunk: ((String) -> Unit)? = null,
    ): LlmTurnResult {
        require(jpegBytes.isNotEmpty()) { "jpegBytes must not be empty" }
        val photoPrompt = formatPhotoPrompt(userText, photoQuestion)

        if (settings.llmSupportsVision) {
            val endpoint = EndpointConfig(
                baseUrl = settings.llmBaseUrl.trim(),
                apiKey = settings.llmApiKey.trim(),
                model = settings.llmModel.trim(),
            )
            return executeTurnLoop(
                photoStage = "native", photoLog = photoLog,
                endpoint = endpoint,
                systemPrompt = systemPrompt,
                history = history,
                userText = photoPrompt,
                imageBytes = jpegBytes,
                allowNeedPhoto = false,
                toolsJson = toolsJson,
                toolExecutor = toolExecutor,
                onTextChunk = onTextChunk,
                emptyAnswerFallback = "我看到了这张照片，请再具体问我一下。",
            )
        }

        val visionEndpoint = EndpointConfig(
            baseUrl = settings.effectiveVisionBaseUrl,
            apiKey = settings.effectiveVisionApiKey,
            model = settings.effectiveVisionModel,
        )

        if (settings.visionFallbackMode == VisionFallbackMode.DESCRIBE_THEN_PERSONA) {
            val focus = photoQuestion.ifBlank { userText }.ifBlank { "描述眼前画面" }.trim()
            val descPrompt = "请客观详细描述与该问题相关的画面信息：$focus"
            val descResult = executeTurnLoop(
                photoStage = "describe", photoLog = photoLog,
                endpoint = visionEndpoint,
                systemPrompt = OBJECTIVE_VISION_PROMPT,
                history = emptyList(),
                userText = descPrompt,
                imageBytes = jpegBytes,
                allowNeedPhoto = false,
                toolsJson = null,
                toolExecutor = null,
                onTextChunk = null,
                emptyAnswerFallback = "照片内容不够清晰。",
            )

            val visualDescription = descResult.answer.ifBlank { "照片内容不够清晰。" }
            val userQuestion = userText.ifBlank { photoQuestion }.ifBlank { "看看这是什么" }.trim()
            val augmentedPrompt =
                "用户刚刚通过眼镜拍了一张照片并问：$userQuestion\n" +
                    "[眼前画面客观描述]\n$visualDescription\n" +
                    "请结合以上画面内容，用你当前的人格和简洁自然口语直接回答用户" +
                    "（不要提及“根据描述”或暴露背后有视觉转述）。"

            val primaryEndpoint = EndpointConfig(
                baseUrl = settings.llmBaseUrl.trim(),
                apiKey = settings.llmApiKey.trim(),
                model = settings.llmModel.trim(),
            )
            val personaResult = executeTurnLoop(
                photoStage = "retell", photoLog = photoLog,
                endpoint = primaryEndpoint,
                systemPrompt = systemPrompt,
                history = history,
                userText = augmentedPrompt,
                imageBytes = null,
                allowNeedPhoto = false,
                toolsJson = toolsJson,
                toolExecutor = toolExecutor,
                onTextChunk = onTextChunk,
                emptyAnswerFallback = "我看到了这张照片，请再具体问我一下。",
            )
            return personaResult.copy(
                usage = descResult.usage + personaResult.usage,
                latencyMs = descResult.latencyMs + personaResult.latencyMs,
            )
        }

        // DIRECT_PERSONA: 1-call streaming directly to vision fallback endpoint with persona prompt
        return executeTurnLoop(
            photoStage = "direct", photoLog = photoLog,
            endpoint = visionEndpoint,
            systemPrompt = systemPrompt,
            history = history,
            userText = photoPrompt,
            imageBytes = jpegBytes,
            allowNeedPhoto = false,
            toolsJson = toolsJson,
            toolExecutor = toolExecutor,
            onTextChunk = onTextChunk,
            emptyAnswerFallback = "我看到了这张照片，请再具体问我一下。",
        )
    }

    /**
     * Runs a non-streaming completion for structured background tasks (memory extraction, nightly diary).
     * Returns raw assistant content untouched by voice cleaning.
     */
    fun runJsonCompletion(
        settings: SoulSettings,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double = 0.2,
    ): JsonCompletionResult {
        val t0 = System.nanoTime()
        val endpoint = EndpointConfig(
            baseUrl = settings.llmBaseUrl.trim(),
            apiKey = settings.llmApiKey.trim(),
            model = settings.llmModel.trim(),
        )
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPrompt))

        val round = callChatCompletions(
            endpoint = endpoint,
            messages = messages,
            toolsJson = null,
            stream = false,
            temperature = temperature,
            allowNeedPhoto = false,
            onTextChunk = null,
        )
        val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return JsonCompletionResult(
            content = round.content.trim(),
            usage = round.usage,
            latencyMs = latencyMs,
        )
    }

    /**
     * Extracts structured `{title, summary, objects, locationHint}` from a glasses photo.
     * Parses the pre-voice-cleaning `rawResponse` so JSON punctuation/keys are never stripped.
     */
    fun extractVisualMemoryCaption(
        settings: SoulSettings,
        jpegBytes: ByteArray,
        userHint: String = "",
    ): VisualCaption {
        require(jpegBytes.isNotEmpty()) { "jpegBytes must not be empty" }
        val visionEndpoint = EndpointConfig(
            baseUrl = settings.effectiveVisionBaseUrl,
            apiKey = settings.effectiveVisionApiKey,
            model = settings.effectiveVisionModel,
        )
        val hint = userHint.trim()
        val prompt = if (hint.isNotEmpty()) {
            "请提取这张照片的结构化视觉记忆 JSON。用户备注：$hint"
        } else {
            "请提取这张照片的结构化视觉记忆 JSON。"
        }
        val turn = executeTurnLoop(
            endpoint = visionEndpoint,
            systemPrompt = VISUAL_MEMORY_CAPTION_SYSTEM_PROMPT,
            history = emptyList(),
            userText = prompt,
            imageBytes = jpegBytes,
            allowNeedPhoto = false,
            toolsJson = null,
            toolExecutor = null,
            onTextChunk = null,
            emptyAnswerFallback = "",
        )
        val rawCaption = turn.rawResponse.ifBlank { turn.answer }
        return parseVisualMemoryCaption(rawCaption, userHint = hint)
    }

    private fun executeTurnLoop(
        endpoint: EndpointConfig,
        systemPrompt: String,
        history: List<ChatMessage>,
        userText: String,
        imageBytes: ByteArray?,
        allowNeedPhoto: Boolean,
        toolsJson: JSONArray?,
        toolExecutor: ((name: String, argsJson: String) -> String)?,
        onTextChunk: ((String) -> Unit)?,
        emptyAnswerFallback: String,
        photoStage: String = "",
        photoLog: ((String) -> Unit)? = null,
    ): LlmTurnResult {
        val t0 = System.nanoTime()
        val hasImage = imageBytes != null && imageBytes.isNotEmpty()
        val effectiveAllowNeedPhoto = allowNeedPhoto && !hasImage

        val messages = JSONArray()
        if (systemPrompt.isNotBlank()) {
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        }
        for (msg in history) {
            messages.put(serializeChatMessage(msg))
        }
        messages.put(
            JSONObject()
                .put("role", "user")
                .put("content", buildUserContentJson(userText, imageBytes)),
        )
        photoLog?.invoke("Photo route=$photoStage prepareMs=" + (System.nanoTime() - t0) / 1_000_000L)
        var attempt = 0
        fun timedRequest(roundTools: JSONArray?, needPhoto: Boolean): CompletionRoundResult {
            val start = System.nanoTime()
            val index = ++attempt
            var first = -1L
            fun elapsed() = (System.nanoTime() - start) / 1_000_000L
            val callback: ((String) -> Unit)? = if (photoLog == null) onTextChunk else { delta ->
                if (first < 0 && delta.isNotBlank()) {
                    first = elapsed()
                    photoLog("Photo route=$photoStage request=$index firstTextMs=$first")
                }
                onTextChunk?.invoke(delta)
            }
            var status = "ok"
            try {
                return callChatCompletions(endpoint, messages, roundTools, true, null, needPhoto, callback)
            } catch (e: Exception) {
                status = e.javaClass.simpleName
                throw e
            } finally {
                photoLog?.invoke("Photo route=$photoStage request=$index totalMs=${elapsed()} status=$status")
            }
        }

        val activeTools = if (toolsJson != null && toolsJson.length() > 0 && toolExecutor != null) {
            toolsJson
        } else {
            null
        }

        val toolTrace = mutableListOf<String>()
        var pendingConfirmationId = ""
        var totalUsage = LlmUsage()
        var finalRawContent = ""
        val roundsLimit = maxToolRounds.coerceAtLeast(1)

        for (roundIdx in 0..roundsLimit) {
            val roundTools = if (roundIdx < roundsLimit) activeTools else null
            val round = timedRequest(roundTools, effectiveAllowNeedPhoto && roundIdx == 0)
            totalUsage += round.usage

            if (round.toolCalls.isEmpty() || toolExecutor == null || roundTools == null) {
                finalRawContent = round.content
                break
            }

            // Append assistant message with tool_calls
            val assistantMsg = JSONObject().put("role", "assistant")
            assistantMsg.put("content", if (round.content.isNotEmpty()) round.content else JSONObject.NULL)
            val tcArray = JSONArray()
            for (tc in round.toolCalls) {
                tcArray.put(
                    JSONObject()
                        .put("id", tc.id)
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", tc.name)
                                .put("arguments", tc.argumentsJson),
                        ),
                )
            }
            assistantMsg.put("tool_calls", tcArray)
            messages.put(assistantMsg)

            var triggeredPending = false
            var pendingSummary = ""

            for (tc in round.toolCalls) {
                if (triggeredPending) {
                    val skipped = JSONObject()
                        .put("status", "skipped")
                        .put("reason", "awaiting_user_confirmation")
                    messages.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", tc.id)
                            .put("content", skipped.toString()),
                    )
                    continue
                }

                val rawResult = try {
                    toolExecutor.invoke(tc.name, tc.argumentsJson)
                } catch (e: Exception) {
                    JSONObject()
                        .put("status", "error")
                        .put("error", e.message ?: e.javaClass.simpleName)
                        .toString()
                }

                val parsedObj = tryParseJsonObject(rawResult)
                val status = parsedObj?.let { safeOptString(it, "status") }.orEmpty()
                toolTrace.add(if (status.isNotEmpty()) "${tc.name}:$status" else tc.name)

                val toolContentToSend = if (status == "pending_confirmation" && parsedObj != null) {
                    triggeredPending = true
                    pendingConfirmationId = safeOptString(parsedObj, "confirmation_id")
                        .ifBlank { safeOptString(parsedObj, "action_id") }
                    pendingSummary = safeOptString(parsedObj, "summary")
                    // Embed confirmation phrasing hint inside role="tool" payload rather than appending
                    // a mid-conversation role="system" message (strict backends reject mid-chat system msgs).
                    val enriched = JSONObject(parsedObj.toString())
                    enriched.put("gateway_instruction", CONFIRMATION_TOOL_INSTRUCTION)
                    enriched.toString()
                } else {
                    rawResult
                }

                messages.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", tc.id)
                        .put("content", toolContentToSend),
                )
            }

            if (triggeredPending) {
                var confirmEmitted = false
                try {
                    val confirmRound = timedRequest(null, false)
                    totalUsage += confirmRound.usage
                    confirmEmitted = confirmRound.emittedAny
                    finalRawContent = confirmRound.content.trim()
                } catch (_: Exception) {
                    finalRawContent = ""
                }

                if (finalRawContent.isEmpty()) {
                    finalRawContent = buildConfirmationFallback(pendingSummary)
                    if (onTextChunk != null && !confirmEmitted) {
                        onTextChunk.invoke(finalRawContent)
                    }
                }
                break
            }
        }

        val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        val rawTrimmed = finalRawContent.trim()

        if (effectiveAllowNeedPhoto && pendingConfirmationId.isEmpty()) {
            val (needPhoto, photoQ) = parseNeedPhotoMarker(rawTrimmed, userText)
            if (needPhoto) {
                return LlmTurnResult(
                    answer = "",
                    needPhoto = true,
                    photoQuestion = photoQ,
                    pendingConfirmationId = "",
                    toolTrace = toolTrace,
                    usage = totalUsage,
                    latencyMs = latencyMs,
                    rawResponse = rawTrimmed,
                )
            }
        }

        val spokenAnswer = cleanTextForVoice(rawTrimmed).ifEmpty { emptyAnswerFallback }
        return LlmTurnResult(
            answer = spokenAnswer,
            needPhoto = false,
            photoQuestion = "",
            pendingConfirmationId = pendingConfirmationId,
            toolTrace = toolTrace,
            usage = totalUsage,
            latencyMs = latencyMs,
            rawResponse = rawTrimmed,
        )
    }

    private fun callChatCompletions(
        endpoint: EndpointConfig,
        messages: JSONArray,
        toolsJson: JSONArray?,
        stream: Boolean,
        temperature: Double?,
        allowNeedPhoto: Boolean,
        onTextChunk: ((String) -> Unit)?,
    ): CompletionRoundResult {
        val url = resolveCompletionsUrl(endpoint.baseUrl)
        val apiKey = SoulSettings.requestApiKey(endpoint.apiKey)
        val model = endpoint.model

        if (model.isEmpty()) {
            throw IllegalStateException("LLM model is not configured")
        }
        if (apiKey.isEmpty() && !isLoopbackEndpoint(url)) {
            throw IllegalStateException("LLM API key is not configured for $url")
        }

        val includeUsage = stream
        return try {
            executeChatRequest(
                url = url,
                apiKey = apiKey,
                model = model,
                messages = messages,
                toolsJson = toolsJson,
                stream = stream,
                includeStreamUsage = includeUsage,
                temperature = temperature,
                allowNeedPhoto = allowNeedPhoto,
                onTextChunk = onTextChunk,
            )
        } catch (e: StreamOptionsRejectedException) {
            // Gracefully retry without stream_options if a strict third-party backend rejects it
            executeChatRequest(
                url = url,
                apiKey = apiKey,
                model = model,
                messages = messages,
                toolsJson = toolsJson,
                stream = stream,
                includeStreamUsage = false,
                temperature = temperature,
                allowNeedPhoto = allowNeedPhoto,
                onTextChunk = onTextChunk,
            )
        }
    }

    private class StreamOptionsRejectedException(message: String) : IOException(message)

    private fun executeChatRequest(
        url: String,
        apiKey: String,
        model: String,
        messages: JSONArray,
        toolsJson: JSONArray?,
        stream: Boolean,
        includeStreamUsage: Boolean,
        temperature: Double?,
        allowNeedPhoto: Boolean,
        onTextChunk: ((String) -> Unit)?,
    ): CompletionRoundResult {
        val payload = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", stream)
        if (stream && includeStreamUsage) {
            payload.put("stream_options", JSONObject().put("include_usage", true))
        }
        if (temperature != null) {
            payload.put("temperature", temperature)
        }
        if (toolsJson != null && toolsJson.length() > 0) {
            payload.put("tools", toolsJson)
            payload.put("tool_choice", "auto")
        }

        val payloadStr = payload.toString()
        val reqBuilder = Request.Builder()
            .url(url)
            .post(payloadStr.toRequestBody(jsonMediaType))
            .header("Content-Type", "application/json")
            .header("Accept", if (stream) "text/event-stream, application/json" else "application/json")
        if (apiKey.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        val contentBuilder = StringBuilder()
        var reasoningChars = 0
        val toolCallsByIdx = sortedMapOf<Int, MutableToolCall>()
        var finishReason = ""
        var promptTokens = 0
        var completionTokens = 0
        var hasReportedUsage = false
        var emittedAny = false

        val filter = if (onTextChunk != null) NeedPhotoStreamFilter(allowNeedPhoto) else null

        fun emitDelta(delta: String) {
            if (delta.isEmpty() || onTextChunk == null) return
            if (filter != null) {
                val unlocked = filter.feed(delta)
                if (unlocked.isNotEmpty()) {
                    emittedAny = true
                    onTextChunk.invoke(unlocked)
                }
            } else {
                emittedAny = true
                onTextChunk.invoke(delta)
            }
        }

        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    throw IOException(
                        "OpenAI-compatible authentication failed (HTTP ${resp.code}); verify API key and model '$model'.",
                    )
                }
                if (resp.code == 429) {
                    throw IOException("OpenAI-compatible rate/quota limit reached (HTTP 429) for model '$model'.")
                }
                if (!resp.isSuccessful) {
                    val rawErr = resp.body?.string().orEmpty()
                    val safeErr = scrubSecret(rawErr.take(240).trim(), apiKey)
                    if (resp.code == 400 && includeStreamUsage && rawErr.contains("stream_options", ignoreCase = true)) {
                        throw StreamOptionsRejectedException(safeErr)
                    }
                    throw IOException(
                        "OpenAI-compatible HTTP ${resp.code} ($model): ${safeErr.ifEmpty { "unknown error" }}",
                    )
                }

                val contentType = resp.header("Content-Type")
                    .orEmpty()
                    .substringBefore(';')
                    .trim()
                    .lowercase()

                if (contentType == "text/html") {
                    throw IOException("模型接口返回了网页，请检查 Base URL 是否指向 API 地址。")
                }
                if (!stream || contentType == "application/json") {
                    val bodyStr = resp.body?.string().orEmpty()
                    if (bodyStr.isBlank()) throw emptyResponse()
                    val data = JSONObject(bodyStr)
                    if (!data.isNull("error")) throw IOException("模型服务返回错误，请检查模型名称、密钥和额度。")
                    data.optJSONObject("usage")?.let { u ->
                        promptTokens = u.optInt("prompt_tokens", 0)
                        completionTokens = u.optInt("completion_tokens", 0)
                        if (promptTokens > 0 || completionTokens > 0) hasReportedUsage = true
                    }
                    val choices = data.optJSONArray("choices")
                    if (choices != null && choices.length() > 0) {
                        val c0 = choices.optJSONObject(0)
                        if (c0 != null) {
                            finishReason = optNonNullString(c0, "finish_reason")
                            val msg = c0.optJSONObject("message")
                            if (msg != null) {
                                val rText = optNonNullString(msg, "reasoning_content")
                                    .ifEmpty { optNonNullString(msg, "reasoning") }
                                reasoningChars += rText.length
                                val cText = optNonNullString(msg, "content")
                                if (cText.isNotEmpty()) {
                                    contentBuilder.append(cText)
                                    emitDelta(cText)
                                }
                                val rawTcs = msg.optJSONArray("tool_calls")
                                if (rawTcs != null) {
                                    for (idx in 0 until rawTcs.length()) {
                                        val tc = rawTcs.optJSONObject(idx) ?: continue
                                        val fn = tc.optJSONObject("function") ?: JSONObject()
                                        toolCallsByIdx[idx] = MutableToolCall(
                                            id = optNonNullString(tc, "id").ifEmpty { "call_$idx" },
                                            name = StringBuilder(optNonNullString(fn, "name")),
                                            arguments = StringBuilder(optNonNullString(fn, "arguments")),
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val source = resp.body?.source() ?: throw IOException("Empty SSE response body")
                    while (true) {
                        val rawLine = source.readUtf8Line() ?: break
                        val line = rawLine.trim()
                        if (line.isEmpty() || line.startsWith(":")) continue

                        val dataStr = when {
                            line.startsWith("data:") -> line.substring(5).trim()
                            line.startsWith("{") -> line
                            else -> continue
                        }
                        if (dataStr.isEmpty()) continue
                        if (dataStr == "[DONE]") break

                        val chunkObj = tryParseJsonObject(dataStr) ?: continue
                        if (!chunkObj.isNull("error")) throw IOException("模型服务返回错误，请检查模型名称、密钥和额度。")
                        chunkObj.optJSONObject("usage")?.let { u ->
                            val pt = u.optInt("prompt_tokens", 0)
                            val ct = u.optInt("completion_tokens", 0)
                            if (pt > 0 || ct > 0) {
                                promptTokens = pt
                                completionTokens = ct
                                hasReportedUsage = true
                            }
                        }

                        val choices = chunkObj.optJSONArray("choices")
                        if (choices == null || choices.length() == 0) continue
                        val c0 = choices.optJSONObject(0) ?: continue
                        val fr = optNonNullString(c0, "finish_reason")
                        if (fr.isNotEmpty()) finishReason = fr

                        val delta = c0.optJSONObject("delta") ?: c0.optJSONObject("message") ?: continue

                        // Filter deepseek-reasoner thinking tokens — never speak or expose to user
                        val rDelta = optNonNullString(delta, "reasoning_content")
                            .ifEmpty { optNonNullString(delta, "reasoning") }
                        if (rDelta.isNotEmpty()) {
                            reasoningChars += rDelta.length
                        }

                        val cDelta = optNonNullString(delta, "content")
                        if (cDelta.isNotEmpty()) {
                            contentBuilder.append(cDelta)
                            emitDelta(cDelta)
                        }

                        val tcDeltas = delta.optJSONArray("tool_calls")
                        if (tcDeltas != null) {
                            for (fallbackIdx in 0 until tcDeltas.length()) {
                                val tc = tcDeltas.optJSONObject(fallbackIdx) ?: continue
                                val idx = if (tc.has("index") && !tc.isNull("index")) {
                                    tc.optInt("index", fallbackIdx)
                                } else {
                                    fallbackIdx
                                }
                                val entry = toolCallsByIdx.getOrPut(idx) { MutableToolCall() }
                                val tcId = optNonNullString(tc, "id")
                                if (tcId.isNotEmpty()) entry.id = tcId
                                tc.optJSONObject("function")?.let { fn ->
                                    val fnName = optNonNullString(fn, "name")
                                    if (fnName.isNotEmpty()) entry.name.append(fnName)
                                    val fnArgs = optNonNullString(fn, "arguments")
                                    if (fnArgs.isNotEmpty()) entry.arguments.append(fnArgs)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: StreamOptionsRejectedException) {
            throw e
        } catch (e: IOException) {
            val safe = scrubSecret(e.message.orEmpty(), apiKey)
            if (safe != e.message) throw IOException(safe)
            throw e
        }

        if (filter != null && onTextChunk != null) {
            val tail = filter.flush()
            if (tail.isNotEmpty()) {
                emittedAny = true
                onTextChunk.invoke(tail)
            }
        }

        val orderedToolCalls = toolCallsByIdx.entries.mapNotNull { (idx, entry) ->
            val name = entry.name.toString().trim()
            if (name.isEmpty()) {
                null
            } else {
                ToolCallSpec(
                    id = entry.id.ifEmpty { "call_$idx" },
                    name = name,
                    argumentsJson = entry.arguments.toString(),
                )
            }
        }

        val content = contentBuilder.toString()
        if (content.isBlank() && orderedToolCalls.isEmpty()) {
            when {
                finishReason == "content_filter" -> throw IOException("模型服务过滤了本次回复，请调整问题。")
                reasoningChars > 0 || finishReason == "length" -> throw IOException("模型未生成最终回答，请检查输出长度限制或更换模型。")
                else -> throw emptyResponse()
            }
        }
        val usage = if (hasReportedUsage) {
            LlmUsage(promptTokens = promptTokens, completionTokens = completionTokens, estimated = false)
        } else {
            val estPrompt = estimateMessagesPromptTokens(messages)
            val toolText = orderedToolCalls.joinToString(" ") { "${it.name} ${it.argumentsJson}" }
            val estCompletion = estimateTokenCount(content + toolText) + ceil(reasoningChars / 3.0).toInt()
            LlmUsage(promptTokens = estPrompt, completionTokens = estCompletion, estimated = true)
        }

        return CompletionRoundResult(
            content = content,
            toolCalls = orderedToolCalls,
            finishReason = finishReason,
            usage = usage,
            emittedAny = emittedAny,
        )
    }

    private fun emptyResponse() = IOException("模型接口返回空内容，请检查 Base URL 是否需要 /v1，以及模型名称是否正确。")

    private class MutableToolCall(
        var id: String = "",
        val name: StringBuilder = StringBuilder(),
        val arguments: StringBuilder = StringBuilder(),
    )

    private fun serializeChatMessage(msg: ChatMessage): JSONObject {
        val obj = JSONObject().put("role", msg.role)
        if (msg.imageBytes != null && msg.imageBytes.isNotEmpty()) {
            obj.put("content", buildUserContentJson(msg.content.orEmpty(), msg.imageBytes))
        } else if (msg.content != null) {
            obj.put("content", msg.content)
        } else {
            obj.put("content", JSONObject.NULL)
        }
        if (msg.toolCallId != null) {
            obj.put("tool_call_id", msg.toolCallId)
        }
        if (msg.toolCalls.isNotEmpty()) {
            val arr = JSONArray()
            for (tc in msg.toolCalls) {
                arr.put(
                    JSONObject()
                        .put("id", tc.id)
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", tc.name)
                                .put("arguments", tc.argumentsJson),
                        ),
                )
            }
            obj.put("tool_calls", arr)
        }
        return obj
    }

    private fun buildUserContentJson(text: String, imageBytes: ByteArray?): Any {
        if (imageBytes == null || imageBytes.isEmpty()) return text
        val mime = detectImageMime(imageBytes)
        val b64 = ByteString.of(*imageBytes).base64()
        return JSONArray()
            .put(JSONObject().put("type", "text").put("text", text))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:$mime;base64,$b64")),
            )
    }

    private fun estimateMessagesPromptTokens(messages: JSONArray): Int {
        var total = 0
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val content = msg.opt("content")
            when (content) {
                is String -> total += estimateTokenCount(content)
                is JSONArray -> {
                    for (j in 0 until content.length()) {
                        val part = content.optJSONObject(j) ?: continue
                        when (part.optString("type")) {
                            "text" -> total += estimateTokenCount(part.optString("text", ""))
                            "image_url" -> total += 256 // Typical low-res image token footprint
                        }
                    }
                }
            }
        }
        return total.coerceAtLeast(1)
    }

    private fun formatPhotoPrompt(transcript: String, photoQuestion: String): String {
        val t = transcript.trim()
        val q = photoQuestion.trim()
        return when {
            t.isNotEmpty() && q.isNotEmpty() && t != q ->
                "请观察附带的眼镜拍摄照片并回答。\n用户原话：$t\n查看重点：$q"
            else -> {
                val question = q.ifEmpty { t }.ifEmpty { "请描述眼前看到的画面。" }
                "请观察附带的眼镜拍摄照片并回答：$question"
            }
        }
    }

    private fun buildConfirmationFallback(summary: String): String {
        val clean = summary.trim()
        return if (clean.isNotEmpty()) {
            "这个操作需要你确认一下：$clean。如果没问题请说确认执行，不需要请说取消。"
        } else {
            "这个操作需要你确认一下。如果没问题请说确认执行，不需要请说取消。"
        }
    }

    companion object {
        internal fun resolveCompletionsUrl(baseUrl: String): String {
            val raw = SoulSettings.chatBaseUrl(baseUrl).trimEnd('/')
            if (raw.isEmpty()) {
                throw IllegalStateException("OpenAI-compatible base URL is not configured")
            }
            if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
                throw IllegalArgumentException("Invalid OpenAI-compatible base URL: must start with http:// or https://")
            }
            return if (raw.endsWith("/chat/completions")) raw else "$raw/chat/completions"
        }

        private fun isLoopbackEndpoint(url: String): Boolean = try {
            val host = URI(url).host?.trim()?.lowercase().orEmpty()
            host in LOCAL_HOSTS
        } catch (_: Exception) {
            false
        }

        private fun detectImageMime(bytes: ByteArray): String {
            if (bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
            ) {
                return "image/png"
            }
            if (bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            ) {
                return "image/webp"
            }
            if (bytes.size >= 6 &&
                bytes[0] == 'G'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte()
            ) {
                return "image/gif"
            }
            return "image/jpeg"
        }

        private fun optNonNullString(obj: JSONObject, key: String): String {
            if (!obj.has(key) || obj.isNull(key)) return ""
            return obj.optString(key, "")
        }

        private fun tryParseJsonObject(raw: String): JSONObject? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            return try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                null
            }
        }

        private fun scrubSecret(text: String, secret: String): String {
            if (text.isEmpty() || secret.isEmpty()) return text
            return text.replace(secret, "***")
        }
    }
}
