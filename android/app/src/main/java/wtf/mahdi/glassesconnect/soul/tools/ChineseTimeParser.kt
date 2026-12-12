package wtf.mahdi.glassesconnect.soul.tools

import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToLong

/**
 * Result of parsing a Chinese/English relative, absolute, or recurring reminder time expression.
 */
data class ParsedReminderTime(
    val triggerAtMs: Long,
    val repeatRule: String = "",
    val normalizedLabel: String = "",
)

/**
 * Pure-Kotlin natural-language Chinese/English reminder time parser & repeat scheduler (API 24+ safe).
 *
 * Supports:
 * - Relative times: `"20分钟后"`, `"半小时后"`, `"两小时后"`, `"1小时30分钟后"`, `"5秒后"`, `"in 20 minutes"`.
 * - Absolute times: `"明天上午9点"`, `"今天下午3点半"`, `"后天晚上8点"`, `"12月20日10点"`, `"2026-12-20 09:30"`.
 * - Recurring rules: `"每天早上8点"` (`"daily"`), `"工作日9点"` (`"weekdays"`), `"每周一9点"` (`"weekly"`).
 */
object ChineseTimeParser {
    const val REPEAT_NONE = ""
    const val REPEAT_DAILY = "daily"
    const val REPEAT_WEEKDAYS = "weekdays"
    const val REPEAT_WEEKLY = "weekly"

    private val CN_DIGITS: Map<Char, Int> = mapOf(
        '零' to 0,
        '〇' to 0,
        '一' to 1,
        '二' to 2,
        '两' to 2,
        '俩' to 2,
        '三' to 3,
        '四' to 4,
        '五' to 5,
        '六' to 6,
        '七' to 7,
        '八' to 8,
        '九' to 9,
    )

    // Maps Chinese weekday char -> Calendar.DAY_OF_WEEK
    private val WEEKDAY_TO_CALENDAR: Map<Char, Int> = mapOf(
        '一' to Calendar.MONDAY,
        '二' to Calendar.TUESDAY,
        '三' to Calendar.WEDNESDAY,
        '四' to Calendar.THURSDAY,
        '五' to Calendar.FRIDAY,
        '六' to Calendar.SATURDAY,
        '日' to Calendar.SUNDAY,
        '天' to Calendar.SUNDAY,
    )

    // Maps Chinese weekday char -> Monday-based index (0=Mon..6=Sun)
    private val WEEKDAY_MON_INDEX: Map<Char, Int> = mapOf(
        '一' to 0,
        '二' to 1,
        '三' to 2,
        '四' to 3,
        '五' to 4,
        '六' to 5,
        '日' to 6,
        '天' to 6,
    )

    private const val NUM_TOKEN = "(?:\\d+(?:\\.\\d+)?|[零〇一二两俩三四五六七八九十]+)"

    private val HALF_HOUR_RE = Regex("^(?:过)?半个?小时(?:以?后|之后|后)$")
    private val QUARTER_HOUR_RE = Regex("^(?:过)?一刻钟(?:以?后|之后|后)$")
    private val HR_HALF_PREFIX_RE = Regex("($NUM_TOKEN)个?半小时(?:以?后|之后|后)?")
    private val HR_MIN_RE = Regex("(?:过)?($NUM_TOKEN)个?小时(?:零)?($NUM_TOKEN)分(?:钟)?(?:以?后|之后|后)?")
    private val HR_HALF_SUFFIX_RE = Regex("(?:过)?($NUM_TOKEN)个?小时半(?:以?后|之后|后)?")
    private val REL_ZH_RE = Regex("(?:过)?($NUM_TOKEN)(?:个)?(天|日|小时|钟头|分钟|分|秒钟|秒)(?:以?后|之后|后)")
    private val REL_ZH_GUO_RE = Regex("^过($NUM_TOKEN)(?:个)?(天|日|小时|钟头|分钟|分|秒钟|秒)$")
    private val REL_EN_RE = Regex(
        "^(?:in\\s+)?(\\d+(?:\\.\\d+)?)\\s*(s|sec|secs|seconds?|m|min|mins|minutes?|h|hr|hrs|hours?|d|days?)$",
        RegexOption.IGNORE_CASE,
    )

