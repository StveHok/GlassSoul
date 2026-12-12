package wtf.mahdi.glassesconnect.ui.more

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import wtf.mahdi.glassesconnect.ui.companion.SoulPortrait
import wtf.mahdi.glassesconnect.ui.components.XCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.StateFlow
import wtf.mahdi.glassesconnect.BuildConfig
import wtf.mahdi.glassesconnect.CropSpec
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.SoulUiState
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.SoulTtsProvider
import wtf.mahdi.glassesconnect.ui.CollectMessages
import wtf.mahdi.glassesconnect.ui.ControllerViewModel
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.Route
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.ListRow
import wtf.mahdi.glassesconnect.ui.components.SectionLabel
import wtf.mahdi.glassesconnect.ui.gallery.CropSheet
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.util.Locale

data class MoreState(
    val ready: Boolean,
    val connecting: Boolean,
    val takeoverEnabled: Boolean,
    val state: String,
    val signedIn: Boolean,
    val user: String,
    val logLines: Int,
    val hasToken: Boolean,
    val cropOnSync: CropSpec?,
)

class MoreViewModel(c: GlassesController) : ControllerViewModel(c) {
    val state: StateFlow<MoreState> = derive {
        MoreState(
            ready = it.ready,
            connecting = it.connecting,
            takeoverEnabled = it.takeoverEnabled,
            state = it.state,
            signedIn = it.cloud.signedIn,
            user = it.cloud.user,
            logLines = it.log.size,
            hasToken = it.token.isNotBlank(),
            cropOnSync = it.cropOnSync,
        )
    }
    val soulUi: StateFlow<SoulUiState> = c.soulUi

    fun setCropOnSync(spec: CropSpec?) {
        c.setCropOnSync(spec)
        message(if (spec == null) "已关闭同步时自动裁剪" else "新同步的媒体将额外保存 ${spec.label} 裁剪副本")
    }

    fun toggleConnection() = if (state.value.ready || state.value.connecting || state.value.takeoverEnabled) {
        c.disconnect()
        message("已断开连接")
    } else {
        c.connect()
    }
}

