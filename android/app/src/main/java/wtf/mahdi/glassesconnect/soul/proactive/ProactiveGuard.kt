package wtf.mahdi.glassesconnect.soul.proactive

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import wtf.mahdi.glassesconnect.soul.SoulSettings
import java.util.Calendar
import java.util.TimeZone

/**
 * Classification of proactive voice events emitted by GlassSoul.
 */
enum class ProactiveKind {
    REMINDER,
    MORNING_GREETING,
    EVENING_GREETING,
    LOW_BATTERY,
    WEAR_GREETING,
    RAIN_ALERT,
    IDLE_CHITCHAT,
    PC_JOB_DONE,
}

/**
 * High-level runtime state of the proactive companion engine for the companion stage status pill & sheet.
 */
enum class ProactiveUiStatus {
    ACTIVE,
    PAUSED_BACKOFF,
    DND,
    WAITING_GLASSES,
    DISABLED,
}

/**
 * Status + human-readable badge label & explanation for the proactive companion status UI.
 */
data class ProactiveUiStatusInfo(
    val status: ProactiveUiStatus,
    val label: String,
    val hint: String,
)

/**
 * Snapshot of glasses and phone audio/call conditions evaluated by [ProactiveGuard].
 *
 * Wear mode convention (Xiaomi O95 `GlassesEvents.AlertStatus.wearMode`):
 * - `null`: glasses have not yet reported wear status (assume worn only after session readiness).
 * - `0L`: unworn / off-head (firmware reports 0 when taken off).
 * - non-zero (`!= 0L`): confirmed worn on head.
 */
data class ProactiveEnvironment(
    val glassesConnected: Boolean,
    val aiIdle: Boolean,
    val cameraIdle: Boolean,
    val recorderIdle: Boolean,
    val wearMode: Long?,
    val inPhoneCall: Boolean,
    val hasBluetoothAudioOutput: Boolean,
)

/**
 * Injectable Android audio-route inspection interface so [ProactiveGuard] stays 100% JVM-testable.
 */
interface AudioRouteInspector {
    fun isInPhoneCall(): Boolean
    fun hasBluetoothAudioOutput(): Boolean
}

/**
 * Minimal descriptor of a Bluetooth audio output device for pure-JVM route matching tests.
 */
data class BluetoothAudioDeviceDescriptor(
    val productName: String,
    val address: String = "",
)

/**
 * Pure-JVM Bluetooth output route matcher that prefers confirming the connected glasses device
 * when real MAC addresses are exposed by the OS, while gracefully handling Android masked addresses.
 */
internal fun selectGlassesBluetoothRoute(
    btOutputs: List<BluetoothAudioDeviceDescriptor>,
    expectedAddress: String = "",
    expectedName: String = "",
): BluetoothAudioDeviceDescriptor? {
    val address = expectedAddress.trim()
    val name = expectedName.trim()
    if (address.isNotEmpty() && address != MASKED_BT_ADDRESS) {
        btOutputs.firstOrNull { it.address.trim().equals(address, ignoreCase = true) }?.let { return it }
    }
    // A hidden MAC is not proof of identity. Only accept an unambiguous exact name
    // and never let a name override an explicit address mismatch.
    if (name.isEmpty()) return null
    return btOutputs.singleOrNull {
        (it.address.isBlank() || it.address.trim() == MASKED_BT_ADDRESS) &&
            it.productName.trim().equals(name, ignoreCase = true)
    }
}

private const val MASKED_BT_ADDRESS = "02:00:00:00:00:00"

/**
 * Real Android `AudioManager` implementation verifying normal non-call mode and active Bluetooth
 * A2DP / BLE Audio output (strictly rejecting phone loudspeaker / earpiece playback).
 */
