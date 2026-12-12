package wtf.mahdi.glassesconnect.soul.memory

/**
 * Vision routing classification for spoken transcripts on AI glasses.
 */
enum class VisionIntent {
    NONE,
    INSPECT,
    VISUAL_MEMORY,
}

/**
 * Result of fast-path visual intent detection.
 */
data class VisionRouteDecision(
    val intent: VisionIntent,
    val needPhoto: Boolean = intent != VisionIntent.NONE,
    val matchedKeyword: String = "",
    val photoQuestion: String = "",
)

/**
 * Pure-Kotlin fast-path router distinguishing normal camera inspection (`INSPECT`) from
 * first-person visual-memory capture (`VISUAL_MEMORY`), ported from PC `vision_router.py`.
 */
object VisionIntentRouter {
    private val ZH_VISUAL_MEMORY_PATTERNS: List<Pair<String, Regex>> = listOf(
        "拍下来记住" to Regex("(?:拍下来|拍一下|拍张照?|拍个照|拍照).{0,8}(?:记住|记一下|记下来|帮我记|留档|存下来)"),
        "记住视觉位置" to Regex(
            "(?:记住|记一下|记下来|记着|帮我记).{0,16}" +
                "(?:放这|放在这|放这里|放在这里|放这儿|放在这儿|放那|放在那|在这|在这里|在这儿|" +
                "停这|停在这|停在这里|停这儿|白板|黑板|账单|小票|发票|收据|门牌|车位|停车位|" +
                "这个位置|这个地方|这个画面|这个东西|眼前|面前|桌上|桌子上|手里|手上|屏幕)",
        ),
        "放这记住" to Regex("(?:放这|放在这|放这里|放在这里|放这儿|放在这儿|停在这|停这里).{0,8}(?:记住|记一下|记下来|帮我记)"),
        "视觉记忆" to Regex("(?:视觉记忆|存到相册记忆|存进视觉相册|记下这个画面|记录一下眼前|记一下眼前|记住眼前)"),
    )

    private val EN_VISUAL_MEMORY_PATTERNS: List<Pair<String, Regex>> = listOf(
        "remember where i put" to Regex("\\bremember\\s+where\\s+i\\s+(?:put|left|placed|parked)\\b", RegexOption.IGNORE_CASE),
        "remember this visual" to Regex(
            "\\bremember\\s+this\\s+(?:spot|place|location|whiteboard|receipt|bill|note|label|parking|view|scene|desk)\\b",
            RegexOption.IGNORE_CASE,
        ),
        "take a photo to remember" to Regex(
            "\\b(?:take\\s+a\\s+(?:photo|picture)|snap\\s+(?:this|a\\s+photo))\\s+(?:and|to)\\s+remember\\b",
            RegexOption.IGNORE_CASE,
        ),
        "save to visual memory" to Regex(
            "\\bsave\\s+(?:this|a\\s+photo)\\s+to\\s+(?:visual\\s+)?memory\\b",
            RegexOption.IGNORE_CASE,
        ),
        "visual memory" to Regex("\\bvisual\\s+memory\\b", RegexOption.IGNORE_CASE),
    )

    private val RECALL_QUESTION_HINTS = listOf("放哪", "在哪", "在哪里", "哪儿", "哪里")
    private val EN_RECALL_QUESTION_RE =
        Regex("\\b(?:do|did|can|could|would)\\s+you\\s+remember\\b", RegexOption.IGNORE_CASE)

    private val ZH_INSPECT_KEYWORDS: List<String> = listOf(
        "看看", "看下", "看一下", "帮我看", "给我看",
        "拍一下", "拍张", "拍个照", "拍照",
        "这是什么", "那是什么", "这是啥", "那是啥",
        "手里", "手上", "桌上", "桌子上",
        "屏幕", "电脑上", "报错", "错误码",
        "读一下", "念一下", "眼前", "前面", "面前",
        "照片", "图片", "识别", "认一下",
        "翻译一下这个", "翻译这个",
        "上面写", "写着什么", "写的什么",
        "长什么样", "什么颜色", "什么牌子", "什么东西",
        "配料表", "说明书", "菜单", "路牌", "二维码",
    )

    private val EN_INSPECT_PATTERNS: List<Pair<String, Regex>> = listOf(
        "what am i looking at",
        "look at",
        "what is this",
        "what's this",
        "what is that",
        "what's that",
        "take a photo",
        "take a picture",
        "snap a photo",
        "read this",
        "read that",
        "on my screen",
        "on the screen",
        "in my hand",
        "in front of me",
        "identify this",
        "translate this",
        "describe what you see",
        "what does this say",
    ).map { phrase ->
        phrase to Regex("\\b${Regex.escape(phrase)}\\b", RegexOption.IGNORE_CASE)
    }

    /**
     * Detect whether [transcript] needs a glasses camera frame, and whether it is a normal
     * inspection ([VisionIntent.INSPECT]) or a persistent visual memory capture ([VisionIntent.VISUAL_MEMORY]).
     */
    fun detect(transcript: String?): VisionRouteDecision {
        val cleaned = transcript?.trim().orEmpty()
        if (cleaned.isEmpty()) {
            return VisionRouteDecision(intent = VisionIntent.NONE, needPhoto = false)
        }

        // Avoid misclassifying recall questions ("你记得我把钥匙放哪了吗？") as new visual captures.
        val isRecallQuestion = cleaned.contains('?') ||
            cleaned.contains('？') ||
            RECALL_QUESTION_HINTS.any { it in cleaned } ||
            EN_RECALL_QUESTION_RE.containsMatchIn(cleaned)

        if (!isRecallQuestion) {
            for ((label, regex) in ZH_VISUAL_MEMORY_PATTERNS) {
                if (regex.containsMatchIn(cleaned)) {
                    return VisionRouteDecision(
                        intent = VisionIntent.VISUAL_MEMORY,
                        needPhoto = true,
                        matchedKeyword = label,
                        photoQuestion = cleaned,
                    )
                }
            }
            for ((label, regex) in EN_VISUAL_MEMORY_PATTERNS) {
                if (regex.containsMatchIn(cleaned)) {
                    return VisionRouteDecision(
                        intent = VisionIntent.VISUAL_MEMORY,
                        needPhoto = true,
                        matchedKeyword = label,
                        photoQuestion = cleaned,
                    )
                }
            }
        }

        for (kw in ZH_INSPECT_KEYWORDS) {
            if (kw in cleaned) {
                return VisionRouteDecision(
                    intent = VisionIntent.INSPECT,
                    needPhoto = true,
                    matchedKeyword = kw,
                    photoQuestion = cleaned,
                )
            }
        }

        for ((phrase, regex) in EN_INSPECT_PATTERNS) {
            if (regex.containsMatchIn(cleaned)) {
                return VisionRouteDecision(
                    intent = VisionIntent.INSPECT,
                    needPhoto = true,
                    matchedKeyword = phrase,
                    photoQuestion = cleaned,
                )
            }
        }

        return VisionRouteDecision(intent = VisionIntent.NONE, needPhoto = false)
    }
}
