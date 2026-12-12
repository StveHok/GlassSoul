package wtf.mahdi.glassesconnect.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
data class XiaoColors(
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val line: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val rec: Color,
    val recSoft: Color,
    val ok: Color,
    val warn: Color,
    val heroTop: Color,
    val heroBottom: Color,
    val nav: Color,
    val warmGold: Color,
    val warmGoldSoft: Color,
    val coralWarmth: Color,
    val coralWarmthSoft: Color,
    val whaleBody: Color,
    val whaleBelly: Color,
    val whaleFin: Color,
    val waterGlow: Color,
    val isDark: Boolean,
)

val DarkXiao = XiaoColors(
    bg = Color(0xFF101B35), surface = Color(0xFF1C2A49), surface2 = Color(0xFF293B61), line = Color(0xFF304469),
    text = Color(0xFFF2F6FF), muted = Color(0xFFABBBD6),
    accent = Color(0xFF92BDFF), onAccent = Color(0xFF0A254B), accentSoft = Color(0x2692BDFF),
    rec = Color(0xFFFF5B5B), recSoft = Color(0x29FF5B5B), ok = Color(0xFF5AD69A), warn = Color(0xFFF2B84B),
    heroTop = Color(0xFF263E69), heroBottom = Color(0xFF182644), nav = Color(0xFF14203A),
    warmGold = Color(0xFFF5C469), warmGoldSoft = Color(0x29F5C469),
    coralWarmth = Color(0xFFFF8F85), coralWarmthSoft = Color(0x29FF8F85),
    whaleBody = Color(0xFF53BED1), whaleBelly = Color(0xFFDDF6FA),
    whaleFin = Color(0xFF2E8DA1), waterGlow = Color(0x386CCBD9),
    isDark = true,
)

val LightXiao = XiaoColors(
    bg = Color(0xFFF4F8FF), surface = Color(0xFFFFFFFF), surface2 = Color(0xFFE9F1FF), line = Color(0xFFDCE6F6),
    text = Color(0xFF142C54), muted = Color(0xFF586E90),
    accent = Color(0xFF245FE3), onAccent = Color(0xFFFFFFFF), accentSoft = Color(0x19286BF4),
    rec = Color(0xFFDC3434), recSoft = Color(0x1ADC3434), ok = Color(0xFF1C9A60), warn = Color(0xFFB07418),
    heroTop = Color(0xFFFFFFFF), heroBottom = Color(0xFFD9EAFF), nav = Color(0xFFFFFFFF),
    warmGold = Color(0xFF94580A), warmGoldSoft = Color(0x1FD99726),
    coralWarmth = Color(0xFFD45B52), coralWarmthSoft = Color(0x1FE36B62),
    whaleBody = Color(0xFF288FA2), whaleBelly = Color(0xFFEEFAFC),
    whaleFin = Color(0xFF1A6575), waterGlow = Color(0x2E288FA2),
    isDark = false,
)

val LocalXiao = staticCompositionLocalOf { DarkXiao }
