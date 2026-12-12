package wtf.mahdi.glassesconnect.ui.ai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.SoulUiState
import wtf.mahdi.glassesconnect.ai.AiTurn
import wtf.mahdi.glassesconnect.soul.StreamingChatDraft
import wtf.mahdi.glassesconnect.soul.pc.PendingPcConfirmation
import wtf.mahdi.glassesconnect.ui.CollectMessages
import wtf.mahdi.glassesconnect.ui.ControllerViewModel
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.Route
import wtf.mahdi.glassesconnect.ui.companion.MoodDetailSheet
import wtf.mahdi.glassesconnect.ui.companion.PersonaPickerSheet
import wtf.mahdi.glassesconnect.ui.companion.ProactiveStatusSheet
import wtf.mahdi.glassesconnect.ui.companion.RiceBowlSheet
import wtf.mahdi.glassesconnect.ui.companion.SoulStage
import wtf.mahdi.glassesconnect.ui.companion.SoulStageMode
import wtf.mahdi.glassesconnect.ui.companion.proactiveStatusColor
import androidx.activity.compose.BackHandler
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.LocalSnack
import wtf.mahdi.glassesconnect.ui.components.Pill
import wtf.mahdi.glassesconnect.ui.components.Tone
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.components.XIcon
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class AiState(
    val phase: String,
    val ready: Boolean = false,
    val connecting: Boolean = false,
    val wearLabel: String = "未连接",
    val battery: Int? = null,
)

class AiViewModel(c: GlassesController) : ControllerViewModel(c) {
    val state: StateFlow<AiState> = derive {
        AiState(
            phase = it.aiState,
            ready = it.ready,
            connecting = it.connecting,
            wearLabel = it.wearLabel,
            battery = it.battery,
        )
    }
    val turns: StateFlow<List<AiTurn>> = c.aiHistory.turns
    val soulUi: StateFlow<SoulUiState> = c.soulUi
    val streamingDraft: StateFlow<StreamingChatDraft?> = c.streamingDraft
    val isStreaming: StateFlow<Boolean> = c.streamingDraft
        .map { it != null }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), c.streamingDraft.value != null)

    fun stop() = c.stopAi()
}

