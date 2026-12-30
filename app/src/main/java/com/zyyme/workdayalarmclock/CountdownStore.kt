package com.zyyme.workdayalarmclock

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 倒计时状态：Desk 和 Clock 共用这一份，同一时刻只有一个倒计时。
 *
 * 到点不靠界面里的计时器，而是用系统闹钟（AlarmManager）在结束时刻触发
 * [MeService.ACTION_COUNTDOWN_DONE]：浮窗开着就变成"时间到"（或提醒文字），
 * 没开就由界面重新弹出来；不在时钟界面时只由 MeService 响铃。
 * 剩余时间始终按 elapsedRealtime 算，不靠逐秒累加；状态同步写进 SharedPreferences，
 * 进程被回收后闹钟把服务拉起来也能接着处理。
 */
object CountdownStore {
    const val STATE_IDLE = 0
    const val STATE_RUNNING = 1
    const val STATE_PAUSED = 2
    const val STATE_FINISHED = 3

    /** 小智设/清倒计时时给界面的一次性浮窗动作，不持久化 */
    const val OVERLAY_NONE = 0
    const val OVERLAY_SHOW = 1
    const val OVERLAY_HIDE = 2

    private const val PREFS_NAME = "countdown_state"
    private const val KEY_STATE = "state"
    private const val KEY_PENDING = "pending_ms"
    private const val KEY_END_AT = "end_at_wall_ms"
    private const val KEY_REMINDER = "reminder_text"

    interface Listener {
        fun onCountdownChanged()
    }

    @Volatile var state = STATE_IDLE
        private set

    /** 空闲时是已选的总时长，暂停时是冻结的剩余时长 */
    @Volatile var pendingMs = 0L
        private set

    /** 到点时显示的文字（小智设的提醒语），空串则显示"时间到" */
    @Volatile var reminderText = ""
        private set

    /** 运行中结束时刻（elapsedRealtime 基准） */
    private var endAtElapsedMs = 0L
    /** 运行中结束时刻（墙钟，给 AlarmManager 和持久化用） */
    private var endAtWallMs = 0L

    private var loaded = false
    private var appContext: Context? = null

    @Volatile private var pendingOverlayAction = OVERLAY_NONE

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 界面收到状态变化/回到前台时取走一次性浮窗动作 */
    fun consumeOverlayAction(): Int {
        val action = pendingOverlayAction
        pendingOverlayAction = OVERLAY_NONE
        return action
    }

