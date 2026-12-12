package wtf.mahdi.glassesconnect.ui.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import wtf.mahdi.glassesconnect.ui.components.XIcon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.ai.AiSettings
import wtf.mahdi.glassesconnect.soul.CustomTtsFormat
import wtf.mahdi.glassesconnect.soul.ProviderPreset
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.SoulTtsProvider
import wtf.mahdi.glassesconnect.soul.VisionFallbackMode
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.ui.CollectMessages
import wtf.mahdi.glassesconnect.ui.ControllerViewModel
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.ChipRow
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.ListRow
import wtf.mahdi.glassesconnect.ui.components.LocalSnack
import wtf.mahdi.glassesconnect.ui.components.Pill
import wtf.mahdi.glassesconnect.ui.components.SectionLabel
import wtf.mahdi.glassesconnect.ui.components.Segmented
import wtf.mahdi.glassesconnect.ui.components.SwitchRow
import wtf.mahdi.glassesconnect.ui.components.Tone
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.components.XTextField
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.util.Locale
import kotlin.math.roundToInt

class AiSettingsViewModel(c: GlassesController) : ControllerViewModel(c) {
    val settings: StateFlow<AiSettings> = derive { it.aiSettings }
    val turns: StateFlow<Int> = c.aiHistory.turns.map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), c.aiHistory.turns.value.size)

    fun saveAll(ai: AiSettings, soul: SoulSettings) {
        val invalid = listOf(soul.llmApiKey, soul.visionApiKey, soul.asrApiKey, soul.mimoApiKey,
            soul.breezeBlueApiKey, soul.customTtsApiKey).any { key ->
            runCatching { SoulSettings.requestApiKey(key) }.isFailure
        }
        if (invalid) return message("API Key 格式无效，请检查是否粘贴了多条密钥或其他文字")
        c.setAiSettings(ai)
        c.setSoulSettings(soul)
        message("配置已保存并立即生效")
    }

    fun clearHistory() {
        c.resetChatContext(clearHistory = true)
        message("已清空对话历史")
    }
}