    private val YMD_RE = Regex("^(?:(\\d{4})年)?(\\d{1,2})月(\\d{1,2})[日号](.*)$")
    private val WK_RE = Regex("^(下下|下|本|这)?(?:周|星期)([一二三四五六日天])(.*)$")
    private val COLON_TIME_RE = Regex("^(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2}))?$")
    private val CN_TIME_RE = Regex("^($NUM_TOKEN)[点时](?:(半|一刻|三刻)|(?:零)?($NUM_TOKEN)分?|整)?$")

    private val RECUR_WEEKDAYS_RE = Regex("^(?:每个?工作日|工作日)(.*)$")
    private val RECUR_DAILY_RE = Regex("^(?:每天|每日|天天)(.*)$")
    private val RECUR_WEEKLY_RE = Regex("^每(?:周|星期)([一二三四五六日天])(.*)$")
    private val RECUR_EN_DAILY_RE = Regex("^(?:every\\s+day|daily)\\s*(.*)$", RegexOption.IGNORE_CASE)
    private val RECUR_EN_WEEKDAYS_RE = Regex("^(?:every\\s+weekday|weekdays?)\\s*(.*)$", RegexOption.IGNORE_CASE)

    private val DAY_PREFIXES: List<Triple<String, Int, String>> = listOf(
        Triple("大后天", 3, ""),
        Triple("后天", 2, ""),
        Triple("明天", 1, ""),
        Triple("明早", 1, "早上"),
        Triple("明晚", 1, "晚上"),
        Triple("今天", 0, ""),
        Triple("今早", 0, "早上"),
        Triple("今晚", 0, "晚上"),
    )

    private val PERIOD_TOKENS: List<String> = listOf(
        "凌晨", "早上", "早晨", "上午", "中午", "下午", "傍晚", "晚上", "夜里", "夜间",
    )

    private val ISO_PATTERNS: List<String> = listOf(
        "yyyy-MM-dd HH:mm:ss",
        "yyyy-MM-dd HH:mm",
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm",
    )

    fun parseCnNumber(token: String?): Double? {
        val s = token?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (s == "半") return 0.5
        s.toDoubleOrNull()?.let { return it }

        if (s == "十") return 10.0
        val shiIdx = s.indexOf('十')
        if (shiIdx >= 0) {
            val left = s.substring(0, shiIdx)
            val right = s.substring(shiIdx + 1)
            val tens = when {
                left.isEmpty() -> 1
                left.length == 1 -> CN_DIGITS[left[0]] ?: return null
                else -> return null
            }
            val ones = when {
                right.isEmpty() -> 0
                right.length == 1 -> CN_DIGITS[right[0]] ?: return null
                else -> return null
            }
            return (tens * 10 + ones).toDouble()
        }
        if (s.length == 1) {
            return CN_DIGITS[s[0]]?.toDouble()
        }
        return null
    }

