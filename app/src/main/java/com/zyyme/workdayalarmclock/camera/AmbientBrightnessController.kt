package com.zyyme.workdayalarmclock.camera

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Window
import android.view.WindowManager
import com.zyyme.workdayalarmclock.ClockActivity
import com.zyyme.workdayalarmclock.DeskActivity
import com.zyyme.workdayalarmclock.MainActivity
import com.zyyme.workdayalarmclock.MeDeviceAdminReceiver
import com.zyyme.workdayalarmclock.MeService
import com.zyyme.workdayalarmclock.MeSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 实现使用摄像头（默认优先前置）估算亮度，控制屏幕亮度
 */
internal class AmbientBrightnessController(
    context: Context,
    private val log: (String) -> Unit
) {
    companion object {
        private val DEFAULT_BRIGHTNESS = intArrayOf(0, 8, 32, 96, 255)
        private const val CONFIRM_WINDOW_MILLIS = 3_000L
        @Volatile private var latestLevel = 4
        @Volatile private var systemWriteFailed = false

        private fun canWriteSystemBrightness(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(context)

        fun applyLatestTo(window: Window) {
            val context = window.context
            val useSystemBrightness = canWriteSystemBrightness(context) && !systemWriteFailed
            if (!MeSettings.isEnabled(context, MeSettings.KEY_CAMERA_AUTO_BRIGHTNESS) || useSystemBrightness) {
                val attributes = window.attributes
                attributes.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = attributes
                return
            }
            val level = latestLevel.coerceIn(0, 4)
            val value = if (level == 0) 0 else MeSettings.getInt(
                context,
                brightnessKey(level),
                DEFAULT_BRIGHTNESS[level]
            ).coerceIn(0, 255)
            val attributes = window.attributes
            attributes.screenBrightness = value / 255f
            window.attributes = attributes
        }

        private fun brightnessKey(level: Int): String = when (level) {
            1 -> MeSettings.KEY_CAMERA_BRIGHTNESS_1
            2 -> MeSettings.KEY_CAMERA_BRIGHTNESS_2
            3 -> MeSettings.KEY_CAMERA_BRIGHTNESS_3
            4 -> MeSettings.KEY_CAMERA_BRIGHTNESS_4
            else -> MeSettings.KEY_CAMERA_BRIGHTNESS_0
        }
    }

    private val appContext = context.applicationContext
    private val levelValue = AtomicInteger(4)
    private val controlThread = HandlerThread("ambient-brightness-control").apply { start() }
    private val controlHandler = Handler(controlThread.looper)
    private val sampler = AmbientCameraSampler(
        ::updateLuma,
        ::updateFace,
        { faceDetectionEnabled() },
        { intervalMillis() == 0L },
        log
    )
    @Volatile private var enabled = false
    @Volatile private var ipCameraActive = false
    @Volatile private var previewActive = false
    @Volatile private var previewFaceWakeOverride: Boolean? = null
    private var pendingLevel = -1
    private var pendingCount = 0
    private var ignoreUntil = 0L
    private var lastLumaAt = 0L
    private var lastAppliedLevel = -1
    private var faceMissingSince = 0L
    @Volatile private var hasFace = false
    @Volatile private var faceWasSeen = false
    @Volatile private var faceDetectionActive = false
    private var brightnessWakeArmed = true
    private var lastFaceWakeAt = 0L
    @Volatile private var confirmingScreenOff = false
    private var confirmCallback: ((Boolean) -> Unit)? = null
    private var confirmPendingLevel = -1
    private var confirmPendingCount = 0
    private var confirmSampledLevel = -1
    private var confirmSawFace = false

    private val finishScreenOffConfirm = Runnable { finishConfirmation() }

    private val faceMissingTimeout = object : Runnable {
        override fun run() {
            if (!faceDetectionEnabled() || hasFace || !faceWasSeen || faceMissingSince == 0L) return

            brightnessWakeArmed = false
            faceWasSeen = false
            timedLog("摄像头自动亮度：熄屏原因=检测到人脸后持续无人脸10秒")
            Handler(appContext.mainLooper).post { closeScreen() }
        }
    }

    val level: Int
        get() = levelValue.get()

    /**
     * 环境光传感器触发熄屏时调用：若摄像头自动亮度已开启、检查间隔>0 且配置了至少一种摄像头关屏条件，
     * 则临时启动一次约3秒的摄像头采样，确认当前是否满足摄像头自动亮度的关屏条件。
     * 返回 false 表示不需要摄像头确认，调用方按环境光原逻辑直接熄屏；
     * 返回 true 表示已开始确认，onResult 会在主线程回调：true=可以熄屏（摄像头不可用/启动失败也回退为直接熄屏），
     * false=摄像头确认当前不满足关屏条件（如拍到人脸或亮度未到关屏档位）。
     */
    fun confirmScreenOffByCamera(onResult: (Boolean) -> Unit): Boolean {
        if (!needsCameraCloseConfirm()) return false
        controlHandler.post {
            if (!enabled || intervalMillis() <= 0L || previewActive) {
                deliverConfirmResult(onResult, true)
                return@post
            }
            if (ipCameraActive) {
                // 摄像头被 IP 摄像头占用，无法确认，按环境光原逻辑直接熄屏
                deliverConfirmResult(onResult, true)
                return@post
            }
            if (confirmingScreenOff) finishConfirmation(forceResult = true, reschedulePeriodic = false)
            controlHandler.removeCallbacks(periodicSample)
            controlHandler.removeCallbacks(stopPeriodicSample)
            controlHandler.removeCallbacks(faceMissingTimeout)
            controlHandler.removeCallbacks(finishScreenOffConfirm)
            sampler.stop()
            beginCameraWarmup()
            synchronized(this) {
                confirmingScreenOff = true
                confirmCallback = onResult
                confirmPendingLevel = -1
                confirmPendingCount = 0
                confirmSampledLevel = -1
                confirmSawFace = false
            }
            if (!sampler.start()) {
                finishConfirmation(forceResult = true)
                return@post
            }
            controlHandler.postDelayed(finishScreenOffConfirm, CONFIRM_WINDOW_MILLIS)
        }
        return true
    }

    private fun needsCameraCloseConfirm(): Boolean {
        if (!enabled || intervalMillis() <= 0L) return false
        return MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_FACE_WAKE) ||
            MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN) ||
            MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN_LEVEL_1)
    }

    private fun deliverConfirmResult(callback: (Boolean) -> Unit, result: Boolean) {
        Handler(appContext.mainLooper).post { callback.invoke(result) }
    }

    private fun finishConfirmation(forceResult: Boolean? = null, reschedulePeriodic: Boolean = true) {
        var callback: ((Boolean) -> Unit)?
        var result = forceResult
        synchronized(this) {
            if (!confirmingScreenOff) return
            confirmingScreenOff = false
            callback = confirmCallback
            confirmCallback = null
            if (result == null) {
                val faceEnabled = faceDetectionEnabled()
                val brightnessClose = confirmSampledLevel >= 0 &&
                    isBrightnessForcingScreenOff(confirmSampledLevel)
                result = when {
                    // 拍到人脸时优先保持亮屏
                    faceEnabled && confirmSawFace -> false
                    // 开了人脸检测且没拍到人脸：符合摄像头无人脸熄屏条件
                    faceEnabled -> true
                    else -> brightnessClose
                }
            }
        }
        controlHandler.removeCallbacks(finishScreenOffConfirm)
        sampler.stop()
        if (reschedulePeriodic && enabled && !previewActive && !ipCameraActive && intervalMillis() > 0L) {
            controlHandler.removeCallbacks(periodicSample)
            controlHandler.postDelayed(periodicSample, intervalMillis())
        }
        callback?.let { deliverConfirmResult(it, result == true) }
    }

    private fun cancelScreenOffConfirm(result: Boolean) {
        var callback: ((Boolean) -> Unit)?
        synchronized(this) {
            if (!confirmingScreenOff) return
            confirmingScreenOff = false
            callback = confirmCallback
            confirmCallback = null
        }
        controlHandler.removeCallbacks(finishScreenOffConfirm)
        val pendingCallback = callback
        if (pendingCallback != null) deliverConfirmResult(pendingCallback, result)
    }

    private val periodicSample: Runnable = object : Runnable {
        override fun run() {
            if (!enabled || ipCameraActive || intervalMillis() <= 0L) return
            beginCameraWarmup()
            hasFace = false
            faceDetectionActive = false
            faceMissingSince = 0L
            controlHandler.removeCallbacks(faceMissingTimeout)
            sampler.start()
            controlHandler.removeCallbacks(stopPeriodicSample)
            val cameraWindow = if (faceDetectionEnabled()) 10_000L else 3_000L
            controlHandler.postDelayed(stopPeriodicSample, cameraWindow)
        }
    }

    private val stopPeriodicSample: Runnable = Runnable {
        val shouldCloseScreen = faceDetectionEnabled() && faceWasSeen && !hasFace
        controlHandler.removeCallbacks(faceMissingTimeout)
        sampler.stop()
        if (shouldCloseScreen) {
            faceWasSeen = false
            timedLog("摄像头自动亮度：熄屏原因=检测到人脸后变为无人脸")
            Handler(appContext.mainLooper).post { closeScreen() }
        }
        if (enabled && !ipCameraActive) {
            val interval = intervalMillis()
            if (interval > 0L) controlHandler.postDelayed(periodicSample, interval)
        }
    }

    fun syncSettings() {
        cancelScreenOffConfirm(false)
        enabled = MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_AUTO_BRIGHTNESS)
        if (!faceDetectionEnabled()) {
            controlHandler.removeCallbacks(faceMissingTimeout)
            hasFace = false
            faceWasSeen = false
            faceMissingSince = 0L
            faceDetectionActive = false
            brightnessWakeArmed = true
        }
        controlHandler.removeCallbacks(periodicSample)
        controlHandler.removeCallbacks(stopPeriodicSample)
        sampler.stop()
        if (!enabled && !previewActive) {
            if (levelValue.getAndSet(4) != 4) latestLevel = 4
            Handler(appContext.mainLooper).post { applyToVisibleWindows() }
            return
        }
        if (previewActive || ipCameraActive) return
        controlHandler.post {
            if (enabled && !ipCameraActive) {
                if (intervalMillis() == 0L) {
                    beginCameraWarmup()
                    sampler.start()
                } else {
                    controlHandler.post(periodicSample)
                }
            }
        }
    }

    fun onIpCameraStarting() {
        // 摄像头马上被 IP 摄像头占用，进行中的熄屏确认无法继续，按环境光原逻辑直接熄屏
        cancelScreenOffConfirm(true)
        ipCameraActive = true
        controlHandler.removeCallbacks(periodicSample)
        controlHandler.removeCallbacks(stopPeriodicSample)
        sampler.stop()
        beginCameraWarmup()
    }

    fun onIpCameraStopped() {
        ipCameraActive = false
        if (!enabled && !previewActive) return
        if (previewActive || intervalMillis() == 0L) {
            beginCameraWarmup()
            sampler.start()
        } else {
            controlHandler.postDelayed(periodicSample, intervalMillis())
        }
    }

    @Synchronized
    fun updateLuma(luma: Int) {
        if (!enabled && !previewActive) return
        val now = SystemClock.elapsedRealtime()
        if (now < ignoreUntil || now - lastLumaAt < 500L) return
        lastLumaAt = now
        val candidate = when {
            luma < 20 -> 0
            luma < 55 -> 1
            luma < 110 -> 2
            luma < 190 -> 3
            else -> 4
        }
        if (confirmingScreenOff) {
            if (candidate == confirmPendingLevel) confirmPendingCount++ else {
                confirmPendingLevel = candidate
                confirmPendingCount = 1
            }
            if (confirmPendingCount >= 3) {
                confirmPendingLevel = -1
                confirmPendingCount = 0
                confirmSampledLevel = candidate
            }
            return
        }
        if (candidate == level) {
            pendingLevel = -1
            pendingCount = 0
            return
        }
        if (pendingLevel == candidate) pendingCount++ else {
            pendingLevel = candidate
            pendingCount = 1
        }
        if (pendingCount >= 3) {
            pendingLevel = -1
            pendingCount = 0
            if (levelValue.getAndSet(candidate) != candidate) {
                latestLevel = candidate
                if (!previewActive) {
                    Handler(appContext.mainLooper).post { applyLevel(candidate) }
                }
            }
        }
    }

    fun shutdown() {
        cancelScreenOffConfirm(false)
        enabled = false
        previewActive = false
        controlHandler.removeCallbacksAndMessages(null)
        sampler.stop()
        controlThread.quit()
    }

    @Synchronized
    fun beginCameraWarmup() {
        pendingLevel = -1
        pendingCount = 0
        lastLumaAt = 0L
        ignoreUntil = SystemClock.elapsedRealtime() + 1_200L
    }

    @Synchronized
    fun updateFace(detected: Boolean) {
        if (!faceDetectionEnabled()) return
        if (confirmingScreenOff) {
            if (detected) confirmSawFace = true
            return
        }
        faceDetectionActive = true

        val now = SystemClock.elapsedRealtime()
        if (detected) {
            hasFace = true
            faceWasSeen = true
            faceMissingSince = 0L
            controlHandler.removeCallbacks(faceMissingTimeout)

            // 间隔采样时，检测到人脸即可结束本轮采样；无人脸则由 10 秒超时结束。
            if (!previewActive && intervalMillis() > 0L) {
                controlHandler.removeCallbacks(stopPeriodicSample)
                controlHandler.post(stopPeriodicSample)
            }

            val screenOn = isScreenOn()
            if (!screenOn && now - lastFaceWakeAt >= 2_000L) {
                lastFaceWakeAt = now
                timedLog("摄像头自动亮度：亮屏原因=检测到人脸")
                MeService.Companion.me?.wakeScreenForAmbient()
            }
            return
        }

        hasFace = false
        if (faceWasSeen && faceMissingSince == 0L) {
            faceMissingSince = now
            controlHandler.removeCallbacks(faceMissingTimeout)
            controlHandler.postDelayed(faceMissingTimeout, 10_000L)
        }
    }

    fun beginLivePreview() {
        cancelScreenOffConfirm(false)
        previewActive = true
        previewFaceWakeOverride = MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_FACE_WAKE)
        lastAppliedLevel = -1
        faceWasSeen = false
        sampler.resetFaceDetectionStartLog()
        controlHandler.removeCallbacks(periodicSample)
        controlHandler.removeCallbacks(stopPeriodicSample)
        sampler.stop()
        if (!ipCameraActive) {
            beginCameraWarmup()
            sampler.start()
        }
    }

    fun setPreviewFaceWakeEnabled(enabled: Boolean) {
        if (!previewActive || previewFaceWakeOverride == enabled) return
        previewFaceWakeOverride = enabled
        hasFace = false
        faceWasSeen = false
        faceDetectionActive = false
        faceMissingSince = 0L
        controlHandler.removeCallbacks(faceMissingTimeout)
        if (!ipCameraActive) {
            sampler.setFaceDetectionEnabled(enabled)
        }
    }

    fun endLivePreview() {
        if (!previewActive) return
        previewActive = false
        previewFaceWakeOverride = null
        sampler.stop()
        if (!enabled) {
            if (levelValue.getAndSet(4) != 4) latestLevel = 4
            Handler(appContext.mainLooper).post { applyToVisibleWindows() }
            return
        }
        if (ipCameraActive) return
        Handler(appContext.mainLooper).post { applyLevel(level) }
        if (intervalMillis() == 0L) {
            beginCameraWarmup()
            sampler.start()
        } else {
            controlHandler.postDelayed(periodicSample, intervalMillis())
        }
    }

    fun brightnessValueForLevel(level: Int = this.level): Int {
        val safeLevel = level.coerceIn(0, 4)
        return if (safeLevel == 0) 0 else MeSettings.getInt(
            appContext,
            brightnessKey(safeLevel),
            DEFAULT_BRIGHTNESS[safeLevel]
        ).coerceIn(0, 255)
    }

    fun currentSystemBrightness(): Int {
        return try {
            Settings.System.getInt(
                appContext.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS
            ).coerceIn(0, 255)
        } catch (_: Exception) {
            0
        }
    }

    private fun intervalMillis(): Long {
        val text = appContext.getSharedPreferences("me_settings", Context.MODE_PRIVATE)
            .getString(MeSettings.KEY_CAMERA_BRIGHTNESS_INTERVAL, "0")
            .orEmpty()
        val minutes = text.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
        return (minutes * 60_000.0).toLong()
    }

    private fun applyLevel(newLevel: Int) {
        if (lastAppliedLevel == newLevel) return
        lastAppliedLevel = newLevel
        val brightness = if (newLevel == 0) 0 else MeSettings.getInt(
            appContext,
            brightnessKey(newLevel),
            DEFAULT_BRIGHTNESS[newLevel]
        ).coerceIn(0, 255)
        var systemWritten = false
        if (canWriteSystemBrightness(appContext)) {
            try {
                val modeOk = Settings.System.putInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                val brightnessOk = Settings.System.putInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS, brightness)
                systemWritten = modeOk && brightnessOk
                if (!systemWritten) log("设置系统亮度失败：系统拒绝写入，使用应用内亮度")
            } catch (e: Exception) {
                log("设置系统亮度失败：${e.message}，使用应用内亮度")
            }
        } else {
            log("设置系统亮度失败：未授予修改系统设置权限，使用应用内亮度")
        }
        systemWriteFailed = !systemWritten
        applyToVisibleWindows()

        if (newLevel <= 1) {
            // 环境已经重新变暗：允许下一次亮度变化再次唤醒屏幕。
            brightnessWakeArmed = true
        }

        if (isBrightnessForcingScreenOff(newLevel)) {
            closeScreen()
            return
        }

        val wakeLevel = MeSettings.getInt(appContext, MeSettings.KEY_CAMERA_AUTO_WAKE_LEVEL, 0).coerceIn(0, 4)
        if (brightnessWakeArmed && wakeLevel > 0 && newLevel >= wakeLevel) {
            if (!isScreenOn()) {
                timedLog("摄像头自动亮度：亮屏原因=环境亮度达到唤醒等级" + wakeLevel + "，当前等级" + newLevel)
                MeService.Companion.me?.wakeScreenForAmbient()
            }
        }
    }

    fun faceStatusText(): String = when {
        !faceDetectionEnabled() -> "未开启"
        !faceDetectionActive -> "检测中"
        hasFace -> "有人"
        else -> "无人"
    }

    /**
     * 标记为 摄像头自动亮度 人脸识别 点亮的屏幕
     * 这样 暗下来 无人 时都能自动关闭
     */
    fun markScreenKeptOnForAlarm(): Boolean {
        var ret = false
        val wakeLevel = MeSettings.getInt(appContext, MeSettings.KEY_CAMERA_AUTO_WAKE_LEVEL, 0).coerceIn(0, 4)
        if (enabled && wakeLevel > 0 && level >= wakeLevel) {
            brightnessWakeArmed = false
            ret = true
        }
        if (faceDetectionEnabled() && hasFace) {
            faceWasSeen = true
            ret = true
        }
        return ret
    }

    private fun timedLog(message: String) {
        val timestamp = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault()).format(Date())
        log("$timestamp $message")
    }

    private fun faceDetectionEnabled(): Boolean {
        return enabled && (previewFaceWakeOverride
            ?: MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_FACE_WAKE))
    }

    private fun isBrightnessForcingScreenOff(level: Int): Boolean {
        return when (level) {
            0 -> MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN)
            1 -> MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN_LEVEL_1)
            else -> false
        }
    }

    @Suppress("DEPRECATION")
    private fun isScreenOn(): Boolean {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (Build.VERSION.SDK_INT >= 20) powerManager.isInteractive else powerManager.isScreenOn
    }

    private fun applyToVisibleWindows() {
        MainActivity.Companion.me?.let { applyLatestTo(it.window) }
        ClockActivity.Companion.me?.let { applyLatestTo(it.window) }
        DeskActivity.Companion.me?.let { applyLatestTo(it.window) }
    }

    private fun closeScreen() {
        val keepScreenOn = ClockActivity.Companion.me?.isKeepScreenOn == true || DeskActivity.Companion.me?.isKeepScreenOn == true
        if (keepScreenOn && !MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN_KEEP_SCREEN_ON)) {
            log("摄像头自动亮度跳过熄屏：当前设置了保持亮屏")
            return
        }
        val manager = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(appContext, MeDeviceAdminReceiver::class.java)
        if (!manager.isAdminActive(admin)) {
            log("摄像头自动亮度无法熄屏：设备管理员未激活")
            return
        }
        try {
            ClockActivity.Companion.me?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            DeskActivity.Companion.me?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            manager.lockNow()
        } catch (e: Exception) {
            log("摄像头自动亮度熄屏失败：${e.message}")
        }
    }

}
