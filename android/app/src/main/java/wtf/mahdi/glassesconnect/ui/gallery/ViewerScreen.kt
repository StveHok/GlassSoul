package wtf.mahdi.glassesconnect.ui.gallery

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll

import android.content.Intent
import android.view.ViewGroup
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import wtf.mahdi.glassesconnect.CropSpec
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.ui.CollectMessages
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.Route
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.LocalSnack
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XIcon
import wtf.mahdi.glassesconnect.ui.components.XLink
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.components.XTextField
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Full-screen black viewer over the combined gallery list; swipe between items. */
@Composable
fun ViewerScreen(startKey: String) {
    val controller = LocalController.current
    val context = LocalContext.current
    val vm = viewModel { ViewerViewModel(controller, PhoneGallery.get(context), context.applicationContext) }
    CollectMessages(vm)
    val items by vm.items.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    val snack = LocalSnack.current
    LightStatusBarIcons()

    val start = remember { items.indexOfFirst { it.key == startKey }.coerceAtLeast(0) }
    val pager = rememberPagerState(start) { items.size }
    var asking by rememberSaveable { mutableStateOf(false) }
    var cropping by rememberSaveable { mutableStateOf(false) }
    var zoomed by remember { mutableStateOf(false) }
    val crop by vm.crop.collectAsStateWithLifecycle()
    val item = items.getOrNull(pager.currentPage)
    LaunchedEffect(pager.currentPage) { zoomed = false }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 56.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(R.drawable.ic_close, "关闭", nav::back, tint = Color.White)
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                if (item != null) {
                    Text(SimpleDateFormat("M月d日 E HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(item.takenAt)),
                        color = Color.White, style = MaterialTheme.typography.titleSmall)
                    Text(meta(item), color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall)
                }
            }
            IconBtn(R.drawable.ic_info, "详情", { item?.let { snack(details(it)) } }, tint = Color.White)
        }
        if (items.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text("暂无可显示的内容", color = Color.White.copy(alpha = 0.7f))
        } else HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth(), key = { items[it].key }, userScrollEnabled = !zoomed) { page ->
            val active = page == pager.currentPage
            Page(items[page], active = active) { if (active) zoomed = it }
        }
        if (crop.busy) Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
            Text(crop.status, color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
            val phone = item as? GalleryItem.Phone
            ViewerAction("分享", R.drawable.ic_share, enabled = phone != null) {
                phone?.let {
                    val send = Intent(Intent.ACTION_SEND).setType(if (it.isVideo) "video/*" else "image/*")
                        .putExtra(Intent.EXTRA_STREAM, it.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send, null))
                }
            }
            ViewerAction("问 AI", R.drawable.ic_auto_awesome, enabled = phone != null && !phone.isVideo, tint = Color(0xFF8FE3EE)) {
                vm.resetAnswer(); asking = true
            }
            ViewerAction("裁剪", R.drawable.ic_crop, enabled = phone != null && !crop.busy) { cropping = true }
            ViewerAction("打开", R.drawable.ic_photo_library, enabled = phone != null) {
                phone?.let {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(it.uri, if (it.isVideo) "video/*" else "image/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }.onFailure { snack("没有可打开此文件的应用") }
                }
            }
        }
    }
    val phone = item as? GalleryItem.Phone
    if (asking && phone != null) AskSheet(vm, phone, onOpenSettings = { asking = false; nav.go(Route.AiSettings) }) { asking = false }
    if (cropping && phone != null) CropSheet(
        "裁剪${if (phone.isVideo) "视频" else "照片"}", initial = CropSpec(1.5f), action = "保存裁剪副本",
        onApply = { spec -> spec?.let { vm.crop(phone, it) }; cropping = false }, onDismiss = { cropping = false },
        model = phone.uri, width = phone.width, height = phone.height,
        note = if (phone.isVideo) "视频将重新编码，耗时约与视频时长相当。" else null,
    )
}

