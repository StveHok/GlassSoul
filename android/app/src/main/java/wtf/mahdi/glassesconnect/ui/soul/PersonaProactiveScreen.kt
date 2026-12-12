package wtf.mahdi.glassesconnect.ui.soul

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import wtf.mahdi.glassesconnect.ui.companion.SoulPortrait
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.SoulTtsProvider
import wtf.mahdi.glassesconnect.soul.memory.PersonaRecord
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveGuard
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.companion.isBalanceSupportedHost
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.ChipRow
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.ListRow
import wtf.mahdi.glassesconnect.ui.components.LocalSnack
import wtf.mahdi.glassesconnect.ui.components.Pill
import wtf.mahdi.glassesconnect.ui.components.SectionLabel
import wtf.mahdi.glassesconnect.ui.components.SwitchRow
import wtf.mahdi.glassesconnect.ui.components.Tone
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.components.XIcon
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.components.XTextField
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PersonaProactiveScreen() {
    val controller = LocalController.current
    val nav = LocalNav.current
    val snack = LocalSnack.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val soul by controller.soulUi.collectAsStateWithLifecycle()
    val c = Xiao.colors

    var editingPersona by remember { mutableStateOf<PersonaRecord?>(null) }
    var showCreatePersona by rememberSaveable { mutableStateOf(false) }
    var showImportSheet by rememberSaveable { mutableStateOf(false) }
    var showProactiveLogs by rememberSaveable { mutableStateOf(false) }

    val s = soul.settings
    var morningTimeDraft by rememberSaveable(s.morningGreetingTime) { mutableStateOf(s.morningGreetingTime) }
    var eveningTimeDraft by rememberSaveable(s.eveningGreetingTime) { mutableStateOf(s.eveningGreetingTime) }

    LaunchedEffect(Unit) { controller.refreshSoulData() }
    fun updateSettings(transform: (SoulSettings) -> SoulSettings) {
        controller.setSoulSettings(transform(soul.settings))
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        AppBar("人格、心境与主动陪伴", onBack = nav::back)

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Persona Management
            item(key = "personas_header") {
                SectionLabel("人格管理（支持语音说“切换大肥鱼模式 / 换成效率助手”）")
            }
            item(key = "personas_list") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    soul.personas.forEach { p ->
                        val active = p.id == soul.activePersona.id
                        PersonaCard(
                            persona = p,
                            active = active,
                            onActivate = {
                                controller.activatePersona(p.id)
                                snack("已切换人格：${p.name}")
                            },
                            onEdit = { editingPersona = p },
                            onDelete = if (!p.builtIn) {
                                { controller.deletePersona(p.id) }
                            } else {
                                null
                            },
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        XButton("新建人格", { showCreatePersona = true }, Modifier.weight(1f), icon = R.drawable.ic_add, tone = Tone.Accent)
                        XButton("导入文本人格", { showImportSheet = true }, Modifier.weight(1f), icon = R.drawable.ic_receipt_long, tone = Tone.Ghost)
                    }
                }
            }

            // 2. 3-Axis Affect Engine & BreezeBlue Vocal Linkage
            item(key = "affect_section") {
                SectionLabel("3 维心境引擎与语气联动")
                Spacer(Modifier.height(6.dp))
                XCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        AffectAxisBar(
                            label = "精力 (Energy)",
                            valueText = "${soul.affect.energy} / 100",
                            progress = (soul.affect.energy / 100f).coerceIn(0f, 1f),
                            color = c.ok,
                        )
                        val moodSigned = if (soul.affect.mood >= 0) "+${soul.affect.mood}" else "${soul.affect.mood}"
                        AffectAxisBar(
                            label = "心情 (Mood)",
                            valueText = "$moodSigned (-100..+100)",
                            progress = ((soul.affect.mood + 100) / 200f).coerceIn(0f, 1f),
                            color = c.accent,
                        )
                        AffectAxisBar(
                            label = "互动余温 (Warmth)",
                            valueText = "${soul.affect.warmth} / 100",
                            progress = (soul.affect.warmth / 100f).coerceIn(0f, 1f),
                            color = c.coralWarmth,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                ListGroup {
                    row {
                        SwitchRow(
                            title = "启用 3 维情绪精力引擎",
                            subtitle = "随昼夜节律与互动自然浮动，纯数学 0 额外 LLM 耗时（绝不拒绝正经任务）",
                            checked = s.emotionEnabled,
                            icon = R.drawable.ic_auto_awesome,
                            onChange = { enabled -> updateSettings { it.copy(emotionEnabled = enabled) } },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "情绪动态驱动语音语气（MiMo / BreezeBlue）",
                            subtitle = "深夜微困、完工小得意、低电量撒娇自动融合进语音风格指令",
                            checked = s.emotionDrivesTts,
                            enabled = s.emotionEnabled,
                            icon = R.drawable.ic_record_voice_over,
                            onChange = { enabled -> updateSettings { it.copy(emotionDrivesTts = enabled) } },
                        )
                    }
                }
            }

            // 3. "吃白饭" Token Usage Ledger & Balance Card
            item(key = "usage_section") {
                SectionLabel("“吃白饭”消耗账本 & API 余额")
                Spacer(Modifier.height(6.dp))
                XCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val todayBowls = String.format(Locale.US, "%.1f", soul.dailyUsage.riceBowls)
                        val monthBowls = String.format(Locale.US, "%.1f", soul.monthlyUsage.riceBowls)
                        Text("🍚 今天干了 $todayBowls 碗白饭", style = MaterialTheme.typography.titleMedium, color = c.warmGold)
                        Text(
                            "今日 ${soul.dailyUsage.totalTokens} tokens · ${soul.dailyUsage.turnsCount} 轮对话 · ASR ${String.format(Locale.US, "%.0f", soul.dailyUsage.asrSeconds)}s · TTS ${soul.dailyUsage.ttsChars} 字",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.muted,
                        )
                        Text(
                            "本月累计 $monthBowls 碗白饭（${soul.monthlyUsage.totalTokens} tokens）",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.muted,
                        )

                        val bowlPresets = listOf(5_000, 10_000, 20_000, 50_000)
                        val bowlLabels = listOf("5k/碗", "10k/碗", "20k/碗", "50k/碗")
                        Text("每碗白饭换算标准（当前 ${s.tokensPerRiceBowl} tokens）", style = MaterialTheme.typography.labelSmall, color = c.muted)
                        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                            ChipRow(bowlLabels, bowlPresets.indexOf(s.tokensPerRiceBowl)) { idx ->
                                updateSettings { it.copy(tokensPerRiceBowl = bowlPresets[idx]) }
                            }
                        }

                        HorizontalDivider(color = c.line)
                        val hostSupported = isBalanceSupportedHost(s.llmBaseUrl)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val bal = soul.balance
                                val balText = when {
                                    !hostSupported -> "暂不支持"
                                    bal.balanceText.isNotBlank() -> "${bal.balanceText} ${bal.currency}".trim()
                                    !bal.supported && bal.detail.isNotBlank() -> "暂不支持"
                                    bal.detail.isNotBlank() -> bal.detail
                                    else -> "支持 DeepSeek / 硅基流动一键查余额"
                                }
                                Text("API 账户余额", style = MaterialTheme.typography.labelMedium, color = c.muted)
                                Text(
                                    balText,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = when {
                                        !hostSupported -> c.muted
                                        bal.balanceText.isNotBlank() -> c.ok
                                        else -> c.text
                                    },
                                )
                                if (!hostSupported) {
                                    Text("当前端点不支持余额查询（仅 DeepSeek / 硅基流动支持）", style = MaterialTheme.typography.labelSmall, color = c.muted)
                                } else if (bal.balanceText.isNotBlank() && bal.detail.isNotBlank()) {
                                    Text(bal.detail, style = MaterialTheme.typography.labelSmall, color = c.muted)
                                }
                            }
                            if (hostSupported) {
                                XButton("查询余额", { controller.refreshBalance() }, icon = R.drawable.ic_refresh, tone = Tone.Ghost)
                            }
                        }
                    }
                }
            }

            // 4. Native Proactive Companion & Anti-Embarrassment Guardrails
            item(key = "proactive_section") {
                SectionLabel("手机原生主动陪伴 & 防社死护栏")
                Spacer(Modifier.height(6.dp))
                ListGroup {
                    row {
                        SwitchRow(
                            title = "启用手机原生主动陪伴",
                            subtitle = "提醒、早晚问候、低电量、佩戴与下雨带伞提醒",
                            checked = s.proactiveEnabled,
                            icon = R.drawable.ic_bolt,
                            onChange = { v -> updateSettings { it.copy(proactiveEnabled = v) } },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "佩戴状态校验",
                            subtitle = "眼镜上报摘下后暂停主动播报，断连时改为静默提醒",
                            checked = s.requireWearForProactive,
                            icon = R.drawable.ic_lock,
                            onChange = { v -> updateSettings { it.copy(requireWearForProactive = v) } },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "播完自动开麦 5 秒",
                            subtitle = "主动问候说完响轻提示音，可直接顺口接话并重置退避计数",
                            checked = s.proactiveAutoListen,
                            icon = R.drawable.ic_mic,
                            onChange = { v -> updateSettings { it.copy(proactiveAutoListen = v) } },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "闲时价值退避搭话",
                            subtitle = "连续 2 次未接话自动暂停，直到你下次主动开口恢复",
                            checked = s.idleChitChatEnabled,
                            enabled = s.proactiveEnabled,
                            icon = R.drawable.ic_auto_awesome,
                            onChange = { v -> updateSettings { it.copy(idleChitChatEnabled = v) } },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "久别重新佩戴问候",
                            subtitle = "距上次互动超 3 小时重新戴上眼镜时轻快打招呼",
                            checked = s.wearGreetingEnabled,
                            enabled = s.proactiveEnabled,
                            icon = R.drawable.ic_eyeglasses,
                            onChange = { v -> updateSettings { it.copy(wearGreetingEnabled = v) } },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "未来 2 小时下雨带伞提醒",
                            subtitle = "复用缓存天气，检测到降水概率 ≥ 60% 每日提醒一次",
                            checked = s.rainAlertEnabled,
                            enabled = s.proactiveEnabled,
                            icon = R.drawable.ic_cloud,
                            onChange = { v -> updateSettings { it.copy(rainAlertEnabled = v) } },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "夜间自动睡眠整合 & 《镜灵日记》",
                            subtitle = "每晚 ${s.nightlyDiaryHour}:00 合并重复记忆、更新衰减并写第一视角日记",
                            checked = s.nightlyDiaryEnabled,
                            icon = R.drawable.ic_receipt_long,
                            onChange = { v -> updateSettings { it.copy(nightlyDiaryEnabled = v) } },
                        )
                    }
                }
            }

            item(key = "proactive_schedule_card") {
                XCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            XTextField(morningTimeDraft, { morningTimeDraft = it }, "早安时间 (HH:mm)", modifier = Modifier.weight(1f), placeholder = "08:30")
                            XTextField(eveningTimeDraft, { eveningTimeDraft = it }, "晚安时间 (HH:mm)", modifier = Modifier.weight(1f), placeholder = "22:30")
                        }
                        if (morningTimeDraft != s.morningGreetingTime || eveningTimeDraft != s.eveningGreetingTime) {
                            XButton(
                                "应用早晚问候时间",
                                onClick = {
                                    val hmRegex = Regex("^([01]?\\d|2[0-3]):[0-5]\\d$")
                                    val m = morningTimeDraft.trim()
                                    val e = eveningTimeDraft.trim()
                                    if (!hmRegex.matches(m) || !hmRegex.matches(e)) {
                                        snack("时间格式请使用 HH:mm（例如 08:30 和 22:30）")
                                        return@XButton
                                    }
                                    updateSettings {
                                        it.copy(
                                            morningGreetingTime = m,
                                            eveningGreetingTime = e,
                                        )
                                    }
                                    snack("已保存问候时间")
                                },
                                modifier = Modifier.fillMaxWidth(),
                                tone = Tone.Ghost,
                            )
                        }

                        CompactSliderRow(
                            title = "每日主动上限",
                            valueText = "${s.dailyProactiveCap} 次/天",
                            value = s.dailyProactiveCap.toFloat(),
                            range = 0f..12f,
                            steps = 11,
                            onChange = { v -> updateSettings { it.copy(dailyProactiveCap = v.roundToInt()) } },
                        )
                        CompactSliderRow(
                            title = "免打扰开始时间",
                            valueText = "%02d:00".format(Locale.US, s.dndStartHour),
                            value = s.dndStartHour.toFloat(),
                            range = 0f..23f,
                            steps = 22,
                            onChange = { v -> updateSettings { it.copy(dndStartHour = v.roundToInt()) } },
                        )
                        CompactSliderRow(
                            title = "免打扰结束时间",
                            valueText = "%02d:00".format(Locale.US, s.dndEndHour),
                            value = s.dndEndHour.toFloat(),
                            range = 0f..23f,
                            steps = 22,
                            onChange = { v -> updateSettings { it.copy(dndEndHour = v.roundToInt()) } },
                        )
                        CompactSliderRow(
                            title = "低电量催充电阈值",
                            valueText = "${s.lowBatteryAlertThreshold}%",
                            value = s.lowBatteryAlertThreshold.toFloat(),
                            range = 5f..40f,
                            steps = 6,
                            onChange = { v -> updateSettings { it.copy(lowBatteryAlertThreshold = (v.roundToInt() / 5) * 5) } },
                        )
                        CompactSliderRow(
                            title = "夜间日记生成小时",
                            valueText = "%02d:00".format(Locale.US, s.nightlyDiaryHour),
                            value = s.nightlyDiaryHour.toFloat(),
                            range = 20f..23f,
                            steps = 2,
                            onChange = { v -> updateSettings { it.copy(nightlyDiaryHour = v.roundToInt()) } },
                        )

                        XButton(
                            text = "试播一条主动问候",
                            onClick = { controller.triggerProactivePreview() },
                            modifier = Modifier.fillMaxWidth(),
                            icon = R.drawable.ic_play_arrow_fill,
                            tone = Tone.Accent,
                            big = true,
                        )
                        Text(
                            "仅通过可用的眼镜音频通道播报。检测到摘下或断开时，重要提醒改用静默通知。",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.muted,
                        )
                    }
                }
            }

            // 5. Collapsible Proactive Diagnostics Log
            item(key = "proactive_logs") {
                ListGroup {
                    row {
                        ListRow(
                            title = "今日主动日志与拦截诊断",
                            subtitle = "共 ${soul.proactiveLogs.size} 条记录（点击展开排查防社死拦截原因）",
                            icon = R.drawable.ic_info,
                            value = if (showProactiveLogs) "收起" else "展开",
                            onClick = { showProactiveLogs = !showProactiveLogs },
                        )
                    }
                    if (showProactiveLogs) {
                        if (soul.proactiveLogs.isEmpty()) {
                            row {
                                Text(
                                    "今日暂无主动播报或拦截记录。",
                                    Modifier.padding(16.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = c.muted,
                                )
                            }
                        } else {
                            soul.proactiveLogs.take(20).forEach { log ->
                                row {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(
                                                "${log.kind} · ${if (log.blockedReason.isEmpty()) "已播报" else "拦截: ${ProactiveGuard.describeBlockReason(log.blockedReason)}"}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (log.blockedReason.isEmpty()) c.ok else c.warn,
                                            )
                                            Text(
                                                SoulModelUtils.formatLocalShortDateTime(log.createdAtMs),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = c.muted,
                                            )
                                        }
                                        if (log.message.isNotBlank()) {
                                            Text(log.message, style = MaterialTheme.typography.bodySmall, color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreatePersona) {
        PersonaEditorSheet(
            globalProvider = s.ttsProvider,
            initial = null,
            onDismiss = { showCreatePersona = false },
            onSave = { persona ->
                controller.upsertPersona(persona)
                showCreatePersona = false
            },
        )
    }

    editingPersona?.let { target ->
        PersonaEditorSheet(
            globalProvider = s.ttsProvider,
            initial = target,
            onDismiss = { editingPersona = null },
            onSave = { persona ->
                controller.upsertPersona(persona)
                editingPersona = null
            },
        )
    }

    if (showImportSheet) {
        ImportPersonaSheet(
            onDismiss = { showImportSheet = false },
            onImport = { name, rawText, aliases ->
                scope.launch(Dispatchers.IO) {
                    runCatching { controller.importPersonaText(name, rawText, aliases) }.fold(
                        onSuccess = { p ->
                            withContext(Dispatchers.Main) {
                                snack("已导入人格：${p.name}")
                                showImportSheet = false
                            }
                        },
                        onFailure = { e ->
                            withContext(Dispatchers.Main) { snack("导入失败：${e.message}") }
                        },
                    )
                }
            },
            readTextUri = { uri ->
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val buf = ByteArray(128 * 1024)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (total < buf.size) {
                        val n = stream.read(buf, 0, minOf(4096, buf.size - total))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    out.toString(Charsets.UTF_8.name())
                }
            },
        )
    }
}

@Composable
private fun PersonaCard(
    persona: PersonaRecord,
    active: Boolean,
    onActivate: () -> Unit,
    onEdit: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    val c = Xiao.colors
    val shape = RoundedCornerShape(20.dp)
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (active) c.accentSoft else c.surface)
            .border(1.5.dp, if (active) c.accent else c.line, shape)
            .clickable(role = Role.Button, onClick = onActivate)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (persona.id == wtf.mahdi.glassesconnect.soul.memory.DefaultPersonas.ID_DAFEIYU) SoulPortrait(Modifier.size(40.dp))
            Text(persona.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = c.text)
            if (active) Pill("当前启用", fg = c.onAccent, bg = c.accent)
            IconBtn(R.drawable.ic_tune, "编辑人格", onEdit, tint = c.muted)
            if (onDelete != null) IconBtn(R.drawable.ic_delete_sweep, "删除人格", onDelete, tint = c.muted)
        }
        if (persona.description.isNotBlank()) {
            Text(persona.description, style = MaterialTheme.typography.bodySmall, color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (persona.aliases.isNotEmpty()) {
            Text("唤醒别名：${persona.aliases.take(5).joinToString("、")}", style = MaterialTheme.typography.labelSmall, color = c.muted)
        }
        if (!persona.ttsProvider.isNullOrBlank() || persona.ttsVoiceId.isNotBlank()) {
            Text(
                "专属声线：${persona.ttsProvider ?: "跟随全局"} ${persona.ttsVoiceId}".trim(),
                style = MaterialTheme.typography.labelSmall,
                color = c.accent,
            )
        }
    }
}

@Composable
private fun AffectAxisBar(label: String, valueText: String, progress: Float, color: Color) {
    val c = Xiao.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = c.text)
            Text(valueText, style = MaterialTheme.typography.labelMedium, color = color)
        }
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
            color = color,
            trackColor = c.surface2,
        )
    }
}

@Composable
private fun CompactSliderRow(
    title: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit,
) {
    val c = Xiao.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = c.text)
            Text(valueText, style = MaterialTheme.typography.titleSmall, color = c.accent)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = c.accent,
                activeTrackColor = c.accent,
                inactiveTrackColor = c.surface2,
            ),
        )
    }
}

