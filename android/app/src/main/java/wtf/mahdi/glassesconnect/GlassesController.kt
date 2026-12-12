package wtf.mahdi.glassesconnect

import wtf.mahdi.glassesconnect.soul.companion.*

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import wtf.mahdi.glassesconnect.bluetooth.SppLink
import wtf.mahdi.glassesconnect.ai.AiAssistant
import wtf.mahdi.glassesconnect.cloud.XiaomiCloud
import wtf.mahdi.glassesconnect.protocol.GlassesCommands
import wtf.mahdi.glassesconnect.protocol.GlassesEvents
import wtf.mahdi.glassesconnect.protocol.GlassesSettings
import wtf.mahdi.glassesconnect.protocol.MassFileReceiver
import wtf.mahdi.glassesconnect.protocol.Proto
import wtf.mahdi.glassesconnect.protocol.WearSession
import wtf.mahdi.glassesconnect.soul.LatencySummary
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.SoulTtsProvider
import wtf.mahdi.glassesconnect.soul.StandaloneBrain
import wtf.mahdi.glassesconnect.soul.StreamingChatDraft
import wtf.mahdi.glassesconnect.soul.asr.OpenAiCompatAsrProvider
import wtf.mahdi.glassesconnect.soul.emotion.AffectEngine
import wtf.mahdi.glassesconnect.soul.emotion.AffectState
import wtf.mahdi.glassesconnect.soul.llm.OpenAiCompatClient
import wtf.mahdi.glassesconnect.soul.memory.DefaultPersonas
import wtf.mahdi.glassesconnect.soul.memory.DiaryEntryRecord
import wtf.mahdi.glassesconnect.soul.memory.FlashNoteRecord
import wtf.mahdi.glassesconnect.soul.memory.MarkdownMemoryMerger
import wtf.mahdi.glassesconnect.soul.memory.MemoryExtractor
import wtf.mahdi.glassesconnect.soul.memory.MemoryRecord
import wtf.mahdi.glassesconnect.soul.memory.NightlyConsolidator
import wtf.mahdi.glassesconnect.soul.memory.PersonaRecord
import wtf.mahdi.glassesconnect.soul.memory.ProactiveLogRecord
import wtf.mahdi.glassesconnect.soul.memory.PromptContextBuilder
import wtf.mahdi.glassesconnect.soul.memory.ReminderRecord
import wtf.mahdi.glassesconnect.soul.memory.SharedPrefsDreamDeliveryStore
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.soul.memory.TodoRecord
import wtf.mahdi.glassesconnect.soul.memory.VisualMemoryRecord
import wtf.mahdi.glassesconnect.soul.pc.DiscoveredPcHost
import wtf.mahdi.glassesconnect.soul.pc.PairingPayload
import wtf.mahdi.glassesconnect.soul.pc.PcCapabilities
import wtf.mahdi.glassesconnect.soul.pc.PcMdnsDiscovery
import wtf.mahdi.glassesconnect.soul.pc.PcPluginClient
import wtf.mahdi.glassesconnect.soul.pc.PendingPcConfirmation
import wtf.mahdi.glassesconnect.soul.pc.PendingPcConfirmationStore
import wtf.mahdi.glassesconnect.soul.pc.SyncEngine
import wtf.mahdi.glassesconnect.soul.pc.SyncStatus
import wtf.mahdi.glassesconnect.soul.tts.Ipv4FirstDns
import wtf.mahdi.glassesconnect.soul.pc.parsePairingQr
import wtf.mahdi.glassesconnect.soul.proactive.AndroidAudioRouteInspector
import wtf.mahdi.glassesconnect.soul.proactive.NightlyDiaryInputs
import wtf.mahdi.glassesconnect.soul.proactive.PcJobNotice
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveEnvironment
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveGuard
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveManager
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveUiStatus
import wtf.mahdi.glassesconnect.soul.tools.ChineseTimeParser
import wtf.mahdi.glassesconnect.soul.tools.PhoneToolbox
import wtf.mahdi.glassesconnect.soul.tools.RemoteToolBridge
import wtf.mahdi.glassesconnect.soul.usage.BalanceChecker
import wtf.mahdi.glassesconnect.soul.usage.BalanceResult
import wtf.mahdi.glassesconnect.soul.usage.DailyUsageSummary
import wtf.mahdi.glassesconnect.soul.usage.JsonFileUsageStore
import wtf.mahdi.glassesconnect.soul.usage.UsageLedger
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

data class PairedDevice(val address: String, val name: String)

data class UiState(
    val paired: List<PairedDevice> = emptyList(),
    val address: String = "",
    val token: String = "",
    val aiSettings: wtf.mahdi.glassesconnect.ai.AiSettings = wtf.mahdi.glassesconnect.ai.AiSettings(),
    val state: String = "未连接",
    val ready: Boolean = false,
    val connecting: Boolean = false,
    /** Master glasses takeover switch (backed by keep_connected; default false on fresh install). */
    val takeoverEnabled: Boolean = false,
    val battery: Int? = null,
    val lastResponse: String = "",
    val media: List<GlassesEvents.MediaFile> = emptyList(),
    /** Files the glasses reported since the last successful gallery sync (the "new" badge). Saved in prefs. */
    val pending: List<GlassesEvents.MediaFile> = emptyList(),
    /** Phone time when the camera status turned to video recording (5); null when not recording. */
    val recordingSince: Long? = null,
    val recorder: RecorderState = RecorderState(),
    val events: List<String> = emptyList(),
    val cameraStatus: Long? = null,
    /** Xiaomi O95 AlertStatus.wearMode: 0L = unworn, non-zero = worn, null = unknown/disconnected. */
    val wearMode: Long? = null,
    val thumbs: Map<String, String> = emptyMap(),
    val downloading: String? = null,
    val thumbQueue: Int = 0,
    val syncing: Boolean = false,
    val syncStatus: String = "",
    /** Centre crop saved as a copy of each newly synced photo/video; null = off (default). */
    val cropOnSync: CropSpec? = null,
    /** Manual crop (viewer) in progress. */
    val cropping: Boolean = false,
    val cropStatus: String = "",
    val log: List<String> = emptyList(),
    val aiState: String = "Idle",
    /** SystemSetting bytes as read from the glasses plus local edits. */
    val settings: ByteArray? = null,
    /** Group fields with unsent edits. */
    val settingsDirty: Set<Int> = emptySet(),
    val cloud: CloudState = CloudState(),
    val bind: BindState = BindState(),
    val stream: StreamState = StreamState(),
) {
    val audioSince: Long? get() = recorder.since.takeIf { recorder.phase == RecorderPhase.ACTIVE }
    val worn get() = wtf.mahdi.glassesconnect.soul.proactive.isWorn(ready, wearMode)
    val wearLabel get() = when { !ready -> "未连接"; worn -> "已佩戴"; else -> "未佩戴" }
}

/** Live stream (RTMP pushed by the glasses over their own Wi-Fi). Device-verified 2026-10-16. */
data class StreamState(
    val ssid: String = "",
    val password: String = "",
    val url: String = "",
    /** 1 480p, 2 720p, 3 1080p. */
    val resolution: Int = 2,
    val fps: Int = 30,
    /** 1 auto, 2 frame rate first, 3 quality first. */
    val mode: Int = 1,
    val wifi: String = "",
    val modes: String = "",
    val status: String = "",
    val preview: wtf.mahdi.glassesconnect.stream.PreviewState = wtf.mahdi.glassesconnect.stream.PreviewState(),
    /** Phone IPv4 addresses (interface to address) for the receiver URL. */
    val phoneIps: List<Pair<String, String>> = emptyList(),
)

/** Fresh bind progress. [oob] is the pairing code when the glasses use oobMode 1. */
data class BindState(val running: Boolean = false, val status: String = "", val oob: String? = null)

/** Xiaomi cloud key fetch. [needsCode] is non-null while 2FA waits for a code. */
data class CloudState(
    val user: String = "",
    val busy: Boolean = false,
    val status: String = "",
    val needsCode: XiaomiCloud.LoginResult.NeedsCode? = null,
    val codeSent: Boolean = false,
    val devices: List<XiaomiCloud.Device> = emptyList(),
    val signedIn: Boolean = false,
)

/**
 * Unified read-only UI snapshot for GlassSoul standalone AI, living memory, 《镜灵日记》,
 * 3-axis affect, rice-bowl usage/balance, proactive companion, and optional PC plugin sync.
 *
 * Note: high-frequency streaming chat tokens are isolated in [GlassesController.streamingDraft]
 * so token deltas never trigger unnecessary recompositions of companion stage / dashboard collectors.
 */
data class SoulUiState(
    val settings: SoulSettings = SoulSettings(),
    val onboardingSkipped: Boolean = false,
    val personas: List<PersonaRecord> = emptyList(),
    val activePersona: PersonaRecord = DefaultPersonas.builtInList().first(),
    val affect: AffectState = AffectState(energy = 72, mood = 20, warmth = 60),
    val dailyUsage: DailyUsageSummary = DailyUsageSummary("", 0, 0, 0, 0.0, 0.0, 0, 0),
    val monthlyUsage: DailyUsageSummary = DailyUsageSummary("", 0, 0, 0, 0.0, 0.0, 0, 0),
    val balance: BalanceResult = BalanceResult(supported = false),
    val pendingConfirmations: List<PendingPcConfirmation> = emptyList(),
    val pcConnected: Boolean = false,
    val pcCapabilities: PcCapabilities? = null,
    val pcError: String = "",
    val syncStatus: SyncStatus = SyncStatus(),
    val discoveredPcHosts: List<DiscoveredPcHost> = emptyList(),
    val memories: List<MemoryRecord> = emptyList(),
    val visualMemories: List<VisualMemoryRecord> = emptyList(),
    val diaries: List<DiaryEntryRecord> = emptyList(),
    val todos: List<TodoRecord> = emptyList(),
    val notes: List<FlashNoteRecord> = emptyList(),
    val reminders: List<ReminderRecord> = emptyList(),
    val userProfileMd: String = "",
    val personaNotesMd: String = "",
    val proactiveLogs: List<ProactiveLogRecord> = emptyList(),
    val proactiveUiStatus: ProactiveUiStatus = ProactiveUiStatus.WAITING_GLASSES,
    val proactiveStatusLabel: String = "等待眼镜",
    val proactiveStatusHint: String = "",
    val todayDigest: String = "",
    val latencySummary: LatencySummary = LatencySummary(),
    val fishInteractionCount: Int = 0,
    val fishMoodToast: String = "",
    val ttsTesting: Boolean = false,
    val diaryGenerating: Boolean = false,
)

/**
 * App-wide owner of the glasses session, UI state and features. Lives as long as the process;
 * [GlassesService] keeps the process alive while [keepConnected] is set, so the session and the
 * AI assistant work with the app in the background or the screen off.
 */
