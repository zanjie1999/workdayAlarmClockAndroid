package com.zyyme.workdayalarmclock

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.*
import android.provider.Settings
import android.support.v4.media.session.MediaSessionCompat
import android.util.Log
import android.view.KeyEvent
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.core.app.ActivityCompat
import kotlin.system.exitProcess
import androidx.core.net.toUri
import com.zyyme.workdayalarmclock.applist.AppListActivity
import com.zyyme.workdayalarmclock.settings.SettingsActivity
import com.zyyme.workdayalarmclock.camera.AmbientBrightnessController
import com.zyyme.workdayalarmclock.xiaozhi.DoubleClickGate
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiAssistant
import java.util.concurrent.atomic.AtomicBoolean


class MainActivity : AppCompatActivity() {
    companion object {
        var print2LogViewHandler: Handler? = null
        var me: MainActivity? = null
        var startService = true
        private const val MENU_EXIT = 1
        private const val OPEN_WEB = 2
        private const val OPEN_CLOCK = 3
        private const val OPEN_APPLIST = 4
        private const val OPEN_DESK = 5
        private const val OPEN_PLAYLIST = 6
        private const val MENU_CHECK_UPDATE = 7
        private const val OPEN_HELP = 8
        private const val MENU_SETTINGS = 9
        private const val LOG_REFRESH_DELAY_MILLIS = 250L
        private const val DPAD_CENTER_LONG_PRESS_DELAY_MS = 900L
    }

    var mediaSessionCompat: MediaSessionCompat? = null
    var mediaComponentName: ComponentName? = null
    var isActivityVisible = false
    @Volatile var isActivityStarted = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val logRefreshPending = AtomicBoolean(false)
    private lateinit var logView: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var playButton: ImageView
    private lateinit var qrOverlay: FrameLayout
    private lateinit var mainQrView: PlaylistEmptyView
    private var toolbarTouchX = 0f
    private var toolbarTouchY = 0f
    private var settingsPopupMenu: PopupMenu? = null
    private var dpadPassthrough = false
    private var dpadCenterLongPressTriggered = false
    private val dpadCenterLongPressRunnable = Runnable {
        if (dpadPassthrough || dpadCenterLongPressTriggered) return@Runnable
        dpadCenterLongPressTriggered = true
        dpadPassthrough = true
        // 进菜单就别再挂着双击/待执行单击的状态
        xiaozhiClickGate.reset()
        pendingCenterClickRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCenterClickRunnable = null
        showSettingsMenu(findViewById(R.id.iconMenu))
    }

    // 小智：DPAD Center 双击唤醒（长按仍是设置菜单）；菜单打开时不参与
    private val xiaozhiClickGate = DoubleClickGate(300L)
    private var xiaozhiPressConsumed = false
    private var pendingCenterClickRunnable: Runnable? = null

    private val scrollLogToBottom = Runnable {
        if (isActivityVisible && ::logScrollView.isInitialized) {
            logScrollView.fullScroll(ScrollView.FOCUS_DOWN)
        }
    }

    private val refreshLogView = Runnable {
        // 控制台更新节流
        logRefreshPending.set(false)
        if (!isActivityVisible || !::logView.isInitialized) return@Runnable

        val latestLog = synchronized(MeService.logBuilder) {
            MeService.logBuilder.toString()
        }
        if (logView.text.toString() != latestLog) {
            logView.text = latestLog
            logScrollView.removeCallbacks(scrollLogToBottom)
            logScrollView.post(scrollLogToBottom)
        }
    }

    // 时钟模式
    var useClockMode = false


    override fun onResume() {
        super.onResume()
        // 界面起来了，进程变成 TOP，这时候才能把服务转回前台
        MeService.me?.restoreForeground()
        // NEXTWAKE 闹钟可能被系统清掉，每次恢复都补一次唤醒检查，Go 会去重并重新下发
        MeService.me?.requestNextWakeRefresh()
        // 设置页里可能改过时钟模式/无屏模式，回到主界面时重算一次
        useClockMode = MeSettings.isEnabled(this, MeSettings.KEY_CLOCK) &&
                !MeSettings.isEnabled(this, MeSettings.KEY_NO_SCREEN)
        AmbientBrightnessController.applyLatestTo(window)
        isActivityVisible = true
        updatePlaybackButton(MeService.me?.shouldShowPauseIcon() == true)
        show2LogView()
        // 授权「安装未知应用」后回到前台继续安装
        MeUpdater.resumePendingInstall(this)
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
    }