@Composable
private fun PersonaEditorSheet(
    globalProvider: SoulTtsProvider,
    initial: PersonaRecord?,
    onDismiss: () -> Unit,
    onSave: (PersonaRecord) -> Unit,
) {
    val keyId = initial?.id
    var name by rememberSaveable(keyId) { mutableStateOf(initial?.name.orEmpty()) }
    var aliasesRaw by rememberSaveable(keyId) { mutableStateOf(initial?.aliases?.joinToString(", ").orEmpty()) }
    var description by rememberSaveable(keyId) { mutableStateOf(initial?.description.orEmpty()) }
    var systemPrompt by rememberSaveable(keyId) { mutableStateOf(initial?.systemPrompt.orEmpty()) }
    var speakingStyle by rememberSaveable(keyId) { mutableStateOf(initial?.speakingStyle.orEmpty()) }
    var moodEnabled by rememberSaveable(keyId) { mutableStateOf(initial?.moodEnabled ?: true) }

    val providerChoices = listOf(
        null to "跟随全局",
        SoulTtsProvider.MIMO.wireValue to "小米 MiMo",
        SoulTtsProvider.BREEZEBLUE.wireValue to "BreezeBlue",
        SoulTtsProvider.CUSTOM_HTTP.wireValue to "自定义HTTP",
        SoulTtsProvider.ANDROID_TTS.wireValue to "系统TTS",
    )
    var providerIdx by rememberSaveable(keyId) {
        mutableIntStateOf(
            providerChoices.indexOfFirst { it.first.equals(initial?.ttsProvider, ignoreCase = true) }.coerceAtLeast(0),
        )
    }
    var ttsVoiceId by rememberSaveable(keyId) { mutableStateOf(initial?.ttsVoiceId.orEmpty()) }
    val voicesByProvider = rememberSaveable(keyId) { arrayOfNulls<String>(providerChoices.size) }
    var ttsRate by rememberSaveable(keyId) { mutableStateOf(initial?.ttsRate.orEmpty()) }
    var ttsInstructions by rememberSaveable(keyId) { mutableStateOf(initial?.ttsInstructions.orEmpty()) }

    XSheet(onDismiss = onDismiss, title = if (initial == null) "新建人格" else "编辑人格 · ${initial.name}") {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            XTextField(name, { name = it }, "人格名称", placeholder = "例如：毒舌代码教练")
            XTextField(aliasesRaw, { aliasesRaw = it }, "语音切换别名（逗号分隔）", placeholder = "代码教练, 架构师模式")
            XTextField(description, { description = it }, "简介（可选）")
            XTextField(systemPrompt, { systemPrompt = it }, "系统提示词 (System Prompt)", minLines = 5)
            XTextField(speakingStyle, { speakingStyle = it }, "口语风格摘要", minLines = 2)
            SwitchRow("启用情绪心境联动", null, moodEnabled, onChange = { moodEnabled = it })

            SectionLabel("专属 TTS 声线覆写（留空跟随全局设置）")
            Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                ChipRow(providerChoices.map { it.second }, providerIdx) { next ->
                    voicesByProvider[providerIdx] = ttsVoiceId
                    ttsVoiceId = voicesByProvider[next].orEmpty()
                    providerIdx = next
                }
            }
            val effectiveProvider = providerChoices[providerIdx].first ?: globalProvider.wireValue
            if (effectiveProvider == SoulTtsProvider.MIMO.wireValue) {
                val voices = SoulSettings.MIMO_PRESET_VOICES
                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    ChipRow(listOf("跟随全局音色") + voices, voices.indexOf(ttsVoiceId) + 1) { idx ->
                        ttsVoiceId = voices.getOrNull(idx - 1).orEmpty()
                    }
                }
            } else {
                XTextField(ttsVoiceId, { ttsVoiceId = it }, "专属 Voice ID / 音色名", mono = true, placeholder = "如：voc_xxx")
            }
            XTextField(ttsRate, { ttsRate = it }, "专属语速（如 +5%，可选）", mono = true)
            if (effectiveProvider == SoulTtsProvider.BREEZEBLUE.wireValue) {
                XTextField(ttsInstructions, { ttsInstructions = it }, "BreezeBlue 专属语气指令", minLines = 2)
            }

            XButton(
                text = "保存人格",
                onClick = {
                    val aliases = aliasesRaw.split(Regex("[,，]+")).map { it.trim() }.filter { it.isNotEmpty() }
                    onSave(
                        PersonaRecord(
                            id = initial?.id.orEmpty(),
                            name = name.trim(),
                            aliases = aliases,
                            systemPrompt = systemPrompt.trim(),
                            speakingStyle = speakingStyle.trim(),
                            ttsProvider = providerChoices[providerIdx].first,
                            ttsVoiceId = ttsVoiceId.trim(),
                            ttsRate = ttsRate.trim(),
                            ttsInstructions = ttsInstructions.trim(),
                            moodEnabled = moodEnabled,
                            builtIn = initial?.builtIn ?: false,
                            updatedAtMs = System.currentTimeMillis(),
                            deleted = false,
                            description = description.trim(),
                        ),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = name.isNotBlank() && systemPrompt.isNotBlank(),
                big = true,
            )
        }
    }
}