@SuppressLint("MissingPermission")
class GlassesController private constructor(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val logFile = app.getExternalFilesDir(null)?.let { java.io.File(it, "log.txt") }
    private val prefs = app.getSharedPreferences("glasses", Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(UiState(
        address = prefs.getString("address", "").orEmpty(),
        token = prefs.getString("token", "").orEmpty(),
        aiSettings = wtf.mahdi.glassesconnect.ai.AiSettings.load(prefs),
        takeoverEnabled = prefs.getBoolean("keep_connected", false),
        cloud = CloudState(user = prefs.getString("cloud_user", "").orEmpty()),
        pending = loadPending(prefs),
        cropOnSync = CropSpec.decode(prefs.getString("crop_on_sync", null)),
        stream = StreamState(
            ssid = prefs.getString("stream_ssid", "").orEmpty(),
            password = prefs.getString("stream_password", "").orEmpty(),
            url = prefs.getString("stream_url", "").orEmpty(),
            resolution = prefs.getInt("stream_resolution", 2),
            fps = prefs.getInt("stream_fps", 30),
            mode = prefs.getInt("stream_mode", 1),
        ),
    ))
    private val cloud = XiaomiCloud(prefs)
    @Volatile private var cloudAuth: XiaomiCloud.Auth? = null
    @Volatile private var binder: wtf.mahdi.glassesconnect.cloud.GlassesBinder? = null
    val ui: StateFlow<UiState> = _ui.asStateFlow()
    var autoThumbnails = true
    init {
        GlassesCommands.misDid = prefs.getString("mis_did", "").orEmpty()
        _ui.update { s -> s.copy(thumbs = thumbDir.listFiles().orEmpty().associate { it.name to it.absolutePath }) }
    }
    @Volatile private var link: SppLink? = null
    @Volatile private var session: WearSession? = null
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    /** Conversations for the AI tab (files/ai-history.json). */
    val aiHistory = wtf.mahdi.glassesconnect.ai.AiHistory(File(app.filesDir, "ai-history.json"))

    // ---- GlassSoul Standalone Core & Optional PC Plugin ----
    private val soulHttpClient = OkHttpClient.Builder()
        .dns(Ipv4FirstDns)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val soulRepository = SoulMemoryRepository.createAndroid(app)
    private val affectEngine = AffectEngine(prefs)
    private val _soulUi = MutableStateFlow(
        SoulUiState(
            settings = SoulSettings.load(prefs),
            onboardingSkipped = prefs.getBoolean(K_ONBOARDING_SKIPPED, false),
        ),
    )
    val soulUi: StateFlow<SoulUiState> = _soulUi.asStateFlow()
    internal val notices = UiNotices()

    val onboardingSkipped: Boolean
        get() = _soulUi.value.onboardingSkipped

    // Tab-switch persistent lightweight UI draft holders (survive Navigator.go tab switches)
    private val _chatDraftText = MutableStateFlow("")
    val chatDraftText: StateFlow<String> = _chatDraftText.asStateFlow()
    fun setChatDraftText(text: String) { _chatDraftText.value = text }

    private val _chatDraftPhotoPath = MutableStateFlow<String?>(null)
    val chatDraftPhotoPath: StateFlow<String?> = _chatDraftPhotoPath.asStateFlow()
    fun setChatDraftPhotoPath(path: String?) { _chatDraftPhotoPath.value = path }

    private val _chatSpeakAloud = MutableStateFlow(false)
    val chatSpeakAloud: StateFlow<Boolean> = _chatSpeakAloud.asStateFlow()
    fun setChatSpeakAloud(enabled: Boolean) { _chatSpeakAloud.value = enabled }

    private val _memorySelectedTab = MutableStateFlow(0)
    val memorySelectedTab: StateFlow<Int> = _memorySelectedTab.asStateFlow()
    fun setMemorySelectedTab(tabIndex: Int) { _memorySelectedTab.value = tabIndex.coerceAtLeast(0) }

    private val usageLedger = UsageLedger(
        store = JsonFileUsageStore(File(app.filesDir, "soul/usage_ledger.json")),
        tokensPerRiceBowlProvider = { _soulUi.value.settings.tokensPerRiceBowl },
    )
    private val balanceChecker = BalanceChecker(soulHttpClient)
    private val nightlyConsolidator = NightlyConsolidator(
        store = soulRepository,
        dreamDeliveryStore = SharedPrefsDreamDeliveryStore(prefs),
        logger = { msg, _ -> log("Diary: $msg") },
    )
    private val memoryExtractor = MemoryExtractor(
        store = soulRepository,
        logger = { msg, _ -> log("Memory: $msg") },
    )
    private val promptContextBuilder = PromptContextBuilder(soulRepository)
    internal val office = wtf.mahdi.glassesconnect.soul.pc.PeerOffice(app) { _soulUi.value.settings }
    private val pcHttp = soulHttpClient.newBuilder().addInterceptor(office).followRedirects(false).build()
    private val pcPluginClient = PcPluginClient(pcHttp)
    private var pcProbe: Job? = null
    private val pcMdnsDiscovery = PcMdnsDiscovery(app, ::log)
    private val pendingConfirmations = PendingPcConfirmationStore()
    private val syncEngine = SyncEngine(
        client = pcHttp,
        repository = soulRepository,
        deviceId = getOrCreateSoulDeviceId(),
        log = ::log,
    )
    private var pcSyncDebounceJob: Job? = null

    private val pcRemoteToolBridge = object : RemoteToolBridge {
        override fun isAvailable(): Boolean {
            val st = _soulUi.value
            return st.settings.isPcPluginConfigured &&
                st.pcConnected &&
                (st.pcCapabilities?.pcToolsAvailable == true)
        }

        override fun getToolSchemas(): List<JSONObject> =
            if (isAvailable()) _soulUi.value.pcCapabilities?.toolSchemasJson.orEmpty() else emptyList()

        override fun executeRemoteTool(name: String, argsJson: String, sessionId: String): JSONObject {
            val s = _soulUi.value.settings
            if (!s.isPcPluginConfigured) {
                return JSONObject().put("ok", false).put("status", "offline").put("message", "PC 插件未配置")
            }
            return try {
                pcPluginClient.executeTool(s.normalizedPcPluginUrl, s.pcPluginToken.trim(), name, argsJson, sessionId)
            } catch (e: Exception) {
                JSONObject()
                    .put("ok", false)
                    .put("status", "error")
                    .put("error", e.message ?: "PC 插件调用失败")
            }
        }
    }

    private val phoneToolbox = PhoneToolbox(
        repository = soulRepository,
        consolidator = nightlyConsolidator,
        usageLedger = usageLedger,
        balanceChecker = balanceChecker,
        httpClient = soulHttpClient,
        settingsProvider = { _soulUi.value.settings },
        remoteBridge = pcRemoteToolBridge,
    )
    private val asrProvider = OpenAiCompatAsrProvider(soulHttpClient) { _soulUi.value.settings }
    private val openAiClient = OpenAiCompatClient(soulHttpClient)

    internal val privateBook = PrivateBook(File(app.noBackupFilesDir, "companion"))
    internal val sight: Sight by lazy {
        Sight(privateBook, LocalReader(app)::read, { bytes,q -> standaloneBrain.askAboutPhotoBytes(bytes,q) },
            { id,title,at ->
                soulRepository.upsertReminder(ReminderRecord(id="reminder_$id", message=title, triggerAtMs=at))
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }, ::log)
    }
    internal val meetings = Meetings(app.contentResolver::openInputStream,privateBook,scope,{ soulUi.value.settings },soulHttpClient,notices::post, todo = { id,title ->
        soulRepository.upsertTodo(TodoRecord(id="todo_$id", title=title))
        refreshSoulDataSync()
        scheduleDebouncedPcSync()
    })
    internal val week = Weeks(privateBook,scope,{ soulUi.value.settings },openAiClient,notices::post)


    private val standaloneBrain = StandaloneBrain(
        asrProvider = asrProvider,
        openAiClient = openAiClient,
        httpClient = soulHttpClient,
        repository = soulRepository,
        memoryExtractor = memoryExtractor,
        consolidator = nightlyConsolidator,
        promptBuilder = promptContextBuilder,
        affectEngine = affectEngine,
        usageLedger = usageLedger,
        balanceChecker = balanceChecker,
        phoneToolbox = phoneToolbox,
        pcPluginClient = pcPluginClient,
        pendingConfirmations = pendingConfirmations,
        settingsProvider = { _soulUi.value.settings },
        appContext = app,
        extractionScope = scope,
        onActivePersonaSwitched = { newId -> activatePersona(newId) },
        onMemoryMutated = {
            refreshSoulData()
            scheduleDebouncedPcSync()
        },
        onPendingConfirmationChanged = {
            _soulUi.update { it.copy(pendingConfirmations = pendingConfirmations.listActive()) }
        },
        onSpeechWarning = { message -> notices.post(message) },
        log = ::log,
    )

    private val audioRouteInspector = AndroidAudioRouteInspector(
        context = app,
        expectedGlassesAddress = { _ui.value.address },
        expectedGlassesName = {
            val addr = _ui.value.address
            _ui.value.paired.firstOrNull { it.address.equals(addr, ignoreCase = true) }?.name.orEmpty()
        },
    )

    private fun buildProactiveEnvSnapshot(): ProactiveEnvironment {
        val u = _ui.value
        return ProactiveEnvironment(
            glassesConnected = u.ready,
            aiIdle = u.aiState == "Idle",
            cameraIdle = (u.cameraStatus == null || u.cameraStatus == 0L) && u.recordingSince == null,
            recorderIdle = !u.recorder.blocksAudio,
            wearMode = u.wearMode,
            inPhoneCall = audioRouteInspector.isInPhoneCall(),
            hasBluetoothAudioOutput = audioRouteInspector.hasBluetoothAudioOutput(),
        )
    }

    private val proactiveManager: ProactiveManager = ProactiveManager(
        repository = soulRepository,
        consolidator = nightlyConsolidator,
        affectEngine = affectEngine,
        phoneToolbox = phoneToolbox,
        settingsProvider = { _soulUi.value.settings },
        onSpeakProactive = { kind, promptText, allowFollowUpMic ->
            try {
                val (spoken, audio) = standaloneBrain.generateProactiveSpeech(kind, promptText)
                val s = _soulUi.value.settings
                val uiNow = _ui.value
                val canSpeakSafelyNow = uiNow.ready &&
                    uiNow.aiState == "Idle" &&
                    (uiNow.cameraStatus == null || uiNow.cameraStatus == 0L) &&
                    uiNow.recordingSince == null &&
                    !uiNow.recorder.blocksAudio &&
                    !audioRouteInspector.isInPhoneCall() &&
                    audioRouteInspector.hasBluetoothAudioOutput() &&
                    (!s.requireWearForProactive || uiNow.worn)
                if (!canSpeakSafelyNow) {
                    log("Proactive speech degraded to silent notification after synthesis (${kind.name}): strict anti-embarrassment gate blocked")
                    GlassesService.postProactiveNotification(app, "镜灵提醒", spoken)
                    refreshSoulSummaryAsync()
                } else {
                    ai.speakProactive(spoken, audio, openFollowUpMic = allowFollowUpMic, requiredOutput = {
                        // Recheck at playback, after the worker queue and MediaPlayer preparation.
                        val current = _ui.value
                        val requireWear = _soulUi.value.settings.requireWearForProactive
                        if (!current.ready || (requireWear && !current.worn) ||
                            (current.cameraStatus ?: 0L) != 0L || current.recordingSince != null ||
                            current.recorder.blocksAudio || audioRouteInspector.isInPhoneCall()
                        ) null else audioRouteInspector.glassesOutput()
                    }) { outcome ->
                        when (outcome) {
                            wtf.mahdi.glassesconnect.ai.AiAssistant.ProactivePlaybackOutcome.REPLIED -> {
                                proactiveManager.onUserInitiatedOrReplied()
                            }
                            wtf.mahdi.glassesconnect.ai.AiAssistant.ProactivePlaybackOutcome.UNANSWERED -> {
                                if (allowFollowUpMic && proactiveManager.stateSnapshot().pendingAwaitingReply) {
                                    proactiveManager.onProactiveIgnored()
                                }
                            }
                            wtf.mahdi.glassesconnect.ai.AiAssistant.ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP -> Unit
                            wtf.mahdi.glassesconnect.ai.AiAssistant.ProactivePlaybackOutcome.SKIPPED -> {
                                GlassesService.postProactiveNotification(app, "镜灵提醒", spoken)
                            }
                        }
                        refreshSoulSummaryAsync()
                    }
                    refreshSoulSummaryAsync()
                }
            } catch (e: Exception) {
                log("Proactive speech failed (${kind.name}): ${e.message}")
                GlassesService.postProactiveNotification(app, "镜灵提醒", promptText)
            }
        },
        onFallbackNotification = { title, body ->
            GlassesService.postProactiveNotification(app, title, body)
            refreshSoulSummaryAsync()
        },
        onPcJobDelivered = { id ->
            val s = _soulUi.value.settings
            if(s.pcPluginUrl == officeBase) {
                prefs.edit().putBoolean("pc_event_"+id,true).apply()
                runCatching { office.call("/ack",JSONObject().put("ids",org.json.JSONArray().put(id)),s.pcPluginToken) }
            }
        },
        pcJobEventsPoller = {
            val st = _soulUi.value
            if (!st.settings.isPcPluginConfigured || !st.pcConnected) {
                emptyList()
            } else {
                runCatching {
                    pcPluginClient.pollPendingJobEvents(st.settings.normalizedPcPluginUrl, st.settings.pcPluginToken.trim())
                        .filterNot { ev ->
                            val delivered = st.settings.pcPluginUrl==officeBase && prefs.getBoolean("pc_event_"+ev.jobId,false)
                            if (delivered) runCatching { office.call("/ack",JSONObject().put("ids",org.json.JSONArray().put(ev.jobId)),st.settings.pcPluginToken) }
                            delivered
                        }
                        .map { ev ->
                            PcJobNotice(
                                jobId = ev.jobId,
                                title = ev.title,
                                status = ev.status,
                                summary = ev.summary,
                                finishedAt = ev.finishedAt,
                            )
                        }
                }.getOrDefault(emptyList())
            }
        },
        diaryLlmJsonFn = { prompt ->
            val s = _soulUi.value.settings
            if (!s.isLlmConfigured) {
                null
            } else {
                val res = openAiClient.runJsonCompletion(
                    settings = s,
                    systemPrompt = "你是一个擅长第一视角短日记与梦境碎片的陪伴人格，只输出合法 JSON 对象。",
                    userPrompt = prompt,
                    temperature = 0.7,
                )
                usageLedger.recordLlm(s.llmModel, res.usage, kind = UsageLedger.KIND_DIARY)
                res.content
            }
        },
        diaryContextProvider = {
            val todayRange = SoulModelUtils.localDayRangeMs(System.currentTimeMillis())
            val turns = aiHistory.turns.value
                .filter { it.time in todayRange.first..todayRange.second && (it.question.isNotBlank() || it.answer.isNotBlank()) }
                .takeLast(10)
                .map { t ->
                    if (t.question.isNotBlank()) "用户：${t.question} -> 助手：${t.answer}" else "主动播报：${t.answer}"
                }
            NightlyDiaryInputs(
                todayTurns = turns,
                todayRiceBowls = usageLedger.getDailySummary().riceBowls,
            )
        },
        envProvider = { buildProactiveEnvSnapshot() to _ui.value.battery },
        logger = { msg, _ -> log("Proactive: $msg") },
    )

    private val preview = wtf.mahdi.glassesconnect.stream.LivePreview(::log) { st -> _ui.update { it.copy(stream = it.stream.copy(preview = st)) } }
    private val ai = AiAssistant(
        settings = { _ui.value.aiSettings },
        sendToGlasses = { packet -> session?.send(packet) },
        log = ::log,
        onState = { st -> _ui.update { it.copy(aiState = st) }; updateWakeLock() },
        onTurn = { turn ->
            if (turn.toolSummary != "private-sight") {
                aiHistory.add(turn)
            } else {
                // Only discard our transient camera/attachment copy. A retry may refer to an older chat.
                turn.photo?.let { path ->
                    val tmp = File(path)
                    if (tmp.parentFile == aiImageDir && aiHistory.turns.value.none { it.photo == path }) tmp.delete()
                }
            }
            refreshSoulSummaryAsync()
        },
        cacheDir = app.cacheDir,
        context = app,
        soulSettings = { _soulUi.value.settings },
        standaloneBrain = standaloneBrain,
        onUserSpoke = { proactiveManager.onUserInitiatedOrReplied() },
        onSpeechWarning = { message -> notices.post(message) },
    )

    /** High-frequency streaming chat draft isolated from [soulUi] to prevent unnecessary recompositions. */
    val phoneSpeech get() = ai.phoneSpeech
    val streamingDraft: StateFlow<StreamingChatDraft?> = ai.streamingDraft

    private val audioBecomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                val halted = ai.stopProactiveIfPlaying()
                log("Audio: ACTION_AUDIO_BECOMING_NOISY received (haltedProactive=$halted)")
                refreshProactiveStatus()
            }
        }
    }

    init {
        standaloneBrain.sight = sight
        proactiveManager.restoreSnoozedDate(prefs.getString(K_PROACTIVE_SNOOZE_DATE, "").orEmpty())
        runCatching {
            ContextCompat.registerReceiver(
                app,
                audioBecomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { e ->
            log("Audio: failed to register ACTION_AUDIO_BECOMING_NOISY receiver: ${e.message}")
        }
        scope.launch { syncEngine.status.collect { st -> _soulUi.update { it.copy(syncStatus = st) } } }
        standaloneBrain.prewarmTtsIfNeeded()
        scope.launch { pcMdnsDiscovery.hosts.collect { hosts -> _soulUi.update { it.copy(discoveredPcHosts = hosts) } } }
        refreshSoulData()
        scope.launch {
            while (true) {
                delay(if (_soulUi.value.pcConnected) 30000L else 12000L)
                val s = _soulUi.value.settings
                if (s.isPcPluginConfigured && s.pcPluginUrl == officeBase && pcProbe?.isActive != true) refreshPcPlugin()
            }
        }
        if (_soulUi.value.settings.isPcPluginConfigured) {
            refreshPcPlugin()
            if (_soulUi.value.settings.pcSyncEnabled && _soulUi.value.settings.pcPluginUrl != officeBase) syncWithPcNow(manual = false)
        }
    }

    private val wakeLock = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GlassesConnect:ai").apply { setReferenceCounted(false) }

    private fun updateWakeLock() {
        val s = _ui.value
        when {
            s.aiState != "Idle" -> wakeLock.acquire(10 * 60_000L)
            wakeLock.isHeld -> wakeLock.release()
        }
    }

    fun stopAi() = ai.stop()
    fun askGlassesCamera(question: String) {
        if (ui.value.ready && !ui.value.recorder.blocksAudio) ai.askGlassesCamera(question.trim().ifBlank { "帮我看看眼前有什么？" })
    }
    private val _historyTarget = MutableStateFlow<Long?>(null)
    val historyTarget = _historyTarget.asStateFlow()
    fun openHistoryAt(time: Long?) { _historyTarget.value = time }


    private fun stampNow() = synchronized(time) { time.format(Date()) }

    fun log(line: String) {
        android.util.Log.i("GlassesConnect", line)
        // Debug aid: adb pull /sdcard/Android/data/wtf.mahdi.glassesconnect/files/log.txt
        val entry = "${stampNow()} $line"
        runCatching { logFile?.appendText("$entry\n") }
        _ui.update { it.copy(log = (it.log + entry).takeLast(300)) }
    }

    fun clearLog() { _ui.update { it.copy(log = emptyList()) }; runCatching { logFile?.writeText("") } }

    fun refreshPaired() {
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        val devices = runCatching { adapter?.bondedDevices.orEmpty().map { PairedDevice(it.address, it.name ?: it.address) } }
            .getOrElse { log("Cannot list paired devices: ${it.message}"); emptyList() }
        _ui.update { it.copy(paired = devices.sortedBy { d -> d.name }) }
    }

    fun setAddress(value: String) { _ui.update { it.copy(address = value.trim().uppercase()) }; prefs.edit().putString("address", _ui.value.address).apply() }
    fun setAiSettings(value: wtf.mahdi.glassesconnect.ai.AiSettings) {
        val clean = value.copy(
            vadEndSilenceMs = value.vadEndSilenceMs.coerceIn(
                wtf.mahdi.glassesconnect.ai.AiSettings.MIN_VAD_END_SILENCE_MS,
                wtf.mahdi.glassesconnect.ai.AiSettings.MAX_VAD_END_SILENCE_MS,
            ),
            followUpTimeoutS = value.followUpTimeoutS.coerceIn(
                wtf.mahdi.glassesconnect.ai.AiSettings.MIN_FOLLOW_UP_TIMEOUT_S,
                wtf.mahdi.glassesconnect.ai.AiSettings.MAX_FOLLOW_UP_TIMEOUT_S,
            ),
        )
        _ui.update { it.copy(aiSettings = clean) }
        clean.save(prefs)
        ai.resetSession()
    }
    fun setToken(value: String) { _ui.update { it.copy(token = value.trim()) }; prefs.edit().putString("token", _ui.value.token).apply() }

    private fun cloudUpdate(f: (CloudState) -> CloudState) = _ui.update { it.copy(cloud = f(it.cloud)) }

    /** Runs a blocking cloud call on IO; errors go to the cloud status line and the log. */
    private fun cloudCall(label: String, block: () -> Unit) {
        cloudUpdate { it.copy(busy = true, status = label) }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching(block).onFailure { e ->
                log("Cloud: ${e.message}")
                cloudUpdate { it.copy(status = "错误：${e.message}") }
            }
            cloudUpdate { it.copy(busy = false) }
        }
    }

    /** Signs in (saved session first, then [user]/[password]) and lists bound glasses. */
    fun cloudLogin(user: String, password: String) {
        prefs.edit().putString("cloud_user", user.trim()).apply()
        cloudUpdate { it.copy(user = user.trim(), needsCode = null, codeSent = false, devices = emptyList()) }
        cloudCall("正在登录…") {
            when (val r = cloud.login(user.trim(), password)) {
                is XiaomiCloud.LoginResult.Done -> cloudDevices(r.auth)
                is XiaomiCloud.LoginResult.NeedsCode -> cloudUpdate { it.copy(needsCode = r, status = "需要二次验证：请先发送验证码") }
            }
        }
    }

    fun cloudSendCode(email: Boolean) = cloudCall("正在发送验证码…") {
        cloud.sendCode(email)
        cloudUpdate { it.copy(codeSent = true, status = "已通过${if (email) "邮箱" else "短信"}发送验证码") }
    }

    fun cloudVerify(email: Boolean, code: String) = cloudCall("正在验证…") {
        val auth = cloud.verifyCode(email, code)
        cloudUpdate { it.copy(needsCode = null, codeSent = false) }
        cloudDevices(auth)
    }

    fun cloudLogout() { cloud.logout(); cloudAuth = null; cloudUpdate { CloudState(user = it.user, status = "已退出登录") } }

    private fun cloudDevices(auth: XiaomiCloud.Auth) {
        cloudAuth = auth
        cloudUpdate { it.copy(signedIn = true) }
        cloudUpdate { it.copy(status = "已登录小米账号 ${auth.userId}，正在加载设备…") }
        val devices = cloud.devices(auth)
        log("Cloud: ${devices.size} device(s): " + devices.joinToString { "${it.model} ${it.mac}" })
        cloudUpdate { it.copy(devices = devices, status = "已登录小米账号 ${auth.userId}。" +
            if (devices.isEmpty()) "此账号下暂无已绑定眼镜（可使用下方全新绑定）。" else "点击设备以使用其密钥。") }
    }

    /** Uses a cloud device's key and MAC for the next connect. */
    fun useCloudDevice(device: XiaomiCloud.Device) {
        setToken(device.encryptKey)
        if (device.mac.isNotBlank()) setAddress(device.mac)
        log("Using encrypt_key of ${device.name.ifEmpty { device.model }} (${device.mac})")
    }

    /**
     * Master glasses takeover switch:
     * - ON: connects to glasses (foreground service + CDM observation) and wakes the PC gateway if configured.
     * - OFF: stops AI, disconnects Bluetooth, stops CDM presence observation so the
     *   official Xiaomi Glasses app gets Bluetooth with zero conflict, and sleeps the PC gateway if configured.
     */
    fun setTakeoverEnabled(enabled: Boolean) {
        if (enabled) {
            val s = _ui.value
            if (s.address.isBlank() || s.token.isBlank()) {
                log("Takeover: cannot enable before glasses address and key are configured")
                return
            }
            log("Takeover: enabling glasses takeover")
            connect()
        } else {
            log("Takeover: disabling glasses takeover (releasing Bluetooth to official app)")
            disconnect()
        }
    }

    /** User connect: keeps the session up in the background (foreground service + auto-reconnect). */
    fun connect() {
        setKeepConnected(true)
        GlassesService.start(app)
        CompanionLink.observe(app, _ui.value.address, ::log)
        reconnectJob?.cancel(); reconnectAttempt = 0
        openWithToken()
    }

    private fun openWithToken() {
        val s = _ui.value
        val token = s.token.replace(" ", "")
        if (!Regex("[0-9a-fA-F]+").matches(token) || token.length % 2 != 0) return log("Token must be the hex encrypt_key")
        val tokenBytes = token.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        open(s.address, tokenBytes)
    }

    /** Set by [connect], cleared by [disconnect]. Survives restarts: the service and boot receiver read it. */
    val keepConnected get() = prefs.getBoolean("keep_connected", false)
    private fun setKeepConnected(on: Boolean) {
        prefs.edit().putBoolean("keep_connected", on).apply()
        _ui.update { it.copy(takeoverEnabled = on) }
    }

    /** Incremented by every [open]/[closeLink]; callbacks of an older link are ignored. */
    private val generation = java.util.concurrent.atomic.AtomicInteger()
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    @Volatile private var readyAtMs = 0L

    /** Retries with backoff (1 s .. 30 s) while [keepConnected]. Not in bind mode. */
    private fun scheduleReconnect(reason: String) = scope.launch {
        if (!keepConnected || _ui.value.bind.running || _ui.value.ready || _ui.value.connecting) return@launch
        if (reconnectJob?.isActive == true) return@launch
        val onlineMs = if (readyAtMs > 0) android.os.SystemClock.elapsedRealtime() - readyAtMs else 0L
        readyAtMs = 0
        if (onlineMs >= 30_000L) reconnectAttempt = 0
        val wait = reconnectDelaySeconds(reconnectAttempt++, onlineMs)
        log("Reconnect in $wait s ($reason, readyMs=$onlineMs, attempt=$reconnectAttempt)")
        _ui.update { it.copy(state = "等待重连（$wait 秒）") }
        reconnectJob = scope.launch {
            delay(wait * 1000L)
            if (keepConnected && !_ui.value.ready && !_ui.value.connecting) openWithToken()
        }
    }

    /** Fast path when the glasses come back (ACL connect, Bluetooth on, CDM presence). */
    fun reconnectNow(reason: String) = scope.launch {
        if (!keepConnected || _ui.value.ready || _ui.value.connecting || _ui.value.bind.running) return@launch
        log("Reconnect now ($reason)")
        reconnectJob?.cancel()
        openWithToken()
    }

    /**
     * Opens RFCOMM and a session. [token] null = bind mode: [onUnauth] runs (on a new thread) once L1 is up,
     * and plain packets go to [onPlain].
     */
    private fun open(address: String, token: ByteArray?, onUnauth: ((WearSession) -> Unit)? = null, onPlain: ((ByteArray) -> Unit)? = null) {
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return log("No Bluetooth adapter")
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrElse { return log("Bad MAC address") }
        closeLink()
        val gen = generation.incrementAndGet()
        _ui.update { it.copy(connecting = true, state = "正在连接蓝牙…") }
        Thread({
            lateinit var newSession: WearSession
            val newLink = SppLink(device,
                onBytes = { if (generation.get() == gen) newSession.receive(it) },
                onClosed = { error ->
                    scope.launch {
                        if (generation.get() != gen) return@launch
                        val why = error?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "end of stream"
                        log("RFCOMM disconnected: $why")
                        binder?.cancel()
                        closeLink()
                        if (token != null) scheduleReconnect("socket closed")
                    }
                })
            newSession = WearSession(token, Build.MODEL ?: "Android", Build.VERSION.SDK_INT,
                write = { if (generation.get() == gen) newLink.write(it) },
                listener = object : WearSession.Listener {
                    override fun onState(state: WearSession.State, detail: String) {
                        if (generation.get() != gen) return
                        _ui.update {
                            if (generation.get() != gen) return@update it
                            it.copy(state = formatSessionState(state, detail), ready = state == WearSession.State.Ready,
                                recorder = if (state == WearSession.State.Ready) RecorderState(RecorderPhase.CHECKING) else RecorderState(),
                                wearMode = if (state == WearSession.State.Ready) it.wearMode else null,
                                connecting = state == WearSession.State.Negotiating || state == WearSession.State.Authenticating)
                        }
                        if (state == WearSession.State.Ready) {
                            readyAtMs = android.os.SystemClock.elapsedRealtime()
                            scope.launch { verifyRecorder(newSession, initial = true) }
                            // Official app syncs the clock on connect (TimeSyncHandler); else file names drift.
                            GlassesCommands.is12Hours = !android.text.format.DateFormat.is24HourFormat(app)
                            log("Set glasses time to phone time (${java.util.TimeZone.getDefault().id})")
                            newSession.send(GlassesCommands.setSystemTime())
                            refreshProactiveStatus()
                        }
                        if (state == WearSession.State.Unauthenticated && onUnauth != null) Thread({ onUnauth(newSession) }, "bind").start()
                        if (state == WearSession.State.Failed) {
                            binder?.cancel()
                            // Handshake timeout or transport error: drop the socket so the next attempt starts clean.
                            if (token != null) scope.launch {
                                if (generation.get() == gen) { closeLink(); scheduleReconnect("session failed: $detail") }
                            }
                        }
                    }
                    override fun onLog(line: String) { if (generation.get() == gen) log(line) }
                    override fun onPacket(packet: ByteArray, response: Boolean) {
                        if (generation.get() == gen) handlePacket(packet, newSession)
                    }
                    override fun onMass(data: ByteArray) { if (generation.get() == gen) handleMass(data) }
                    override fun onVoice(data: ByteArray) { if (generation.get() == gen) handleVoice(data) }
                    override fun onPlain(packet: ByteArray) { if (generation.get() == gen) onPlain?.invoke(packet) }
                })
            try {
                log("RFCOMM connecting to $address (bond state ${device.bondState}, name ${device.name})")
                newLink.open()
                synchronized(this@GlassesController) {
                    if (generation.get() != gen) { newLink.close(); newSession.close(); return@Thread }
                    link = newLink; session = newSession
                    log("RFCOMM connected to $address")
                    newSession.start()
                    newLink.startReading()
                }
            } catch (e: Exception) {
                newLink.close(); newSession.close()
                scope.launch {
                    if (generation.get() != gen) return@launch
                    log("Connect failed: ${e.message}")
                    binder?.cancel()
                    closeLink()
                    _ui.update { it.copy(connecting = false, state = "蓝牙连接失败") }
                    if (token != null) scheduleReconnect("connect failed")
                }
            }
        }, "spp-connect").start()
    }

    private fun bindUpdate(f: (BindState) -> BindState) = _ui.update { it.copy(bind = f(it.bind)) }

    /**
     * Fresh bind (UNTESTED): glasses must be unbound (reset). Needs cloud sign-in and the glasses MAC.
     * On success fetches the new encrypt_key from the cloud and connects normally.
     */
    @SuppressLint("HardwareIds")
    fun bind() {
        val auth = cloudAuth ?: return bindUpdate { it.copy(status = "请先登录小米账号") }
        val address = _ui.value.address
        if (address.isBlank()) return bindUpdate { it.copy(status = "请先选择眼镜蓝牙 MAC 地址") }
        if (_ui.value.bind.running) return
        val app = app
        val btName = runCatching { app.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)?.name }.getOrNull()
        val phoneId = android.provider.Settings.Secure.getString(app.contentResolver, android.provider.Settings.Secure.ANDROID_ID).orEmpty()
        val loc = Locale.getDefault()
        val locale = if (loc.country.isEmpty()) loc.language.lowercase() else "${loc.language.lowercase()}_${loc.country.lowercase()}"
        disconnect() // no auto-reconnect during bind
        bindUpdate { BindState(running = true, status = "正在以绑定模式连接…") }
        log("Bind: start for $address")
        open(address, null,
            onUnauth = { s ->
                val b = wtf.mahdi.glassesconnect.cloud.GlassesBinder(cloud, auth, s, address, btName ?: "Xiaomi AI Glasses",
                    phoneId, locale, Build.MODEL ?: "Android", Build.VERSION.SDK_INT, log = { line -> log(line); bindUpdate { it.copy(status = line.removePrefix("Bind: ")) } },
                    onOob = { code -> bindUpdate { it.copy(oob = code) } })
                binder = b
                try {
                    val result = b.run()
                    bindUpdate { it.copy(status = "已绑定（did ${result.did}），正在获取密钥…") }
                    closeLink()
                    val devices = cloud.devices(auth)
                    log("Cloud: ${devices.size} device(s) after bind: " + devices.joinToString { "${it.model} ${it.mac} did=${it.did}" })
                    cloudUpdate { it.copy(devices = devices) }
                    val device = devices.firstOrNull { it.did == result.did } ?: devices.firstOrNull { it.mac.equals(address, true) }
                    if (device == null || device.encryptKey.isEmpty()) {
                        bindUpdate { it.copy(running = false, status = "已绑定，但设备列表中暂未出现密钥，请稍后重新获取。") }
                    } else {
                        useCloudDevice(device)
                        bindUpdate { it.copy(running = false, oob = null, status = "绑定成功，正在使用新密钥连接…") }
                        connect()
                    }
                } catch (e: Exception) {
                    log("Bind failed: ${e.message}")
                    bindUpdate { it.copy(running = false, status = "绑定失败：${e.message}") }
                    Thread.sleep(500) // let a queued error report reach the glasses
                    disconnect()
                } finally { binder = null }
            },
            onPlain = { packet -> binder?.onPlain(packet) ?: log("Plain packet before binder ready: ${Proto.hex(packet)}") })
        // The bind thread may never start (RFCOMM or L1 failure); clear running so the button comes back.
        scope.launch {
            kotlinx.coroutines.delay(35_000)
            if (binder == null && _ui.value.bind.running && _ui.value.state.let { !it.startsWith("未认证") && !it.startsWith("Unauthenticated") }) {
                bindUpdate { it.copy(running = false, status = "绑定失败：未能进入绑定会话（${_ui.value.state}）") }
            }
        }
    }

    fun cancelBind() { binder?.cancel(); disconnect(); bindUpdate { it.copy(running = false, status = "已取消") } }

    private fun formatSessionState(state: WearSession.State, detail: String): String = when (state) {
        WearSession.State.Negotiating -> "正在协商连接…"
        WearSession.State.Unauthenticated -> "未认证（绑定模式）"
        WearSession.State.Authenticating -> "正在认证…"
        WearSession.State.Ready -> "已连接"
        WearSession.State.Closed -> "未连接"
        WearSession.State.Failed -> {
            val reason = if (detail == "Handshake timed out") "握手超时" else detail
            "连接失败：$reason"
        }
    }

    /** User disconnect: stops AI/media features, auto-reconnect, CDM observation, and foreground service. */
    fun disconnect() {
        setKeepConnected(false)
        stopAi()
        reconnectJob?.cancel()
        closeLink()
        CompanionLink.stopObserving(app, _ui.value.address, ::log)
        GlassesService.stop(app)
        refreshProactiveStatus()
    }

    /** Closes the current link without changing [keepConnected]. */
    @Synchronized private fun closeLink() {
        generation.incrementAndGet()
        recordQueries?.cancel()
        recordQueries = null
        synchronized(thumbQueue) { thumbQueue.clear(); thumbCurrent = null }
        _ui.update { it.copy(downloading = null, thumbQueue = 0) }
        ai.onDisconnected()
        session?.close(); session = null
        link?.close(); link = null
        _ui.update { it.copy(ready = false, connecting = false, state = "未连接", wearMode = null, recorder = RecorderState()) }
    }

    private var recordQueries: Job? = null

    fun refreshRecording() {
        val s = session ?: return
        if (_ui.value.recorder.phase == RecorderPhase.UNKNOWN) verifyRecorder(s, initial = true)
    }

    /** Serialized on Main. Button closures carry the original action, never toggle a newer state. */
    fun requestRecording(start: Boolean) {
        val s = session ?: return
        val u = _ui.value
        if (!u.ready || u.recorder.busy) return
        if (u.recorder.phase == RecorderPhase.UNKNOWN) {
            verifyRecorder(s, initial = true)
            return
        }
        if (start && (u.aiState != "Idle" || u.recordingSince != null || u.syncing)) {
            notices.post("请先结束对话、录像或媒体同步")
            return
        }
        val next = u.recorder.begin(start, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis()) ?: return
        _ui.update { it.copy(recorder = next) }
        log("Recorder request start=$start")
        s.send(GlassesCommands.record(start))
        verifyRecorder(s, initial = false)
    }

    private fun verifyRecorder(s: WearSession, initial: Boolean) {
        if (session !== s || !_ui.value.ready) return
        recordQueries?.cancel()
        if (initial) _ui.update { it.copy(recorder = RecorderState(RecorderPhase.CHECKING)) }
        recordQueries = scope.launch {
            // Query only. An action may have succeeded even if its reply was lost.
            for (pause in listOf(if (initial) 0L else 180L, 440L, 850L, 1450L, 2000L)) {
                delay(pause)
                if (session !== s || !_ui.value.ready) return@launch
                if (initial && !_ui.value.recorder.busy) break
                s.send(GlassesCommands.recordStatus())
                if (!_ui.value.recorder.busy && pause >= 850L) break
            }
            delay(1200)
            if (session !== s || !_ui.value.ready) return@launch
            if (_ui.value.recorder.busy) {
                _ui.update { it.copy(recorder = it.recorder.timeout()) }
                log("Recorder status timeout, no action replay")
                if (!initial) notices.post("未收到录音状态，请点刷新核对")
                return@launch
            }
            // Also observe a two-finger stop when firmware omits the unsolicited end event.
            while (_ui.value.audioSince != null) {
                delay(8000)
                if (session !== s || !_ui.value.ready || _ui.value.audioSince == null) return@launch
                s.send(GlassesCommands.recordStatus())
            }
        }
    }

    private fun recorderEvent(s: WearSession, event: GlassesEvents.Event) = scope.launch {
        if (session !== s || !_ui.value.ready) return@launch
        val previous = _ui.value.recorder
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val next = when (event) {
            is GlassesEvents.RecordStatus -> previous.report(event.status, event.file?.duration, elapsed, System.currentTimeMillis())
            is GlassesEvents.RecordResponse -> {
                if (previous.target == null) {
                    ai.onRecordResponse(event.code, event.reason)
                    return@launch
                }
                if (event.code != 0L) notices.post(event.reason ?: "眼镜未接受录音操作（${event.code}）")
                previous.response(event.code)
            }
            else -> return@launch
        }
        if (next == previous) return@launch
        _ui.update { it.copy(recorder = next) }
        log("Recorder ${previous.phase} -> ${next.phase} elapsedMs=${previous.issuedAt?.let { elapsed-it } ?: 0}")
        if (next.phase == RecorderPhase.ACTIVE && previous.phase != RecorderPhase.ACTIVE) {
            ai.stop()
            stopTtsPreview()
            if (recordQueries?.isActive != true) verifyRecorder(s, initial = false)
        }
    }

    fun send(command: GlassesCommands.Command) {
        if (command.key == "record_start" || command.key == "record_stop") {
            requestRecording(command.key == "record_start")
            return
        }
        val s = session ?: return log("Not connected")
        if (command.id == 33 && GlassesCommands.misDid.isEmpty()) log("Warning: MIS did unknown; press the glasses button once so a MIS report arrives")
        s.send(command.payload())
    }

    fun readSettings() = session?.send(GlassesSettings.request()) ?: log("Not connected")

    fun editSetting(group: GlassesSettings.Group, item: GlassesSettings.Item, value: Long) = _ui.update { s ->
        val current = s.settings ?: return@update s
        s.copy(settings = GlassesSettings.set(current, group, item, value), settingsDirty = s.settingsDirty + group.field)
    }

    /** Sends one edited group, then reads all settings again to show what the glasses accepted. */
    fun applySettings(group: GlassesSettings.Group) {
        val s = session ?: return log("Not connected")
        val setting = _ui.value.settings ?: return
        log("Writing ${group.title} settings")
        s.send(GlassesSettings.write(group, setting))
        scope.launch { kotlinx.coroutines.delay(800); readSettings() }
    }

    fun editStream(f: (StreamState) -> StreamState) {
        _ui.update { it.copy(stream = f(it.stream)) }
        val st = _ui.value.stream
        prefs.edit().putString("stream_ssid", st.ssid).putString("stream_password", st.password).putString("stream_url", st.url)
            .putInt("stream_resolution", st.resolution).putInt("stream_fps", st.fps).putInt("stream_mode", st.mode).apply()
    }

    private fun streamStatus(text: String) { log("Stream: $text"); _ui.update { it.copy(stream = it.stream.copy(status = text)) } }

    /** Saves the network on the glasses; they join it and report a Wi-Fi result (id 98). */
    fun streamWifi() {
        val s = session ?: return log("Not connected")
        val st = _ui.value.stream
        if (st.ssid.isBlank()) return streamStatus("请输入 Wi-Fi 名称")
        streamStatus("正在发送 Wi-Fi ${st.ssid}…")
        s.send(GlassesCommands.addWifi(st.ssid.trim(), st.password))
    }

    fun streamWifiList() = session?.send(GlassesCommands.wifiList()) ?: log("Not connected")

    fun streamQuery() = session?.send(GlassesCommands.liveQuery()) ?: log("Not connected")

    fun streamStart() {
        val s = session ?: return log("Not connected")
        val st = _ui.value.stream
        if (!st.url.trim().let { it.startsWith("rtmp://") || it.startsWith("rtmps://") }) return streamStatus("推流地址必须以 rtmp:// 或 rtmps:// 开头")
        streamStatus("正在启动推流 ${st.url.trim()}（清晰度 ${st.resolution}，${st.fps} FPS，模式 ${st.mode}）…")
        s.send(GlassesCommands.liveStart(st.url.trim(), st.resolution, st.fps, st.mode))
    }

    /** Starts the phone RTMP receiver (port 1935) and lists phone IPs for the URL. */
    fun previewStart() { preview.start(); previewRefreshIps() }
    fun previewStop() = preview.stop()
    fun previewSurface(surface: android.view.Surface?) = preview.setSurface(surface)
    fun previewRefreshIps() = _ui.update { it.copy(stream = it.stream.copy(phoneIps = wtf.mahdi.glassesconnect.stream.LivePreview.addresses())) }
    fun usePhoneUrl(ip: String) = editStream { it.copy(url = "rtmp://$ip:${wtf.mahdi.glassesconnect.stream.LivePreview.PORT}/live/xiaolink") }

    fun streamStop() { val s = session ?: return log("Not connected"); streamStatus("正在停止推流…"); s.send(GlassesCommands.liveStop()) }

    private fun handlePacket(packet: ByteArray, source: WearSession) {
        GlassesSettings.parse(packet)?.let { setting -> _ui.update { it.copy(settings = setting, settingsDirty = emptySet()) } }
        GlassesCommands.batteryCapacity(packet)?.let { b -> _ui.update { it.copy(battery = b) } }
        _ui.update { it.copy(lastResponse = GlassesCommands.dump(packet)) }
        val event = GlassesEvents.parse(packet)
            ?: return GlassesCommands.batteryCapacity(packet)?.let { log("Battery $it%") } ?: log("Undecoded:\n" + GlassesCommands.dump(packet).trimEnd())
        log("Event: ${event.summary}")
        val files = when (event) {
            is GlassesEvents.MediaReport -> event.files
            is GlassesEvents.RecordStatus -> if (event.recording) emptyList() else event.files.filter { it.id.isNotBlank() }
            else -> emptyList()
        }
        if (event is GlassesEvents.AlertStatus) {
            _ui.update { s ->
                val camera = event.cameraStatus ?: s.cameraStatus
                val since = if (camera == 5L) s.recordingSince ?: System.currentTimeMillis() else null
                s.copy(
                    battery = event.battery ?: s.battery,
                    cameraStatus = camera,
                    recordingSince = since,
                    wearMode = event.wearMode ?: s.wearMode,
                )
            }
            if (event.wearMode == 0L && _soulUi.value.settings.requireWearForProactive) {
                ai.stopProactiveIfPlaying()
            }
            if (event.wearMode != null) refreshProactiveStatus()
        }
        if (event is GlassesEvents.RecordStatus || event is GlassesEvents.RecordResponse) recorderEvent(source, event)
        if (files.isNotEmpty()) setPending((files + _ui.value.pending).distinctBy { it.id }.take(200))
        val did = (event as? GlassesEvents.MisProperties)?.did ?: (event as? GlassesEvents.MisActionResponse)?.did
        if (!did.isNullOrEmpty() && did != GlassesCommands.misDid) {
            GlassesCommands.misDid = did; prefs.edit().putString("mis_did", did).apply(); log("MIS did = $did")
        }
        if (event is GlassesEvents.P2pResult) p2pResult?.complete(event)
        when (event) {
            is GlassesEvents.WifiResult -> _ui.update { it.copy(stream = it.stream.copy(wifi = event.summary.removePrefix("Wi-Fi result "))) }
            is GlassesEvents.LiveModes -> _ui.update { it.copy(stream = it.stream.copy(modes = "支持模式 ${event.supported}，当前 ${event.current}")) }
            is GlassesEvents.LiveStatus -> {
                _ui.update { it.copy(stream = it.stream.copy(status = event.summary)) }
            }
            else -> Unit
        }
        if (event is GlassesEvents.AivsWakeUp || event is GlassesEvents.AivsInstructions) closeVoiceCapture()
        if (event is GlassesEvents.AivsWakeUp) {
            if (!_ui.value.recorder.blocksAudio) ai.onWake(event.cmd)
        }
        if (event is GlassesEvents.AivsInstructions && 3 in event.resultTypes) ai.onStopCapture()
        if (event is GlassesEvents.MisProperties) event.battery?.let { b -> _ui.update { it.copy(battery = b) } }
        _ui.update { s ->
            s.copy(events = (s.events + "${stampNow()} ${event.summary}").takeLast(50),
                media = (files + s.media).distinctBy { it.id }.take(200))
        }
        if (event is GlassesEvents.MediaReport && autoThumbnails) downloadThumbnails(files.map { it.id })
        else if (thumbCurrent != null) nextThumbnail()
    }

    private val thumbDir get() = java.io.File(app.getExternalFilesDir(null), "thumbnails").apply { mkdirs() }
    private val mass = MassFileReceiver()
    private val thumbQueue = ArrayDeque<String>()
    private var thumbCurrent: String? = null
    private var thumbStarted = 0L

    private fun thumbFile(id: String) = java.io.File(thumbDir, id.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.endsWith(".jpg")) it else "$it.jpg" })

    /** Queues thumbnail downloads for files without a saved thumbnail; one request at a time (like the official app). */
    fun downloadThumbnails(ids: List<String> = _ui.value.media.map { it.id }) = synchronized(thumbQueue) {
        ids.filter { !thumbFile(it).exists() && it != thumbCurrent && it !in thumbQueue }.forEach(thumbQueue::addLast)
        _ui.update { it.copy(thumbQueue = thumbQueue.size) }
        nextThumbnail()
    }

    private fun nextThumbnail(): Unit = synchronized(thumbQueue) {
        // Give up on a request with no data after 20 s.
        if (thumbCurrent != null && System.currentTimeMillis() - thumbStarted < 20_000) return
        thumbCurrent?.let { log("Thumbnail timeout: $it") }
        val s = session
        val id = thumbQueue.removeFirstOrNull()
        thumbCurrent = id
        _ui.update { it.copy(downloading = id, thumbQueue = thumbQueue.size) }
        if (id == null || s == null) { thumbCurrent = null; return }
        thumbStarted = System.currentTimeMillis()
        log("Requesting thumbnail $id")
        s.send(GlassesCommands.requestThumbnails(listOf(id)))
    }

    private fun handleMass(data: ByteArray) {
        if (data.size > 1 && (data[1].toInt() and 255) != MassFileReceiver.THUMBNAIL) return log("Mass cmd ${data[1].toInt() and 255} (${data.size} B) ignored")
        thumbStarted = System.currentTimeMillis()
        val file = mass.feed(data)
        if (file == null) {
            val (got, total) = mass.progress
            if (got == 1 || got % 20 == 0) log("Mass slice $got/$total")
            return
        }
        log("Thumbnail ${file.id}: ${file.content.size} B, flag=${file.flag}, crc=${if (file.crcOk) "ok" else "BAD"}")
        val target = thumbFile(file.id)
        runCatching { target.writeBytes(file.content) }
            .onSuccess { _ui.update { it.copy(thumbs = it.thumbs + (file.id to target.absolutePath)) } }
            .onFailure { log("Thumbnail save failed: ${it.message}") }
        session?.send(GlassesCommands.confirmThumbnail(file.id))
        synchronized(thumbQueue) { thumbCurrent = null }
        nextThumbnail()
    }

    private val voiceDir get() = java.io.File(app.getExternalFilesDir(null), "voice").apply { mkdirs() }
    private var voiceRaw: java.io.FileOutputStream? = null
    private var voicePayload: java.io.FileOutputStream? = null
    private var voicePackets = 0
    private var voiceBytes = 0L

    /**
     * Voice channel (L2 ch3) per VoiceMassData: b1 cmd (1 START, 2 DATA, 3 END, 4 QUIT, 65..69 recordings);
     * DATA body from offset 4: u16 massType (1 first voice, 2 follow voice, 3/4 image, 6/7 wake-up voice), u32, u16, payload.
     * Debug only: logs headers and saves files/voice/<time>.raw (length-prefixed packets) and .sbc (payloads).
     */
    private var recordPackets = 0L

    private fun handleVoice(data: ByteArray) {
        if (wtf.mahdi.glassesconnect.protocol.RecordAudio.isRecordAudio(data)) {
            // Interpreter recording stream: sample the log instead of writing debug files.
            ai.onRecordAudio(data)
            if (++recordPackets % 1000 == 1L) log("Record audio #$recordPackets size=${data.size} head=${Proto.hex(data.copyOfRange(0, minOf(data.size, 8)))}")
            return
        }
        ai.onVoice(data)
        fun u16(o: Int) = ((data[o].toInt() and 255) shl 8) or (data[o + 1].toInt() and 255)
        val cmd = if (data.size > 1) data[1].toInt() and 255 else -1
        val type = if (cmd == 2 && data.size >= 6) u16(4) else -1
        val payload = if (cmd == 2 && data.size > 12) data.copyOfRange(12, data.size) else null
        if (voiceRaw == null) {
            val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            voiceRaw = runCatching { java.io.FileOutputStream(java.io.File(voiceDir, "$name.raw")) }.getOrNull()
            voicePayload = runCatching { java.io.FileOutputStream(java.io.File(voiceDir, "$name.sbc")) }.getOrNull()
            voicePackets = 0; voiceBytes = 0
            log("Voice capture started: voice/$name.*")
        }
        runCatching {
            voiceRaw?.write(java.nio.ByteBuffer.allocate(4).putInt(data.size).array()); voiceRaw?.write(data)
            payload?.let { voicePayload?.write(it) }
        }
        voicePackets++; voiceBytes += data.size
        if (type != -1 && type != 1 && type != 2) handleVoiceImage(type, data)
        // Recording streams (0x43 translation, 0x44 speech hub) arrive ~13/s: log them like DATA, not every packet.
        if (voicePackets <= 5 || (cmd != 2 && cmd != 0x43 && cmd != 0x44) || voicePackets % 50 == 0) {
            val head = Proto.hex(data.copyOfRange(0, minOf(data.size, 24)))
            log("Voice #$voicePackets cmd=$cmd type=$type size=${data.size} head=$head")
        }
        if (cmd == 3 || cmd == 4) closeVoiceCapture()
    }

    private val aiImageDir get() = java.io.File(app.getExternalFilesDir(null), "ai-images").apply { mkdirs() }
    private val aiImageAssembler = wtf.mahdi.glassesconnect.protocol.VoiceImageAssembler()

    /**
     * Device-verified: AI images on the voice channel (MiWearVoiceHandler$onReceivedVoiceData$1$result$1.java:165-247,
     * VoiceMassData.j). Types: 3 FIRST_IMAGE (cropped), 4 FOLLOW_IMAGE, 5 IMAGE_OCR, 8/9 small/large picture
     * of conversation record, 11 IMAGE_HD_FOLLOW. Header after type: u32 BE totalLength, u16 BE contentLength.
     * Separate buffers per stream ensure interleaved type=5 metadata never truncates an in-flight type=3/4 JPEG.
     * A complete type 3 JPEG goes to [AiAssistant.onImage] (take_photo tool).
     */
    private fun handleVoiceImage(type: Int, data: ByteArray) {
        val completed = aiImageAssembler.feed(type, data) { t, total, content ->
            log("AI image type=$t total=$total content=$content")
        }
        completed.forEach(::saveAiImage)
    }

    private fun saveAiImage(item: wtf.mahdi.glassesconnect.protocol.VoiceImageAssembler.Completed) {
        val bytes = item.bytes
        if (bytes.isEmpty()) return
        val name = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date()) + "-t${item.type}.${item.ext}"
        val file = java.io.File(aiImageDir, name)
        runCatching { file.writeBytes(bytes) }
        log("AI image saved: ai-images/$name (${bytes.size} of ${item.total} B)")
        if (item.isCompletePhoto) ai.onImage(bytes, file)
    }

    private fun closeVoiceCapture() {
        aiImageAssembler.flushAll().forEach(::saveAiImage)
        if (voiceRaw == null) return
        log("Voice capture ended: $voicePackets packets, $voiceBytes B")
        runCatching { voiceRaw?.close(); voicePayload?.close() }
        voiceRaw = null; voicePayload = null
    }

    private val gallery by lazy { GallerySaver(app) }
    private val cropper by lazy { MediaCropper(app, gallery) }
    @Volatile private var p2pResult: kotlinx.coroutines.CompletableDeferred<GlassesEvents.P2pResult>? = null

    private fun syncStatus(text: String) { log("Sync: $text"); _ui.update { it.copy(syncStatus = text) } }

    /**
     * Full-size sync: Wi-Fi Direct group -> EnableWiFiP2PGC -> HTTP list -> download new plain files -> gallery.
     * Never deletes from the glasses (the official app sends DELETE /v1/files/?id=...; we skip it).
     */
    fun syncGallery() {
        if (_ui.value.syncing) return
        if (_ui.value.recorder.blocksAudio) {
            notices.post("请结束录音后再同步")
            return
        }
        val s = session ?: return log("Not connected")
        if (Build.VERSION.SDK_INT < 29) return syncStatus("需要 Android 10 及以上系统")
        _ui.update { it.copy(syncing = true) }
        val pendingAtStart = _ui.value.pending.map { it.id }.toSet()
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val sync = runCatching { MediaSync(app) }.getOrElse { syncStatus("Wi-Fi Direct 不可用：${it.message}"); _ui.update { u -> u.copy(syncing = false) }; return@launch }
            try {
                syncStatus("正在创建 Wi-Fi Direct 热点…")
                val group = sync.createGroup()
                log("P2P group ${group.ssid} @ ${group.frequency} MHz")
                val deferred = kotlinx.coroutines.CompletableDeferred<GlassesEvents.P2pResult>().also { p2pResult = it }
                syncStatus("正在请求眼镜加入热点…")
                s.send(GlassesCommands.enableP2p(group.ssid, group.password, group.frequency))
                val result = kotlinx.coroutines.withTimeoutOrNull(45_000) { deferred.await() } ?: error("眼镜未加入热点（超时）")
                if (result.code != 0L || result.ip.isEmpty()) error("眼镜拒绝连接：${GlassesEvents.P2P_CODES[result.code] ?: "错误码 ${result.code}"}")
                syncStatus("正在获取 ${result.ip} 上的媒体列表…")
                val files = MediaSync.listFiles(result.ip)
                files.forEach { log("Remote: ${it.name} ${it.mimeType} ${it.size} B id=${it.identifier}") }
                // Resolve each entry to (file to download, gallery name); skip names already in the gallery.
                val todo = mutableListOf<Pair<MediaSync.RemoteFile, MediaSync.RemoteFile>>() // (entry, download)
                val names = mutableMapOf<MediaSync.RemoteFile, String>()
                var present = 0; var skipped = 0
                for (f in files) {
                    val pick = if (f.plain) f to f.name
                        else runCatching { MediaSync.pickFromFolder(f, MediaSync.listFolder(result.ip, f)) }
                            .onFailure { log("Folder list failed ${f.name}: ${it.message}") }.getOrNull()
                    when {
                        pick == null -> skipped++
                        gallery.exists(pick.second) -> present++
                        else -> { todo += f to pick.first; names[pick.first] = pick.second }
                    }
                }
                var saved = 0
                todo.forEachIndexed { i, (entry, f) ->
                    val name = names.getValue(f)
                    syncStatus("正在下载 ${i + 1}/${todo.size}：$name")
                    val tmp = java.io.File(app.cacheDir, "dl_$name")
                    var last = 0L
                    try {
                        MediaSync.download(result.ip, f, tmp) { n ->
                            if (n - last > 2_000_000) { last = n; _ui.update { it.copy(syncStatus = "正在下载 ${i + 1}/${todo.size}：$name ${n / 1_000_000}/${f.size / 1_000_000} MB") } }
                        }
                        val added = entry.fileAdded
                        val taken = if (added > 1_000_000_000_000L) added else added.takeIf { it > 0 }?.times(1000)
                        val uri = tmp.inputStream().use { gallery.save(name, taken, it) }
                        saved++
                        log("Saved $name (${tmp.length()} B)")
                        val spec = _ui.value.cropOnSync
                        if (spec != null && !gallery.isAudio(name)) {
                            syncStatus("正在裁剪 ${i + 1}/${todo.size}：$name")
                            runCatching {
                                cropper.crop(uri, name, taken, gallery.isVideo(name), spec) { p ->
                                    _ui.update { it.copy(syncStatus = "正在裁剪 ${i + 1}/${todo.size}：$name $p%") }
                                }
                            }.onSuccess { log("Cropped copy of $name (${spec.label})") }.onFailure { log("Crop failed $name: ${it.message}") }
                        }
                    } catch (e: Exception) { log("Download failed $name: ${e.message}") } finally { tmp.delete() }
                }
                syncStatus("同步完成：新保存 $saved 个，相册已有 $present 个" +
                    if (skipped > 0) "，跳过 $skipped 个不支持文件" else "")
                setPending(_ui.value.pending.filter { it.id !in pendingAtStart })
            } catch (e: Exception) {
                syncStatus("同步失败：${e.message}")
            } finally {
                p2pResult = null
                sync.removeGroup(); sync.close()
                _ui.update { it.copy(syncing = false) }
            }
        }
    }

    fun setCropOnSync(spec: CropSpec?) {
        val value = spec?.takeUnless { it.isNone }
        prefs.edit().putString("crop_on_sync", value?.encode()).apply()
        _ui.update { it.copy(cropOnSync = value) }
    }

    /** Saves a cropped copy of a phone gallery item. Runs in the app scope, so it goes on after the viewer closes. */
    fun cropMedia(uri: android.net.Uri, name: String, takenAt: Long?, isVideo: Boolean, spec: CropSpec) {
        if (_ui.value.cropping) return
        fun status(text: String) = _ui.update { it.copy(cropStatus = text) }
        _ui.update { it.copy(cropping = true, cropStatus = "正在裁剪 $name…") }
        scope.launch {
            runCatching { cropper.crop(uri, name, takenAt, isVideo, spec) { p -> status("正在裁剪视频 $p%") } }
                .onSuccess { log("Cropped copy of $name (${spec.label})"); status("已保存裁剪副本（${spec.label}）") }
                .onFailure { log("Crop failed $name: ${it.message}"); status("裁剪失败：${it.message}") }
            _ui.update { it.copy(cropping = false) }
        }
    }

    private fun setPending(files: List<GlassesEvents.MediaFile>) {
        _ui.update { it.copy(pending = files) }
        prefs.edit().putStringSet("pending_media", files.map { f ->
            listOf(f.id, f.type, f.size, f.timestamp, f.duration ?: "").joinToString("|")
        }.toSet()).apply()
    }

    /** One-shot photo question routed through the unified vision LLM (native multimodal or custom vision fallback). */
    fun askAboutPhoto(jpeg: ByteArray, question: String): String =
        standaloneBrain.inspectImage(jpeg, question)

    /** Gallery photo Q&A routed through [StandaloneBrain.askAboutPhotoBytes]. */
    fun askAboutMedia(jpeg: ByteArray, question: String): String =
        standaloneBrain.inspectImage(jpeg, question)

    /** Copies an AI photo (files/ai-images) into the phone gallery. Blocking: call off the main thread. */
    fun saveAiPhoto(path: String) {
        val file = java.io.File(path)
        file.inputStream().use { gallery.save("AI_${file.name}", file.lastModified(), it) }
    }

    // =========================================================================
    // GlassSoul Standalone, Memory, Diary, Proactive & Optional PC Plugin APIs
    // =========================================================================

    fun startProactiveEngine() {
        proactiveManager.start(scope)
    }

    fun stopProactiveEngine() {
        proactiveManager.stop()
    }

    fun setSoulSettings(value: SoulSettings, refreshPc: Boolean = true) {
        val clean = value.sanitized()
        val prev = _soulUi.value.settings
        clean.save(prefs)
        _soulUi.update { it.copy(settings = clean) }
        if (prev.ttsProvider != clean.ttsProvider || clean.ttsProvider == SoulTtsProvider.ANDROID_TTS) {
            standaloneBrain.prewarmTtsIfNeeded()
        }
        if (prev.activePersonaId != clean.activePersonaId ||
            prev.tokensPerRiceBowl != clean.tokensPerRiceBowl ||
            prev.proactiveEnabled != clean.proactiveEnabled ||
            prev.requireWearForProactive != clean.requireWearForProactive ||
            prev.dndStartHour != clean.dndStartHour ||
            prev.dndEndHour != clean.dndEndHour
        ) {
            refreshSoulSummaryAsync()
        }
        if (prev.pcPluginEnabled != clean.pcPluginEnabled ||
            prev.pcPluginUrl != clean.pcPluginUrl ||
            prev.pcPluginToken != clean.pcPluginToken
        ) {
            pcProbe?.cancel()
            pcProbe = null
            pcSyncDebounceJob?.cancel()
            pendingConfirmations.clearAll()
            _soulUi.update { it.copy(pcConnected=false, pcCapabilities=null, pcError="", pendingConfirmations=emptyList()) }
            if (clean.isPcPluginConfigured) {
                if (refreshPc) {
                    refreshPcPlugin()
                    if (clean.pcSyncEnabled && clean.pcPluginUrl != officeBase) syncWithPcNow(manual = false)
                }
            } else {
                _soulUi.update { it.copy(pcConnected = false, pcCapabilities = null, pcError = "") }
            }
        }
    }

    /** Phone-first onboarding escape hatch: lets user enter companion home before pairing glasses. */
    fun skipOnboarding() {
        prefs.edit().putBoolean(K_ONBOARDING_SKIPPED, true).apply()
        _soulUi.update { it.copy(onboardingSkipped = true) }
    }

    /** Zero-LLM-cost playful whale pat interaction for the companion stage. */
    fun touchFishInteraction(): String {
        val nowMs = System.currentTimeMillis()
        val nextAffect = affectEngine.onFishTouch(nowMs)
        val count = _soulUi.value.fishInteractionCount + 1
        val persona = _soulUi.value.activePersona
        val line = if (!persona.moodEnabled) {
            "状态正常，随时待命。"
        } else {
            val pool = when {
                nextAffect.energy <= 35 -> listOf(
                    "困困的，轻轻摸摸鱼尾巴就好啦…",
                    "电量省着点用，陪你再聊一会儿~",
                )
                nextAffect.mood >= 35 -> listOf(
                    "哼，别戳我呆毛！不过今天心情好原谅你啦~",
                    "咕噜咕噜冒泡泡，想干饭也想陪你聊天！",
                    "再摸鱼尾巴要收一碗白饭当小费哦~",
                )
                else -> listOf(
                    "别戳啦，我在这儿认真值班呢！",
                    "咕噜…有什么想查或想记的直接说就行。",
                    "小鲸鱼收到拍拍，随时准备开工~",
                )
            }
            pool[(count - 1) % pool.size]
        }
        _soulUi.update {
            it.copy(
                affect = nextAffect,
                fishInteractionCount = count,
                fishMoodToast = line,
            )
        }
        scope.launch {
            delay(3600)
            _soulUi.update { if (it.fishInteractionCount == count) it.copy(fishMoodToast = "") else it }
        }
        return line
    }

    /** Resumes proactive companion immediately (clears backoff and today's snooze). */
    fun resumeProactive() {
        proactiveManager.resumeProactive()
        prefs.edit().remove(K_PROACTIVE_SNOOZE_DATE).apply()
        val cur = _soulUi.value.settings
        if (!cur.proactiveEnabled) {
            val enabledSettings = cur.copy(proactiveEnabled = true).sanitized()
            enabledSettings.save(prefs)
            _soulUi.update { it.copy(settings = enabledSettings) }
        }
        refreshProactiveStatus()
        notices.post("已恢复主动陪伴")
    }

    /** Mutes non-reminder proactive companion triggers for the rest of today. */
    fun snoozeProactiveToday() {
        val nowMs = System.currentTimeMillis()
        proactiveManager.snoozeForToday(nowMs)
        val todayStr = SoulModelUtils.formatLocalDate(nowMs)
        prefs.edit().putString(K_PROACTIVE_SNOOZE_DATE, todayStr).apply()
        refreshProactiveStatus()
        notices.post("今天已开启主动陪伴勿扰，明天自动恢复")
    }

    private fun refreshProactiveStatus() {
        val info = proactiveManager.currentUiStatus(buildProactiveEnvSnapshot())
        _soulUi.update {
            it.copy(
                proactiveUiStatus = info.status,
                proactiveStatusLabel = info.label,
                proactiveStatusHint = info.hint,
            )
        }
    }

    fun sendPhoneChat(
        text: String,
        imageBytes: ByteArray? = null,
        photoPath: String? = null,
        speakAloud: Boolean = false,
    ) {
        ai.sendTextFromPhone(text = text, imageBytes = imageBytes, photoPath = photoPath, speakAloud = speakAloud && !_ui.value.recorder.blocksAudio)
    }

    fun saveChatAttachmentImage(bytes: ByteArray, ext: String = "jpg"): File {
        val cleanExt = ext.trim().trimStart('.').ifEmpty { "jpg" }
        val name = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date()) + "-chat.$cleanExt"
        return File(aiImageDir, name).apply { writeBytes(bytes) }
    }

    fun replayChatAloud(text: String) {
        if (!_ui.value.recorder.blocksAudio) ai.replayTextAloud(text) else notices.post("请先结束录音")
    }

    fun resetChatContext(clearHistory: Boolean = false) {
        office.session = java.util.UUID.randomUUID().toString()
        ai.resetSession()
        if (clearHistory) {
            aiHistory.clear()
        }
        _soulUi.update { it.copy(pendingConfirmations = pendingConfirmations.listActive()) }
        notices.post(if (clearHistory) "已清空聊天记录与上下文" else "已开启全新对话上下文")
    }

    fun activatePersona(personaId: String) {
        val cleanId = personaId.trim()
        if (cleanId.isEmpty()) return
        val nextSettings = _soulUi.value.settings.copy(activePersonaId = cleanId).sanitized()
        nextSettings.save(prefs)
        val active = soulRepository.getActivePersona(cleanId)
        _soulUi.update { it.copy(settings = nextSettings, activePersona = active) }
    }

    fun upsertPersona(persona: PersonaRecord) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val safeId = persona.id.trim().ifEmpty { "persona_${UUID.randomUUID().toString().replace("-", "").take(8)}" }
                val stored = soulRepository.upsertPersona(persona.copy(id = safeId, updatedAtMs = System.currentTimeMillis()))
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
                notices.post("已保存人格：${stored.name}")
            }.onFailure { e ->
                log("Persona save failed: ${e.message}")
                notices.post("保存人格失败：${e.message}")
            }
        }
    }

    fun deletePersona(personaId: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val deleted = soulRepository.deletePersona(personaId)
                if (deleted && _soulUi.value.settings.activePersonaId == personaId) {
                    val nextSettings = _soulUi.value.settings.copy(activePersonaId = DefaultPersonas.ID_DAFEIYU)
                    nextSettings.save(prefs)
                    _soulUi.update { it.copy(settings = nextSettings) }
                }
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e ->
                log("Persona delete failed: ${e.message}")
                notices.post("删除人格失败：${e.message}")
            }
        }
    }

    fun importPersonaText(
        name: String,
        rawText: String,
        aliases: List<String> = emptyList(),
    ): PersonaRecord {
        val cleanName = name.trim().ifEmpty { "自定义人格" }
        val cleanPrompt = rawText.trim()
        require(cleanPrompt.isNotEmpty()) { "人格设定正文不能为空" }
        val id = "persona_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val record = PersonaRecord(
            id = id,
            name = cleanName,
            aliases = (aliases + cleanName).map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            systemPrompt = cleanPrompt,
            speakingStyle = "自然简洁口语短句，禁止Markdown和括号动作。",
            moodEnabled = true,
            builtIn = false,
            updatedAtMs = System.currentTimeMillis(),
            deleted = false,
        )
        val stored = soulRepository.upsertPersona(record)
        refreshSoulData()
        scheduleDebouncedPcSync()
        return stored
    }

    fun refreshSoulData() {
        scope.launch(Dispatchers.IO) {
            runCatching { refreshSoulDataSync() }
                .onFailure { e -> log("Refresh soul data failed: ${e.message}") }
        }
    }

    private fun refreshSoulSummaryAsync() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val nowMs = System.currentTimeMillis()
                val s = _soulUi.value.settings
                val todayStr = SoulModelUtils.formatLocalDate(nowMs)
                val proactiveInfo = proactiveManager.currentUiStatus(buildProactiveEnvSnapshot(), nowMs)
                val digest = standaloneBrain.buildTodayDigestSummary(nowMs)
                val latency = standaloneBrain.getLatencySummary()
                _soulUi.update {
                    it.copy(
                        activePersona = soulRepository.getActivePersona(s.activePersonaId),
                        affect = affectEngine.currentState(nowMs),
                        dailyUsage = usageLedger.getDailySummary(),
                        monthlyUsage = usageLedger.getMonthlySummary(),
                        pendingConfirmations = pendingConfirmations.listActive(),
                        proactiveLogs = soulRepository.listProactiveLogsByDate(todayStr),
                        proactiveUiStatus = proactiveInfo.status,
                        proactiveStatusLabel = proactiveInfo.label,
                        proactiveStatusHint = proactiveInfo.hint,
                        todayDigest = digest,
                        latencySummary = latency,
                    )
                }
            }
        }
    }

    private fun refreshSoulDataSync(memoryQuery: String? = null) {
        val nowMs = System.currentTimeMillis()
        val s = _soulUi.value.settings
        val todayStr = SoulModelUtils.formatLocalDate(nowMs)
        val personas = soulRepository.listPersonas(includeDeleted = false)
        val activePersona = soulRepository.getActivePersona(s.activePersonaId)
        val memories = if (memoryQuery.isNullOrBlank()) {
            soulRepository.listMemories(limit = 100)
        } else {
            soulRepository.recallMemories(query = memoryQuery, topK = 50, nowMs = nowMs, recordAccess = false).map { it.memory }
        }
        val visuals = soulRepository.listVisualMemories(limit = 80)
        val diaries = soulRepository.listDiaryEntries(limit = 60)
        val todos = soulRepository.listTodos(includeCompleted = true, limit = 100)
        val notes = soulRepository.listFlashNotes(limit = 100)
        val reminders = soulRepository.listReminders(includeFired = true, limit = 100)
        val userMd = soulRepository.getMarkdownDoc(MarkdownMemoryMerger.FILE_USER_PROFILE).content
        val personaMd = soulRepository.getMarkdownDoc(MarkdownMemoryMerger.FILE_PERSONA_NOTES).content
        val logs = soulRepository.listProactiveLogsByDate(todayStr)
        val affect = affectEngine.currentState(nowMs)
        val daily = usageLedger.getDailySummary()
        val monthly = usageLedger.getMonthlySummary()
        val proactiveInfo = proactiveManager.currentUiStatus(buildProactiveEnvSnapshot(), nowMs)
        val digest = standaloneBrain.buildTodayDigestSummary(nowMs)
        val latency = standaloneBrain.getLatencySummary()

        _soulUi.update {
            it.copy(
                personas = personas,
                activePersona = activePersona,
                affect = affect,
                dailyUsage = daily,
                monthlyUsage = monthly,
                pendingConfirmations = pendingConfirmations.listActive(),
                memories = memories,
                visualMemories = visuals,
                diaries = diaries,
                todos = todos,
                notes = notes,
                reminders = reminders,
                userProfileMd = userMd,
                personaNotesMd = personaMd,
                proactiveLogs = logs,
                proactiveUiStatus = proactiveInfo.status,
                proactiveStatusLabel = proactiveInfo.label,
                proactiveStatusHint = proactiveInfo.hint,
                todayDigest = digest,
                latencySummary = latency,
            )
        }
    }

    fun getVisualPhotoFile(visualId: String): File? = soulRepository.getVisualPhotoFile(visualId)

    fun saveMarkdownDoc(filename: String, content: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.putMarkdownDoc(filename, content)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
                notices.post("已保存 $filename")
            }.onFailure { e ->
                log("Save markdown failed: ${e.message}")
                notices.post("保存失败：${e.message}")
            }
        }
    }

    fun searchMemories(query: String) {
        scope.launch(Dispatchers.IO) {
            runCatching { refreshSoulDataSync(memoryQuery = query.trim()) }
                .onFailure { e -> log("Search memories failed: ${e.message}") }
        }
    }

    fun addManualMemory(
        content: String,
        kind: String = MemoryRecord.KIND_FACT,
        tags: List<String> = emptyList(),
    ) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.addMemory(content = clean, kind = kind, tags = tags, importance = 0.85, dedupe = true)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Add memory failed: ${e.message}") }
        }
    }

    fun deleteMemory(memoryId: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.deleteMemory(memoryId)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Delete memory failed: ${e.message}") }
        }
    }

    fun deleteVisualMemory(visualId: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.deleteVisualMemory(visualId)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Delete visual memory failed: ${e.message}") }
        }
    }

    fun generateTodayDiaryNow() {
        if (_soulUi.value.diaryGenerating) return
        _soulUi.update { it.copy(diaryGenerating = true) }
        notices.post("正在整理今日记忆并撰写《镜灵日记》…")
        scope.launch(Dispatchers.IO) {
            try {
                val nowMs = System.currentTimeMillis()
                val s = _soulUi.value.settings
                val persona = soulRepository.getActivePersona(s.activePersonaId)
                val todayRange = SoulModelUtils.localDayRangeMs(nowMs)
                val todayTurns = aiHistory.turns.value
                    .filter { it.time in todayRange.first..todayRange.second && (it.question.isNotBlank() || it.answer.isNotBlank()) }
                    .takeLast(12)
                    .map { t -> if (t.question.isNotBlank()) "用户：${t.question} -> 助手：${t.answer}" else "主动播报：${t.answer}" }
                val riceBowls = usageLedger.getDailySummary().riceBowls
                val moodJson = affectEngine.currentState(nowMs).toJsonString()
                val llmFn: ((String) -> String?)? = if (s.isLlmConfigured) {
                    { prompt ->
                        val res = openAiClient.runJsonCompletion(
                            settings = s,
                            systemPrompt = "你是一个擅长第一视角短日记与梦境碎片的陪伴人格，只输出合法 JSON 对象。",
                            userPrompt = prompt,
                            temperature = 0.7,
                        )
                        usageLedger.recordLlm(s.llmModel, res.usage, kind = UsageLedger.KIND_DIARY)
                        res.content
                    }
                } else {
                    null
                }
                val result = nightlyConsolidator.runNightlyPatrol(
                    nowMs = nowMs,
                    persona = persona,
                    todayTurns = todayTurns,
                    todayRiceBowls = riceBowls,
                    moodSnapshotJson = moodJson,
                    llmJsonFn = llmFn,
                )
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
                _soulUi.update { it.copy(diaryGenerating = false) }
                notices.post("已生成今日日记《${result.diaryEntry.title}》（去重 ${result.deduplicatedCount} 条记忆）")
            } catch (e: Exception) {
                log("Generate diary failed: ${e.message}")
                _soulUi.update { it.copy(diaryGenerating = false) }
                notices.post("生成日记失败：${e.message}")
            }
        }
    }

    fun deleteDiary(diaryId: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.deleteDiaryEntry(diaryId)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Delete diary failed: ${e.message}") }
        }
    }

    fun addTodo(
        title: String,
        dueAtMs: Long? = null,
        priority: String = TodoRecord.PRIORITY_NORMAL,
    ) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val now = System.currentTimeMillis()
                soulRepository.upsertTodo(
                    TodoRecord(
                        id = "",
                        title = clean,
                        dueAtMs = dueAtMs,
                        priority = priority,
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                )
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Add todo failed: ${e.message}") }
        }
    }

    fun completeTodo(todoId: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.completeTodo(todoId)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Complete todo failed: ${e.message}") }
        }
    }

    fun deleteTodo(todoId: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.deleteTodo(todoId)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Delete todo failed: ${e.message}") }
        }
    }

    fun addNote(content: String, tags: List<String> = emptyList()) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val now = System.currentTimeMillis()
                soulRepository.upsertFlashNote(
                    FlashNoteRecord(
                        id = "",
                        content = clean,
                        tags = tags,
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                )
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Add note failed: ${e.message}") }
        }
    }

    fun deleteNote(noteId: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.deleteFlashNote(noteId)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Delete note failed: ${e.message}") }
        }
    }

    fun addReminder(message: String, timeExpr: String) {
        val cleanMsg = message.trim()
        if (cleanMsg.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val parsed = runCatching { ChineseTimeParser.parse(timeExpr.trim(), nowMs = now) }.getOrNull()
            if (parsed == null) {
                notices.post("无法解析提醒时间：$timeExpr")
                return@launch
            }
            runCatching {
                soulRepository.upsertReminder(
                    ReminderRecord(
                        id = "",
                        message = cleanMsg,
                        triggerAtMs = parsed.triggerAtMs,
                        repeatRule = parsed.repeatRule,
                        fired = false,
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                )
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
                notices.post("已设置提醒：${parsed.normalizedLabel}")
            }.onFailure { e ->
                log("Add reminder failed: ${e.message}")
                notices.post("设置提醒失败：${e.message}")
            }
        }
    }

    fun addReminderAt(message: String, triggerAtMs: Long, repeatRule: String = "") {
        val cleanMsg = message.trim()
        if (cleanMsg.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            runCatching {
                soulRepository.upsertReminder(
                    ReminderRecord(
                        id = "",
                        message = cleanMsg,
                        triggerAtMs = triggerAtMs,
                        repeatRule = repeatRule,
                        fired = false,
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                )
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Add reminder failed: ${e.message}") }
        }
    }

    fun deleteReminder(reminderId: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                soulRepository.deleteReminder(reminderId)
                refreshSoulDataSync()
                scheduleDebouncedPcSync()
            }.onFailure { e -> log("Delete reminder failed: ${e.message}") }
        }
    }

    fun refreshBalance() {
        scope.launch(Dispatchers.IO) {
            val s = _soulUi.value.settings
            val res = balanceChecker.checkBalance(s.llmBaseUrl, s.llmApiKey)
            _soulUi.update { it.copy(balance = res) }
        }
    }

    fun testSoulTts(sampleText: String = "你好呀，我是镜灵大肥鱼，声音听起来清晰吗？") {
        testSoulTtsDraft(_soulUi.value.settings, sampleText)
    }

    // A preview owns its player so dismissing settings cannot stop a conversation.
    private val previewPlayer by lazy { wtf.mahdi.glassesconnect.ai.AudioClipPlayer("voice-preview", app.cacheDir, ::log, app) }
    private var previewJob: Job? = null
    private var previewGeneration = 0L

    fun stopTtsPreview() {
        standaloneBrain.cancelDraftPreview()
        if (!_soulUi.value.ttsTesting) return
        previewGeneration++
        previewJob?.cancel()
        previewPlayer.stop()
        _soulUi.update { it.copy(ttsTesting = false) }
    }

    fun testSoulTtsDraft(
        draft: SoulSettings,
        sampleText: String = if (draft.ttsProvider == SoulTtsProvider.MIMO)
            "谁说我在等开饭？我是在等你回来。嗯……顺便问一下，今天吃什么呀？"
            else "你好呀，我是镜灵大肥鱼，声音听起来清晰吗？",
    ) {
        stopTtsPreview()
        val id = ++previewGeneration
        fun finish(message: String) {
            scope.launch {
                if (previewGeneration == id) {
                    _soulUi.update { it.copy(ttsTesting = false) }
                    notices.post(message)
                }
            }
        }
        _soulUi.update { it.copy(ttsTesting = true) }
        notices.post("正在合成试听语音…")
        previewJob = scope.launch {
            try {
                val audio = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    standaloneBrain.synthesizeSpeechWithSettings(draft, sampleText)
                }
                if (id == previewGeneration) previewPlayer.play(audio.bytes, audio.mimeType,
                    onComplete = { finish("试听完成（${audio.provider}，${audio.latencyMs}ms）") },
                    onError = { finish("试听播放失败：$it") })
            } catch (e: Exception) {
                if (id == previewGeneration) finish("TTS 合成失败：${e.message}")
            }
        }
    }

    fun triggerProactivePreview() {
        scope.launch(Dispatchers.IO) {
            val outcome = proactiveManager.triggerManualGreetingPreview()
            refreshSoulSummaryAsync()
            val status = if (outcome.spoken) {
                "已通过眼镜试播主动问候"
            } else {
                val reasonZh = ProactiveGuard.describeBlockReason(outcome.guardDecision.blockReason)
                "防社死护栏已拦截（$reasonZh），已降级为静默手机通知"
            }
            notices.post(status)
        }
    }

    fun applyPairingQr(rawQr: String): PairingPayload? {
        val payload = parsePairingQr(rawQr) ?: run {
            notices.post("无效的 GlassSoul 配对二维码")
            return null
        }
        val next = _soulUi.value.settings.copy(
            pcPluginEnabled = true,
            pcPluginUrl = payload.url,
            pcPluginToken = payload.token,
            pcPluginName = payload.name,
        )
        setSoulSettings(next)
        notices.post("已扫码配对电脑：${payload.name}")
        return payload
    }

    private val officeBase get() = wtf.mahdi.glassesconnect.soul.pc.PeerOffice.BASE

    fun refreshPcPlugin() {
        val s = _soulUi.value.settings
        if (!s.isPcPluginConfigured) {
            _soulUi.update { it.copy(pcConnected = false, pcCapabilities = null, pcError = "") }
            return
        }
        if (pcProbe?.isActive == true) return
        pcProbe = scope.launch(Dispatchers.IO) {
            runCatching {
                pcPluginClient.fetchCapabilities(s.normalizedPcPluginUrl, s.pcPluginToken.trim())
            }.fold(
                onSuccess = { caps ->
                    if (_soulUi.value.settings.pcPluginToken != s.pcPluginToken || !_soulUi.value.settings.pcPluginEnabled) return@launch
                    val restored = !_soulUi.value.pcConnected
                    if (caps.ok && restored && s.pcPluginUrl == officeBase && _soulUi.value.settings.pcSyncEnabled) syncWithPcNow(false)
                    log("PC plugin connected: ${caps.deviceName} (tools=${caps.toolSchemasJson.size}, avail=${caps.pcToolsAvailable})")
                    _soulUi.update {
                        it.copy(
                            pcConnected = caps.ok,
                            pcCapabilities = caps,
                            pcError = if (caps.pcToolsAvailable) "" else caps.unavailableReason,
                        )
                    }
                },
                onFailure = { e ->
                    if (_soulUi.value.settings.pcPluginToken != s.pcPluginToken) return@launch
                    log("PC plugin probe failed: ${e.message}")
                    _soulUi.update {
                        it.copy(
                            pcConnected = false,
                            pcCapabilities = null,
                            pcError = e.message ?: "无法连接电脑插件",
                        )
                    }
                },
            )
        }
    }

    fun startMdnsScan() {
        pcMdnsDiscovery.start()
    }

    fun stopMdnsScan() {
        pcMdnsDiscovery.stop()
    }

    fun syncWithPcNow(manual: Boolean) {
        val s = _soulUi.value.settings
        if (!manual && !s.pcSyncEnabled) return
        if (!s.isPcPluginConfigured) {
            if (manual) notices.post("请先启用并配对 PC 插件")
            return
        }
        scope.launch(Dispatchers.IO) {
            val outcome = syncEngine.syncOnce(
                baseUrl = s.normalizedPcPluginUrl,
                token = s.pcPluginToken.trim(),
                sinceMs = s.pcLastSyncMs,
            )
            // A completed transfer must not restore a previous pairing or overwrite new model settings.
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                val current = _soulUi.value.settings
                if (!current.isPcPluginConfigured || current.pcPluginToken != s.pcPluginToken ||
                    current.normalizedPcPluginUrl != s.normalizedPcPluginUrl) return@withContext
                if (outcome.ok) {
                    SoulSettings.savePcSyncTime(prefs, outcome.serverTimeMs)
                    _soulUi.update { it.copy(settings = it.settings.copy(pcLastSyncMs = outcome.serverTimeMs)) }
                    refreshSoulData()
                }
                notices.syncFinished(outcome, manual)
            }
        }
    }

    fun approvePcConfirmation(actionId: String) {
        resolvePcConfirmationFromUi(actionId, approve = true, reason = "")
    }

    fun rejectPcConfirmation(actionId: String, reason: String = "rejected_from_phone_ui") {
        resolvePcConfirmationFromUi(actionId, approve = false, reason = reason)
    }

    private fun resolvePcConfirmationFromUi(actionId: String, approve: Boolean, reason: String) {
        pendingConfirmations.clearByActionId(actionId)
        _soulUi.update { it.copy(pendingConfirmations = pendingConfirmations.listActive()) }
        val s = _soulUi.value.settings
        if (!s.isPcPluginConfigured) {
            notices.post("PC 插件未连接")
            return
        }
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (approve) {
                    pcPluginClient.approveConfirmation(s.normalizedPcPluginUrl, s.pcPluginToken.trim(), actionId)
                } else {
                    pcPluginClient.rejectConfirmation(s.normalizedPcPluginUrl, s.pcPluginToken.trim(), actionId, reason)
                }
            }.fold(
                onSuccess = { json ->
                    val ok = json.optBoolean("ok", false)
                    val msg = json.optString("message", "").ifBlank {
                        if (approve) {
                            if (ok) "已批准执行电脑操作" else "批准失败（可能已过期）"
                        } else {
                            "已拒绝该电脑操作"
                        }
                    }
                    affectEngine.onTaskOutcome(success = ok)
                    refreshSoulSummaryAsync()
                    notices.post(msg)
                },
                onFailure = { e ->
                    log("PC confirmation action failed: ${e.message}")
                    notices.post("操作失败：${e.message}")
                },
            )
        }
    }

    private fun scheduleDebouncedPcSync() {
        val s = _soulUi.value.settings
        if (!s.isPcPluginConfigured || !s.pcSyncEnabled) return
        pcSyncDebounceJob?.cancel()
        pcSyncDebounceJob = scope.launch(Dispatchers.IO) {
            delay(5_000L)
            syncWithPcNow(manual = false)
        }
    }

    private fun getOrCreateSoulDeviceId(): String {
        val existing = prefs.getString("soul_device_id", null)?.trim().orEmpty()
        if (existing.isNotEmpty()) return existing
        val generated = "android-${UUID.randomUUID().toString().replace("-", "").take(12)}"
        prefs.edit().putString("soul_device_id", generated).apply()
        return generated
    }

    companion object {
        private const val K_ONBOARDING_SKIPPED = "onboarding_skipped"
        private const val K_PROACTIVE_SNOOZE_DATE = "soul_proactive_snooze_date"

        private fun loadPending(prefs: android.content.SharedPreferences) = prefs.getStringSet("pending_media", emptySet()).orEmpty()
            .mapNotNull { line ->
                val p = line.split("|")
                runCatching { GlassesEvents.MediaFile(p[0], p[1].toInt(), p[2].toLong(), p[3].toLong(), p[4].toLongOrNull()) }.getOrNull()
            }.sortedByDescending { it.timestamp }

        @Volatile private var instance: GlassesController? = null
        fun get(context: Context): GlassesController = instance ?: synchronized(this) {
            instance ?: GlassesController(context.applicationContext as Application).also { instance = it }
        }
    }
}
