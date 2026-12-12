package wtf.mahdi.glassesconnect.soul.proactive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.emotion.AffectEngine
import wtf.mahdi.glassesconnect.soul.memory.NightlyConsolidator
import wtf.mahdi.glassesconnect.soul.memory.ProactiveLogRecord
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.soul.tools.ChineseTimeParser
import wtf.mahdi.glassesconnect.soul.tools.PhoneToolbox
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

/**
 * Decoupled PC background-job completion notice fed into [ProactiveManager].
 */
data class PcJobNotice(
    val jobId: String,
    val title: String,
    val status: String,
    val summary: String,
    val finishedAt: String = "",
)

/**
 * Optional daily turn & rice-bowl snapshot supplied to nightly consolidation.
 */
data class NightlyDiaryInputs(
    val todayTurns: List<String> = emptyList(),
    val todayRiceBowls: Double = 0.0,
)

/**
 * Outcome of a single proactive trigger attempt during [ProactiveManager.evaluateTick] or manual preview.
 */
data class ProactiveEventOutcome(
    val kind: ProactiveKind,
    val spoken: Boolean,
    val text: String,
    val guardDecision: GuardDecision,
    val valueScore: Double? = null,
)

/**
 * Read-only diagnostic snapshot of [ProactiveManager] internal backoff & trigger state.
 */
data class ProactiveStateSnapshot(
    val consecutiveIgnored: Int,
    val lastInteractionMs: Long,
    val lastProactiveMs: Long,
    val lowBatteryAlertFiredInCycle: Boolean,
    val lastMorningDate: String,
    val lastEveningDate: String,
    val lastNightlyDiaryDate: String,
    val lastRainAlertDate: String,
    val lastWearGreetingMs: Long,
    val pendingAwaitingReply: Boolean,
)

/**
 * Value-scored proactive companion scheduler (`V = α·urgency + β·relevance - δ·intrusion`) with
 * exponential ignore backoff, anti-embarrassment [ProactiveGuard], hardware/environment triggers,
 * repeating reminders, nightly consolidation, and PC background-job completion announcements.
 */
