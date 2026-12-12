package wtf.mahdi.glassesconnect.soul

import wtf.mahdi.glassesconnect.soul.companion.Sight
import wtf.mahdi.glassesconnect.soul.companion.SightRules

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import wtf.mahdi.glassesconnect.ai.AiTurn
import wtf.mahdi.glassesconnect.soul.asr.AsrProvider
import wtf.mahdi.glassesconnect.soul.emotion.AffectEngine
import wtf.mahdi.glassesconnect.soul.llm.ChatMessage
import wtf.mahdi.glassesconnect.soul.llm.LlmTurnResult
import wtf.mahdi.glassesconnect.soul.llm.OpenAiCompatClient
import wtf.mahdi.glassesconnect.soul.llm.cleanTextForVoice
import wtf.mahdi.glassesconnect.soul.memory.MemoryExtractor
import wtf.mahdi.glassesconnect.soul.memory.NightlyConsolidator
import wtf.mahdi.glassesconnect.soul.memory.PersonaRecord
import wtf.mahdi.glassesconnect.soul.memory.PromptContextBuilder
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.soul.memory.VisionIntent
import wtf.mahdi.glassesconnect.soul.memory.VisionIntentRouter
import wtf.mahdi.glassesconnect.soul.memory.VisualCaptionInput
import wtf.mahdi.glassesconnect.soul.pc.PcPluginClient
import wtf.mahdi.glassesconnect.soul.pc.PendingPcConfirmationStore
import wtf.mahdi.glassesconnect.soul.pc.isCancelReply
import wtf.mahdi.glassesconnect.soul.pc.isConfirmReply
import wtf.mahdi.glassesconnect.soul.proactive.ProactiveKind
import wtf.mahdi.glassesconnect.soul.tools.PhoneToolbox
import wtf.mahdi.glassesconnect.soul.tts.AndroidSystemTtsProvider
import wtf.mahdi.glassesconnect.soul.tts.OrderedStreamingPcmTts
import wtf.mahdi.glassesconnect.soul.tts.OrderedStreamingTts
import wtf.mahdi.glassesconnect.soul.tts.OrderedTtsChunk
import wtf.mahdi.glassesconnect.soul.tts.PersonaTtsOverride
import wtf.mahdi.glassesconnect.soul.tts.SentenceBuffer
import wtf.mahdi.glassesconnect.soul.tts.StreamingPcmTtsProvider
import wtf.mahdi.glassesconnect.soul.tts.TtsAudio
import wtf.mahdi.glassesconnect.soul.tts.TtsProvider
import wtf.mahdi.glassesconnect.soul.tts.TtsProviderFactory
import wtf.mahdi.glassesconnect.soul.usage.BalanceChecker
import wtf.mahdi.glassesconnect.soul.usage.UsageLedger
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * Live in-flight chat turn rendered in the visual streaming bubble before final [AiTurn] commit.
 */
