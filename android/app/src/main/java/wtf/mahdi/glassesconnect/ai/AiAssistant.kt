package wtf.mahdi.glassesconnect.ai

import android.content.Context
import android.media.AudioDeviceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import wtf.mahdi.glassesconnect.protocol.GlassesCommands
import wtf.mahdi.glassesconnect.protocol.RecordAudio
import wtf.mahdi.glassesconnect.soul.BrainTurnResult
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.StandaloneBrain
import wtf.mahdi.glassesconnect.soul.StreamingChatDraft
import wtf.mahdi.glassesconnect.soul.tts.TtsAudio
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orchestrates GlassSoul Phone-First glasses voice turns, phone text chat, proactive voice companions,
 * and dual-channel speech playback:
 * - True-streaming PCM16 path ([PcmPlayer.beginPcmStream] / [PcmPlayer.enqueuePcm] / [PcmPlayer.finishPcmStream])
 *   for low-latency providers such as Xiaomi MiMo-V2.5-TTS (~403ms TTFA).
 * - Gapless FIFO encoded clip queue ([AudioClipPlayer]) for BreezeBlue / Custom HTTP / Android TTS.
 */
class AiAssistant(
    /** Read on each session start, so changed settings apply from the next wake-up. */
    private val settings: () -> AiSettings,
    private val sendToGlasses: (ByteArray) -> Unit,
    private val log: (String) -> Unit,
    private val onState: (String) -> Unit,
    private val onTurn: (AiTurn) -> Unit,
    cacheDir: File,
    context: Context? = null,
    private val soulSettings: () -> SoulSettings = { SoulSettings() },
    private val standaloneBrain: StandaloneBrain? = null,
    private val onUserSpoke: (() -> Unit)? = null,
    private val onSpeechWarning: (String) -> Unit = {},
) {
    private enum class Phase { Idle, Listening, Thinking, Speaking }
    private enum class StreamPlaybackMode { NONE, CLIP, PCM }

    enum class ProactivePlaybackOutcome {
        /** Proactive audio played and the user replied during the follow-up listening window. */
        REPLIED,
        /** Proactive audio played, follow-up mic window opened, and the user did not speak before timeout. */
        UNANSWERED,
        /** Proactive audio played cleanly with no follow-up mic window offered (or mic unavailable/cancelled). */
        SPOKEN_NO_FOLLOWUP,
        /** Playback was skipped or aborted due to busy assistant, empty audio, or playback error. */
        SKIPPED,
    }

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "ai") }
    private val voiceTurnWorker = Executors.newSingleThreadExecutor { Thread(it, "ai-voice-turn") }
    private val textWorker = Executors.newSingleThreadExecutor { Thread(it, "ai-text") }
    private val player = PcmPlayer("ai-audio", log = log, context = context)
    private val clipPlayer = AudioClipPlayer("ai-clip", cacheDir, log, context)
    private val toneCuePlayer = ToneCuePlayer("ai-tone", log)
    private val decoder = MsbcDecoder()
    private val vad = SilenceVad()
    private val capturePcmBuffer = ByteArrayOutputStream()

    /** Live streaming chat draft for visual bubble rendering across glasses voice & phone text. */
    private val _streamingDraft = MutableStateFlow<StreamingChatDraft?>(null)
    val streamingDraft: StateFlow<StreamingChatDraft?> = _streamingDraft.asStateFlow()

    @Volatile private var sessionSettings = AiSettings()
    private val sessionLock = Any()
    @Volatile private var session = 0L
    private var voiceSessionId = ""
    private var voiceTurnGeneration = 0L
    @Volatile private var phase = Phase.Idle
    @Volatile private var speakingProactive = false
    @Volatile private var activeTurnCancelSignal: AtomicBoolean? = null
    // Keep the stop affordance until the last frame drains, even after the text is complete.
    private val _phoneSpeech = MutableStateFlow<Any?>(null)
    val phoneSpeech = _phoneSpeech.asStateFlow()
    @Volatile private var activeTextCancelSignal: AtomicBoolean? = null

    private var idleClose: ScheduledFuture<*>? = null
    private val heard = StringBuilder()
    private val said = StringBuilder()
    private var pendingStandalonePhoto: PendingStandalonePhoto? = null
    private var photoTimeout: ScheduledFuture<*>? = null
    private var listenFallback: ScheduledFuture<*>? = null
    private var followUpMicWatchdog: ScheduledFuture<*>? = null
    private var followUpStartDelay: ScheduledFuture<*>? = null
    private var inFollowUpListening = false
    @Volatile private var usingRecordMic = false
    private var recordMicBlankUntilMs = 0L
    private var loggedUnsupportedRecordFormat = false
    private var currentTurnEndConversation = false
    private var currentStreamHasAudio = false
    private var currentStreamMode = StreamPlaybackMode.NONE
    private var currentPcmStreamGen = 0L
    private var proactiveFollowUpCallback: ((ProactivePlaybackOutcome) -> Unit)? = null
    private var micPackets = 0
    private var turn = TurnDraft()

    /** Glasses reported a wake-up (gesture or wake word): they are already streaming the microphone. */
    fun onWake(cmd: Int) = worker.execute {
        if (phase == Phase.Listening &&
            sessionSettings.templeTapSendEnabled &&
            cmd == 2 &&
            (vad.hasSpeech || vad.totalDurationMs >= TEMPLE_TAP_MIN_MS)
        ) {
            log("AI: temple tap (cmd=2) while listening; submitting immediately (${vad.totalDurationMs} ms, hasSpeech=${vad.hasSpeech})")
            submitPcmAudio("temple tap finish")
            return@execute
        }
        startListening("glasses wake cmd=$cmd", isFollowUp = false)
    }

    /** User ends the turn from the phone (Stop button). */
    fun stop() = worker.execute { stopTurn() }

    /**
     * Immediately halts any active proactive speech playback (e.g. when `ACTION_AUDIO_BECOMING_NOISY`
     * fires on Bluetooth disconnect) so audio never falls back to the phone loudspeaker.
     */
    fun stopProactiveIfPlaying(): Boolean {
        if (!speakingProactive) return false
        speakingProactive = false
        player.stop()
        clipPlayer.stop()
        worker.execute {
            resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
            if (phase == Phase.Speaking || (phase == Phase.Listening && usingRecordMic)) {
                stopRecordMicIfActive()
                cancelVoiceTurn()
                stopPlayback()
                setPhase(Phase.Idle)
            }
        }
        return true
    }

    /**
     * Sends a typed message (with optional attached phone photo) through the shared [StandaloneBrain]
     * context. Works even when glasses are disconnected. Streams tokens live into [streamingDraft]
     * and keeps replies silent unless [speakAloud] is `true`.
     */
    fun sendTextFromPhone(
        text: String,
        imageBytes: ByteArray? = null,
        photoPath: String? = null,
        speakAloud: Boolean = false,
    ) {
        val brain = standaloneBrain
        val cleanText = text.trim()
        if (cleanText.isEmpty() && (imageBytes == null || imageBytes.isEmpty())) return
        if (brain == null) {
            log("AI text: StandaloneBrain not wired")
            return
        }

        textWorker.execute {
            val playback = Any()
            fun speechDone() { _phoneSpeech.compareAndSet(playback, null) }
            val imageStart = if (imageBytes != null) System.nanoTime() else null
            val started = System.currentTimeMillis()
            val sid = ensureSharedSessionId()
            val sessionKey = "glasssoul-$sid"
            val displayUserText = cleanText.ifEmpty { "帮我看看这张照片" }
            val hasClipAudio = AtomicBoolean(false)
            val hasPcmAudio = AtomicBoolean(false)
            val pcmGen = java.util.concurrent.atomic.AtomicLong(0L)
            val cancelSignal = AtomicBoolean(false)
            activeTextCancelSignal = cancelSignal

            onUserSpoke?.invoke()
            _streamingDraft.value = StreamingChatDraft(
                source = AiTurn.SOURCE_TEXT,
                userText = displayUserText,
                partialAnswer = "",
                photoPath = photoPath,
                startedAtMs = started,
            )

            try {
                val done = brain.processPhoneTextTurn(
                    text = cleanText,
                    sessionId = sessionKey,
                    imageBytes = imageBytes,
                    photoPath = photoPath,
                    speakAloud = speakAloud,
                    onTextDelta = { delta ->
                        if (!cancelSignal.get())
                        _streamingDraft.update { cur ->
                            cur?.copy(partialAnswer = cur.partialAnswer + delta, activeTool = "")
                        }
                    },
                    onAudioChunk = if (speakAloud) {
                        { chunk ->
                            if (!cancelSignal.get() && chunk.audio.bytes.isNotEmpty()) {
                                if (hasClipAudio.compareAndSet(false, true)) {
                                    _phoneSpeech.value = playback
                                    clipPlayer.beginStream(
                                        onFirstStart = photoPlaybackMetric(imageStart),
                                        onAllComplete = ::speechDone,
                                        onError = { err -> speechDone(); log("AI text playback failed: $err") },
                                    )
                                }
                                clipPlayer.enqueue(chunk.audio.bytes, chunk.audio.mimeType)
                            }
                        }
                    } else {
                        null
                    },
                    onPcmChunk = if (speakAloud) {
                        { sampleRateHz, pcmBytes ->
                            if (!cancelSignal.get() && pcmBytes.isNotEmpty()) {
                                if (hasPcmAudio.compareAndSet(false, true)) {
                                    _phoneSpeech.value = playback
                                    val gen = player.beginPcmStream(
                                        sampleRate = sampleRateHz,
                                        onFirstStart = photoPlaybackMetric(imageStart),
                                        onAllComplete = ::speechDone,
                                        onError = { err -> speechDone(); log("AI text PCM playback failed: $err") },
                                    )
                                    pcmGen.set(gen)
                                }
                                player.enqueuePcm(pcmBytes, pcmGen.get())
                            }
                        }
                    } else {
                        null
                    },
                    onToolActive = { toolName ->
                        if (!cancelSignal.get())
                        _streamingDraft.update { cur -> cur?.copy(activeTool = toolName) }
                    },
                    cancelSignal = cancelSignal,
                )

                if (cancelSignal.get()) return@execute
                if (hasPcmAudio.get() && !cancelSignal.get()) {
                    player.finishPcmStream(pcmGen.get())
                }
                if (hasClipAudio.get() && !cancelSignal.get()) {
                    clipPlayer.finishStream()
                }
                onTurn(
                    AiTurn(
                        time = started,
                        session = sid,
                        question = done.transcript.ifBlank { displayUserText },
                        answer = done.answer,
                        photo = photoPath,
                        source = AiTurn.SOURCE_TEXT,
                        personaId = done.personaId,
                        toolSummary = done.toolSummary,
                        visualMemorySaved = done.visualMemorySaved,
                    ),
                )
            } catch (e: Exception) {
                speechDone()
                if (cancelSignal.get()) return@execute
                if (hasClipAudio.get()) clipPlayer.stop()
                if (hasPcmAudio.get()) player.stop()
                val errMsg = e.message ?: "消息发送失败"
                log("AI text turn failed: ${e.javaClass.simpleName}")
                onTurn(
                    AiTurn(
                        time = started,
                        session = sid,
                        question = displayUserText,
                        answer = "",
                        photo = photoPath,
                        error = errMsg,
                        source = AiTurn.SOURCE_TEXT,
                        personaId = soulSettings().activePersonaId,
                    ),
                )
            } finally {
                clearDraft(AiTurn.SOURCE_TEXT, started)
                if (activeTextCancelSignal === cancelSignal) {
                    activeTextCancelSignal = null
                }
            }
        }
    }

    /** Synthesizes and plays a single chat bubble aloud on demand. */
    fun replayTextAloud(text: String) {
        val brain = standaloneBrain ?: return
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (phase != Phase.Idle || _streamingDraft.value != null) return
        val playback = Any()
        _phoneSpeech.value = playback
        fun done() { _phoneSpeech.compareAndSet(playback, null) }
        textWorker.execute {
            if (_phoneSpeech.value !== playback) return@execute
            runCatching { brain.synthesizeSpeech(clean) }.fold(
                onSuccess = { audio ->
                    if (_phoneSpeech.value === playback) playAudioClip(audio, ::done) { done() }
                },
                onFailure = { e -> done(); log("AI replay TTS failed: ${e.javaClass.simpleName}") },
            )
        }
    }

    /** Plays a pre-synthesized [TtsAudio] clip through the shared [AudioClipPlayer] (with Audio Focus ducking). */
    fun playAudioClip(
        audio: TtsAudio,
        onComplete: () -> Unit = {},
        onError: (String) -> Unit = { err -> log("AI clip playback failed: $err") },
    ) {
        if (audio.bytes.isEmpty()) {
            onComplete()
            return
        }
        clipPlayer.play(
            bytes = audio.bytes,
            mime = audio.mimeType,
            onComplete = onComplete,
            onError = onError,
        )
    }

    /**
     * Speaks a guard-approved proactive companion message over the glasses speakers and optionally
     * opens a 5-second follow-up listening window via `translateRecord(true)`.
     */
    fun speakProactive(
        text: String,
        audio: TtsAudio,
        openFollowUpMic: Boolean,
        requiredOutput: () -> AudioDeviceInfo?,
        onFollowUpOutcome: (ProactivePlaybackOutcome) -> Unit,
    ) = worker.execute {
        if (phase != Phase.Idle || _streamingDraft.value != null || _phoneSpeech.value != null) {
            log("AI proactive: skipped because assistant is busy ($phase)")
            onFollowUpOutcome(ProactivePlaybackOutcome.SKIPPED)
            return@execute
        }
        if (audio.bytes.isEmpty()) {
            log("AI proactive: skipped because synthesized audio is empty")
            onFollowUpOutcome(ProactivePlaybackOutcome.SKIPPED)
            return@execute
        }
        val sid = ensureSharedSessionId()
        val now = System.currentTimeMillis()
        val activePersonaId = soulSettings().activePersonaId

        onTurn(
            AiTurn(
                time = now,
                session = sid,
                question = "",
                answer = text,
                source = AiTurn.SOURCE_PROACTIVE,
                personaId = activePersonaId,
            ),
        )

        val seq = ++voiceTurnGeneration
        sessionSettings = settings()
        if (voiceSessionId.isEmpty()) {
            voiceSessionId = "glasssoul-$sid"
        }
        speakingProactive = true
        setPhase(Phase.Speaking)

        clipPlayer.play(
            bytes = audio.bytes,
            mime = audio.mimeType,
            requiredOutput = { if (speakingProactive) requiredOutput() else null },
            onComplete = {
                worker.execute {
                    speakingProactive = false
                    if (voiceTurnGeneration != seq || phase != Phase.Speaking) {
                        onFollowUpOutcome(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
                        return@execute
                    }
                    val soulNow = soulSettings()
                    if (openFollowUpMic && soulNow.proactiveAutoListen && standaloneBrain != null && soulNow.isAsrConfigured) {
                        proactiveFollowUpCallback = onFollowUpOutcome
                        startFollowUpListening(
                            prevSeq = seq,
                            overrideTimeoutS = PROACTIVE_FOLLOW_UP_TIMEOUT_S,
                            forceFollowUp = true,
                        )
                    } else {
                        setPhase(Phase.Idle)
                        onFollowUpOutcome(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
                    }
                }
            },
            onError = { err ->
                worker.execute {
                    speakingProactive = false
                    log("AI proactive playback failed: $err")
                    if (voiceTurnGeneration == seq && phase == Phase.Speaking) {
                        setPhase(Phase.Idle)
                        onFollowUpOutcome(ProactivePlaybackOutcome.SKIPPED)
                    } else {
                        onFollowUpOutcome(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
                    }
                }
            },
        )
    }

    private fun ensureSharedSessionId(): Long = synchronized(sessionLock) {
        if (session == 0L) {
            session = System.currentTimeMillis()
        }
        session
    }

    private fun resolveProactiveFollowUp(outcome: ProactivePlaybackOutcome) {
        val cb = proactiveFollowUpCallback ?: return
        proactiveFollowUpCallback = null
        runCatching { cb(outcome) }
    }

    private fun stopTurn() {
        speakingProactive = false
        cancelTextTurn()
        stopRecordMicIfActive()
        resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
        _streamingDraft.value = null
        if (phase == Phase.Idle) {
            cancelVoiceTurn()
            stopPlayback()
            return
        }
        log("AI: stopped by user")
        if (pendingStandalonePhoto != null) {
            sendToGlasses(GlassesCommands.aivsMultiModal(2))
        }
        stopPlayback()
        cancelPendingPhoto()
        cancelVoiceTurn()
        turn.error = turn.error ?: "已停止"
        finishTurn()
    }

    /** Settings changed or user started a fresh chat: reset open sessions and sliding context. */
    fun resetSession() = worker.execute {
        speakingProactive = false
        cancelTextTurn()
        standaloneBrain?.cancelActiveTts()
        stopRecordMicIfActive()
        resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
        _streamingDraft.value = null
        standaloneBrain?.resetSession()
        val hadSession = voiceSessionId.isNotEmpty()
        if (!hadSession && phase == Phase.Idle && session == 0L) return@execute
        log("AI: resetting session")
        voiceSessionId = ""
        session = 0L
        if (phase != Phase.Idle) {
            if (pendingStandalonePhoto != null) {
                sendToGlasses(GlassesCommands.aivsMultiModal(2))
            }
            stopPlayback()
            cancelPendingPhoto()
            cancelVoiceTurn()
            turn.error = turn.error ?: "设置已变更"
            finishTurn()
        }
    }

    /** Glasses ended the microphone stream (STOP_CAPTURE instruction, e.g. own timeout or video recording). */
    fun onStopCapture() = worker.execute {
        if (phase != Phase.Listening || usingRecordMic) return@execute
        if (inFollowUpListening && !vad.hasSpeech) {
            log("AI: glasses stopped mic during follow-up without speech; exiting cleanly")
            inFollowUpListening = false
            resolveProactiveFollowUp(ProactivePlaybackOutcome.UNANSWERED)
            if (sessionSettings.uploadCueEnabled) toneCuePlayer.playExitCue()
            return@execute finishTurn()
        }
        if (capturePcmBuffer.size() == 0) {
            log("AI: glasses stopped the microphone before any audio")
            resolveProactiveFollowUp(ProactivePlaybackOutcome.UNANSWERED)
            return@execute finishTurn()
        }
        submitPcmAudio("glasses stop capture (${vad.totalDurationMs} ms)")
    }

    /** Voice channel packet (VoiceMassData). Only FIRST_VOICE (1) / FOLLOW_VOICE (2) DATA packets carry the question. */
    fun onVoice(data: ByteArray) {
        if (data.size <= 12 || data[1].toInt() != 2) return
        val type = ((data[4].toInt() and 255) shl 8) or (data[5].toInt() and 255)
        if (type != 1 && type != 2) return
        worker.execute {
            if (phase != Phase.Listening || usingRecordMic) return@execute
            micPackets++
            val pcm = decoder.decode(data.copyOfRange(12, data.size))
            if (pcm.isEmpty()) return@execute
            feedPcm(pcm)
        }
    }

    /** Interpreter recording packets on the voice channel (used for continuous & proactive follow-up listening). */
    fun onRecordAudio(data: ByteArray) {
        if (phase != Phase.Listening || !usingRecordMic) return
        worker.execute {
            if (phase != Phase.Listening || !usingRecordMic) return@execute
            val chunk = RecordAudio.parse(data) ?: return@execute
            if (++micPackets == 1) {
                followUpMicWatchdog?.cancel(false)
                followUpMicWatchdog = null
                log("AI: follow-up record mic stream started (format=${chunk.format})")
                if (sessionSettings.uploadCueEnabled) {
                    toneCuePlayer.playListenReady()
                    recordMicBlankUntilMs = System.currentTimeMillis() + LISTEN_READY_BLANK_MS
                }
            }
            val pcm = when (chunk.format) {
                RecordAudio.FORMAT_MSBC -> decoder.decode(chunk.audio)
                RecordAudio.FORMAT_PCM -> chunk.audio
                else -> {
                    if (!loggedUnsupportedRecordFormat) {
                        loggedUnsupportedRecordFormat = true
                        log("AI: record mic audio format ${chunk.format} not supported; dropped")
                    }
                    return@execute
                }
            }
            if (pcm.isEmpty() || System.currentTimeMillis() < recordMicBlankUntilMs) return@execute
            feedPcm(pcm)
        }
    }

    fun onRecordResponse(code: Long, reason: String?) = worker.execute {
        if (phase == Phase.Listening && usingRecordMic && code != 0L && micPackets == 0) {
            log("AI: follow-up record mic refused: ${reason ?: "code=$code"}")
            usingRecordMic = false
            resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
            finishTurn()
        }
    }

    fun onDisconnected() = worker.execute {
        speakingProactive = false
        usingRecordMic = false
        recordMicBlankUntilMs = 0L
        resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
        cancelPendingPhoto()
        cancelVoiceTurn()
        stopPlayback()
        idleClose?.cancel(false)
        if (phase != Phase.Idle) {
            commitTurn()
            phase = Phase.Idle
            onState(phase.name)
        }
        voiceSessionId = ""
    }

    private fun feedPcm(pcm: ByteArray) {
        capturePcmBuffer.write(pcm)
        when (vad.feed(pcm)) {
            SilenceVad.Event.Continue -> Unit
            SilenceVad.Event.SpeechEnded -> submitPcmAudio(
                "VAD end-of-speech (${vad.totalDurationMs} ms, peakRms=${vad.peakRms.toInt()}, floor=${vad.noiseFloorRms.toInt()})",
            )
            SilenceVad.Event.MaxDurationReached -> submitPcmAudio(
                "max speech duration (${vad.totalDurationMs} ms, peakRms=${vad.peakRms.toInt()})",
            )
            SilenceVad.Event.NoSpeechTimeout -> {
                if (inFollowUpListening) {
                    log("AI: follow-up silence timeout (${vad.totalDurationMs} ms, peakRms=${vad.peakRms.toInt()}); exiting conversation")
                    resolveProactiveFollowUp(ProactivePlaybackOutcome.UNANSWERED)
                    if (sessionSettings.uploadCueEnabled) toneCuePlayer.playExitCue()
                    finishTurn()
                } else if (vad.peakRms >= QUIET_FALLBACK_RMS && capturePcmBuffer.size() > 0) {
                    submitPcmAudio(
                        "quiet audio fallback (${vad.totalDurationMs} ms, peakRms=${vad.peakRms.toInt()}, floor=${vad.noiseFloorRms.toInt()})",
                    )
                } else {
                    log("AI: no speech detected (${vad.totalDurationMs} ms, peakRms=${vad.peakRms.toInt()}, floor=${vad.noiseFloorRms.toInt()})")
                    turn.error = "未检测到语音（峰值音量 RMS=${vad.peakRms.toInt()}）"
                    finishTurn()
                }
            }
        }
    }

    fun askGlassesCamera(question: String) = worker.execute {
        if (phase != Phase.Idle || _streamingDraft.value != null || _phoneSpeech.value != null) return@execute
        sessionSettings = settings()
        voiceSessionId = "glasssoul-${ensureSharedSessionId()}"
        heard.clear(); said.clear()
        turn = TurnDraft(source = AiTurn.SOURCE_GLASSES)
        val seq = ++voiceTurnGeneration
        setPhase(Phase.Thinking)
        handleStandaloneTurnResult(seq, BrainTurnResult.NeedPhoto(
            "camera-$seq", question, question, wtf.mahdi.glassesconnect.soul.memory.VisionIntent.INSPECT
        ), allowNeedPhoto = true)
    }

    /** Complete AI image (JPEG) from the glasses; [file] is its saved copy in files/ai-images. */
    fun onImage(jpeg: ByteArray, file: File) = worker.execute {
        val standalonePhoto = pendingStandalonePhoto
            ?: return@execute log("AI: image without a pending photo request; ignored")
        pendingStandalonePhoto = null
        photoTimeout?.cancel(false)
        sendToGlasses(GlassesCommands.aivsMultiModal(2))
        if (voiceTurnGeneration != standalonePhoto.turnSeq || phase != Phase.Thinking) {
            return@execute log("AI standalone: stale photo ignored")
        }
        val brain = standaloneBrain
        if (brain == null) {
            turn.error = "独立助手未初始化"
            return@execute finishTurn()
        }
        turn.photo = file.absolutePath
        val seq = standalonePhoto.turnSeq
        val sid = voiceSessionId.ifEmpty { "glasssoul-${ensureSharedSessionId()}" }
        val cancelSignal = AtomicBoolean(false)
        activeTurnCancelSignal = cancelSignal
        currentTurnEndConversation = false
        currentStreamHasAudio = false
        currentStreamMode = StreamPlaybackMode.NONE
        _streamingDraft.value = StreamingChatDraft(
            source = AiTurn.SOURCE_GLASSES,
            userText = standalonePhoto.needPhoto.transcript,
            partialAnswer = "",
            photoPath = file.absolutePath,
            startedAtMs = turn.started,
        )
        turn.photoStartNano = System.nanoTime()
        log("Photo transferMs=${(System.nanoTime() - standalonePhoto.startNano) / 1_000_000L}")
        voiceTurnWorker.execute {
            val result = runCatching {
                brain.processGlassesPhotoTurn(
                    pendingPhoto = standalonePhoto.needPhoto,
                    jpegBytes = jpeg,
                    sessionId = sid,
                    onTextDelta = { delta ->
                        updateVoiceDraft(cancelSignal) { it.copy(partialAnswer = it.partialAnswer + delta, activeTool = "") }
                    },
                    onAudioChunk = { chunk ->
                        enqueueStandaloneAudioChunk(seq, chunk.seq, chunk.text, chunk.audio)
                    },
                    onPcmChunk = { rateHz, pcmBytes ->
                        enqueueStandalonePcmChunk(seq, rateHz, pcmBytes)
                    },
                    onToolActive = { toolName ->
                        updateVoiceDraft(cancelSignal) { it.copy(activeTool = toolName) }
                    },
                    cancelSignal = cancelSignal,
                )
            }
            worker.execute {
                if (voiceTurnGeneration != seq || phase == Phase.Idle) return@execute
                result.fold(
                    onSuccess = { handleStandaloneTurnResult(seq, it, allowNeedPhoto = false) },
                    onFailure = { e ->
                        log("AI standalone photo failed: ${e.javaClass.simpleName}")
                        stopPlayback()
                        turn.error = turn.error ?: (e.message ?: "视觉分析失败")
                        finishTurn()
                    },
                )
            }
        }
    }

    fun close() = worker.execute {
        speakingProactive = false
        cancelTextTurn()
        stopRecordMicIfActive()
        resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
        _streamingDraft.value = null
        idleClose?.cancel(false)
        cancelPendingPhoto()
        cancelVoiceTurn()
        standaloneBrain?.close()
        player.shutdown(); clipPlayer.shutdown(); toneCuePlayer.shutdown()
        voiceTurnWorker.shutdown(); textWorker.shutdown(); worker.shutdown()
    }

    private fun startListening(
        source: String,
        isFollowUp: Boolean = false,
        useRecordMic: Boolean = false,
        overrideNoSpeechTimeoutS: Int? = null,
    ) {
        if (activeTextCancelSignal != null || _phoneSpeech.value != null) {
            cancelTextTurn()
            stopPlayback()
            _streamingDraft.value = null
        }
        stopRecordMicIfActive()
        val s = settings()
        val allowContinuous = s.continuousChatEnabled || proactiveFollowUpCallback != null
        if (useRecordMic && !allowContinuous) {
            usingRecordMic = true
            resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
            finishTurn()
            return
        }
        val brain = standaloneBrain
        if (brain == null || !soulSettings().isAsrConfigured) {
            log("AI standalone: ASR API key not configured; open Settings to enter SiliconFlow/Whisper key")
            resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
            if (useRecordMic) {
                usingRecordMic = true
                stopPlayback()
                finishTurn()
            } else if (phase != Phase.Idle) {
                stopPlayback()
                finishTurn()
            }
            return
        }

        speakingProactive = false
        usingRecordMic = useRecordMic
        recordMicBlankUntilMs = 0L
        loggedUnsupportedRecordFormat = false
        idleClose?.cancel(false)
        if (phase != Phase.Idle) {
            if (pendingStandalonePhoto != null) {
                sendToGlasses(GlassesCommands.aivsMultiModal(2))
            }
            commitTurn()
        }
        if (phase == Phase.Speaking) stopPlayback()
        cancelPendingPhoto()
        cancelVoiceTurn()
        heard.clear(); said.clear()
        decoder.reset()
        micPackets = 0

        sessionSettings = s
        val sid = ensureSharedSessionId()
        if (voiceSessionId.isEmpty()) {
            voiceSessionId = "glasssoul-$sid"
        }
        inFollowUpListening = isFollowUp
        currentTurnEndConversation = false
        currentStreamHasAudio = false
        currentStreamMode = StreamPlaybackMode.NONE
        val noSpeechMs = when {
            overrideNoSpeechTimeoutS != null -> overrideNoSpeechTimeoutS * 1000L
            isFollowUp -> s.followUpTimeoutS * 1000L
            else -> vad.noSpeechTimeoutMs
        }
        vad.reset(endSilenceMs = s.vadEndSilenceMs.toLong(), noSpeechTimeoutMs = noSpeechMs)
        capturePcmBuffer.reset()
        val seq = ++voiceTurnGeneration
        turn = TurnDraft(source = AiTurn.SOURCE_GLASSES)
        log("AI standalone: listening ($source, followUp=$isFollowUp, vadEnd=${s.vadEndSilenceMs}ms, noSpeech=${noSpeechMs}ms, session=$voiceSessionId)")
        if (useRecordMic) {
            phase = Phase.Listening
            onState(phase.name)
            followUpMicWatchdog = worker.schedule({
                if (phase != Phase.Listening || voiceTurnGeneration != seq || !usingRecordMic) return@schedule
                if (micPackets == 0) {
                    log("AI standalone: follow-up mic watchdog triggered (0 record packets in ${FOLLOW_UP_MIC_WATCHDOG_MS}ms); exiting silently")
                    resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
                    finishTurn()
                }
            }, FOLLOW_UP_MIC_WATCHDOG_MS, TimeUnit.MILLISECONDS)
        } else {
            setPhase(Phase.Listening)
        }
        listenFallback = worker.schedule({
            if (phase != Phase.Listening || voiceTurnGeneration != seq) return@schedule
            if (inFollowUpListening && !vad.hasSpeech) {
                log("AI standalone: follow-up safety cap reached without speech; exiting cleanly")
                inFollowUpListening = false
                resolveProactiveFollowUp(ProactivePlaybackOutcome.UNANSWERED)
                if (sessionSettings.uploadCueEnabled) toneCuePlayer.playExitCue()
                finishTurn()
            } else if ((vad.hasSpeech || vad.peakRms >= QUIET_FALLBACK_RMS) && capturePcmBuffer.size() > 0) {
                log("AI standalone: listen safety cap reached; submitting audio (peakRms=${vad.peakRms.toInt()})")
                submitPcmAudio("safety cap (${vad.totalDurationMs} ms, peakRms=${vad.peakRms.toInt()})")
            } else {
                log("AI standalone: listen timed out without speech (peakRms=${vad.peakRms.toInt()})")
                resolveProactiveFollowUp(ProactivePlaybackOutcome.UNANSWERED)
                turn.error = "未检测到语音（峰值音量 RMS=${vad.peakRms.toInt()}）"
                finishTurn()
            }
        }, LISTEN_FALLBACK_S, TimeUnit.SECONDS)
    }

    private fun submitPcmAudio(reason: String) {
        val wasUsingRecordMic = usingRecordMic
        val vadDurationMs = vad.totalDurationMs
        stopRecordMicIfActive()
        listenFallback?.cancel(false)
        followUpMicWatchdog?.cancel(false); followUpMicWatchdog = null
        followUpStartDelay?.cancel(false); followUpStartDelay = null
        inFollowUpListening = false
        val pcm = capturePcmBuffer.toByteArray()
        capturePcmBuffer.reset()
        if (pcm.isEmpty()) {
            resolveProactiveFollowUp(ProactivePlaybackOutcome.UNANSWERED)
            return finishTurn()
        }
        if (!wasUsingRecordMic) sendToGlasses(GlassesCommands.aivsStopCapture())
        val s = sessionSettings
        if (s.uploadCueEnabled) toneCuePlayer.playUploadAck()
        setPhase(Phase.Thinking)

        resolveProactiveFollowUp(ProactivePlaybackOutcome.REPLIED)
        onUserSpoke?.invoke()

        val seq = voiceTurnGeneration
        val sid = voiceSessionId.ifEmpty { "glasssoul-${ensureSharedSessionId()}" }
        val wav = WavEncoder.pcmToWav(pcm)
        currentTurnEndConversation = false
        currentStreamHasAudio = false
        currentStreamMode = StreamPlaybackMode.NONE

        val brain = standaloneBrain
        if (brain == null) {
            turn.error = "独立助手未初始化"
            finishTurn()
            return
        }
        submitStandaloneAudio(seq, sid, wav, vadDurationMs, reason, brain)
    }

    private fun submitStandaloneAudio(
        seq: Long,
        sid: String,
        wav: ByteArray,
        vadDurationMs: Long,
        reason: String,
        brain: StandaloneBrain,
    ) {
        log("AI standalone: $reason; processing ${wav.size} B WAV on phone")
        val cancelSignal = AtomicBoolean(false)
        activeTurnCancelSignal = cancelSignal
        _streamingDraft.value = StreamingChatDraft(
            source = AiTurn.SOURCE_GLASSES,
            userText = "正在识别语音…",
            partialAnswer = "",
            startedAtMs = turn.started,
        )
        voiceTurnWorker.execute {
            val result = runCatching {
                brain.processGlassesVoiceTurn(
                    wavBytes = wav,
                    sessionId = sid,
                    vadMs = vadDurationMs,
                    onTranscript = { recognized ->
                        updateVoiceDraft(cancelSignal) { it.copy(userText = recognized) }
                    },
                    onTextDelta = { delta ->
                        updateVoiceDraft(cancelSignal) { it.copy(partialAnswer = it.partialAnswer + delta, activeTool = "") }
                    },
                    onAudioChunk = { chunk ->
                        enqueueStandaloneAudioChunk(seq, chunk.seq, chunk.text, chunk.audio)
                    },
                    onPcmChunk = { rateHz, pcmBytes ->
                        enqueueStandalonePcmChunk(seq, rateHz, pcmBytes)
                    },
                    onToolActive = { toolName ->
                        updateVoiceDraft(cancelSignal) { it.copy(activeTool = toolName) }
                    },
                    cancelSignal = cancelSignal,
                )
            }
            worker.execute {
                if (voiceTurnGeneration != seq || phase == Phase.Idle) return@execute
                result.fold(
                    onSuccess = { handleStandaloneTurnResult(seq, it, allowNeedPhoto = true) },
                    onFailure = { e ->
                        log("AI standalone voice turn failed: ${e.message}")
                        stopPlayback()
                        turn.error = turn.error ?: (e.message ?: "手机直连助手处理失败")
                        finishTurn()
                    },
                )
            }
        }
    }

    private fun photoPlaybackMetric(start: Long?): (() -> Unit)? {
        if (start == null) return null
        return { log("Photo playbackStartMs=${(System.nanoTime() - start) / 1_000_000L}") }
    }

    private fun enqueueStandalonePcmChunk(seq: Long, sampleRateHz: Int, pcmBytes: ByteArray) {
        worker.execute {
            if (voiceTurnGeneration != seq || (phase != Phase.Thinking && phase != Phase.Speaking)) return@execute
            if (pcmBytes.isEmpty()) return@execute
            if (!currentStreamHasAudio) {
                currentStreamHasAudio = true
                currentStreamMode = StreamPlaybackMode.PCM
                setPhase(Phase.Speaking)
                currentPcmStreamGen = player.beginPcmStream(
                    sampleRate = sampleRateHz,
                    onFirstStart = photoPlaybackMetric(turn.photoStartNano),
                    onAllComplete = {
                        worker.execute {
                            if (voiceTurnGeneration == seq && phase == Phase.Speaking) {
                                onSpeechPlaybackFinished(seq)
                            }
                        }
                    },
                    onError = { err ->
                        worker.execute {
                            if (voiceTurnGeneration != seq) return@execute
                            log("AI standalone PCM playback failed: $err")
                            handlePlaybackError(err)
                        }
                    },
                )
            }
            if (currentStreamMode == StreamPlaybackMode.PCM) {
                player.enqueuePcm(pcmBytes, currentPcmStreamGen)
            }
        }
    }

    private fun enqueueStandaloneAudioChunk(seq: Long, chunkSeq: Int, text: String, audio: TtsAudio) {
        worker.execute {
            if (voiceTurnGeneration != seq || (phase != Phase.Thinking && phase != Phase.Speaking)) return@execute
            if (audio.bytes.isEmpty()) return@execute
            if (!currentStreamHasAudio) {
                currentStreamHasAudio = true
                currentStreamMode = StreamPlaybackMode.CLIP
                setPhase(Phase.Speaking)
                clipPlayer.beginStream(
                    onFirstStart = photoPlaybackMetric(turn.photoStartNano),
                    onAllComplete = {
                        worker.execute {
                            if (voiceTurnGeneration == seq && phase == Phase.Speaking) {
                                onSpeechPlaybackFinished(seq)
                            }
                        }
                    },
                    onError = { err ->
                        worker.execute {
                            if (voiceTurnGeneration != seq) return@execute
                            log("AI standalone playback failed: $err")
                            handlePlaybackError(err)
                        }
                    },
                )
            }
            if (currentStreamMode == StreamPlaybackMode.CLIP) {
                log("AI standalone audio #$chunkSeq (${audio.bytes.size} B, ${audio.provider}, ${audio.latencyMs}ms, ${text.length} chars)")
                clipPlayer.enqueue(audio.bytes, audio.mimeType)
            }
        }
    }

    private fun handlePlaybackError(error: String) {
        if (phase == Phase.Idle) return
        val message = "语音播报失败：$error"
        if (turn.published) onSpeechWarning(message) else turn.error = turn.error ?: message
        finishTurn()
    }

    private fun handleStandaloneTurnResult(
        seq: Long,
        result: BrainTurnResult,
        allowNeedPhoto: Boolean,
    ) {
        when (result) {
            is BrainTurnResult.NeedPhoto -> {
                if (!allowNeedPhoto) {
                    turn.error = "拍照后仍请求拍照"
                    return finishTurn()
                }
                if (result.transcript.isNotBlank()) {
                    heard.clear(); heard.append(result.transcript)
                }
                log("Photo requested intent=${result.visionIntent}")
                _streamingDraft.value = StreamingChatDraft(
                    AiTurn.SOURCE_GLASSES, result.transcript, "", awaitingPhoto = true, startedAtMs = turn.started,
                )
                pendingStandalonePhoto = PendingStandalonePhoto(seq, result)
                sendToGlasses(GlassesCommands.aivsMultiModal(1))
                photoTimeout?.cancel(false)
                photoTimeout = worker.schedule({
                    val pending = pendingStandalonePhoto
                    if (pending == null || pending.turnSeq != seq || pending.needPhoto.turnId != result.turnId) return@schedule
                    pendingStandalonePhoto = null
                    sendToGlasses(GlassesCommands.aivsMultiModal(2))
                    log("AI standalone: no photo from the glasses in ${PHOTO_TIMEOUT_S}s")
                    turn.error = "眼镜未返回照片"
                    finishTurn()
                }, PHOTO_TIMEOUT_S, TimeUnit.SECONDS)
            }

            is BrainTurnResult.Done -> {
                currentTurnEndConversation = result.endConversation
                if (result.transcript.isNotBlank()) {
                    heard.clear(); heard.append(result.transcript)
                }
                if (result.answer.isNotBlank()) {
                    said.clear(); said.append(result.answer)
                    log("AI standalone totalMs=${result.latencyMs}")
                }
                turn.source = result.source
                turn.personaId = result.personaId
                turn.toolSummary = result.toolSummary
                turn.visualMemorySaved = result.visualMemorySaved
                // Publish the finished text before retiring the draft. Audio may play for many more seconds.
                commitTurn()
                if (currentStreamHasAudio) {
                    when (currentStreamMode) {
                        StreamPlaybackMode.PCM -> player.finishPcmStream(currentPcmStreamGen)
                        StreamPlaybackMode.CLIP -> clipPlayer.finishStream()
                        StreamPlaybackMode.NONE -> onSpeechPlaybackFinished(seq)
                    }
                } else {
                    onSpeechPlaybackFinished(seq)
                }
            }
        }
    }

    private fun onSpeechPlaybackFinished(seq: Long) {
        if (voiceTurnGeneration != seq) return
        val s = sessionSettings
        if (currentTurnEndConversation) {
            log("AI: end_conversation=true; ending conversation cleanly")
            if (s.uploadCueEnabled) toneCuePlayer.playExitCue()
            finishTurn()
            return
        }
        if (s.continuousChatEnabled && turn.error == null) {
            startFollowUpListening(seq)
            return
        }
        finishTurn()
    }

    private fun startFollowUpListening(
        prevSeq: Long,
        overrideTimeoutS: Int? = null,
        forceFollowUp: Boolean = false,
    ) {
        listenFallback?.cancel(false)
        followUpMicWatchdog?.cancel(false); followUpMicWatchdog = null
        followUpStartDelay?.cancel(false); followUpStartDelay = null
        idleClose?.cancel(false)
        commitTurn()
        sendToGlasses(GlassesCommands.aivsStopCapture())
        sendToGlasses(GlassesCommands.aivsStatus(0, 0))
        log("AI: continuous follow-up — waiting ${FOLLOW_UP_ECHO_GUARD_MS}ms echo guard before reopening mic")
        followUpStartDelay = worker.schedule({
            if (voiceTurnGeneration != prevSeq || phase == Phase.Idle) return@schedule
            val s = settings()
            val configured = standaloneBrain != null && soulSettings().isAsrConfigured
            if (!configured || (!forceFollowUp && !s.continuousChatEnabled)) {
                if (!configured) {
                    log("AI standalone: follow-up skipped because ASR API key is not configured")
                }
                resolveProactiveFollowUp(ProactivePlaybackOutcome.SPOKEN_NO_FOLLOWUP)
                finishTurn()
                return@schedule
            }
            sendToGlasses(GlassesCommands.translateRecord(true))
            startListening(
                source = if (forceFollowUp) "proactive follow-up (record mic)" else "continuous follow-up (record mic)",
                isFollowUp = true,
                useRecordMic = true,
                overrideNoSpeechTimeoutS = overrideTimeoutS,
            )
        }, FOLLOW_UP_ECHO_GUARD_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelPendingPhoto() {
        pendingStandalonePhoto = null
        photoTimeout?.cancel(false)
    }

    private fun cancelTextTurn() {
        val sig = activeTextCancelSignal
        activeTextCancelSignal = null
        sig?.set(true)
        if (sig != null) {
            standaloneBrain?.cancelActiveTts(sig)
        }
    }

    private fun cancelVoiceTurn() {
        val sig = activeTurnCancelSignal
        activeTurnCancelSignal = null
        sig?.set(true)
        if (sig != null) {
            standaloneBrain?.cancelActiveTts(sig)
        }
        listenFallback?.cancel(false)
        followUpMicWatchdog?.cancel(false); followUpMicWatchdog = null
        followUpStartDelay?.cancel(false); followUpStartDelay = null
        inFollowUpListening = false
        voiceTurnGeneration++
        capturePcmBuffer.reset()
    }

    private fun finishTurn() {
        speakingProactive = false
        stopRecordMicIfActive()
        listenFallback?.cancel(false)
        followUpMicWatchdog?.cancel(false); followUpMicWatchdog = null
        followUpStartDelay?.cancel(false); followUpStartDelay = null
        inFollowUpListening = false
        currentTurnEndConversation = false
        currentStreamHasAudio = false
        currentStreamMode = StreamPlaybackMode.NONE
        commitTurn()
        sendToGlasses(GlassesCommands.aivsStopCapture())
        setPhase(Phase.Idle)
        idleClose?.cancel(false)
    }

    private fun updateVoiceDraft(signal: AtomicBoolean, update: (StreamingChatDraft) -> StreamingChatDraft) {
        _streamingDraft.update { draft ->
            if (draft?.source == AiTurn.SOURCE_GLASSES && activeTurnCancelSignal === signal && !signal.get()) {
                update(draft)
            } else draft
        }
    }

    private fun clearDraft(source: String, started: Long) {
        _streamingDraft.update { draft -> draft?.takeUnless { it.source == source && it.startedAtMs == started } }
    }

    /** Completion, interruption and follow-up can all reach here for the same voice turn. */
    private fun commitTurn() {
        val t = turn
        if (t.published) return
        t.published = true
        t.take(heard, said)
        try {
            publishTurn(t)
        } finally {
            clearDraft(AiTurn.SOURCE_GLASSES, t.started)
        }
    }

    private fun publishTurn(t: TurnDraft) {
        if (t.question.isBlank() && t.answer.isBlank() && t.photo == null && !t.captured && (t.error == null || t.error == "已停止")) return
        onTurn(
            AiTurn(
                time = t.started,
                session = ensureSharedSessionId(),
                question = t.question.toString().trim(),
                answer = t.answer.toString().trim(),
                photo = t.photo,
                captured = t.captured,
                error = t.error,
                source = t.source,
                personaId = t.personaId,
                toolSummary = t.toolSummary,
                visualMemorySaved = t.visualMemorySaved,
            ),
        )
    }

    private fun setPhase(p: Phase) {
        phase = p
        onState(p.name)
        val (voice, tts) = when (p) {
            Phase.Idle -> 0 to 0; Phase.Listening -> 2 to 0; Phase.Thinking -> 3 to 2; Phase.Speaking -> 3 to 1
        }
        sendToGlasses(GlassesCommands.aivsStatus(voice, tts))
    }

    private fun stopPlayback() {
        _phoneSpeech.value = null
        player.stop()
        clipPlayer.stop()
        toneCuePlayer.stopListenReady()
    }

    private fun stopRecordMicIfActive() {
        if (usingRecordMic) {
            usingRecordMic = false
            sendToGlasses(GlassesCommands.translateRecord(false))
        }
    }

    private class PendingStandalonePhoto(val turnSeq: Long, val needPhoto: BrainTurnResult.NeedPhoto, val startNano: Long = System.nanoTime())

    private class TurnDraft(
        var source: String = AiTurn.SOURCE_GLASSES,
    ) {
        val started = System.currentTimeMillis()
        var published = false
        val question = StringBuilder()
        val answer = StringBuilder()
        var photoStartNano: Long? = null
        var photo: String? = null
        var captured = false
        var error: String? = null
        var personaId: String = ""
        var toolSummary: String = ""
        var visualMemorySaved: Boolean = false

        fun take(heard: StringBuilder, said: StringBuilder) {
            if (heard.isNotBlank()) question.append(if (question.isEmpty()) "" else " ").append(heard.trim())
            if (said.isNotBlank()) answer.append(if (answer.isEmpty()) "" else " ").append(said.trim())
            heard.clear(); said.clear()
        }
    }

    companion object {
        const val PHOTO_TIMEOUT_S = 6L
        const val LISTEN_FALLBACK_S = 25L
        const val QUIET_FALLBACK_RMS = 40.0
        const val TEMPLE_TAP_MIN_MS = 400L
        const val FOLLOW_UP_ECHO_GUARD_MS = 300L
        const val FOLLOW_UP_MIC_WATCHDOG_MS = 3_000L
        const val PROACTIVE_FOLLOW_UP_TIMEOUT_S = 5
        private const val LISTEN_READY_BLANK_MS = 280L
    }
}