@Composable
fun AiScreen(listState: LazyListState) {
    val controller = LocalController.current
    val vm = viewModel { AiViewModel(controller) }
    CollectMessages(vm)
    val st by vm.state.collectAsStateWithLifecycle()
    val turns by vm.turns.collectAsStateWithLifecycle()
    val playback by controller.phoneSpeech.collectAsStateWithLifecycle()
    val sending by vm.isStreaming.collectAsStateWithLifecycle()
    val hasChat = turns.isNotEmpty() || sending
    val soul by vm.soulUi.collectAsStateWithLifecycle()
    // NOTE: Do NOT collect vm.streamingDraft here so streaming token deltas NEVER recompose SoulStage!
    val inputText by controller.chatDraftText.collectAsStateWithLifecycle()
    val pendingPhotoPath by controller.chatDraftPhotoPath.collectAsStateWithLifecycle()
    val speakAloud by controller.chatSpeakAloud.collectAsStateWithLifecycle()

    val nav = LocalNav.current
    val snack = LocalSnack.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val c = Xiao.colors

    var pendingImageBytes by remember { mutableStateOf<ByteArray?>(null) }
    var stageCollapsed by rememberSaveable { mutableStateOf(false) }

    // 4 1-tap Companion Sheets
    var showPersonaSheet by rememberSaveable { mutableStateOf(false) }
    var showMoodSheet by rememberSaveable { mutableStateOf(false) }
    var showRiceSheet by rememberSaveable { mutableStateOf(false) }
    var showProactiveSheet by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { controller.refreshSoulData() }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching { decodeAndCompressImage(context, uri) }.fold(
                onSuccess = { bytes ->
                    if (bytes == null || bytes.isEmpty()) {
                        withContext(Dispatchers.Main) { snack("无法读取所选图片") }
                    } else {
                        val saved = controller.saveChatAttachmentImage(bytes, "jpg")
                        withContext(Dispatchers.Main) {
                            pendingImageBytes = bytes
                            controller.setChatDraftPhotoPath(saved.absolutePath)
                        }
                    }
                },
                onFailure = { e ->
                    withContext(Dispatchers.Main) { snack("读取图片失败：${e.message}") }
                },
            )
        }
    }

    LaunchedEffect(pendingPhotoPath) {
        val path = pendingPhotoPath
        if (path != null && pendingImageBytes == null) {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { File(path).takeIf { it.isFile }?.readBytes() }.getOrNull()
            }
            if (loaded != null && loaded.isNotEmpty()) {
                pendingImageBytes = loaded
            } else {
                controller.setChatDraftPhotoPath(null)
            }
        } else if (path == null && pendingImageBytes != null) {
            pendingImageBytes = null
        }
    }

    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    val canExpand = soul.activePersona.moodEnabled && soul.pendingConfirmations.isEmpty() && pendingPhotoPath == null && !sending
    LaunchedEffect(sending) { if (sending) stageCollapsed = true }
    BackHandler(enabled = canExpand && stageCollapsed && !imeVisible) { stageCollapsed = false }
    val stageMode = when {
        imeVisible -> SoulStageMode.MINIMAL
        !canExpand || stageCollapsed -> SoulStageMode.COMPACT
        else -> SoulStageMode.EXPANDED
    }
    val expanded = stageMode == SoulStageMode.EXPANDED

    val nearBottomPx = with(density) { 48.dp.roundToPx() }
    val isNearBottom by remember(listState, nearBottomPx) {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset <= nearBottomPx
        }
    }

    val personaMap = remember(soul.personas) { soul.personas.associateBy { it.id } }
    val newestFirst = remember(turns) { turns.asReversed() }
    val target by controller.historyTarget.collectAsStateWithLifecycle()
    LaunchedEffect(target, expanded, newestFirst) {
        val time = target ?: return@LaunchedEffect
        stageCollapsed = true
        if (!expanded) {
            val index = newestFirst.indexOfFirst { it.time == time }
            if (index >= 0) listState.scrollToItem(index + 1)
            controller.openHistoryAt(null)
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        SoulStage(
            persona = soul.activePersona,
            affect = soul.affect,
            riceBowls = soul.dailyUsage.riceBowls,
            fishInteractionCount = soul.fishInteractionCount,
            fishMoodToast = soul.fishMoodToast,
            phase = when {
                st.phase != "Idle" -> st.phase
                playback != null -> "Speaking"
                sending -> "Thinking"
                else -> "Idle"
            },
            wearLabel = if (st.connecting) "连接中" else st.wearLabel,
            glassesBattery = st.battery.takeIf { st.ready },
            mode = stageMode,
            onToggleExpand = {
                when {
                    imeVisible -> keyboard?.hide()
                    !canExpand -> snack("请先处理当前消息")
                    else -> stageCollapsed = !stageCollapsed
                }
            },
            onReset = { controller.resetChatContext(clearHistory = false) },
            onSettings = { nav.go(Route.More) },
            modifier = if (expanded) Modifier.weight(1f) else Modifier,
            onPickPersona = { showPersonaSheet = true },
            onOpenMoodDetail = { showMoodSheet = true },
            onOpenDevice = { nav.go(Route.Device) },
            onTouchFish = { controller.touchFishInteraction() },
            onStopVoice = vm::stop,
        ) {
            CompanionStatusStrip(
                soul = soul,
                onOpenRiceBowl = { showRiceSheet = true },
                onOpenProactive = { showProactiveSheet = true },
                onOpenPcSettings = { nav.go(Route.AiSettings) },
            )
        }

        // Sticky Pending High-Risk PC Confirmations (always pinned, never hidden when stage collapses)
        if (soul.pendingConfirmations.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = if (imeVisible) 122.dp else 240.dp)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                soul.pendingConfirmations.forEach { conf ->
                    PendingConfirmationBanner(
                        conf = conf,
                        onApprove = { controller.approvePcConfirmation(conf.actionId) },
                        onReject = { controller.rejectPcConfirmation(conf.actionId) },
                    )
                }
            }
        }

        // Unified visual chat timeline + floating "回到最新" pill
        if (!expanded) Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                reverseLayout = hasChat,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Top),
            ) {
                // Index zero stays at the bottom as the streamed answer grows. Keyed history
                // stays anchored while reading older turns, without a scroll animation per token.
                item(key = "streaming_draft_slot") {
                    StreamingDraftSlot(
                        streamingDraftFlow = vm.streamingDraft,
                        latestTurn = turns.lastOrNull(),
                        personaName = soul.activePersona.name,
                        onPhoto = { nav.go(Route.AiPhoto(it)) },
                    )
                }

                itemsIndexed(newestFirst, key = { idx, t -> "${turns.lastIndex - idx}_${t.time}_${t.session}_${t.source}" }) { _, turn ->
                    val personaName = personaMap[turn.personaId]?.name
                        ?: soul.activePersona.name.ifBlank { "镜灵" }
                    ChatTurnItem(
                        turn = turn,
                        personaName = personaName,
                        onPhoto = { nav.go(Route.AiPhoto(it)) },
                        onGallery = { nav.go(Route.Gallery) },
                        onRetry = {
                            if (sending) snack("请先结束当前回复")
                            else if (turn.photo != null && File(turn.photo).isFile) {
                                if (inputText.isNotBlank() || pendingPhotoPath != null) snack("请先处理当前草稿")
                                else {
                                    controller.setChatDraftText(turn.question)
                                    controller.setChatDraftPhotoPath(turn.photo)
                                }
                            } else if (turn.photo != null) snack("图片文件已失效，请重新选择照片")
                            else if (st.ready) controller.askGlassesCamera(turn.question)
                            else snack("请先连接眼镜")
                        },
                        onCopy = {
                            copyTextToClipboard(context, turn.answer)
                            snack("已复制回复内容")
                        },
                        onReplay = {
                            controller.replayChatAloud(turn.answer)
                            snack("正在朗读回复…")
                        },
                    )
                }

                if (!soul.settings.isStandaloneReady) {
                    item(key = "setup_cta") {
                        SetupCtaCard(
                            llmReady = soul.settings.isLlmConfigured,
                            asrReady = soul.settings.isAsrConfigured,
                            onSetup = { nav.go(Route.AiSettings) },
                        )
                    }
                }
                if (!hasChat) {
                    item(key = "empty_chat") {
                        EmptyChatGuideCard(
                            personaName = soul.activePersona.name,
                            glassesConnected = st.ready,
                            onOpenMemory = { nav.go(Route.SoulMemory) },
                            onOpenPersona = { showPersonaSheet = true },
                        )
                    }
                }
            }

            // Floating "回到最新" pill when scrolled up away from latest turns
            androidx.compose.animation.AnimatedVisibility(
                visible = hasChat && !isNearBottom,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp),
            ) {
                Surface(
                    onClick = {
                        scope.launch { listState.animateScrollToItem(0) }
                    },
                    shape = CircleShape,
                    color = c.surface,
                    border = BorderStroke(1.dp, c.accent.copy(alpha = 0.6f)),
                    shadowElevation = 4.dp,
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text("回到最新", style = MaterialTheme.typography.labelMedium, color = c.accent)
                    }
                }
            }
        }

        // Bottom persistent phone chat input bar (drafts survive tab switches)
        wtf.mahdi.glassesconnect.soul.companion.SightPanel(controller)
        PhoneChatInputBar(
            inputText = inputText,
            onInputChange = controller::setChatDraftText,
            personaName = soul.activePersona.name,
            speakAloud = speakAloud,
            onToggleSpeakAloud = { controller.setChatSpeakAloud(!speakAloud) },
            pendingPhotoPath = pendingPhotoPath,
            onAttachImage = { imagePicker.launch("image/*") },
            onClearImage = {
                controller.setChatDraftPhotoPath(null)
                pendingImageBytes = null
            },
            sending = sending || playback != null || st.phase != "Idle",
            onSend = {
                val text = inputText.trim()
                val bytes = pendingImageBytes
                val path = pendingPhotoPath
                if (path != null && bytes == null) {
                    snack("图片正在加载，请稍后发送")
                    return@PhoneChatInputBar
                }
                if (text.isEmpty() && bytes == null) return@PhoneChatInputBar
                if (!soul.settings.isLlmConfigured && bytes == null && controller.sight.recent()==null &&
                    controller.sight.draft.value==null && wtf.mahdi.glassesconnect.soul.companion.SightRules.query(text).isNullOrBlank()) {
                    snack("请先在设置中配置主对话模型 API Key")
                    nav.go(Route.AiSettings)
                    return@PhoneChatInputBar
                }
                stageCollapsed = true
                keyboard?.hide()
                controller.sendPhoneChat(
                    text = text.ifEmpty { "帮我看看这张图" },
                    imageBytes = bytes,
                    photoPath = path,
                    speakAloud = speakAloud,
                )
                controller.setChatDraftText("")
                controller.setChatDraftPhotoPath(null)
                pendingImageBytes = null
                scope.launch { listState.scrollToItem(0) }
            },
        )
    }

    // ---- 4 1-tap Companion Bottom Sheets ----
    if (showPersonaSheet) {
        PersonaPickerSheet(
            personas = soul.personas,
            activePersonaId = soul.activePersona.id,
            onSelect = { p ->
                controller.activatePersona(p.id)
                snack("已切换人格：${p.name}")
                showPersonaSheet = false
            },
            onManagePersonas = {
                showPersonaSheet = false
                nav.go(Route.SoulPersona)
            },
            onDismiss = { showPersonaSheet = false },
        )
    }

    if (showMoodSheet) {
        MoodDetailSheet(
            personaName = soul.activePersona.name,
            affect = soul.affect,
            emotionEnabled = soul.settings.emotionEnabled,
            emotionDrivesTts = soul.settings.emotionDrivesTts,
            onOpenSettings = {
                showMoodSheet = false
                nav.go(Route.SoulPersona)
            },
            onDismiss = { showMoodSheet = false },
        )
    }

    if (showRiceSheet) {
        RiceBowlSheet(
            personaName = soul.activePersona.name,
            daily = soul.dailyUsage,
            monthly = soul.monthlyUsage,
            tokensPerBowl = soul.settings.tokensPerRiceBowl,
            balance = soul.balance,
            llmBaseUrl = soul.settings.llmBaseUrl,
            onRefreshBalance = { controller.refreshBalance() },
            onOpenSettings = {
                showRiceSheet = false
                nav.go(Route.SoulPersona)
            },
            onDismiss = { showRiceSheet = false },
        )
    }

    if (showProactiveSheet) {
        ProactiveStatusSheet(
            personaName = soul.activePersona.name,
            status = soul.proactiveUiStatus,
            statusLabel = soul.proactiveStatusLabel,
            statusHint = soul.proactiveStatusHint,
            requireWear = soul.settings.requireWearForProactive,
            dndStartHour = soul.settings.dndStartHour,
            dndEndHour = soul.settings.dndEndHour,
            todayLogsCount = soul.proactiveLogs.size,
            onResume = {
                controller.resumeProactive()
                showProactiveSheet = false
            },
            onSnoozeToday = {
                controller.snoozeProactiveToday()
                showProactiveSheet = false
            },
            onPreviewGreeting = {
                controller.triggerProactivePreview()
                showProactiveSheet = false
            },
            onOpenSettings = {
                showProactiveSheet = false
                nav.go(Route.SoulPersona)
            },
            onDismiss = { showProactiveSheet = false },
        )
    }
}

