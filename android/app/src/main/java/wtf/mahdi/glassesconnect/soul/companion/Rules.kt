package wtf.mahdi.glassesconnect.soul.companion

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import wtf.mahdi.glassesconnect.soul.tools.ChineseTimeParser

internal fun dateText(time: Long, pattern: String = "yyyy-MM-dd HH:mm") =
    SimpleDateFormat(pattern, Locale.CHINA).format(Date(time))

internal fun weekStart(time: Long, shift: Int = 0): Long = Calendar.getInstance().apply {
    timeInMillis = time
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
    add(Calendar.DAY_OF_MONTH, -((get(Calendar.DAY_OF_WEEK) + 5) % 7) + shift * 7)
}.timeInMillis

internal fun stamp(ms: Long) = "%02d:%02d".format(Locale.ROOT, ms / 60000, ms / 1000 % 60)

internal object SightRules {
    private val places = Regex("车位|停车|车停|停[在到这哪]|记.{0,6}车|车(子)?在(哪|什么地方)|车呢|我的车|找车")
    private val things = Regex("车钥匙|家门钥匙|钥匙|护照|钱包|眼镜盒|耳机|文件夹?|证件|充电器|雨伞|背包|书包|遥控器|水杯|鼠标|银行卡|电脑|快递|包裹")
    private val location = Regex("在哪|放哪|哪里|哪儿|什么地方|找一下|帮我找|找车|放到哪|停哪|记得.*哪|在哪儿|车呢|停在什么位置|放在什么位置|放.*哪|停.*哪|藏.*哪")
    private val save = Regex("记住|记下|记一|保存|记录|帮我记|存下|放这|停这")
    private val code = Regex("取件码|提货码|取货码|快递码|提取码")
    val again = Regex("重新(拍|看)|再拍|换一张|重拍|再看一下眼前")
    val follow = Regex("这张|图里|图上|这上面|上面写|刚才那|刚刚那|第[一二三四五六七八九十0-9]+[场步条行个页项]|下一步|地点|地址|时间呢|^几点[开结钟呢到]|^几点[？?]?$|在哪举行|什么时候开始|再解释|继续读|还有呢|再说一遍|图中|左边|右边|上面的|下一条|那一场|图里的|说明书|这幅|这个怎么|那它|那一行|讲座在哪|这场|哪一站|哪个门|这段话|读给我听|上一个图")
    fun query(q: String) = when {
        code.containsMatchIn(q) && Regex("多少|查询|告诉我|查一下|之前|上次|我的|刚才|是什么").containsMatchIn(q) && !save.containsMatchIn(q) -> "取件码"
        save.containsMatchIn(q) || !location.containsMatchIn(q) -> null
        things.containsMatchIn(q) -> things.find(q)?.value
        places.containsMatchIn(q) -> "停车"
        else -> null
    }

    fun objectName(q: String): String? {
        if (!save.containsMatchIn(q)) return null
        if (code.containsMatchIn(q)) return "取件码"
        things.find(q)?.value?.let { return it }
        if (places.containsMatchIn(q)) return "停车"
        return Regex("(?:记住|记一下|记下)(?:我把|我的|这个|把)?(.{1,12}?)(?:放|藏|的位置)").find(q)?.groupValues?.get(1)
    }

    fun intent(q: String): String? = when {
        code.containsMatchIn(q) -> "取件码"
        q.contains("提醒") || q.contains("加到日历") || q.contains("加入日程") -> "提醒"
        objectName(q) != null -> "位置"
        Regex("识字|读一下|读出|文字|写了什么|写的什么|提取文本|OCR|念一下|念出来",RegexOption.IGNORE_CASE).containsMatchIn(q) -> "文字"
        else -> null
    }

    fun needsImage(q: String) = again.containsMatchIn(q) || when (intent(q)) {
        "提醒" -> Regex("这[个场张次]|海报|车票|票上|看一下|看图|牌子|^提前").containsMatchIn(q)
        "取件码", "文字", "位置" -> true
        else -> false
    }

    fun pickup(raw: String): String? {
        val text=raw.replace(Regex("[ \\t]+"),"")
        val explicit = Regex("""(?:取件码|提货码|取货码|快递码|提取码)\s*[:：是为]?\s*([A-Za-z0-9]+(?:[-－][A-Za-z0-9]+)*)""")
            .findAll(text).map { it.groupValues[1] }.filter { it.length in 3..18 }.distinct().toList()
        return if (explicit.isNotEmpty()) explicit.singleOrNull()
            else text.trim().takeIf { it.matches(Regex("""(?:\d{1,4}[-－]){0,3}\d{3,8}""")) }
    }

    fun advance(q: String): Int? {
        if ("不提前" in q || "准时" in q) return 0
        val part = q.substringAfterLast("提前", "")
        if (part.startsWith("半小时") || part.startsWith("半个小时")) return 30
        val match = Regex("""([零一二三四五六七八九十百两\d]+)个?(小时|分钟|分|天)""").find(part) ?: return null
        val n = ChineseTimeParser.parseCnNumber(match.groupValues[1])?.toInt() ?: return null
        return n.coerceIn(0, 365) * when(match.groupValues[2]) { "小时" -> 60; "天" -> 1440; else -> 1 }
    }

    // Never infer a year from a partial poster or silently roll a past date forward.
    fun dates(text: String): List<String> {
        val pattern = Regex("""(?<!\d)(20\d{2})\s*[年./-]\s*(\d{1,2})\s*[月./-]\s*(\d{1,2})[日号]?[ \t]*(?:[(（]?(?:周|星期)[一二三四五六日天][)）]?)?\s*(上午|下午|晚上|中午)?\s*(\d{1,2})\s*[:：点时]\s*(\d{1,2}|半)?""")
        return pattern.findAll(text).mapNotNull {
            val (y,m,d,ap,h,min) = it.destructured
            val hour = h.toInt() + if (ap in listOf("下午","晚上","中午") && h.toInt() < 12) 12 else 0
            val value = "%s-%02d-%02d %02d:%02d".format(Locale.ROOT,y,m.toInt(),d.toInt(),hour,if(min=="半") 30 else min.toIntOrNull() ?: 0)
            value.takeIf { parse(it) != null }
        }.distinct().toList()
    }

    fun parse(value: String): Long? {
        if (!value.matches(Regex("""20\d\d-\d\d-\d\d \d\d:\d\d"""))) return null
        return runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).apply { isLenient = false }.parse(value)?.time }.getOrNull()
    }
}

internal data class Moment(val key: String, val time: Long, val text: String, val photo: String? = null)

internal fun selectWeek(items: List<Moment>, start: Long, blocked: Set<String>, words: List<String>): List<Moment> {
    val end = weekStart(start, 1)
    val privateText = Regex("验证码|取件码|提货码|取货码|快递码|提取码|密码|车位|停车|会议|转写|录音|地[下上].{0,4}层|定位|经纬度|精确位置|放在|住址|门牌|sk-[a-zA-Z0-9]")
    val candidates = items.filter { m ->
        m.time in start until end && m.key !in blocked && dateText(m.time,"yyyy-MM-dd") !in blocked &&
            m.text.isNotBlank() && !privateText.containsMatchIn(m.text) && words.none { it.isNotBlank() && m.text.contains(it,true) }
    }.sortedBy { it.time }.distinctBy { it.text.replace(Regex("""[\s\p{P}]"""),"").take(42) }
    val days = candidates.distinctBy { dateText(it.time,"yyyy-MM-dd") }
    return (days + candidates).distinctBy { it.key }.take(3).sortedBy { it.time }
}
