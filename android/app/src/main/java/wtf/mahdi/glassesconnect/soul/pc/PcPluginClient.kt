package wtf.mahdi.glassesconnect.soul.pc

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * Decoded QR pairing payload emitted by PC GlassSoul (`{"app":"glasssoul","v":1,"url":...,"token":...,"name":...}`).
 */
data class PairingPayload(
    val url: String,
    val token: String,
    val name: String,
    val version: Int = 1,
)

/**
 * Capability snapshot returned by `GET /v1/plugin/capabilities`.
 */
data class PcCapabilities(
    val ok: Boolean,
    val pluginVersion: String,
    val deviceName: String,
    val pcAgentEnabled: Boolean,
    val pcAgentAllowPublic: Boolean,
    val pcToolsAvailable: Boolean,
    val unavailableReason: String,
    val allowedRoots: List<String>,
    val toolSchemasJson: List<JSONObject>,
)

/**
 * Completed/failed/timed-out background PC job notification returned by `GET /v1/plugin/events/pending`.
 */
data class PcJobEvent(
    val jobId: String,
    val title: String,
    val status: String,
    val summary: String,
    val finishedAt: String,
)

/**
 * High-risk PC tool action awaiting spoken or tapped user confirmation on the phone.
 */
data class PendingPcConfirmation(
    val actionId: String,
    val toolName: String,
    val summaryZh: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs >= expiresAtMs
}

private val VOICE_PUNCT_RE = Regex("[\\s，。！？、,.!?；;：:“”\"'‘’（）()【】\\[\\]《》<>~～…—\\-]+")

private val CONFIRM_EXACT = setOf(
    "确认", "确认执行", "确定", "确定执行", "执行", "执行吧", "执行一下",
    "好的执行", "好执行", "好吧执行", "好的确认", "好的确认执行",
    "同意", "同意执行", "批准", "批准执行", "可以执行", "开始执行", "动手吧", "干吧",
    "confirm", "confirmed", "yes", "approve", "approved", "proceed", "execute",
)

private val CANCEL_EXACT = setOf(
    "取消", "取消吧", "取消执行", "取消操作", "算了", "算了吧",
    "不要了", "不要", "不要执行", "别删", "别删了", "别动", "别动了",
    "别执行", "不用了", "不用执行", "拒绝", "拒绝执行", "不行", "停止", "先别",
    "cancel", "cancelled", "canceled", "no", "reject", "abort", "stop",
)

private val NEGATION_HINTS = listOf("不确认", "不确定", "不要", "别执行", "别删", "别动", "取消", "算了", "拒绝", "不行")

private val SAFE_ACTION_ID_RE = Regex("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$")

/**
 * Parses a scanned GlassSoul PC pairing QR JSON payload (`{"app":"glasssoul","v":1,"url":...,"token":...,"name":...}`).
 * Returns `null` if malformed, wrong app, missing token, or non-http(s) URL.
 */
fun parsePairingQr(raw: String): PairingPayload? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("{")) return null
    val obj = try {
        JSONObject(trimmed)
    } catch (_: Exception) {
        return null
    }
    val app = optNonNullString(obj, "app").trim()
    if (!app.equals("glasssoul", ignoreCase = true)) return null

    val version = obj.optInt("v", 0)
    if (version < 1) return null

    val rawUrl = optNonNullString(obj, "url").trim().trimEnd('/')
    val parsedUri = parseHttpUri(rawUrl) ?: return null
    val host = parsedUri.host?.trim().orEmpty()
    if (host.isEmpty()) return null

    val token = optNonNullString(obj, "token").trim()
    if (token.isEmpty()) return null

    val name = optNonNullString(obj, "name").trim().ifEmpty { host }
    return PairingPayload(
        url = rawUrl,
        token = token,
        name = name,
        version = version,
    )
}

/**
 * Returns true if the spoken reply explicitly confirms a pending high-risk PC action.
 */
fun isConfirmReply(text: String): Boolean {
    val compact = VOICE_PUNCT_RE.replace(text.trim(), "").lowercase(Locale.US)
    if (compact.isEmpty() || compact.length > 24) return false
    if (NEGATION_HINTS.any { compact.contains(it) }) return false
    if (compact in CONFIRM_EXACT) return true
    if (compact.startsWith("确认执行") || compact.startsWith("同意执行") || compact.startsWith("批准执行")) {
        return true
    }
    return false
}

