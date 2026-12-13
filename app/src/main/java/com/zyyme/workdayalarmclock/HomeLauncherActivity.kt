package com.zyyme.workdayalarmclock

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.zyyme.workdayalarmclock.applist.AppListActivity
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiAssistant

class HomeLauncherActivity : Activity() {
    companion object {
        const val EXTRA_RETURN_PACKAGE = "homeReturnPackage"
        const val EXTRA_IS_HOME_OPEN = "isHomeOpen"

        /**
         * Home 启动器覆盖在原应用任务上时，优先把自己的任务移到后台，
         * 让系统直接显示下面原本的任务，避免重新启动应用入口页面。
         */
        fun revealPreviousTask(activity: Activity, packageName: String?): Boolean {
            if (packageName.isNullOrBlank() || packageName == activity.packageName) return false
            return try {
                activity.moveTaskToBack(true)
                true
            } catch (_: RuntimeException) {
                false
            }
        }

        fun returnToPreviousApp(activity: Activity, packageName: String?): Boolean {
            if (packageName.isNullOrBlank() || packageName == activity.packageName) return false
            val launchIntent = activity.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            return try {
                activity.startActivity(launchIntent)
                activity.finish()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        openHomeDestination(runStartupApps = true)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        openHomeDestination(runStartupApps = false)
    }

    private fun openHomeDestination(runStartupApps: Boolean) {
        // 应该不会有设备开机要15分钟吧 开机15分钟后跳过开机启动App 避免更新工作咩闹钟App的时候又把所有开机启动App都拉起来一次
        if (runStartupApps && SystemClock.elapsedRealtime() < 900000 && intent?.action == Intent.ACTION_MAIN &&
            intent?.hasCategory(Intent.CATEGORY_HOME) == true
        ) {
            val destinationContext = applicationContext
            val startupResult = StartupAppHelper.startAtBooted(destinationContext, onFinished = {
                StartupAppHelper.launchInitialDestination(destinationContext)
                finish()
            })

            // 只有真正启动了启动流程，或已有启动流程正在执行时，
            // 才交给启动流程决定最终页面。启动流程已处理过则按普通 Home 导航。
            if (startupResult != StartupAppHelper.StartResult.ALREADY_HANDLED) {
                finish()
                return
            }
        }

        if (MeSettings.isEnabled(this, MeSettings.KEY_NO_SCREEN)) {
            // 无屏设备模式，home键触发：开了小智就走智能启停，没开就1key
            if (MainActivity.me?.isActivityStarted == true) {
                if (MeSettings.xiaozhiEnabled) {
                    // 和停止键/双击一样走智能启停：唤醒 / 结束 / 打断按会话状态决定
                    MeService.me?.print2LogView(
                        if (MeSettings.isXiaozhiSmartToggle(this)) "Home键 触发智能启停"
                        else "Home键 唤醒小智"
                    )
                    if (!XiaozhiAssistant.smartToggle(chime = true)) {
                        MeService.me?.print2LogView("Home键 小智不可用 1key")
                        MeService.me?.toGo("1key")
                    }
                } else {
                    MeService.me?.print2LogView("Home键 1key")
                    MeService.me?.toGo("1key")
                }
            }
            val mainIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(mainIntent)
            finish()
            return
        }

        val returnPackage = findPreviousPackage()

        val clockIsVisible = ClockActivity.me?.isActivityStarted == true ||
                DeskActivity.me?.isActivityStarted == true

        val destination = if (clockIsVisible) {
            Intent(this, AppListActivity::class.java).apply {
                putExtra(EXTRA_RETURN_PACKAGE, returnPackage)
                putExtra(EXTRA_IS_HOME_OPEN, true)
            }
        } else {
            MeSettings.applyClockTheme(this)
            MeSettings.createClockIntent(this).apply {
                putExtra("clockMode", true)
                putExtra(EXTRA_RETURN_PACKAGE, returnPackage)
            }
        }

        startActivity(destination)
        finish()
    }

    private fun findPreviousPackage(): String? {
        return try {
            val activityManager = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
            activityManager?.getRunningTasks(8)
                ?.asSequence()
                ?.mapNotNull { it.topActivity?.packageName }
                ?.firstOrNull { it != packageName && it != "com.android.systemui" }
        } catch (_: SecurityException) {
            null
        }
    }
}
