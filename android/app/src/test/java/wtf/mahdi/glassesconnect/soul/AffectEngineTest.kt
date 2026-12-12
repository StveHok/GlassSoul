package wtf.mahdi.glassesconnect.soul

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.emotion.AffectEngine
import wtf.mahdi.glassesconnect.soul.emotion.AffectState
import wtf.mahdi.glassesconnect.soul.emotion.InMemoryAffectStateStore
import java.lang.reflect.Proxy
import java.util.Calendar
import java.util.TimeZone

class AffectEngineTest {
    private val shanghaiTz: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    private fun localTimeMs(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int): Long {
        return Calendar.getInstance(shanghaiTz).apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun fakePrefs(backing: MutableMap<String, Any?> = linkedMapOf()): SharedPreferences {
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            val a = args ?: emptyArray()
            when (method.name) {
                "putString", "putBoolean", "putInt", "putLong", "putFloat", "putStringSet" -> {
                    val key = a[0] as String
                    val value = a[1]
                    if (value == null) backing.remove(key) else backing[key] = value
                    editor
                }
                "remove" -> {
                    backing.remove(a[0] as String)
                    editor
                }
                "clear" -> {
                    backing.clear()
                    editor
                }
                "commit" -> true
                "apply" -> null
                else -> editor
            }
        } as SharedPreferences.Editor

        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            val a = args ?: emptyArray()
            when (method.name) {
                "getString" -> (backing[a[0] as String] as? String) ?: a[1]
                "getBoolean" -> (backing[a[0] as String] as? Boolean) ?: a[1]
                "getInt" -> (backing[a[0] as String] as? Int) ?: a[1]
                "getLong" -> (backing[a[0] as String] as? Long) ?: a[1]
                "getFloat" -> (backing[a[0] as String] as? Float) ?: a[1]
                "contains" -> backing.containsKey(a[0] as String)
                "getAll" -> HashMap(backing)
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
    }

    @Test
    fun circadianCurveFollowsTimeOfDayAndRelaxesNaturally() {
        val engine = AffectEngine(InMemoryAffectStateStore(), timeZone = shanghaiTz)

        val nightBase = engine.circadianBaseline(2)
        val morningBase = engine.circadianBaseline(9)
        val eveningBase = engine.circadianBaseline(20)

        assertTrue("Morning energy (${morningBase.energy}) should exceed deep-night energy (${nightBase.energy})", morningBase.energy > nightBase.energy + 40)
        assertTrue("Morning mood (${morningBase.mood}) should exceed deep-night mood (${nightBase.mood})", morningBase.mood > nightBase.mood)
        assertTrue("Evening warmth (${eveningBase.warmth}) should be cozy", eveningBase.warmth >= 60)

        // Fresh state at 02:30 AM reflects sleepy late-night circadian baseline
        val nightMs = localTimeMs(2026, 12, 11, 2, 30)
        val nightState = engine.currentState(nightMs)
        assertEquals(nightBase.energy, nightState.energy)

        // Perturb strongly downward at 02:30 AM, then jump 8 hours forward to 10:30 AM -> relaxes upward toward morning baseline
        engine.onLowBattery(8, nowMs = nightMs)
        val crashed = engine.currentState(nightMs)
        assertTrue(crashed.energy <= 20)

        val morningMs = localTimeMs(2026, 12, 11, 10, 30)
        val recovered = engine.currentState(morningMs)
        assertTrue("Expected morning recovery > 70, got ${recovered.energy}", recovered.energy > 70)
    }

    @Test
    fun eventMicroDeltasAndBoundaryClamping() {
        val prefs = fakePrefs()
        val engine = AffectEngine(prefs, timeZone = shanghaiTz)
        val t0 = localTimeMs(2026, 12, 11, 14, 0)

        val start = engine.currentState(t0)

        // Normal user chat warms up relationship
        val afterChat = engine.onUserChat(t0 + 1_000)
        assertTrue(afterChat.warmth > start.warmth)
        assertTrue(afterChat.mood > start.mood)

        // Task success boosts mood & energy
        val afterWin = engine.onTaskOutcome(success = true, nowMs = t0 + 2_000)
        assertTrue(afterWin.mood > afterChat.mood)
        assertEquals(0, afterWin.consecutiveErrors)

        // Consecutive task errors drop mood & track consecutiveErrors
        val afterErr1 = engine.onTaskOutcome(success = false, nowMs = t0 + 3_000)
        val afterErr2 = engine.onTaskOutcome(success = false, nowMs = t0 + 4_000)
        assertTrue(afterErr2.mood < afterErr1.mood)
        assertEquals(2, afterErr2.consecutiveErrors)

        // Proactive ignored drops warmth & increments consecutiveIgnores; replied recovers
        val afterIgn = engine.onProactiveIgnored(t0 + 5_000)
        assertEquals(1, afterIgn.consecutiveIgnores)
        assertTrue(afterIgn.warmth < afterErr2.warmth)

        val afterReply = engine.onProactiveReplied(t0 + 6_000)
        assertEquals(0, afterReply.consecutiveIgnores)
        assertTrue(afterReply.warmth > afterIgn.warmth)

        // SharedPreferences persistence round-trip
        val reloadedEngine = AffectEngine(prefs, timeZone = shanghaiTz)
        val reloaded = reloadedEngine.currentState(t0 + 6_000)
        assertEquals(afterReply.energy, reloaded.energy)
        assertEquals(afterReply.mood, reloaded.mood)
        assertEquals(afterReply.warmth, reloaded.warmth)

        // Extreme clamping check (upper & lower bounds)
        var t = t0 + 10_000
        repeat(30) {
            t += 100
            engine.onUserChat(t, positiveSentiment = true)
            engine.onTaskOutcome(success = true, nowMs = t + 10)
        }
        val maxed = engine.currentState(t + 20)
        assertEquals(AffectState.MAX_ENERGY, maxed.energy)
        assertEquals(AffectState.MAX_MOOD, maxed.mood)
        assertEquals(AffectState.MAX_WARMTH, maxed.warmth)

        repeat(40) {
            t += 100
            engine.onTaskOutcome(success = false, nowMs = t)
            engine.onProactiveIgnored(t + 10)
        }
        val minned = engine.currentState(t + 20)
        assertEquals(AffectState.MIN_ENERGY, minned.energy)
        assertEquals(AffectState.MIN_MOOD, minned.mood)
        assertEquals(AffectState.MIN_WARMTH, minned.warmth)
    }

    @Test
    fun affectPromptLineAndBreezeBlueToneHintsMatchContext() {
        // 1. Late night -> sleepy gentle tone
        val nightEngine = AffectEngine(InMemoryAffectStateStore(), timeZone = shanghaiTz)
        val lateNightMs = localTimeMs(2026, 12, 11, 1, 30)
        val nightPrompt = nightEngine.affectPromptLine(lateNightMs)
        val nightTone = nightEngine.breezeBlueToneHint(lateNightMs)
        assertFalse("Prompt line must be a single line", nightPrompt.contains('\n'))
        assertTrue(nightPrompt.contains("精力"))
        assertTrue(nightPrompt.contains("心情"))
        assertTrue(nightTone.contains("困意") || nightTone.contains("轻柔"))

        // 2. Task win during daytime -> bright slightly proud tone
        val dayEngine = AffectEngine(InMemoryAffectStateStore(), timeZone = shanghaiTz)
        val afternoonMs = localTimeMs(2026, 12, 11, 15, 0)
        dayEngine.onTaskOutcome(success = true, nowMs = afternoonMs)
        val winTone = dayEngine.breezeBlueToneHint(afternoonMs + 60_000)
        assertTrue("Expected bright/proud tone on task win, got: $winTone", winTone.contains("轻快") && winTone.contains("小得意"))

        // 3. Low battery -> soft caring nudge tone
        val lowBatEngine = AffectEngine(InMemoryAffectStateStore(), timeZone = shanghaiTz)
        lowBatEngine.onLowBattery(12, nowMs = afternoonMs)
        val batTone = lowBatEngine.breezeBlueToneHint(afternoonMs + 60_000)
        val batPrompt = lowBatEngine.affectPromptLine(afternoonMs + 60_000)
        assertTrue("Expected caring/soft tone on low battery, got: $batTone", batTone.contains("软萌") || batTone.contains("关心"))
        assertTrue(batPrompt.contains("充电"))
        assertNotEquals(nightTone, winTone)
        assertNotEquals(winTone, batTone)

        // JSON serialization for diary mood snapshot
        val snapJson = dayEngine.currentState(afternoonMs + 60_000).toJson()
        val parsed = AffectState.fromJson(snapJson)
        assertEquals(dayEngine.currentState(afternoonMs + 60_000).mood, parsed.mood)

        // Provider-agnostic voiceToneHint matches legacy breezeBlueToneHint alias
        assertEquals(dayEngine.breezeBlueToneHint(afternoonMs + 60_000), dayEngine.voiceToneHint(afternoonMs + 60_000))

        // Fish-poke interaction gives a gentle micro-boost with rate-limit cooldown
        val fishEngine = AffectEngine(InMemoryAffectStateStore(), timeZone = shanghaiTz)
        val beforeFish = fishEngine.currentState(afternoonMs)
        val afterFish1 = fishEngine.onFishTouch(afternoonMs)
        assertTrue(afterFish1.mood >= beforeFish.mood)
        assertTrue(afterFish1.warmth >= beforeFish.warmth)
        // Immediate second poke within cooldown does not spam boost
        val afterFish2 = fishEngine.onFishTouch(afternoonMs + 1_000)
        assertEquals(afterFish1.mood, afterFish2.mood)
        assertEquals(afterFish1.warmth, afterFish2.warmth)
    }
}