class AndroidAudioRouteInspector(
    context: Context,
    private val expectedGlassesAddress: (() -> String)? = null,
    private val expectedGlassesName: (() -> String)? = null,
) : AudioRouteInspector {
    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    override fun isInPhoneCall(): Boolean {
        val am = audioManager ?: return true
        return am.mode != AudioManager.MODE_NORMAL
    }

    override fun hasBluetoothAudioOutput(): Boolean = glassesOutput() != null

    fun glassesOutput(): AudioDeviceInfo? {
        // MediaPlayer can verify its actual output starting on API 28.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val am = audioManager ?: return null
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val btOutputs = mutableListOf<Pair<BluetoothAudioDeviceDescriptor, AudioDeviceInfo>>()
        for (device in outputs) {
            val type = device.type
            val isBt = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                    type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                        type == AudioDeviceInfo.TYPE_BLE_BROADCAST
                    ))
            if (isBt) {
                val addr = runCatching { device.address.orEmpty() }.getOrDefault("")
                btOutputs.add(
                    BluetoothAudioDeviceDescriptor(
                        productName = device.productName?.toString().orEmpty(),
                        address = addr,
                    ) to device,
                )
            }
        }
        val selected = selectGlassesBluetoothRoute(
            btOutputs = btOutputs.map { it.first },
            expectedAddress = expectedGlassesAddress?.invoke().orEmpty(),
            expectedName = expectedGlassesName?.invoke().orEmpty(),
        ) ?: return null
        return btOutputs.first { it.first === selected }.second
    }
}

/**
 * Result of [ProactiveGuard.evaluate].
 * When [allowed] is `false` and [fallbackToNotification] is `true`, the caller should emit a
 * silent phone notification instead of playing audio.
 */
data class GuardDecision(
    val allowed: Boolean,
    val blockReason: String = "",
    val fallbackToNotification: Boolean = false,
)

/**
 * Strict 5-gate anti-embarrassment ("防社死") guard ensuring GlassSoul NEVER speaks out loud from the
 * phone speaker, during calls/recording, when glasses are taken off,
 * or during DND/cap limits.
 */