    override fun onPause() {
        super.onPause()
        isActivityVisible = false
        mainHandler.removeCallbacks(refreshLogView)
        logRefreshPending.set(false)
        if (::logScrollView.isInitialized) {
            logScrollView.removeCallbacks(scrollLogToBottom)
        }
    }

    override fun onStop() {
        isActivityStarted = false
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        me = this
        UnsafeHttps.install()
        MeSettings.ensureFlagsLoaded(this)
        useClockMode = MeSettings.isEnabled(this, MeSettings.KEY_CLOCK) &&
                !MeSettings.isEnabled(this, MeSettings.KEY_NO_SCREEN)

        // am start -n com.zyyme.workdayalarmclock/.MainActivity -d http://...
        val amUrl = getIntent().getDataString();
        if (amUrl != null) {
            startService = false
            if (MeService.me == null) {
                startService(Intent(this, MeService::class.java))
            } else {
                print2LogView("服务已经在运行了")
            }
            print2LogView("收到外部播放链接 将不启动服务 放完自动退出\n" + amUrl)
            Thread(Runnable {
                while (MeService.me == null) {
                    print2LogView("等待服务启动...")
                    Thread.sleep(1000)
                }
                MeService.me!!.playUrl(amUrl!!, true)
            }).start()
            return
        }

        // 启动服务 如果Activity不是重载的话
        if (MeService.me == null) {
            startService(Intent(this, MeService::class.java))
            if (useClockMode) {
                // 初次启动，切换到时钟模式 有clock文件的也切换      亮色主题（闹钟屏幕出线白色没那么明显）
                MeSettings.applyClockTheme(this)
                val intent = MeSettings.createClockIntent(this)
                intent.putExtra("clockMode", true)
                startActivity(intent)
            }
        }

        // 换一下循序，避免时钟模式设备多次渲染
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setSupportActionBar(findViewById(R.id.toolbar));
        logView = findViewById(R.id.logView)
        logScrollView = findViewById(R.id.scrollView)
        qrOverlay = findViewById(R.id.qr_overlay)
        mainQrView = findViewById(R.id.main_qr)
        mainQrView.setHintColor(0xCCFFFFFF.toInt())
        qrOverlay.setOnClickListener {
            qrOverlay.visibility = View.GONE
            mainQrView.setQrVisible(false)
        }

        // 存储空间权限 Android11
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            Toast.makeText(this,"请允许权限\n用于本地音乐播放", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:$packageName".toUri()))
        } else if (Build.VERSION.SDK_INT < 30 && ActivityCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE ) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this,"请允许权限\n用于本地音乐播放", Toast.LENGTH_LONG).show()
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 101)
        }

        // 电池优化白名单：不关的话 Doze 会挂起后台网络、推迟闹钟
        if (savedInstanceState == null) {
            requestIgnoreBatteryOptimizationsIfNeeded()
        }

        // 检测到 su 文件就申请一次 root 授权（授权成功才会自动静默更新）
        // 授权成功就不打扰，只有被拒绝（su 返回非 0 或超时）时才提示
        if (MeSettings.zyymetip && MeUpdater.hasSuBinary()) {
            Thread {
                if (!MeUpdater.requestRootPermission()) {
                    runOnUiThread {
                        if (!isFinishing) {
                            Toast.makeText(
                                applicationContext,
                                "授予ROOT权限可以自动安装更新",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }.start()
        }

        // 检查二进制文件更新  lib不可写入 写入了重启也会恢复 于是没有热更新了
//        try {
//            val updateFile = File(Environment.getExternalStorageDirectory().absolutePath + "/libWorkdayAlarmClock.so")
//            if (updateFile.exists()) {
//                print2LogView("找到 /sdcard/libWorkdayAlarmClock.so 开始更新")
//                val libdir = File(applicationInfo.nativeLibraryDir)
//                if (!libdir.exists()) {
//                    libdir.mkdirs()
//                }
//                val inputStream: InputStream = FileInputStream(updateFile)
//                val outputFile = File(libdir, "libWorkdayAlarmClock.so")
//                val outputStream: OutputStream = FileOutputStream(outputFile)
//                val buffer = ByteArray(1024)
//                var length: Int
//                while (inputStream.read(buffer).also { length = it } > 0) {
//                    outputStream.write(buffer, 0, length)
//                }
//                outputStream.close()
//                inputStream.close()
//                print2LogView("更新完成")
//            } else {
//                print2LogView("没有找到 /sdcard/libWorkdayAlarmClock.so 不更新")
//            }
//        } catch (e: IOException) {
//            e.printStackTrace()
//            print2LogView(e.toString())
//        }

        // Shell输入框
        findViewById<EditText>(R.id.shellInput).setOnEditorActionListener { _, actionId, keyEvent ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_NULL ||
                (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN && (keyEvent.keyCode == KeyEvent.KEYCODE_ENTER || keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER))) {
                shellOnEnter()
                true
            } else {
                Log.d("shellInputEditText", "actionId: $actionId keyEvent: $keyEvent")
            }
            false
        }

        print2LogViewHandler = Handler(Looper.getMainLooper()) { msg ->
            print2LogView(msg.obj as String)
            true
        }

//        mediaButtonReceiverInit()

        // toolbar的控制按钮
        findViewById<ImageView>(R.id.iconPrev).setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
        playButton = findViewById(R.id.iconPlay)
        playButton.setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }
        findViewById<ImageView>(R.id.iconNext).setOnClickListener {
            MeService.me?.keyHandleAction(2147483645)
        }
        findViewById<ImageView>(R.id.iconStop).setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_STOP)
        }
        findViewById<ImageView>(R.id.iconForward).setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        }
        val menuIcon = findViewById<ImageView>(R.id.iconMenu)
        menuIcon.setOnClickListener {
            showSettingsMenu(menuIcon)
        }
        // Build the menu after the initial layout instead of doing all setup on the first click.
        menuIcon.post {
            if (!isFinishing) getOrCreateSettingsMenu(menuIcon)
        }
        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        toolbar.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                toolbarTouchX = event.x
                toolbarTouchY = event.y
            }
            false
        }
        toolbar.setOnClickListener {
            val touchedX = toolbarTouchX
            val touchedY = toolbarTouchY
            toolbarTouchX = 0f
            toolbarTouchY = 0f
            // 只有左下角 IP 地址那一块显示二维码，其余区域都打开时钟
            if (touchedY >= toolbar.height / 2f && touchedX <= qrZoneRight(toolbar)) {
                mainQrView.setQrVisible(true)
                qrOverlay.visibility = View.VISIBLE
            } else {
                val intent = MeSettings.createClockIntent(this)
                startActivity(intent)
            }
        }
        toolbar.setOnLongClickListener {
            val intent = Intent(this, AppListActivity::class.java)
            startActivity(intent)
            true
        }
        toolbar.post {
            // 稍微晚点，等等MeService
            toolbar.subtitle = MeService.me?.getIp() + "咩咩"

            // 总有人不看文档
            if (MeSettings.zyymetip) {
                Toast.makeText(this, "在哔哩哔哩/公众号关注 郑羊羊 查看使用教程", Toast.LENGTH_LONG).show()
                Toast.makeText(this, "免费开源，禁止商用，如为购买所得，请举报退款", Toast.LENGTH_LONG).show()
                Toast.makeText(this, "访问：" + MeService.consoleHostUrl(), Toast.LENGTH_LONG).show()
                MeSettings.zyymetip = false
            }
            if (MeSettings.zyymetip(this,"main")) {
                listOf(
                    "点击 右上角箭头 显示菜单 设置在里面",
                    "点击 左上角IP地址 显示Web后台二维码",
                    "Web后台 有更多详细设置",
                    "点击 顶部空白区域 进入时钟模式",
                    "长按 顶部空白区域 打开应用列表",
                    "更多操作请看 使用教程"
                ).forEach { msg ->
                    repeat(2) { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun showSettingsMenu(anchor: ImageView) {
        val popupMenu = getOrCreateSettingsMenu(anchor)
        // 主包有更新（go 发了 HASUPDATE）或者语音唤醒插件过旧，都显示「立即更新」
        popupMenu.menu.findItem(MENU_CHECK_UPDATE)?.isVisible =
            MeUpdater.hasUpdate || MeUpdater.pluginOutdated
        popupMenu.show()
    }

    private fun getOrCreateSettingsMenu(anchor: ImageView): PopupMenu {
        settingsPopupMenu?.let { return it }

        val popupMenu = PopupMenu(this, anchor)
        popupMenu.menu.add(Menu.NONE, MENU_EXIT, 0, "退出${getString(R.string.app_name)}")
        popupMenu.menu.add(Menu.NONE, MENU_CHECK_UPDATE, 1, "立即更新")
        popupMenu.menu.add(Menu.NONE, OPEN_HELP, 2, "使用教程")
        popupMenu.menu.add(Menu.NONE, OPEN_WEB, 3, "打开Web控制台")
        popupMenu.menu.add(Menu.NONE, OPEN_CLOCK, 4, "打开小屏时钟模式")
        popupMenu.menu.add(Menu.NONE, OPEN_DESK, 5, "打开大屏时钟模式")
        popupMenu.menu.add(Menu.NONE, OPEN_APPLIST, 6, "打开应用列表")
        popupMenu.menu.add(Menu.NONE, OPEN_PLAYLIST, 7, "打开播放列表")
        popupMenu.menu.add(Menu.NONE, MENU_SETTINGS, 8, "设置")

        popupMenu.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                MENU_EXIT -> {
                    exitApp()
                    true
                }
                MENU_CHECK_UPDATE -> {
                    MeUpdater.checkAndUpdate(this)
                    true
                }
                OPEN_HELP -> {
                    startActivity(Intent(this, WebActivity::class.java).apply {
                        putExtra(WebActivity.EXTRA_URL, "https://code.zyyme.com/zanjie1999/workdayAlarmClockAndroid/blob/master/README.md#%E5%8A%9F%E8%83%BD%E4%BB%8B%E7%BB%8D")
                    })
                    true
                }
                OPEN_WEB -> {
                    startActivity(Intent(this, WebActivity::class.java))
                    true
                }
                OPEN_CLOCK -> {
                    startActivity(Intent(this, ClockActivity::class.java))
                    true
                }
                OPEN_DESK -> {
                    startActivity(Intent(this, DeskActivity::class.java))
                    true
                }
                OPEN_APPLIST -> {
                    startActivity(Intent(this, AppListActivity::class.java))
                    true
                }
                OPEN_PLAYLIST -> {
                    startActivity(Intent(this, PlayListActivity::class.java))
                    true
                }
                MENU_SETTINGS -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    true
                }
                else -> false
            }
        }
        popupMenu.setOnDismissListener {
            // 长按 Center 进入菜单后，返回时恢复应用自身的按键劫持。
            dpadPassthrough = false
            dpadCenterLongPressTriggered = false
            xiaozhiClickGate.reset()
        }
        settingsPopupMenu = popupMenu
        return popupMenu
    }

    /**
     * 电池优化白名单：Doze 下系统会挂起后台网络、推迟闹钟，闹钟类应用要主动申请豁免。
     * 点了"暂不"下次启动还会提示，直到真正加入白名单。
     */
    private fun requestIgnoreBatteryOptimizationsIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return
        }
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            return
        }
        if (isFinishing) {
            return
        }
        // 总有人不看文档
        AlertDialog.Builder(this)
            .setTitle("允许后台运行")
            .setMessage("系统在息屏后会限制网络并推迟闹钟唤醒，将本应用加入电池优化白名单，闹钟和局域网访问才稳定。\n在哔哩哔哩/公众号关注 郑羊羊 查看使用教程。\n免费开源，禁止商用，如为购买所得，请举报退款！")
            .setPositiveButton("去设置") { _, _ ->
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            "package:$packageName".toUri()
                        )
                    )
                } catch (e: Exception) {
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                "package:$packageName".toUri()
                            )
                        )
                    } catch (e2: Exception) {
                        Toast.makeText(this, "打开电池优化设置失败", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("暂不", null)
            .show()
    }

    private fun exitApp() {
        Toast.makeText(this, "${this.getString(R.string.app_name)} 服务已停止", Toast.LENGTH_SHORT).show()
        onDestroy()
        // 主动退出：NEXTWAKE 一起取消，否则过一会儿又会被闹钟拉起来
        MeService.me?.let {
            it.cancelNextWakeOnDestroy = true
            it.cancelNextWakeAlarm()
            it.stopSelf()
        }
        exitProcess(0)
    }

    fun shellOnEnter() {
        val shellInput = findViewById<EditText>(R.id.shellInput)
        val cmd = shellInput.text.toString()
        shellInput.setText("")
        print2LogView("> $cmd")
        MeService.me?.send2Shell(cmd)
        shellInput.requestFocus()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(refreshLogView)
        mainHandler.removeCallbacks(dpadCenterLongPressRunnable)
        if (::logScrollView.isInitialized) {
            logScrollView.removeCallbacks(scrollLogToBottom)
        }
        settingsPopupMenu?.dismiss()
        settingsPopupMenu = null
        print2LogView("控制台退出...")
//        mediaButtonReceiverDestroy()
//        stopService(Intent(this, MeService::class.java))
//        Toast.makeText(this, "${this.getString(R.string.app_name)} 在后台运行", Toast.LENGTH_SHORT).show()
        me = null
        super.onDestroy()
    }

    /** 顶栏左下角 IP 地址（subtitle）区域的右边界，只有这块点击才显示二维码 */
    private fun qrZoneRight(toolbar: Toolbar): Float {
        val subtitle = toolbar.subtitle?.toString().orEmpty()
        if (subtitle.isNotEmpty()) {
            for (i in 0 until toolbar.childCount) {
                val child = toolbar.getChildAt(i)
                if (child is TextView && child.visibility == View.VISIBLE &&
                    child.text?.toString() == subtitle) {
                    return child.right + 16 * resources.displayMetrics.density
                }
            }
        }
        return toolbar.width / 2f
    }

    override fun onBackPressed() {
        // 默认时钟模式的设备 返回退到全屏时钟
        if (useClockMode) {
            MeSettings.applyClockTheme(this)
            val intent = MeSettings.createClockIntent(this)
            intent.putExtra("clockMode", true)
            startActivity(intent)
        } else {
            super.onBackPressed()
        }
    }

    override fun dispatchKeyEvent(keyEvent: KeyEvent?): Boolean {
        // 菜单打开时按键不劫持：原样交给系统，也别喂给双击判定
        if (dpadPassthrough) {
            if (keyEvent?.action == KeyEvent.ACTION_UP && keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                dpadCenterLongPressTriggered = false
            }
            return super.dispatchKeyEvent(keyEvent)
        }
        val xiaozhiEnabled = MeSettings.xiaozhiEnabled
        // 方便按键机操作
        if (findViewById<EditText>(R.id.shellInput).text.toString() == "") {
            when (keyEvent?.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                        // 小智启用时先判双击：第二击直接唤醒，不排菜单
                        if (keyEvent.repeatCount == 0 && xiaozhiEnabled &&
                            xiaozhiClickGate.onDown(
                                System.currentTimeMillis(),
                                true
                            ) == DoubleClickGate.DownResult.DOUBLE
                        ) {
                            mainHandler.removeCallbacks(dpadCenterLongPressRunnable)
                            dpadCenterLongPressTriggered = false
                            xiaozhiPressConsumed = true
                            print2LogView("双击 唤醒小智")
                            XiaozhiAssistant.start()
                            return true
                        }
                        if (!dpadCenterLongPressTriggered) {
                            mainHandler.postDelayed(
                                dpadCenterLongPressRunnable,
                                DPAD_CENTER_LONG_PRESS_DELAY_MS
                            )
                        }
                        return true
                    }
                    if (MeService.me?.keyHandle(keyEvent.keyCode, true, keyEvent.repeatCount) == true) {
                        return true
                    }
                }
                KeyEvent.ACTION_UP -> {
                    if (keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                        if (xiaozhiPressConsumed) {
                            xiaozhiPressConsumed = false
                            return true
                        }
                        mainHandler.removeCallbacks(dpadCenterLongPressRunnable)
                        val wasLongPress = dpadCenterLongPressTriggered
                        dpadCenterLongPressTriggered = false
                        if (wasLongPress) return true
                        if (xiaozhiEnabled) {
                            // 启用双击后单击要等一个双击窗口，确认不是双击再执行
                            when (xiaozhiClickGate.onUp(System.currentTimeMillis(), true, false)) {
                                DoubleClickGate.UpResult.DEFER -> {
                                    val runnable = Runnable {
                                        pendingCenterClickRunnable = null
                                        if (xiaozhiClickGate.consumeSingle()) {
                                            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_DPAD_CENTER)
                                        }
                                    }
                                    pendingCenterClickRunnable = runnable
                                    mainHandler.postDelayed(runnable, 300L)
                                    return true
                                }
                                else -> return true
                            }
                        }
                        if (MeService.me?.keyHandleAction(KeyEvent.KEYCODE_DPAD_CENTER) == true) {
                            return true
                        }
                    } else if (keyEvent.keyCode == KeyEvent.KEYCODE_CALL) {
                        exitApp()
                    } else if (MeService.me?.keyHandle(keyEvent.keyCode, false, keyEvent.repeatCount) == true) {
                        return true
                    }
                }
            }
        } else if (keyEvent?.action == KeyEvent.ACTION_UP && keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            // 多亲这个系统不知道怎么回事不会调用setOnEditorActionListener
            shellOnEnter()
        }
        return super.dispatchKeyEvent(keyEvent)
    }

    /**
     * 将日志打印到logView
     */
    fun print2LogView(s:String) {
        MeService.me?.print2LogView(s)
    }

    fun show2LogView() {
        if (isActivityVisible && logRefreshPending.compareAndSet(false, true)) {
            mainHandler.postDelayed(refreshLogView, LOG_REFRESH_DELAY_MILLIS)
        }
    }

    fun updatePlaybackButton(showPause: Boolean) {
        runOnUiThread {
            if (::playButton.isInitialized) {
                playButton.isSelected = showPause
                playButton.contentDescription = if (showPause) "暂停" else "播放"
            }
        }
    }

    /**
     * 初始化媒体按键监听
     * 是的，除了写个监听器还要超麻烦的初始化
     */
    private fun mediaButtonReceiverInit() {
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        mediaComponentName = ComponentName(packageName, MeMediaButtonReceiver::class.java.name).apply {
            packageManager.setComponentEnabledSetting(
                this,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP
            )
            // Android 5.0
            if (Build.VERSION.SDK_INT >= 21) {
                mediaSessionCompat =
                    MediaSessionCompat(this@MainActivity, "WorkdayAlarmClock", this, null).apply {
                        //指明支持的按键信息类型
                        setFlags(
                            MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
                        )

                        setCallback(object : MediaSessionCompat.Callback() {
                            override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
                                MeMediaButtonReceiver().onReceive(this@MainActivity, mediaButtonEvent)
                                return true
                            }
                        }, Handler(Looper.getMainLooper()))
                        isActive = true
                    }

            } else {
                audioManager.registerMediaButtonEventReceiver(this)
            }
        }

    }

    /**
     * 销毁媒体按键监听
     */
    private fun mediaButtonReceiverDestroy() {
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        // Android 5.0
        if (Build.VERSION.SDK_INT >= 21) {
            mediaSessionCompat?.let {
                it.setCallback(null)
                it.release()
            }
        } else {
            mediaComponentName?.let {
                audioManager.unregisterMediaButtonEventReceiver(it)
            }

        }
    }

}
