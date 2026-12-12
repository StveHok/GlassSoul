package wtf.mahdi.glassesconnect.soul.emotion

import android.content.SharedPreferences
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Snapshot of GlassSoul's lightweight 3-axis affect state.
 * - [energy]: 0..100 (circadian vigor)
 * - [mood]: -100..100 (valence)
 * - [warmth]: 0..100 (interpersonal closeness / interaction afterglow)
 */
data class AffectState(
    val energy: Int,
    val mood: Int,
    val warmth: Int,
    val lastEventTag: String = "",
    val lastEventMs: Long = 0L,
    val lastUpdatedMs: Long = 0L,
    val consecutiveErrors: Int = 0,
    val consecutiveIgnores: Int = 0,
) {
    fun clamped(): AffectState = copy(
        energy = energy.coerceIn(MIN_ENERGY, MAX_ENERGY),
        mood = mood.coerceIn(MIN_MOOD, MAX_MOOD),
        warmth = warmth.coerceIn(MIN_WARMTH, MAX_WARMTH),
        consecutiveErrors = consecutiveErrors.coerceAtLeast(0),
        consecutiveIgnores = consecutiveIgnores.coerceAtLeast(0),
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("energy", energy)
        put("mood", mood)
        put("warmth", warmth)
        put("last_event_tag", lastEventTag)
        put("last_event_ms", lastEventMs)
        put("last_updated_ms", lastUpdatedMs)
        put("consecutive_errors", consecutiveErrors)
        put("consecutive_ignores", consecutiveIgnores)
    }

    fun toJsonString(): String = toJson().toString()

    companion object {
        const val MIN_ENERGY = 0
        const val MAX_ENERGY = 100
        const val MIN_MOOD = -100
        const val MAX_MOOD = 100
        const val MIN_WARMTH = 0
        const val MAX_WARMTH = 100

        fun fromJson(json: JSONObject): AffectState = AffectState(
            energy = json.optInt("energy", 70),
            mood = json.optInt("mood", 15),
            warmth = json.optInt("warmth", 58),
            lastEventTag = json.optString("last_event_tag", ""),
            lastEventMs = json.optLong("last_event_ms", 0L),
            lastUpdatedMs = json.optLong("last_updated_ms", 0L),
            consecutiveErrors = json.optInt("consecutive_errors", 0),
            consecutiveIgnores = json.optInt("consecutive_ignores", 0),
        ).clamped()
    }
}

/**
 * Injectable persistence contract so [AffectEngine] runs cleanly in both Android and JVM tests.
 */
interface AffectStateStore {
    fun load(): AffectState?
    fun save(state: AffectState)
}

class InMemoryAffectStateStore(initial: AffectState? = null) : AffectStateStore {
    private var current: AffectState? = initial?.clamped()

    @Synchronized
    override fun load(): AffectState? = current

    @Synchronized
    override fun save(state: AffectState) {
        current = state.clamped()
    }
}

class SharedPrefsAffectStateStore(
    private val prefs: SharedPreferences,
) : AffectStateStore {
    override fun load(): AffectState? {
        if (!prefs.contains(K_ENERGY)) return null
        return AffectState(
            energy = prefs.getInt(K_ENERGY, 70),
            mood = prefs.getInt(K_MOOD, 15),
            warmth = prefs.getInt(K_WARMTH, 58),
            lastEventTag = prefs.getString(K_LAST_EVENT_TAG, "").orEmpty(),
            lastEventMs = prefs.getLong(K_LAST_EVENT_MS, 0L),
            lastUpdatedMs = prefs.getLong(K_LAST_UPDATED_MS, 0L),
            consecutiveErrors = prefs.getInt(K_CONSECUTIVE_ERRORS, 0),
            consecutiveIgnores = prefs.getInt(K_CONSECUTIVE_IGNORES, 0),
        ).clamped()
    }

    override fun save(state: AffectState) {
        val c = state.clamped()
        prefs.edit()
            .putInt(K_ENERGY, c.energy)
            .putInt(K_MOOD, c.mood)
            .putInt(K_WARMTH, c.warmth)
            .putString(K_LAST_EVENT_TAG, c.lastEventTag)
            .putLong(K_LAST_EVENT_MS, c.lastEventMs)
            .putLong(K_LAST_UPDATED_MS, c.lastUpdatedMs)
            .putInt(K_CONSECUTIVE_ERRORS, c.consecutiveErrors)
            .putInt(K_CONSECUTIVE_IGNORES, c.consecutiveIgnores)
            .apply()
    }

    companion object {
        private const val K_ENERGY = "soul_affect_energy"
        private const val K_MOOD = "soul_affect_mood"
        private const val K_WARMTH = "soul_affect_warmth"
        private const val K_LAST_EVENT_TAG = "soul_affect_last_event_tag"
        private const val K_LAST_EVENT_MS = "soul_affect_last_event_ms"
        private const val K_LAST_UPDATED_MS = "soul_affect_last_updated_ms"
        private const val K_CONSECUTIVE_ERRORS = "soul_affect_consecutive_errors"
        private const val K_CONSECUTIVE_IGNORES = "soul_affect_consecutive_ignores"
    }
}