@Composable
fun MoreScreen() {
    val controller = LocalController.current
    val vm = viewModel { MoreViewModel(controller) }
    CollectMessages(vm)
    val st by vm.state.collectAsStateWithLifecycle()
    val soul by vm.soulUi.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    var cropSheet by rememberSaveable { mutableStateOf(false) }

    val s = soul.settings
    val llmLabel = when {
        !s.isLlmConfigured -> "尚未配置主对话模型 API Key"
        s.llmProviderId == SoulSettings.LLM_PROVIDER_DEEPSEEK -> "DeepSeek (${s.llmModel})"
        else -> "兼容 OpenAI (${s.llmModel})"
    }
    val ttsLabel = when (s.ttsProvider) {
        SoulTtsProvider.MIMO -> "小米 MiMo"
        SoulTtsProvider.BREEZEBLUE -> "BreezeBlue"
        SoulTtsProvider.CUSTOM_HTTP -> "自定义 HTTP"
        SoulTtsProvider.ANDROID_TTS -> "系统 TTS"
    }
    val brainSubtitle = if (s.isLlmConfigured) "$llmLabel · 声音：$ttsLabel" else llmLabel

    val bowlsText = String.format(Locale.US, "%.1f", soul.dailyUsage.riceBowls)

    val pcSubtitle = when {
        !s.pcPluginEnabled -> "未启用（手机可完全独立运行）"
        soul.pcConnected -> "已连接 ${soul.pcCapabilities?.deviceName ?: s.pcPluginName.ifBlank { "电脑" }}"
        s.isPcPluginConfigured -> "已配对 · 当前离线"
        else -> "已开启 · 选择局域网或 P2P 配对"
    }

    val latencyCount = soul.latencySummary.sampleCount
    val logSubtitle = if (latencyCount > 0) {
        "${st.logLines} 行日志 · 近 $latencyCount 轮延迟统计"
    } else {
        "${st.logLines} 行日志 · P50 / P95 阶段耗时"
    }

    Column(Modifier.fillMaxSize()) {
        AppBar("设置")
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            XCard(Modifier.fillMaxWidth().clickable { nav.go(Route.SoulPersona) }) {
                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    SoulPortrait(Modifier.size(68.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(soul.activePersona.name + "  ›", style = MaterialTheme.typography.titleLarge)
                        Text("人格、心境与主动陪伴", style = MaterialTheme.typography.bodyMedium)
                        Text(soul.proactiveStatusLabel + " · 今日干饭 $bowlsText 碗", color = Xiao.colors.muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            SectionLabel("对话与声音")
            ListGroup {
                row { ListRow("语音合成", ttsLabel, R.drawable.ic_graphic_eq, onClick = { nav.go(Route.SpeechSettings) }) }
                row { ListRow("语音识别", s.asrModel.ifBlank { "眼镜收音与转写" }, R.drawable.ic_mic, onClick = { nav.go(Route.RecognitionSettings) }) }
                row {
                    ListRow(
                        title = "大模型、视觉与语音合成",
                        subtitle = brainSubtitle,
                        icon = R.drawable.ic_auto_awesome,
                        onClick = { nav.go(Route.AiSettings) },
                    )
                }
            }
            SectionLabel("PC 插件与双端同步")
            ListGroup {
                row {
                    ListRow(
                        title = "我的电脑",
                        subtitle = pcSubtitle,
                        icon = R.drawable.ic_devices,
                        onClick = { nav.go(Route.PcSettings) },
                    )
                }
            }

            SectionLabel("眼镜与媒体")
            ListGroup {
                row {
                    ListRow(
                        title = "眼镜硬件设置",
                        subtitle = "相机、手势、音频、指示灯、固件选项",
                        icon = R.drawable.ic_tune,
                        onClick = { nav.go(Route.Settings) },
                    )
                }
                row {
                    ListRow(
                        title = "RTMP 直播推流",
                        subtitle = "RTMP 推流、手机预览、眼镜 Wi-Fi 配置",
                        icon = R.drawable.ic_sensors,
                        onClick = { nav.go(Route.Stream) },
                    )
                }
                row {
                    ListRow(
                        title = "同步时自动裁剪",
                        subtitle = "为新同步的照片和视频保存居中裁剪副本",
                        icon = R.drawable.ic_crop,
                        value = st.cropOnSync?.label ?: "关闭",
                        onClick = { cropSheet = true },
                    )
                }
                row {
                    ListRow(
                        title = "连接与账号",
                        subtitle = if (st.signedIn) "小米账号 ${st.user}" else if (st.hasToken) "已保存眼镜密钥" else "尚未配对眼镜",
                        icon = R.drawable.ic_link,
                        onClick = { nav.go(Route.Onboarding()) },
                    )
                }
                row {
                    ListRow(
                        title = if (st.ready || st.connecting || st.takeoverEnabled) "断开眼镜连接" else "连接眼镜",
                        subtitle = st.state,
                        icon = R.drawable.ic_bluetooth,
                        enabled = st.hasToken,
                        onClick = vm::toggleConnection,
                        trailing = {},
                    )
                }
            }

            SectionLabel("开发者与诊断")
            ListGroup {
                row {
                    ListRow(
                        title = "运行日志与延迟统计",
                        subtitle = logSubtitle,
                        icon = R.drawable.ic_receipt_long,
                        onClick = { nav.go(Route.Developer(0)) },
                    )
                }
                row {
                    ListRow(
                        title = "协议指令",
                        subtitle = "发送原始眼镜协议指令与事件排查",
                        icon = R.drawable.ic_terminal,
                        onClick = { nav.go(Route.Developer(1)) },
                    )
                }
                row {
                    ListRow(
                        title = "功能清单",
                        subtitle = "GlassSoul 已完成、待实测与计划能力",
                        icon = R.drawable.ic_checklist,
                        onClick = { nav.go(Route.Developer(2)) },
                    )
                }
            }

            Text(
                "GlassSoul 镜灵 ${BuildConfig.VERSION_NAME} · GPL-3.0",
                Modifier.fillMaxWidth().padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = Xiao.colors.muted,
                textAlign = TextAlign.Center,
            )
        }
    }

    if (cropSheet) {
        CropSheet(
            "同步时自动裁剪",
            initial = st.cropOnSync,
            action = "保存",
            onApply = { vm.setCropOnSync(it); cropSheet = false },
            onDismiss = { cropSheet = false },
            note = "眼镜相机本身不支持变焦。开启后将在每次同步完成后于手机端自动裁剪并保留原片。",
            toggle = "裁剪新同步的媒体",
        )
    }
}
