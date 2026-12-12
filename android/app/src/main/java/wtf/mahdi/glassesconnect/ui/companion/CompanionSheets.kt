package wtf.mahdi.glassesconnect.ui.companion

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.soul.SoulTtsProvider
import wtf.mahdi.glassesconnect.soul.emotion.AffectState
import wtf.mahdi.glassesconnect.soul.memory.PersonaRecord
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveUiStatus
import wtf.mahdi.glassesconnect.soul.usage.BalanceResult
import wtf.mahdi.glassesconnect.soul.usage.DailyUsageSummary
import wtf.mahdi.glassesconnect.ui.components.Pill
import wtf.mahdi.glassesconnect.ui.components.Tone
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.net.URI
import java.util.Locale
import kotlin.math.floor

/**
 * 1-tap persona switcher drawer opened from the stage persona chip (`大肥鱼 ▾`).
 */
@Composable
fun PersonaPickerSheet(
    personas: List<PersonaRecord>,
    activePersonaId: String,
    onSelect: (PersonaRecord) -> Unit,
    onManagePersonas: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Xiao.colors
    XSheet(onDismiss = onDismiss, title = "切换镜灵人格") {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            personas.forEach { p ->
                val active = p.id == activePersonaId
                val shape = RoundedCornerShape(18.dp)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(if (active) c.accentSoft else c.surface2)
                        .border(if (active) 1.5.dp else 1.dp, if (active) c.accent else c.line, shape)
                        .clickable(role = Role.RadioButton) { onSelect(p) }
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (p.id == wtf.mahdi.glassesconnect.soul.memory.DefaultPersonas.ID_DAFEIYU) SoulPortrait(Modifier.size(38.dp))
                        Text(p.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = c.text)
                        if (!p.moodEnabled) {
                            Pill("效率极简", fg = c.muted, bg = c.surface)
                        }
                        if (active) {
                            Pill("当前", fg = c.onAccent, bg = c.accent)
                        }
                    }
                    if (p.description.isNotBlank()) {
                        Text(
                            p.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = c.muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val voiceTag = personaVoiceTag(p)
                    if (voiceTag.isNotEmpty()) {
                        Text("专属声线：$voiceTag", style = MaterialTheme.typography.labelSmall, color = c.accent)
                    }
                }
            }
        }
        XButton(
            text = "管理 / 新建 / 导入人格",
            onClick = onManagePersonas,
            modifier = Modifier.fillMaxWidth(),
            icon = R.drawable.ic_tune,
            tone = Tone.Ghost,
        )
    }
}

/**
 * 1-tap 3-axis affect explanation sheet opened from the stage mood pills.
 */
@Composable
fun MoodDetailSheet(
    personaName: String,
    affect: AffectState,
    emotionEnabled: Boolean,
    emotionDrivesTts: Boolean,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Xiao.colors
    val moodSigned = if (affect.mood >= 0) "+${affect.mood}" else "${affect.mood}"
    val toneDesc = when {
        !emotionEnabled -> "已关闭情绪精力引擎，当前保持固定中性语气。"
        affect.energy <= 35 -> "当前精力偏低（夜深或低电量），说话语速会更柔和轻缓，但仍随时认真配合你的请求。"
        affect.mood >= 35 && affect.warmth >= 70 -> "心情明朗且互动熟络，语气轻快自然带点小幽默。"
        affect.mood <= -20 -> "刚才遇到过小插曲，当前语气更沉稳务实、专注把问题解决。"
        else -> "状态平稳清爽，语气自然流畅、不粘人不啰嗦。"
    }

    XSheet(onDismiss = onDismiss, title = "${personaName}的实时心境") {
        XCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SheetAffectBar(
                    title = "⚡ 精力 (Energy)",
                    valueText = "${affect.energy} / 100",
                    progress = (affect.energy / 100f).coerceIn(0f, 1f),
                    color = c.ok,
                    hint = "随昼夜节律与眼镜电量自然起伏，凌晨自动变软变轻柔。",
                )
                SheetAffectBar(
                    title = "♡ 互动余温 (Warmth)",
                    valueText = "${affect.warmth} / 100",
                    progress = (affect.warmth / 100f).coerceIn(0f, 1f),
                    color = c.coralWarmth,
                    hint = "聊天、摸鱼拍拍都会留下余温，让陪伴感更熟络亲切。",
                )
                SheetAffectBar(
                    title = "☀ 心情 (Mood)",
                    valueText = "$moodSigned (-100..+100)",
                    progress = ((affect.mood + 100) / 200f).coerceIn(0f, 1f),
                    color = c.accent,
                    hint = "帮上忙或被夸会更开心，纯数学 0 额外 Token，绝不拒绝正经任务。",
                )
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(c.surface2)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "当前表达状态 · ${shortMoodLabel(affect)}",
                style = MaterialTheme.typography.titleSmall,
                color = c.text,
            )
            Text(toneDesc, style = MaterialTheme.typography.bodySmall, color = c.muted)
            Text(
                if (emotionEnabled && emotionDrivesTts) "已联动小米 MiMo / BreezeBlue 语音语气指令"
                else "语音语气联动未开启（可在设置中打开）",
                style = MaterialTheme.typography.labelSmall,
                color = if (emotionEnabled && emotionDrivesTts) c.accent else c.muted,
            )
        }

        XButton(
            text = "前往心境与主动陪伴设置",
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth(),
            icon = R.drawable.ic_tune,
            tone = Tone.Ghost,
        )
    }
}

