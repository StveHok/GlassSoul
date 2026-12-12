package wtf.mahdi.glassesconnect.soul.companion

import okio.FileSystem
import okio.Path.Companion.toPath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun freshId() = UUID.randomUUID().toString()
internal fun JSONArray?.objects() = List(this?.length() ?: 0) { this!!.getJSONObject(it) }
internal fun JSONArray?.strings() = List(this?.length() ?: 0) { this!!.getString(it) }

/** Independent phone-only documents. No path from here to the PC delta exporter. */
internal class PrivateBook(val root: File) {
    private val revisions = MutableStateFlow(0L)
    val revision = revisions.asStateFlow()
    init { root.mkdirs() }
    private fun file(key: String): File {
        require(key.matches(Regex("[a-zA-Z0-9_-]+")))
        return File(root, "$key.json")
    }

    @Synchronized fun get(key: String): JSONObject {
        val f = file(key)
        return if (f.exists()) JSONObject(f.readText()) else JSONObject()
    }
    @Synchronized fun update(key: String, change: (JSONObject) -> Unit) {
        val obj = get(key)
        change(obj)
        val f = file(key)
        val next = File(root,"$key.part")
        try {
            next.writeText(obj.toString())
            FileSystem.SYSTEM.atomicMove(next.absolutePath.toPath(), f.absolutePath.toPath())
        } finally { next.delete() }
        revisions.value++
    }
    @Synchronized fun remove(key: String) {
        file(key).delete()
        revisions.value++
    }
    fun keys(prefix: String) = root.listFiles().orEmpty().filter { it.name.startsWith(prefix) && it.extension=="json" }.map { it.nameWithoutExtension }
}
