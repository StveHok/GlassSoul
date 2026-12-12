package wtf.mahdi.glassesconnect.soul.pc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.soul.memory.SyncChangesBundle
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Observable UI snapshot of PC bidirectional incremental sync state.
 */
data class SyncStatus(
    val syncing: Boolean = false,
    val lastSyncMs: Long = 0L,
    val lastError: String = "",
    val lastUploadedCount: Int = 0,
    val lastDownloadedCount: Int = 0,
    val lastPhotosSynced: Int = 0,
)

/**
 * Result of a single [SyncEngine.syncOnce] round-trip.
 */
data class SyncOutcome(
    val ok: Boolean,
    val serverTimeMs: Long = 0L,
    val uploadedCount: Int = 0,
    val downloadedCount: Int = 0,
    val photosSynced: Int = 0,
    val error: String = "",
)

/**
 * Bidirectional incremental sync client against PC `POST /v1/sync/delta` and `/v1/sync/visuals/{id}/photo`.
 *
 * Syncs all 8 unified entity classes (`personas`, `memories`, `visual_memories`, `diary_entries`,
 * `todos`, `notes`, `reminders`, `markdown_files`) using LWW + delete tombstones + Markdown
 * `## 自动沉淀` deduplicated union merge, plus on-demand bidirectional JPEG visual photo sync.
 */