@Composable
private fun Page(item: GalleryItem, active: Boolean, onZoom: (Boolean) -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (item) {
            is GalleryItem.Phone -> when {
                item.isVideo && active -> VideoPlayer(item)
                item.isVideo -> AsyncImage(item.uri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                else -> ZoomableImage(item.uri, item.key, onZoom)
            }
            is GalleryItem.Glasses -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (item.thumb != null) AsyncImage(File(item.thumb), null, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
                Text("文件仍在眼镜中，当前仅为缩略预览；\n点击“同步”可将完整原文件复制到手机。",
                    color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
        }
    }
}

/**
 * Pinch to zoom (1..6x, around the fingers), drag to pan while zoomed, double-tap to zoom in at the tap or reset.
 * At 1x one-finger drags are not consumed, so the pager still swipes; the viewer turns the pager off while zoomed.
 */
@Composable
private fun ZoomableImage(model: Any, key: String, onZoom: (Boolean) -> Unit) {
    var scale by remember(key) { mutableFloatStateOf(1f) }
    var offset by remember(key) { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val zoomed = scale > 1.01f
    LaunchedEffect(zoomed) { onZoom(zoomed) }
    fun clamp(o: Offset, s: Float): Offset {
        val mx = size.width * (s - 1) / 2; val my = size.height * (s - 1) / 2
        return Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
    }
    /** Keeps the content point under [focus] (screen px) fixed while the scale goes to [s]. */
    fun zoomTo(s: Float, focus: Offset, pan: Offset = Offset.Zero) {
        if (!s.isFinite() || !focus.isSpecified || !pan.isSpecified || size == IntSize.Zero) return
        val target = s.coerceIn(1f, 6f)
        val f = focus - Offset(size.width / 2f, size.height / 2f)
        offset = clamp((offset - f) * (target / scale) + f + pan, target)
        scale = target
        if (scale <= 1.01f) { scale = 1f; offset = Offset.Zero }
    }
    Box(
        Modifier.fillMaxSize().clipToBounds().onSizeChanged { size = it }
            .pointerInput(key) {
                detectTapGestures(onDoubleTap = { tap -> if (scale > 1.01f) zoomTo(1f, tap) else zoomTo(2.5f, tap) })
            }
            .pointerInput(key) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        // The lift event has no pressed pointer: its centroid is Unspecified (NaN) and would turn the offset into NaN.
                        val centroid = event.calculateCentroid(useCurrent = true)
                        if (fingers >= 1 && centroid.isSpecified && (fingers >= 2 || scale > 1.01f)) {
                            zoomTo(scale * event.calculateZoom(), centroid, event.calculatePan())
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
    ) {
        AsyncImage(model, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    }
}

@Composable
private fun VideoPlayer(item: GalleryItem.Phone) {
    val context = LocalContext.current
    val player = remember(item.uri) {
        ExoPlayer.Builder(context).build().apply { setMediaItem(MediaItem.fromUri(item.uri)); prepare(); playWhenReady = true }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(
        factory = { ctx -> PlayerView(ctx).apply { layoutParams = ViewGroup.LayoutParams(-1, -1); this.player = player; setShowNextButton(false); setShowPreviousButton(false) } },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.ViewerAction(label: String, icon: Int, enabled: Boolean, tint: Color = Color.White, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val a = if (enabled) 1f else 0.35f
        XIcon(icon, tint = tint.copy(alpha = a))
        Text(label, color = Color.White.copy(alpha = a), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun AskSheet(vm: ViewerViewModel, item: GalleryItem.Phone, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    val c = Xiao.colors
    var question by rememberSaveable { mutableStateOf("这张照片里有什么？") }
    val answer by vm.answer.collectAsStateWithLifecycle()
    XSheet(onDismiss, "向镜灵提问这张照片") {
        if (!vm.isVisionConfigured) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "可直接在本机识字。更多图片问答需要配置视觉模型。",
                    Modifier.weight(1f),
                    color = c.rec,
                    style = MaterialTheme.typography.bodySmall,
                )
                XLink("去配置", onOpenSettings)
            }
        }
        wtf.mahdi.glassesconnect.soul.companion.SightChips {question=it}
        XTextField(question, { question = it }, "问题")
        when (val a = answer) {
            ViewerViewModel.Answer.Busy -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), color = c.accent, strokeWidth = 2.dp)
                Text("正在识图分析…", color = c.muted)
            }
            is ViewerViewModel.Answer.Text -> Text(a.text, Modifier.fillMaxWidth().heightIn(max=160.dp).verticalScroll(rememberScrollState()).clip(RoundedCornerShape(18.dp)).background(c.surface2).padding(14.dp),
                style = MaterialTheme.typography.bodyLarge)
            is ViewerViewModel.Answer.Error -> Text(a.text, color = c.rec, style = MaterialTheme.typography.bodyMedium)
            ViewerViewModel.Answer.Idle -> Unit
        }
        XButton("提问", { vm.ask(item, question) }, Modifier.fillMaxWidth(), icon = R.drawable.ic_auto_awesome,
            enabled = answer != ViewerViewModel.Answer.Busy, big = true)
        if(answer is ViewerViewModel.Answer.Text) wtf.mahdi.glassesconnect.soul.companion.SightPanel(LocalController.current)
    }
}

/** White status bar icons on the black viewer; restores the theme default on exit. */
@Composable
private fun LightStatusBarIcons() {
    val activity = LocalActivity.current ?: return
    val dark = Xiao.colors.isDark
    DisposableEffect(activity) {
        val ctl = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        ctl.isAppearanceLightStatusBars = false
        onDispose { ctl.isAppearanceLightStatusBars = !dark }
    }
}

private fun meta(item: GalleryItem) = when (item) {
    is GalleryItem.Phone -> listOfNotNull(if (item.isVideo) "视频" else "照片",
        if (item.width > 0) "${item.width} × ${item.height}" else null, item.durationMs?.let(::formatDuration)).joinToString(" · ")
    is GalleryItem.Glasses -> (if (item.isVideo) "视频" else "照片") + " · 位于眼镜中"
}

private fun details(item: GalleryItem) = when (item) {
    is GalleryItem.Phone -> "${item.name} · ${"%.1f".format(item.size / 1_000_000.0)} MB"
    is GalleryItem.Glasses -> "${item.file.id} · ${item.file.kind} · ${item.file.size / 1024} KB"
}