@Composable
fun AiSettingsScreen(speechOnly: Boolean = false, asrOnly: Boolean = false) {
    val controller = LocalController.current
    val vm = viewModel { AiSettingsViewModel(controller) }
    CollectMessages(vm)
    val savedAi by vm.settings.collectAsStateWithLifecycle()
    val soulUi by controller.soulUi.collectAsStateWithLifecycle()
    val savedSoul = soulUi.settings
    val turns by vm.turns.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    val snack = LocalSnack.current
    val c = Xiao.colors

    // ---- SoulSettings draft (streamlined v2: 2 LLMs, custom Vision, 4 TTS, zero Azure/Gateway/Gemini) ----
    var asrBaseUrl by rememberSaveable { mutableStateOf(savedSoul.asrBaseUrl) }
    var asrApiKey by rememberSaveable { mutableStateOf(savedSoul.asrApiKey) }
    var asrModel by rememberSaveable { mutableStateOf(savedSoul.asrModel) }
    var asrLanguage by rememberSaveable { mutableStateOf(savedSoul.asrLanguage) }

    var llmProviderId by rememberSaveable { mutableStateOf(savedSoul.llmProviderId) }
    var llmBaseUrl by rememberSaveable { mutableStateOf(savedSoul.llmBaseUrl) }
    var llmApiKey by rememberSaveable { mutableStateOf(savedSoul.llmApiKey) }
    var llmModel by rememberSaveable { mutableStateOf(savedSoul.llmModel) }
    var llmSupportsVision by rememberSaveable { mutableStateOf(savedSoul.llmSupportsVision) }

    var visionBaseUrl by rememberSaveable { mutableStateOf(savedSoul.visionBaseUrl) }
    var visionApiKey by rememberSaveable { mutableStateOf(savedSoul.visionApiKey) }
    var visionModel by rememberSaveable { mutableStateOf(savedSoul.visionModel) }
    var visionFallbackModeName by rememberSaveable { mutableStateOf(savedSoul.visionFallbackMode.name) }

    var ttsProviderName by rememberSaveable { mutableStateOf(savedSoul.ttsProvider.name) }
    var mimoApiKey by rememberSaveable { mutableStateOf(savedSoul.mimoApiKey) }
    var mimoVoice by rememberSaveable { mutableStateOf(savedSoul.mimoVoice) }
    var mimoStreamingPcm by rememberSaveable { mutableStateOf(savedSoul.mimoStreamingPcm) }
    var breezeBlueApiKey by rememberSaveable { mutableStateOf(savedSoul.breezeBlueApiKey) }
    var breezeBlueVoiceId by rememberSaveable { mutableStateOf(savedSoul.breezeBlueVoiceId) }
    var breezeBlueModelId by rememberSaveable { mutableStateOf(savedSoul.breezeBlueModelId) }
    var breezeBlueLanguage by rememberSaveable { mutableStateOf(savedSoul.breezeBlueLanguage) }
    var breezeBlueInstructions by rememberSaveable { mutableStateOf(savedSoul.breezeBlueInstructions) }
    var customTtsUrl by rememberSaveable { mutableStateOf(savedSoul.customTtsUrl) }
    var customTtsFormatName by rememberSaveable { mutableStateOf(savedSoul.customTtsFormat.name) }
    var customTtsApiKey by rememberSaveable { mutableStateOf(savedSoul.customTtsApiKey) }
    var customTtsModel by rememberSaveable { mutableStateOf(savedSoul.customTtsModel) }
    var customTtsVoice by rememberSaveable { mutableStateOf(savedSoul.customTtsVoice) }
    var customTtsRefAudio by rememberSaveable { mutableStateOf(savedSoul.customTtsRefAudio) }
    var customTtsExtraJson by rememberSaveable { mutableStateOf(savedSoul.customTtsExtraJson) }

    var memoryEnabled by rememberSaveable { mutableStateOf(savedSoul.memoryEnabled) }
    var memoryAutoExtract by rememberSaveable { mutableStateOf(savedSoul.memoryAutoExtract) }
    var weatherDefaultCity by rememberSaveable { mutableStateOf(savedSoul.weatherDefaultCity) }
    var webSearchTavilyKey by rememberSaveable { mutableStateOf(savedSoul.webSearchTavilyKey) }

    // ---- Shared glasses voice-interaction params ----
    var uploadCueEnabled by rememberSaveable { mutableStateOf(savedAi.uploadCueEnabled) }
    var vadEndSilenceMs by rememberSaveable { mutableIntStateOf(savedAi.vadEndSilenceMs) }
    var templeTapSendEnabled by rememberSaveable { mutableStateOf(savedAi.templeTapSendEnabled) }
    var continuousChatEnabled by rememberSaveable { mutableStateOf(savedAi.continuousChatEnabled) }
    var followUpTimeoutS by rememberSaveable { mutableIntStateOf(savedAi.followUpTimeoutS) }

    var confirmClear by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { controller.stopTtsPreview() } }

    val ttsProvider = SoulTtsProvider.fromName(ttsProviderName)
    val customTtsFormat = CustomTtsFormat.fromName(customTtsFormatName)
    val visionFallbackMode = VisionFallbackMode.fromName(visionFallbackModeName)

    fun withVoice(base: SoulSettings): SoulSettings = base.copy(
        ttsProvider = ttsProvider,
        mimoApiKey = mimoApiKey,
        mimoVoice = mimoVoice,
        mimoStreamingPcm = mimoStreamingPcm,
        breezeBlueApiKey = breezeBlueApiKey,
        breezeBlueVoiceId = breezeBlueVoiceId,
        breezeBlueModelId = breezeBlueModelId,
        breezeBlueLanguage = breezeBlueLanguage,
        breezeBlueInstructions = breezeBlueInstructions,
        customTtsUrl = customTtsUrl,
        customTtsFormat = customTtsFormat,
        customTtsApiKey = customTtsApiKey,
        customTtsModel = customTtsModel,
        customTtsVoice = customTtsVoice,
        customTtsRefAudio = customTtsRefAudio,
        customTtsExtraJson = customTtsExtraJson,
    )

    fun buildRawSoulDraft(): SoulSettings = if (speechOnly) withVoice(savedSoul) else withVoice(savedSoul.copy(
        asrBaseUrl = asrBaseUrl,
        asrApiKey = asrApiKey,
        asrModel = asrModel,
        asrLanguage = asrLanguage,
        llmProviderId = llmProviderId,
        llmBaseUrl = llmBaseUrl,
        llmApiKey = llmApiKey,
        llmModel = llmModel,
        llmSupportsVision = llmSupportsVision,
        visionBaseUrl = visionBaseUrl,
        visionApiKey = visionApiKey,
        visionModel = visionModel,
        visionFallbackMode = visionFallbackMode,
        memoryEnabled = memoryEnabled,
        memoryAutoExtract = memoryAutoExtract,
        weatherDefaultCity = weatherDefaultCity,
        webSearchTavilyKey = webSearchTavilyKey,
    ))

    fun buildSoulDraft(): SoulSettings = buildRawSoulDraft().sanitized()

    // An empty vision URL follows ASR or the LLM. Changing either can move an explicit vision key.
    fun editModelEndpoints(next: SoulSettings) {
        visionApiKey = SoulSettings.credentialAfterUrlEdit(
            buildSoulDraft().fallbackVisionBaseUrl, next.sanitized().fallbackVisionBaseUrl, visionApiKey,
        )
        visionBaseUrl = next.visionBaseUrl
        asrBaseUrl = next.asrBaseUrl
        asrApiKey = next.asrApiKey
        llmProviderId = next.llmProviderId
        llmBaseUrl = next.llmBaseUrl
        llmApiKey = next.llmApiKey
        llmModel = next.llmModel
        llmSupportsVision = next.llmSupportsVision
    }

    fun editAsrUrl(url: String) {
        editModelEndpoints(buildRawSoulDraft().copy(
            asrBaseUrl = url,
            asrApiKey = SoulSettings.credentialAfterUrlEdit(asrBaseUrl, url, asrApiKey),
        ))
    }

    fun editTtsUrl(url: String) {
        customTtsApiKey = SoulSettings.credentialAfterUrlEdit(customTtsUrl, url, customTtsApiKey)
        customTtsUrl = url
    }

    fun buildAiDraft(): AiSettings = savedAi.copy(
        uploadCueEnabled = uploadCueEnabled,
        vadEndSilenceMs = vadEndSilenceMs,
        templeTapSendEnabled = templeTapSendEnabled,
        continuousChatEnabled = continuousChatEnabled,
        followUpTimeoutS = followUpTimeoutS,
    )

    val soulDraft = buildSoulDraft()
    val aiDraft = if (speechOnly || asrOnly) savedAi else buildAiDraft()
    val hasChanges = (soulDraft != savedSoul) || (aiDraft != savedAi)
    val isDeepSeek = llmProviderId == SoulSettings.LLM_PROVIDER_DEEPSEEK

    val full = !speechOnly && !asrOnly
    var choosingVoice by rememberSaveable { mutableStateOf(false) }
    var choosingService by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        AppBar(when { speechOnly -> "语音合成"; asrOnly -> "语音识别"; else -> "镜灵大脑与声音" }, onBack = nav::back)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (full) {
                SectionLabel("主对话模型 (LLM)")
                Segmented(
                    options = listOf("DeepSeek", "兼容 OpenAI"),
                    selected = if (isDeepSeek) 0 else 1,
                    onSelect = { idx ->
                        val target = if (idx == 0) SoulSettings.LLM_PROVIDER_DEEPSEEK else SoulSettings.LLM_PROVIDER_OPENAI_COMPAT
                        editModelEndpoints(buildRawSoulDraft().switchLlmProvider(target))
                    },
                )
                if (isDeepSeek) {
                    val dsModels = listOf("deepseek-chat", "deepseek-reasoner")
                    ChipRow(dsModels, dsModels.indexOf(llmModel.trim())) { idx ->
                        llmModel = dsModels[idx]
                    }
                    Text(
                        "DeepSeek 国内直连且支持干饭账本余额查询，切换服务商域名会自动隔离清空旧密钥。",
                        Modifier.padding(horizontal = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = c.muted,
                    )
                } else {
                    Text(
                        "支持任意兼容 OpenAI /chat/completions 的服务（通义千问、硅基流动、Kimi、OpenAI 或本地 Ollama 等）。",
                        Modifier.padding(horizontal = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = c.muted,
                    )
                }
                XTextField(
                    value = llmBaseUrl,
                    onChange = { nextUrl ->
                        editModelEndpoints(buildRawSoulDraft().withLlmBaseUrlSafe(nextUrl))
                    },
                    label = "LLM Base URL",
                    mono = true,
                    placeholder = if (isDeepSeek) SoulSettings.DEFAULT_LLM_BASE_URL else "https://api.example.com/v1",
                    keyboardType = KeyboardType.Uri,
                )
                XTextField(llmApiKey, { llmApiKey = SoulSettings.cleanApiKey(it) }, "LLM API Key", mono = true, password = true)
                XTextField(
                    value = llmModel,
                    onChange = { llmModel = it },
                    label = "主模型名称",
                    mono = true,
                    placeholder = if (isDeepSeek) SoulSettings.DEFAULT_LLM_MODEL else "例如：qwen-plus / gpt-4o-mini",
                )
                ListGroup {
                    row {
                        SwitchRow(
                            title = "主模型原生支持识图",
                            subtitle = "DeepSeek 等纯文本主模型请保持关闭，拍照识图自动走下方自定义视觉模型",
                            checked = llmSupportsVision,
                            icon = R.drawable.ic_visibility,
                            onChange = { llmSupportsVision = it },
                        )
                    }
                }

                // 2. Vision Fallback (strictly custom when !llmSupportsVision)
                if (!llmSupportsVision) {
                    SectionLabel("视觉回退模型（自定义）")
                    Text(
                        soulDraft.visionReuseSourceLabel(),
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(c.surface2)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = c.accent,
                    )
                    XTextField(
                        value = visionBaseUrl,
                        onChange = { editModelEndpoints(buildRawSoulDraft().copy(visionBaseUrl = it)) },
                        label = "视觉 Base URL（留空自动复用同源 ASR/LLM 地址）",
                        mono = true,
                        placeholder = "https://api.siliconflow.cn/v1",
                        keyboardType = KeyboardType.Uri,
                    )
                    XTextField(
                        value = visionApiKey,
                        onChange = { visionApiKey = SoulSettings.cleanApiKey(it) },
                        label = "视觉 API Key（留空自动同源复用）",
                        mono = true,
                        password = true,
                    )
                    XTextField(
                        value = visionModel,
                        onChange = { visionModel = it },
                        label = "视觉模型名称",
                        mono = true,
                        placeholder = "例如：Qwen/Qwen2.5-VL-7B-Instruct",
                    )
                    val fbModes = listOf(
                        VisionFallbackMode.DIRECT_PERSONA to "人设直答（更快）",
                        VisionFallbackMode.DESCRIBE_THEN_PERSONA to "先识图再转述",
                    )
                    ChipRow(
                        fbModes.map { it.second },
                        fbModes.indexOfFirst { it.first == visionFallbackMode }.coerceAtLeast(0),
                    ) { idx -> visionFallbackModeName = fbModes[idx].first.name }
                }

            }
            if (!asrOnly) {
                if (full) SectionLabel("语音合成")
                val ttsOptions = listOf(
                    SoulTtsProvider.MIMO to "小米 MiMo",
                    SoulTtsProvider.BREEZEBLUE to "BreezeBlue",
                    SoulTtsProvider.CUSTOM_HTTP to "自定义 HTTP",
                    SoulTtsProvider.ANDROID_TTS to "系统 TTS",
                )
                val service = ttsOptions.first { it.first == ttsProvider }.second
                val isMimo = ttsProvider == SoulTtsProvider.MIMO
                Surface(shape = RoundedCornerShape(24.dp), color = c.accentSoft) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        XIcon(R.drawable.ic_graphic_eq, tint = c.accent, size = 30.dp)
                        Column(Modifier.weight(1f)) {
                            Text(if (isMimo) mimoVoice else service, style = MaterialTheme.typography.titleLarge)
                            Text(if (isMimo) "小米 MiMo · 官方音色" else "当前语音服务",
                                style = MaterialTheme.typography.bodySmall, color = c.muted)
                        }
                        XButton(if (soulUi.ttsTesting) "停止" else "试听", {
                            if (soulUi.ttsTesting) controller.stopTtsPreview() else controller.testSoulTtsDraft(buildSoulDraft())
                        })
                    }
                }
                SectionLabel("合成设置")
                ListGroup {
                    row { ListRow("语音服务", icon = R.drawable.ic_record_voice_over, value = service, onClick = { choosingService = true }) }
                    if (isMimo) row { ListRow("切换音色", icon = R.drawable.ic_graphic_eq, value = mimoVoice, onClick = { choosingVoice = true }) }
                }
                if (choosingService) XSheet({ choosingService = false }, "语音服务") {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ttsOptions.forEach { (provider, name) ->
                            ListRow(name, onClick = {
                                if (ttsProvider != provider) controller.stopTtsPreview()
                                ttsProviderName = provider.name
                                choosingService = false
                            }, trailing = { if (provider == ttsProvider) XIcon(R.drawable.ic_check, tint = c.accent) })
                        }
                    }
                }
                if (isMimo && choosingVoice) XSheet({ choosingVoice = false }, "切换音色") {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SectionLabel("小米官方音色")
                        SoulSettings.MIMO_PRESET_VOICES.forEach { name ->
                            ListRow(name, if (name == SoulSettings.DEFAULT_MIMO_VOICE) "默认音色" else null, onClick = {
                                if (name != mimoVoice) controller.stopTtsPreview()
                                mimoVoice = name
                                choosingVoice = false
                            }, trailing = { if (name == mimoVoice) XIcon(R.drawable.ic_check, tint = c.accent) })
                        }
                    }
                }
                when (ttsProvider) {
                    SoulTtsProvider.MIMO -> {
                        XTextField(mimoApiKey, { mimoApiKey = it }, "MiMo API Key", mono = true, password = true)
                        ListGroup {
                            row {
                                SwitchRow(
                                    title = "低延迟播放",
                                    subtitle = "对话时边合成边播放，按网络情况自动调整缓冲。关闭后按句播放。",
                                    checked = mimoStreamingPcm,
                                    icon = R.drawable.ic_bolt,
                                    onChange = { mimoStreamingPcm = it },
                                )
                            }
                        }
                    }
                    SoulTtsProvider.BREEZEBLUE -> {
                        XTextField(breezeBlueApiKey, { breezeBlueApiKey = it }, "BreezeBlue API Key (xi-api-key)", mono = true, password = true)
                        XTextField(breezeBlueVoiceId, { breezeBlueVoiceId = it }, "Voice ID", mono = true, placeholder = "填写你有权使用的音色 ID")
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            XTextField(breezeBlueModelId, { breezeBlueModelId = it }, "Model ID", modifier = Modifier.weight(1.4f), mono = true)
                            XTextField(breezeBlueLanguage, { breezeBlueLanguage = it }, "语言", modifier = Modifier.weight(0.6f), mono = true)
                        }
                        XTextField(breezeBlueInstructions, { breezeBlueInstructions = it }, "基础语气指令（可选，情绪引擎可动态叠加）", minLines = 2)
                        Text(
                            "用「试听」检查当前音色和语气，保存后应用到新回复。",
                            Modifier.padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = c.muted,
                        )
                    }
                    SoulTtsProvider.CUSTOM_HTTP -> {
                        val siliconFlowUrl = "https://api.siliconflow.cn/v1/audio/speech"
                        val isSiliconFlowTts = SoulSettings.normalizedUrlOrigin(customTtsUrl) ==
                            SoulSettings.normalizedUrlOrigin(siliconFlowUrl)
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Surface(
                                onClick = {
                                    customTtsFormatName = CustomTtsFormat.OPENAI_SPEECH.name
                                    editTtsUrl(siliconFlowUrl)
                                    customTtsModel = "FunAudioLLM/CosyVoice2-0.5B"
                                    if (!customTtsVoice.startsWith("FunAudioLLM/CosyVoice2-0.5B:")) {
                                        customTtsVoice = "FunAudioLLM/CosyVoice2-0.5B:diana"
                                    }
                                    // Leave blank keys to the TTS provider's same-origin lookup.
                                    snack("已填入硅基流动 CosyVoice2 国内低延迟预设")
                                },
                                shape = CircleShape,
                                color = if (isSiliconFlowTts) c.accentSoft else c.surface2,
                                border = BorderStroke(1.dp, if (isSiliconFlowTts) c.accent else c.line),
                            ) {
                                Text(
                                    "一键预设：硅基流动 CosyVoice2（国内低延迟）",
                                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (isSiliconFlowTts) c.accent else c.text,
                                )
                            }
                        }
                        if (isSiliconFlowTts) {
                            val sfVoices = listOf(
                                "FunAudioLLM/CosyVoice2-0.5B:diana" to "diana(欢快女)",
                                "FunAudioLLM/CosyVoice2-0.5B:claire" to "claire(温柔女)",
                                "FunAudioLLM/CosyVoice2-0.5B:anna" to "anna(沉稳女)",
                                "FunAudioLLM/CosyVoice2-0.5B:bella" to "bella(激情女)",
                                "FunAudioLLM/CosyVoice2-0.5B:alex" to "alex(沉稳男)",
                            )
                            Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                                ChipRow(
                                    sfVoices.map { it.second },
                                    sfVoices.indexOfFirst { it.first == customTtsVoice }.coerceAtLeast(0),
                                ) { idx -> customTtsVoice = sfVoices[idx].first }
                            }
                        }
                        val formats = listOf(
                            CustomTtsFormat.OPENAI_SPEECH to "OpenAI",
                            CustomTtsFormat.GPTSOVITS to "GPT-SoVITS",
                            CustomTtsFormat.FISH_SPEECH to "FishSpeech",
                            CustomTtsFormat.GENERIC_JSON to "Generic",
                        )
                        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                            ChipRow(
                                formats.map { it.second },
                                formats.indexOfFirst { it.first == customTtsFormat }.coerceAtLeast(0),
                            ) { idx -> customTtsFormatName = formats[idx].first.name }
                        }
                        XTextField(customTtsUrl, ::editTtsUrl, "自定义 TTS Endpoint URL", mono = true, keyboardType = KeyboardType.Uri)
                        XTextField(customTtsApiKey, { customTtsApiKey = it }, "API Key（留空且与 ASR/LLM 同源时自动复用）", mono = true, password = true)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            XTextField(customTtsModel, { customTtsModel = it }, "Model", modifier = Modifier.weight(1f), mono = true)
                            XTextField(customTtsVoice, { customTtsVoice = it }, "Voice", modifier = Modifier.weight(1f), mono = true)
                        }
                        XTextField(customTtsRefAudio, { customTtsRefAudio = it }, "参考音频路径/URL（可选）", mono = true)
                        XTextField(customTtsExtraJson, { customTtsExtraJson = it }, "额外 JSON 参数（可选）", mono = true, placeholder = """{"speed":1.05}""")
                    }
                    SoulTtsProvider.ANDROID_TTS -> {
                        Text(
                            "使用手机的系统语音引擎，无需 API Key。",
                            Modifier.padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = c.muted,
                        )
                    }
                }

            }
            if (!speechOnly) {
                SectionLabel("语音识别 (ASR · 戴眼镜说话时使用)")
                PresetChips(
                    presets = SoulSettings.ASR_PRESETS,
                    selectedUrl = asrBaseUrl,
                    selectedModel = asrModel,
                    onPick = { p ->
                        if (p.baseUrl.isNotBlank()) editAsrUrl(p.baseUrl)
                        if (p.model.isNotBlank()) asrModel = p.model
                    },
                )
                XTextField(asrBaseUrl, ::editAsrUrl, "ASR Base URL", mono = true, keyboardType = KeyboardType.Uri)
                XTextField(asrApiKey, { editModelEndpoints(buildRawSoulDraft().copy(asrApiKey = SoulSettings.cleanApiKey(it))) }, "ASR API Key", mono = true, password = true)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    XTextField(asrModel, { asrModel = it }, "ASR 模型", modifier = Modifier.weight(1.5f), mono = true)
                    XTextField(asrLanguage, { asrLanguage = it }, "语言", modifier = Modifier.weight(0.6f), mono = true)
                }
            }
            if (full) {
                // 5. Weather, Search & Memory
                SectionLabel("随身工具与长期记忆")
                XTextField(weatherDefaultCity, { weatherDefaultCity = it }, "默认天气城市（供早安与下雨带伞提醒）", placeholder = "例如：上海 / 北京 / 杭州")
                XTextField(webSearchTavilyKey, { webSearchTavilyKey = it }, "Tavily 搜索 Key（留空自动免费走 DuckDuckGo / 维基百科）", mono = true, password = true)
                ListGroup {
                    row {
                        SwitchRow(
                            title = "启用手机本地活记忆 & 视觉相册",
                            subtitle = "SQLite FTS4 中文召回 + user_profile.md 画像",
                            checked = memoryEnabled,
                            icon = R.drawable.ic_receipt_long,
                            onChange = { memoryEnabled = it },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "对话后异步自动提炼记忆",
                            subtitle = "后台静默去重沉淀偏好与事实，0 毫秒拖慢语音播报",
                            checked = memoryAutoExtract,
                            enabled = memoryEnabled,
                            icon = R.drawable.ic_auto_awesome,
                            onChange = { memoryAutoExtract = it },
                        )
                    }
                }

                // 7. Glasses Voice Interaction Controls (no dead streamingReplyEnabled switch!)
                SectionLabel("眼镜语音交互与录音体验")
                ListGroup {
                    row {
                        SwitchRow(
                            title = "截句上传提示音",
                            subtitle = "截句上传播 0.1 秒轻音确认，退出连续对话播柔和低音",
                            checked = uploadCueEnabled,
                            icon = R.drawable.ic_graphic_eq,
                            onChange = { uploadCueEnabled = it },
                        )
                    }
                    row {
                        val vadPresets = listOf(900, 1200, 1500)
                        SliderSettingRow(
                            title = "静音判停灵敏度",
                            subtitle = "说完话后静音多久自动截句发送（0.7s – 2.0s，默认 1.0s）",
                            valueText = String.format(Locale.US, "%.1fs", vadEndSilenceMs / 1000.0),
                            value = vadEndSilenceMs.toFloat(),
                            valueRange = AiSettings.MIN_VAD_END_SILENCE_MS.toFloat()..AiSettings.MAX_VAD_END_SILENCE_MS.toFloat(),
                            steps = 12,
                            onValueChange = { raw ->
                                vadEndSilenceMs = ((raw / 100f).roundToInt() * 100)
                                    .coerceIn(AiSettings.MIN_VAD_END_SILENCE_MS, AiSettings.MAX_VAD_END_SILENCE_MS)
                            },
                            presetLabels = listOf("0.9s", "1.2s", "1.5s"),
                            selectedPreset = vadPresets.indexOf(vadEndSilenceMs),
                            onSelectPreset = { vadEndSilenceMs = vadPresets[it] },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "录音中轻触镜腿立刻发送",
                            subtitle = "已录到说话内容时轻触镜腿直接发送，不再清空重录",
                            checked = templeTapSendEnabled,
                            icon = R.drawable.ic_touch_app,
                            onChange = { templeTapSendEnabled = it },
                        )
                    }
                    row {
                        SwitchRow(
                            title = "连续对话",
                            subtitle = "每轮回答结束后自动继续收音追问，免重复喊唤醒词",
                            checked = continuousChatEnabled,
                            icon = R.drawable.ic_mic,
                            onChange = { continuousChatEnabled = it },
                        )
                    }
                    if (continuousChatEnabled) {
                        row {
                            val followPresets = listOf(3, 5, 8)
                            SliderSettingRow(
                                title = "无声自动退出时长",
                                subtitle = "连续对话等待追问时，无声超过此时长自动静默退出（默认 5s）",
                                valueText = "${followUpTimeoutS}s",
                                value = followUpTimeoutS.toFloat(),
                                valueRange = AiSettings.MIN_FOLLOW_UP_TIMEOUT_S.toFloat()..AiSettings.MAX_FOLLOW_UP_TIMEOUT_S.toFloat(),
                                steps = 8,
                                onValueChange = { raw ->
                                    followUpTimeoutS = raw.roundToInt()
                                        .coerceIn(AiSettings.MIN_FOLLOW_UP_TIMEOUT_S, AiSettings.MAX_FOLLOW_UP_TIMEOUT_S)
                                },
                                presetLabels = listOf("3s", "5s", "8s"),
                                selectedPreset = followPresets.indexOf(followUpTimeoutS),
                                onSelectPreset = { followUpTimeoutS = followPresets[it] },
                            )
                        }
                    }
                }
            }
            XButton(
                text = if (full) "保存全部设置" else "保存设置",
                onClick = { vm.saveAll(aiDraft, soulDraft) },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                enabled = hasChanges,
                big = true,
            )

            if (full) SectionLabel("对话历史")
            if (full) ListGroup {
                row {
                    ListRow(
                        "清空对话历史",
                        "本机已保存 $turns / ${wtf.mahdi.glassesconnect.ai.AiHistory.MAX} 轮对话",
                        R.drawable.ic_delete_sweep,
                        enabled = turns > 0,
                        onClick = { confirmClear = true },
                    )
                }
            }
        }
    }

    if (confirmClear) {
        XSheet({ confirmClear = false }, "清空对话历史？") {
            Text(
                "将删除本机保存的全部 $turns 轮对话记录及对应临时聊天图片（不会删除长期记忆和视觉相册）。",
                style = MaterialTheme.typography.bodyMedium,
                color = c.muted,
            )
            XButton(
                "清空对话历史",
                { vm.clearHistory(); confirmClear = false },
                Modifier.fillMaxWidth(),
                tone = Tone.Stop,
                big = true,
            )
        }
    }
}