/**
 * Isolated collector for high-frequency streaming chat tokens so [SoulStage] never recomposes.
 */
@Composable
private fun StreamingDraftSlot(
    streamingDraftFlow: StateFlow<StreamingChatDraft?>,
    latestTurn: AiTurn?,
    personaName: String,
    onPhoto: (String) -> Unit,
) {
    val draft by streamingDraftFlow.collectAsStateWithLifecycle()
    val current = draft ?: return
    // History and draft are collected separately. During handoff show just the saved row.
    if (latestTurn?.time == current.startedAtMs && latestTurn.source == current.source) return
    StreamingDraftItem(draft = current, personaName = personaName, onPhoto = onPhoto)
}

@Composable
private fun CompanionStatusStrip(
    soul: SoulUiState,
    onOpenRiceBowl: () -> Unit,
    onOpenProactive: () -> Unit,
    onOpenPcSettings: () -> Unit,
) {
    val c = Xiao.colors
    val bowlsText = String.format(Locale.US, "%.1f", soul.dailyUsage.riceBowls)
    val proactiveDot = proactiveStatusColor(soul.proactiveUiStatus, c)

    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Warm-gold rice bowl pill (1-tap -> RiceBowlSheet)
        Surface(
            onClick = onOpenRiceBowl,
            shape = CircleShape,
            color = c.warmGoldSoft,
            border = BorderStroke(1.dp, c.warmGold.copy(alpha = 0.45f)),
        ) {
            Text(
                "干饭  ·  $bowlsText 碗  ›",
                Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium,
                color = c.warmGold,
                maxLines = 1,
            )
        }

        // Proactive companion runtime status pill (1-tap -> ProactiveStatusSheet)
        Surface(
            onClick = onOpenProactive,
            shape = CircleShape,
            color = c.surface2,
            border = BorderStroke(1.dp, c.line),
        ) {
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(proactiveDot))
                Text(
                    "${soul.proactiveStatusLabel} ›",
                    style = MaterialTheme.typography.labelMedium,
                    color = c.text,
                    maxLines = 1,
                )
            }
        }

        // PC online pill: ONLY shown when user actually configured optional PC plugin
        if (soul.settings.isPcPluginConfigured) {
            Surface(
                onClick = onOpenPcSettings,
                shape = CircleShape,
                color = c.surface2,
                border = BorderStroke(1.dp, c.line),
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(if (soul.pcConnected) c.ok else c.warn))
                    Text(
                        if (soul.pcConnected) "PC 在线" else "PC 离线",
                        style = MaterialTheme.typography.labelMedium,
                        color = c.text,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun PendingConfirmationBanner(
    conf: PendingPcConfirmation,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val c = Xiao.colors
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(c.recSoft)
            .border(1.dp, c.warn.copy(alpha = 0.6f), RoundedCornerShape(18.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            XIcon(R.drawable.ic_lock, tint = c.warn, size = 18.dp)
            Text("待确认高危 PC 操作 · ${conf.toolName}", style = MaterialTheme.typography.titleSmall, color = c.text)
        }
        Text(conf.summaryZh.ifBlank { "电脑端请求执行敏感操作，请确认后继续。" }, style = MaterialTheme.typography.bodySmall, color = c.text)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            XButton("批准执行", onApprove, Modifier.weight(1f), icon = R.drawable.ic_check, tone = Tone.Accent)
            XButton("拒绝", onReject, Modifier.weight(1f), icon = R.drawable.ic_close, tone = Tone.Stop)
        }
    }
}

@Composable
private fun SetupCtaCard(llmReady: Boolean, asrReady: Boolean, onSetup: () -> Unit) {
    val c = Xiao.colors
    val hint = when {
        !llmReady && !asrReady -> "填入 DeepSeek 或兼容 OpenAI API Key 即可马上打字养鱼；补填免费语音识别 Key 即可戴眼镜语音聊天。"
        !asrReady -> "主对话模型已就绪，手机打字聊天可直接用！补填 ASR 语音识别 Key 后即可使用眼镜语音收音。"
        else -> "补填主对话 LLM API Key 后即可开启手机直连对话。"
    }
    XCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            XIcon(R.drawable.ic_key, tint = c.accent, size = 24.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (llmReady) "补全眼镜语音配置" else "30 秒开启手机直连养鱼", style = MaterialTheme.typography.titleSmall)
                Text(hint, style = MaterialTheme.typography.bodySmall, color = c.muted)
            }
            XButton("去配置", onSetup)
        }
    }
}

