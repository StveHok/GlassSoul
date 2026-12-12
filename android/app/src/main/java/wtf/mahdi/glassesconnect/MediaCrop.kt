package wtf.mahdi.glassesconnect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.media3.common.MediaItem
import androidx.media3.effect.Crop
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * Centre crop: [zoom] narrows the field of view (1.5 = 1/1.5 of the width and height), then the frame is cut to [aspect].
 * The glasses camera has no FOV setting (MediaSetting has no such field on O95), so this is done on the phone.
 * The result keeps the source pixels (no upscale), so a crop has fewer pixels than the original.
 */
data class CropSpec(val zoom: Float = 1f, val aspect: Aspect = Aspect.Original) {
    enum class Aspect(val label: String, val ratio: Float?) {
        Original("原比例", null), Wide("16:9", 16f / 9f), Photo("3:2", 1.5f), Square("1:1", 1f)
    }

    val isNone: Boolean get() = zoom <= 1f && aspect == Aspect.Original
    val label: String get() = listOfNotNull(zoomLabel(zoom).takeIf { zoom > 1f }, aspect.ratio?.let { aspect.label }).joinToString(" · ")
    /** Part of the saved file name, e.g. "crop1.5x-16x9". */
    val suffix: String get() = "crop" + zoomLabel(zoom) + (aspect.ratio?.let { "-" + aspect.label.replace(':', 'x') } ?: "")

    /**
     * Centred crop of a [width] x [height] frame: (left, top, cropWidth, cropHeight). Sizes are even (video encoders need it).
     * A portrait frame gets the portrait form of [aspect] (16:9 becomes 9:16).
     */
    fun rect(width: Int, height: Int): IntArray {
        require(width > 0 && height > 0) { "画面尺寸无效" }
        var w = width.toFloat(); var h = height.toFloat()
        aspect.ratio?.let { r ->
            val ratio = if (height > width) 1f / r else r
            if (w / h > ratio) w = h * ratio else h = w / ratio
        }
        val z = zoom.coerceAtLeast(1f)
        val cw = even(w / z, width); val ch = even(h / z, height)
        return intArrayOf((width - cw) / 2, (height - ch) / 2, cw, ch)
    }

    fun encode(): String = "$zoom|${aspect.name}"

    companion object {
        val zooms = listOf(1f, 1.25f, 1.5f, 2f)
        fun zoomLabel(z: Float) = (if (z % 1f == 0f) z.toInt().toString() else z.toString()) + "x"
        fun decode(text: String?): CropSpec? = text?.split('|')?.takeIf { it.size == 2 }?.let { (z, a) ->
            val zoom = z.toFloatOrNull() ?: return null
            val aspect = Aspect.entries.firstOrNull { it.name == a } ?: return null
            CropSpec(zoom, aspect).takeUnless { it.isNone }
        }
        private fun even(v: Float, max: Int) = (v.roundToInt() / 2 * 2).coerceIn(2, max - max % 2)
    }
}

/** Saves a cropped copy of a gallery photo or video next to it. The original is never changed. */
class MediaCropper(private val context: Context, private val gallery: GallerySaver) {

    /** Crops [uri] and saves "<name>_<suffix>.jpg|.mp4". Returns the new gallery uri. [progress] is 0..100 (video only). */
    suspend fun crop(uri: Uri, name: String, takenAt: Long?, isVideo: Boolean, spec: CropSpec, progress: (Int) -> Unit = {}): Uri {
        require(!spec.isNone) { "未选择裁剪参数" }
        val base = name.substringBeforeLast('.')
        return if (isVideo) cropVideo(uri, "${base}_${spec.suffix}.mp4", takenAt, spec, progress)
        else cropPhoto(uri, "${base}_${spec.suffix}.jpg", takenAt, spec)
    }

    private suspend fun cropPhoto(uri: Uri, outName: String, takenAt: Long?, spec: CropSpec): Uri = withContext(Dispatchers.IO) {
        val full = decode(uri)
        val (x, y, w, h) = spec.rect(full.width, full.height).toList()
        val cropped = Bitmap.createBitmap(full, x, y, w, h)
        val tmp = File(context.cacheDir, "crop_$outName")
        try {
            tmp.outputStream().use { cropped.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            tmp.inputStream().use { gallery.save(outName, takenAt, it) }
        } finally {
            tmp.delete(); cropped.recycle(); if (cropped !== full) full.recycle()
        }
    }

    /** ImageDecoder (API 28+) reads HEIC and applies EXIF rotation; BitmapFactory before that. */
    private fun decode(uri: Uri): Bitmap = if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: error("无法解码图片")
    }

    /**
     * Media3 Transformer with a [Crop] effect (NDC coordinates, -1..1). The video is re-encoded; audio is kept.
     * Transformer must run on a Looper thread, so it is started on the main thread.
     */
    private suspend fun cropVideo(uri: Uri, outName: String, takenAt: Long?, spec: CropSpec, progress: (Int) -> Unit): Uri {
        val (width, height) = withContext(Dispatchers.IO) { videoSize(uri) }
        val r = spec.rect(width, height)
        val x = r[2].toFloat() / width; val y = r[3].toFloat() / height
        val tmp = File(context.cacheDir, "crop_$outName").apply { delete() }
        try {
            withContext(Dispatchers.Main) {
                val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
                    .setEffects(Effects(emptyList(), listOf(Crop(-x, x, -y, y)))).build()
                // Listener callbacks run on this (main) thread after start() returns, so poll is set before they fire.
                lateinit var poll: Job
                suspendCancellableCoroutine { cont ->
                    val transformer = Transformer.Builder(context).addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            poll.cancel(); if (cont.isActive) cont.resume(Unit)
                        }
                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            poll.cancel(); if (cont.isActive) cont.resumeWithException(exportException)
                        }
                    }).build()
                    transformer.start(item, tmp.absolutePath)
                    val holder = ProgressHolder()
                    poll = launch {
                        while (true) {
                            if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) progress(holder.progress)
                            delay(500)
                        }
                    }
                    cont.invokeOnCancellation { poll.cancel(); transformer.cancel() }
                }
            }
            return withContext(Dispatchers.IO) { tmp.inputStream().use { gallery.save(outName, takenAt, it) } }
        } finally {
            tmp.delete()
        }
    }

    /** Display size (rotation applied), because the crop effect works on the rotated frame. */
    private fun videoSize(uri: Uri): Pair<Int, Int> = MediaMetadataRetriever().run {
        try {
            setDataSource(context, uri)
            val w = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: error("无法获取视频尺寸")
            val h = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: error("无法获取视频尺寸")
            val rotation = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rotation % 180 != 0) h to w else w to h
        } finally { release() }
    }
}
