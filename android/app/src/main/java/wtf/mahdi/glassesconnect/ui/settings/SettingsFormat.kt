package wtf.mahdi.glassesconnect.ui.settings

import wtf.mahdi.glassesconnect.protocol.GlassesSettings

/** Display helpers over [GlassesSettings] (protocol labels remain in English; this maps them to Chinese for UI). */
object SettingsFormat {
    fun group(field: Int) = GlassesSettings.groups.first { it.field == field }
    fun item(field: Int, vararg path: Int) = group(field).let { g -> g to g.items.first { it.path == path.toList() } }

    /** Glasses settings used on the Device tab. Fields/paths from GlassesSettings.groups. */
    val shootingMode get() = item(7, 1)
    val videoDuration get() = item(7, 2)
    val voiceWake get() = item(6, 1)

    /** Screen order and localized group titles; unknown groups follow in protocol order. */
    private val order = listOf(7, 6, 8, 5, 9, 10, 1, 2, 3, 4)
    private val titles = mapOf(
        7 to "相机",
        6 to "AI 助手",
        8 to "音频与耳机",
        5 to "指示灯",
        9 to "固件更新 (OTA)",
        10 to "触控与按键手势",
        1 to "通知提醒",
        2 to "勿扰模式",
        3 to "佩戴设置",
        4 to "断连提醒",
    )

    private val itemLabels = mapOf(
        // Indicator light (5)
        "Brightness" to "指示灯亮度",
        "Lower level supported (read-only)" to "支持极低亮度（只读）",
        "Charging light" to "充电指示灯",
        // AI assistant (6)
        "Voice wake-up" to "语音唤醒",
        "Camera access" to "相机权限",
        "Collaboration wake-up" to "协同唤醒",
        "Supported tones (read-only; 3 = both)" to "支持的音色（只读；3 表示全部支持）",
        "Voice tone" to "语音音色",
        "Eye tracking" to "视线追踪",
        // Media / Camera (7)
        "Shooting mode" to "拍摄按键模式",
        "Video duration" to "单次录像时长",
        "Auto sync (official app always sends off)" to "自动同步（官方 App 始终发送关闭）",
        "Mic pickup" to "麦克风收音方向",
        "Overheat protection" to "过热保护",
        "Shield reminder" to "遮挡提示",
        "Hint volume" to "提示音量",
        "Record gesture" to "录音手势",
        "Preview on watch" to "手表预览",
        "Live photo" to "动态照片",
        "Ratio / quality" to "画幅与画质",
        "Slow-motion duration" to "慢动作时长",
        "Exercise delay duration" to "运动延时时长",
        // Headset / Audio (8)
        "Wear detection" to "佩戴检测",
        "Adaptive volume" to "自适应音量",
        "Prevent sound leak" to "防漏音",
        "Music control" to "音乐控制",
        "Sound effect" to "音效模式",
        // OTA (9)
        "Silent update" to "静默更新",
        "Auto download" to "自动下载",
        "Auto upgrade" to "自动更新",
        // Gestures (10)
        "Touchpad: tap" to "触控板：单击",
        "Touchpad: double tap" to "触控板：双击",
        "Touchpad: triple tap" to "触控板：三击",
        "Touchpad: long press" to "触控板：长按",
        "Touchpad: swipe back→front" to "触控板：从后向前滑",
        "Touchpad: swipe front→back" to "触控板：从前向后滑",
        "Touchpad: two-finger tap" to "触控板：双指轻点",
        "Touchpad: two-finger long press" to "触控板：双指长按",
        "Button: short press" to "实体按键：短按",
        "Button: long press" to "实体按键：长按",
        // Notifications (1)
        "Auto screen" to "通知自动亮屏",
        "Only on lock screen" to "仅锁屏时提醒",
        "Only when worn" to "仅佩戴时提醒",
        "Wrist drop" to "垂腕关闭提醒",
        // Do not disturb (2)
        "Sync with phone" to "与手机同步勿扰",
        // Wear (3)
        "Wear mode" to "佩戴模式",
        "Power mode" to "功耗模式",
        // Disconnect reminder (4)
        "Alert" to "断连提示",
    )

    private val choiceLabels = mapOf(
        "On" to "开启",
        "Off" to "关闭",
        "Off (risky)" to "关闭（有风险）",
        "Lower" to "极低",
        "Low" to "低",
        "Middle" to "中",
        "High" to "高",
        "Auto" to "自动",
        "Suger" to "蜜糖",
        "Pomelo" to "青柚",
        "Tap photo / hold video" to "单击拍照 / 长按录像",
        "Tap video / hold photo" to "单击录像 / 长按拍照",
        "All directions" to "全向收音",
        "Forward" to "前方收音",
        "Two-finger tap" to "双指轻点",
        "Two-finger hold" to "双指长按",
        "None" to "关闭",
        "Single tap" to "单击镜腿",
        "Double tap" to "双击镜腿",
    )

    val ordered get() = GlassesSettings.groups.sortedBy { order.indexOf(it.field).let { i -> if (i < 0) 99 else i } }
    fun title(g: GlassesSettings.Group): String = titles[g.field] ?: g.title
    fun label(item: GlassesSettings.Item): String = itemLabels[item.label] ?: item.label

    fun options(kind: GlassesSettings.Choice, current: Long?): List<Pair<Long, String>> =
        (kind.options.keys + listOfNotNull(current)).distinct().map { it to (kind.options[it]?.let(::pretty) ?: "原始值 $it") }

    fun value(item: GlassesSettings.Item, v: Long?): String = when {
        v == null -> "未设置"
        item.kind is GlassesSettings.Choice -> (item.kind as GlassesSettings.Choice).options[v]?.let(::pretty) ?: "原始值 $v"
        item.kind == GlassesSettings.Bool -> if (v == 1L) "开启" else "关闭"
        else -> v.toString()
    }

    /** "1200s (override)" -> "20 分钟（解锁上限）", "15s" -> "15 秒", plus localized choice options. */
    fun pretty(label: String): String {
        val m = Regex("""^(\d+)s(.*)$""").find(label)
        if (m != null) {
            val sec = m.groupValues[1].toLong()
            val time = if (sec >= 60 && sec % 60 == 0L) "${sec / 60} 分钟" else "$sec 秒"
            val suffix = m.groupValues[2].trim()
            val note = when {
                suffix.isEmpty() -> ""
                suffix.equals("(override)", ignoreCase = true) -> "（解锁上限）"
                else -> " $suffix"
            }
            return time + note
        }
        return choiceLabels[label] ?: label
    }

    fun readOnly(item: GlassesSettings.Item) = "read-only" in item.label
}