/**
 * 1-tap "吃白饭" usage ledger & API balance sheet opened from the warm-gold rice bowl pill.
 * Explicitly displays "暂不支持" for unsupported balance endpoints and NEVER shows `¥0`.
 */
@Composable
fun RiceBowlSheet(
    personaName: String,
    daily: DailyUsageSummary,
    monthly: DailyUsageSummary,
    tokensPerBowl: Int,
    balance: BalanceResult,
    llmBaseUrl: String,
    onRefreshBalance: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Xiao.colors
    val todayBowlsText = String.format(Locale.US, "%.1f", daily.riceBowls)
    val monthBowlsText = String.format(Locale.US, "%.1f", monthly.riceBowls)
    val wholeBowls = floor(daily.riceBowls.coerceAtLeast(0.0)).toInt()
    val visualCount = wholeBowls.coerceAtMost(6)
    val hostSupportsBalance = isBalanceSupportedHost(llmBaseUrl)

    XSheet(onDismiss = onDismiss, title = "${personaName}的干饭账本") {
        // Visual bowls summary
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(c.warmGoldSoft)
                .border(1.dp, c.warmGold.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val bowlIcons = buildString {
                    if (visualCount == 0) {
                        append("🍚")
                    } else {
                        repeat(visualCount) { append("🍚") }
                        if (wholeBowls > 6) append(" +${wholeBowls - 6}")
                    }
                }
                Text(bowlIcons, style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f)) {
                    Text(
                        "今天干了 $todayBowlsText 碗白饭",
                        style = MaterialTheme.typography.titleMedium,
                        color = c.warmGold,
                    )
                    Text(
                        "本月累计 $monthBowlsText 碗 · 换算标准 $tokensPerBowl tokens/碗",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.muted,
                    )
                }
            }
        }

        // Token & modality metrics card
        XCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatCell("今日 Tokens", formatCompactInt(daily.totalTokens), Modifier.weight(1f))
                    StatCell("本月 Tokens", formatCompactInt(monthly.totalTokens), Modifier.weight(1f))
                    StatCell("今日轮数", "${daily.turnsCount} 轮", Modifier.weight(1f))
                }
                HorizontalDivider(color = c.line)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatCell("ASR 识别", "${String.format(Locale.US, "%.0f", daily.asrSeconds)} 秒", Modifier.weight(1f))
                    StatCell("TTS 合成", "${daily.ttsChars} 字", Modifier.weight(1f))
                    StatCell("每碗换算", "${tokensPerBowl / 1000}k", Modifier.weight(1f))
                }
            }
        }

        // DeepSeek / SiliconFlow balance card (NEVER shows ¥0 when unsupported!)
        XCard(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("API 账户余额", style = MaterialTheme.typography.labelMedium, color = c.muted)
                    val (headline, headlineColor, subDetail) = when {
                        !hostSupportsBalance -> Triple(
                            "暂不支持",
                            c.muted,
                            "当前端点不支持官方余额查询（仅 DeepSeek / 硅基流动支持）",
                        )
                        balance.balanceText.isNotBlank() -> Triple(
                            "${balance.balanceText} ${balance.currency}".trim(),
                            c.ok,
                            balance.detail,
                        )
                        !balance.supported && balance.detail.isNotBlank() -> Triple(
                            "暂不支持",
                            c.muted,
                            balance.detail,
                        )
                        balance.detail.isNotBlank() -> Triple(
                            balance.detail,
                            c.text,
                            "",
                        )
                        else -> Triple(
                            "点击刷新查询余额",
                            c.text,
                            "支持 DeepSeek / 硅基流动实时查询",
                        )
                    }
                    Text(headline, style = MaterialTheme.typography.titleSmall, color = headlineColor)
                    if (subDetail.isNotBlank()) {
                        Text(subDetail, style = MaterialTheme.typography.labelSmall, color = c.muted)
                    }
                }
                if (hostSupportsBalance) {
                    XButton("刷新余额", onRefreshBalance, icon = R.drawable.ic_refresh, tone = Tone.Ghost)
                }
            }
        }

        XButton(
            text = "调整每碗换算比例与详细账本",
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth(),
            icon = R.drawable.ic_tune,
            tone = Tone.Ghost,
        )
    }
}

/**
 * 1-tap proactive companion runtime status drawer with instant Resume / Snooze Today controls.
 */
