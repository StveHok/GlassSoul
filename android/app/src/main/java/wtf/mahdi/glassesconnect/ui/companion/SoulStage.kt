package wtf.mahdi.glassesconnect.ui.companion

import android.animation.ValueAnimator
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import wtf.mahdi.glassesconnect.LocalToggleNight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.util.Calendar
import kotlin.math.sin
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.soul.emotion.AffectState
import wtf.mahdi.glassesconnect.soul.memory.PersonaRecord
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.theme.Xiao

enum class SoulStageMode { EXPANDED, COMPACT, MINIMAL }

@Composable
fun SceneArt(scene: Int, modifier: Modifier, portrait: Boolean = false) {
    if (scene == 1 && !portrait) {
        AnimatedWindow(modifier, night = true, running = false)
        return
    }
    val resource = when (scene) {
        0, 1 -> R.drawable.soul_scene_0
        in 2..5 -> R.drawable.soul_scene_1
        else -> R.drawable.soul_scene_2
    }
    val bitmap = ImageBitmap.imageResource(resource)
    val painter = remember(bitmap, scene, portrait) {
        val cell = bitmap.width / 2
        val tile = if (scene < 2) scene else (scene - 2) % 4
        val side = if (portrait) cell * 44 / 100 else cell - 4
        val x = tile % 2 * cell + if (portrait) cell * 30 / 100 else 2
        val y = tile / 2 * cell + if (portrait) cell * 10 / 100 else 2
        BitmapPainter(bitmap, IntOffset(x, y), IntSize(side, side))
    }
    Image(painter, null, modifier, contentScale = ContentScale.Crop)
}

@Composable
fun SoulPortrait(modifier: Modifier, night: Boolean = Xiao.colors.isDark) {
    SceneArt(if (night) 1 else 0, modifier.clip(CircleShape), portrait = true)
}

// The animation clock is observed by the draw phase only. No per-frame recomposition,
// bitmap decoding, history updates or background timer while the stage is off screen.
@Composable
private fun AnimatedWindow(
    modifier: Modifier, night: Boolean, running: Boolean,
    interactions: Int = 0, celebrating: Boolean = false,
    sleepy: Boolean = false, cheerful: Boolean = false,
) {
    val resources = LocalContext.current.resources
    val puppet by produceState<AndroidWindowPuppet?>(null, resources, night) {
        value = withContext(Dispatchers.Default) {
            val source = BitmapFactory.decodeResource(resources, R.drawable.soul_scene_0)
            val toy = if (night) BitmapFactory.decodeResource(resources, R.drawable.soul_blue_whale,
                BitmapFactory.Options().apply { inSampleSize = 2 }) else null
            AndroidWindowPuppet(source, toy, night)
        }
    }
    val elapsed = remember(night) { mutableLongStateOf(0L) }
    var touchedAt by remember(night) { mutableLongStateOf(-100_000_000_000L) }
    var lastTouch by remember { mutableIntStateOf(interactions) }
    LaunchedEffect(interactions, celebrating) {
        if (lastTouch != interactions || celebrating) touchedAt = elapsed.longValue
        lastTouch = interactions
    }
    LaunchedEffect(running, puppet) {
        if (!running || puppet == null) return@LaunchedEffect
        var previous = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val delta = now - previous
            if (delta >= 30_000_000L) {
                elapsed.longValue += delta.coerceAtMost(100_000_000L)
                previous = now
            }
        }
    }
    Canvas(modifier) {
        val time = elapsed.longValue
        puppet?.render(drawContext.canvas.nativeCanvas, size.width, size.height,
            time / 1e9, if (running) (time - touchedAt) / 1e9 else 100.0,
            sleepy, cheerful, celebrating)
    }
}

@Composable
private fun WindowLight(night: Boolean, celebrating: Boolean) {
    val drift = rememberInfiniteTransition(label = "窗外")
    val progress by drift.animateFloat(0f, 1f, infiniteRepeatable(tween(9000, easing = LinearEasing)), label = "海面")
    Canvas(Modifier.fillMaxSize()) {
        val t = progress
        repeat(if (celebrating) 30 else 14) { i ->
            val p = (t + i * .173f) % 1f
            val a = sin(p * Math.PI).toFloat()
            val x = (.035f + (i * .077f % .21f) + .023f * sin(6.28f * p)) * size.width
            val y = ((i * .253f + 1f - p * .24f) % .83f + .08f) * size.height
            val pos = Offset(if (i % 2 == 0) x else size.width - x, y)
            val r = (if (celebrating) 5f else 2.5f).dp.toPx() * a
            val light = (if (night || celebrating) Color(0xFFFFE69B) else Color.White).copy(alpha = .84f * a)
            drawCircle(light, r * .48f, pos)
            val d = if (night || celebrating) 1f else 2.5f
            drawLine(light, pos - Offset(r * d, 0f), pos + Offset(r * d, 0f), 1.dp.toPx())
            if (night || celebrating) drawLine(light, pos - Offset(0f, r), pos + Offset(0f, r), 1.dp.toPx())
        }
    }
}

