package com.zyyme.workdayalarmclock

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class MeAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "MeAccessibilityService"
        private const val SETTINGS_PKG = "com.android.settings"

        // 同一个按钮 1 秒内不重复点，避免安装器页面没变化时连点
        private const val CLICK_INTERVAL_MS = 1000L

        /** 服务是否在运行，自动更新据此决定走不走无障碍 */
        @Volatile
        var instance: MeAccessibilityService? = null

        val isRunning: Boolean get() = instance != null
    }

    /**
     * 安装器上的按钮文字，按优先级排列。
     * 插件名是「工作咩闹钟语音唤醒插件」，主包名是「工作咩闹钟」，
     * findAccessibilityNodeInfosByText 是子串匹配，一个名字就能同时命中两者。
     */
    private val installButtons = arrayOf("继续安装", "安装", "下一步", "打开", "完成")

    private val appName: String by lazy { getString(R.string.app_name) }

    private var lastClickTime = 0L
    private var lastClickText: String? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val packageName = event.packageName?.toString() ?: return

        if (packageName == SETTINGS_PKG) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                handleSettings()
            }
            return
        }

        // 安装器分支：没有自动安装的标志位就整个跳过，绝大多数事件在这一行就返回了
        if (!MeUpdater.isAutoInstallActive()) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }
        handleInstaller()
    }

    /**
     * 设置页开热点
     */
    private fun handleSettings() {
        // 窗口切换
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN) return
        Log.d(TAG, "包名：$SETTINGS_PKG")
        val rootNode = rootInActiveWindow
        if (rootNode == null) return
        Log.d(TAG, "获取到根节点")
        val nodes = rootNode.findAccessibilityNodeInfosByText("热点")
        if (nodes.isNotEmpty()) {
            if (nodes.size == 1 && nodes[0].text == "热点和网络共享") {
                nodes[0].parent.parent.parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Thread.sleep(1000)
                performGlobalAction(GLOBAL_ACTION_BACK)
                return
            }
            Log.d(TAG, "获取到子节点：${nodes.size}")
            for (node1 in nodes) {
                val box = node1.parent.parent
                Log.d(TAG, "box：${box.childCount}")
                if (box.childCount > 1) {
                    val node2 = node1.parent.parent.getChild(box.childCount - 1)
                    Log.d(TAG, "node2：${node2.childCount}")
                    if (node2.childCount > 0) {
                        val node = node2.getChild(0)
                        if (node.className == "android.widget.Switch" || node.className == "android.widget.CheckBox") {
                            Log.d(TAG, "找到开关")
                            if (!node.isChecked) {
                                Log.d(TAG, "点击开关")
                                box.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                Thread.sleep(500)
                                performGlobalAction(GLOBAL_ACTION_BACK)
                                return
                            }
                        } else {
                            Log.d(TAG, "开关的位置是" + node.className)
                        }
                    }
                }
            }
        }
    }

    /**
     * 自动点安装器：安装 → 继续安装 → 下一步 → 打开 → 完成
     */
    private fun handleInstaller() {
        val rootNode = rootInActiveWindow ?: return
        // 页面上没有自家应用名就不动，避免误点别家的安装
        if (rootNode.findAccessibilityNodeInfosByText(appName).isEmpty()) return

        for (text in installButtons) {
            val nodes = rootNode.findAccessibilityNodeInfosByText(text)
            for (node in nodes) {
                // 只认文本完全相同的节点，避免点到「安装包信息」之类的描述
                if (node.text?.toString()?.trim() != text) continue
                if (!node.isClickable) continue
                val now = System.currentTimeMillis()
                if (lastClickText == text && now - lastClickTime < CLICK_INTERVAL_MS) return
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    lastClickTime = now
                    lastClickText = text
                    Log.d(TAG, "自动点击安装器按钮：$text")
                    return
                }
            }
        }
    }

    override fun onInterrupt() {
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        // 辅助功能下 方向键不劫持
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP
            || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            || event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
            || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            || event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            return false
        }

        return MeService.me?.keyHandle(event.keyCode, event.action == KeyEvent.ACTION_DOWN, event.repeatCount) == true
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // 辅助功能服务 开机启动
        StartupAppHelper.startAtBooted(this, accessibility = true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }
}