@Composable
fun ProactiveStatusSheet(
    personaName: String,
    status: ProactiveUiStatus,
    statusLabel: String,
    statusHint: String,
    requireWear: Boolean,
    dndStartHour: Int,
    dndEndHour: Int,
    todayLogsCount: Int,
    onResume: () -> Unit,
    onSnoozeToday: () -> Unit,
    onPreviewGreeting: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Xiao.colors
    val statusColor = proactiveStatusColor(status, c)
    val needsResume = status == ProactiveUiStatus.PAUSED_BACKOFF ||
        status == ProactiveUiStatus.DND ||
        status == ProactiveUiStatus.DISABLED

    XSheet(onDismiss = onDismiss, title = "主动陪伴与防社死状态") {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(c.surface2)
                .border(1.dp, statusColor.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(statusLabel, dot = statusColor, fg = c.text, bg = c.surface)
                Spacer(Modifier.weight(1f))
                Text("今日记录 $todayLogsCount 条", style = MaterialTheme.typography.labelSmall, color = c.muted)
            }
            Text(
                statusHint.ifBlank { "${personaName}会根据你的佩戴与勿扰状态智能决定是否开口，绝不走手机外放。" },
                style = MaterialTheme.typography.bodySmall,
                color = c.text,
            )
            Text(
                buildString {
                    append("严格防社死：")
                    append(if (requireWear) "佩戴状态与蓝牙音频校验" else "蓝牙音频输出校验")
                    append(" · 勿扰 %02d:00–%02d:00".format(Locale.US, dndStartHour, dndEndHour))
                },
                style = MaterialTheme.typography.labelSmall,
                color = c.muted,
            )
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            XButton(
                text = "恢复陪伴",
                onClick = onResume,
                modifier = Modifier.weight(1f),
                icon = R.drawable.ic_play_arrow_fill,
                tone = if (needsResume) Tone.Accent else Tone.Ghost,
            )
            XButton(
                text = "今天勿扰",
                onClick = onSnoozeToday,
                modifier = Modifier.weight(1f),
                icon = R.drawable.ic_pause,
                tone = Tone.Ghost,
            )
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            XButton(
                text = "试播问候",
                onClick = onPreviewGreeting,
                modifier = Modifier.weight(1f),
                icon = R.drawable.ic_record_voice_over,
                tone = Tone.Ghost,
            )
            XButton(
                text = "陪伴设置",
                onClick = onOpenSettings,
                modifier = Modifier.weight(1f),
                icon = R.drawable.ic_tune,
                tone = Tone.Ghost,
            )
        }
    }
}

@Composable
private fun SheetAffectBar(
    title: String,
    valueText: String,
    progress: Float,
    color: Color,
    hint: String,
) {
    val c = Xiao.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = c.text)
            Text(valueText, style = MaterialTheme.typography.labelMedium, color = color)
        }
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape),
            color = color,
            trackColor = c.surface2,
        )
        Text(hint, style = MaterialTheme.typography.bodySmall, color = c.muted)
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier) {
    val c = Xiao.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = c.muted)
        Text(value, style = MaterialTheme.typography.titleSmall, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

fun proactiveStatusColor(status: ProactiveUiStatus, c: wtf.mahdi.glassesconnect.ui.theme.XiaoColors): Color =
    when (status) {
        ProactiveUiStatus.ACTIVE -> c.ok
        ProactiveUiStatus.PAUSED_BACKOFF -> c.warn
        ProactiveUiStatus.DND -> c.muted
        ProactiveUiStatus.WAITING_GLASSES -> c.accent
        ProactiveUiStatus.DISABLED -> c.muted
    }

fun isBalanceSupportedHost(baseUrl: String): Boolean {
    val clean = baseUrl.trim()
    if (clean.isEmpty()) return false
    val host = runCatching { URI(clean).host?.trim()?.lowercase().orEmpty() }.getOrDefault("")
    return host == "deepseek.com" ||
        host.endsWith(".deepseek.com") ||
        host == "siliconflow.cn" ||
        host.endsWith(".siliconflow.cn") ||
        host == "siliconflow.com" ||
        host.endsWith(".siliconflow.com")
}

private fun personaVoiceTag(p: PersonaRecord): String {
    val provider = p.ttsProvider?.trim().orEmpty()
    val voice = p.ttsVoiceId.trim()
    if (provider.isEmpty() && voice.isEmpty()) return ""
    val providerLabel = when (provider.lowercase(Locale.US)) {
        SoulTtsProvider.MIMO.wireValue -> "小米 MiMo"
        SoulTtsProvider.BREEZEBLUE.wireValue -> "BreezeBlue"
        SoulTtsProvider.CUSTOM_HTTP.wireValue -> "自定义 HTTP"
        SoulTtsProvider.ANDROID_TTS.wireValue -> "系统 TTS"
        "" -> "跟随全局"
        else -> provider
    }
    return listOf(providerLabel, voice).filter { it.isNotBlank() }.joinToString(" · ")
}

private fun formatCompactInt(value: Int): String = when {
    value >= 1_000_000 -> String.format(Locale.US, "%.2fM", value / 1_000_000.0)
    value >= 10_000 -> String.format(Locale.US, "%.1fk", value / 1_000.0)
    else -> value.toString()
}
