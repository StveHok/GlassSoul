package wtf.mahdi.glassesconnect.ui.device

import wtf.mahdi.glassesconnect.RecorderPhase
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.protocol.GlassesSettings
import wtf.mahdi.glassesconnect.ui.CollectMessages
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.Route
import wtf.mahdi.glassesconnect.ui.components.ChoiceSheet
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.components.XTextField
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.ListRow
import wtf.mahdi.glassesconnect.ui.components.Pill
import wtf.mahdi.glassesconnect.ui.components.SectionHeader
import wtf.mahdi.glassesconnect.ui.components.SwitchRow
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.components.XIcon
import wtf.mahdi.glassesconnect.ui.components.splitNote
import wtf.mahdi.glassesconnect.ui.gallery.MediaThumb
import wtf.mahdi.glassesconnect.ui.gallery.PhoneGallery
import wtf.mahdi.glassesconnect.ui.settings.SettingsFormat
import wtf.mahdi.glassesconnect.ui.theme.Xiao

@Composable
fun DeviceScreen() {
    val controller = LocalController.current
    val context = LocalContext.current
    val vm = viewModel { DeviceViewModel(controller, PhoneGallery.get(context)) }
    CollectMessages(vm)
    val st by vm.state.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    var flashes by remember { mutableIntStateOf(0) }
    var ask by rememberSaveable { mutableStateOf(false) }
    var question by rememberSaveable { mutableStateOf("") }
    if (ask) XSheet({ ask = false }, "看图提问") {
        XTextField(question, { question = it }, "想问什么？", placeholder = "帮我看看眼前有什么？")
        val phoneSpeech by controller.phoneSpeech.collectAsStateWithLifecycle()
        val draft by controller.streamingDraft.collectAsStateWithLifecycle()
        val busy = st.ui.aiState != "Idle" || phoneSpeech != null || draft != null
        val configured = controller.soulUi.value.settings.isVisionConfigured || wtf.mahdi.glassesconnect.soul.companion.SightRules.intent(question)!=null
        wtf.mahdi.glassesconnect.soul.companion.SightChips { question=it }
        if (busy) Text("请先结束当前对话或播放")
        XButton(if (configured) "用眼镜拍照并提问" else "配置视觉模型", {
            ask = false
            if (configured) {
                controller.askGlassesCamera(question)
                question = ""
                nav.go(Route.Ai)
            } else nav.go(Route.AiSettings)
        }, Modifier.fillMaxWidth(), enabled = st.ready && !busy)
    }
    LaunchedEffect(st.ready) { vm.loadSettings() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 56.dp).padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            XIcon(R.drawable.ic_eyeglasses, tint = Xiao.colors.accent, size = 26.dp)
            Text("眼镜", Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.headlineSmall)
            IconBtn(R.drawable.ic_tune, "眼镜设置", { nav.go(Route.Settings) })
        }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Hero(st, flashes)
            TakeoverCard(st, onToggle = vm::setTakeover)
            if (st.needsSetup || (st.ui.takeoverEnabled && !st.ready)) {
                ConnectCard(st, onConnect = vm::connect, onSetup = { nav.go(Route.Onboarding()) })
            }
            Text("常用操作", style = MaterialTheme.typography.titleMedium)
            wtf.mahdi.glassesconnect.soul.companion.RecordGuard(st.ui.audioSince != null, { vm.record(st.ui.audioSince == null) }) { record ->
                Actions(st, onPhoto = { vm.photo(); if (st.ready && !st.recording) flashes++ }, onVideo = vm::video,
                    onAudio = record, onAsk = { ask = true })
            }
            wtf.mahdi.glassesconnect.soul.companion.MeetingEntry(controller)
            ListGroup {
                row { ListRow(if (st.ui.syncing) "正在同步" else "同步到手机", icon = R.drawable.ic_sync,
                    value = st.ui.pending.size.takeIf { it > 0 }?.let { "$it 项" },
                    enabled = st.ready && !st.ui.syncing && !st.ui.recorder.blocksAudio, onClick = vm::sync) }
                row { ListRow("独立推流", icon = R.drawable.ic_videocam_fill, onClick = { nav.go(Route.Stream) }) }
            }
            val syncFailed = st.ui.syncStatus.startsWith("同步失败") || st.ui.syncStatus.startsWith("Failed")
            if (st.ui.syncing || syncFailed) SyncStatus(st)

            // Permanent Glasses Gallery entry card (always visible even when recent is empty)
            GlassesGalleryCard(
                st = st,
                onOpenGallery = { nav.go(Route.Gallery) },
                onOpenViewer = { key -> nav.go(Route.Viewer(key)) },
            )

            st.ui.settings?.let { QuickSettings(it, vm, onAll = { nav.go(Route.Settings) }) }

        }
    }
}