class SyncEngine(
    private val client: OkHttpClient,
    private val repository: SoulMemoryRepository,
    private val deviceId: String,
    private val log: ((String) -> Unit)? = null,
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val jpegMediaType = "image/jpeg".toMediaType()
    private val syncInProgress = AtomicBoolean(false)

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /**
     * Executes one atomic incremental sync cycle (non-overlapping via [AtomicBoolean] guard).
     */
    fun syncOnce(
        baseUrl: String,
        token: String,
        sinceMs: Long = 0L,
    ): SyncOutcome {
        if (!syncInProgress.compareAndSet(false, true)) {
            return SyncOutcome(ok = false, error = "同步正在进行中")
        }

        val cleanToken = token.trim()
        _status.value = _status.value.copy(syncing = true, lastError = "")

        try {
            val cleanBase = normalizePcBaseUrl(baseUrl)
            if (cleanToken.isEmpty()) {
                throw IllegalArgumentException("PC 插件 Token 未配置")
            }

            // 1. Collect local delta since `sinceMs`
            val safeSinceMs = sinceMs.coerceAtLeast(0L)
            val outgoing = repository.collectSyncChangesSince(safeSinceMs)
            val uploadedCount = countBundleItems(outgoing)

            val payload = JSONObject()
                .put("since_ms", safeSinceMs)
                .put("device_id", deviceId.trim().ifEmpty { "android-glasssoul" })
                .put("changes", outgoing.toSyncJson())

            // 2. Exchange deltas with PC `/v1/sync/delta`
            val deltaReq = Request.Builder()
                .url("$cleanBase/v1/sync/delta")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .header("Authorization", "Bearer $cleanToken")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .build()

            val responseRoot = executeDeltaRequest(deltaReq, cleanToken)
            val serverTimeMs = responseRoot.optLong("server_time_ms", 0L).let {
                if (it > 0L) it else System.currentTimeMillis()
            }

            // 3. Apply incoming PC changes (LWW + tombstones + Markdown `## 自动沉淀` union merge)
            val incomingChangesJson = responseRoot.optJSONObject("changes") ?: JSONObject()
            val incomingBundle = SyncChangesBundle.fromSyncJson(incomingChangesJson)
            val applyResult = repository.applySyncChanges(incomingBundle)
            val downloadedCount = applyResult.totalApplied

            // 4. Bidirectional visual memory JPEG photo sync
            val serverMissingPhotoIds = parseValidVisualIds(responseRoot.optJSONArray("missing_visual_photos"))
            var photosSynced = 0

            // 4a. Upload local photos requested by PC
            val uploadedIds = HashSet<String>()
            for (visualId in serverMissingPhotoIds) {
                val bytes = repository.getVisualPhotoBytes(visualId)
                if (bytes != null && bytes.isNotEmpty()) {
                    if (uploadVisualPhoto(cleanBase, cleanToken, visualId, bytes)) {
                        photosSynced++
                        uploadedIds.add(visualId)
                    }
                }
            }

            // 4b. Download server visual photos missing locally
            val downloadCandidates = LinkedHashSet<String>()
            for (vis in incomingBundle.visualMemories) {
                if (vis.deleted) continue
                val safeId = runCatching { SoulModelUtils.validateVisualId(vis.id) }.getOrNull() ?: continue
                if (repository.getVisualPhotoBytes(safeId) == null) {
                    downloadCandidates.add(safeId)
                }
            }
            for (missingId in repository.listMissingVisualPhotoIds()) {
                val safeId = runCatching { SoulModelUtils.validateVisualId(missingId) }.getOrNull() ?: continue
                downloadCandidates.add(safeId)
            }
            // Don't attempt to download photos the server just reported it doesn't have
            downloadCandidates.removeAll(serverMissingPhotoIds.toSet())
            downloadCandidates.removeAll(uploadedIds)

            if (responseRoot.optBoolean("photos_allowed",true)) for (visualId in downloadCandidates) {
                val downloaded = downloadVisualPhoto(cleanBase, cleanToken, visualId)
                if (downloaded != null && downloaded.isNotEmpty()) {
                    repository.saveVisualPhotoBytes(visualId, downloaded)
                    photosSynced++
                }
            }

            _status.value = SyncStatus(
                syncing = false,
                lastSyncMs = serverTimeMs,
                lastError = "",
                lastUploadedCount = uploadedCount,
                lastDownloadedCount = downloadedCount,
                lastPhotosSynced = photosSynced,
            )
            return SyncOutcome(
                ok = true,
                serverTimeMs = serverTimeMs,
                uploadedCount = uploadedCount,
                downloadedCount = downloadedCount,
                photosSynced = photosSynced,
                error = "",
            )
        } catch (e: Exception) {
            val safeError = scrubToken(e.message ?: e.javaClass.simpleName, cleanToken)
            log?.invoke("SyncEngine: syncOnce failed: $safeError")
            _status.value = _status.value.copy(
                syncing = false,
                lastError = safeError,
            )
            return SyncOutcome(
                ok = false,
                serverTimeMs = _status.value.lastSyncMs,
                error = safeError,
            )
        } finally {
            syncInProgress.set(false)
        }
    }

    private fun executeDeltaRequest(req: Request, token: String): JSONObject {
        client.newCall(req).execute().use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (resp.code == 401) {
                throw IOException("同步鉴权失败 (HTTP 401)，请检查配对 Token。")
            }
            if (resp.code == 429) {
                throw IOException("同步请求过于频繁 (HTTP 429)，请稍后重试。")
            }
            if (!resp.isSuccessful) {
                val snippet = scrubToken(rawBody.take(240).trim(), token)
                throw IOException("同步失败 (HTTP ${resp.code}): ${snippet.ifEmpty { "unknown error" }}")
            }
            val root = try {
                JSONObject(rawBody)
            } catch (e: Exception) {
                throw IOException("PC 同步端点返回了非 JSON 数据", e)
            }
            if (root.has("ok") && !root.optBoolean("ok", true)) {
                val detail = scrubToken(
                    optNonNullString(root, "detail").ifBlank { optNonNullString(root, "message") },
                    token,
                )
                throw IOException("PC 同步拒绝: ${detail.ifEmpty { "unknown error" }}")
            }
            return root
        }
    }

    private fun uploadVisualPhoto(
        cleanBase: String,
        token: String,
        visualId: String,
        jpegBytes: ByteArray,
    ): Boolean {
        return try {
            val encodedId = URLEncoder.encode(visualId, "UTF-8").replace("+", "%20")
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "image",
                    "$visualId.jpg",
                    jpegBytes.toRequestBody(jpegMediaType),
                )
                .build()
            val req = Request.Builder()
                .url("$cleanBase/v1/sync/visuals/$encodedId/photo")
                .post(body)
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    log?.invoke("SyncEngine: upload visual '$visualId' returned HTTP ${resp.code}")
                }
                resp.isSuccessful
            }
        } catch (e: Exception) {
            val safe = scrubToken(e.message.orEmpty(), token)
            log?.invoke("SyncEngine: upload visual '$visualId' failed: $safe")
            false
        }
    }

    private fun downloadVisualPhoto(
        cleanBase: String,
        token: String,
        visualId: String,
    ): ByteArray? {
        return try {
            val encodedId = URLEncoder.encode(visualId, "UTF-8").replace("+", "%20")
            val req = Request.Builder()
                .url("$cleanBase/v1/sync/visuals/$encodedId/photo")
                .get()
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    log?.invoke("SyncEngine: download visual '$visualId' returned HTTP ${resp.code}")
                    return null
                }
                val ct = resp.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                if (ct.startsWith("text/") || ct == "application/json") {
                    log?.invoke("SyncEngine: download visual '$visualId' returned non-image content-type '$ct'")
                    return null
                }
                val bytes = resp.body?.bytes()
                if (bytes == null || bytes.isEmpty()) null else bytes
            }
        } catch (e: Exception) {
            val safe = scrubToken(e.message.orEmpty(), token)
            log?.invoke("SyncEngine: download visual '$visualId' failed: $safe")
            null
        }
    }

    private fun countBundleItems(bundle: SyncChangesBundle): Int =
        bundle.personas.size +
            bundle.memories.size +
            bundle.visualMemories.size +
            bundle.diaryEntries.size +
            bundle.todos.size +
            bundle.flashNotes.size +
            bundle.reminders.size +
            bundle.markdownDocs.size

    private fun parseValidVisualIds(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val result = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            if (arr.isNull(i)) continue
            val raw = arr.optString(i, "").trim()
            if (raw.isEmpty()) continue
            runCatching { SoulModelUtils.validateVisualId(raw) }.getOrNull()?.let { result.add(it) }
        }
        return result.toList()
    }
}
