package wtf.mahdi.glassesconnect.ui.developer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.StateFlow
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.Roadmap
import wtf.mahdi.glassesconnect.protocol.GlassesCommands
import wtf.mahdi.glassesconnect.soul.LatencyRecord
import wtf.mahdi.glassesconnect.soul.LatencySummary
import wtf.mahdi.glassesconnect.soul.StagePercentile
import wtf.mahdi.glassesconnect.ui.CollectMessages
import wtf.mahdi.glassesconnect.ui.ControllerViewModel
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.Pill
import wtf.mahdi.glassesconnect.ui.components.Segmented
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DevUi(val log: List<String>, val ready: Boolean, val lastResponse: String, val events: List<String>)

class DeveloperViewModel(c: GlassesController) : ControllerViewModel(c) {
    val state: StateFlow<DevUi> = derive { DevUi(it.log, it.ready, it.lastResponse, it.events) }
    fun clear() { c.clearLog(); message("日志已清空") }
    fun send(cmd: GlassesCommands.Command) {
        if (!c.ui.value.ready) return message("请先连接眼镜")
        c.send(cmd); message("已发送：${commandTitle(cmd)}")
    }
    fun copied(n: Int) = message("已复制 $n 行日志")
}

private val commandLabels = mapOf(
    "status" to ("电量与设备状态" to "查询电量、存储空间及设备运行状态。"),
    "info" to ("设备信息" to "查询固件版本与设备标识信息。"),
    "set_time" to ("同步系统时间" to "将眼镜时钟和时区同步为手机时间（每次连接自动发送）。"),
    "settings" to ("读取眼镜设置" to "查询耳机、媒体、AI、指示灯与 OTA 等全部设置。"),
    "basic" to ("基础状态" to "查询基础状态（固件支持情况待实机确认）。"),
    "wear" to ("佩戴状态" to "查询眼镜当前是否处于佩戴状态。"),
    "summary" to ("媒体摘要" to "查询媒体文件统计摘要，不会下载或删除文件。"),
    "media_sync" to ("同步媒体列表" to "请求眼镜上报已拍摄文件列表（回复 id 16），不下载或删除。"),
    "record_status" to ("录音状态" to "查询眼镜当前音频录制状态。"),
    "record_start" to ("开始录音" to "在眼镜端启动普通录音（待实机验证）。"),
    "record_stop" to ("停止录音" to "停止眼镜端普通录音（待实机验证）。"),
    "translate_start" to ("开启连续追问麦克风" to "发送 RecordRequest type 3，眼镜通过语音通道 (cmd 0x43) 推送麦克风音频。"),
    "translate_stop" to ("关闭连续追问麦克风" to "停止 RecordRequest type 3 麦克风音频流。"),
    "ai_online" to ("AI：上报在线" to "发送 AivsStatus (voice=idle, device=online)，告知眼镜手机端 AI 已就绪。"),
    "ai_listening" to ("AI：上报聆听中" to "发送 AivsStatus (voice=recording)。"),
    "ai_wake" to ("AI：手机端唤醒" to "发送 WakeUpEvent (cmd=5)，触发眼镜开始推送麦克风语音流。"),
    "ai_stop" to ("AI：停止拾音" to "发送 InstructionList STOP_CAPTURE，立即结束麦克风拾音。"),
    "ai_img" to ("AI：抓拍识图照片" to "发送 MultiModal START_MM_IMG (cmd 1)，眼镜拍照并回传 576×432 JPEG。"),
    "ai_img_stop" to ("AI：停止抓拍" to "发送 MultiModal STOP_MM_IMG (cmd 2)（待实机验证）。"),
    "ai_img_ori" to ("AI：获取原尺寸抓拍图" to "发送 MultiModal START_ORI_IMG (cmd 3)，回传上次抓拍的 960×720 JPEG（不重新拍照）。"),
    "ai_img_ori_stop" to ("AI：停止获取原图" to "发送 MultiModal STOP_ORI_IMG (cmd 4)（待实机验证）。"),
    "take_photo" to ("远程拍照" to "通过 MIS 通道发送 MIoT 2.3 拍照指令（需先收到 MIS 上报获取 did）。"),
    "toggle_record" to ("开始/停止录像" to "通过 MIS 通道发送 MIoT 2.1 切换录像指令。"),
    "special_record" to ("特殊事件录像" to "通过 MIS 通道发送 MIoT 2.2 特殊事件录像指令（具体用途未知）。"),
)