@Composable
private fun ImportPersonaSheet(
    onDismiss: () -> Unit,
    onImport: (name: String, rawText: String, aliases: List<String>) -> Unit,
    readTextUri: (Uri) -> String?,
) {
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current
    var name by rememberSaveable { mutableStateOf("") }
    var aliasesRaw by rememberSaveable { mutableStateOf("") }
    var rawText by rememberSaveable { mutableStateOf("") }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching { readTextUri(uri) }.fold(
                onSuccess = { loaded ->
                    withContext(Dispatchers.Main) {
                        if (!loaded.isNullOrBlank()) {
                            rawText = loaded
                            if (name.isBlank()) name = "导入人格"
                            snack("已读取人格文本（${loaded.length} 字）")
                        }
                    }
                },
                onFailure = { e ->
                    withContext(Dispatchers.Main) { snack("读取文件失败：${e.message}") }
                },
            )
        }
    }

    XSheet(onDismiss = onDismiss, title = "导入文本人格 (.txt / .md)") {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 500.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            XButton("从手机选择 .txt / .md 文件", { filePicker.launch("*/*") }, Modifier.fillMaxWidth(), icon = R.drawable.ic_receipt_long, tone = Tone.Ghost)
            XTextField(name, { name = it }, "人格名称", placeholder = "例如：我的专属大肥鱼")
            XTextField(aliasesRaw, { aliasesRaw = it }, "唤醒别名（逗号分隔，可选）")
            XTextField(rawText, { rawText = it }, "人格设定正文", minLines = 6, placeholder = "粘贴或从文件导入人设提示词…")
            XButton(
                text = "导入并保存",
                onClick = {
                    val aliases = aliasesRaw.split(Regex("[,，]+")).map { it.trim() }.filter { it.isNotEmpty() }
                    onImport(name.trim(), rawText.trim(), aliases)
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = name.isNotBlank() && rawText.isNotBlank(),
                big = true,
            )
        }
    }
}