@Composable
private fun GlassesGalleryCard(
    st: DeviceState,
    onOpenGallery: () -> Unit,
    onOpenViewer: (String) -> Unit,
) {
    val c = Xiao.colors
    val pendingCount = st.ui.pending.size
    val subtitle = when {
        pendingCount > 0 -> "眼镜上有 $pendingCount 个新文件待同步 · 点击查看与下载"
        st.totalSyncedCount > 0 -> "本机已同步 ${st.totalSyncedCount} 项照片与视频 · 支持统一视觉 AI 问图"
        else -> "查看眼镜拍摄的照片、视频与录音（随时可同步）"
    }
    XCard(Modifier.fillMaxWidth()) {
        ListRow(
            title = "眼镜相册",
            subtitle = subtitle,
            icon = R.drawable.ic_photo_library_fill,
            onClick = onOpenGallery,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (pendingCount > 0) {
                        Box(
                            Modifier
                                .heightIn(min = 22.dp)
                                .clip(CircleShape)
                                .background(c.rec)
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("$pendingCount 新", color = Color.White, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    XIcon(R.drawable.ic_chevron_right, tint = c.muted, size = 20.dp)
                }
            },
        )
        if (st.recent.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                st.recent.forEach { item -> MediaThumb(item, { onOpenViewer(item.key) }, Modifier.weight(1f), corner = 12.dp) }
                repeat(4 - st.recent.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TakeoverCard(st: DeviceState, onToggle: (Boolean) -> Unit) {
    val c = Xiao.colors
    val on = st.ui.takeoverEnabled
    val shape = RoundedCornerShape(22.dp)
    val subtitle = when {
        st.needsSetup -> "请先完成眼镜配对与密钥配置"
        on && st.ready -> "已接管蓝牙连接，眼镜随时待命"
        on && st.ui.connecting -> "正在连接并接管眼镜蓝牙…"
        on -> "已开启接管 · ${st.ui.state}"
        else -> "已释放蓝牙与后台重连，官方小米眼镜 App 可正常使用"
    }
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (on) c.accentSoft else c.surface)
            .border(1.dp, if (on) c.accent else c.line, shape)
            .clickable(enabled = !st.needsSetup, role = Role.Switch) { onToggle(!on) }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(13.dp))
                    .background(if (on) c.accent else c.surface2),
                contentAlignment = Alignment.Center,
            ) {
                XIcon(
                    if (on) R.drawable.ic_bluetooth else R.drawable.ic_bluetooth_disabled,
                    tint = if (on) c.onAccent else c.muted,
                    size = 22.dp,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("接管眼镜（GlassSoul 镜灵）", style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = c.muted)
            }
            Switch(
                checked = on,
                onCheckedChange = onToggle,
                enabled = !st.needsSetup,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = c.onAccent,
                    checkedTrackColor = c.accent,
                    checkedBorderColor = c.accent,
                    uncheckedThumbColor = c.muted,
                    uncheckedTrackColor = c.surface2,
                    uncheckedBorderColor = c.line,
                ),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Hero(st: DeviceState, flashes: Int) {
    val c = Xiao.colors
    val shape = RoundedCornerShape(28.dp)
    val flash = remember { Animatable(0f) }
    LaunchedEffect(flashes) { if (flashes > 0) { flash.snapTo(0.85f); flash.animateTo(0f, tween(500)) } }
    Box(
        Modifier.fillMaxWidth().clip(shape)
            .background(Brush.radialGradient(listOf(c.heroTop, c.heroBottom), radius = 900f))
            .border(1.dp, c.line, shape),
    ) {
        Box(Modifier.align(Alignment.TopCenter).offset(y = 30.dp).size(260.dp, 120.dp)
            .background(Brush.radialGradient(listOf(c.accentSoft, Color.Transparent))))
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("小米 AI 眼镜", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Text(st.ui.address.takeLast(5).ifEmpty { "O95" }, style = MaterialTheme.typography.bodySmall, color = c.muted)
            }
            Image(
                painterResource(R.drawable.glasses_hero), "小米 AI 眼镜",
                Modifier.fillMaxWidth(0.86f).align(Alignment.CenterHorizontally).padding(vertical = 12.dp)
                    .graphicsLayer { alpha = if (st.ready) 1f else 0.6f },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val (label, dot) = when {
                    st.ready -> "已连接" to c.ok
                    st.ui.connecting -> "正在连接…" to c.warn
                    else -> st.ui.state to c.muted
                }
                Pill(label, dot = dot)
                if (st.ready) Pill(st.ui.wearLabel, fg = c.accent, bg = c.accentSoft)
                if (st.ready) st.ui.battery?.let { Pill("$it%", icon = batteryIcon(it)) }
                if (st.ready) CameraPill(st)
            }
        }
        Box(Modifier.matchParentSize().graphicsLayer { alpha = flash.value }.background(Color.White))
    }
}

@Composable
private fun CameraPill(st: DeviceState) {
    val c = Xiao.colors
    val since = st.ui.recordingSince
    if (since != null) {
        val elapsed by produceState(0L, since) { while (true) { value = (System.currentTimeMillis() - since) / 1000; delay(1000) } }
        Pill("录像中 ${clock(elapsed)}", dot = c.rec, fg = c.rec, bg = c.recSoft)
    } else if (st.ready && (st.ui.recorder.busy || st.ui.recorder.phase == RecorderPhase.UNKNOWN)) {
        Pill(st.ui.recorder.phase.label, icon = R.drawable.ic_mic_fill)
    } else if (st.ui.audioSince != null) {
        val audio = st.ui.audioSince ?: return
        val elapsed by produceState(0L, audio) { while (true) { value = (System.currentTimeMillis() - audio) / 1000; delay(1000) } }
        Pill("录音中 ${clock(elapsed)}", icon = R.drawable.ic_mic_fill, fg = c.rec, bg = c.recSoft)
    } else Pill(if (st.cameraBusy) "相机忙碌" else "相机就绪", icon = R.drawable.ic_photo_camera)
}

@Composable
private fun ConnectCard(st: DeviceState, onConnect: () -> Unit, onSetup: () -> Unit) {
    val c = Xiao.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(c.accentSoft).padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        XIcon(R.drawable.ic_bluetooth, tint = c.accent)
        Column(Modifier.weight(1f)) {
            Text(if (st.needsSetup) "配对你的眼镜" else "尚未连接", style = MaterialTheme.typography.titleSmall)
            Text(if (st.needsSetup) "登录小米账号以获取眼镜密钥" else st.ui.state, style = MaterialTheme.typography.bodySmall, color = c.muted)
        }
        if (st.needsSetup) XButton("去设置", onSetup) else XButton("连接", onConnect, enabled = !st.ui.connecting)
    }
}

@Composable
internal fun Actions(st: DeviceState, onPhoto: () -> Unit, onVideo: () -> Unit, onAudio: () -> Unit, onAsk: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ActionTile("拍照", R.drawable.ic_photo_camera_fill, onPhoto, Modifier.weight(1f), enabled = st.ready && !st.ui.recorder.blocksAudio)
        val since = st.ui.recordingSince
        val elapsed by produceState(0L, since) { while (since != null) { value = (System.currentTimeMillis() - since) / 1000; delay(1000) } }
        ActionTile(
            if (since != null) "停止" else "录像", if (since != null) R.drawable.ic_stop_fill else R.drawable.ic_videocam_fill, onVideo,
            Modifier.weight(1f), enabled = st.ready && (since != null || !st.ui.recorder.blocksAudio), recording = since != null, caption = since?.let { clock(elapsed) },
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val recording = st.ui.audioSince != null
        val recorder = st.ui.recorder
        val free = st.ui.aiState == "Idle" && !st.recording && !st.ui.syncing
        ActionTile(if (st.ready) recorder.phase.label else "录音", if (recording) R.drawable.ic_stop_fill else R.drawable.ic_mic_fill,
            onAudio, Modifier.weight(1f), enabled = st.ready && !recorder.busy && (recording || free || recorder.phase == RecorderPhase.UNKNOWN), recording = recording)
        ActionTile("看图提问", R.drawable.ic_auto_awesome, onAsk, Modifier.weight(1f), enabled = st.ready && !recorder.blocksAudio && free)
    }
}

@Composable
private fun ActionTile(
    label: String, icon: Int, onClick: () -> Unit, modifier: Modifier, enabled: Boolean,
    recording: Boolean = false, caption: String? = null, badge: Int? = null,
) {
    val c = Xiao.colors
    val fg = if (recording) c.rec else c.text
    Surface(
        onClick = onClick, enabled = enabled, modifier = modifier.height(104.dp), shape = RoundedCornerShape(24.dp),
        color = if (recording) c.recSoft else c.surface, contentColor = fg,
        border = if (recording) null else androidx.compose.foundation.BorderStroke(1.dp, c.line),
    ) {
        Box {
            Column(Modifier.fillMaxSize().graphicsLayer { alpha = if (enabled) 1f else 0.45f },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Box(Modifier.size(46.dp).clip(CircleShape).background(if (recording) c.rec else c.accent), contentAlignment = Alignment.Center) {
                    XIcon(icon, tint = if (recording) Color.White else c.onAccent, size = 25.dp)
                }
                Text(label, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge)
                if (caption != null) Text(caption, style = MaterialTheme.typography.labelMedium, color = fg)
            }
            if (badge != null) Box(
                Modifier.align(Alignment.TopEnd).padding(10.dp).heightIn(min = 22.dp).clip(CircleShape).background(c.rec).padding(horizontal = 7.dp),
                contentAlignment = Alignment.Center,
            ) { Text("$badge", color = Color.White, style = MaterialTheme.typography.labelMedium) }
        }
    }
}

@Composable
private fun SyncStatus(st: DeviceState) {
    val c = Xiao.colors
    val failed = st.ui.syncStatus.startsWith("同步失败") || st.ui.syncStatus.startsWith("Failed")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.surface).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(st.ui.syncStatus.ifEmpty { "正在开始同步…" }, style = MaterialTheme.typography.bodyMedium,
            color = if (failed) c.rec else c.text)
        if (st.ui.syncing) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.surface2)
    }
}