/**
 * Returns true if the spoken reply explicitly cancels or rejects a pending high-risk PC action.
 */
fun isCancelReply(text: String): Boolean {
    val compact = VOICE_PUNCT_RE.replace(text.trim(), "").lowercase(Locale.US)
    if (compact.isEmpty() || compact.length > 24) return false
    if (compact in CANCEL_EXACT) return true
    if (compact.startsWith("取消") || compact.startsWith("算了") || compact.startsWith("别删") || compact.startsWith("不要执行")) {
        return true
    }
    return false
}

/**
 * Thread-safe TTL store tracking pending high-risk PC confirmations per conversation session.
 */
class PendingPcConfirmationStore(
    private val defaultTtlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val bySession = LinkedHashMap<String, PendingPcConfirmation>()

    fun put(
        sessionId: String,
        actionId: String,
        toolName: String,
        summaryZh: String,
        ttlMs: Long = defaultTtlMs,
    ): PendingPcConfirmation {
        val sid = sessionId.trim().ifEmpty { DEFAULT_SESSION_ID }
        val now = clockMs()
        val effectiveTtl = ttlMs.coerceAtLeast(1_000L)
        val entry = PendingPcConfirmation(
            actionId = actionId.trim(),
            toolName = toolName.trim(),
            summaryZh = summaryZh.trim(),
            createdAtMs = now,
            expiresAtMs = now + effectiveTtl,
        )
        synchronized(lock) {
            pruneExpiredLocked(now)
            bySession[sid] = entry
        }
        return entry
    }

    fun getActive(sessionId: String = DEFAULT_SESSION_ID): PendingPcConfirmation? {
        val sid = sessionId.trim().ifEmpty { DEFAULT_SESSION_ID }
        val now = clockMs()
        synchronized(lock) {
            val existing = bySession[sid] ?: return null
            if (existing.isExpired(now)) {
                bySession.remove(sid)
                return null
            }
            return existing
        }
    }

    fun listActive(): List<PendingPcConfirmation> {
        val now = clockMs()
        synchronized(lock) {
            pruneExpiredLocked(now)
            return bySession.values.toList()
        }
    }

    fun clear(sessionId: String = DEFAULT_SESSION_ID): PendingPcConfirmation? {
        val sid = sessionId.trim().ifEmpty { DEFAULT_SESSION_ID }
        synchronized(lock) {
            return bySession.remove(sid)
        }
    }

    fun clearByActionId(actionId: String): Boolean {
        val target = actionId.trim()
        if (target.isEmpty()) return false
        synchronized(lock) {
            val iter = bySession.entries.iterator()
            var removed = false
            while (iter.hasNext()) {
                if (iter.next().value.actionId == target) {
                    iter.remove()
                    removed = true
                }
            }
            return removed
        }
    }

    fun clearAll() {
        synchronized(lock) { bySession.clear() }
    }

    private fun pruneExpiredLocked(now: Long) {
        val iter = bySession.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.isExpired(now)) iter.remove()
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 120_000L
        const val DEFAULT_SESSION_ID = "default"
    }
}

internal fun optNonNullString(obj: JSONObject, key: String): String =
    if (!obj.has(key) || obj.isNull(key)) "" else obj.optString(key, "")

internal fun parseHttpUri(rawUrl: String): URI? {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
        return null
    }
    return try {
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        val host = uri.host?.trim().orEmpty()
        if ((scheme == "http" || scheme == "https") && host.isNotEmpty()) uri else null
    } catch (_: Exception) {
        null
    }
}

internal fun normalizePcBaseUrl(baseUrl: String): String {
    val cleaned = baseUrl.trim().trimEnd('/')
    if (parseHttpUri(cleaned) == null) {
        throw IllegalArgumentException("Invalid PC plugin URL: must be a valid http:// or https:// URL")
    }
    return cleaned
}

internal fun scrubToken(text: String, token: String): String {
    if (text.isEmpty() || token.isEmpty()) return text
    return text.replace(token, "***")
}