@Composable
private fun EmptyChatGuideCard(
    personaName: String,
    glassesConnected: Boolean,
    onOpenMemory: () -> Unit,
    onOpenPersona: () -> Unit,
) {
    val c = Xiao.colors
    XCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("你好，我是 $personaName", style = MaterialTheme.typography.titleMedium)
            Text(
                if (glassesConnected) {
                    "眼镜已连接！轻触镜腿随时语音聊天，或直接在下方打字、发图，双方共享同一份记忆与上下文。"
                } else {
                    "没戴眼镜也能直接在下方打字、发图聊天和调工具；点上面的大肥鱼还能摸鱼互动哦。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = c.muted,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                XButton("查看回忆", onOpenMemory, icon = R.drawable.ic_receipt_long, tone = Tone.Ghost)
                XButton("切换人格", onOpenPersona, icon = R.drawable.ic_auto_awesome, tone = Tone.Ghost)
            }
        }
    }
}

@Composable
private fun ChatTurnItem(
    turn: AiTurn,
    personaName: String,
    onPhoto: (String) -> Unit,
    onGallery: () -> Unit,
    onRetry: () -> Unit,
    onCopy: () -> Unit,
    onReplay: () -> Unit,
) {
    val c = Xiao.colors
    val timeLabel = remember(turn.time) { formatTurnTime(turn.time) }
    val sourceLabel = when (turn.source) {
        AiTurn.SOURCE_TEXT -> "手机打字"
        AiTurn.SOURCE_PROACTIVE -> "主动陪伴"
        else -> "眼镜语音"
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // User bubble (right-aligned) for non-proactive turns
        if (turn.source != AiTurn.SOURCE_PROACTIVE && (turn.question.isNotBlank() || turn.photo != null)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(end = 6.dp, bottom = 3.dp),
                ) {
                    Text(sourceLabel, style = MaterialTheme.typography.labelSmall, color = c.accent)
                    Text(timeLabel, style = MaterialTheme.typography.labelSmall, color = c.muted)
                }
                Column(
                    Modifier
                        .widthIn(max = 310.dp)
                        .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 4.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                        .background(c.accent)
                        .padding(horizontal = 13.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    turn.photo?.takeIf { File(it).exists() }?.let { path ->
                        AsyncImage(
                            model = File(path),
                            contentDescription = "对话图片",
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(role = Role.Image) { onPhoto(path) },
                            contentScale = ContentScale.Crop,
                        )
                    }
                    if (turn.question.isNotBlank()) {
                        Text(turn.question, style = MaterialTheme.typography.bodyLarge, color = c.onAccent)
                    }
                }
            }
        }

        // Assistant bubble (left-aligned)
        if (turn.answer.isNotBlank() || turn.error != null || turn.captured || turn.visualMemorySaved) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 6.dp, bottom = 3.dp),
                ) {
                    Text(
                        if (turn.source == AiTurn.SOURCE_PROACTIVE) "$personaName · 主动陪伴" else personaName,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (turn.source == AiTurn.SOURCE_PROACTIVE) c.warmGold else c.muted,
                    )
                    Text(timeLabel, style = MaterialTheme.typography.labelSmall, color = c.muted)
                }
                Column(
                    Modifier
                        .widthIn(max = 320.dp)
                        .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                        .background(c.surface)
                        .border(1.dp, c.line, RoundedCornerShape(topStart = 4.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                        .padding(horizontal = 13.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (turn.toolSummary.isNotBlank() || turn.visualMemorySaved) {
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (turn.toolSummary.isNotBlank()) {
                                Pill("工具: ${turn.toolSummary}", icon = R.drawable.ic_bolt, fg = c.accent, bg = c.accentSoft)
                            }
                            if (turn.visualMemorySaved) {
                                Pill("已存入视觉记忆", icon = R.drawable.ic_visibility, fg = c.ok, bg = c.surface2)
                            }
                        }
                    }
                    if (turn.answer.isNotBlank()) {
                        Text(turn.answer, style = MaterialTheme.typography.bodyLarge, color = c.text)
                    }
                    if (turn.captured) {
                        Row(Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onGallery)) {
                            Pill("已保存高清照片 · 打开眼镜相册", icon = R.drawable.ic_photo_camera, fg = c.accent, bg = c.accentSoft)
                        }
                    }
                    turn.error?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = c.rec)
                        if (turn.photo != null || it == "眼镜未返回照片") {
                            CompactAction(if (turn.photo != null) "重试 · 放回输入框" else "重新拍照提问", R.drawable.ic_refresh, onRetry)
                        }
                    }
                    if (turn.answer.isNotBlank()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            CompactAction("复制", R.drawable.ic_content_copy, onCopy)
                            CompactAction("朗读", R.drawable.ic_record_voice_over, onReplay)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamingDraftItem(
    draft: StreamingChatDraft,
    personaName: String,
    onPhoto: (String) -> Unit,
) {
    val c = Xiao.colors
    val sourceLabel = if (draft.source == AiTurn.SOURCE_TEXT) "手机打字" else "眼镜语音"

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (draft.userText.isNotBlank() || draft.photoPath != null) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                Text("$sourceLabel · 发送中", Modifier.padding(end = 6.dp, bottom = 3.dp), style = MaterialTheme.typography.labelSmall, color = c.accent)
                Column(
                    Modifier
                        .widthIn(max = 310.dp)
                        .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 4.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                        .background(c.accent)
                        .padding(horizontal = 13.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    draft.photoPath?.takeIf { File(it).exists() }?.let { path ->
                        AsyncImage(
                            model = File(path),
                            contentDescription = "发送的图片",
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(150.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(role = Role.Image) { onPhoto(path) },
                            contentScale = ContentScale.Crop,
                        )
                    }
                    if (draft.userText.isNotBlank()) {
                        Text(draft.userText, style = MaterialTheme.typography.bodyLarge, color = c.onAccent)
                    }
                }
            }
        }

        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
            val progress = when {
                draft.awaitingPhoto -> "等待眼镜传回照片"
                draft.photoPath != null && draft.partialAnswer.isBlank() -> "正在识图"
                else -> "正在回复"
            }
            Text("$personaName · $progress", Modifier.padding(start = 6.dp, bottom = 3.dp), style = MaterialTheme.typography.labelSmall, color = c.accent)
            Column(
                Modifier
                    .widthIn(max = 320.dp)
                    .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                    .background(c.surface)
                    .border(1.dp, c.accent.copy(alpha = 0.5f), RoundedCornerShape(topStart = 4.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                    .padding(horizontal = 13.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (draft.activeTool.isNotBlank()) {
                    Pill("调用工具：${draft.activeTool}", icon = R.drawable.ic_bolt, fg = c.accent, bg = c.accentSoft)
                }
                val liveText = when {
                    draft.partialAnswer.isNotBlank() -> "${draft.partialAnswer}▍"
                    draft.awaitingPhoto -> "正在拍摄和传输…"
                    draft.photoPath != null -> "已收到图片，正在分析画面…"
                    else -> "正在思考…"
                }
                Text(liveText, style = MaterialTheme.typography.bodyLarge, color = if (draft.partialAnswer.isBlank()) c.muted else c.text)
            }
        }
    }
}

@Composable
private fun CompactAction(label: String, icon: Int, onClick: () -> Unit) {
    val c = Xiao.colors
    Row(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        XIcon(icon, size = 14.dp, tint = c.muted)
        Text(label, style = MaterialTheme.typography.labelSmall, color = c.muted)
    }
}

@Composable
private fun PhoneChatInputBar(
    inputText: String,
    onInputChange: (String) -> Unit,
    personaName: String,
    speakAloud: Boolean,
    onToggleSpeakAloud: () -> Unit,
    pendingPhotoPath: String?,
    onAttachImage: () -> Unit,
    onClearImage: () -> Unit,
    sending: Boolean,
    onSend: () -> Unit,
) {
    val c = Xiao.colors
    val notify = LocalSnack.current
    Column(Modifier.fillMaxWidth().background(c.surface)) {

        // Optional removable attached image preview chip
        pendingPhotoPath?.takeIf { File(it).exists() }?.let { path ->
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AsyncImage(
                    model = File(path),
                    contentDescription = "待发送图片预览",
                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Crop,
                )
                Box(Modifier.weight(1f)) {
                    wtf.mahdi.glassesconnect.soul.companion.SightChips(onInputChange)
                }
                IconBtn(R.drawable.ic_close, "移除图片", onClearImage, tint = c.muted)
            }
        }

        // Text input + image attach + send button
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconBtn(
                id = R.drawable.ic_photo_library,
                description = "选择图片",
                onClick = onAttachImage,
                enabled = !sending,
                tint = c.muted,
            )
            IconBtn(R.drawable.ic_record_voice_over, if (speakAloud) "关闭文字回复播报" else "开启文字回复播报",
                onClick = { onToggleSpeakAloud(); notify(if (speakAloud) "已关闭文字回复播报" else "已开启文字回复播报") },
                tint = if (speakAloud) c.accent else c.muted)
            OutlinedTextField(
                value = inputText,
                onValueChange = onInputChange,
                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                placeholder = {
                    Text(
                        "和$personaName 聊聊…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                maxLines = 4,
                shape = RoundedCornerShape(22.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = c.surface2,
                    unfocusedContainerColor = c.surface2,
                    focusedBorderColor = c.accent,
                    unfocusedBorderColor = c.line,
                    cursorColor = c.accent,
                ),
            )
            val canSend = !sending && (inputText.isNotBlank() || pendingPhotoPath != null)
            Surface(onClick = onSend, enabled = canSend, shape = CircleShape, color = if (canSend) c.accent else c.surface2,
                modifier = Modifier.padding(start = 6.dp).size(48.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    XIcon(R.drawable.ic_play_arrow_fill, description = "发送", tint = if (canSend) c.onAccent else c.muted)
                }
            }
        }
    }
}

private fun formatTurnTime(time: Long): String {
    val dayKey = { t: Long ->
        Calendar.getInstance().apply { timeInMillis = t }
            .let { it.get(Calendar.YEAR) * 1000 + it.get(Calendar.DAY_OF_YEAR) }
    }
    val clock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(time))
    return when (dayKey(System.currentTimeMillis()) - dayKey(time)) {
        0 -> clock
        1 -> "昨天 $clock"
        else -> SimpleDateFormat("M/d HH:mm", Locale.getDefault()).format(Date(time))
    }
}

private fun copyTextToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("GlassSoul", text))
}

private fun decodeAndCompressImage(context: Context, uri: Uri): ByteArray? {
    val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
    if (raw.isEmpty()) return null
    val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return raw.takeIf { it.size <= 4_000_000 }
    val maxDim = 1024
    val scale = minOf(1f, maxDim.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
    val target = if (scale < 0.99f) {
        Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * scale).toInt().coerceAtLeast(1),
            (bmp.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    } else {
        bmp
    }
    return ByteArrayOutputStream().use { out ->
        target.compress(Bitmap.CompressFormat.JPEG, 85, out)
        if (target !== bmp) target.recycle()
        bmp.recycle()
        out.toByteArray()
    }
}