class ProactiveGuard(
    private val timeZone: TimeZone = TimeZone.getDefault(),
) {
    fun evaluate(
        kind: ProactiveKind,
        env: ProactiveEnvironment,
        settings: SoulSettings,
        todayProactiveCount: Int,
        nowMs: Long = System.currentTimeMillis(),
        allowReminderBypassDnd: Boolean = false,
        bypassScheduleLimits: Boolean = false,
    ): GuardDecision {
        // Explicit reminders and PC job-completion reports remain active even if general proactive chatter is off.
        if (!bypassScheduleLimits && !settings.proactiveEnabled &&
            kind != ProactiveKind.REMINDER && kind != ProactiveKind.PC_JOB_DONE
        ) {
            return GuardDecision(
                allowed = false,
                blockReason = REASON_PROACTIVE_DISABLED,
                fallbackToNotification = false,
            )
        }

        val allowNotificationFallback = (kind != ProactiveKind.IDLE_CHITCHAT)

        // Gate 1: Glasses SPP connected & AI assistant idle
        if (!env.glassesConnected) {
            return GuardDecision(
                allowed = false,
                blockReason = REASON_GLASSES_DISCONNECTED,
                fallbackToNotification = allowNotificationFallback,
            )
        }
        if (!env.aiIdle) {
            return GuardDecision(
                allowed = false,
                blockReason = REASON_AI_BUSY,
                fallbackToNotification = (kind == ProactiveKind.REMINDER || kind == ProactiveKind.PC_JOB_DONE),
            )
        }

        // Gate 2: Glasses camera & recorder must be idle
        if (!env.cameraIdle) {
            return GuardDecision(
                allowed = false,
                blockReason = REASON_CAMERA_BUSY,
                fallbackToNotification = allowNotificationFallback,
            )
        }
        if (!env.recorderIdle) {
            return GuardDecision(
                allowed = false,
                blockReason = REASON_RECORDER_BUSY,
                fallbackToNotification = allowNotificationFallback,
            )
        }

        if (settings.requireWearForProactive) {
            if (!isWorn(env.glassesConnected, env.wearMode)) {
                return GuardDecision(
                    allowed = false,
                    blockReason = REASON_NOT_WORN,
                    fallbackToNotification = allowNotificationFallback,
                )
            }
        }

        // Gate 4: Non-call audio mode & Bluetooth A2DP / BLE Audio output (NEVER phone speaker!)
        if (env.inPhoneCall) {
            return GuardDecision(
                allowed = false,
                blockReason = REASON_IN_PHONE_CALL,
                fallbackToNotification = allowNotificationFallback,
            )
        }
        if (!env.hasBluetoothAudioOutput) {
            return GuardDecision(
                allowed = false,
                blockReason = REASON_NO_BLUETOOTH_AUDIO,
                fallbackToNotification = allowNotificationFallback,
            )
        }

        // Gate 5: DND hours (wrap-around midnight safe) & daily proactive cap
        if (!bypassScheduleLimits) {
            val hour = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
                .get(Calendar.HOUR_OF_DAY)
            val inDnd = isInDndWindow(hour, settings.dndStartHour, settings.dndEndHour)
            if (inDnd && !(kind == ProactiveKind.REMINDER && allowReminderBypassDnd)) {
                return GuardDecision(
                    allowed = false,
                    blockReason = REASON_DND_WINDOW,
                    fallbackToNotification = (
                        kind == ProactiveKind.REMINDER ||
                            kind == ProactiveKind.PC_JOB_DONE ||
                            kind == ProactiveKind.LOW_BATTERY
                        ),
                )
            }

            val exemptFromCap = (kind == ProactiveKind.REMINDER || kind == ProactiveKind.PC_JOB_DONE)
            if (!exemptFromCap && todayProactiveCount >= settings.dailyProactiveCap) {
                return GuardDecision(
                    allowed = false,
                    blockReason = REASON_DAILY_CAP_REACHED,
                    fallbackToNotification = (kind == ProactiveKind.LOW_BATTERY || kind == ProactiveKind.RAIN_ALERT),
                )
            }
        }

        return GuardDecision(allowed = true)
    }

    /**
     * Resolves the real-time UI status pill & human-readable reason for the companion dashboard.
     */
    fun resolveUiStatus(
        settings: SoulSettings,
        env: ProactiveEnvironment,
        consecutiveIgnored: Int,
        snoozedToday: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): ProactiveUiStatusInfo {
        if (!settings.proactiveEnabled) {
            return ProactiveUiStatusInfo(
                status = ProactiveUiStatus.DISABLED,
                label = "主动已关",
                hint = "主动陪伴已关闭，仅定时提醒与电脑任务通知保持静默送达。",
            )
        }
        if (snoozedToday) {
            return ProactiveUiStatusInfo(
                status = ProactiveUiStatus.DND,
                label = "今日勿扰",
                hint = "你今天已开启主动陪伴静默，明天自动恢复（点此可立即恢复）。",
            )
        }
        val hour = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
            .get(Calendar.HOUR_OF_DAY)
        if (isInDndWindow(hour, settings.dndStartHour, settings.dndEndHour)) {
            return ProactiveUiStatusInfo(
                status = ProactiveUiStatus.DND,
                label = "勿扰时段",
                hint = "当前处于 %02d:00–%02d:00 勿扰时段，主动语音已静音。".format(
                    settings.dndStartHour,
                    settings.dndEndHour,
                ),
            )
        }
        if (consecutiveIgnored >= 2) {
            return ProactiveUiStatusInfo(
                status = ProactiveUiStatus.PAUSED_BACKOFF,
                label = "已退避静默",
                hint = "你连续两次没有接话，大肥鱼先安静一会儿不打扰，随时可一键恢复。",
            )
        }
        if (!env.glassesConnected) {
            return ProactiveUiStatusInfo(
                status = ProactiveUiStatus.WAITING_GLASSES,
                label = "等待眼镜",
                hint = "眼镜尚未连接，重要提醒会自动降级为静默手机通知，绝不走手机外放。",
            )
        }
        if (settings.requireWearForProactive && !isWorn(env.glassesConnected, env.wearMode)) {
            return ProactiveUiStatusInfo(
                status = ProactiveUiStatus.WAITING_GLASSES,
                label = "未佩戴眼镜",
                hint = "检测到眼镜未佩戴，主动语音暂停播报，戴上后自动恢复。",
            )
        }
        if (!env.hasBluetoothAudioOutput) {
            return ProactiveUiStatusInfo(
                status = ProactiveUiStatus.WAITING_GLASSES,
                label = "等待蓝牙音频",
                hint = "无法确认眼镜是音频输出设备，已暂停主动播报。请检查蓝牙媒体音频连接，或查看手机通知。",
            )
        }
        return ProactiveUiStatusInfo(
            status = ProactiveUiStatus.ACTIVE,
            label = "陪伴就绪",
            hint = "已识别眼镜的蓝牙音频设备，播报前会再次核对实际输出。",
        )
    }

    companion object {
        const val REASON_PROACTIVE_DISABLED = "proactive_disabled"
        const val REASON_GLASSES_DISCONNECTED = "glasses_disconnected"
        const val REASON_AI_BUSY = "ai_busy"
        const val REASON_CAMERA_BUSY = "camera_busy"
        const val REASON_RECORDER_BUSY = "recorder_busy"
        const val REASON_NOT_WORN = "glasses_not_worn"
        const val REASON_IN_PHONE_CALL = "in_phone_call"
        const val REASON_NO_BLUETOOTH_AUDIO = "no_bluetooth_audio_route"
        const val REASON_DND_WINDOW = "dnd_window"
        const val REASON_DAILY_CAP_REACHED = "daily_cap_reached"

        /**
         * Human-readable Chinese reason for a [GuardDecision.blockReason] code.
         */
        fun describeBlockReason(reason: String): String = when (reason) {
            REASON_PROACTIVE_DISABLED -> "主动陪伴总开关已关闭"
            REASON_GLASSES_DISCONNECTED -> "眼镜未连接"
            REASON_AI_BUSY -> "助手正在通话或播报中"
            REASON_CAMERA_BUSY -> "眼镜相机忙碌中"
            REASON_RECORDER_BUSY -> "眼镜录音中"
            REASON_NOT_WORN -> "检测到未佩戴眼镜"
            REASON_IN_PHONE_CALL -> "手机通话中"
            REASON_NO_BLUETOOTH_AUDIO -> "未检测到蓝牙音频输出（绝不走手机外放）"
            REASON_DND_WINDOW -> "当前处于勿扰时段"
            REASON_DAILY_CAP_REACHED -> "今日主动陪伴次数已达上限"
            else -> reason.ifBlank { "未知原因" }
        }

        /**
         * Check whether [hour] (`0..23`) falls inside `[dndStartHour, dndEndHour)`, handling
         * midnight wrap-around (e.g. `23..7` includes 23,0,1,2,3,4,5,6 and excludes 7).
         * Equal start and end hours disable DND.
         */
        fun isInDndWindow(hour: Int, dndStartHour: Int, dndEndHour: Int): Boolean {
            val h = ((hour % 24) + 24) % 24
            val start = dndStartHour.coerceIn(0, 23)
            val end = dndEndHour.coerceIn(0, 23)
            if (start == end) return false
            return if (start < end) {
                h in start until end
            } else {
                h >= start || h < end
            }
        }
    }
}

/** Raw null means no event in this session. An explicit removal always takes priority. */
fun isWorn(ready: Boolean, wearMode: Long?): Boolean = ready && wearMode != 0L
