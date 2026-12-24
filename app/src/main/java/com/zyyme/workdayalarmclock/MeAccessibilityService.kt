package com.zyyme.workdayalarmclock

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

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

        // DUMPUI：一次最多导出多少条（模型读得动的量级）、最多遍历多少节点、文本截断长度
        private const val DUMP_MAX_ITEMS = 80
        private const val DUMP_MAX_VISITED = 3000
        private const val DUMP_TEXT_MAX = 40
        private const val DUMP_SUB_MAX = 60

        // 副文本最多拼几段（段间用 · 分隔），再多就是噪音
        private const val DUMP_SUB_SEGMENTS = 2

        // 找可滚祖先最多往上爬几层
        private const val SCROLL_MAX_PARENT_DEPTH = 8

        // 拼子树文本时的层数上限，防止为了一条记录走遍整棵树
        private const val DUMP_SUB_MAX_DEPTH = 6

        private val WHITESPACE = Regex("\\s+")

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
    private var backButtonView: View? = null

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

    /**
     * 导出当前界面的可点节点清单，一行一条：
     * `序号|主文本|类型|副文本|bounds中心点|可用动作`
     *
     * 只收「能点的」（clickable / checkable / editable / scrollable / 带 CLICK 动作），
     * 并丢掉和父节点或整屏 bounds 完全重合、又没有文本的容器，
     * 否则每个界面第一条都是那个整屏根布局。
     *
     * 节点查询是 IPC，可以在任意线程调；辅助功能没连上就返回一句原因。
     */
    fun dumpClickableNodes(): List<String> {
        val out = ArrayList<String>()
        val error = forEachActionable { index, node, mainText, bounds ->
            out.add(buildDumpLine(index, node, mainText, bounds))
            out.size >= DUMP_MAX_ITEMS
        }
        return if (error != null) listOf(error) else out
    }

    /**
     * 点清单里的第 [index] 条。
     * 序号是「这一次遍历」的编号，和 [dumpClickableNodes] 完全同一套规则，
     * 所以界面一变序号就全变了，上游要重新 dump 后再点。
     */
    fun tapNode(index: Int): String {
        var result: String? = null
        val error = forEachActionable { current, node, mainText, _ ->
            if (current == index) {
                result = clickNode(node, mainText)
                true
            } else {
                false
            }
        }
        return error ?: result ?: notFound(index)
    }

    /**
     * 往清单里的第 [index] 个输入框填 [text]，覆盖原有内容，空串清空。
     * 密码框也能填；填完只报字符数，不把内容回带出去。
     */
    fun inputText(index: Int, text: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return "系统版本太低，不支持无障碍填字"
        }
        var result: String? = null
        val error = forEachActionable { current, node, _, _ ->
            if (current == index) {
                result = fillText(node, text)
                true
            } else {
                false
            }
        }
        return error ?: result ?: notFound(index)
    }

    private fun fillText(node: AccessibilityNodeInfo, text: String): String {
        val className = node.className?.toString().orEmpty()
        val looksEditable = isEditableNode(node) || className.contains("EditText") ||
            hasAction(node, AccessibilityNodeInfo.ACTION_SET_TEXT)
        if (!looksEditable) return "这一条不是输入框，不能填字"
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            "已填入 ${text.length} 个字符"
        } else {
            "填字失败：这个输入框不接受无障碍填字（多半是自绘控件）"
        }
    }

    /**
     * 把清单里的第 [index] 个滑块调到 [percent]（0~100）。
     * 走无障碍标准接口 ACTION_SET_PROGRESS（Android 6.0+），
     * 自绘滑块没有范围信息或不接受该动作时会失败。
     */
    fun setProgress(index: Int, percent: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return "系统版本太低，不支持无障碍调节滑块（需要 Android 6.0 及以上）"
        }
        val target = percent.coerceIn(0, 100)
        var result: String? = null
        val error = forEachActionable { current, node, mainText, _ ->
            if (current == index) {
                result = applyProgress(node, mainText, target)
                true
            } else {
                false
            }
        }
        return error ?: result ?: notFound(index)
    }

    private fun applyProgress(node: AccessibilityNodeInfo, mainText: String, percent: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return "系统版本太低，不支持无障碍调节滑块（需要 Android 6.0 及以上）"
        }
        val label = if (mainText.isEmpty()) "这个滑块" else "「${clip(mainText, DUMP_TEXT_MAX)}」"
        if (!hasSetProgressAction(node)) {
            return "这一条不是滑块，不能调节进度"
        }
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) node.rangeInfo else null
        if (info == null) return "滑块没有进度范围信息，调不了"
        val value = info.min + (info.max - info.min) * percent / 100f
        val args = Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value)
        }
        val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
        return if (node.performAction(action, args)) {
            "已把${label}调到 $percent%（数值 ${formatProgressValue(value)}）"
        } else {
            "调节失败：$label 不接受无障碍设进度（多半是自绘滑块）"
        }
    }

    /** 滑块进度按 0~100 百分比显示；没有范围信息时返回 null */
    private fun sliderPercent(node: AccessibilityNodeInfo): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) return null
        val info = node.rangeInfo ?: return null
        val span = info.max - info.min
        if (span <= 0f) return null
        return (((info.current - info.min) / span) * 100f).roundToInt().coerceIn(0, 100)
    }

    private fun formatProgressValue(value: Float): String {
        val rounded = value.roundToInt()
        return if (abs(value - rounded) < 0.05f) {
            rounded.toString()
        } else {
            String.format(Locale.US, "%.1f", value)
        }
    }

    /** 滚第 [index] 条所在的可滚区域，[forward] 为 true 表示往后翻（看下面的内容） */
    fun scrollNode(index: Int, forward: Boolean): String {
        var result: String? = null
        val error = forEachActionable { current, node, _, _ ->
            if (current == index) {
                result = scrollFrom(node, forward)
                true
            } else {
                false
            }
        }
        return error ?: result ?: notFound(index)
    }

    /**
     * back / home / recents / enter 这类按键，不依赖屏幕上找到的节点（enter 例外，要看输入焦点）。
     */
    fun performGlobalKey(name: String): String {
        val key = name.trim().lowercase()
        if (key == "enter") return pressEnterKey()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN) {
            return "系统版本太低，不支持全局动作"
        }
        val action = when (key) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> return "不支持的按键：$name（只认 back / home / recents / enter）"
        }
        if (!performGlobalAction(action)) return "执行失败：系统拒绝了 $key"
        return when (key) {
            "back" -> "已返回"
            "home" -> "已回到桌面"
            else -> "已打开多任务"
        }
    }

    /**
     * 发送回车/输入法完成键。
     * 只有 Android 11+ 有 ACTION_IME_ENTER；老系统没有能发送按键的无障碍接口，直接报不支持。
     */
    private fun pressEnterKey(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "系统版本太低，不支持无障碍回车（需要 Android 11 及以上）"
        }
        clearNodeCache()
        val focused = rootInActiveWindow
            ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null &&
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        ) {
            return "已按回车"
        }
        return "发送回车失败：当前没有输入焦点"
    }

    /**
     * 遍历并挑出「能点的」节点，按遍历顺序从 1 开始编号，
     * 编号规则和 [dumpClickableNodes] 完全一致，点/滚都靠它定位。
     *
     * [visitor] 返回 true 表示够了、停止遍历。
     * 返回值为错误信息（正常跑完是 null）。
     */
    private fun forEachActionable(
        visitor: (index: Int, node: AccessibilityNodeInfo, mainText: String, bounds: Rect) -> Boolean
    ): String? {
        clearNodeCache()
        val root = rootInActiveWindow
            ?: return "rootInActiveWindow 为 null（辅助功能没连上，或当前没有可交互窗口）"
        val rootBounds = Rect().also { root.getBoundsInScreen(it) }
        var visited = 0
        var index = 0
        var stop = false

        fun walk(node: AccessibilityNodeInfo, parentBounds: Rect?) {
            if (stop || visited >= DUMP_MAX_VISITED) return
            visited++

            val bounds = Rect().also { node.getBoundsInScreen(it) }
            val mainText = textOf(node)
            if (isActionable(node) && bounds.width() > 0 && bounds.height() > 0 && isVisibleToUser(node)) {
                val sameAsParent = parentBounds != null && bounds == parentBounds
                val sameAsRoot = bounds == rootBounds
                // 整屏/整行的容器：没文字就不算一条，它只是把子节点框起来
                if (mainText.isNotEmpty() || (!sameAsParent && !sameAsRoot)) {
                    index++
                    if (visitor(index, node, mainText, bounds)) {
                        stop = true
                        return
                    }
                }
            }

            for (i in 0 until node.childCount) {
                if (stop) return
                val child = node.getChild(i) ?: continue
                walk(child, bounds)
                child.recycle()
            }
        }

        walk(root, null)
        root.recycle()
        return if (index == 0) "当前界面没有找到可点的节点" else null
    }

    /**
     * 清掉系统给本服务维护的无障碍节点缓存。
     * 服务配置了 packageNames 只收设置页/安装器事件，别的应用滑动时内容变化事件进不来，
     * 框架节点缓存不会失效，读屏会一直读到旧界面，所以每次遍历前主动清一次。
     * Android 13 起用公开的 AccessibilityService.clearCache()，更老的系统反射隐藏的
     * AccessibilityInteractionClient.clearCache()；清不掉只打日志，不影响后续读取。
     */
    private fun clearNodeCache() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                javaClass.getMethod("clearCache").invoke(this)
            } else {
                val clientClass =
                    Class.forName("android.view.accessibility.AccessibilityInteractionClient")
                val client = clientClass.getMethod("getInstance").invoke(null)
                clientClass.getMethod("clearCache").invoke(client)
            }
        } catch (e: Exception) {
            Log.w(TAG, "清无障碍节点缓存失败：$e")
        }
    }

    private fun clickNode(node: AccessibilityNodeInfo, mainText: String): String {
        val label = if (mainText.isEmpty()) "这个节点" else "「${clip(mainText, DUMP_TEXT_MAX)}」"
        return if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "已点击$label"
        } else {
            "点击失败：$label 不响应无障碍点击（多半是自绘控件）"
        }
    }

    /** 从这条往上找最近的可滚区域再滚；自己不可滚就一路往父节点找 */
    private fun scrollFrom(start: AccessibilityNodeInfo, forward: Boolean): String {
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        val owned = ArrayList<AccessibilityNodeInfo>()
        try {
            var node: AccessibilityNodeInfo? = start
            var depth = 0
            while (node != null && depth < SCROLL_MAX_PARENT_DEPTH) {
                if (isScrollableNode(node) || hasAction(node, action)) {
                    if (node.performAction(action)) {
                        return if (forward) "已往后滚动" else "已往前滚动"
                    }
                }
                val parent = node.parent
                if (parent != null) owned.add(parent)
                node = parent
                depth++
            }
        } finally {
            owned.forEach { it.recycle() }
        }
        return "这个位置附近没有能滚动的区域"
    }

    private fun notFound(index: Int): String =
        "清单里没有第 $index 条，界面可能已经变了，重新 dump 一次"

    private fun hasAction(node: AccessibilityNodeInfo, id: Int): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP &&
            node.actionList.orEmpty().any { it.id == id }

    /** 一条 `序号|主文本|类型|副文本|中心点|动作` */
    private fun buildDumpLine(
        index: Int,
        node: AccessibilityNodeInfo,
        mainText: String,
        bounds: Rect
    ): String {
        // 可滚动容器不拼子树文本：那是整个列表的内容，几十个 token 全是噪音
        val sub = ArrayList<String>()
        if (!isScrollableNode(node)) collectSubText(node, sub, mainText, 0)
        val subText = sub.joinToString(" · ")
        val hasText = mainText.isNotEmpty() || subText.isNotEmpty()
        val center = "${bounds.centerX()},${bounds.centerY()}"
        return "$index|${clip(mainText, DUMP_TEXT_MAX)}|${roleOf(node, hasText)}|" +
            "${clip(subText, DUMP_SUB_MAX)}|$center|${actionNames(node)}"
    }

    /**
     * 主文本：text 优先，没有再退到 contentDescription（「返回」「更多选项」这类图标按钮只有后者）。
     * 密码框一律不读真实内容，只报「有n个字符」。
     */
    private fun textOf(node: AccessibilityNodeInfo): String {
        if (isPasswordNode(node)) {
            val len = node.text?.toString().orEmpty().length
            return "有${len}个字符"
        }
        return clean(node.text?.toString().orEmpty()).ifEmpty {
            clean(node.contentDescription?.toString().orEmpty())
        }
    }

    /**
     * 子树里有用的那点文字，最多 [DUMP_SUB_SEGMENTS] 段，跳过和主文本重复的。
     * 段之间用 ` · ` 分隔——歌名/歌手里本身带 `/`，用过 `/` 就分不清边界了。
     */
    private fun collectSubText(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        skip: String,
        depth: Int
    ) {
        if (depth > DUMP_SUB_MAX_DEPTH || out.size >= DUMP_SUB_SEGMENTS) return
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val text = textOf(child)
            if (text.isNotEmpty() && text != skip && !out.contains(text)) out.add(text)
            if (out.size >= DUMP_SUB_SEGMENTS) {
                child.recycle()
                return
            }
            collectSubText(child, out, skip, depth + 1)
            child.recycle()
        }
    }

    /**
     * 粗略的控件角色，各 ROM 类名不统一，只做提示用：
     * `input` 输入框、`switch:on/off` 开关、`button`、`list` 可滚、`row` 整行、
     * `icon` 没有任何文字的图形按钮、`view` 其它自绘控件。
     */
    private fun roleOf(node: AccessibilityNodeInfo, hasText: Boolean): String {
        val className = node.className?.toString().orEmpty()
        return when {
            isEditableNode(node) || className.contains("EditText") -> "input"
            isCheckableNode(node) || className.contains("Switch") ||
                className.contains("CheckBox") || className.contains("ToggleButton") ->
                if (isCheckedNode(node)) "switch:on" else "switch:off"
            isSliderNode(node) || className.contains("SeekBar") || className.contains("Slider") -> {
                val percent = sliderPercent(node)
                if (percent == null) "slider" else "slider:$percent%"
            }
            className.contains("Button") -> "button"
            isScrollableNode(node) -> "list"
            className.contains("Item") || className.contains("Layout") -> "row"
            !hasText -> "icon"
            else -> "view"
        }
    }

    /** 可用动作，用短名；API 21 以下没有 actionList，退回用 clickable 猜一个 */
    private fun actionNames(node: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return if (node.isClickable) "click" else "-"
        }
        val names = LinkedHashSet<String>()
        for (action in node.actionList.orEmpty()) {
            when (action.id) {
                AccessibilityNodeInfo.ACTION_CLICK -> names.add("click")
                AccessibilityNodeInfo.ACTION_LONG_CLICK -> names.add("long")
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> names.add("scroll+")
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> names.add("scroll-")
                AccessibilityNodeInfo.ACTION_SET_TEXT -> names.add("text")
                AccessibilityNodeInfo.ACTION_EXPAND -> names.add("expand")
                AccessibilityNodeInfo.ACTION_COLLAPSE -> names.add("collapse")
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> names.add("afocus")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                action.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
            ) {
                names.add("slide")
            }
        }
        // 能点的节点必然带 afocus，那是实现细节不是用户动作，纯噪音；
        // 只有点不了、只能靠焦点导航的（比如列表容器）才保留，那才是信息
        if (names.contains("click")) names.remove("afocus")
        return if (names.isEmpty()) "-" else names.joinToString(",")
    }


    /** 能点的判定：Clickable 一个字段不够，开关/输入框/列表/滑块都不带 CLICK */
    private fun isActionable(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable || node.isScrollable || isCheckableNode(node) ||
            isEditableNode(node) || isSliderNode(node)
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return false
        return node.actionList.orEmpty().any {
            it.id == AccessibilityNodeInfo.ACTION_CLICK || it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK
        }
    }

    /**
     * 滑块判定：支持 SET_PROGRESS 动作，或带进度范围（RangeInfo）的 SeekBar 类控件。
     * 音量条/亮度条/播放进度条本身不可点击，不专门认出来就进不了可操作清单。
     */
    private fun isSliderNode(node: AccessibilityNodeInfo): Boolean {
        if (hasSetProgressAction(node)) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) return false
        if (node.rangeInfo == null) return false
        val className = node.className?.toString().orEmpty()
        return className.contains("SeekBar") || className.contains("Slider") ||
            className.contains("RatingBar")
    }

    private fun hasSetProgressAction(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            hasAction(node, AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id)

    // 下面三个属性/方法都是 API 18+ 才有，老机器上不能直接碰
    private fun isEditableNode(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2 && node.isEditable

    private fun isPasswordNode(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2 && node.isPassword

    private fun isCheckableNode(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2 && node.isCheckable

    private fun isScrollableNode(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && node.isScrollable

    private fun isCheckedNode(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2 && node.isChecked

    private fun isVisibleToUser(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN || node.isVisibleToUser

    /**
     * 压成一行、去掉分隔符和不可见字符。
     * `|` 是字段分隔符；U+200B~200F / 202A~202E / FEFF 这些零宽和方向控制符
     * 在系统时钟、天气这类自绘界面上很常见（比如 `17‎℃‎`），进 prompt 只会干扰。
     */
    private fun clean(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (c in raw) {
            val code = c.code
            when {
                c == '|' -> sb.append('/')
                code < 0x20 -> sb.append(' ')
                code in 0x200B..0x200F || code in 0x202A..0x202E || code == 0xFEFF -> Unit
                else -> sb.append(c)
            }
        }
        return WHITESPACE.replace(sb, " ").trim()
    }

    private fun clip(text: String, max: Int): String =
        if (text.length <= max) text else text.substring(0, max) + "…"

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
        Log.d(TAG, "onServiceConnected：辅助功能已连接")
        addBackButton()
        // 开机开热点时设置页可能已经打开、事件也发完了，这里补点一次
        if (System.currentTimeMillis() < apTaskDeadline) {
            Handler(Looper.getMainLooper()).postDelayed({ handleSettings() }, 1500L)
        }
        // 辅助功能服务 开机启动
        StartupAppHelper.startAtBooted(this, accessibility = true)
        // 辅助功能会用来自动安装更新，没给「安装未知应用」的话引导去授权
        requestInstallPermissionIfNeeded()
    }

    /**
     * 辅助功能启动后，如果还没授权「安装未知应用」，打开本应用的授权页。
     * 精简系统可能没有这个设置页，打开逻辑内部已做兜底，失败只打日志不崩。
     */
    private fun requestInstallPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (MeUpdater.canInstallPackages(this)) return
        MeUpdater.log("辅助功能已启动，请允许「安装未知应用」，否则自动更新无法安装")
        Toast.makeText(this, "请允许「安装未知应用」\n否则辅助功能无法自动安装更新", Toast.LENGTH_LONG).show()
        MeUpdater.openInstallPermissionSettings(this)
    }

    /**
     * 屏幕左上角贴一个 10dp 全透明按钮，点一下返回。
     * 用 TYPE_ACCESSIBILITY_OVERLAY，不用申请悬浮窗权限；API 22 以下没有这个窗口类型，不显示。
     */
    private fun addBackButton() {
        if (backButtonView != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) {
            Log.d(TAG, "系统版本低于 5.1，不显示悬浮返回按钮")
            return
        }
        val size = (15 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val view = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                Log.d(TAG, "悬浮返回按钮被点击")
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            setOnLongClickListener {
                Log.d(TAG, "悬浮返回按钮被长按")
                performGlobalAction(GLOBAL_ACTION_RECENTS)
                true
            }
        }
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(view, params)
            backButtonView = view
            Log.d(TAG, "悬浮返回按钮已添加，尺寸 ${size}px")
        } catch (e: Exception) {
            Log.w(TAG, "添加悬浮返回按钮失败：$e")
        }
    }

    private fun removeBackButton() {
        val view = backButtonView ?: return
        backButtonView = null
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view)
        } catch (e: Exception) {
            Log.w(TAG, "移除悬浮返回按钮失败：$e")
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.d(TAG, "onUnbind：辅助功能已断开")
        instance = null
        removeBackButton()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy：辅助功能已销毁")
        instance = null
        removeBackButton()
        super.onDestroy()
    }
}