@Composable
private fun PresetChips(
    presets: List<ProviderPreset>,
    selectedUrl: String,
    selectedModel: String,
    onPick: (ProviderPreset) -> Unit,
) {
    val c = Xiao.colors
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        presets.forEach { p ->
            val selected = p.baseUrl.isNotBlank() &&
                SoulSettings.normalizeBaseUrl(selectedUrl).equals(SoulSettings.normalizeBaseUrl(p.baseUrl), ignoreCase = true) &&
                selectedModel.trim().equals(p.model.trim(), ignoreCase = true)
            Surface(
                onClick = { onPick(p) },
                shape = CircleShape,
                color = if (selected) c.text else c.surface,
                contentColor = if (selected) c.bg else c.text,
                border = if (selected) null else BorderStroke(1.dp, c.line),
            ) {
                Text(p.label, Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun SliderSettingRow(
    title: String,
    subtitle: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
    presetLabels: List<String>,
    selectedPreset: Int,
    onSelectPreset: (Int) -> Unit,
) {
    val c = Xiao.colors
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = c.text)
            Text(valueText, style = MaterialTheme.typography.titleSmall, color = c.accent)
        }
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = c.muted)
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = c.accent,
                activeTrackColor = c.accent,
                inactiveTrackColor = c.surface2,
                activeTickColor = c.onAccent,
                inactiveTickColor = c.line,
            ),
        )
        ChipRow(presetLabels, selectedPreset, onSelectPreset)
    }
}