data class StreamingChatDraft(
    val source: String,
    val userText: String,
    val partialAnswer: String,
    val photoPath: String? = null,
    val activeTool: String = "",
    val awaitingPhoto: Boolean = false,
    val startedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Structured per-turn stage latency record kept in memory (latest 30 turns) for developer diagnostics.
 */
data class LatencyRecord(
    val timestampMs: Long,
    val source: String,
    val ttsProvider: String = "",
    val vadMs: Long = -1L,
    val asrMs: Long = -1L,
    val llmFirstTokenMs: Long = -1L,
    val llmTotalMs: Long = -1L,
    val ttsFirstAudioMs: Long = -1L,
    val totalTurnMs: Long = -1L,
    val streamingPcm: Boolean = false,
)

/**
 * Percentile summary (P50 / P95 / latest) for a single pipeline stage.
 */
data class StagePercentile(
    val count: Int = 0,
    val p50Ms: Long = -1L,
    val p95Ms: Long = -1L,
    val lastMs: Long = -1L,
)

/**
 * Aggregated latency metrics across recent turns exposed to the Developer diagnostics UI.
 */
data class LatencySummary(
    val sampleCount: Int = 0,
    val vad: StagePercentile = StagePercentile(),
    val asr: StagePercentile = StagePercentile(),
    val llmFirstToken: StagePercentile = StagePercentile(),
    val ttsFirstAudio: StagePercentile = StagePercentile(),
    val totalTurn: StagePercentile = StagePercentile(),
    val recent: List<LatencyRecord> = emptyList(),
)

/**
 * Unified result returned by [StandaloneBrain] for glasses voice, photo, and phone text turns.
 */
sealed class BrainTurnResult {
    data class NeedPhoto(
        val turnId: String,
        val transcript: String,
        val photoQuestion: String,
        val visionIntent: VisionIntent,
    ) : BrainTurnResult()

    data class Done(
        val turnId: String,
        val transcript: String,
        val answer: String,
        val source: String,
        val personaId: String,
        val toolSummary: String = "",
        val endConversation: Boolean = false,
        val visualMemorySaved: Boolean = false,
        val pendingConfirmationId: String = "",
        val latencyMs: Long = 0L,
    ) : BrainTurnResult()
}

private val FAREWELL_PUNCT_RE = Regex("[\\s，。！？、,.!?；;：:“”\"'‘’（）()【】\\[\\]~～…—\\-]+")
private val FAREWELL_EXACT = setOf(
    "再见", "拜拜", "拜拜啦", "拜拜咯", "晚安拜拜", "先这样", "先这样吧", "就这样", "就这样吧",
    "好了不用了", "没事了", "结束对话", "退下", "退下吧", "不聊了", "先不聊了", "挂了吧",
    "goodbye", "bye", "byebye", "seeyou", "thatsall", "nevermind", "endchat",
)
private val POSITIVE_HINTS = listOf(
    "谢谢", "感谢", "真棒", "厉害", "好聪明", "太好了", "完美", "喜欢你", "辛苦", "牛", "给力",
    "thanks", "thank you", "awesome", "great", "good job", "love you",
)
private val MUTATING_TOOL_NAMES = setOf(
    "add_todo", "complete_todo", "add_flash_note", "set_reminder",
)

internal fun detectEndConversation(text: String): Boolean {
    val compact = FAREWELL_PUNCT_RE.replace(text.trim(), "").lowercase(Locale.US)
    if (compact.isEmpty() || compact.length > 16) return false
    return compact in FAREWELL_EXACT
}

internal fun detectPositiveSentiment(text: String): Boolean {
    val lower = text.trim().lowercase(Locale.US)
    if (lower.isEmpty()) return false
    return POSITIVE_HINTS.any { lower.contains(it) }
}

internal fun computeStagePercentile(values: List<Long>): StagePercentile {
    val valid = values.filter { it >= 0L }
    if (valid.isEmpty()) return StagePercentile()
    val sorted = valid.sorted()
    val n = sorted.size
    val p50Idx = (ceil(0.50 * n).toInt() - 1).coerceIn(0, n - 1)
    val p95Idx = (ceil(0.95 * n).toInt() - 1).coerceIn(0, n - 1)
    return StagePercentile(
        count = n,
        p50Ms = sorted[p50Idx],
        p95Ms = sorted[p95Idx],
        lastMs = valid.last(),
    )
}

/**
 * Phone-first standalone AI brain uniting glasses voice, phone text typing, glasses/phone vision,
 * living FTS4 memory, 3-axis affect, true-streaming MiMo PCM16 & multi-provider TTS, phone tools,
 * and optional PC plugin.
 *
 * Glasses voice, phone text chat, and proactive utterances all share one sliding-window conversation
 * context so users can seamlessly continue a conversation across modalities.
 */
class StandaloneBrain(
    private val asrProvider: AsrProvider,
    private val openAiClient: OpenAiCompatClient,
    private val httpClient: OkHttpClient,
    private val repository: SoulMemoryRepository,
    private val memoryExtractor: MemoryExtractor,
    private val consolidator: NightlyConsolidator,
    private val promptBuilder: PromptContextBuilder,
    private val affectEngine: AffectEngine,
    private val usageLedger: UsageLedger,
    private val balanceChecker: BalanceChecker,
    private val phoneToolbox: PhoneToolbox,
    private val pcPluginClient: PcPluginClient,
    val pendingConfirmations: PendingPcConfirmationStore,
    private val settingsProvider: () -> SoulSettings,
    private val ttsProviderFactory: ((SoulSettings, PersonaTtsOverride?) -> TtsProvider)? = null,
    private val appContext: Context? = null,
    private val extractionScope: CoroutineScope? = null,
    private val onActivePersonaSwitched: ((String) -> Unit)? = null,
    private val onMemoryMutated: (() -> Unit)? = null,
    private val onPendingConfirmationChanged: (() -> Unit)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxHistoryTurns: Int = 12,
    private val log: (String) -> Unit = {},
    private val onSpeechWarning: (String) -> Unit = {},
) {
    internal var sight: Sight? = null

    internal fun inspectImage(bytes: ByteArray, question: String): String =
        sight?.photo(bytes,question,settingsProvider().isVisionConfigured) ?: askAboutPhotoBytes(bytes,question)

    private fun sightReply(
        turnId: String, question: String, answer: String, source: String, persona: PersonaRecord, speak: Boolean,
        delta: ((String)->Unit)?, clip: ((OrderedTtsChunk)->Unit)?, pcm: ((Int,ByteArray)->Unit)?,
        cancel: AtomicBoolean?, start: Long,
    ): BrainTurnResult.Done {
        if (cancel?.get()!=true) {
            sight?.response?.value = answer
            delta?.invoke(answer)
            if (speak) emitSingleSpokenReply(answer.take(300),settingsProvider(),persona,clockMs(),clip,pcm,cancel)
        }
        return BrainTurnResult.Done(turnId,question,answer,source,persona.id,toolSummary="private-sight",latencyMs=elapsedMs(start))
    }

    private val historyLock = Any()
    private val sessionHistory = ArrayList<ChatMessage>()
    private val androidTtsLock = Any()
    private var cachedAndroidTts: AndroidSystemTtsProvider? = null

    private class ActiveTtsCancel(
        val signal: AtomicBoolean?,
        val cancelAction: () -> Unit,
    )

    private val latencyLock = Any()
    private val latencyRing = ArrayDeque<LatencyRecord>(MAX_LATENCY_RECORDS)
    private val activeTtsCancels = CopyOnWriteArrayList<ActiveTtsCancel>()

    private fun registerActiveTtsCancel(
        signal: AtomicBoolean?,
        cancelAction: () -> Unit,
    ): ActiveTtsCancel {
        val entry = ActiveTtsCancel(signal, cancelAction)
        activeTtsCancels.add(entry)
        if (signal?.get() == true) {
            runCatching { cancelAction() }
        }
        return entry
    }

    /**
     * Immediately cancels active in-flight TTS synthesis (including OkHttp `Call.cancel()` on stalled
     * MiMo SSE streams and unblocking ordered drain threads) for instant millisecond barge-in.
     *
     * When [targetSignal] is non-null, sets it to `true` and cancels only active TTS streams bound
     * to that turn signal; when `null`, cancels all active TTS streams across turns.
     */
    fun cancelActiveTts(targetSignal: AtomicBoolean? = null) {
        targetSignal?.set(true)
        for (entry in activeTtsCancels) {
            if (targetSignal == null || entry.signal === targetSignal) {
                runCatching { entry.cancelAction() }
            }
        }
    }

    fun getSessionHistory(): List<ChatMessage> = synchronized(historyLock) {
        sessionHistory.toList()
    }

    fun recordExchange(userText: String, assistantText: String) {
        val u = userText.trim()
        val a = assistantText.trim()
        if (u.isEmpty() && a.isEmpty()) return
        synchronized(historyLock) {
            if (u.isNotEmpty()) sessionHistory.add(ChatMessage(role = "user", content = u))
            if (a.isNotEmpty()) sessionHistory.add(ChatMessage(role = "assistant", content = a))
            val cap = maxHistoryTurns.coerceAtLeast(1) * 2
            if (sessionHistory.size > cap) {
                sessionHistory.subList(0, sessionHistory.size - cap).clear()
            }
        }
    }

    fun recordProactiveUtterance(proactiveText: String) {
        val clean = proactiveText.trim()
        if (clean.isEmpty()) return
        synchronized(historyLock) {
            sessionHistory.add(ChatMessage(role = "assistant", content = clean))
            val cap = maxHistoryTurns.coerceAtLeast(1) * 2
            if (sessionHistory.size > cap) {
                sessionHistory.subList(0, sessionHistory.size - cap).clear()
            }
        }
    }

    fun resetSession() {
        sight?.reset()
        synchronized(historyLock) {
            sessionHistory.clear()
        }
        pendingConfirmations.clearAll()
        onPendingConfirmationChanged?.invoke()
    }

    fun close() {
        cancelActiveTts()
        synchronized(androidTtsLock) {
            runCatching { cachedAndroidTts?.close() }
            cachedAndroidTts = null
        }
    }

    /** Returns P50 / P95 stage latency statistics across the last 30 turns. */
    fun getLatencySummary(): LatencySummary = synchronized(latencyLock) {
        val snapshot = latencyRing.toList()
        if (snapshot.isEmpty()) return LatencySummary()
        LatencySummary(
            sampleCount = snapshot.size,
            vad = computeStagePercentile(snapshot.map { it.vadMs }),
            asr = computeStagePercentile(snapshot.map { it.asrMs }),
            llmFirstToken = computeStagePercentile(snapshot.map { it.llmFirstTokenMs }),
            ttsFirstAudio = computeStagePercentile(snapshot.map { it.ttsFirstAudioMs }),
            totalTurn = computeStagePercentile(snapshot.map { it.totalTurnMs }),
            recent = snapshot,
        )
    }

    internal fun recordLatency(record: LatencyRecord) {
        synchronized(latencyLock) {
            if (latencyRing.size >= MAX_LATENCY_RECORDS) {
                latencyRing.removeFirst()
            }
            latencyRing.addLast(record)
        }
    }

    /**
     * Zero-LLM strictly grounded 1-line daily digest ("今日小记") for the idle companion stage.
     * Built exclusively from local usage ledger, todos, reminders, visual memories, and diaries.
     */
    fun buildTodayDigestSummary(nowMs: Long = clockMs()): String {
        val todayStr = SoulModelUtils.formatLocalDate(nowMs)
        val (dayStart, dayEnd) = SoulModelUtils.localDayRangeMs(nowMs)
        val daily = usageLedger.getDailySummary()
        val openTodos = repository.listTodos(includeCompleted = false, limit = 50).size
        val todayReminders = repository.listReminders(includeFired = false, limit = 50)
            .count { it.triggerAtMs in dayStart..dayEnd }
        val todayVisuals = repository.listVisualMemoriesInRange(dayStart, dayEnd).size
        val todayDiary = repository.getDiaryEntryByDate(todayStr)

        val segments = ArrayList<String>(4)
        if (daily.turnsCount > 0) {
            segments.add("今日聊了 ${daily.turnsCount} 轮")
        }
        if (daily.riceBowls >= 0.05) {
            segments.add("干了 ${String.format(Locale.US, "%.1f", daily.riceBowls)} 碗饭")
        }
        if (todayVisuals > 0) {
            segments.add("存了 $todayVisuals 张视觉记忆")
        }
        if (openTodos > 0) {
            segments.add("$openTodos 件待办")
        }
        if (todayReminders > 0) {
            segments.add("$todayReminders 条今日提醒")
        }
        if (todayDiary != null && todayDiary.title.isNotBlank() && segments.size < 3) {
            segments.add("日记《${todayDiary.title.take(12)}》")
        }

        return if (segments.isEmpty()) {
            "今日还没开聊，随时喊我或打字聊两句。"
        } else {
            segments.take(3).joinToString(" · ")
        }
    }

    /**
     * Best-effort background warmup for local Android TTS so the first spoken sentence has minimal latency.
     */
    fun prewarmTtsIfNeeded() {
        val ctx = appContext ?: return
        val settings = settingsProvider()
        val persona = runCatching { repository.getActivePersona(settings.activePersonaId) }.getOrNull()
        val override = persona?.let { resolvePersonaTtsOverride(it) }
        val effectiveProvider = override?.provider ?: settings.ttsProvider
        val usesAndroid = effectiveProvider == SoulTtsProvider.ANDROID_TTS ||
            (effectiveProvider == SoulTtsProvider.MIMO && !isMimoReady(settings)) ||
            (effectiveProvider == SoulTtsProvider.BREEZEBLUE && !settings.hasBreezeBlueVoice(override?.voiceId)) ||
            (effectiveProvider == SoulTtsProvider.CUSTOM_HTTP && settings.customTtsUrl.isBlank())
        if (!usesAndroid) return
        val scope = extractionScope
        if (scope != null) {
            scope.launch(Dispatchers.IO) {
                getOrCreateAndroidTts(ctx).prewarm()
            }
        } else {
            getOrCreateAndroidTts(ctx).prewarm()
        }
    }

    /**
     * Full glasses voice turn:
     * ASR -> usage -> pending PC confirmation -> persona switch -> farewell -> vision router ->
     * explicit memory command -> AffectEngine -> PromptContextBuilder -> OpenAI stream + tools ->
     * OrderedStreamingPcmTts (MiMo PCM16) or OrderedStreamingTts (clips) -> usage + async memory extraction.
     */
    fun processGlassesVoiceTurn(
        wavBytes: ByteArray,
        sessionId: String = DEFAULT_SESSION_ID,
        vadMs: Long = -1L,
        onTranscript: ((String) -> Unit)? = null,
        onTextDelta: ((String) -> Unit)? = null,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)? = null,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)? = null,
        onToolActive: ((String) -> Unit)? = null,
        cancelSignal: AtomicBoolean? = null,
    ): BrainTurnResult {
        val t0 = System.nanoTime()
        val turnId = newTurnId()
        val settings = settingsProvider()
        val persona = repository.getActivePersona(settings.activePersonaId)

        val asr = asrProvider.transcribe(wavBytes, settings.asrLanguage)
        val asrMs = elapsedMs(t0)
        if (asr.audioSeconds > 0.0) {
            usageLedger.recordAsr(settings.asrModel, asr.audioSeconds, createdAtMs = clockMs())
        }
        val transcript = asr.text.trim()
        log("AI standalone ASR ${asrMs}ms chars=${transcript.length}")
        if (transcript.isEmpty()) {
            return BrainTurnResult.Done(
                turnId = turnId,
                transcript = "",
                answer = "",
                source = AiTurn.SOURCE_GLASSES,
                personaId = persona.id,
                endConversation = true,
                latencyMs = elapsedMs(t0),
            )
        }
        onTranscript?.invoke(transcript)

        return processSpokenOrTypedTurn(
            turnId = turnId,
            transcript = transcript,
            sessionId = sessionId,
            source = AiTurn.SOURCE_GLASSES,
            allowGlassesPhoto = true,
            speakAloud = true,
            startedNano = t0,
            vadMs = vadMs,
            asrMs = asrMs,
            onTextDelta = onTextDelta,
            onAudioChunk = onAudioChunk,
            onPcmChunk = onPcmChunk,
            onToolActive = onToolActive,
            cancelSignal = cancelSignal,
        )
    }

    /**
     * Completes a pending glasses Bluetooth photo turn (either [VisionIntent.VISUAL_MEMORY] or [VisionIntent.INSPECT]).
     */
    fun processGlassesPhotoTurn(
        pendingPhoto: BrainTurnResult.NeedPhoto,
        jpegBytes: ByteArray,
        sessionId: String = DEFAULT_SESSION_ID,
        onTextDelta: ((String) -> Unit)? = null,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)? = null,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)? = null,
        onToolActive: ((String) -> Unit)? = null,
        cancelSignal: AtomicBoolean? = null,
    ): BrainTurnResult {
        require(jpegBytes.isNotEmpty()) { "jpegBytes must not be empty" }
        val t0 = System.nanoTime()
        val settings = settingsProvider()
        val persona = repository.getActivePersona(settings.activePersonaId)
        val nowMs = clockMs()
        sight?.photo(jpegBytes,pendingPhoto.transcript,settings.isVisionConfigured) { cancelSignal?.get()==true }?.let {
            return sightReply(pendingPhoto.turnId,pendingPhoto.transcript,it,AiTurn.SOURCE_GLASSES,persona,true,
                onTextDelta,onAudioChunk,onPcmChunk,cancelSignal,t0)
        }

        if (pendingPhoto.visionIntent == VisionIntent.VISUAL_MEMORY && settings.memoryEnabled) {
            return handleVisualMemoryCapture(
                turnId = pendingPhoto.turnId,
                transcript = pendingPhoto.transcript,
                jpegBytes = jpegBytes,
                sessionId = sessionId,
                source = AiTurn.SOURCE_GLASSES,
                settings = settings,
                persona = persona,
                speakAloud = true,
                nowMs = nowMs,
                startedNano = t0,
                onTextDelta = onTextDelta,
                onAudioChunk = onAudioChunk,
                onPcmChunk = onPcmChunk,
                cancelSignal = cancelSignal,
            )
        }

        return executePhotoLlmTurn(
            turnId = pendingPhoto.turnId,
            transcript = pendingPhoto.transcript,
            photoQuestion = pendingPhoto.photoQuestion,
            jpegBytes = jpegBytes,
            sessionId = sessionId,
            source = AiTurn.SOURCE_GLASSES,
            settings = settings,
            persona = persona,
            speakAloud = true,
            nowMs = nowMs,
            startedNano = t0,
            onTextDelta = onTextDelta,
            onAudioChunk = onAudioChunk,
            onPcmChunk = onPcmChunk,
            onToolActive = onToolActive,
            cancelSignal = cancelSignal,
        )
    }

    /**
     * Unified phone text chat turn sharing the exact same conversation history, persona, living memory,
     * tools, PC plugin confirmations, and optional image understanding.
     * Silent by default (`speakAloud = false`) to avoid accidental speaker playback.
     */
    fun processPhoneTextTurn(
        text: String,
        sessionId: String = DEFAULT_SESSION_ID,
        imageBytes: ByteArray? = null,
        photoPath: String? = null,
        speakAloud: Boolean = false,
        onTextDelta: ((String) -> Unit)? = null,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)? = null,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)? = null,
        onToolActive: ((String) -> Unit)? = null,
        cancelSignal: AtomicBoolean? = null,
    ): BrainTurnResult.Done {
        val t0 = System.nanoTime()
        val turnId = newTurnId()
        val settings = settingsProvider()
        val persona = repository.getActivePersona(settings.activePersonaId)
        val cleanText = text.trim()

        if (cleanText.isEmpty() && (imageBytes == null || imageBytes.isEmpty())) {
            return BrainTurnResult.Done(
                turnId = turnId,
                transcript = "",
                answer = "",
                source = AiTurn.SOURCE_TEXT,
                personaId = persona.id,
                latencyMs = elapsedMs(t0),
            )
        }

        if (imageBytes != null && imageBytes.isNotEmpty()) {
            val nowMs = clockMs()
            val effectiveText = cleanText.ifEmpty { "帮我看看这张照片" }
            sight?.photo(imageBytes,effectiveText,settings.isVisionConfigured) { cancelSignal?.get()==true }?.let {
                return sightReply(turnId,effectiveText,it,AiTurn.SOURCE_TEXT,persona,speakAloud,
                    onTextDelta,onAudioChunk,onPcmChunk,cancelSignal,t0)
            }
            val visDecision = VisionIntentRouter.detect(effectiveText)
            return if (visDecision.intent == VisionIntent.VISUAL_MEMORY && settings.memoryEnabled) {
                handleVisualMemoryCapture(
                    turnId = turnId,
                    transcript = effectiveText,
                    jpegBytes = imageBytes,
                    sessionId = sessionId,
                    source = AiTurn.SOURCE_TEXT,
                    settings = settings,
                    persona = persona,
                    speakAloud = speakAloud,
                    nowMs = nowMs,
                    startedNano = t0,
                    onTextDelta = onTextDelta,
                    onAudioChunk = onAudioChunk,
                    onPcmChunk = onPcmChunk,
                    cancelSignal = cancelSignal,
                )
            } else {
                executePhotoLlmTurn(
                    turnId = turnId,
                    transcript = effectiveText,
                    photoQuestion = effectiveText,
                    jpegBytes = imageBytes,
                    sessionId = sessionId,
                    source = AiTurn.SOURCE_TEXT,
                    settings = settings,
                    persona = persona,
                    speakAloud = speakAloud,
                    nowMs = nowMs,
                    startedNano = t0,
                    onTextDelta = onTextDelta,
                    onAudioChunk = onAudioChunk,
                    onPcmChunk = onPcmChunk,
                    onToolActive = onToolActive,
                    cancelSignal = cancelSignal,
                )
            }
        }

        val outcome = processSpokenOrTypedTurn(
            turnId = turnId,
            transcript = cleanText,
            sessionId = sessionId,
            source = AiTurn.SOURCE_TEXT,
            allowGlassesPhoto = false,
            speakAloud = speakAloud,
            startedNano = t0,
            vadMs = -1L,
            asrMs = -1L,
            onTextDelta = onTextDelta,
            onAudioChunk = onAudioChunk,
            onPcmChunk = onPcmChunk,
            onToolActive = onToolActive,
            cancelSignal = cancelSignal,
        )
        return when (outcome) {
            is BrainTurnResult.Done -> outcome
            is BrainTurnResult.NeedPhoto -> BrainTurnResult.Done(
                turnId = turnId,
                transcript = cleanText,
                answer = "这个问题需要看到画面哦，可以点左下角附带一张照片发给我，或者戴眼镜问我。",
                source = AiTurn.SOURCE_TEXT,
                personaId = persona.id,
                latencyMs = elapsedMs(t0),
            )
        }
    }

    /**
     * One-shot gallery photo Q&A routed through the unified vision LLM (native multimodal primary LLM
     * or configured custom vision fallback), completely replacing legacy GeminiVision.
     */
    fun askAboutPhotoBytes(jpegBytes: ByteArray, question: String): String {
        require(jpegBytes.isNotEmpty()) { "jpegBytes must not be empty" }
        val settings = settingsProvider()
        if (!settings.isVisionConfigured) {
            throw IllegalStateException("尚未配置视觉模型，请在「设置 -> 大模型与视觉」开启主模型原生识图或填写自定义视觉模型。")
        }
        val cleanQuestion = question.trim().ifEmpty { "这张照片里有什么？" }
        val nowMs = clockMs()
        val res = openAiClient.runPhotoTurnStream(
            settings = settings,
            systemPrompt = GALLERY_VISION_SYSTEM_PROMPT,
            history = emptyList(),
            userText = cleanQuestion,
            photoQuestion = cleanQuestion,
            jpegBytes = jpegBytes,
            toolsJson = null,
            toolExecutor = null,
            photoLog = log,
            onTextChunk = null,
        )
        usageLedger.recordLlm(settings.effectiveVisionModel, res.usage, kind = UsageLedger.KIND_LLM, createdAtMs = nowMs)
        return res.answer.trim().ifEmpty { "未能识别出照片中的内容。" }
    }

    /**
     * Synthesizes a single spoken line using the active persona's voice override and current affect tone.
     */
    fun synthesizeSpeech(text: String, toneHintOverride: String? = null): TtsAudio {
        val settings = settingsProvider()
        val persona = repository.getActivePersona(settings.activePersonaId)
        val nowMs = clockMs()
        val toneHint = toneHintOverride ?: resolveToneHint(settings, persona, nowMs)
        val cleanText = cleanTextForVoice(text).ifBlank { "好的。" }
        val provider = createTtsProvider(settings, resolvePersonaTtsOverride(persona))
        val audio = provider.synthesize(cleanText, toneHint)
        usageLedger.recordTts(audio.provider, cleanText.length, createdAtMs = nowMs)
        return audio
    }
    private val previewProvider = java.util.concurrent.atomic.AtomicReference<StreamingPcmTtsProvider?>()
    fun cancelDraftPreview() { previewProvider.getAndSet(null)?.cancelActive() }


    /**
     * Zero-side-effect TTS synthesis using unsaved [draftSettings] for the Settings "试听当前声线" preview.
     * NEVER persists preferences, NEVER modifies active settings, NEVER writes usage ledger, and NEVER triggers PC sync.
     */
    fun synthesizeSpeechWithSettings(
        draftSettings: SoulSettings,
        text: String,
        toneHintOverride: String? = null,
    ): TtsAudio {
        val cleanDraft = draftSettings.sanitized()
        val nowMs = clockMs()
        val toneHint = toneHintOverride ?: if (cleanDraft.emotionEnabled && cleanDraft.emotionDrivesTts) {
            affectEngine.voiceToneHint(nowMs)
        } else {
            ""
        }
        val cleanText = cleanTextForVoice(text).ifBlank { "你好呀，声音听起来清晰吗？" }
        val provider = createDraftTtsProvider(cleanDraft)
        val cancellable = provider as? StreamingPcmTtsProvider
        previewProvider.set(cancellable)
        return try {
            provider.synthesize(cleanText, toneHint)
        } finally {
            previewProvider.compareAndSet(cancellable, null)
        }
    }

    /**
     * Produces a concise in-character spoken line and synthesized audio for [ProactiveManager].
     * Uses [promptHint] directly as a zero-failure fallback when offline or for urgent reminders/alerts.
     */
    fun generateProactiveSpeech(
        kind: ProactiveKind,
        promptHint: String,
    ): Pair<String, TtsAudio> {
        val settings = settingsProvider()
        val persona = repository.getActivePersona(settings.activePersonaId)
        val nowMs = clockMs()
        val fallbackLine = cleanTextForVoice(promptHint).ifBlank { "嗨，我在这儿呢。" }

        val shouldPolishWithLlm = settings.isLlmConfigured && (
            kind == ProactiveKind.MORNING_GREETING ||
                kind == ProactiveKind.EVENING_GREETING ||
                kind == ProactiveKind.IDLE_CHITCHAT
            )

        val spokenLine = if (shouldPolishWithLlm) {
            runCatching {
                val affectLine = if (settings.emotionEnabled) affectEngine.affectPromptLine(nowMs) else ""
                val sysPrompt = promptBuilder.buildSystemPrompt(
                    persona = persona,
                    transcript = promptHint,
                    nowMs = nowMs,
                    affectLine = affectLine,
                    extraSections = listOf("【主动播报任务】请基于素材用你当前的人格润色为1到2句亲切自然的口语问候，绝不使用Markdown或括号动作。"),
                    memoryEnabledOverride = settings.memoryEnabled,
                    recallTopKOverride = 2,
                )
                val res = openAiClient.runJsonCompletion(
                    settings = settings,
                    systemPrompt = sysPrompt,
                    userPrompt = "主动问候素材：$promptHint\n请直接输出1到2句最终要朗读的口语文本。",
                    temperature = 0.6,
                )
                usageLedger.recordLlm(settings.llmModel, res.usage, kind = UsageLedger.KIND_DIARY, createdAtMs = nowMs)
                cleanTextForVoice(res.content).takeIf { it.length in 2..160 } ?: fallbackLine
            }.getOrDefault(fallbackLine)
        } else {
            fallbackLine
        }

        val audio = synthesizeSpeech(spokenLine)
        recordProactiveUtterance(spokenLine)
        return spokenLine to audio
    }

    private fun processSpokenOrTypedTurn(
        turnId: String,
        transcript: String,
        sessionId: String,
        source: String,
        allowGlassesPhoto: Boolean,
        speakAloud: Boolean,
        startedNano: Long,
        vadMs: Long,
        asrMs: Long,
        onTextDelta: ((String) -> Unit)?,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)?,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)?,
        onToolActive: ((String) -> Unit)?,
        cancelSignal: AtomicBoolean?,
    ): BrainTurnResult {
        val settings = settingsProvider()
        val persona = repository.getActivePersona(settings.activePersonaId)
        val nowMs = clockMs()
        val wantAudio = speakAloud && (onAudioChunk != null || onPcmChunk != null)

        // 1. Check active PendingPcConfirmation first (voice/text "确认执行" or "取消")
        val pendingConfirm = pendingConfirmations.getActive(sessionId)
        if (pendingConfirm != null) {
            if (isConfirmReply(transcript)) {
                return handlePendingConfirmationDecision(
                    turnId = turnId,
                    transcript = transcript,
                    sessionId = sessionId,
                    source = source,
                    settings = settings,
                    persona = persona,
                    actionId = pendingConfirm.actionId,
                    toolName = pendingConfirm.toolName,
                    approve = true,
                    speakAloud = wantAudio,
                    nowMs = nowMs,
                    startedNano = startedNano,
                    onTextDelta = onTextDelta,
                    onAudioChunk = onAudioChunk,
                    onPcmChunk = onPcmChunk,
                    cancelSignal = cancelSignal,
                )
            }
            if (isCancelReply(transcript)) {
                return handlePendingConfirmationDecision(
                    turnId = turnId,
                    transcript = transcript,
                    sessionId = sessionId,
                    source = source,
                    settings = settings,
                    persona = persona,
                    actionId = pendingConfirm.actionId,
                    toolName = pendingConfirm.toolName,
                    approve = false,
                    speakAloud = wantAudio,
                    nowMs = nowMs,
                    startedNano = startedNano,
                    onTextDelta = onTextDelta,
                    onAudioChunk = onAudioChunk,
                    onPcmChunk = onPcmChunk,
                    cancelSignal = cancelSignal,
                )
            }
        }

        // 2. Voice/text persona switching ("切换大肥鱼模式" / "换成效率助手")
        val matchedPersonaId = repository.matchPersonaSwitchAlias(transcript)
        if (matchedPersonaId != null && matchedPersonaId != persona.id) {
            val nextPersona = repository.getActivePersona(matchedPersonaId)
            onActivePersonaSwitched?.invoke(nextPersona.id)
            val reply = "好的，已经切换到${nextPersona.name}了，有什么我可以帮你的？"
            onTextDelta?.invoke(reply)
            if (wantAudio) {
                emitSingleSpokenReply(
                    text = reply,
                    settings = settings.copy(activePersonaId = nextPersona.id),
                    persona = nextPersona,
                    nowMs = nowMs,
                    onAudioChunk = onAudioChunk,
                    onPcmChunk = onPcmChunk,
                    cancelSignal = cancelSignal,
                )
            }
            recordExchange(transcript, reply)
            return BrainTurnResult.Done(
                turnId = turnId,
                transcript = transcript,
                answer = reply,
                source = source,
                personaId = nextPersona.id,
                toolSummary = "persona:${nextPersona.id}",
                latencyMs = elapsedMs(startedNano),
            )
        }

        // 3. Explicit farewell detection (glasses continuous chat cleanly exits)
        if (allowGlassesPhoto && detectEndConversation(transcript)) {
            sight?.reset()
            val bye = "好的，有需要随时叫我。"
            onTextDelta?.invoke(bye)
            if (wantAudio) {
                emitSingleSpokenReply(
                    text = bye,
                    settings = settings,
                    persona = persona,
                    nowMs = nowMs,
                    onAudioChunk = onAudioChunk,
                    onPcmChunk = onPcmChunk,
                    cancelSignal = cancelSignal,
                )
            }
            recordExchange(transcript, bye)
            return BrainTurnResult.Done(
                turnId = turnId,
                transcript = transcript,
                answer = bye,
                source = source,
                personaId = persona.id,
                endConversation = true,
                latencyMs = elapsedMs(startedNano),
            )
        }

        sight?.let { desk ->
            val direct = desk.answerDraft(transcript) ?: desk.lookup(transcript)
            if (direct != null) return sightReply(turnId,transcript,direct,source,persona,wantAudio,
                onTextDelta,onAudioChunk,onPcmChunk,cancelSignal,startedNano)
            val last = desk.recent()
            if (last != null && desk.canFollow(transcript) && SightRules.objectName(transcript)==null) {
                val answer = inspectImage(last,transcript)
                return sightReply(turnId,transcript,answer,source,persona,wantAudio,onTextDelta,onAudioChunk,onPcmChunk,cancelSignal,startedNano)
            }
            if (allowGlassesPhoto && SightRules.needsImage(transcript)) {
                desk.reset()
                return BrainTurnResult.NeedPhoto(turnId,transcript,transcript,VisionIntent.INSPECT)
            }
            desk.reset()
        }

        // 4. Glasses fast-path VisionIntentRouter (VISUAL_MEMORY gated by memoryEnabled; INSPECT)
        if (allowGlassesPhoto) {
            val visDecision = VisionIntentRouter.detect(transcript)
            if (visDecision.needPhoto) {
                val effectiveIntent = if (visDecision.intent == VisionIntent.VISUAL_MEMORY && !settings.memoryEnabled) {
                    VisionIntent.INSPECT
                } else {
                    visDecision.intent
                }
                return BrainTurnResult.NeedPhoto(
                    turnId = turnId,
                    transcript = transcript,
                    photoQuestion = visDecision.photoQuestion.ifBlank { transcript },
                    visionIntent = effectiveIntent,
                )
            }
        }

        // 5. Synchronous explicit remember / forget fast path
        memoryExtractor.enabled = settings.memoryEnabled
        memoryExtractor.autoExtract = settings.memoryAutoExtract
        if (settings.memoryEnabled) {
            val explicit = memoryExtractor.tryHandleExplicitCommand(
                transcript = transcript,
                sessionId = sessionId,
                skipIfVisual = allowGlassesPhoto,
                nowMs = nowMs,
            )
            if (explicit != null) {
                onMemoryMutated?.invoke()
                onTextDelta?.invoke(explicit.spokenReply)
                if (wantAudio) {
                    emitSingleSpokenReply(
                        text = explicit.spokenReply,
                        settings = settings,
                        persona = persona,
                        nowMs = nowMs,
                        onAudioChunk = onAudioChunk,
                        onPcmChunk = onPcmChunk,
                        cancelSignal = cancelSignal,
                    )
                }
                recordExchange(transcript, explicit.spokenReply)
                return BrainTurnResult.Done(
                    turnId = turnId,
                    transcript = transcript,
                    answer = explicit.spokenReply,
                    source = source,
                    personaId = persona.id,
                    toolSummary = "memory:${explicit.action}",
                    latencyMs = elapsedMs(startedNano),
                )
            }
        }

        // 6. Standard LLM + Tool Loop + Optional Streaming TTS (PCM16 fast path or Clip queue)
        if (settings.emotionEnabled) {
            affectEngine.onUserChat(nowMs = nowMs, positiveSentiment = detectPositiveSentiment(transcript))
        }

        val affectLine = if (settings.emotionEnabled) affectEngine.affectPromptLine(nowMs) else ""
        val extraSections = buildList {
            if (allowGlassesPhoto) {
                add(
                    "如果用户的问题必须看到当前画面、物体、屏幕或文字才能回答，切勿编造，请严格只输出一行：" +
                        "[NEED_PHOTO] <简短说明需要拍什么>",
                )
            }
        }
        val sysPrompt = promptBuilder.buildSystemPrompt(
            persona = persona,
            transcript = transcript,
            nowMs = nowMs,
            affectLine = affectLine,
            extraSections = extraSections,
            memoryEnabledOverride = settings.memoryEnabled,
        )

        val toolsArray = buildToolsJsonArray()
        val mutatedByTool = AtomicBoolean(false)
        val anyToolError = AtomicBoolean(false)
        val capturedConfirmations = ArrayList<Triple<String, String, String>>()

        val wrappedExecutor: (String, String) -> String = { toolName, argsJson ->
            onToolActive?.invoke(toolName)
            val rawOut = phoneToolbox.executeTool(toolName, argsJson, sessionId)
            if (toolName in MUTATING_TOOL_NAMES) mutatedByTool.set(true)
            runCatching {
                val obj = JSONObject(rawOut)
                when (obj.optString("status", "")) {
                    "error" -> anyToolError.set(true)
                    "pending_confirmation" -> {
                        val cid = obj.optString("confirmation_id", "").ifBlank { obj.optString("action_id", "") }
                        val summary = obj.optString("summary", "")
                        if (cid.isNotBlank()) {
                            capturedConfirmations.add(Triple(cid, toolName, summary))
                            pendingConfirmations.put(sessionId, cid, toolName, summary)
                            onPendingConfirmationChanged?.invoke()
                        }
                    }
                }
            }
            rawOut
        }

        val run = runStreamingWithOptionalTts(
            settings = settings,
            persona = persona,
            speakAloud = wantAudio,
            nowMs = nowMs,
            onTextDelta = onTextDelta,
            onAudioChunk = onAudioChunk,
            onPcmChunk = onPcmChunk,
            cancelSignal = cancelSignal,
        ) { chunkCallback ->
            openAiClient.runTextTurnStream(
                settings = settings,
                systemPrompt = sysPrompt,
                history = getSessionHistory(),
                userText = transcript,
                allowNeedPhoto = allowGlassesPhoto,
                toolsJson = toolsArray,
                toolExecutor = wrappedExecutor,
                onTextChunk = chunkCallback,
            )
        }
        val llmRes = run.llmRes

        usageLedger.recordLlm(settings.llmModel, llmRes.usage, kind = UsageLedger.KIND_LLM, createdAtMs = nowMs)

        if (llmRes.needPhoto && allowGlassesPhoto) {
            return BrainTurnResult.NeedPhoto(
                turnId = turnId,
                transcript = transcript,
                photoQuestion = llmRes.photoQuestion.ifBlank { transcript },
                visionIntent = VisionIntent.INSPECT,
            )
        }

        if (llmRes.pendingConfirmationId.isNotEmpty() &&
            capturedConfirmations.none { it.first == llmRes.pendingConfirmationId }
        ) {
            pendingConfirmations.put(sessionId, llmRes.pendingConfirmationId, "pc_tool", llmRes.answer)
            onPendingConfirmationChanged?.invoke()
        }

        if (wantAudio && run.emittedAudioUnits == 0 && llmRes.answer.isNotBlank() && cancelSignal?.get() != true) {
            emitSingleSpokenReply(
                text = llmRes.answer,
                settings = settings,
                persona = persona,
                nowMs = nowMs,
                onAudioChunk = onAudioChunk,
                onPcmChunk = onPcmChunk,
                cancelSignal = cancelSignal,
            )
        }

        if (settings.emotionEnabled && llmRes.toolTrace.isNotEmpty()) {
            affectEngine.onTaskOutcome(success = !anyToolError.get(), nowMs = nowMs)
        }
        if (mutatedByTool.get()) {
            onMemoryMutated?.invoke()
        }

        recordExchange(transcript, llmRes.answer)
        triggerPostTurnMemoryExtraction(settings, sessionId, transcript, llmRes.answer)

        val totalMs = elapsedMs(startedNano)
        recordLatency(
            LatencyRecord(
                timestampMs = nowMs,
                source = source,
                ttsProvider = run.ttsProviderName,
                vadMs = vadMs,
                asrMs = asrMs,
                llmFirstTokenMs = run.llmFirstTokenMs,
                llmTotalMs = run.llmTotalMs,
                ttsFirstAudioMs = run.ttsFirstAudioMs,
                totalTurnMs = totalMs,
                streamingPcm = run.usedStreamingPcm,
            ),
        )

        return BrainTurnResult.Done(
            turnId = turnId,
            transcript = transcript,
            answer = llmRes.answer,
            source = source,
            personaId = persona.id,
            toolSummary = llmRes.toolTrace.joinToString(", "),
            endConversation = false,
            visualMemorySaved = false,
            pendingConfirmationId = llmRes.pendingConfirmationId,
            latencyMs = totalMs,
        )
    }

    private fun handlePendingConfirmationDecision(
        turnId: String,
        transcript: String,
        sessionId: String,
        source: String,
        settings: SoulSettings,
        persona: PersonaRecord,
        actionId: String,
        toolName: String,
        approve: Boolean,
        speakAloud: Boolean,
        nowMs: Long,
        startedNano: Long,
        onTextDelta: ((String) -> Unit)?,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)?,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)?,
        cancelSignal: AtomicBoolean?,
    ): BrainTurnResult.Done {
        pendingConfirmations.clear(sessionId)
        onPendingConfirmationChanged?.invoke()

        val reply: String
        val statusLabel: String
        var taskOk = true

        if (!settings.isPcPluginConfigured) {
            reply = "电脑插件当前未配置或已离线，无法处理刚才的确认操作。"
            statusLabel = "$toolName:offline"
            taskOk = false
        } else {
            val baseUrl = settings.normalizedPcPluginUrl
            val token = settings.pcPluginToken.trim()
            val resp = runCatching {
                if (approve) {
                    pcPluginClient.approveConfirmation(baseUrl, token, actionId)
                } else {
                    pcPluginClient.rejectConfirmation(baseUrl, token, actionId)
                }
            }
            if (resp.isFailure) {
                taskOk = false
                statusLabel = "$toolName:error"
                reply = if (approve) {
                    "确认执行时连接电脑失败：${resp.exceptionOrNull()?.message ?: "请检查电脑连接"}。"
                } else {
                    "取消操作时连接电脑失败，但我已经在手机端清除该待确认项。"
                }
            } else {
                val json = resp.getOrThrow()
                val ok = json.optBoolean("ok", false)
                val status = json.optString("status", "")
                val msg = json.optString("message", "").ifBlank { json.optString("detail", "") }
                taskOk = ok
                if (approve) {
                    statusLabel = "$toolName:${status.ifBlank { if (ok) "approved" else "failed" }}"
                    reply = when {
                        ok && status == "queued" -> "好的，已经帮你提交到电脑后台执行了，完成后我会告诉你。"
                        ok -> msg.ifBlank { "好的，已经帮你执行完成了。" }
                        else -> msg.ifBlank { "刚才的操作未能执行，可能已经过期或被电脑安全策略拦截。" }
                    }
                } else {
                    statusLabel = "$toolName:${status.ifBlank { "rejected" }}"
                    reply = if (ok) "好的，已经帮你取消了这个操作。" else msg.ifBlank { "好的，这个操作已经取消了。" }
                }
            }
        }

        if (settings.emotionEnabled) {
            affectEngine.onTaskOutcome(success = taskOk, nowMs = nowMs)
        }
        val cleanReply = cleanTextForVoice(reply)
        onTextDelta?.invoke(cleanReply)
        if (speakAloud) {
            emitSingleSpokenReply(
                text = cleanReply,
                settings = settings,
                persona = persona,
                nowMs = nowMs,
                onAudioChunk = onAudioChunk,
                onPcmChunk = onPcmChunk,
                cancelSignal = cancelSignal,
            )
        }
        recordExchange(transcript, cleanReply)
        return BrainTurnResult.Done(
            turnId = turnId,
            transcript = transcript,
            answer = cleanReply,
            source = source,
            personaId = persona.id,
            toolSummary = statusLabel,
            latencyMs = elapsedMs(startedNano),
        )
    }

    private fun handleVisualMemoryCapture(
        turnId: String,
        transcript: String,
        jpegBytes: ByteArray,
        sessionId: String,
        source: String,
        settings: SoulSettings,
        persona: PersonaRecord,
        speakAloud: Boolean,
        nowMs: Long,
        startedNano: Long,
        onTextDelta: ((String) -> Unit)?,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)?,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)?,
        cancelSignal: AtomicBoolean?,
    ): BrainTurnResult.Done {
        val caption = openAiClient.extractVisualMemoryCaption(settings, jpegBytes, userHint = transcript)
        repository.addVisualMemory(
            photoBytes = jpegBytes,
            caption = VisualCaptionInput(
                title = caption.title,
                summary = caption.summary,
                objects = caption.objects,
                locationHint = caption.locationHint,
            ),
            capturedAtMs = nowMs,
            sourceSession = sessionId,
        )
        onMemoryMutated?.invoke()
        if (settings.emotionEnabled) {
            affectEngine.onTaskOutcome(success = true, nowMs = nowMs)
        }

        val locPart = if (caption.locationHint.isNotBlank() && caption.locationHint !in caption.summary) {
            "位置在${caption.locationHint}。"
        } else {
            ""
        }
        val confirmText = cleanTextForVoice("记下来啦，${caption.summary}$locPart")
            .ifBlank { "记下来啦，我已经把这张画面存进视觉相册记忆里了。" }

        onTextDelta?.invoke(confirmText)
        if (speakAloud && (onAudioChunk != null || onPcmChunk != null)) {
            emitSingleSpokenReply(
                text = confirmText,
                settings = settings,
                persona = persona,
                nowMs = nowMs,
                onAudioChunk = onAudioChunk,
                onPcmChunk = onPcmChunk,
                cancelSignal = cancelSignal,
            )
        }
        recordExchange("[视觉记忆拍照] $transcript", confirmText)
        return BrainTurnResult.Done(
            turnId = turnId,
            transcript = transcript,
            answer = confirmText,
            source = source,
            personaId = persona.id,
            toolSummary = "visual_memory:saved",
            visualMemorySaved = true,
            latencyMs = elapsedMs(startedNano),
        )
    }

    private fun executePhotoLlmTurn(
        turnId: String,
        transcript: String,
        photoQuestion: String,
        jpegBytes: ByteArray,
        sessionId: String,
        source: String,
        settings: SoulSettings,
        persona: PersonaRecord,
        speakAloud: Boolean,
        nowMs: Long,
        startedNano: Long,
        onTextDelta: ((String) -> Unit)?,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)?,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)?,
        onToolActive: ((String) -> Unit)?,
        cancelSignal: AtomicBoolean?,
    ): BrainTurnResult.Done {
        val wantAudio = speakAloud && (onAudioChunk != null || onPcmChunk != null)
        if (settings.emotionEnabled) {
            affectEngine.onUserChat(nowMs = nowMs, positiveSentiment = detectPositiveSentiment(transcript))
        }
        val affectLine = if (settings.emotionEnabled) affectEngine.affectPromptLine(nowMs) else ""
        val sysPrompt = promptBuilder.buildSystemPrompt(
            persona = persona,
            transcript = transcript,
            nowMs = nowMs,
            affectLine = affectLine,
            memoryEnabledOverride = settings.memoryEnabled,
        )
        val toolsArray = buildToolsJsonArray()
        val mutatedByTool = AtomicBoolean(false)

        val wrappedExecutor: (String, String) -> String = { toolName, argsJson ->
            onToolActive?.invoke(toolName)
            val rawOut = phoneToolbox.executeTool(toolName, argsJson, sessionId)
            if (toolName in MUTATING_TOOL_NAMES) mutatedByTool.set(true)
            runCatching {
                val obj = JSONObject(rawOut)
                if (obj.optString("status", "") == "pending_confirmation") {
                    val cid = obj.optString("confirmation_id", "").ifBlank { obj.optString("action_id", "") }
                    val summary = obj.optString("summary", "")
                    if (cid.isNotBlank()) {
                        pendingConfirmations.put(sessionId, cid, toolName, summary)
                        onPendingConfirmationChanged?.invoke()
                    }
                }
            }
            rawOut
        }

        log("Photo contextMs=${elapsedMs(startedNano)}")
        val sentAudio = AtomicBoolean(false)
        fun firstAudio() {
            if (sentAudio.compareAndSet(false, true)) log("Photo firstAudioReadyMs=${elapsedMs(startedNano)}")
        }
        val clips = onAudioChunk?.let { send -> { chunk: OrderedTtsChunk -> firstAudio(); send(chunk) } }
        val pcm = onPcmChunk?.let { send -> { rate: Int, bytes: ByteArray -> firstAudio(); send(rate, bytes) } }
        val run = runStreamingWithOptionalTts(
            settings = settings,
            persona = persona,
            speakAloud = wantAudio,
            nowMs = nowMs,
            onTextDelta = onTextDelta,
            onAudioChunk = clips,
            onPcmChunk = pcm,
            cancelSignal = cancelSignal,
        ) { chunkCallback ->
            openAiClient.runPhotoTurnStream(
                settings = settings,
                systemPrompt = sysPrompt,
                history = getSessionHistory(),
                userText = transcript,
                photoQuestion = photoQuestion,
                jpegBytes = jpegBytes,
                toolsJson = toolsArray,
                toolExecutor = wrappedExecutor,
                photoLog = log,
                onTextChunk = chunkCallback,
            )
        }
        val llmRes = run.llmRes

        usageLedger.recordLlm(settings.effectiveVisionModel, llmRes.usage, kind = UsageLedger.KIND_LLM, createdAtMs = nowMs)

        if (wantAudio && run.emittedAudioUnits == 0 && llmRes.answer.isNotBlank() && cancelSignal?.get() != true) {
            emitSingleSpokenReply(
                text = llmRes.answer,
                settings = settings,
                persona = persona,
                nowMs = nowMs,
                onAudioChunk = clips,
                onPcmChunk = pcm,
                cancelSignal = cancelSignal,
            )
        }
        if (mutatedByTool.get()) {
            onMemoryMutated?.invoke()
        }

        recordExchange("[拍照] $transcript", llmRes.answer)
        triggerPostTurnMemoryExtraction(settings, sessionId, transcript, llmRes.answer)

        val totalMs = elapsedMs(startedNano)
        recordLatency(
            LatencyRecord(
                timestampMs = nowMs,
                source = source,
                ttsProvider = run.ttsProviderName,
                llmFirstTokenMs = run.llmFirstTokenMs,
                llmTotalMs = run.llmTotalMs,
                ttsFirstAudioMs = run.ttsFirstAudioMs,
                totalTurnMs = totalMs,
                streamingPcm = run.usedStreamingPcm,
            ),
        )

        return BrainTurnResult.Done(
            turnId = turnId,
            transcript = transcript,
            answer = llmRes.answer,
            source = source,
            personaId = persona.id,
            toolSummary = llmRes.toolTrace.joinToString(", "),
            pendingConfirmationId = llmRes.pendingConfirmationId,
            latencyMs = totalMs,
        )
    }

    private data class StreamingRunResult(
        val llmRes: LlmTurnResult,
        val emittedAudioUnits: Int,
        val llmFirstTokenMs: Long,
        val llmTotalMs: Long,
        val ttsFirstAudioMs: Long,
        val ttsProviderName: String,
        val usedStreamingPcm: Boolean,
    )

    private fun runStreamingWithOptionalTts(
        settings: SoulSettings,
        persona: PersonaRecord,
        speakAloud: Boolean,
        nowMs: Long,
        onTextDelta: ((String) -> Unit)?,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)?,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)?,
        cancelSignal: AtomicBoolean?,
        llmBlock: ((onTextChunk: (String) -> Unit) -> LlmTurnResult),
    ): StreamingRunResult {
        val llmStartNano = System.nanoTime()
        val firstTokenMs = AtomicLong(-1L)

        if (!speakAloud || (onAudioChunk == null && onPcmChunk == null)) {
            val res = llmBlock { delta ->
                if (delta.isNotEmpty()) firstTokenMs.compareAndSet(-1L, elapsedMs(llmStartNano))
                onTextDelta?.invoke(delta)
            }
            return StreamingRunResult(
                llmRes = res,
                emittedAudioUnits = 0,
                llmFirstTokenMs = firstTokenMs.get(),
                llmTotalMs = elapsedMs(llmStartNano),
                ttsFirstAudioMs = -1L,
                ttsProviderName = "",
                usedStreamingPcm = false,
            )
        }

        val provider = createTtsProvider(settings, resolvePersonaTtsOverride(persona))
        val toneHint = resolveToneHint(settings, persona, nowMs)
        val streamingPcmProvider = (provider as? StreamingPcmTtsProvider)?.takeIf {
            it.supportsPcmStreaming && onPcmChunk != null
        }

        if (streamingPcmProvider != null && onPcmChunk != null) {
            val sentenceBuffer = SentenceBuffer(minVisibleChars = 6, enableSoftSplit = true, softSplitThreshold = 34)
            val streamingPcmTts = OrderedStreamingPcmTts(
                provider = streamingPcmProvider,
                toneHint = toneHint,
                maxConcurrency = 2,
                externalCancelSignal = cancelSignal,
            )
            val cancelReg = registerActiveTtsCancel(cancelSignal) {
                streamingPcmTts.cancel()
            }
            val emittedChunks = AtomicInteger(0)
            val firstPcmMs = AtomicLong(-1L)
            val firstSentenceSubmitNano = AtomicLong(0L)
            val ttsFirstPcmRelativeMs = AtomicLong(-1L)

            val drainThread = Thread(
                {
                    streamingPcmTts.drainOrdered(
                        onPcmChunk = { rateHz, bytes ->
                            val nowElapsed = elapsedMs(llmStartNano)
                            firstPcmMs.compareAndSet(-1L, nowElapsed)
                            val submitAt = firstSentenceSubmitNano.get()
                            if (submitAt > 0L) {
                                ttsFirstPcmRelativeMs.compareAndSet(-1L, elapsedMs(submitAt))
                            }
                            emittedChunks.incrementAndGet()
                            onPcmChunk.invoke(rateHz, bytes)
                        },
                        onSentenceDone = { _, text, summary ->
                            if (!summary.cancelled && summary.totalBytes > 0L) {
                                usageLedger.recordTts(summary.provider, text.length, createdAtMs = clockMs())
                            }
                        },
                        onError = { seq, _, err ->
                            if (cancelSignal?.get() != true) onSpeechWarning("第 ${seq + 1} 句流式语音合成失败，文字回复仍可查看")
                            log("StandaloneBrain PCM TTS sentence #$seq failed: ${err.message}")
                        },
                    )
                },
                "glasssoul-pcm-tts-drain",
            ).apply {
                isDaemon = true
                start()
            }

            var completedNormally = false
            try {
                val res = llmBlock { delta ->
                    if (delta.isNotEmpty()) {
                        firstTokenMs.compareAndSet(-1L, elapsedMs(llmStartNano))
                    }
                    onTextDelta?.invoke(delta)
                    if (cancelSignal?.get() == true) return@llmBlock
                    val sentences = sentenceBuffer.push(delta)
                    for (sentence in sentences) {
                        firstSentenceSubmitNano.compareAndSet(0L, System.nanoTime())
                        streamingPcmTts.submit(sentence)
                    }
                }
                val llmDoneMs = elapsedMs(llmStartNano)
                if (res.needPhoto || cancelSignal?.get() == true) {
                    streamingPcmTts.cancel()
                } else {
                    for (tail in sentenceBuffer.flush()) {
                        firstSentenceSubmitNano.compareAndSet(0L, System.nanoTime())
                        streamingPcmTts.submit(tail)
                    }
                    streamingPcmTts.finish()
                }
                completedNormally = true
                drainThread.join(TTS_DRAIN_JOIN_TIMEOUT_MS)
                val allAudioDoneMs = elapsedMs(llmStartNano)
                val ttsStageMs = ttsFirstPcmRelativeMs.get().let { if (it >= 0L) it else firstPcmMs.get() }
                log(
                    "AI standalone timing: llmFirst=${firstTokenMs.get()}ms, llm=${llmDoneMs}ms, " +
                        "ttsFirstPcmMs=${ttsStageMs}ms, ttsFirstFromTurn=${firstPcmMs.get()}ms, ttsAll=${allAudioDoneMs}ms, " +
                        "provider=${streamingPcmProvider.name}(pcm16@${streamingPcmProvider.pcmSampleRateHz}Hz), " +
                        "pcmChunks=${emittedChunks.get()}",
                )
                return StreamingRunResult(
                    llmRes = res,
                    emittedAudioUnits = emittedChunks.get(),
                    llmFirstTokenMs = firstTokenMs.get(),
                    llmTotalMs = llmDoneMs,
                    ttsFirstAudioMs = ttsStageMs,
                    ttsProviderName = streamingPcmProvider.name,
                    usedStreamingPcm = true,
                )
            } finally {
                activeTtsCancels.remove(cancelReg)
                if (!completedNormally) {
                    streamingPcmTts.cancel()
                    runCatching { drainThread.join(2_000L) }
                }
                streamingPcmTts.close()
            }
        }

        // Standard encoded clip queue path (BreezeBlue / Custom HTTP / Android TTS / MiMo non-PCM)
        val clipCallback = onAudioChunk ?: return StreamingRunResult(
            llmRes = llmBlock { delta ->
                if (delta.isNotEmpty()) firstTokenMs.compareAndSet(-1L, elapsedMs(llmStartNano))
                onTextDelta?.invoke(delta)
            },
            emittedAudioUnits = 0,
            llmFirstTokenMs = firstTokenMs.get(),
            llmTotalMs = elapsedMs(llmStartNano),
            ttsFirstAudioMs = -1L,
            ttsProviderName = provider.name,
            usedStreamingPcm = false,
        )

        val minChars = if (provider is AndroidSystemTtsProvider) 4 else 8
        val sentenceBuffer = SentenceBuffer(minVisibleChars = minChars, enableSoftSplit = true, softSplitThreshold = 38)
        val streamingTts = OrderedStreamingTts(provider, toneHint = toneHint, maxConcurrency = 2)
        val cancelReg = registerActiveTtsCancel(cancelSignal) {
            (provider as? StreamingPcmTtsProvider)?.cancelActive()
            streamingTts.cancel()
        }
        val emittedCount = AtomicInteger(0)
        val firstAudioMs = AtomicLong(-1L)
        val firstSentenceSubmitNano = AtomicLong(0L)
        val ttsFirstRelativeMs = AtomicLong(-1L)

        val drainThread = Thread(
            {
                streamingTts.drainOrdered(
                    onAudio = { chunk ->
                        if (cancelSignal?.get() == true) return@drainOrdered
                        firstAudioMs.compareAndSet(-1L, elapsedMs(llmStartNano))
                        val submitAt = firstSentenceSubmitNano.get()
                        if (submitAt > 0L) {
                            ttsFirstRelativeMs.compareAndSet(-1L, elapsedMs(submitAt))
                        }
                        usageLedger.recordTts(chunk.audio.provider, chunk.text.length, createdAtMs = clockMs())
                        emittedCount.incrementAndGet()
                        clipCallback.invoke(chunk)
                    },
                    onError = { seq, _, err ->
                        if (cancelSignal?.get() != true) onSpeechWarning("第 ${seq + 1} 句语音合成失败，文字回复仍可查看")
                        log("StandaloneBrain TTS chunk #$seq failed: ${err.message}")
                    },
                )
            },
            "glasssoul-tts-drain",
        ).apply {
            isDaemon = true
            start()
        }

        var completedNormally = false
        try {
            val res = llmBlock { delta ->
                if (delta.isNotEmpty()) {
                    firstTokenMs.compareAndSet(-1L, elapsedMs(llmStartNano))
                }
                onTextDelta?.invoke(delta)
                if (cancelSignal?.get() == true) return@llmBlock
                val sentences = sentenceBuffer.push(delta)
                for (sentence in sentences) {
                    firstSentenceSubmitNano.compareAndSet(0L, System.nanoTime())
                    streamingTts.submit(sentence)
                }
            }
            val llmDoneMs = elapsedMs(llmStartNano)
            if (res.needPhoto || cancelSignal?.get() == true) {
                streamingTts.cancel()
            } else {
                for (tail in sentenceBuffer.flush()) {
                    firstSentenceSubmitNano.compareAndSet(0L, System.nanoTime())
                    streamingTts.submit(tail)
                }
                streamingTts.finish()
            }
            completedNormally = true
            drainThread.join(TTS_DRAIN_JOIN_TIMEOUT_MS)
            val allAudioDoneMs = elapsedMs(llmStartNano)
            val ttsStageMs = ttsFirstRelativeMs.get().let { if (it >= 0L) it else firstAudioMs.get() }
            log(
                "AI standalone timing: llmFirst=${firstTokenMs.get()}ms, llm=${llmDoneMs}ms, " +
                    "ttsFirst=${ttsStageMs}ms, ttsAll=${allAudioDoneMs}ms, " +
                    "provider=${provider.name}, chunks=${emittedCount.get()}",
            )
            return StreamingRunResult(
                llmRes = res,
                emittedAudioUnits = emittedCount.get(),
                llmFirstTokenMs = firstTokenMs.get(),
                llmTotalMs = llmDoneMs,
                ttsFirstAudioMs = ttsStageMs,
                ttsProviderName = provider.name,
                usedStreamingPcm = false,
            )
        } finally {
            activeTtsCancels.remove(cancelReg)
            if (!completedNormally) {
                streamingTts.cancel()
                runCatching { drainThread.join(2_000L) }
            }
            streamingTts.close()
        }
    }

    private fun emitSingleSpokenReply(
        text: String,
        settings: SoulSettings,
        persona: PersonaRecord,
        nowMs: Long,
        onAudioChunk: ((OrderedTtsChunk) -> Unit)?,
        onPcmChunk: ((sampleRateHz: Int, pcmBytes: ByteArray) -> Unit)?,
        cancelSignal: AtomicBoolean?,
    ) {
        if (cancelSignal?.get() == true) return
        val clean = cleanTextForVoice(text).ifBlank { return }
        val toneHint = resolveToneHint(settings, persona, nowMs)
        val provider = createTtsProvider(settings, resolvePersonaTtsOverride(persona))
        val streamingPcm = (provider as? StreamingPcmTtsProvider)?.takeIf {
            it.supportsPcmStreaming && onPcmChunk != null
        }
        val cancelReg = registerActiveTtsCancel(cancelSignal) {
            (provider as? StreamingPcmTtsProvider)?.cancelActive()
        }
        try {
            if (cancelSignal?.get() == true) return
            if (streamingPcm != null && onPcmChunk != null) {
                val summary = streamingPcm.synthesizePcmStream(
                    text = clean,
                    toneHint = toneHint,
                    onPcmChunk = { bytes ->
                        if (cancelSignal?.get() != true) {
                            onPcmChunk.invoke(streamingPcm.pcmSampleRateHz, bytes)
                        }
                    },
                    cancelSignal = cancelSignal ?: AtomicBoolean(false),
                )
                if (!summary.cancelled && summary.totalBytes > 0L) {
                    usageLedger.recordTts(summary.provider, clean.length, createdAtMs = nowMs)
                }
            } else if (onAudioChunk != null) {
                val audio = provider.synthesize(clean, toneHint)
                if (cancelSignal?.get() != true) {
                    usageLedger.recordTts(audio.provider, clean.length, createdAtMs = nowMs)
                    onAudioChunk.invoke(OrderedTtsChunk(seq = 0, text = clean, audio = audio))
                }
            }
        } catch (e: Exception) {
            if (cancelSignal?.get() != true) {
                log("StandaloneBrain single TTS failed: ${e.message}")
            }
        } finally {
            activeTtsCancels.remove(cancelReg)
        }
    }

    private fun triggerPostTurnMemoryExtraction(
        settings: SoulSettings,
        sessionId: String,
        userText: String,
        answer: String,
    ) {
        if (!settings.memoryEnabled || !settings.memoryAutoExtract || !settings.isLlmConfigured) return
        memoryExtractor.enabled = settings.memoryEnabled
        memoryExtractor.autoExtract = settings.memoryAutoExtract
        val llmFn: (String) -> String? = { prompt ->
            val res = openAiClient.runJsonCompletion(
                settings = settings,
                systemPrompt = "你是一个严谨的 JSON 长期记忆提炼器，只输出合法 JSON 对象。",
                userPrompt = prompt,
                temperature = 0.1,
            )
            usageLedger.recordLlm(settings.llmModel, res.usage, kind = KIND_MEMORY_EXTRACT, createdAtMs = clockMs())
            res.content
        }

        val scope = extractionScope
        if (scope != null) {
            scope.launch(Dispatchers.IO) {
                val extracted = memoryExtractor.extractAndStore(sessionId, userText, answer, llmFn)
                if (extracted.isNotEmpty()) onMemoryMutated?.invoke()
            }
        } else {
            val extracted = memoryExtractor.extractAndStore(sessionId, userText, answer, llmFn)
            if (extracted.isNotEmpty()) onMemoryMutated?.invoke()
        }
    }

    private fun buildToolsJsonArray(): JSONArray {
        val arr = JSONArray()
        for (schema in phoneToolbox.openAiToolSchemas()) {
            arr.put(schema)
        }
        return arr
    }

    private fun resolvePersonaTtsOverride(persona: PersonaRecord): PersonaTtsOverride? {
        val clean = persona.normalizedLegacyTts()
        val prov = clean.ttsProvider?.takeIf { it.isNotBlank() }?.let { SoulTtsProvider.fromName(it) }
        val hasAny = prov != null ||
            clean.ttsVoiceId.isNotBlank() ||
            clean.ttsRate.isNotBlank() ||
            clean.ttsInstructions.isNotBlank()
        if (!hasAny) return null
        return PersonaTtsOverride(
            provider = prov,
            voiceId = clean.ttsVoiceId,
            rate = clean.ttsRate,
            instructions = clean.ttsInstructions,
        )
    }

    private fun resolveToneHint(settings: SoulSettings, persona: PersonaRecord, nowMs: Long): String {
        if (!settings.emotionEnabled || !settings.emotionDrivesTts || !persona.moodEnabled) return ""
        return affectEngine.voiceToneHint(nowMs)
    }

    private fun isMimoReady(settings: SoulSettings): Boolean = settings.mimoApiKey.isNotBlank()

    private fun createTtsProvider(settings: SoulSettings, override: PersonaTtsOverride?): TtsProvider {
        ttsProviderFactory?.let { return it.invoke(settings, override) }
        val effectiveProvider = override?.provider ?: settings.ttsProvider
        val needsAndroidFallback = effectiveProvider == SoulTtsProvider.ANDROID_TTS ||
            (effectiveProvider == SoulTtsProvider.MIMO && !isMimoReady(settings)) ||
            (effectiveProvider == SoulTtsProvider.BREEZEBLUE && !settings.hasBreezeBlueVoice(override?.voiceId)) ||
            (effectiveProvider == SoulTtsProvider.CUSTOM_HTTP && settings.customTtsUrl.isBlank())
        if (needsAndroidFallback && effectiveProvider != SoulTtsProvider.ANDROID_TTS && appContext != null) {
            onSpeechWarning("语音服务配置不完整，本次使用系统 TTS")
        }

        if (needsAndroidFallback && appContext != null) {
            return getOrCreateAndroidTts(appContext)
        }
        return TtsProviderFactory.create(
            settings = settings,
            client = httpClient,
            personaOverride = override,
            context = appContext,
            fallbackToAndroidOnMissingConfig = appContext != null,
        )
    }

    private fun createDraftTtsProvider(draftSettings: SoulSettings): TtsProvider {
        ttsProviderFactory?.let { return it.invoke(draftSettings, null) }
        if (draftSettings.ttsProvider == SoulTtsProvider.ANDROID_TTS && appContext != null) {
            return getOrCreateAndroidTts(appContext)
        }
        return TtsProviderFactory.create(
            settings = draftSettings,
            client = httpClient,
            personaOverride = null,
            context = appContext,
            fallbackToAndroidOnMissingConfig = false,
        )
    }

    private fun getOrCreateAndroidTts(ctx: Context): AndroidSystemTtsProvider = synchronized(androidTtsLock) {
        cachedAndroidTts ?: AndroidSystemTtsProvider(ctx).also { cachedAndroidTts = it }
    }

    private fun newTurnId(): String = "soul_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    private fun elapsedMs(startNano: Long): Long = ((System.nanoTime() - startNano) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        const val DEFAULT_SESSION_ID = "glasssoul-shared"
        const val MAX_LATENCY_RECORDS = 30
        private const val KIND_MEMORY_EXTRACT = "extract"
        private const val TTS_DRAIN_JOIN_TIMEOUT_MS = 60_000L
        private const val GALLERY_VISION_SYSTEM_PROMPT =
            "你是用户的 AI 眼镜照片解读助手。请基于照片内容简明、准确地用中文回答用户的问题。" +
                "如果画面里看不清或没有相关信息，请如实说明照片中实际能看到的内容。"
    }
}