    /** 进程启动后第一次用到时把上次的状态读回来 */
    fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val ctx = context.applicationContext
        appContext = ctx
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        state = prefs.getInt(KEY_STATE, STATE_IDLE)
        pendingMs = prefs.getLong(KEY_PENDING, 0L)
        endAtWallMs = prefs.getLong(KEY_END_AT, 0L)
        reminderText = prefs.getString(KEY_REMINDER, "").orEmpty()
        if (state == STATE_RUNNING) {
            val remaining = endAtWallMs - System.currentTimeMillis()
            if (remaining > 0L) {
                endAtElapsedMs = SystemClock.elapsedRealtime() + remaining
                // 闹钟可能随重启/清理丢了，按剩余时间重新排一个（同一个 PendingIntent，会替换旧的）
                scheduleAlarm(ctx, remaining)
            } else {
                // 进程不在的时候就到点了：直接算"时间到"（闹钟事件/界面刷新会接上）
                state = STATE_FINISHED
                pendingMs = 0L
                endAtWallMs = 0L
                persist()
            }
        }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** 当前应显示的毫秒数：运行中按剩余算，其他状态返回待开始/冻结的时长 */
    fun currentMs(): Long = when (state) {
        STATE_RUNNING -> (endAtElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        STATE_FINISHED -> 0L
        else -> pendingMs
    }

    /** 空闲时点 0.5 / 1 / 2 / 3 / 5 / 10：累加时长 */
    fun addMinutes(context: Context, minutes: Float) {
        ensureLoaded(context)
        if (state != STATE_IDLE || minutes <= 0f) return
        pendingMs += (minutes * 60_000L).toLong()
        persist()
        notifyChanged()
    }

    /** 清除已选时长（空闲时回到 0:00），不改动正在跑的倒计时 */
    fun clear(context: Context) {
        ensureLoaded(context)
        if (state != STATE_IDLE || pendingMs == 0L) return
        pendingMs = 0L
        persist()
        notifyChanged()
    }

    /** 开始（空闲 -> 运行），同时排一个到点的系统闹钟 */
    fun start(context: Context) {
        ensureLoaded(context)
        if (state != STATE_IDLE || pendingMs <= 0L) return
        val ctx = context.applicationContext
        endAtElapsedMs = SystemClock.elapsedRealtime() + pendingMs
        endAtWallMs = System.currentTimeMillis() + pendingMs
        state = STATE_RUNNING
        scheduleAlarm(ctx, pendingMs)
        persist()
        notifyChanged()
    }

    /** 暂停（运行 -> 暂停）：冻结剩余时间，撤掉到点闹钟 */
    fun pause(context: Context) {
        ensureLoaded(context)
        if (state != STATE_RUNNING) return
        val ctx = context.applicationContext
        pendingMs = (endAtElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        state = STATE_PAUSED
        endAtWallMs = 0L
        cancelAlarm(ctx)
        persist()
        notifyChanged()
    }

    /** 继续（暂停 -> 运行） */
    fun resume(context: Context) {
        ensureLoaded(context)
        if (state != STATE_PAUSED || pendingMs <= 0L) return
        val ctx = context.applicationContext
        endAtElapsedMs = SystemClock.elapsedRealtime() + pendingMs
        endAtWallMs = System.currentTimeMillis() + pendingMs
        state = STATE_RUNNING
        scheduleAlarm(ctx, pendingMs)
        persist()
        notifyChanged()
    }

    /** 停止：中止并回到初始状态（时间 0） */
    fun stop(context: Context) {
        ensureLoaded(context)
        if (state == STATE_IDLE) return
        cancelAlarm(context.applicationContext)
        state = STATE_IDLE
        pendingMs = 0L
        endAtWallMs = 0L
        reminderText = ""
        persist()
        notifyChanged()
    }

    /** 点"好"：停掉到点提示音、重置回初始状态，浮窗由界面自己收起 */
    fun reset(context: Context) {
        ensureLoaded(context)
        MeService.me?.stopCountdownAlert()
        state = STATE_IDLE
        pendingMs = 0L
        endAtWallMs = 0L
        reminderText = ""
        persist()
        notifyChanged()
    }

    /**
     * 小智：直接开始一个带提醒文字的倒计时（会替换掉当前倒计时）。
     * 到点后时间位置显示 [text]，空串则显示"时间到"。
     * 设好后弹出倒计时浮窗；不在时钟界面时把时钟拉到前台再弹。
     */
    fun startReminder(context: Context, minutes: Float, text: String) {
        ensureLoaded(context)
        if (minutes <= 0f) return
        val ctx = context.applicationContext
        cancelAlarm(ctx)
        reminderText = text
        pendingMs = (minutes * 60_000L).toLong()
        endAtElapsedMs = SystemClock.elapsedRealtime() + pendingMs
        endAtWallMs = System.currentTimeMillis() + pendingMs
        state = STATE_RUNNING
        scheduleAlarm(ctx, pendingMs)
        persist()
        pendingOverlayAction = OVERLAY_SHOW
        notifyChanged()
        bringClockToFront(ctx)
    }

    /** 小智：取消当前倒计时并关闭倒计时浮窗 */
    fun cancelReminder(context: Context) {
        ensureLoaded(context)
        // 响铃中取消也要把到点提示音停掉
        if (state == STATE_FINISHED) MeService.me?.stopCountdownAlert()
        pendingOverlayAction = OVERLAY_HIDE
        stop(context)
        notifyChanged()
    }

    /**
     * 系统闹钟到点（MeService 收到 [MeService.ACTION_COUNTDOWN_DONE] 后调用）：
     * 置为"时间到"并播一遍提示音，界面收到通知自己刷新/弹出浮窗。
     */
    fun onAlarmFired(context: Context) {
        ensureLoaded(context)
        if (state == STATE_IDLE || state == STATE_PAUSED) {
            // 停止/暂停后残留的闹钟事件，不管
            return
        }
        if (state != STATE_FINISHED) {
            state = STATE_FINISHED
            pendingMs = 0L
            endAtWallMs = 0L
            persist()
            notifyChanged()
        }
        // 响一遍就行，播完 MeService 照常走下一首，不用管
        MeService.me?.playUrl(MeService.consoleLocalUrl("/music.mp3"), true)
        bringClockToFront(context)
    }

    /**
     * 时钟界面不在前台时：按「使用大屏时钟」开关拉起 Desk / Clock
     * （和「自动回到时钟」、小智的「回到时钟」同一套），拉起来的界面会弹倒计时浮窗。
     */
    private fun bringClockToFront(context: Context) {
        if (ClockActivity.me?.isActivityStarted == true || DeskActivity.me?.isActivityStarted == true) {
            return
        }
        val appContext = context.applicationContext
        try {
            MeSettings.applyClockTheme(appContext)
            val intent = MeSettings.createClockIntent(appContext).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("clockMode", true)
            }
            appContext.startActivity(intent)
        } catch (e: Exception) {
            MeService.me?.print2LogView("倒计时拉起时钟失败: ${e.message}")
        }
    }

    private fun persist() {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_STATE, state)
            .putLong(KEY_PENDING, pendingMs)
            .putLong(KEY_END_AT, endAtWallMs)
            .putString(KEY_REMINDER, reminderText)
            .apply()
    }

    private fun notifyChanged() {
        listeners.forEach { it.onCountdownChanged() }
    }

    // ---------------- 系统闹钟 ----------------

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(context, MeService::class.java)
                .setAction(MeService.ACTION_COUNTDOWN_DONE)
            PendingIntent.getForegroundService(
                context, MeService.ACTION_COUNTDOWN_DONE.hashCode(), intent, flags
            )
        } else {
            val intent = Intent(context, MeMediaButtonReceiver::class.java)
                .setAction(MeService.ACTION_COUNTDOWN_DONE)
            PendingIntent.getBroadcast(
                context, MeService.ACTION_COUNTDOWN_DONE.hashCode(), intent, flags
            )
        }
    }

    private fun scheduleAlarm(context: Context, delayMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pendingIntent = alarmPendingIntent(context)
        val trigger = System.currentTimeMillis() + delayMs
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !alarmManager.canScheduleExactAlarms()
            ) {
                // 没有精确闹钟权限，退化成不精确，总比没有强
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(trigger, null), pendingIntent)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                alarmManager.set(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
            }
        } catch (e: SecurityException) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
                } else {
                    @Suppress("DEPRECATION")
                    alarmManager.set(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
                }
            } catch (e2: Exception) {
                // 闹钟排不上，界面计时照常走
            }
        }
    }

    private fun cancelAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        alarmManager.cancel(alarmPendingIntent(context))
    }
}
