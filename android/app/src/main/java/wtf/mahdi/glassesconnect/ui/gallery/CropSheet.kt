package wtf.mahdi.glassesconnect.ui.gallery

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import wtf.mahdi.glassesconnect.CropSpec
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.ui.components.ChipRow
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.SwitchRow
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.theme.Xiao

/** Glasses photo size (4:3); used for the preview when no media is given. */
private const val GLASSES_W = 4032
private const val GLASSES_H = 3024

/**
 * Picks a centre crop (zoom + aspect) with a live frame preview.
 * [model] / [width] x [height]: the media to preview; null shows an empty 4:3 frame.
 * [toggle]: title of an on/off switch (crop on sync); off applies null.
 */
@Composable
fun CropSheet(
    title: String,
    initial: CropSpec?,
    action: String,
    onApply: (CropSpec?) -> Unit,
    onDismiss: () -> Unit,
    model: Any? = null,
    width: Int = 0,
    height: Int = 0,
    note: String? = null,
    toggle: String? = null,
) {
    val c = Xiao.colors
    var on by remember { mutableStateOf(initial != null) }
    var spec by remember { mutableStateOf(initial ?: CropSpec(1.5f)) }
    val w = if (width > 0 && height > 0) width else GLASSES_W
    val h = if (width > 0 && height > 0) height else GLASSES_H
    val active = toggle == null || on
    XSheet(onDismiss, title) {
        if (toggle != null) ListGroup { row { SwitchRow(toggle, if (on) spec.label else "关闭", on) { on = it } } }
        CropPreview(model, w, h, spec.takeIf { active })
        Text("缩放倍率", style = MaterialTheme.typography.labelLarge, color = c.muted)
        ChipRow(CropSpec.zooms.map(CropSpec::zoomLabel), CropSpec.zooms.indexOf(spec.zoom)) { spec = spec.copy(zoom = CropSpec.zooms[it]) }
        Text("画幅比例", style = MaterialTheme.typography.labelLarge, color = c.muted)
        ChipRow(CropSpec.Aspect.entries.map { it.label }, spec.aspect.ordinal) { spec = spec.copy(aspect = CropSpec.Aspect.entries[it]) }
        val r = spec.rect(w, h)
        Text(if (spec.isNone) "请选择缩放倍率或画幅比例。" else "输出尺寸：${r[2]} × ${r[3]} px" + if (width <= 0) "（基于 ${w} × $h 照片）" else "",
            style = MaterialTheme.typography.bodySmall, color = c.muted)
        if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = c.warn)
        XButton(action, { onApply(if (active) spec.takeUnless { it.isNone } else null) }, Modifier.fillMaxWidth(), icon = R.drawable.ic_crop,
            enabled = !active || !spec.isNone, big = true)
    }
}

/** The media (or a blank frame) with the area outside the crop dimmed and the crop outlined. */
@Composable
private fun CropPreview(model: Any?, width: Int, height: Int, spec: CropSpec?) {
    val c = Xiao.colors
    Box(Modifier.fillMaxWidth().heightIn(max = 260.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.aspectRatio(width.toFloat() / height).clip(RoundedCornerShape(12.dp)).background(c.surface2)) {
            if (model != null) AsyncImage(model, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            if (spec != null && !spec.isNone) Canvas(Modifier.fillMaxSize()) {
                val r = spec.rect(width, height)
                val sx = size.width / width; val sy = size.height / height
                val left = r[0] * sx; val top = r[1] * sy; val cw = r[2] * sx; val ch = r[3] * sy
                val dim = Color.Black.copy(alpha = 0.55f)
                drawRect(dim, Offset.Zero, Size(size.width, top))
                drawRect(dim, Offset(0f, top + ch), Size(size.width, size.height - top - ch))
                drawRect(dim, Offset(0f, top), Size(left, ch))
                drawRect(dim, Offset(left + cw, top), Size(size.width - left - cw, ch))
                drawRect(Color.White, Offset(left, top), Size(cw, ch), style = Stroke(2.dp.toPx()))
            }
        }
    }
}
