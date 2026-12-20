package com.zyyme.workdayalarmclock.camera

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import com.zyyme.workdayalarmclock.ClockActivity
import com.zyyme.workdayalarmclock.DeskActivity
import com.zyyme.workdayalarmclock.MeDeviceAdminReceiver
import com.zyyme.workdayalarmclock.MeService
import com.zyyme.workdayalarmclock.MeSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 用环境光传感器控制亮屏/熄屏。传感器可以一直开着，不像摄像头那样需要间歇采样
 */
internal class LightSensorScreenController(
    context: Context,
    private val log: (String) -> Unit,
    private val confirmScreenOffByCamera: ((Boolean) -> Unit) -> Boolean
) {
    companion object {
        private const val STABLE_MILLIS = 2_000L
        private const val STARTUP_GRACE_MILLIS = 3_000L
        private const val ACTION_WAKE = 1
        private const val ACTION_CLOSE = 2

        fun hasLightSensor(context: Context): Boolean {
            val manager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            return manager?.getDefaultSensor(Sensor.TYPE_LIGHT) != null
        }

        /** 留空或不是数字时返回null，表示这一侧不启用 */
        fun parseLux(value: String): Int? = value.trim().toIntOrNull()?.takeIf { it >= 0 }

        fun wakeLux(context: Context): Int? =
            parseLux(MeSettings.getString(context, MeSettings.KEY_LIGHT_SENSOR_WAKE_LUX, ""))

        fun closeLux(context: Context): Int? =
            parseLux(MeSettings.getString(context, MeSettings.KEY_LIGHT_SENSOR_CLOSE_LUX, ""))
    }

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

    /**
     * 输出当前生效的规则
     */
    fun logRule(wake: Int?, close: Int?) {
        val rules = mutableListOf<String>()
        close?.let { rules.add("${it}lux时熄屏") }
        wake?.let { rules.add("${it}lux时亮屏") }
        log("已启用环境光传感器，${rules.joinToString("，")}")
    }

    /** 最近一次环境光读数，没有读到过为null */
    @Volatile
    var latestLux: Float? = null
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var registered = false
    private var enabledAt = 0L
    private var pendingAction: Int = 0
    private var pendingSince = 0L
    private var lastActionAt = 0L
    private var closeBlockedLogged = false
    private var confirmingClose = false
    private var confirmToken = 0
    // 设置弹窗打开期间只读数用于显示，不执行亮屏熄屏
    @Volatile
    private var readOnly = false

    private val evaluateRunnable = Runnable { evaluate() }
    private val confirmRunnable = Runnable { confirmPendingAction() }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_LIGHT) return
            latestLux = event.values[0]
            if (readOnly) return
            // 传感器事件和设置变更可能不在同一线程，统一到主线程改状态
            handler.removeCallbacks(evaluateRunnable)
            handler.post(evaluateRunnable)
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    /**
     * 设置弹窗打开：只为了在标题显示读数而开监听，不输出规则，也不执行亮屏熄屏
     */
    fun beginPreview() {
        if (lightSensor == null) return
        readOnly = true
        cancelCameraConfirm()
        clearPending()
        if (!registered) register()
    }

    /** 设置弹窗关闭：恢复按设置决定是否开监听 */
    fun endPreview() {
        readOnly = false
        syncSettings(announce = false)
    }

    /** 按当前设置启用或停用传感器监听，启用时输出当前生效的规则 */
    fun syncSettings() = syncSettings(announce = true)

    /** 当前环境光亮度是否满足亮屏条件（只配了熄屏lux时不算） */
    fun isWakeConditionMet(): Boolean {
        val wake = wakeLux(appContext) ?: return false
        val lux = latestLux ?: return false
        return lux >= wake
    }

    private fun syncSettings(announce: Boolean) {
        cancelCameraConfirm()
        val wake = wakeLux(appContext)
        val close = closeLux(appContext)
        if (lightSensor == null || (wake == null && close == null)) {
            unregister()
            return
        }
        if (announce) logRule(wake, close)
        if (!registered) register()
    }

    private fun register() {
        registered = sensorManager?.registerListener(
            listener, lightSensor, SensorManager.SENSOR_DELAY_NORMAL
        ) == true
        if (registered) {
            enabledAt = SystemClock.elapsedRealtime()
            clearPending()
        } else {
            log("环境光传感器开启失败")
        }
    }

    private fun unregister() {
        if (!registered) return
        sensorManager?.unregisterListener(listener)
        registered = false
        cancelCameraConfirm()
        clearPending()
    }

    private fun cancelCameraConfirm() {
        confirmToken++
        confirmingClose = false
    }

    private fun clearPending() {
        handler.removeCallbacks(evaluateRunnable)
        handler.removeCallbacks(confirmRunnable)
        pendingAction = 0
        pendingSince = 0L
    }

    private fun resolveAction(lux: Float, wake: Int?, close: Int?, screenOn: Boolean): Int = when {
        wake != null && !screenOn && lux >= wake -> ACTION_WAKE
        close != null && screenOn && lux <= close -> ACTION_CLOSE
        else -> 0
    }

    private fun evaluate() {
        if (readOnly) return
        val lux = latestLux ?: return
        val now = SystemClock.elapsedRealtime()
        val wake = wakeLux(appContext)
        val close = closeLux(appContext)
        val screenOn = isScreenOn()
        val action = resolveAction(lux, wake, close, screenOn)
        if (action == 0) {
            closeBlockedLogged = false
            clearPending()
            return
        }
        if (action == ACTION_CLOSE && confirmingClose) {
            pendingAction = 0
            pendingSince = 0L
            handler.removeCallbacks(confirmRunnable)
            return
        }
        if (action == ACTION_CLOSE && !canCloseScreen()) {
            if (!closeBlockedLogged) {
                closeBlockedLogged = true
                timedLog("环境光传感器：环境亮度 ${lux.toInt()} lux 低于熄屏阈值 $close，但当前设置了保持亮屏，不熄屏")
            }
            clearPending()
            return
        }
        if (action != ACTION_CLOSE) closeBlockedLogged = false
        if (pendingAction != action) {
            pendingAction = action
            pendingSince = now
        }
        scheduleConfirm(now)
    }

    /**
     * 稳定期用定时确认，不能等下一个传感器事件：环境光是 on-change 传感器，
     * 读数不变时不会再上报事件
     */
    private fun scheduleConfirm(now: Long) {
        val dueAt = maxOf(
            pendingSince + STABLE_MILLIS,
            enabledAt + STARTUP_GRACE_MILLIS,
            lastActionAt + STABLE_MILLIS
        )
        val delay = dueAt - now
        handler.removeCallbacks(confirmRunnable)
        if (delay <= 0) handler.post(confirmRunnable)
        else handler.postDelayed(confirmRunnable, delay)
    }

    private fun confirmPendingAction() {
        if (readOnly || pendingAction == 0) {
            clearPending()
            return
        }
        val lux = latestLux
        if (lux == null) {
            clearPending()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val wake = wakeLux(appContext)
        val close = closeLux(appContext)
        val screenOn = isScreenOn()
        val action = resolveAction(lux, wake, close, screenOn)
        if (action == ACTION_CLOSE && confirmingClose) {
            clearPending()
            return
        }
        if (action != pendingAction) {
            clearPending()
            if (action != 0) evaluate()
            return
        }
        if (action == ACTION_CLOSE && !canCloseScreen()) {
            if (!closeBlockedLogged) {
                closeBlockedLogged = true
                timedLog("环境光传感器：环境亮度 ${lux.toInt()} lux 低于熄屏阈值 $close，但当前设置了保持亮屏，不熄屏")
            }
            clearPending()
            return
        }
        if (action != ACTION_CLOSE) closeBlockedLogged = false
        val dueAt = maxOf(
            pendingSince + STABLE_MILLIS,
            enabledAt + STARTUP_GRACE_MILLIS,
            lastActionAt + STABLE_MILLIS
        )
        if (now < dueAt) {
            handler.removeCallbacks(confirmRunnable)
            handler.postDelayed(confirmRunnable, dueAt - now)
            return
        }
        lastActionAt = now
        pendingAction = 0
        pendingSince = 0L
        when (action) {
            ACTION_WAKE -> {
                timedLog("环境光传感器：亮屏原因=环境亮度 ${lux.toInt()} lux 达到亮屏阈值 $wake")
                MeService.Companion.me?.wakeScreenForAmbient()
            }
            ACTION_CLOSE -> {
                if (close == null) return
                if (startCameraConfirmIfNeeded(lux, close)) return
                timedLog("环境光传感器：熄屏原因=环境亮度 ${lux.toInt()} lux 低于熄屏阈值 $close")
                closeScreen()
            }
        }
    }

    /**
     * 环境光满足熄屏条件时，如摄像头自动亮度已开启且检查间隔>0，先让摄像头确认一次。
     * 返回true表示等待摄像头回调，不直接熄屏；返回false表示按环境光原逻辑直接熄屏。
     */
    private fun startCameraConfirmIfNeeded(lux: Float, close: Int): Boolean {
        if (confirmingClose) return true
        val token = ++confirmToken
        confirmingClose = true
        val started = confirmScreenOffByCamera { confirmed ->
            handler.post { onCameraCloseConfirmResult(token, confirmed) }
        }
        if (!started) {
            if (token == confirmToken) confirmingClose = false
            return false
        }
        timedLog("环境光传感器：环境亮度 ${lux.toInt()} lux 低于熄屏阈值 $close，等待摄像头确认")
        return true
    }

    private fun onCameraCloseConfirmResult(token: Int, confirmed: Boolean) {
        if (token != confirmToken || !confirmingClose || readOnly) return
        confirmingClose = false
        val lux = latestLux
        val close = closeLux(appContext)
        val now = SystemClock.elapsedRealtime()
        if (!isScreenOn() || lux == null || close == null || lux > close) {
            clearPending()
            return
        }
        if (!canCloseScreen()) {
            if (!closeBlockedLogged) {
                closeBlockedLogged = true
                timedLog("环境光传感器：环境亮度 ${lux.toInt()} lux 低于熄屏阈值 $close，但当前设置了保持亮屏，不熄屏")
            }
            clearPending()
            return
        }
        lastActionAt = now
        pendingAction = 0
        pendingSince = 0L
        if (confirmed) {
            timedLog("环境光传感器：熄屏原因=环境亮度 ${lux.toInt()} lux 低于熄屏阈值 $close，摄像头确认符合关屏条件")
            closeScreen()
        } else {
            timedLog("环境光传感器：环境亮度 ${lux.toInt()} lux 低于熄屏阈值 $close，摄像头确认不符合关屏条件，不熄屏")
        }
    }

    private fun canCloseScreen(): Boolean {
        val keepScreenOn = ClockActivity.Companion.me?.isKeepScreenOn == true ||
            DeskActivity.Companion.me?.isKeepScreenOn == true
        return !keepScreenOn || MeSettings.isEnabled(
            appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN_KEEP_SCREEN_ON
        )
    }

    /** 和摄像头自动亮度的熄屏方式一致 */
    private fun closeScreen() {
        val manager = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(appContext, MeDeviceAdminReceiver::class.java)
        if (!manager.isAdminActive(admin)) {
            log("环境光传感器无法熄屏：设备管理员未激活")
            return
        }
        try {
            ClockActivity.Companion.me?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            DeskActivity.Companion.me?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            manager.lockNow()
        } catch (e: Exception) {
            log("环境光传感器熄屏失败：${e.message}")
        }
    }

    private fun timedLog(message: String) {
        val timestamp = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault()).format(Date())
        log("$timestamp $message")
    }

    @Suppress("DEPRECATION")
    private fun isScreenOn(): Boolean {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) powerManager.isInteractive else powerManager.isScreenOn
    }

    fun shutdown() {
        unregister()
    }
}