    /**
     * Parse [expr] relative to [nowMs] in [timeZone]. Throws [IllegalArgumentException] on invalid input.
     */
    fun parse(
        expr: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): ParsedReminderTime {
        val raw = expr.trim()
        require(raw.isNotEmpty()) { "提醒时间不能为空。" }

        val text = raw.replace('：', ':').trim()
        val compact = text.replace(Regex("\\s+"), "")

        // 0. Check recurring prefixes first ("每天早上8点", "工作日9点", "每周一9点", "daily 08:00")
        RECUR_WEEKDAYS_RE.matchEntire(compact)?.let { m ->
            val tail = m.groupValues[1]
            val (hour, minute, second) = parseTimeOfDayForRecurring(tail, expr)
            val trigger = nextWeekdayTrigger(nowMs, hour, minute, second, timeZone)
            val label = "工作日 %02d:%02d（下次 %s）".format(
                Locale.US, hour, minute, SoulModelUtils.formatLocalShortDateTime(trigger, timeZone),
            )
            return ParsedReminderTime(triggerAtMs = trigger, repeatRule = REPEAT_WEEKDAYS, normalizedLabel = label)
        }
        RECUR_EN_WEEKDAYS_RE.matchEntire(text)?.let { m ->
            val tail = m.groupValues[1].replace(Regex("\\s+"), "")
            val (hour, minute, second) = parseTimeOfDayForRecurring(tail, expr)
            val trigger = nextWeekdayTrigger(nowMs, hour, minute, second, timeZone)
            val label = "工作日 %02d:%02d（下次 %s）".format(
                Locale.US, hour, minute, SoulModelUtils.formatLocalShortDateTime(trigger, timeZone),
            )
            return ParsedReminderTime(triggerAtMs = trigger, repeatRule = REPEAT_WEEKDAYS, normalizedLabel = label)
        }
        RECUR_DAILY_RE.matchEntire(compact)?.let { m ->
            val tail = m.groupValues[1]
            val (hour, minute, second) = parseTimeOfDayForRecurring(tail, expr)
            val trigger = nextDailyTrigger(nowMs, hour, minute, second, timeZone)
            val label = "每天 %02d:%02d（下次 %s）".format(
                Locale.US, hour, minute, SoulModelUtils.formatLocalShortDateTime(trigger, timeZone),
            )
            return ParsedReminderTime(triggerAtMs = trigger, repeatRule = REPEAT_DAILY, normalizedLabel = label)
        }
        RECUR_EN_DAILY_RE.matchEntire(text)?.let { m ->
            val tail = m.groupValues[1].replace(Regex("\\s+"), "")
            val (hour, minute, second) = parseTimeOfDayForRecurring(tail, expr)
            val trigger = nextDailyTrigger(nowMs, hour, minute, second, timeZone)
            val label = "每天 %02d:%02d（下次 %s）".format(
                Locale.US, hour, minute, SoulModelUtils.formatLocalShortDateTime(trigger, timeZone),
            )
            return ParsedReminderTime(triggerAtMs = trigger, repeatRule = REPEAT_DAILY, normalizedLabel = label)
        }
        RECUR_WEEKLY_RE.matchEntire(compact)?.let { m ->
            val targetCalDow = WEEKDAY_TO_CALENDAR[m.groupValues[1][0]]
                ?: throw IllegalArgumentException("无法识别星期：$expr")
            val (hour, minute, second) = parseTimeOfDayForRecurring(m.groupValues[2], expr)
            val trigger = nextWeeklyTrigger(nowMs, targetCalDow, hour, minute, second, timeZone)
            val label = "每周${m.groupValues[1]} %02d:%02d（下次 %s）".format(
                Locale.US, hour, minute, SoulModelUtils.formatLocalShortDateTime(trigger, timeZone),
            )
            return ParsedReminderTime(triggerAtMs = trigger, repeatRule = REPEAT_WEEKLY, normalizedLabel = label)
        }

        // 1. Direct ISO / YYYY-MM-DD HH:MM(:SS)
        for (pattern in ISO_PATTERNS) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    this.timeZone = timeZone
                }.parse(text)
            }.getOrNull()
            if (parsed != null) {
                return ParsedReminderTime(
                    triggerAtMs = parsed.time,
                    repeatRule = REPEAT_NONE,
                    normalizedLabel = SoulModelUtils.formatLocalShortDateTime(parsed.time, timeZone),
                )
            }
        }

        // 2. Relative Chinese & English durations
        parseRelativeDurationMs(compact, text)?.let { deltaMs ->
            val target = nowMs + deltaMs
            return ParsedReminderTime(
                triggerAtMs = target,
                repeatRule = REPEAT_NONE,
                normalizedLabel = SoulModelUtils.formatLocalShortDateTime(target, timeZone),
            )
        }

        // 3. Absolute Chinese date/time expressions
        val refCal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val targetCal = (refCal.clone() as Calendar).apply {
            set(Calendar.MILLISECOND, 0)
            set(Calendar.SECOND, 0)
        }

        var explicitDate = false
        var explicitYear = false
        var matchedMonthDay = false
        var implicitPeriod = ""
        var rest = compact

        val ymdMatch = YMD_RE.matchEntire(rest)
        if (ymdMatch != null) {
            val yearStr = ymdMatch.groupValues[1]
            val mon = ymdMatch.groupValues[2].toInt()
            val day = ymdMatch.groupValues[3].toInt()
            val year = if (yearStr.isNotEmpty()) yearStr.toInt() else refCal.get(Calendar.YEAR)
            validateCalendarDate(year, mon, day, expr)
            explicitYear = yearStr.isNotEmpty()
            explicitDate = true
            matchedMonthDay = true
            targetCal.set(Calendar.YEAR, year)
            targetCal.set(Calendar.MONTH, mon - 1)
            targetCal.set(Calendar.DAY_OF_MONTH, day)
            rest = ymdMatch.groupValues[4]
        } else {
            var matchedPrefix = false
            for ((prefix, dayOffset, periodHint) in DAY_PREFIXES) {
                if (rest.startsWith(prefix)) {
                    targetCal.add(Calendar.DAY_OF_MONTH, dayOffset)
                    explicitDate = true
                    implicitPeriod = periodHint
                    rest = rest.removePrefix(prefix)
                    matchedPrefix = true
                    break
                }
            }
            if (!matchedPrefix) {
                val wkMatch = WK_RE.matchEntire(rest)
                if (wkMatch != null) {
                    val wkPrefix = wkMatch.groupValues[1]
                    val wkChar = wkMatch.groupValues[2][0]
                    val wd = WEEKDAY_MON_INDEX[wkChar] ?: throw IllegalArgumentException("无法识别星期：$expr")
                    val refMonIdx = mondayBasedWeekday(refCal)
                    var deltaDays = (wd - refMonIdx + 7) % 7
                    when (wkPrefix) {
                        "下" -> deltaDays = (7 - refMonIdx) + wd
                        "下下" -> deltaDays = (14 - refMonIdx) + wd
                        "" -> if (deltaDays == 0) deltaDays = 7
                    }
                    targetCal.add(Calendar.DAY_OF_MONTH, deltaDays)
                    explicitDate = true
                    rest = wkMatch.groupValues[3]
                }
            }
        }

        var period = implicitPeriod
        for (pTok in PERIOD_TOKENS) {
            if (rest.startsWith(pTok)) {
                period = pTok
                rest = rest.removePrefix(pTok)
                break
            }
        }

        var hour: Int? = null
        var minute = 0
        var second = 0

        val colonMatch = COLON_TIME_RE.matchEntire(rest)
        if (colonMatch != null) {
            hour = colonMatch.groupValues[1].toInt()
            minute = colonMatch.groupValues[2].toInt()
            second = colonMatch.groupValues[3].takeIf { it.isNotEmpty() }?.toInt() ?: 0
        } else {
            val cnTimeMatch = CN_TIME_RE.matchEntire(rest)
            if (cnTimeMatch != null) {
                val hVal = parseCnNumber(cnTimeMatch.groupValues[1])
                val specialMin = cnTimeMatch.groupValues[2]
                val minTok = cnTimeMatch.groupValues[3]
                if (hVal != null) {
                    hour = hVal.toInt()
                    when {
                        specialMin == "半" -> minute = 30
                        specialMin == "一刻" -> minute = 15
                        specialMin == "三刻" -> minute = 45
                        minTok.isNotEmpty() -> {
                            val mVal = parseCnNumber(minTok)
                                ?: throw IllegalArgumentException("无法解析分钟数：$expr")
                            minute = mVal.toInt()
                        }
                    }
                }
            }
        }

        if (hour == null) {
            if (explicitDate && rest.isEmpty()) {
                hour = defaultHourForPeriod(period)
                minute = 0
            } else {
                throw IllegalArgumentException("无法识别时间表达：「$expr」。请说如“20分钟后”或“明天上午9点”。")
            }
        }

        val adjustedHour = applyPeriodToHour(hour, period)
        require(adjustedHour in 0..23 && minute in 0..59 && second in 0..59) {
            "时间超出有效范围：%02d:%02d".format(Locale.US, adjustedHour, minute)
        }

        targetCal.set(Calendar.HOUR_OF_DAY, adjustedHour)
        targetCal.set(Calendar.MINUTE, minute)
        targetCal.set(Calendar.SECOND, second)
        targetCal.set(Calendar.MILLISECOND, 0)

        if (!explicitDate && targetCal.timeInMillis <= nowMs) {
            targetCal.add(Calendar.DAY_OF_MONTH, 1)
        } else if (explicitDate && !explicitYear && matchedMonthDay && targetCal.timeInMillis <= nowMs) {
            val origMonth = targetCal.get(Calendar.MONTH)
            val origDay = targetCal.get(Calendar.DAY_OF_MONTH)
            var nextYear = targetCal.get(Calendar.YEAR) + 1
            while (!isValidGregorianDate(nextYear, origMonth + 1, origDay)) {
                nextYear++
            }
            targetCal.set(Calendar.YEAR, nextYear)
            targetCal.set(Calendar.MONTH, origMonth)
            targetCal.set(Calendar.DAY_OF_MONTH, origDay)
        }

        val triggerMs = targetCal.timeInMillis
        return ParsedReminderTime(
            triggerAtMs = triggerMs,
            repeatRule = REPEAT_NONE,
            normalizedLabel = SoulModelUtils.formatLocalShortDateTime(triggerMs, timeZone),
        )
    }

    /**
     * Compute the next firing timestamp strictly after [nowMs] for a repeating reminder,
     * preserving its local wall-clock `(hour, minute, second)` in [timeZone].
     * Returns `null` for one-shot (`""` / `"once"`) or unknown repeat rules.
     */
    fun computeNextRepeatTriggerMs(
        prevTriggerAtMs: Long,
        repeatRule: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long? {
        val rule = repeatRule.trim().lowercase(Locale.US)
        if (rule.isEmpty() || rule == "once" || rule == "none") return null

        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = if (prevTriggerAtMs > 0L) prevTriggerAtMs else nowMs
        }
        val origHour = cal.get(Calendar.HOUR_OF_DAY)
        val origMinute = cal.get(Calendar.MINUTE)
        val origSecond = cal.get(Calendar.SECOND)

        fun setWallClock(c: Calendar) {
            c.set(Calendar.HOUR_OF_DAY, origHour)
            c.set(Calendar.MINUTE, origMinute)
            c.set(Calendar.SECOND, origSecond)
            c.set(Calendar.MILLISECOND, 0)
        }

        return when (rule) {
            REPEAT_DAILY -> {
                do {
                    cal.add(Calendar.DAY_OF_MONTH, 1)
                    setWallClock(cal)
                } while (cal.timeInMillis <= nowMs)
                cal.timeInMillis
            }
            REPEAT_WEEKDAYS -> {
                do {
                    cal.add(Calendar.DAY_OF_MONTH, 1)
                    setWallClock(cal)
                } while (cal.timeInMillis <= nowMs || !isWeekday(cal))
                cal.timeInMillis
            }
            REPEAT_WEEKLY -> {
                do {
                    cal.add(Calendar.DAY_OF_MONTH, 7)
                    setWallClock(cal)
                } while (cal.timeInMillis <= nowMs)
                cal.timeInMillis
            }
            else -> null
        }
    }

    private fun parseRelativeDurationMs(compact: String, text: String): Long? {
        HR_HALF_PREFIX_RE.find(compact)?.let { m ->
            parseCnNumber(m.groupValues[1])?.let { hrs ->
                return ((hrs + 0.5) * 3_600_000.0).roundToLong()
            }
        }
        if (HALF_HOUR_RE.matches(compact)) return 30L * 60_000L
        if (QUARTER_HOUR_RE.matches(compact)) return 15L * 60_000L
        HR_MIN_RE.find(compact)?.let { m ->
            val hrs = parseCnNumber(m.groupValues[1])
            val mins = parseCnNumber(m.groupValues[2])
            if (hrs != null && mins != null) {
                return (hrs * 3_600_000.0 + mins * 60_000.0).roundToLong()
            }
        }
        HR_HALF_SUFFIX_RE.find(compact)?.let { m ->
            parseCnNumber(m.groupValues[1])?.let { hrs ->
                return ((hrs + 0.5) * 3_600_000.0).roundToLong()
            }
        }
        val relMatch = REL_ZH_RE.find(compact) ?: REL_ZH_GUO_RE.matchEntire(compact)
        if (relMatch != null) {
            val value = parseCnNumber(relMatch.groupValues[1])
            val unit = relMatch.groupValues[2]
            if (value != null) {
                return when (unit) {
                    "秒", "秒钟" -> (value * 1_000.0).roundToLong()
                    "分", "分钟" -> (value * 60_000.0).roundToLong()
                    "小时", "钟头" -> (value * 3_600_000.0).roundToLong()
                    "天", "日" -> (value * 86_400_000.0).roundToLong()
                    else -> null
                }
            }
        }
        REL_EN_RE.matchEntire(text)?.let { m ->
            val value = m.groupValues[1].toDoubleOrNull() ?: return null
            val unit = m.groupValues[2].lowercase(Locale.US)
            return when {
                unit.startsWith("s") -> (value * 1_000.0).roundToLong()
                unit.startsWith("m") -> (value * 60_000.0).roundToLong()
                unit.startsWith("h") -> (value * 3_600_000.0).roundToLong()
                unit.startsWith("d") -> (value * 86_400_000.0).roundToLong()
                else -> null
            }
        }
        return null
    }

    private fun parseTimeOfDayForRecurring(tail: String, rawExpr: String): Triple<Int, Int, Int> {
        var rest = tail.trim()
        var period = ""
        for (pTok in PERIOD_TOKENS) {
            if (rest.startsWith(pTok)) {
                period = pTok
                rest = rest.removePrefix(pTok)
                break
            }
        }
        if (rest.isEmpty()) {
            return Triple(defaultHourForPeriod(period), 0, 0)
        }
        COLON_TIME_RE.matchEntire(rest)?.let { m ->
            val h = applyPeriodToHour(m.groupValues[1].toInt(), period)
            val min = m.groupValues[2].toInt()
            val sec = m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt() ?: 0
            require(h in 0..23 && min in 0..59 && sec in 0..59) { "时间超出范围：$rawExpr" }
            return Triple(h, min, sec)
        }
        CN_TIME_RE.matchEntire(rest)?.let { m ->
            val hVal = parseCnNumber(m.groupValues[1])
                ?: throw IllegalArgumentException("无法解析重复提醒时间：$rawExpr")
            val specialMin = m.groupValues[2]
            val minTok = m.groupValues[3]
            val min = when {
                specialMin == "半" -> 30
                specialMin == "一刻" -> 15
                specialMin == "三刻" -> 45
                minTok.isNotEmpty() -> parseCnNumber(minTok)?.toInt()
                    ?: throw IllegalArgumentException("无法解析分钟数：$rawExpr")
                else -> 0
            }
            val h = applyPeriodToHour(hVal.toInt(), period)
            require(h in 0..23 && min in 0..59) { "时间超出范围：$rawExpr" }
            return Triple(h, min, 0)
        }
        throw IllegalArgumentException("无法解析重复提醒时间：「$rawExpr」。")
    }

    private fun nextDailyTrigger(nowMs: Long, hour: Int, minute: Int, second: Int, tz: TimeZone): Long {
        val cal = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= nowMs) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        return cal.timeInMillis
    }

    private fun nextWeekdayTrigger(nowMs: Long, hour: Int, minute: Int, second: Int, tz: TimeZone): Long {
        val cal = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
        }
        while (cal.timeInMillis <= nowMs || !isWeekday(cal)) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
            cal.set(Calendar.HOUR_OF_DAY, hour)
            cal.set(Calendar.MINUTE, minute)
            cal.set(Calendar.SECOND, second)
            cal.set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    private fun nextWeeklyTrigger(nowMs: Long, targetCalDow: Int, hour: Int, minute: Int, second: Int, tz: TimeZone): Long {
        val cal = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
        }
        while (cal.timeInMillis <= nowMs || cal.get(Calendar.DAY_OF_WEEK) != targetCalDow) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
            cal.set(Calendar.HOUR_OF_DAY, hour)
            cal.set(Calendar.MINUTE, minute)
            cal.set(Calendar.SECOND, second)
            cal.set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    private fun isWeekday(cal: Calendar): Boolean = when (cal.get(Calendar.DAY_OF_WEEK)) {
        Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY -> true
        else -> false
    }

    private fun mondayBasedWeekday(cal: Calendar): Int = when (cal.get(Calendar.DAY_OF_WEEK)) {
        Calendar.MONDAY -> 0
        Calendar.TUESDAY -> 1
        Calendar.WEDNESDAY -> 2
        Calendar.THURSDAY -> 3
        Calendar.FRIDAY -> 4
        Calendar.SATURDAY -> 5
        else -> 6
    }

    private fun applyPeriodToHour(hour: Int, period: String): Int = when (period) {
        "下午", "傍晚", "晚上", "今晚", "明晚", "后晚", "夜里", "夜间" ->
            if (hour in 1..11) hour + 12 else hour
        "中午" ->
            if (hour in 1..5) hour + 12 else hour
        "凌晨" ->
            if (hour == 12) 0 else hour
        else -> hour
    }

    private fun defaultHourForPeriod(period: String): Int = when (period) {
        "凌晨" -> 5
        "早上", "早晨", "上午" -> 9
        "中午" -> 12
        "下午" -> 14
        "傍晚" -> 18
        "晚上", "今晚", "明晚", "夜里", "夜间" -> 20
        else -> 9
    }

    private fun validateCalendarDate(year: Int, month1Based: Int, day: Int, expr: String) {
        require(isValidGregorianDate(year, month1Based, day)) {
            "日期无效：$expr"
        }
    }

    private fun isValidGregorianDate(year: Int, month1Based: Int, day: Int): Boolean {
        if (month1Based !in 1..12 || day !in 1..31) return false
        val probe = "%04d-%02d-%02d".format(Locale.US, year, month1Based, day)
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(probe) != null
        }.getOrDefault(false)
    }
}
