package com.zyyme.workdayalarmclock

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class MeAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 窗口切换
        if (event == null) return
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            Log.d("MeAccessibilityService", "包名：${event.packageName}类名：${event.className}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
                if (event.packageName != "com.android.settings") return
                var rootNode = rootInActiveWindow
//                if (rootNode == null) {
//                    Thread.sleep(200)
//                    rootNode = rootInActiveWindow
//                }
                if (rootNode == null) return
                else {
                    Log.d("MeAccessibilityService", "获取到根节点")
                }
                var nodes = rootNode.findAccessibilityNodeInfosByText("热点")
                if (nodes.isNotEmpty()) {
                    if (nodes.size == 1 && nodes[0].text == "热点和网络共享") {
                        nodes[0].parent.parent.parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        Thread.sleep(1000)
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        return
                    }
                    Log.d("MeAccessibilityService", "获取到子节点：${nodes.size}")
                    for (node1 in nodes) {
                        val box = node1.parent.parent
                        Log.d("MeAccessibilityService", "box：${box.childCount}")
                        if (box.childCount > 1) {
                            val node2 = node1.parent.parent.getChild(box.childCount-1)
                            Log.d("MeAccessibilityService", "node2：${node2.childCount}")
                            if (node2.childCount > 0) {
                                val node = node2.getChild(0)
                                if (node.className == "android.widget.Switch" || node.className == "android.widget.CheckBox") {
                                    Log.d("MeAccessibilityService", "找到开关")
                                    if (!node.isChecked) {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
                                            Log.d("MeAccessibilityService", "点击开关")
                                            box.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                            Thread.sleep(500)
                                            performGlobalAction(GLOBAL_ACTION_BACK)
                                            return
                                        }
                                    }
                                } else {
                                    Log.d("MeAccessibilityService", "开关的位置是" + node.className)
                                }
                            }
                        }
                    }
                }
                rootInActiveWindow ?: return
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
        // 辅助功能服务 开机启动
        StartupAppHelper.startAtBooted(this, accessibility = true)
    }
}