private fun commandTitle(cmd: GlassesCommands.Command) = commandLabels[cmd.key]?.first ?: cmd.title
private fun commandExplanation(cmd: GlassesCommands.Command) = commandLabels[cmd.key]?.second ?: cmd.explanation

@Composable
fun DeveloperScreen(startTab: Int) {
    val controller = LocalController.current
    val vm = viewModel { DeveloperViewModel(controller) }
    CollectMessages(vm)
    val ui by vm.state.collectAsStateWithLifecycle()
    val soul by controller.soulUi.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(startTab.coerceIn(0, 2)) }

    Column(Modifier.fillMaxSize()) {
        AppBar("开发者与诊断", onBack = nav::back) {
            if (tab == 0) {
                IconBtn(
                    R.drawable.ic_content_copy,
                    "复制日志",
                    {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("GlassSoul Logs", ui.log.joinToString("\n")))
                        vm.copied(ui.log.size)
                    },
                    enabled = ui.log.isNotEmpty(),
                )
                IconBtn(R.drawable.ic_delete_sweep, "清空日志", vm::clear, enabled = ui.log.isNotEmpty())
            }
        }
        Segmented(listOf("日志与延迟", "指令", "功能清单"), tab, { tab = it }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        when (tab) {
            0 -> LogsAndLatencyTab(ui.log, soul.latencySummary)
            1 -> Commands(ui, vm)
            else -> RoadmapList()
        }
    }
}

@Composable
private fun LogsAndLatencyTab(log: List<String>, latency: LatencySummary) {
    val c = Xiao.colors
    val state = rememberLazyListState()
    var showRecentTurns by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(log.size) {
        if (log.isNotEmpty()) state.scrollToItem(log.lastIndex)
    }

    Column(Modifier.fillMaxSize()) {
        LatencySummaryCard(
            summary = latency,
            expanded = showRecentTurns,
            onToggleExpand = { showRecentTurns = !showRecentTurns },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        HorizontalDivider(color = c.line, thickness = 1.dp)
        SelectionContainer(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                Modifier.fillMaxSize().navigationBarsPadding(),
                state = state,
                contentPadding = PaddingValues(16.dp),
            ) {
                itemsIndexed(log) { _, line ->
                    val color = when {
                        Regex("fail|error|timeout|BAD|refused", RegexOption.IGNORE_CASE).containsMatchIn(line) -> c.rec
                        "Event:" in line -> c.ok
                        "Requesting" in line || "Writing" in line || "Sending" in line -> c.accent
                        else -> c.text
                    }
                    Text(line, color = color, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp)
                }
            }
        }
    }
}

@Composable
private fun LatencySummaryCard(
    summary: LatencySummary,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Xiao.colors
    XCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = summary.recent.isNotEmpty(), role = Role.Button, onClick = onToggleExpand),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "语音链路阶段延迟 (P50 / P95)",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = c.text,
                )
                Pill(
                    text = if (summary.sampleCount > 0) "近 ${summary.sampleCount} 轮" else "暂无样本",
                    fg = if (summary.sampleCount > 0) c.accent else c.muted,
                    bg = if (summary.sampleCount > 0) c.accentSoft else c.surface2,
                )
                if (summary.recent.isNotEmpty()) {
                    Text(
                        if (expanded) "收起" else "明细",
                        style = MaterialTheme.typography.labelSmall,
                        color = c.accent,
                    )
                }
            }

            if (summary.sampleCount == 0) {
                Text(
                    "发起一次眼镜语音或手机打字对话后，这里将实时统计 VAD / ASR / LLM 首字 / TTS 首包 / 全回合 P50 与 P95 耗时。",
                    style = MaterialTheme.typography.bodySmall,
                    color = c.muted,
                )
            } else {
                // Header row
                Row(Modifier.fillMaxWidth()) {
                    Text("阶段", Modifier.weight(1.3f), style = MaterialTheme.typography.labelSmall, color = c.muted)
                    Text("P50", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = c.muted, textAlign = TextAlign.End)
                    Text("P95", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = c.muted, textAlign = TextAlign.End)
                    Text("最近", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = c.muted, textAlign = TextAlign.End)
                }
                StageRow("VAD 截句", summary.vad)
                StageRow("ASR 识别", summary.asr)
                StageRow("LLM 首字", summary.llmFirstToken)
                StageRow("TTS 首包", summary.ttsFirstAudio, highlight = true)
                StageRow("全回合", summary.totalTurn)

                if (expanded && summary.recent.isNotEmpty()) {
                    HorizontalDivider(color = c.line)
                    summary.recent.takeLast(6).asReversed().forEach { rec ->
                        RecentLatencyRow(rec)
                    }
                }
            }
        }
    }
}

