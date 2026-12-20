package com.zyyme.workdayalarmclock

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.view.WindowManager
import java.util.Calendar
import java.util.Locale

/**
 * 每天定时亮屏/熄屏，用系统 AlarmManager 触发，每次触发后重排下一天。
 * 设置留空表示不启用。
 */
object ScreenTimer {
    const val ACTION_SCREEN_ON = "com.zyyme.workdayalarmclock.ACTION_TIMER_SCREEN_ON"
    const val ACTION_SCREEN_OFF = "com.zyyme.workdayalarmclock.ACTION_TIMER_SCREEN_OFF"

    private const val REQUEST_CODE_ON = 1001
    private const val REQUEST_CODE_OFF = 1002
    private var screenWakeLock: PowerManager.WakeLock? = null

    /** 解析 HHmm 或 HH:mm，非法返回 null；返回值是 h * 100 + m */
    fun parseTime(value: String): Int? {
        val digits = value.filter { it.isDigit() }
        if (digits.length != 4) return null
        val hour = digits.substring(0, 2).toIntOrNull() ?: return null
        val minute = digits.substring(2, 4).toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 100 + minute
    }

    fun formatTime(hhmm: Int): String =
        String.format(Locale.US, "%02d:%02d", hhmm / 100, hhmm % 100)

    fun storeTime(hhmm: Int): String =
        String.format(Locale.US, "%02d%02d", hhmm / 100, hhmm % 100)

    /** 按当前设置重排两个定时；留空的会取消 */
    fun sync(context: Context) {
        val appContext = context.applicationContext
        schedule(
            appContext,
            true,
            MeSettings.getString(appContext, MeSettings.KEY_SCREEN_TIMER_ON, "")
        )
        schedule(
            appContext,
            false,
            MeSettings.getString(appContext, MeSettings.KEY_SCREEN_TIMER_OFF, "")
        )
    }

    private fun schedule(context: Context, screenOn: Boolean, raw: String) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pendingIntent = createPendingIntent(context, screenOn)
        alarmManager.cancel(pendingIntent)
        val hhmm = parseTime(raw) ?: return
        val triggerAt = nextTriggerAt(hhmm, System.currentTimeMillis())
        try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms() ->
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT ->
                    alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                else ->
                    alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }
        } catch (e: Exception) {
            Log.w("workdayAlarmClock", "定时${if (screenOn) "亮屏" else "熄屏"}设置失败", e)
        }
    }

    private fun createPendingIntent(context: Context, screenOn: Boolean): PendingIntent {
        val action = if (screenOn) ACTION_SCREEN_ON else ACTION_SCREEN_OFF
        val intent = Intent(context, ScreenTimerReceiver::class.java).setAction(action)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(
            context,
            if (screenOn) REQUEST_CODE_ON else REQUEST_CODE_OFF,
            intent,
            flags
        )
    }

    private fun nextTriggerAt(hhmm: Int, nowMs: Long): Long {
        val calendar = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hhmm / 100)
            set(Calendar.MINUTE, hhmm % 100)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (calendar.timeInMillis <= nowMs) {
            calendar.add(Calendar.DAY_OF_YEAR, 1)
        }
        return calendar.timeInMillis
    }

    @Suppress("DEPRECATION")
    fun wakeScreen(context: Context) {
        try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (screenWakeLock == null) {
                screenWakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "workDayAlarmClock:TimerScreenWake"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            screenWakeLock?.acquire(5000L)
            log("定时亮屏")
        } catch (e: Exception) {
            log("定时亮屏失败: ${e.message}")
        }
    }

    fun lockScreen(context: Context) {
        val manager = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(context, MeDeviceAdminReceiver::class.java)
        if (!manager.isAdminActive(admin)) {
            log("定时熄屏失败：设备管理员未激活")
            return
        }
        try {
            ClockActivity.me?.let {
                if (it.isKeepScreenOn) {
                    it.isKeepScreenOn = false
                    it.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            DeskActivity.me?.let {
                if (it.isKeepScreenOn) {
                    it.isKeepScreenOn = false
                    it.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            manager.lockNow()
            log("定时熄屏")
        } catch (e: Exception) {
            log("定时熄屏失败: ${e.message}")
        }
    }

    private fun log(message: String) {
        val service = MeService.me
        if (service != null) {
            service.print2LogView(message)
        } else {
            Log.d("workdayAlarmClock", message)
        }
    }
}

class ScreenTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appContext = context.applicationContext
        when (intent?.action) {
            ScreenTimer.ACTION_SCREEN_ON -> ScreenTimer.wakeScreen(appContext)
            ScreenTimer.ACTION_SCREEN_OFF -> ScreenTimer.lockScreen(appContext)
            else -> return
        }
        // 每天重复：触发后重排下一天
        ScreenTimer.sync(appContext)
    }
}