@Composable
private fun QuickSettings(setting: ByteArray, vm: DeviceViewModel, onAll: () -> Unit) {
    var choice by remember { mutableStateOf<Pair<GlassesSettings.Group, GlassesSettings.Item>?>(null) }
    SectionHeader("常用设置", "全部设置", onAll)
    ListGroup {
        listOf(SettingsFormat.videoDuration to ("单次录像时长" to R.drawable.ic_timer), SettingsFormat.shootingMode to ("拍摄按键模式" to R.drawable.ic_touch_app))
            .forEach { (gi, meta) ->
                val (g, item) = gi
                val v = GlassesSettings.get(setting, g, item)
                if (v != null) row { ListRow(meta.first, icon = meta.second, value = SettingsFormat.value(item, v), onClick = { choice = gi }) }
            }
        val (wg, wi) = SettingsFormat.voiceWake
        GlassesSettings.get(setting, wg, wi)?.let { v ->
            row { SwitchRow("语音唤醒", checked = v == 1L, icon = R.drawable.ic_record_voice_over) { vm.writeSetting(wg, wi, if (it) 1 else 0) } }
        }
    }
    choice?.let { (g, item) ->
        val kind = item.kind as GlassesSettings.Choice
        val current = GlassesSettings.get(setting, g, item)
        ChoiceSheet(SettingsFormat.title(g) + " · " + splitNote(SettingsFormat.label(item)).first, SettingsFormat.options(kind, current), current,
            onPick = { vm.writeSetting(g, item, it); choice = null }, onDismiss = { choice = null })
    }
}

fun batteryIcon(level: Int) = when {
    level >= 98 -> R.drawable.ic_battery_full
    else -> listOf(R.drawable.ic_battery_0_bar, R.drawable.ic_battery_1_bar, R.drawable.ic_battery_2_bar, R.drawable.ic_battery_3_bar,
        R.drawable.ic_battery_4_bar, R.drawable.ic_battery_5_bar, R.drawable.ic_battery_6_bar)[(level * 7 / 100).coerceIn(0, 6)]
}

fun clock(sec: Long) = "%02d:%02d".format(sec / 60, sec % 60)