private fun urlEncodePathSegment(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

/**
 * HTTP client for the optional GlassSoul PC plugin (`/v1/plugin/` endpoints).
 * Uses Bearer token authentication and guarantees tokens are never logged or leaked in errors.
 */
class PcPluginClient(
    private val client: OkHttpClient,
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Fetches PC plugin status, allowed roots, and OpenAI function schemas (`GET /v1/plugin/capabilities`).
     */
    fun fetchCapabilities(baseUrl: String, token: String): PcCapabilities {
        val cleanBase = normalizePcBaseUrl(baseUrl)
        val cleanToken = requireToken(token)
        val req = Request.Builder()
            .url("$cleanBase/v1/plugin/capabilities")
            .get()
            .header("Authorization", "Bearer $cleanToken")
            .header("Accept", "application/json")
            .build()

        val root = executeJsonExpect2xx(req, cleanToken, "capabilities")
        val allowedRoots = parseStringArray(root.optJSONArray("allowed_roots"))
        val toolsArray = root.optJSONArray("tools")
        val toolSchemas = mutableListOf<JSONObject>()
        if (toolsArray != null) {
            for (i in 0 until toolsArray.length()) {
                val obj = toolsArray.optJSONObject(i) ?: continue
                toolSchemas.add(obj)
            }
        }
        return PcCapabilities(
            ok = root.optBoolean("ok", false),
            pluginVersion = optNonNullString(root, "plugin_version").ifBlank { "1.0" },
            deviceName = optNonNullString(root, "device_name"),
            pcAgentEnabled = root.optBoolean("pc_agent_enabled", false),
            pcAgentAllowPublic = root.optBoolean("pc_agent_allow_public", false),
            pcToolsAvailable = root.optBoolean("pc_tools_available", false),
            unavailableReason = optNonNullString(root, "unavailable_reason"),
            allowedRoots = allowedRoots,
            toolSchemasJson = toolSchemas,
        )
    }

    /**
     * Invokes a PC tool remotely (`POST /v1/plugin/tools/execute`).
     * Structured 403 policy denials (e.g. `public_edge_locked`) are returned as JSON so the assistant
     * can explain the reason cleanly; HTTP 401 auth errors throw [IOException].
     */
    fun executeTool(
        baseUrl: String,
        token: String,
        toolName: String,
        argsJson: String,
        sessionId: String = PendingPcConfirmationStore.DEFAULT_SESSION_ID,
    ): JSONObject {
        val cleanBase = normalizePcBaseUrl(baseUrl)
        val cleanToken = requireToken(token)
        val cleanTool = toolName.trim()
        require(cleanTool.isNotEmpty()) { "toolName must not be blank" }

        val argsObj = parseArgsObject(argsJson)
        val body = JSONObject()
            .put("tool_name", cleanTool)
            .put("arguments", argsObj)
            .put("session_id", sessionId.trim().ifEmpty { PendingPcConfirmationStore.DEFAULT_SESSION_ID })

        val req = Request.Builder()
            .url("$cleanBase/v1/plugin/tools/execute")
            .post(body.toString().toRequestBody(jsonMediaType))
            .header("Authorization", "Bearer $cleanToken")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .build()

        return executeStructuredPluginCall(req, cleanToken, "tools/execute($cleanTool)")
    }

    /**
     * Approves a pending high-risk PC action (`POST /v1/plugin/confirmations/{actionId}/approve`).
     */
    fun approveConfirmation(
        baseUrl: String,
        token: String,
        actionId: String,
    ): JSONObject {
        val cleanBase = normalizePcBaseUrl(baseUrl)
        val cleanToken = requireToken(token)
        val safeId = validateActionId(actionId)
        val req = Request.Builder()
            .url("$cleanBase/v1/plugin/confirmations/${urlEncodePathSegment(safeId)}/approve")
            .post("{}".toRequestBody(jsonMediaType))
            .header("Authorization", "Bearer $cleanToken")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .build()

        return executeStructuredPluginCall(req, cleanToken, "confirmations/approve")
    }

    /**
     * Rejects a pending high-risk PC action (`POST /v1/plugin/confirmations/{actionId}/reject`).
     */
    fun rejectConfirmation(
        baseUrl: String,
        token: String,
        actionId: String,
        reason: String = "rejected_by_voice",
    ): JSONObject {
        val cleanBase = normalizePcBaseUrl(baseUrl)
        val cleanToken = requireToken(token)
        val safeId = validateActionId(actionId)
        val body = JSONObject().put("reason", reason.trim().ifEmpty { "rejected_by_voice" })
        val req = Request.Builder()
            .url("$cleanBase/v1/plugin/confirmations/${urlEncodePathSegment(safeId)}/reject")
            .post(body.toString().toRequestBody(jsonMediaType))
            .header("Authorization", "Bearer $cleanToken")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .build()

        return executeStructuredPluginCall(req, cleanToken, "confirmations/reject")
    }

    /**
     * Atomically pops completed/failed/timed-out background PC job events (`GET /v1/plugin/events/pending`).
     */
    fun pollPendingJobEvents(baseUrl: String, token: String): List<PcJobEvent> {
        val cleanBase = normalizePcBaseUrl(baseUrl)
        val cleanToken = requireToken(token)
        val req = Request.Builder()
            .url("$cleanBase/v1/plugin/events/pending")
            .get()
            .header("Authorization", "Bearer $cleanToken")
            .header("Accept", "application/json")
            .build()

        val root = executeJsonExpect2xx(req, cleanToken, "events/pending")
        val eventsArr = root.optJSONArray("events") ?: return emptyList()
        return buildList(eventsArr.length()) {
            for (i in 0 until eventsArr.length()) {
                val item = eventsArr.optJSONObject(i) ?: continue
                add(
                    PcJobEvent(
                        jobId = optNonNullString(item, "job_id"),
                        title = optNonNullString(item, "title"),
                        status = optNonNullString(item, "status"),
                        summary = optNonNullString(item, "summary"),
                        finishedAt = optNonNullString(item, "finished_at"),
                    ),
                )
            }
        }
    }

    private fun executeJsonExpect2xx(req: Request, token: String, opName: String): JSONObject {
        try {
            client.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.code == 401) {
                    throw IOException("PC 插件鉴权失败 (HTTP 401)，请检查配对 Token。")
                }
                if (resp.code == 429) {
                    throw IOException("PC 插件请求过于频繁 (HTTP 429)，请稍后再试。")
                }
                if (!resp.isSuccessful) {
                    val snippet = scrubToken(rawBody.take(240).trim(), token)
                    throw IOException(
                        "PC 插件 $opName 失败 (HTTP ${resp.code}): ${snippet.ifEmpty { "unknown error" }}",
                    )
                }
                return try {
                    JSONObject(rawBody)
                } catch (e: Exception) {
                    throw IOException("PC 插件 $opName 返回了非 JSON 数据", e)
                }
            }
        } catch (e: IOException) {
            val safe = scrubToken(e.message.orEmpty(), token)
            if (safe != e.message) throw IOException(safe)
            throw e
        }
    }

    private fun executeStructuredPluginCall(req: Request, token: String, opName: String): JSONObject {
        try {
            client.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.code == 401) {
                    throw IOException("PC 插件鉴权失败 (HTTP 401)，请重新扫码配对。")
                }
                if (resp.code == 429) {
                    throw IOException("PC 插件请求过于频繁 (HTTP 429)，请稍后再试。")
                }
                val parsed = tryParseJsonObject(rawBody)
                if (resp.isSuccessful) {
                    return parsed ?: throw IOException("PC 插件 $opName 返回了非 JSON 数据")
                }
                // Structured policy/lifecycle responses (403 blocked, 404 not found, 409 expired/already resolved)
                if (resp.code in setOf(403, 404, 409) && parsed != null) {
                    if (!parsed.has("ok")) parsed.put("ok", false)
                    return parsed
                }
                val snippet = scrubToken(rawBody.take(240).trim(), token)
                throw IOException(
                    "PC 插件 $opName 失败 (HTTP ${resp.code}): ${snippet.ifEmpty { "unknown error" }}",
                )
            }
        } catch (e: IOException) {
            val safe = scrubToken(e.message.orEmpty(), token)
            if (safe != e.message) throw IOException(safe)
            throw e
        }
    }

    private fun requireToken(token: String): String {
        val cleaned = token.trim()
        require(cleaned.isNotEmpty()) { "PC plugin Bearer token is not configured" }
        return cleaned
    }

    private fun validateActionId(actionId: String): String {
        val cleaned = actionId.trim()
        require(cleaned.isNotEmpty() && SAFE_ACTION_ID_RE.matches(cleaned) && !cleaned.contains("..")) {
            "Invalid PC confirmation actionId: '$actionId'"
        }
        return cleaned
    }

    private fun parseArgsObject(argsJson: String): JSONObject {
        val trimmed = argsJson.trim()
        if (trimmed.isEmpty()) return JSONObject()
        return try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            JSONObject().put("_raw_arguments", trimmed)
        }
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

    private fun parseStringArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                if (arr.isNull(i)) continue
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) add(s)
            }
        }
    }
}