class ProactiveManager(
    private val repository: SoulMemoryRepository,
    private val consolidator: NightlyConsolidator,
    private val affectEngine: AffectEngine,
    private val phoneToolbox: PhoneToolbox,
    private val settingsProvider: () -> SoulSettings,
    private val guard: ProactiveGuard = ProactiveGuard(),
    private val onSpeakProactive: (kind: ProactiveKind, text: String, allowFollowUpMic: Boolean) -> Unit,
    private val onFallbackNotification: (title: String, body: String) -> Unit,
    private val pcJobEventsPoller: (() -> List<PcJobNotice>)? = null,
    private val diaryLlmJsonFn: ((prompt: String) -> String?)? = null,
    private val diaryContextProvider: (() -> NightlyDiaryInputs)? = null,
    private val envProvider: (() -> Pair<ProactiveEnvironment, Int?>)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val timeZone: TimeZone = TimeZone.getDefault(),
    private val tickIntervalMs: Long = DEFAULT_TICK_INTERVAL_MS,
    private val allowReminderBypassDnd: Boolean = false,
    private val onPcJobDelivered: ((String) -> Unit)? = null,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private var heartbeatJob: Job? = null

    private var consecutiveIgnored: Int = 0
    private var lastInteractionMs: Long = 0L
    private var lastProactiveMs: Long = 0L
    private var pendingAwaitingReply: Boolean = false
    private var pendingSentAtMs: Long = 0L

    private var lowBatteryAlertFiredInCycle: Boolean = false
    private var wasConnectedAndWorn: Boolean = false
    private var lastWearGreetingMs: Long = 0L
    private var lastMorningDate: String = ""
    private var lastEveningDate: String = ""
    private var lastNightlyDiaryDate: String = ""
    private var lastRainAlertDate: String = ""
    private var lastRainCheckMs: Long = 0L
    private var snoozedDate: String = ""

    /**
     * Start the 30-second background coroutine heartbeat. Idempotent if already running.
     */
    fun start(scope: CoroutineScope): Job = synchronized(lock) {
        val current = heartbeatJob
        if (current != null && current.isActive) return current
        val job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    val snapshot = envProvider?.invoke()
                    if (snapshot != null) {
                        evaluateTick(clockMs(), snapshot.first, snapshot.second)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logger("ProactiveManager heartbeat tick error: ${t.message}", t)
                }
                delay(tickIntervalMs.coerceAtLeast(1_000L))
            }
        }
        heartbeatJob = job
        job
    }

    fun stop() {
        synchronized(lock) {
            heartbeatJob?.cancel()
            heartbeatJob = null
        }
    }

    fun stateSnapshot(): ProactiveStateSnapshot = synchronized(lock) {
        ProactiveStateSnapshot(
            consecutiveIgnored = consecutiveIgnored,
            lastInteractionMs = lastInteractionMs,
            lastProactiveMs = lastProactiveMs,
            lowBatteryAlertFiredInCycle = lowBatteryAlertFiredInCycle,
            lastMorningDate = lastMorningDate,
            lastEveningDate = lastEveningDate,
            lastNightlyDiaryDate = lastNightlyDiaryDate,
            lastRainAlertDate = lastRainAlertDate,
            lastWearGreetingMs = lastWearGreetingMs,
            pendingAwaitingReply = pendingAwaitingReply,
        )
    }

    /**
     * Record that the user initiated a voice turn or replied to a proactive greeting.
     * Resets exponential ignore backoff back to 0.
     */
    fun onUserInitiatedOrReplied(nowMs: Long = clockMs()) {
        var wasAwaiting = false
        synchronized(lock) {
            lastInteractionMs = max(lastInteractionMs, nowMs)
            consecutiveIgnored = 0
            if (pendingAwaitingReply) {
                wasAwaiting = true
                pendingAwaitingReply = false
                pendingSentAtMs = 0L
            }
        }
        if (wasAwaiting) {
            affectEngine.onProactiveReplied(nowMs)
        }
    }

    /**
     * Record that a proactive greeting / idle chit-chat went unanswered by the user.
     * Escalates cooldown: 0 -> 2h, 1 -> 4h, >=2 -> pauses idle chit-chat until user speaks again.
     */
    fun onProactiveIgnored(nowMs: Long = clockMs()) {
        synchronized(lock) {
            consecutiveIgnored++
            pendingAwaitingReply = false
            pendingSentAtMs = 0L
        }
        affectEngine.onProactiveIgnored(nowMs)
    }

    /** Temporarily mutes non-reminder proactive triggers for the remainder of today. */
    fun snoozeForToday(nowMs: Long = clockMs()) {
        val todayStr = SoulModelUtils.formatLocalDate(nowMs, timeZone)
        synchronized(lock) {
            snoozedDate = todayStr
            pendingAwaitingReply = false
            pendingSentAtMs = 0L
        }
    }

    /** Restores a previously persisted snooze date (e.g. across app restarts). */
    fun restoreSnoozedDate(dateStr: String) {
        synchronized(lock) {
            snoozedDate = dateStr.trim()
        }
    }

    /** Clears today's snooze and resets consecutive-ignore backoff immediately. */
    fun resumeProactive(nowMs: Long = clockMs()) {
        synchronized(lock) {
            snoozedDate = ""
            consecutiveIgnored = 0
            pendingAwaitingReply = false
            pendingSentAtMs = 0L
            lastInteractionMs = max(lastInteractionMs, nowMs)
        }
    }

    fun isSnoozedToday(nowMs: Long = clockMs()): Boolean {
        val todayStr = SoulModelUtils.formatLocalDate(nowMs, timeZone)
        return synchronized(lock) { snoozedDate == todayStr }
    }

    /** Computes the live [ProactiveUiStatusInfo] for the companion stage status pill & sheet. */
    fun currentUiStatus(
        env: ProactiveEnvironment,
        nowMs: Long = clockMs(),
    ): ProactiveUiStatusInfo {
        val todayStr = SoulModelUtils.formatLocalDate(nowMs, timeZone)
        val ignored: Int
        val snoozed: Boolean
        synchronized(lock) {
            ignored = consecutiveIgnored
            snoozed = (snoozedDate == todayStr)
        }
        return guard.resolveUiStatus(
            settings = settingsProvider(),
            env = env,
            consecutiveIgnored = ignored,
            snoozedToday = snoozed,
            nowMs = nowMs,
        )
    }

    /**
     * Pure mathematical value score: `V = α * urgency + β * relevance - δ * intrusion`.
     */
    fun computeValueScore(urgency: Double, relevance: Double, intrusion: Double): Double {
        val u = urgency.coerceIn(0.0, 1.0)
        val r = relevance.coerceIn(0.0, 1.0)
        val i = intrusion.coerceIn(0.0, 1.0)
        return ALPHA_URGENCY * u + BETA_RELEVANCE * r - DELTA_INTRUSION * i
    }

    /**
     * Required cooldown before the next `IDLE_CHITCHAT`, or `null` when paused (`consecutiveIgnored >= 2`).
     */
    fun idleChitChatCooldownMs(ignoredCount: Int = consecutiveIgnored): Long? = when {
        ignoredCount <= 0 -> BASE_IDLE_COOLDOWN_MS
        ignoredCount == 1 -> BASE_IDLE_COOLDOWN_MS * 2L
        else -> null
    }

    /**
     * Trigger a one-off proactive greeting preview (for the UI「试播一条主动问候」button).
     * Still enforces hardware anti-embarrassment gates (Bluetooth A2DP, non-call, worn, camera/AI idle),
     * while bypassing DND and daily cap so the user can test anytime safely.
     */
    fun triggerManualGreetingPreview(
        nowMs: Long = clockMs(),
        env: ProactiveEnvironment? = null,
    ): ProactiveEventOutcome {
        val effectiveEnv = env ?: envProvider?.invoke()?.first ?: ProactiveEnvironment(
            glassesConnected = false,
            aiIdle = true,
            cameraIdle = true,
            recorderIdle = true,
            wearMode = null,
            inPhoneCall = false,
            hasBluetoothAudioOutput = false,
        )
        val settings = settingsProvider()
        val todayStr = SoulModelUtils.formatLocalDate(nowMs, timeZone)
        val dream = consolidator.getLatestDreamFragmentForMorning(todayStr, consume = false)
        val cachedWeather = settings.weatherDefaultCity.trim().takeIf { it.isNotEmpty() }
            ?.let { phoneToolbox.fetchWeatherCached(it) }
        val text = buildString {
            append("嗨，镜灵大肥鱼在线试播报到！")
            if (cachedWeather != null) {
                append("${cachedWeather.city}现在${cachedWeather.conditionZh}${cachedWeather.tempC.toInt()}度。")
            }
            if (!dream.isNullOrBlank()) {
                append(dream)
            } else {
                append("今天有什么事需要我提醒或帮忙的，随时直接开口就行。")
            }
        }
        return dispatchProactive(
            kind = ProactiveKind.MORNING_GREETING,
            spokenText = text,
            notifTitle = "镜灵试播问候",
            notifBody = text,
            nowMs = nowMs,
            env = effectiveEnv,
            settings = settings,
            allowFollowUpMic = settings.proactiveAutoListen,
            bypassScheduleLimits = true,
            isManualPreview = true,
        )
    }

    /**
     * Deterministic core tick evaluating all 5 proactive event classes + nightly sleep consolidation.
     */
    fun evaluateTick(
        nowMs: Long,
        env: ProactiveEnvironment,
        batteryPercent: Int? = null,
    ): List<ProactiveEventOutcome> {
        val settings = settingsProvider()
        val outcomes = ArrayList<ProactiveEventOutcome>()
        val todayStr = SoulModelUtils.formatLocalDate(nowMs, timeZone)
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val currentHour = cal.get(Calendar.HOUR_OF_DAY)
        val currentMinuteOfDay = currentHour * 60 + cal.get(Calendar.MINUTE)

        // Auto-expire unanswered proactive follow-up after 5 minutes if caller didn't explicitly notify.
        var autoIgnored = false
        synchronized(lock) {
            if (pendingAwaitingReply && pendingSentAtMs > 0L && (nowMs - pendingSentAtMs) >= PROACTIVE_REPLY_TIMEOUT_MS) {
                consecutiveIgnored++
                pendingAwaitingReply = false
                pendingSentAtMs = 0L
                autoIgnored = true
            }
        }
        if (autoIgnored) {
            affectEngine.onProactiveIgnored(nowMs)
        }

        // 1. Due Reminders (one-shot & repeating rollover via ChineseTimeParser.computeNextRepeatTriggerMs)
        val dueReminders = repository.listReminders(includeFired = false, limit = 50)
            .filter { it.triggerAtMs <= nowMs }
        for (rem in dueReminders) {
            val nextTrigger = if (rem.repeatRule.isNotBlank()) {
                ChineseTimeParser.computeNextRepeatTriggerMs(rem.triggerAtMs, rem.repeatRule, nowMs, timeZone)
            } else {
                null
            }
            if (nextTrigger != null) {
                repository.upsertReminder(
                    rem.copy(
                        triggerAtMs = nextTrigger,
                        fired = false,
                        updatedAtMs = max(nowMs, rem.updatedAtMs + 1L),
                    ),
                )
            } else {
                repository.markReminderFired(rem.id, nowMs = nowMs)
            }
            val spoken = "提醒时间到了：${rem.message}。"
            outcomes.add(
                dispatchProactive(
                    kind = ProactiveKind.REMINDER,
                    spokenText = spoken,
                    notifTitle = "镜灵定时提醒",
                    notifBody = rem.message,
                    nowMs = nowMs,
                    env = env,
                    settings = settings,
                    allowFollowUpMic = settings.proactiveAutoListen,
                ),
            )
        }

        // 2. PC Background Job Completions
        val jobPoller = pcJobEventsPoller
        if (settings.isPcPluginConfigured && jobPoller != null) {
            val jobEvents = runCatching { jobPoller.invoke() }.getOrElse { exc ->
                logger("PC job event poll failed: ${exc.message}", exc)
                emptyList()
            }
            for (job in jobEvents) {
                val statusZh = when (job.status.trim().lowercase(Locale.US)) {
                    "completed", "done", "ok" -> "完成"
                    "timeout" -> "超时结束"
                    "cancelled" -> "取消"
                    "interrupted" -> "中断"
                    else -> "失败"
                }
                val summaryPart = job.summary.trim().take(120)
                val spoken = if (summaryPart.isNotEmpty()) {
                    "电脑后台任务「${job.title}」已经$statusZh：$summaryPart"
                } else {
                    "电脑后台任务「${job.title}」已经$statusZh。"
                }
                outcomes.add(
                    dispatchProactive(
                        kind = ProactiveKind.PC_JOB_DONE,
                        spokenText = spoken,
                        notifTitle = "PC 后台任务$statusZh",
                        notifBody = spoken,
                        nowMs = nowMs,
                        env = env,
                        settings = settings,
                        allowFollowUpMic = settings.proactiveAutoListen,
                    ),
                )
                val outcome = outcomes.last()
                if (outcome.spoken || outcome.guardDecision.fallbackToNotification) {
                    onPcJobDelivered?.invoke(job.jobId)
                }
            }
        }

        // 3. Hardware Trigger — Low Battery with Hysteresis (fires once per discharge cycle)
        if (batteryPercent != null && batteryPercent in 0..100) {
            val threshold = settings.lowBatteryAlertThreshold
            var shouldFireLowBat = false
            synchronized(lock) {
                if (lowBatteryAlertFiredInCycle && batteryPercent >= threshold + LOW_BATTERY_HYSTERESIS_PCT) {
                    lowBatteryAlertFiredInCycle = false
                }
                if (!lowBatteryAlertFiredInCycle && batteryPercent <= threshold) {
                    lowBatteryAlertFiredInCycle = true
                    shouldFireLowBat = true
                }
            }
            if (shouldFireLowBat) {
                affectEngine.onLowBattery(batteryPercent, nowMs)
                val text = "眼镜电量只剩百分之${batteryPercent}啦，待会儿记得给我充会儿电哦。"
                outcomes.add(
                    dispatchProactive(
                        kind = ProactiveKind.LOW_BATTERY,
                        spokenText = text,
                        notifTitle = "眼镜低电量提醒",
                        notifBody = text,
                        nowMs = nowMs,
                        env = env,
                        settings = settings,
                        allowFollowUpMic = false,
                    ),
                )
            }
        }

        val snoozedToday = synchronized(lock) { snoozedDate == todayStr }

        // 4. Scheduled Morning Greeting (once/day within [target, target + 30 min])
        val morningMinutes = SoulSettings.parseHourMinute(settings.morningGreetingTime)
            ?.let { it.first * 60 + it.second }
        if (settings.proactiveEnabled && !snoozedToday && morningMinutes != null &&
            currentMinuteOfDay in morningMinutes..(morningMinutes + SCHEDULE_WINDOW_MINUTES)
        ) {
            val shouldRunMorning = synchronized(lock) {
                if (lastMorningDate != todayStr) {
                    lastMorningDate = todayStr
                    true
                } else {
                    false
                }
            }
            if (shouldRunMorning) {
                val text = composeMorningGreeting(todayStr, settings)
                outcomes.add(
                    dispatchProactive(
                        kind = ProactiveKind.MORNING_GREETING,
                        spokenText = text,
                        notifTitle = "早安简报",
                        notifBody = text,
                        nowMs = nowMs,
                        env = env,
                        settings = settings,
                        allowFollowUpMic = settings.proactiveAutoListen,
                        trackReply = true,
                    ),
                )
            }
        }

        // 5. Scheduled Evening Greeting (once/day within [target, target + 30 min])
        val eveningMinutes = SoulSettings.parseHourMinute(settings.eveningGreetingTime)
            ?.let { it.first * 60 + it.second }
        if (settings.proactiveEnabled && !snoozedToday && eveningMinutes != null &&
            currentMinuteOfDay in eveningMinutes..(eveningMinutes + SCHEDULE_WINDOW_MINUTES)
        ) {
            val shouldRunEvening = synchronized(lock) {
                if (lastEveningDate != todayStr) {
                    lastEveningDate = todayStr
                    true
                } else {
                    false
                }
            }
            if (shouldRunEvening) {
                val openTodos = repository.listTodos(includeCompleted = false, limit = 5)
                val text = if (openTodos.isEmpty()) {
                    "晚上好呀，今天辛苦啦，待办都清空了，早点放松休息吧。"
                } else {
                    "晚上好，今天辛苦啦，目前还有${openTodos.size}件待办可以留到明天处理，记得早点休息哦。"
                }
                outcomes.add(
                    dispatchProactive(
                        kind = ProactiveKind.EVENING_GREETING,
                        spokenText = text,
                        notifTitle = "晚安问候",
                        notifBody = text,
                        nowMs = nowMs,
                        env = env,
                        settings = settings,
                        allowFollowUpMic = settings.proactiveAutoListen,
                        trackReply = true,
                    ),
                )
            }
        }

        // 6. Nightly Sleep Consolidation & First-Person 《镜灵日记》 (once/day at nightlyDiaryHour)
        if (settings.nightlyDiaryEnabled && currentHour >= settings.nightlyDiaryHour) {
            val shouldRunNightly = synchronized(lock) {
                if (lastNightlyDiaryDate != todayStr) {
                    lastNightlyDiaryDate = todayStr
                    true
                } else {
                    false
                }
            }
            if (shouldRunNightly) {
                runCatching {
                    val inputs = diaryContextProvider?.invoke() ?: NightlyDiaryInputs()
                    val persona = repository.getActivePersona(settings.activePersonaId)
                    consolidator.runNightlyPatrol(
                        nowMs = nowMs,
                        persona = persona,
                        todayTurns = inputs.todayTurns,
                        todayRiceBowls = inputs.todayRiceBowls,
                        moodSnapshotJson = affectEngine.currentState(nowMs).toJsonString(),
                        llmJsonFn = diaryLlmJsonFn,
                    )
                }.onFailure { exc ->
                    logger("Nightly consolidation failed: ${exc.message}", exc)
                }
            }
        }

        // 7. Hardware Trigger — Wear Reconnect Greeting (>= 3h since last interaction)
        val isNowConnectedAndWorn = env.glassesConnected &&
            (!settings.requireWearForProactive || isWorn(env.glassesConnected, env.wearMode))
        var shouldFireWearGreeting = false
        synchronized(lock) {
            if (settings.proactiveEnabled && !snoozedToday && settings.wearGreetingEnabled &&
                isNowConnectedAndWorn && !wasConnectedAndWorn &&
                lastInteractionMs > 0L && (nowMs - lastInteractionMs) >= WEAR_RECONNECT_GAP_MS &&
                (lastWearGreetingMs == 0L || (nowMs - lastWearGreetingMs) >= WEAR_RECONNECT_GAP_MS)
            ) {
                lastWearGreetingMs = nowMs
                shouldFireWearGreeting = true
            }
            wasConnectedAndWorn = isNowConnectedAndWorn
        }
        if (shouldFireWearGreeting) {
            val text = "好久不见，刚戴上眼镜吧，有什么想查想记的随时叫我。"
            outcomes.add(
                dispatchProactive(
                    kind = ProactiveKind.WEAR_GREETING,
                    spokenText = text,
                    notifTitle = "眼镜佩戴问候",
                    notifBody = text,
                    nowMs = nowMs,
                    env = env,
                    settings = settings,
                    allowFollowUpMic = settings.proactiveAutoListen,
                    trackReply = true,
                ),
            )
        }

        // 8. Environment Trigger — Rain Umbrella Alert (next 2h rain probability >= 60%, once/day)
        if (settings.proactiveEnabled && !snoozedToday && settings.rainAlertEnabled &&
            settings.weatherDefaultCity.isNotBlank()
        ) {
            val shouldCheckRain = synchronized(lock) {
                lastRainAlertDate != todayStr &&
                    (lastRainCheckMs == 0L || (nowMs - lastRainCheckMs) >= RAIN_CHECK_INTERVAL_MS)
            }
            if (shouldCheckRain) {
                synchronized(lock) { lastRainCheckMs = nowMs }
                val snap = runCatching {
                    phoneToolbox.fetchWeatherCached(settings.weatherDefaultCity)
                }.getOrNull()
                if (snap != null && snap.maxRainProbNext2h >= RAIN_ALERT_PROB_THRESHOLD) {
                    val claim = synchronized(lock) {
                        if (lastRainAlertDate != todayStr) {
                            lastRainAlertDate = todayStr
                            true
                        } else {
                            false
                        }
                    }
                    if (claim) {
                        val text = "${snap.city}未来两小时降水概率约百分之${snap.maxRainProbNext2h}，出门记得带伞哦。"
                        outcomes.add(
                            dispatchProactive(
                                kind = ProactiveKind.RAIN_ALERT,
                                spokenText = text,
                                notifTitle = "带伞提醒",
                                notifBody = text,
                                nowMs = nowMs,
                                env = env,
                                settings = settings,
                                allowFollowUpMic = false,
                            ),
                        )
                    }
                }
            }
        }

        // 9. Value-Scored Idle Chit-Chat (with exponential ignore backoff)
        if (settings.proactiveEnabled && !snoozedToday && settings.idleChitChatEnabled && outcomes.none { it.spoken }) {
            evaluateIdleChitChat(nowMs, env, settings, todayStr)?.let { outcomes.add(it) }
        }

        return outcomes
    }

    private fun evaluateIdleChitChat(
        nowMs: Long,
        env: ProactiveEnvironment,
        settings: SoulSettings,
        todayStr: String,
    ): ProactiveEventOutcome? {
        val ignored: Int
        val lastTouchMs: Long
        synchronized(lock) {
            ignored = consecutiveIgnored
            lastTouchMs = max(lastInteractionMs, lastProactiveMs)
        }

        val requiredCooldown = idleChitChatCooldownMs(ignored) ?: return null
        if (lastTouchMs <= 0L || (nowMs - lastTouchMs) < requiredCooldown) return null

        val todayCount = countTodayNonExemptProactive(todayStr)
        // Silently skip blocked idle chit-chat ticks so heartbeat never spams proactive_log or notifications.
        val preGuard = guard.evaluate(
            kind = ProactiveKind.IDLE_CHITCHAT,
            env = env,
            settings = settings,
            todayProactiveCount = todayCount,
            nowMs = nowMs,
            allowReminderBypassDnd = allowReminderBypassDnd,
        )
        if (!preGuard.allowed) return null

        val affect = affectEngine.currentState(nowMs)
        val idleHours = (nowMs - lastTouchMs).toDouble() / 3_600_000.0
        val urgency = min(1.0, idleHours / 6.0)
        val openTodosCount = repository.listTodos(includeCompleted = false, limit = 5).size
        val relevance = ((affect.warmth / 100.0) * 0.7 + (if (openTodosCount > 0) 0.25 else 0.1) +
            if (affect.mood >= 0) 0.1 else 0.0).coerceIn(0.0, 1.0)
        val capRatio = if (settings.dailyProactiveCap > 0) {
            todayCount.toDouble() / settings.dailyProactiveCap.toDouble()
        } else {
            1.0
        }
        val intrusion = (capRatio * 0.45 + ignored * 0.35 + if (affect.energy < 35) 0.25 else 0.0).coerceIn(0.0, 1.0)
        val valueScore = computeValueScore(urgency, relevance, intrusion)
        if (valueScore < IDLE_CHITCHAT_VALUE_THRESHOLD) return null

        val text = if (openTodosCount > 0) {
            "忙了一会儿记得活动一下脖子喝口水哦，顺便还有${openTodosCount}件小待办我帮着记着呢。"
        } else {
            "好一会儿没聊啦，记得喝口水歇一歇眼睛，有什么事随时叫我就行。"
        }
        return dispatchProactive(
            kind = ProactiveKind.IDLE_CHITCHAT,
            spokenText = text,
            notifTitle = "镜灵轻提醒",
            notifBody = text,
            nowMs = nowMs,
            env = env,
            settings = settings,
            allowFollowUpMic = settings.proactiveAutoListen,
            trackReply = true,
            valueScore = valueScore,
        )
    }

    private fun composeMorningGreeting(todayStr: String, settings: SoulSettings): String {
        val parts = ArrayList<String>(4)
        parts.add("早安呀！")
        if (settings.weatherDefaultCity.isNotBlank()) {
            val weather = runCatching { phoneToolbox.fetchWeatherCached(settings.weatherDefaultCity) }.getOrNull()
            if (weather != null) {
                val rainNote = if (weather.maxRainProbNext2h >= 40) "，记得带伞" else ""
                parts.add("${weather.city}今天${weather.conditionZh}，${weather.todayMinC.toInt()}到${weather.todayMaxC.toInt()}度$rainNote。")
            }
        }
        val openTodos = repository.listTodos(includeCompleted = false, limit = 5)
        if (openTodos.isNotEmpty()) {
            parts.add("今天有${openTodos.size}件待办，第一件是${openTodos.first().title}。")
        }
        val dream = consolidator.getLatestDreamFragmentForMorning(todayStr, consume = true)
        if (!dream.isNullOrBlank()) {
            parts.add(dream)
        }
        return parts.joinToString("")
    }

    private fun dispatchProactive(
        kind: ProactiveKind,
        spokenText: String,
        notifTitle: String,
        notifBody: String,
        nowMs: Long,
        env: ProactiveEnvironment,
        settings: SoulSettings,
        allowFollowUpMic: Boolean,
        trackReply: Boolean = false,
        bypassScheduleLimits: Boolean = false,
        isManualPreview: Boolean = false,
        valueScore: Double? = null,
    ): ProactiveEventOutcome {
        val todayStr = SoulModelUtils.formatLocalDate(nowMs, timeZone)
        val todayCount = countTodayNonExemptProactive(todayStr)
        val decision = guard.evaluate(
            kind = kind,
            env = env,
            settings = settings,
            todayProactiveCount = todayCount,
            nowMs = nowMs,
            allowReminderBypassDnd = allowReminderBypassDnd,
            bypassScheduleLimits = bypassScheduleLimits,
        )

        val logPrefix = if (isManualPreview) "preview_" else "pro_"
        repository.appendProactiveLog(
            ProactiveLogRecord(
                id = "$logPrefix${SoulModelUtils.newUuid().replace("-", "").take(12)}",
                dateStr = todayStr,
                kind = kind.name.lowercase(Locale.US),
                message = spokenText.take(240),
                responded = false,
                blockedReason = decision.blockReason,
                createdAtMs = nowMs,
            ),
        )

        if (decision.allowed) {
            synchronized(lock) {
                lastProactiveMs = nowMs
                if (trackReply) {
                    pendingAwaitingReply = true
                    pendingSentAtMs = nowMs
                }
            }
            onSpeakProactive(kind, spokenText, allowFollowUpMic)
            return ProactiveEventOutcome(
                kind = kind,
                spoken = true,
                text = spokenText,
                guardDecision = decision,
                valueScore = valueScore,
            )
        }

        if (decision.fallbackToNotification) {
            onFallbackNotification(notifTitle, notifBody)
        }
        return ProactiveEventOutcome(
            kind = kind,
            spoken = false,
            text = spokenText,
            guardDecision = decision,
            valueScore = valueScore,
        )
    }

    private fun countTodayNonExemptProactive(todayStr: String): Int {
        val exempt = setOf(
            ProactiveKind.REMINDER.name.lowercase(Locale.US),
            ProactiveKind.PC_JOB_DONE.name.lowercase(Locale.US),
        )
        return repository.listProactiveLogsByDate(todayStr)
            .count { it.blockedReason.isEmpty() && !it.id.startsWith("preview_") && it.kind !in exempt }
    }

    companion object {
        const val DEFAULT_TICK_INTERVAL_MS = 30_000L
        const val BASE_IDLE_COOLDOWN_MS = 2L * 3_600_000L
        const val WEAR_RECONNECT_GAP_MS = 3L * 3_600_000L
        const val RAIN_CHECK_INTERVAL_MS = 30L * 60_000L
        const val RAIN_ALERT_PROB_THRESHOLD = 60
        const val LOW_BATTERY_HYSTERESIS_PCT = 10
        const val SCHEDULE_WINDOW_MINUTES = 30
        const val PROACTIVE_REPLY_TIMEOUT_MS = 5L * 60_000L

        const val ALPHA_URGENCY = 0.50
        const val BETA_RELEVANCE = 0.40
        const val DELTA_INTRUSION = 0.35
        const val IDLE_CHITCHAT_VALUE_THRESHOLD = 0.25
    }
}
