package com.zyyme.workdayalarmclock

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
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

        // 热点开关的最小操作间隔，防止连点两次又点回去
        private const val AP_ACTION_INTERVAL_MS = 1500L

        // 打开热点设置页后的工作时间窗，窗口外完全不处理设置页。
        // 开机时系统慢，设置页和开关渲染可能要十几秒，留够
        private const val AP_TASK_TIMEOUT_MS = 60_000L

        // 从命中的文字往上找可操作容器，最多找几层
        private const val AP_ROW_MAX_DEPTH = 6

        // 一行的子节点数上限。往上爬到列表容器时子节点会很多，
        // 那种容器里「含开关」的点是别的行的，不能认
        private const val AP_ROW_MAX_CHILDREN = 12

        /** 服务是否在运行，自动更新据此决定走不走无障碍 */
        @Volatile
        var instance: MeAccessibilityService? = null

        val isRunning: Boolean get() = instance != null

        // 热点任务的截止时间，防止平时浏览设置页时被误触发
        @Volatile
        private var apTaskDeadline = 0L

        /** MeService 打开热点设置页前调用，接下来一段时间才允许操作设置页 */
        fun beginApTask() {
            apTaskDeadline = System.currentTimeMillis() + AP_TASK_TIMEOUT_MS
        }
    }

    /**
     * 安装器上的按钮文字，按优先级排列。
     * 插件名是「工作咩闹钟语音唤醒插件」，主包名是「工作咩闹钟」，
     * findAccessibilityNodeInfosByText 是子串匹配，一个名字就能同时命中两者。
     */
    private val installButtons = arrayOf("继续安装", "安装", "下一步", "打开", "完成")

    /**
     * 各 ROM 对热点的叫法，按优先级排列。
     * 英文系统用 Hotspot（子串匹配，「Hotspot & tethering」「Wi-Fi hotspot」都能命中）。
     */
    private val apKeywords = arrayOf(
        "个人热点",
        "便携式热点",
        "Wi-Fi 热点",
        "WLAN 热点",
        "热点和网络共享",
        "热点与网络共享",
        "Hotspot"
    )

    private val appName: String by lazy { getString(R.string.app_name) }

    private var lastClickTime = 0L
    private var lastClickText: String? = null
    private var lastApActionTime = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val packageName = event.packageName?.toString() ?: return

        if (packageName == SETTINGS_PKG) {
            // 不在热点任务的窗口期就整个放过，平时浏览设置页零开销
            if (System.currentTimeMillis() >= apTaskDeadline) return
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            ) {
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
     * 设置页开热点。
     * 不依赖固定的父子层级：命中文字后往上找到含开关的那一行，
     * 有开关就直接点开关，没有开关就当条目点进去，等下一个事件在二级页里点。
     */
    private fun handleSettings() {
        // isChecked / isCheckable 都是 API 18 起
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) return
        val rootNode = rootInActiveWindow ?: return

        for (keyword in apKeywords) {
            val nodes = rootNode.findAccessibilityNodeInfosByText(keyword)
            for (node in nodes) {
                val row = findSwitchRow(node)
                // 命中的是标题之类的纯文字，跳过
                if (row == null) continue
                val toggle = findSwitch(row)
                if (toggle != null) {
                    if (toggle.isChecked) {
                        Log.d(TAG, "热点已经是开启状态")
                        return
                    }
                    if (clickSwitchRow(row, toggle)) {
                        MeUpdater.log("无障碍已打开热点")
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        return
                    }
                } else if (clickOnce(row, "点进热点设置页")) {
                    // 进了二级页，等下一轮事件里点开关
                    return
                }
            }
        }
        Log.d(TAG, "这次没找到热点开关")
    }

    /**
     * 从命中的文字往上找「含开关的那一行」或「可点击的条目」，找不到返回 null。
     * 先看开关再看 clickable：一行里既有开关又是整行可点时，应该点开关而不是点整行进详情页。
     */
    private fun findSwitchRow(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var node: AccessibilityNodeInfo? = start
        var depth = 0
        while (node != null && depth < AP_ROW_MAX_DEPTH) {
            if (findSwitch(node) != null) return node
            if (node.isCheckable || node.isClickable) return node
            node = node.parent
            depth++
        }
        return null
    }

    /**
     * 在节点自身和它的两层子节点里找开关。
     * className 用 contains，因为各 ROM 用的是 Switch / SwitchCompat / SwitchButton / ToggleButton。
     */
    private fun findSwitch(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (isSwitchNode(node)) return node
        // 列表容器里「含开关」的那个开关属于别的行，不能拿来点
        if (node.childCount > AP_ROW_MAX_CHILDREN) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (isSwitchNode(child)) return child
            for (j in 0 until child.childCount) {
                val grandChild = child.getChild(j) ?: continue
                if (isSwitchNode(grandChild)) return grandChild
            }
        }
        return null
    }

    private fun isSwitchNode(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString() ?: return false
        return className.contains("Switch") ||
            className.contains("CheckBox") ||
            className.contains("ToggleButton")
    }

    /**
     * 点热点开关。
     * SwitchPreference 一般是整行响应点击，Switch 节点自己不响应（点了没反应），
     * 所以先点整行，整行点不动再退回来点开关本身。
     */
    private fun clickSwitchRow(row: AccessibilityNodeInfo, toggle: AccessibilityNodeInfo): Boolean {
        if (row !== toggle && clickOnce(row, "点击热点开关")) return true
        return clickOnce(toggle, "点击热点开关")
    }

    /**
     * 带最小间隔的点击，防止同一个动作连点两次
     */
    private fun clickOnce(node: AccessibilityNodeInfo, desc: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastApActionTime < AP_ACTION_INTERVAL_MS) return false
        if (!node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return false
        lastApActionTime = now
        Log.d(TAG, "自动点击：$desc")
        return true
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
        // 开机开热点时设置页可能已经打开、事件也发完了，这里补点一次
        if (System.currentTimeMillis() < apTaskDeadline) {
            Handler(Looper.getMainLooper()).postDelayed({ handleSettings() }, 1500L)
        }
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