@Composable
private fun StageRow(label: String, stat: StagePercentile, highlight: Boolean = false) {
    val c = Xiao.colors
    val valueColor = if (highlight && stat.p50Ms >= 0L) c.accent else c.text
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1.3f), style = MaterialTheme.typography.bodySmall, color = c.text)
        Text(formatMs(stat.p50Ms), Modifier.weight(1f), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = valueColor, textAlign = TextAlign.End)
        Text(formatMs(stat.p95Ms), Modifier.weight(1f), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = c.muted, textAlign = TextAlign.End)
        Text(formatMs(stat.lastMs), Modifier.weight(1f), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = c.text, textAlign = TextAlign.End)
    }
}

@Composable
private fun RecentLatencyRow(rec: LatencyRecord) {
    val c = Xiao.colors
    val clock = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(rec.timestampMs))
    val pcmTag = if (rec.streamingPcm) " · PCM16流" else ""
    val providerTag = rec.ttsProvider.ifBlank { "-" }
    Text(
        "$clock [${rec.source}/$providerTag$pcmTag] ASR=${formatMs(rec.asrMs)} LLM1=${formatMs(rec.llmFirstTokenMs)} TTS1=${formatMs(rec.ttsFirstAudioMs)} Tot=${formatMs(rec.totalTurnMs)}",
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        color = c.muted,
    )
}

private fun formatMs(ms: Long): String = if (ms < 0L) "--" else "${ms}ms"

@Composable
private fun Commands(ui: DevUi, vm: DeveloperViewModel) {
    val c = Xiao.colors
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(GlassesCommands.catalog, key = { it.key }) { cmd ->
            XCard(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(commandTitle(cmd), style = MaterialTheme.typography.bodyLarge)
                        Text("type ${cmd.type} / id ${cmd.id}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = c.muted)
                        Text(commandExplanation(cmd), style = MaterialTheme.typography.bodySmall, color = c.muted)
                    }
                    Surface(
                        onClick = { vm.send(cmd) },
                        enabled = ui.ready,
                        shape = RoundedCornerShape(16.dp),
                        color = c.surface2,
                        contentColor = if (cmd.changesDevice) c.warn else c.accent,
                    ) {
                        Text(if (cmd.changesDevice) "执行" else "发送", Modifier.padding(horizontal = 14.dp, vertical = 7.dp), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        if (ui.lastResponse.isNotEmpty()) item {
            Text("最近一次响应", Modifier.padding(top = 10.dp, start = 4.dp), style = MaterialTheme.typography.titleSmall)
            SelectionContainer {
                Text(
                    ui.lastResponse,
                    Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(16.dp)).background(c.surface).padding(12.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
        }
        if (ui.events.isNotEmpty()) {
            item { Text("事件记录", Modifier.padding(top = 10.dp, start = 4.dp), style = MaterialTheme.typography.titleSmall) }
            items(ui.events.asReversed()) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = c.muted) }
        }
    }
}

@Composable
private fun RoadmapList() {
    val c = Xiao.colors
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(Roadmap.items) { item ->
            val (fg, bg) = when (item.status) {
                Roadmap.Status.Done -> c.ok to c.ok.copy(alpha = 0.16f)
                Roadmap.Status.Untested -> c.warn to c.warn.copy(alpha = 0.16f)
                Roadmap.Status.Todo -> c.muted to c.surface2
            }
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(item.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (item.status == Roadmap.Status.Untested) "待实测" else item.status.label,
                            Modifier.clip(RoundedCornerShape(8.dp)).background(bg).padding(horizontal = 9.dp, vertical = 3.dp),
                            color = fg,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    Text(item.note, style = MaterialTheme.typography.bodySmall, color = c.muted)
                }
            }
        }
    }
}