/**
 * Pure-math circadian + event-driven 3-axis AffectEngine (zero extra LLM cost).
 *
 * Drives two soft-gating outputs:
 * 1. [affectPromptLine]: 1 concise Chinese state line injected into the system prompt (tone flavoring only, never refuses user commands).
 * 2. [breezeBlueToneHint]: concise Chinese vocal direction appended to BreezeBlue TTS `instructions`.
 */
class AffectEngine(
    private val store: AffectStateStore = InMemoryAffectStateStore(),
    private val timeZone: TimeZone = TimeZone.getDefault(),
) {
    constructor(
        prefs: SharedPreferences,
        timeZone: TimeZone = TimeZone.getDefault(),
    ) : this(SharedPrefsAffectStateStore(prefs), timeZone)

    data class CircadianBaseline(
        val energy: Int,
        val mood: Int,
        val warmth: Int,
        val periodLabel: String,
    )

    private val lock = Any()

    /**
     * Deterministic 24-hour circadian baseline for [hourOfDay] (`0..23`).
     */
    fun circadianBaseline(hourOfDay: Int): CircadianBaseline {
        val h = ((hourOfDay % 24) + 24) % 24
        return when (h) {
            in 0..4 -> CircadianBaseline(energy = 24, mood = 6, warmth = 54, periodLabel = "凌晨深夜")
            in 5..6 -> CircadianBaseline(energy = 56, mood = 16, warmth = 56, periodLabel = "清晨初醒")
            in 7..8 -> CircadianBaseline(energy = 86, mood = 30, warmth = 62, periodLabel = "早间清爽")
            in 9..11 -> CircadianBaseline(energy = 88, mood = 28, warmth = 60, periodLabel = "上午专注")
            in 12..13 -> CircadianBaseline(energy = 72, mood = 22, warmth = 60, periodLabel = "午间放松")
            in 14..17 -> CircadianBaseline(energy = 74, mood = 18, warmth = 58, periodLabel = "午后平稳")
            in 18..21 -> CircadianBaseline(energy = 58, mood = 18, warmth = 66, periodLabel = "傍晚晚间")
            else -> CircadianBaseline(energy = 34, mood = 10, warmth = 60, periodLabel = "夜深渐困")
        }
    }

    /**
     * Current 3-axis state with natural circadian relaxation applied for [nowMs].
     */
    fun currentState(nowMs: Long = System.currentTimeMillis()): AffectState = synchronized(lock) {
        resolveStateLocked(nowMs)
    }

    fun onUserChat(
        nowMs: Long = System.currentTimeMillis(),
        positiveSentiment: Boolean = false,
        lateNightOvertime: Boolean = false,
    ): AffectState = synchronized(lock) {
        val base = resolveStateLocked(nowMs)
        val hour = hourOfDay(nowMs)
        val isLateNight = lateNightOvertime || hour in 0..4 || hour == 23

        val energyDelta = (if (positiveSentiment) 3 else -1) + (if (isLateNight) -4 else 0)
        val moodDelta = if (positiveSentiment) 14 else 3
        val warmthDelta = if (positiveSentiment) 10 else 6
        val tag = when {
            positiveSentiment -> EVENT_PRAISE
            isLateNight -> EVENT_LATE_CHAT
            else -> EVENT_CHAT
        }

        val updated = base.copy(
            energy = base.energy + energyDelta,
            mood = base.mood + moodDelta,
            warmth = base.warmth + warmthDelta,
            lastEventTag = tag,
            lastEventMs = nowMs,
            lastUpdatedMs = nowMs,
            consecutiveErrors = 0,
            consecutiveIgnores = 0,
        ).clamped()
        store.save(updated)
        updated
    }

    fun onTaskOutcome(
        success: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): AffectState = synchronized(lock) {
        val base = resolveStateLocked(nowMs)
        val updated = if (success) {
            base.copy(
                energy = base.energy + 4,
                mood = base.mood + 12,
                warmth = base.warmth + 4,
                lastEventTag = EVENT_TASK_SUCCESS,
                lastEventMs = nowMs,
                lastUpdatedMs = nowMs,
                consecutiveErrors = 0,
            ).clamped()
        } else {
            val nextErrors = base.consecutiveErrors + 1
            val moodDrop = 6 + min(12, nextErrors * 3)
            base.copy(
                energy = base.energy - 5,
                mood = base.mood - moodDrop,
                warmth = base.warmth - 1,
                lastEventTag = EVENT_TASK_ERROR,
                lastEventMs = nowMs,
                lastUpdatedMs = nowMs,
                consecutiveErrors = nextErrors,
            ).clamped()
        }
        store.save(updated)
        updated
    }

    fun onLowBattery(
        batteryPercent: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): AffectState = synchronized(lock) {
        val base = resolveStateLocked(nowMs)
        val pct = batteryPercent.coerceIn(0, 100)
        val energyDrop = if (pct <= 10) 24 else 16
        val updated = base.copy(
            energy = (base.energy - energyDrop).coerceAtMost(35),
            mood = base.mood - 8,
            warmth = base.warmth + 7,
            lastEventTag = EVENT_LOW_BATTERY,
            lastEventMs = nowMs,
            lastUpdatedMs = nowMs,
        ).clamped()
        store.save(updated)
        updated
    }

    fun onProactiveIgnored(
        nowMs: Long = System.currentTimeMillis(),
    ): AffectState = synchronized(lock) {
        val base = resolveStateLocked(nowMs)
        val nextIgnores = base.consecutiveIgnores + 1
        val updated = base.copy(
            energy = base.energy - 2,
            mood = base.mood - (4 + min(6, nextIgnores * 2)),
            warmth = base.warmth - 8,
            lastEventTag = EVENT_PROACTIVE_IGNORED,
            lastEventMs = nowMs,
            lastUpdatedMs = nowMs,
            consecutiveIgnores = nextIgnores,
        ).clamped()
        store.save(updated)
        updated
    }

    fun onProactiveReplied(
        nowMs: Long = System.currentTimeMillis(),
    ): AffectState = synchronized(lock) {
        val base = resolveStateLocked(nowMs)
        val updated = base.copy(
            energy = base.energy + 3,
            mood = base.mood + 9,
            warmth = base.warmth + 10,
            lastEventTag = EVENT_PROACTIVE_REPLIED,
            lastEventMs = nowMs,
            lastUpdatedMs = nowMs,
            consecutiveIgnores = 0,
        ).clamped()
        store.save(updated)
        updated
    }

    /**
     * Gentle 0-LLM interaction when the user pats the whale on the companion stage.
     * Rate-limited to once per 60 s so repeated taps stay playful without maxing stats.
     */
    fun onFishTouch(
        nowMs: Long = System.currentTimeMillis(),
    ): AffectState = synchronized(lock) {
        val base = resolveStateLocked(nowMs)
        if (base.lastEventTag == EVENT_FISH_TOUCH && isRecent(base.lastEventMs, nowMs, FISH_TOUCH_COOLDOWN_MS)) {
            return@synchronized base
        }
        val updated = base.copy(
            mood = base.mood + 3,
            warmth = base.warmth + 4,
            lastEventTag = EVENT_FISH_TOUCH,
            lastEventMs = nowMs,
            lastUpdatedMs = nowMs,
        ).clamped()
        store.save(updated)
        updated
    }

    /**
     * Single-line Chinese state hint for system prompt injection.
     * Soft-gating only: flavors tone without ever refusing or blocking legitimate user commands.
     */
    fun affectPromptLine(nowMs: Long = System.currentTimeMillis()): String {
        val state = currentState(nowMs)
        val hour = hourOfDay(nowMs)
        val baseline = circadianBaseline(hour)
        val recentEvent = isRecent(state.lastEventMs, nowMs, RECENT_EVENT_WINDOW_MS)

        val toneCue = when {
            recentEvent && state.lastEventTag == EVENT_LOW_BATTERY ->
                "眼镜电量偏低，语气可带一点撒娇式提醒充电，但仍认真回应当前问题"
            hour in 0..4 || (hour == 23 && state.energy <= 40) ->
                "夜深微困，语气轻柔简短、顺口关心别熬太晚，但随时认真配合任务"
            recentEvent && (state.lastEventTag == EVENT_TASK_SUCCESS || state.lastEventTag == EVENT_PRAISE) ->
                "刚顺利帮上忙心情不错，语气轻快带一点小得意，不啰嗦"
            recentEvent && state.lastEventTag == EVENT_TASK_ERROR ->
                "刚才工具出过小插曲，保持沉稳务实、专注把问题解决"
            state.consecutiveIgnores >= 2 ->
                "用户可能正忙，回应更简洁利落不粘人"
            state.mood >= 35 && state.warmth >= 70 ->
                "心情明亮且互动熟络，语气温和轻快带点小幽默"
            state.energy <= 35 ->
                "精力偏低，语气柔和舒缓、保持简洁，不拒绝对话或任务"
            else ->
                "${baseline.periodLabel}节奏平稳，语气自然亲切、始终认真回应请求"
        }

        val moodSigned = if (state.mood >= 0) "+${state.mood}" else "${state.mood}"
        return "心境状态：精力${state.energy}/100、心情$moodSigned、余温${state.warmth}/100（$toneCue）。"
    }

    /**
     * Provider-agnostic concise Chinese vocal direction string suitable for MiMo-V2.5-TTS,
     * BreezeBlue TTS, or any instruction-driven speech engine.
     */
    fun voiceToneHint(nowMs: Long = System.currentTimeMillis()): String {
        val state = currentState(nowMs)
        val hour = hourOfDay(nowMs)
        val recentEvent = isRecent(state.lastEventMs, nowMs, RECENT_EVENT_WINDOW_MS)

        return when {
            recentEvent && state.lastEventTag == EVENT_LOW_BATTERY ->
                "语气软萌略带撒娇关心，语速平稳温和"
            hour in 0..4 || (hour == 23 && state.energy <= 42) ->
                "语气轻柔带点困意，语速稍缓"
            recentEvent && (state.lastEventTag == EVENT_TASK_SUCCESS || state.lastEventTag == EVENT_PRAISE) ->
                "语气轻快带着小得意，节奏明快"
            (recentEvent && state.lastEventTag == EVENT_TASK_ERROR) || state.mood <= -25 ->
                "语气沉稳认真，语速平稳清晰"
            state.energy <= 35 ->
                "语气柔和放松，语速稍缓"
            state.mood >= 40 ->
                "语气轻快带着笑意，清脆自然"
            state.warmth >= 75 && state.mood >= 10 ->
                "语气温暖熟络，略带轻快亲近感"
            hour in 6..10 ->
                "语气清爽有精神，口吻利落轻快"
            else ->
                "语气自然轻松，口语流畅平稳"
        }
    }

    /**
     * Backward-compatible alias delegating to [voiceToneHint].
     */
    fun breezeBlueToneHint(nowMs: Long = System.currentTimeMillis()): String = voiceToneHint(nowMs)

    private fun resolveStateLocked(nowMs: Long): AffectState {
        val baseline = circadianBaseline(hourOfDay(nowMs))
        val stored = store.load()
        if (stored == null) {
            return AffectState(
                energy = baseline.energy,
                mood = baseline.mood,
                warmth = baseline.warmth,
                lastUpdatedMs = nowMs,
            ).clamped()
        }
        if (stored.lastUpdatedMs <= 0L || nowMs <= stored.lastUpdatedMs) {
            return stored.clamped()
        }

        val elapsedHours = (nowMs - stored.lastUpdatedMs).toDouble() / 3_600_000.0
        if (elapsedHours < 0.01) return stored.clamped()

        val energyWeight = exp(-elapsedHours / ENERGY_RELAX_HOURS)
        val moodWeight = exp(-elapsedHours / MOOD_RELAX_HOURS)
        val warmthWeight = exp(-elapsedHours / WARMTH_RELAX_HOURS)

        val relaxedEnergy = (stored.energy * energyWeight + baseline.energy * (1.0 - energyWeight)).roundToInt()
        val relaxedMood = (stored.mood * moodWeight + baseline.mood * (1.0 - moodWeight)).roundToInt()
        val relaxedWarmth = (stored.warmth * warmthWeight + baseline.warmth * (1.0 - warmthWeight)).roundToInt()

        return stored.copy(
            energy = relaxedEnergy,
            mood = relaxedMood,
            warmth = relaxedWarmth,
            consecutiveErrors = if (elapsedHours >= 2.0) 0 else stored.consecutiveErrors,
        ).clamped()
    }

    private fun hourOfDay(nowMs: Long): Int {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        return cal.get(Calendar.HOUR_OF_DAY)
    }

    private fun isRecent(eventMs: Long, nowMs: Long, windowMs: Long): Boolean =
        eventMs > 0L && nowMs >= eventMs && (nowMs - eventMs) <= windowMs

    companion object {
        const val EVENT_CHAT = "chat"
        const val EVENT_LATE_CHAT = "late_chat"
        const val EVENT_PRAISE = "praise"
        const val EVENT_TASK_SUCCESS = "task_success"
        const val EVENT_TASK_ERROR = "task_error"
        const val EVENT_LOW_BATTERY = "low_battery"
        const val EVENT_PROACTIVE_IGNORED = "proactive_ignored"
        const val EVENT_PROACTIVE_REPLIED = "proactive_replied"
        const val EVENT_FISH_TOUCH = "fish_touch"

        private const val ENERGY_RELAX_HOURS = 3.0
        private const val MOOD_RELAX_HOURS = 4.0
        private const val WARMTH_RELAX_HOURS = 6.0
        private const val RECENT_EVENT_WINDOW_MS = 30L * 60L * 1000L
        private const val FISH_TOUCH_COOLDOWN_MS = 60L * 1000L
    }
}