@Composable
fun SoulStage(
    persona: PersonaRecord, affect: AffectState, riceBowls: Double,
    fishInteractionCount: Int, fishMoodToast: String, phase: String,
    wearLabel: String, glassesBattery: Int?, mode: SoulStageMode,
    onToggleExpand: () -> Unit, onPickPersona: () -> Unit, onOpenMoodDetail: () -> Unit,
    onOpenDevice: () -> Unit, onTouchFish: () -> Unit, onStopVoice: () -> Unit,
    onReset: () -> Unit, onSettings: () -> Unit, modifier: Modifier = Modifier,
    status: @Composable () -> Unit,
) {
    val c = Xiao.colors
    val active = phase != "Idle"
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val motion = lifecycle == Lifecycle.State.RESUMED && if (android.os.Build.VERSION.SDK_INT >= 26) {
        ValueAnimator.areAnimatorsEnabled()
    } else {
        android.provider.Settings.Global.getFloat(context.contentResolver, "animator_duration_scale", 1f) > 0f
    }
    var hour by remember { mutableIntStateOf(Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) }
    LaunchedEffect(lifecycle) {
        while (lifecycle == Lifecycle.State.RESUMED) {
            hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            delay(60_000)
        }
    }
    val night = c.isDark
    val base = if (night) 1 else 0
    var previousBowls by rememberSaveable { mutableIntStateOf(riceBowls.toInt()) }
    var celebrating by remember { mutableStateOf(false) }
    LaunchedEffect(riceBowls.toInt()) {
        celebrating = riceBowls.toInt() > previousBowls
        previousBowls = riceBowls.toInt()
        if (celebrating) { delay(3600); celebrating = false }
    }
    val scene = when {
        phase == "Listening" -> 6
        phase == "Thinking" -> 7
        phase == "Speaking" -> if (night) 9 else 0
        celebrating -> 3
        fishMoodToast.isNotBlank() -> if (fishInteractionCount % 4 == 0) 5 else 4
        night && affect.energy <= 35 -> 8
        affect.mood < -10 -> 5
        else -> base
    }
    val label = if (active) voicePhaseLabel(phase, persona.name) else shortMoodLabel(affect)
    if (mode != SoulStageMode.EXPANDED) {
        Row(modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (persona.moodEnabled) {
                IconBtn(R.drawable.ic_arrow_back, "回到窗边", onToggleExpand)
                SceneArt(scene, Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onPickPersona), true)
            }
            Column(Modifier.weight(1f).clickable(onClick = onPickPersona).padding(8.dp)) {
                Text(persona.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (active) label else wearLabel, color = c.muted, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
            if (active) IconBtn(R.drawable.ic_stop_fill, "停止", onStopVoice, tint = c.rec)
            else IconBtn(R.drawable.ic_refresh, "新对话", onReset)
            IconBtn(R.drawable.ic_tune, "设置", onSettings)
        }
        return
    }
    BoxWithConstraints(modifier.fillMaxWidth().statusBarsPadding()) {
        val artHeight = minOf(maxWidth - 22.dp, (maxHeight - 194.dp).coerceAtLeast(196.dp))
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    Surface(onClick = onOpenDevice, shape = CircleShape, color = c.surface) {
                        Row(Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Image(painterResource(R.drawable.glasses_hero), "眼镜", Modifier.size(48.dp, 32.dp))
                            Text("  " + wearLabel + (glassesBattery?.let { " · $it%" } ?: ""), style = MaterialTheme.typography.labelLarge, color = c.text)
                        }
                    }
                }
                TextButton(onClick = LocalToggleNight.current, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(48.dp)
                    .semantics { contentDescription = if (night) "切换日间" else "切换夜间" }) {
                    Text(if (night) "☀" else "☾", fontSize = 24.sp, color = c.accent)
                }
                IconBtn(R.drawable.ic_tune, "设置", onSettings)
            }
            Box(Modifier.padding(horizontal = 14.dp, vertical = 6.dp).widthIn(max = artHeight * 1.06f).fillMaxWidth().height(artHeight)
                .clip(RoundedCornerShape(32.dp)).clickable(onClickLabel = "摸摸" + persona.name, onClick = onTouchFish)) {
                AnimatedWindow(Modifier.fillMaxSize(), night, motion, fishInteractionCount,
                    celebrating, affect.energy <= 35, affect.mood >= 18)
                if (motion) WindowLight(night, celebrating)
                if (active) Surface(onClick = onStopVoice, modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp), shape = CircleShape, color = c.surface) {
                    Text("停止", Modifier.padding(14.dp), color = c.rec)
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(persona.name + "  ›", Modifier.weight(1f).clickable(onClick = onPickPersona).padding(vertical = 8.dp),
                    style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = onOpenMoodDetail) { Text(label, color = c.accent) }
            }
            val greeting = when {
                celebrating -> "又吃完了一碗！下一碗也交给我吧。"
                fishMoodToast.isNotBlank() -> fishMoodToast
                night -> "夜深啦，陪你听一会儿海浪吧。"
                hour < 11 -> "早呀，今天想带我去哪儿？"
                affect.mood >= 18 -> "刚才海上有艘小船，你看到了吗？"
                else -> "我在等你回来。顺便问问，今天吃什么呀？"
            }
            Row(Modifier.fillMaxWidth().clickable(onClick = onToggleExpand).padding(horizontal = 18.dp).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(greeting, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = c.text)
                Text("  对话  ›", color = c.accent, style = MaterialTheme.typography.labelLarge)
            }
            status()
        }
    }
}

fun shortMoodLabel(affect: AffectState): String = when {
    affect.energy <= 35 -> "有点困"
    affect.mood >= 40 -> "超开心"
    affect.mood >= 18 -> "心情明朗"
    affect.mood <= -20 -> "认真专注"
    affect.warmth >= 75 -> "暖洋洋"
    else -> "状态平稳"
}

private fun voicePhaseLabel(phase: String, personaName: String): String = when (phase) {
    "Listening" -> "正在聆听…"
    "Thinking" -> "${personaName}思考中…"
    "Speaking" -> "正在播报…"
    else -> phase
}
