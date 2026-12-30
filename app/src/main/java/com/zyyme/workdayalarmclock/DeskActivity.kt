package com.zyyme.workdayalarmclock

import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.ScrollingMovementMethod
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zyyme.workdayalarmclock.applist.AppListActivity
import com.zyyme.workdayalarmclock.camera.AmbientBrightnessController
import com.zyyme.workdayalarmclock.camera.FramebufferBitmapReaper
import com.zyyme.workdayalarmclock.camera.FramebufferFrameRenderer
import com.zyyme.workdayalarmclock.camera.FramebufferVideoRenderer
import com.zyyme.workdayalarmclock.xiaozhi.DoubleClickGate
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiAssistant
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiCaption
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 大屏时钟模式
 * 触屏音箱桌面时钟模式
 */
class DeskActivity : AppCompatActivity() {
    companion object {
        @Volatile
        var me: DeskActivity? = null

        const val EXTRA_ALARM_MODE = "deskAlarmMode"

        private const val REQUEST_PICK_WALLPAPER = 201
        private const val REQUEST_CROP_WALLPAPER = 202

        private const val CONTENT_NONE = 0
        private const val CONTENT_TIME = 1
        private const val CONTENT_PLAYER = 2
        private const val LEGACY_CONTENT_LYRICS = 3
        private const val CONTENT_TODO = 4
        private const val CONTENT_PINNED_APPS = 5

        private const val LYRICS_TOP = 0
        private const val LYRICS_BOTTOM = 1
        private const val LYRICS_NONE = 2
        // 左右边缘滑动触发区 = 布局左右留白（desk_grid 的左右 padding，占屏宽 4%）
        // 取不到实际 padding 时按同一比例兜底
        private const val SIDE_GESTURE_WIDTH_RATIO = 0.04f
        // 滑过半屏高度即调满全程
        private const val SIDE_GESTURE_FULL_SWIPE_HEIGHT_RATIO = 0.5f
        private const val SIDE_GESTURE_NONE = 0
        private const val SIDE_GESTURE_BRIGHTNESS = 1
        private const val SIDE_GESTURE_VOLUME = 2
        private const val HOUR_MILLIS = 60L * 60L * 1000L
        private const val CONFIRM_LONG_PRESS_DELAY_MS = 900L

    }

    private val handler = Handler(Looper.getMainLooper())
    private val clockTicker = AlignedTicker(handler)
    private var returnPackage: String? = null
    private val fullscreenRestoreRunnable = Runnable {
        if (!isFinishing) setFullscreen()
    }
    @Volatile var isActivityStarted = false
    private val slotKeys = arrayOf(
        MeSettings.KEY_DESK_SLOT_TOP_LEFT,
        MeSettings.KEY_DESK_SLOT_TOP_RIGHT,
        MeSettings.KEY_DESK_SLOT_BOTTOM_LEFT,
        MeSettings.KEY_DESK_SLOT_BOTTOM_RIGHT
    )
    private val defaultSlots = intArrayOf(CONTENT_NONE, CONTENT_NONE, CONTENT_TIME, CONTENT_PLAYER)
    private val slotValues = defaultSlots.copyOf()
    private val baseIconDrawables = mutableMapOf<Int, Drawable>()

    private lateinit var wallpaperView: ImageView
    private lateinit var wallpaperVideoView: CenterCropVideoSurfaceView
    private var wallpaperPlayer: MediaPlayer? = null
    private var wallpaperSurfaceReady = false
    private var videoWallpaperFile: File? = null
    private lateinit var framebufferOverlay: ImageView
    private lateinit var overlayContainer: View
    private lateinit var maskView: View
    private lateinit var grid: LinearLayout
    private lateinit var timePanel: LinearLayout
    private lateinit var playerPanel: LinearLayout
    lateinit var lyricsView: TextView
    private lateinit var todoView: TextView
    private lateinit var pinnedAppsView: HorizontalScrollView
    private lateinit var pinnedAppsRow: LinearLayout
    /** 当前已经画出来的置顶应用，没变化就不重建，避免每次回到桌面都闪一下 */
    private var pinnedAppsKey: List<String>? = null
    private var pinnedAppsLoadGeneration = 0
    private lateinit var timeView: TextView
    private lateinit var dateView: TextView
    private lateinit var echoRowView: View
    private lateinit var echoView: TextView
    private lateinit var volumeControlView: View
    private lateinit var volumeIconView: ImageView
    private lateinit var volumeProgressView: SeekBar
    private lateinit var volumePercentView: TextView
    private lateinit var progressView: SeekBar
    private lateinit var positionView: TextView
    private lateinit var durationView: TextView
    private lateinit var controlsView: View
    private lateinit var progressTimesView: View
    private lateinit var prevButton: ImageButton
    private lateinit var playButton: ImageButton
    private lateinit var nextButton: ImageButton
    private lateinit var stopButton: ImageButton
    private lateinit var alarmStopButton: Button
    // 待播放列表（点 desk_echo_row 打开）
    private lateinit var queueOverlay: FrameLayout
    private lateinit var queueScrim: View
    private lateinit var queueCard: FrameLayout
    private lateinit var queueList: RecyclerView
    private lateinit var queueFooter: TextView
    private lateinit var queueEmpty: PlaylistEmptyView
    private lateinit var queueAdapter: PlayQueueAdapter
    private var queueOpen = false
    private val queueListener = object : PlayQueueStore.Listener {
        override fun onQueueChanged() = refreshQueueUi()
    }

    // 倒计时浮窗（菜单打开，点外面收起，不自动隐藏）
    private lateinit var countdownOverlay: FrameLayout
    private lateinit var countdownScrim: View
    private lateinit var countdownCard: FrameLayout
    private lateinit var countdownPanel: CountdownPanel
    private var countdownOpen = false
    private val countdownListener = object : CountdownStore.Listener {
        override fun onCountdownChanged() {
            if (countdownOpen) countdownPanel.render()
            when (CountdownStore.consumeOverlayAction()) {
                CountdownStore.OVERLAY_SHOW ->
                    if (CountdownStore.state == CountdownStore.STATE_RUNNING && !countdownOpen) {
                        openCountdown()
                    }
                CountdownStore.OVERLAY_HIDE -> closeCountdown()
            }
            // 到点时浮窗没开就弹出来（开着的由上面的 render 变成"时间到"）
            if (CountdownStore.state == CountdownStore.STATE_FINISHED && !countdownOpen) {
                openCountdown()
            }
        }
    }

    private var wallpaperBitmap: Bitmap? = null
    /** GIF 动图壁纸，交给系统的 AnimatedImageDrawable 自己逐帧播 */
    private var wallpaperAnimatedDrawable: Drawable? = null
    // 唱片封面：开启开关且当前有封面时临时替换壁纸，停播后恢复原壁纸
    private var coverActive = false
    private var coverLoading = false
    private var coverShown = false
    private var coverUrl = ""
    private var coverBitmap: Bitmap? = null
    private var coverLoadToken = 0
    private var framebufferBitmap: Bitmap? = null
    private lateinit var framebufferVideoView: FramebufferVideoSurfaceView
    private lateinit var framebufferVideoContainer: FrameLayout
    private var framebufferStreaming = false
    private val hideFramebufferControlsRunnable = Runnable {
        if (framebufferStreaming && !alarmMode) overlayContainer.visibility = View.GONE
    }
    private var pendingWallpaperUri: Uri? = null
    private val autoWallpaperDirectory = File("/sdcard/zyymeWallpaper")
    private var autoWallpaperFiles = emptyList<File>()
    private var autoWallpaperIndex = -1
    private var currentAutoWallpaper: File? = null
    private var sideGesture = SIDE_GESTURE_NONE
    private var sideGestureStartY = 0f
    private var sideGestureStartVolume = 0
    private var sideGestureStartBrightness = 0f
    private var sideGestureUseSystemBrightness = false
    private var sideGestureLastValue = -1
    private var isUserSeeking = false
    private var isUserAdjustingVolume = false
    private var systemNavigationDialogCount = 0
    private var confirmKeyDownCode = 0
    private var confirmKeyLongPressTriggered = false
    private val confirmKeyLongPressRunnable = Runnable {
        if (confirmKeyDownCode == 0 || confirmKeyLongPressTriggered) return@Runnable
        confirmKeyLongPressTriggered = true
        showDeskMenu()
    }

    // 小智：DPAD Center 双击唤醒（长按仍是菜单）
    private val xiaozhiClickGate = DoubleClickGate(300L)
    private var xiaozhiPressConsumed = false
    private var pendingCenterClickRunnable: Runnable? = null
    private val xiaozhiCaptionListener: () -> Unit = {
        handler.post {
            if (XiaozhiCaption.active && loadLyricsPosition() == LYRICS_NONE && ::echoView.isInitialized) {
                // 用户把歌词条关掉了，退化成信息条显示
                echoView.text = XiaozhiCaption.text
            } else {
                applyLyricsBarText(MeService.me?.getPlaybackPosition())
            }
        }
    }
    private var lyricsRefreshScheduled = false
    private var lyricsEnabled = false
    var alarmMode = false
    var isKeepScreenOn = false

    private var timeFormat = SimpleDateFormat("h:mm:ss", Locale.CHINA)
    private val dateFormat = SimpleDateFormat("yyyy年M月d日 EEEE", Locale.CHINA)
    private val weatherDateFormat = SimpleDateFormat("M月d日 E", Locale.CHINA)

    private val refreshRunnable = object : Runnable {
        override fun run() {
            val service = MeService.me
            val position = service?.getPlaybackPosition()
            if (lyricsEnabled && position != null) {
                applyLyricsBarText(position)
                handler.postDelayed(this, 250L)
            } else {
                lyricsRefreshScheduled = false
                applyLyricsBarText(position)
            }
        }
    }

    private fun ensureLyricsRefresh(position: Int?) {
        if (position != null && lyricsEnabled) {
            if (!lyricsRefreshScheduled) {
                lyricsRefreshScheduled = true
                handler.post(refreshRunnable)
            }
        } else {
            if (lyricsRefreshScheduled) {
                lyricsRefreshScheduled = false
                handler.removeCallbacks(refreshRunnable)
            }
            // 没有在播放时也要刷新，天气预警信息才能按“有字就显示”的逻辑显示/收起
            applyLyricsBarText(position)
        }
    }

    /**
     * 歌词条的内容：这首歌有歌词就一直走歌词（当前这句没字就空着），
     * 只有这首歌完全没有歌词时才显示天气预警信息。
     * 双语歌词在服务解析歌词文本时已经用换行拼接；单语歌词保持原样。
     */
    private fun lyricsBarText(position: Int?): String {
        if (XiaozhiCaption.active) return XiaozhiCaption.text
        val service = MeService.me ?: return ""
        if (lyricsEnabled && service.hasLyrics()) {
            return service.getCurrentLyric(position).orEmpty()
        }
        return service.weatherAlText
    }

    /**
     * 歌词条是否常驻占位：这首歌有歌词（哪怕当前这句没字），或者有天气预警信息。
     */
    private fun lyricsBarWanted(): Boolean {
        if (XiaozhiCaption.active) return true
        val service = MeService.me ?: return false
        return (lyricsEnabled && service.hasLyrics()) || service.weatherAlText.isNotEmpty()
    }

    private fun applyLyricsBarText(position: Int?) {
        val text = lyricsBarText(position)
        if (lyricsView.text.toString() != text) lyricsView.text = text
        // 常驻占位与否只看这首歌有没有歌词，跟当前这句有没有字无关，所以主动刷新一次布局
        updateLyricsLayout()
    }

    private val nonLyricsRefreshRunnable = object : Runnable {
        override fun run() {
            val now = Date()
            val service = MeService.me
            // 保留天气请求对服务启动时 writer 尚未就绪的重试；壁纸轮换由整点任务单独调度。
            service?.requestWeatherIfNeeded()
            service?.requestTodoIfNeeded()
            setTextIfChanged(timeView, timeFormat.format(now))
            val weather = service?.weatherText.orEmpty()
            val date = if (weather.isEmpty()) {
                dateFormat.format(now)
            } else {
                "${weatherDateFormat.format(now)} $weather"
            }
            setTextIfChanged(dateView, date)
            service?.lastEcho?.let {
                setTextIfChanged(echoView, it)
            }
            val position = service?.getPlaybackPosition()
            ensureLyricsRefresh(position)
            updateProgress(position, service?.getPlaybackDuration() ?: 0)
            updateVolumeControl()
            clockTicker.scheduleNext(this, 1000L)
        }
    }

    private val hourlyUpdateRunnable = object : Runnable {
        override fun run() {
            if (isActivityStarted && isScreenInteractive()) {
                MeService.me?.requestWeatherIfNeeded()
                MeService.me?.requestTodoIfNeeded()
                advanceAutoWallpaper()
            }
            scheduleHourlyUpdates()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        me = this
        super.onCreate(savedInstanceState)
        MeSettings.ensureFlagsLoaded(this)
        returnPackage = intent.getStringExtra(HomeLauncherActivity.EXTRA_RETURN_PACKAGE)

        if (MeService.me == null) {
            startService(Intent(this, MeService::class.java))
        }
        showAboveLockScreen()
        if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE &&
            MeSettings.isEnabled(this, MeSettings.KEY_LANDSCAPE)
        ) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        setFullscreen()
        setContentView(R.layout.activity_desk)
        bindViews()
        configureClockFormat()
        loadSlotSettings()
        bindActions()
        setupSideGestures()
        applyMask()
        applyTextStyle()
        lyricsEnabled = MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)

        grid.post {
            sizePanels()
            applyConfiguredLayout()
            loadWallpaper()
            handleIntent(intent)

            // 计算一下实际的宽和高存起来
            val content = findViewById<View>(android.R.id.content)
            MeService.me?.fbinfoX = content.width
            MeService.me?.fbinfoY = content.height

            // 总有人不看文档
            if (MeSettings.zyymetip) {
                Toast.makeText(this, "在哔哩哔哩/公众号关注 郑羊羊 查看使用教程", Toast.LENGTH_LONG).show()
                Toast.makeText(this, "免费开源，禁止商用，如为购买所得，请举报退款", Toast.LENGTH_LONG).show()
                Toast.makeText(this, "访问：" + MeService.consoleHostUrl(), Toast.LENGTH_LONG).show()
                MeSettings.zyymetip = false
            }
            if (MeSettings.zyymetip(this,"desk")) {
                listOf(
                    "点击右下角 歌曲名称 显示播放列表",
                    "单击中间空白 唤醒小智AI",
                    "长按中间空白 显示菜单",
                    "双击中间空白 熄屏",
                    "在屏幕两侧边缘 上下滑动 调节亮度和音量",
                    "更多操作请看 使用教程"
                ).forEach { msg ->
                    repeat(2) { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                }
            }
        }
        handler.post(nonLyricsRefreshRunnable)
        scheduleHourlyUpdates()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            returnPackage = intent.getStringExtra(HomeLauncherActivity.EXTRA_RETURN_PACKAGE)
            grid.post { handleIntent(intent) }
        }
        restoreFullscreenAfterTransition()
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        startVideoWallpaper()
        startWallpaperAnimation()
        syncSongCoverDisplay()
        setFramebufferStreaming(FramebufferFrameRenderer.isStreaming())
        FramebufferFrameRenderer.requestLatestFrame()
        CountdownStore.ensureLoaded(this)
        CountdownStore.addListener(countdownListener)
        // 小智刚设了倒计时但当时不在这个界面：回来时把浮窗补出来
        if (CountdownStore.consumeOverlayAction() == CountdownStore.OVERLAY_SHOW &&
            CountdownStore.state == CountdownStore.STATE_RUNNING && !countdownOpen
        ) {
            openCountdown()
        }
        // 到点那会儿不在这个界面：回来时把"时间到"补出来
        if (CountdownStore.state == CountdownStore.STATE_FINISHED && !countdownOpen) {
            openCountdown()
        }
    }

    override fun onStop() {
        isActivityStarted = false
        CountdownStore.removeListener(countdownListener)
        closeCountdown()
        closePlayQueue()
        stopWallpaperAnimation()
        releaseWallpaperPlayer()
        super.onStop()
    }

    // ---------------- 待播放列表 ----------------

    private fun openPlayQueue() {
        if (!::queueOverlay.isInitialized || queueOpen) return
        closeCountdown()
        queueOpen = true
        // 靠右下浮出，按屏幕收一下尺寸，小屏不至于占满
        val root = findViewById<View>(R.id.desk_root)
        val w = root.width
        val h = root.height
        if (w > 0 && h > 0) {
            val density = resources.displayMetrics.density
            val lp = queueCard.layoutParams
            lp.width = minOf((360 * density).toInt(), (w * 0.45f).toInt())
            lp.height = minOf((320 * density).toInt(), (h * 0.7f).toInt())
            queueCard.layoutParams = lp
        }
        queueOverlay.visibility = View.VISIBLE
        PlayQueueStore.addListener(queueListener)
        refreshQueueUi()
        PlayQueueStore.setActive(true)
    }

    private fun closePlayQueue() {
        if (!::queueOverlay.isInitialized || !queueOpen) return
        queueOpen = false
        queueOverlay.visibility = View.GONE
        PlayQueueStore.removeListener(queueListener)
        PlayQueueStore.setActive(false)
    }

    // ---------------- 倒计时浮窗 ----------------

    private fun openCountdown() {
        if (!::countdownOverlay.isInitialized || countdownOpen) return
        closePlayQueue()
        countdownOpen = true
        // 按通用浮窗标准绘制，和 Clock 播放控件一套尺寸与边距
        val root = findViewById<View>(R.id.desk_root)
        val w = root.width
        val h = root.height
        if (w > 0 && h > 0) {
            val density = resources.displayMetrics.density
            val metrics = OverlayPanelSpec.measure(w, h, density, false)
            val lp = countdownCard.layoutParams
            lp.width = metrics.panelWidth
            lp.height = metrics.panelHeight
            countdownCard.layoutParams = lp
            val hPad = OverlayPanelSpec.horizontalPadding(metrics, false)
            val vPad = OverlayPanelSpec.verticalPadding(metrics, false)
            findViewById<View>(R.id.desk_countdown_panel).setPadding(hPad, vPad, hPad, vPad)
        }
        countdownOverlay.visibility = View.VISIBLE
        countdownPanel.attach()
    }

    /** 收起只是隐藏，倒计时状态不动、继续跑 */
    private fun closeCountdown() {
        if (!::countdownOverlay.isInitialized || !countdownOpen) return
        countdownOpen = false
        countdownOverlay.visibility = View.GONE
        countdownPanel.detach()
    }

    private fun refreshQueueUi() {
        if (!::queueAdapter.isInitialized) return
        val items = PlayQueueStore.items()
        queueAdapter.submit(items, PlayQueueStore.first)
        val loading = PlayQueueStore.loading
        val text = if (loading) "加载中…" else ""
        if (queueFooter.text.toString() != text) queueFooter.text = text
        val visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (queueFooter.visibility != visibility) queueFooter.visibility = visibility
        queueEmpty.setEmptyVisible(!loading && items.isEmpty())
    }

    override fun onResume() {
        super.onResume()
        MeService.me?.restoreForeground()
        // NEXTWAKE 闹钟可能被系统清掉，每次恢复都补一次唤醒检查，Go 会去重并重新下发。
        // 闹钟响铃拉起这个界面时不能再补，否则可能重复触发响铃
        val alarmLaunch = alarmMode || intent.getBooleanExtra(EXTRA_ALARM_MODE, false)
        if (!alarmLaunch) MeService.me?.requestNextWakeRefresh()
        lyricsEnabled = MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)
        syncSongCoverDisplay()
        todoView.text = MeService.me?.todoText.orEmpty()
        configureClockFormat()
        loadSlotSettings()
        applyMask()
        applyTextStyle()
        // 从应用列表回来时置顶可能变了
        refreshPinnedApps()
        updatePlaybackButton(MeService.me?.shouldShowPauseIcon() == true)
        grid.post {
            sizePanels()
            applyConfiguredLayout()
            if (alarmMode) showAlarmControls(true)
        }
        MeService.me?.syncLyricsSetting()
        MeService.me?.requestWeatherIfNeeded()
        MeService.me?.requestTodoIfNeeded()
        scheduleHourlyUpdates()
        applyDefaultKeepScreenOn()
        restoreFullscreenAfterTransition()
        AmbientBrightnessController.applyLatestTo(window)
        XiaozhiCaption.addListener(xiaozhiCaptionListener)
        if (XiaozhiCaption.active) xiaozhiCaptionListener.invoke()
    }

    fun showEcho(message: String) {
        runOnUiThread {
            if (::echoView.isInitialized) echoView.text = message
        }
    }

    /**
     * 天气预警信息变了，歌词条要重新按“有字就显示”的逻辑展开或收起。
     */
    fun refreshLyricsBar() {
        runOnUiThread {
            if (!::lyricsView.isInitialized) return@runOnUiThread
            applyLyricsBarText(MeService.me?.getPlaybackPosition())
        }
    }

    fun updateTodoText(message: String) {
        runOnUiThread {
            if (::todoView.isInitialized && todoView.text.toString() != message) {
                todoView.text = message
                todoView.scrollTo(0, 0)
            }
        }
    }

    private fun bindViews() {
        wallpaperView = findViewById(R.id.desk_wallpaper)
        wallpaperVideoView = findViewById(R.id.desk_wallpaper_video)
        wallpaperVideoView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                wallpaperSurfaceReady = true
                startVideoWallpaper()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                wallpaperSurfaceReady = false
                releaseWallpaperPlayer()
            }
        })
        framebufferOverlay = findViewById(R.id.desk_framebuffer)
        framebufferVideoContainer = findViewById(R.id.desk_framebuffer_video)
        framebufferVideoView = findViewById(R.id.desk_framebuffer_texture)
        setupFramebufferVideoView()
        overlayContainer = findViewById(R.id.desk_overlay_container)
        maskView = findViewById(R.id.desk_mask)
        grid = findViewById(R.id.desk_grid)
        timePanel = findViewById(R.id.desk_time_panel)
        playerPanel = findViewById(R.id.desk_player_panel)
        lyricsView = findViewById(R.id.desk_lyrics)
        todoView = findViewById(R.id.desk_todo)
        todoView.movementMethod = ScrollingMovementMethod()
        pinnedAppsView = findViewById(R.id.desk_pinned_apps)
        pinnedAppsRow = findViewById(R.id.desk_pinned_apps_row)
        // 确认键在 desk 上是播放控制，图标只走触摸，不参与按键焦点（滚动容器默认会抢焦点，只能在代码里关）
        pinnedAppsView.isFocusable = false
        lyricsView.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateLyricsLayout()
            }
        })
        timeView = findViewById(R.id.desk_time)
        dateView = findViewById(R.id.desk_date)
        echoRowView = findViewById(R.id.desk_echo_row)
        echoView = findViewById(R.id.desk_echo)
        volumeControlView = findViewById(R.id.desk_volume_control)
        volumeIconView = findViewById(R.id.desk_volume_icon)
        volumeProgressView = findViewById(R.id.desk_volume_progress)
        volumePercentView = findViewById(R.id.desk_volume_percent)
        progressView = findViewById(R.id.desk_progress)
        positionView = findViewById(R.id.desk_position)
        durationView = findViewById(R.id.desk_duration)
        controlsView = findViewById(R.id.desk_controls)
        progressTimesView = findViewById(R.id.desk_progress_times)
        prevButton = findViewById(R.id.desk_prev)
        playButton = findViewById(R.id.desk_play)
        nextButton = findViewById(R.id.desk_next)
        stopButton = findViewById(R.id.desk_stop)
        alarmStopButton = findViewById(R.id.desk_alarm_stop)
        queueOverlay = findViewById(R.id.desk_queue_overlay)
        queueScrim = findViewById(R.id.desk_queue_scrim)
        queueCard = findViewById(R.id.desk_queue_card)
        queueList = findViewById(R.id.desk_queue_list)
        queueFooter = findViewById(R.id.desk_queue_footer)
        queueEmpty = findViewById(R.id.desk_queue_empty)
        queueEmpty.setHintColor(0x99FFFFFF.toInt())
        queueList.layoutManager = LinearLayoutManager(this)
        queueAdapter = PlayQueueAdapter { item ->
            PlayQueueStore.jump(item.index)
            queueList.scrollToPosition(0)
        }
        queueList.adapter = queueAdapter
        queueList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && !recyclerView.canScrollVertically(1)) PlayQueueStore.loadMore()
            }
        })
        queueScrim.setOnClickListener { closePlayQueue() }

        countdownOverlay = findViewById(R.id.desk_countdown_overlay)
        countdownScrim = findViewById(R.id.desk_countdown_scrim)
        countdownCard = findViewById(R.id.desk_countdown_card)
        countdownPanel = CountdownPanel(this, findViewById(R.id.desk_countdown_panel)) { closeCountdown() }
        countdownScrim.setOnClickListener { closeCountdown() }
        countdownOverlay.setOnClickListener { closeCountdown() }
        countdownCard.setOnClickListener { }
    }

    private fun bindActions() {
        framebufferOverlay.setOnClickListener {
            showFramebufferControlsForTenSeconds()
        }
        prevButton.setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
        playButton.setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }
        nextButton.setOnClickListener {
            MeService.me?.keyHandleAction(2147483645)
        }
        stopButton.setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_STOP)
        }
        alarmStopButton.setOnClickListener {
            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_MEDIA_STOP)
            showAlarmControls(false)
        }
        echoRowView.setOnClickListener { openPlayQueue() }

        progressView.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) positionView.text = formatMusicTime(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                MeService.me?.seekPlaybackTo(seekBar?.progress ?: 0)
                isUserSeeking = false
            }
        })
        progressTimesView.setOnTouchListener { _, event -> forwardTouchToProgress(event) }
        progressView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            progressView.post { alignProgressTimesToTrack() }
        }
        progressView.post { alignProgressTimesToTrack() }

        volumeProgressView.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    volumePercentView.text = "$progress%"
                    setMediaVolumePercent(progress)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserAdjustingVolume = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserAdjustingVolume = false
                updateVolumeControl()
            }
        })
        volumeControlView.setOnTouchListener { _, event -> forwardTouchToVolume(event) }
        updateVolumeControl()

        todoView.setOnClickListener {
            todoView.text = "正在刷新..."
            todoView.scrollTo(0, 0)
            MeService.me?.refreshTodoNow()
        }

        val longClickListener = View.OnLongClickListener {
            showDeskMenu()
            true
        }
        val menuTrigger = findViewById<View>(R.id.desk_menu_trigger)
        val menuGestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            /**
             * 单击屏幕中间这块空白区：小智启用时开始对话（会话中则是打断重听）。
             *
             * 用 onSingleTapConfirmed 而不是 onSingleTapUp：后者在双击的第一下也会先回调，
             * 会和下面的"双击锁屏"打架（锁屏前顺手唤醒一次小智）。
             * 代价是单击要等双击超时（约 300ms）才生效，正好和硬件键那套一致。
             */
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val handled = XiaozhiAssistant.smartToggle()
                if (handled) MeService.me?.print2LogView("单击触发区 唤醒小智")
                return handled
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                lockScreenIfPermitted()
                return true
            }
        })
        menuTrigger.setOnLongClickListener(longClickListener)
        menuTrigger.setOnTouchListener { _, event ->
            menuGestureDetector.onTouchEvent(event)
            false
        }
    }

    // ---------------- 左右边缘滑动：左亮度、右音量 ----------------

    private fun setupSideGestures() {
        val root = findViewById<View>(R.id.desk_root)
        root.setOnTouchListener { view, event ->
            val width = view.width
            if (width <= 0) return@setOnTouchListener false
            val fallbackStrip = (width * SIDE_GESTURE_WIDTH_RATIO).toInt()
            val leftStrip = grid.paddingLeft.takeIf { it > 0 } ?: fallbackStrip
            val rightStrip = grid.paddingRight.takeIf { it > 0 } ?: fallbackStrip
            val side = when {
                event.x <= leftStrip -> SIDE_GESTURE_BRIGHTNESS
                event.x >= width - rightStrip -> SIDE_GESTURE_VOLUME
                else -> SIDE_GESTURE_NONE
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (side == SIDE_GESTURE_NONE) return@setOnTouchListener false
                    sideGesture = side
                    sideGestureStartY = event.y
                    sideGestureLastValue = -1
                    if (side == SIDE_GESTURE_BRIGHTNESS) {
                        beginBrightnessGesture()
                    } else {
                        sideGestureStartVolume = currentVolumePercent()
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (sideGesture == SIDE_GESTURE_NONE) return@setOnTouchListener false
                    updateSideGesture(event.y, view.height)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val handled = sideGesture != SIDE_GESTURE_NONE
                    sideGesture = SIDE_GESTURE_NONE
                    handled
                }
                else -> sideGesture != SIDE_GESTURE_NONE
            }
        }
    }

    private fun canWriteSystemBrightness(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(this)

    private fun readSystemBrightness(): Int = try {
        Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS).coerceIn(0, 255)
    } catch (_: Exception) {
        128
    }

    private fun beginBrightnessGesture() {
        sideGestureUseSystemBrightness = canWriteSystemBrightness()
        val systemBrightness = readSystemBrightness()
        sideGestureStartBrightness = if (sideGestureUseSystemBrightness) {
            clearWindowBrightnessOverride()
            systemBrightness / 255f
        } else {
            val override = window.attributes.screenBrightness
            if (override >= 0f) override else systemBrightness / 255f
        }.coerceIn(0f, 1f)
    }

    private fun clearWindowBrightnessOverride() {
        val attributes = window.attributes
        if (attributes.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
            attributes.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = attributes
        }
    }

    private fun updateSideGesture(y: Float, height: Int) {
        if (height <= 0) return
        val fullSwipe = height * SIDE_GESTURE_FULL_SWIPE_HEIGHT_RATIO
        // 相对滑动：以按下时为起点，上滑为正、下滑为负
        val fraction = (sideGestureStartY - y) / fullSwipe
        when (sideGesture) {
            SIDE_GESTURE_VOLUME -> {
                val target = (sideGestureStartVolume + fraction * 100f).roundToInt().coerceIn(0, 100)
                if (target == sideGestureLastValue) return
                sideGestureLastValue = target
                setMediaVolumePercent(target)
                updateVolumeControl()
            }
            SIDE_GESTURE_BRIGHTNESS -> {
                val target = ((sideGestureStartBrightness + fraction) * 255f).roundToInt().coerceIn(0, 255)
                if (target == sideGestureLastValue) return
                sideGestureLastValue = target
                applyGestureBrightness(target)
            }
        }
    }

    private fun applyGestureBrightness(brightness: Int) {
        if (sideGestureUseSystemBrightness) {
            val written = try {
                Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                ) && Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    brightness
                )
            } catch (_: Exception) {
                false
            }
            if (written) {
                clearWindowBrightnessOverride()
                return
            }
            // 系统拒绝写入时本次滑动回退为应用内亮度
            sideGestureUseSystemBrightness = false
        }
        val attributes = window.attributes
        attributes.screenBrightness = brightness / 255f
        window.attributes = attributes
    }

    private fun openAppList() {
        startActivity(Intent(this, AppListActivity::class.java).apply {
            putExtra(HomeLauncherActivity.EXTRA_RETURN_PACKAGE, returnPackage)
        })
    }

    private fun showDeskMenu() {
        val slotNames = arrayOf("↖左上角", "↗右上角", "↙左下角", "↘右下角")
        val slotContentNames = arrayOf("不显示", "时间日期", "播放控制", "待办事项", "置顶应用")
        val lyricsPositionNames = arrayOf("顶部", "底部", "不显示")
        val lyricsPosition = loadLyricsPosition()
        val maskEnabled = MeSettings.isEnabled(this, MeSettings.KEY_DESK_MASK)
        val lightText = MeSettings.isEnabled(this, MeSettings.KEY_DESK_LIGHT_TEXT, true)
        val keepScreenOn = MeSettings.isEnabled(this, MeSettings.KEY_DESK_KEEP_SCREEN_ON)
        val items = mutableListOf<String>()
        val countdownItemIndex = items.size
        items += "倒计时"
        val appListIndex = items.size
        items += "应用列表"
        val wallpaperIndex = items.size
        items += "设置壁纸"
        val maskItemIndex = items.size
        items += "深色遮罩：${if (maskEnabled) "开" else "关"}"
        val textColorItemIndex = items.size
        items += "文字颜色：${if (lightText) "白色" else "黑色"}"
        val keepScreenItemIndex = items.size
        items += "屏幕常亮：${if (keepScreenOn) "开" else "关"}"
        val lyricsPositionItemIndex = items.size
        items += "歌词/信息显示：${lyricsPositionNames[lyricsPosition]}"
        val slotItemStartIndex = items.size
        slotNames.forEachIndexed { slot, name ->
            items += "$name：${slotContentName(slotValues[slot], slotContentNames)}"
        }
        val noSecondsItemIndex = items.size
        items += "时钟不显示秒：${if (MeSettings.isEnabled(this, MeSettings.KEY_TSS)) "开" else "关"}"
        val hour24ItemIndex = items.size
        items += "时钟24小时制：${if (MeSettings.isEnabled(this, MeSettings.KEY_T24)) "开" else "关"}"
        val lyricsItemIndex = items.size
        items += "显示歌词：${if (MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)) "开" else "关"}"
        val coverItemIndex = items.size
        items += "显示唱片封面：${if (MeSettings.isEnabled(this, MeSettings.KEY_SONG_COVER)) "开" else "关"}"
        val hasNextWallpaper = listAutoWallpaperFiles().size > 1
        val nextWallpaperItemIndex = if (hasNextWallpaper) {
            items += "下一张壁纸"
            items.size - 1
        } else {
            -1
        }
        val playlistItemIndex = items.size
        items += "我的歌单"
        val returnItemIndex = items.size
        items += "返回${FramebufferFrameRenderer.fpsText()}"

        val dialog = AlertDialog.Builder(this)
            .setItems(items.toTypedArray()) { _, which ->
                when {
                    which == countdownItemIndex -> openCountdown()
                    which == appListIndex -> openAppList()
                    which == wallpaperIndex -> chooseWallpaper()
                    which == maskItemIndex -> {
                        MeSettings.setEnabled(this, MeSettings.KEY_DESK_MASK, !maskEnabled)
                        applyMask()
                    }
                    which == textColorItemIndex -> {
                        MeSettings.setEnabled(this, MeSettings.KEY_DESK_LIGHT_TEXT, !lightText)
                        applyTextStyle()
                    }
                    which == keepScreenItemIndex -> {
                        val enabled = !keepScreenOn
                        MeSettings.setEnabled(this, MeSettings.KEY_DESK_KEEP_SCREEN_ON, enabled)
                        applyKeepScreenOnState(enabled)
                    }
                    which == lyricsPositionItemIndex -> showLyricsPositionDialog(lyricsPositionNames, lyricsPosition)
                    which in slotItemStartIndex until slotItemStartIndex + slotNames.size -> {
                        val slot = which - slotItemStartIndex
                        showSlotContentDialog(slot, slotNames[slot], slotContentNames)
                    }
                    which == nextWallpaperItemIndex -> advanceAutoWallpaper()
                    which == noSecondsItemIndex -> {
                        MeSettings.setEnabled(
                            this,
                            MeSettings.KEY_TSS,
                            !MeSettings.isEnabled(this, MeSettings.KEY_TSS)
                        )
                        configureClockFormat()
                    }
                    which == hour24ItemIndex -> {
                        MeSettings.setEnabled(
                            this,
                            MeSettings.KEY_T24,
                            !MeSettings.isEnabled(this, MeSettings.KEY_T24)
                        )
                        configureClockFormat()
                    }
                    which == lyricsItemIndex -> {
                        val enabled = !MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)
                        MeSettings.setEnabled(this, MeSettings.KEY_LYRICS, enabled)
                        lyricsEnabled = enabled
                        MeService.me?.syncLyricsSetting()
                        ensureLyricsRefresh(MeService.me?.getPlaybackPosition())
                    }
                    which == coverItemIndex -> {
                        val enabled = !MeSettings.isEnabled(this, MeSettings.KEY_SONG_COVER)
                        MeSettings.setEnabled(this, MeSettings.KEY_SONG_COVER, enabled)
                        MeService.me?.notifySongCoverChanged() ?: run {
                            runOnUiThread { syncSongCoverDisplay() }
                        }
                    }
                    which == playlistItemIndex -> startActivity(Intent(this, WebActivity::class.java).apply {
                        putExtra(WebActivity.EXTRA_URL, MeService.consoleLocalUrl("/playlist.html"))
                    })
                    which == returnItemIndex -> returnToMain()
                }
            }
            .create()
        dialog.setCanceledOnTouchOutside(true)
        showImmersiveDialog(dialog)
    }

    private fun showLyricsPositionDialog(positionNames: Array<String>, position: Int) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("歌词/信息显示")
            .setSingleChoiceItems(positionNames, position) { choiceDialog, selected ->
                MeSettings.setInt(this, MeSettings.KEY_DESK_LYRICS_POSITION, selected)
                applyConfiguredLayout()
                choiceDialog.dismiss()
            }
            .create()
        dialog.setCanceledOnTouchOutside(true)
        showImmersiveDialog(dialog)
    }

    private fun showSlotContentDialog(slot: Int, slotName: String, contentNames: Array<String>) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(slotName)
            .setSingleChoiceItems(contentNames, slotContentChoice(slotValues[slot])) { choiceDialog, content ->
                setSlotContent(slot, slotContentValue(content))
                choiceDialog.dismiss()
            }
            .create()
        dialog.setCanceledOnTouchOutside(true)
        showImmersiveDialog(dialog)
    }

    private fun returnToMain() {
        if (!returnPackage.isNullOrBlank()) {
            if (!HomeLauncherActivity.revealPreviousTask(this, returnPackage) &&
                !HomeLauncherActivity.returnToPreviousApp(this, returnPackage)) moveTaskToBack(true)
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
    }

    private fun setSlotContent(slot: Int, content: Int) {
        if (slot !in slotValues.indices ||
            content !in setOf(CONTENT_NONE, CONTENT_TIME, CONTENT_PLAYER, CONTENT_TODO, CONTENT_PINNED_APPS)
        ) return

        if (content != CONTENT_NONE) {
            slotValues.indices.filter { it != slot && slotValues[it] == content }
                .forEach { slotValues[it] = CONTENT_NONE }
        }
        slotValues[slot] = content
        saveSlotSettings()
        applyConfiguredLayout()
        refreshPinnedApps()
    }

    private fun loadSlotSettings() {
        slotKeys.indices.forEach { index ->
            val stored = MeSettings.getInt(this, slotKeys[index], defaultSlots[index])
            // 3 was the old four-corner "歌词" value; it is now represented by the
            // independent desk lyrics position setting.
            slotValues[index] = if (stored == LEGACY_CONTENT_LYRICS) {
                CONTENT_NONE
            } else {
                stored.coerceIn(CONTENT_NONE, CONTENT_PINNED_APPS)
            }
        }
        normalizeSlots()
    }

    private fun normalizeSlots() {
        for (content in listOf(CONTENT_TIME, CONTENT_PLAYER, CONTENT_TODO, CONTENT_PINNED_APPS)) {
            val matches = slotValues.indices.filter { slotValues[it] == content }
            matches.drop(1).forEach { slotValues[it] = CONTENT_NONE }
        }
    }

    private fun saveSlotSettings() {
        slotKeys.indices.forEach { MeSettings.setInt(this, slotKeys[it], slotValues[it]) }
    }

    private fun applyConfiguredLayout() {
        if (alarmMode) return
        removeFromParent(timePanel)
        removeFromParent(playerPanel)
        removeFromParent(lyricsView)
        removeFromParent(todoView)
        removeFromParent(pinnedAppsView)

        applyLyricsLayout()

        slotValues.forEachIndexed { slot, content ->
            when (content) {
                CONTENT_TIME -> addPanelToSlot(timePanel, slot, false, true)
                CONTENT_PLAYER -> addPanelToSlot(playerPanel, slot, true)
                CONTENT_TODO -> addPanelToSlot(todoView, slot, false)
                CONTENT_PINNED_APPS -> addPinnedAppsToSlot(slot)
            }
        }
    }

    private fun slotContentName(content: Int, names: Array<String>): String {
        return names.getOrElse(slotContentChoice(content)) { names[0] }
    }

    private fun slotContentChoice(content: Int): Int {
        return when (content) {
            CONTENT_TIME -> 1
            CONTENT_PLAYER -> 2
            CONTENT_TODO -> 3
            CONTENT_PINNED_APPS -> 4
            else -> 0
        }
    }

    private fun slotContentValue(choice: Int): Int {
        return when (choice) {
            1 -> CONTENT_TIME
            2 -> CONTENT_PLAYER
            3 -> CONTENT_TODO
            4 -> CONTENT_PINNED_APPS
            else -> CONTENT_NONE
        }
    }

    private class PinnedApp(val packageName: String, val name: String, val icon: Drawable)

    /**
     * 置顶应用小组件：大小跟着内容走（图标和名称区域是固定大小的），贴着所在的角，
     * 最宽占满这个角的格子，再多就横向滑动。
     */
    private fun addPinnedAppsToSlot(slot: Int) {
        slotFrames()[slot].addView(
            pinnedAppsView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                panelGravity(slot)
            )
        )
    }

    /**
     * 直接读应用列表的置顶记录，不另外维护一份列表。
     */
    private fun refreshPinnedApps() {
        if (CONTENT_PINNED_APPS !in slotValues) return
        val generation = ++pinnedAppsLoadGeneration
        val pinned = getSharedPreferences(StartupAppHelper.PREFS_NAME, MODE_PRIVATE)
            .getStringSet(StartupAppHelper.KEY_PINNED_APPS, emptySet())
            .orEmpty()
            .toSet()
        // 读图标比较慢，放到后台线程
        Thread {
            val apps = try {
                loadPinnedApps(pinned)
            } catch (_: Exception) {
                emptyList<PinnedApp>()
            }
            handler.post {
                if (generation == pinnedAppsLoadGeneration && !isFinishing) showPinnedApps(apps)
            }
        }.start()
    }

    private fun loadPinnedApps(pinned: Set<String>): List<PinnedApp> {
        if (pinned.isEmpty()) return emptyList()
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        // 和应用列表一样按名称排序；打开时是按包名打开的，所以同一个包只留一个入口
        return packageManager.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName in pinned }
            .map { it to it.loadLabel(packageManager).toString() }
            .sortedBy { it.second }
            .distinctBy { it.first.activityInfo.packageName }
            .map { (info, name) ->
                val icon = try {
                    info.loadIcon(packageManager)
                } catch (_: RuntimeException) {
                    packageManager.defaultActivityIcon
                }
                PinnedApp(info.activityInfo.packageName, name, icon)
            }
    }

    private fun showPinnedApps(apps: List<PinnedApp>) {
        val key = apps.map { "${it.packageName}\n${it.name}" }
        if (key == pinnedAppsKey) return
        pinnedAppsKey = key

        pinnedAppsRow.removeAllViews()
        val appListLongClickListener = View.OnLongClickListener {
            openAppList()
            true
        }
        if (apps.isEmpty()) {
            val padding = (resources.displayMetrics.density * 8f).toInt()
            pinnedAppsRow.addView(TextView(this).apply {
                text = "应用列表里还没有置顶应用"
                textSize = 14f
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(padding, padding, padding, padding)
                setOnClickListener { openAppList() }
                setOnLongClickListener(appListLongClickListener)
                isFocusable = false
            })
        } else {
            val inflater = LayoutInflater.from(this)
            apps.forEach { app ->
                val item = inflater.inflate(R.layout.item_desk_pinned_app, pinnedAppsRow, false)
                item.findViewById<ImageView>(R.id.desk_pinned_app_icon).setImageDrawable(app.icon)
                item.findViewById<TextView>(R.id.desk_pinned_app_name).text = app.name
                item.contentDescription = app.name
                item.setOnClickListener { openPinnedApp(app.packageName) }
                item.setOnLongClickListener(appListLongClickListener)
                pinnedAppsRow.addView(item)
            }
        }
        pinnedAppsView.scrollTo(0, 0)
        applyPinnedAppsTextStyle()
    }

    private fun openPinnedApp(packageName: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            Toast.makeText(this, "应用无法打开", Toast.LENGTH_SHORT).show()
            // 多半是被卸载了，重新读一遍
            refreshPinnedApps()
            return
        }
        try {
            startActivity(launchIntent)
        } catch (e: Exception) {
            Toast.makeText(this, "应用打开失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyPinnedAppsTextStyle() {
        if (!::pinnedAppsRow.isInitialized) return
        val light = MeSettings.isEnabled(this, MeSettings.KEY_DESK_LIGHT_TEXT, true)
        val color = if (light) Color.WHITE else Color.BLACK
        for (index in 0 until pinnedAppsRow.childCount) {
            val child = pinnedAppsRow.getChildAt(index)
            val label = child as? TextView
                ?: child.findViewById<TextView>(R.id.desk_pinned_app_name)
                ?: continue
            label.setTextColor(color)
            if (light) {
                label.setShadowLayer(4f, 1f, 1f, Color.argb(210, 0, 0, 0))
            } else {
                label.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            }
        }
    }

    private fun addPanelToSlot(panel: View, slot: Int, player: Boolean, alignTime: Boolean = false) {
        val width = (resources.displayMetrics.widthPixels * 0.4f).toInt()
        val heightFraction = if (player) 0.24f else 0.30f
        val height = (resources.displayMetrics.heightPixels * heightFraction).toInt()
        val horizontalGravity = if (slot % 2 == 0) Gravity.START else Gravity.END
        val gravity = panelGravity(slot)
        if (alignTime) {
            timePanel.gravity = horizontalGravity or Gravity.BOTTOM
            timeView.gravity = horizontalGravity or Gravity.BOTTOM
            dateView.gravity = horizontalGravity or Gravity.TOP
        } else if (panel === todoView) {
            todoView.gravity = horizontalGravity or (if (slot < 2) Gravity.TOP else Gravity.BOTTOM)
        }
        panel.setPadding(0, 0, 0, 0)
        slotFrames()[slot].addView(panel, FrameLayout.LayoutParams(width, height, gravity))
    }

    private fun panelGravity(slot: Int): Int {
        val horizontalGravity = if (slot % 2 == 0) Gravity.START else Gravity.END
        return horizontalGravity or (if (slot < 2) Gravity.TOP else Gravity.BOTTOM)
    }

    private fun loadLyricsPosition(): Int {
        return MeSettings.getInt(this, MeSettings.KEY_DESK_LYRICS_POSITION, LYRICS_TOP)
            .coerceIn(LYRICS_TOP, LYRICS_NONE)
    }

    private fun applyLyricsLayout() {
        val position = loadLyricsPosition()
        if (position == LYRICS_NONE) {
            lyricsView.visibility = View.GONE
            return
        }

        // 这首歌有歌词（或有天气预警信息）就常驻占位，里面有没有字按刷新逻辑来
        val wanted = lyricsBarWanted()
        val height = if (wanted) {
            (resources.displayMetrics.heightPixels * 0.1875f).toInt()
        } else {
            0
        }
        lyricsView.visibility = if (wanted) View.VISIBLE else View.GONE
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
        val index = if (position == LYRICS_TOP) 0 else grid.childCount
        grid.addView(lyricsView, index, params)
    }

    private fun updateLyricsLayout() {
        if (!::grid.isInitialized || !::lyricsView.isInitialized) return
        val wanted = lyricsBarWanted()
        val parent = lyricsView.parent
        if (parent == null) {
            if (loadLyricsPosition() != LYRICS_NONE && wanted) {
                applyConfiguredLayout()
            }
            return
        }
        if (loadLyricsPosition() == LYRICS_NONE) {
            lyricsView.visibility = View.GONE
            return
        }
        lyricsView.visibility = if (wanted) View.VISIBLE else View.GONE
        val params = lyricsView.layoutParams as? LinearLayout.LayoutParams ?: return
        val desiredHeight = if (wanted) {
            (resources.displayMetrics.heightPixels * 0.1875f).toInt()
        } else {
            0
        }
        if (params.height != desiredHeight) {
            params.height = desiredHeight
            lyricsView.layoutParams = params
        }
    }

    private fun slotFrames(): List<FrameLayout> = listOf(
        findViewById(R.id.desk_top_left),
        findViewById(R.id.desk_top_right),
        findViewById(R.id.desk_bottom_left),
        findViewById(R.id.desk_bottom_right)
    )

    private fun removeFromParent(view: View) {
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun sizePanels() {
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        grid.setPadding(
            (width * 0.04f).toInt(),
            (height * 0.0267f).toInt(),
            (width * 0.04f).toInt(),
            (height * 0.0267f).toInt()
        )
    }

    fun showAlarmControls(enabled: Boolean) {
        alarmMode = enabled
        echoRowView.visibility = if (enabled) View.GONE else View.VISIBLE
        controlsView.visibility = if (enabled) View.GONE else View.VISIBLE
        progressView.visibility = if (enabled) View.GONE else View.VISIBLE
        progressTimesView.visibility = if (enabled) View.GONE else View.VISIBLE
        alarmStopButton.visibility = if (enabled) View.VISIBLE else View.GONE

        removeFromParent(playerPanel)
        if (enabled) {
            val width = (resources.displayMetrics.widthPixels * 0.4f).toInt()
            val height = (resources.displayMetrics.heightPixels * 0.32f).toInt()
            val configuredPlayerSlot = slotValues.indexOf(CONTENT_PLAYER)
            val alarmSlot = if (configuredPlayerSlot >= 0) configuredPlayerSlot else 3
            playerPanel.setPadding(0, 0, 0, 0)
            slotFrames()[alarmSlot].addView(
                playerPanel,
                FrameLayout.LayoutParams(width, height, panelGravity(alarmSlot))
            )
        } else {
            applyConfiguredLayout()
            if (framebufferStreaming) showFramebufferControlsForTenSeconds()
        }
    }

    private fun handleIntent(source: Intent) {
        if (source.getBooleanExtra("keepOn", false)) {
            applyKeepScreenOnState(true)
        }
        if (source.getBooleanExtra(EXTRA_ALARM_MODE, false)) {
            showAlarmControls(true)
        }
    }

    private fun applyDefaultKeepScreenOn() {
        if (MeSettings.isEnabled(this, MeSettings.KEY_DESK_KEEP_SCREEN_ON)) {
            applyKeepScreenOnState(true)
        }
    }

    private fun applyKeepScreenOnState(enabled: Boolean) {
        isKeepScreenOn = enabled
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun chooseWallpaper() {
        Toast.makeText(this, "将图片或MP4视频放到内置存储的zyymeWallpaper中可每小时随机轮换", Toast.LENGTH_LONG).show()
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            Intent.ACTION_OPEN_DOCUMENT
        } else {
            Intent.ACTION_GET_CONTENT
        }
        val intent = Intent(action).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            type = "*/*"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/mp4"))
            }
        }
        startActivityForResult(intent, REQUEST_PICK_WALLPAPER)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PICK_WALLPAPER && resultCode == Activity.RESULT_OK) {
            val source = data?.data ?: return
            pendingWallpaperUri = source
            if (isMp4Wallpaper(source)) {
                saveWallpaperUri(source, isVideo = true)
            } else {
                val mimeType = contentResolver.getType(source)
                if (mimeType?.startsWith("video/") == true) {
                    Toast.makeText(this, "视频壁纸仅支持MP4格式", Toast.LENGTH_LONG).show()
                    pendingWallpaperUri = null
                    return
                }
                tryCropWallpaper(source)
            }
        } else if (requestCode == REQUEST_CROP_WALLPAPER && resultCode == Activity.RESULT_OK) {
            val cropped = File(cacheDir, "desk_crop.jpg")
            if (cropped.exists() && cropped.length() > 0L) {
                saveWallpaperFile(cropped)
            } else {
                pendingWallpaperUri?.let { saveWallpaperUri(it) }
            }
        }
    }

    private fun tryCropWallpaper(source: Uri) {
        val cropped = File(cacheDir, "desk_crop.jpg")
        if (cropped.exists()) cropped.delete()
        val output = FileProvider.getUriForFile(this, "$packageName.fileprovider", cropped)
        val cropIntent = Intent("com.android.camera.action.CROP").apply {
            setDataAndType(source, "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            putExtra("crop", "true")
            putExtra("aspectX", resources.displayMetrics.widthPixels)
            putExtra("aspectY", resources.displayMetrics.heightPixels)
            putExtra("scale", true)
            putExtra("return-data", false)
            putExtra(MediaStore.EXTRA_OUTPUT, output)
            putExtra("outputFormat", "JPEG")
        }
        val handlers = packageManager.queryIntentActivities(cropIntent, 0)
        if (handlers.isEmpty()) {
            saveWallpaperUri(source)
            return
        }
        handlers.forEach {
            grantUriPermission(
                it.activityInfo.packageName,
                output,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        try {
            startActivityForResult(cropIntent, REQUEST_CROP_WALLPAPER)
        } catch (_: Exception) {
            saveWallpaperUri(source)
        }
    }

    private fun isMp4Wallpaper(source: Uri): Boolean {
        if (contentResolver.getType(source).equals("video/mp4", ignoreCase = true)) return true
        val displayName = try {
            contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
        return (displayName ?: source.lastPathSegment).orEmpty().endsWith(".mp4", ignoreCase = true)
    }

    private fun saveWallpaperUri(source: Uri, isVideo: Boolean = false) {
        Thread {
            try {
                val target = File(filesDir, if (isVideo) "desk.mp4" else "desk.jpg")
                val temporary = File(filesDir, "${target.name}.tmp")
                val input = contentResolver.openInputStream(source)
                    ?: throw IllegalStateException("无法读取选择的壁纸")
                input.use {
                    FileOutputStream(temporary).use { output -> input.copyTo(output) }
                }
                check(temporary.renameTo(target)) { "无法保存壁纸" }
                File(filesDir, if (isVideo) "desk.jpg" else "desk.mp4").delete()
                handler.post { onWallpaperSaved() }
            } catch (e: Exception) {
                handler.post { Toast.makeText(this, "壁纸设置失败：${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun saveWallpaperFile(source: File) {
        Thread {
            try {
                val target = File(filesDir, "desk.jpg")
                source.inputStream().use { input ->
                    FileOutputStream(target).use { output -> input.copyTo(output) }
                }
                File(filesDir, "desk.mp4").delete()
                handler.post { onWallpaperSaved() }
            } catch (e: Exception) {
                handler.post { Toast.makeText(this, "壁纸设置失败：${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun onWallpaperSaved() {
        pendingWallpaperUri = null
        loadWallpaper()
        Toast.makeText(this, "壁纸已设置", Toast.LENGTH_SHORT).show()
    }

    private fun scheduleHourlyUpdates() {
        handler.removeCallbacks(hourlyUpdateRunnable)
        val remainder = System.currentTimeMillis() % HOUR_MILLIS
        val delay = (HOUR_MILLIS - remainder).coerceAtLeast(1000L)
        handler.postDelayed(hourlyUpdateRunnable, delay)
    }

    private fun isScreenInteractive(): Boolean {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            powerManager.isInteractive
        } else {
            powerManager.isScreenOn
        }
    }

    private fun listAutoWallpaperFiles(): List<File> {
        return try {
            if (!autoWallpaperDirectory.exists()) {
                autoWallpaperDirectory.mkdirs()
            }
            if (!autoWallpaperDirectory.isDirectory) {
                emptyList()
            } else {
                autoWallpaperDirectory.listFiles()
                    ?.filter { it.isFile && isAutoWallpaperFile(it) }
                    ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                    .orEmpty()
            }
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    private fun isAutoWallpaperFile(file: File): Boolean {
        // macOS 拷贝过来的 ._xxx 是元数据，不是真图
        if (file.name.startsWith("._")) return false
        return when (file.extension.lowercase(Locale.ROOT)) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "mp4" -> true
            else -> false
        }
    }

    private fun hasSameAutoWallpaperFiles(files: List<File>): Boolean {
        return files.map { it.absolutePath }.toSet() ==
                autoWallpaperFiles.map { it.absolutePath }.toSet()
    }

    private fun shuffleAutoWallpaperFiles(files: List<File>, avoid: File? = null): List<File> {
        val shuffled = files.shuffled().toMutableList()
        if (avoid != null && shuffled.size > 1 && shuffled.first().absolutePath == avoid.absolutePath) {
            shuffled[0] = shuffled[1].also { shuffled[1] = shuffled[0] }
        }
        return shuffled
    }

    private fun advanceAutoWallpaper() {
        val files = listAutoWallpaperFiles()
        if (files.isEmpty()) {
            autoWallpaperFiles = emptyList()
            autoWallpaperIndex = -1
            currentAutoWallpaper = null
            loadWallpaper()
            return
        }

        val previous = currentAutoWallpaper
        if (!hasSameAutoWallpaperFiles(files) || autoWallpaperIndex !in autoWallpaperFiles.indices) {
            autoWallpaperFiles = shuffleAutoWallpaperFiles(files, previous)
            autoWallpaperIndex = 0
        } else if (autoWallpaperIndex == autoWallpaperFiles.lastIndex) {
            autoWallpaperFiles = shuffleAutoWallpaperFiles(files, previous)
            autoWallpaperIndex = 0
        } else {
            autoWallpaperIndex++
        }
        currentAutoWallpaper = autoWallpaperFiles[autoWallpaperIndex]
        loadWallpaper()
    }

    private fun selectAutoWallpaper(): File? {
        val files = listAutoWallpaperFiles()
        if (files.isEmpty()) {
            autoWallpaperFiles = emptyList()
            autoWallpaperIndex = -1
            currentAutoWallpaper = null
            return null
        }
        if (!hasSameAutoWallpaperFiles(files) ||
            currentAutoWallpaper == null || !currentAutoWallpaper!!.isFile
        ) {
            autoWallpaperFiles = shuffleAutoWallpaperFiles(files)
            autoWallpaperIndex = 0
            currentAutoWallpaper = autoWallpaperFiles[autoWallpaperIndex]
        }
        return currentAutoWallpaper
    }

    private fun loadWallpaper() {
        if (coverActive) return
        stopWallpaperAnimation()
        wallpaperAnimatedDrawable = null
        releaseWallpaperPlayer()
        videoWallpaperFile = null
        wallpaperVideoView.visibility = View.GONE
        wallpaperView.visibility = View.VISIBLE
        val auto = selectAutoWallpaper()
        val savedVideo = File(filesDir, "desk.mp4")
        val custom = auto ?: savedVideo.takeIf { it.isFile } ?: File(filesDir, "desk.jpg")
        if (custom.extension.equals("mp4", ignoreCase = true)) {
            videoWallpaperFile = custom
            wallpaperView.setImageDrawable(null)
            wallpaperBitmap?.let { if (!it.isRecycled) it.recycle() }
            wallpaperBitmap = null
            wallpaperVideoView.visibility = if (FramebufferFrameRenderer.isStreaming()) View.GONE else View.VISIBLE
            startVideoWallpaper()
            return
        }
        loadImageWallpaper(custom, auto != null)
    }

    private fun loadImageWallpaper(custom: File, fallbackToSaved: Boolean) {
        val width = wallpaperView.width.coerceAtLeast(resources.displayMetrics.widthPixels)
        val height = wallpaperView.height.coerceAtLeast(resources.displayMetrics.heightPixels)
        // GIF 走系统的动图解码，BitmapFactory 只解第一帧所以不能用
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isGifWallpaper(custom)) {
            val animated = decodeAnimatedWallpaper(custom, width, height)
            if (animated != null) {
                showAnimatedWallpaper(animated)
                return
            }
        }
        try {
            val bitmap = decodeSampledFileSafely(custom, width, height)
                ?: if (fallbackToSaved) {
                    decodeSampledFileSafely(File(filesDir, "desk.jpg"), width, height)
                } else {
                    null
                }
                ?: decodeSampledResource(R.drawable.desk, width, height)
            if (bitmap != null) {
                val old = wallpaperBitmap
                wallpaperBitmap = bitmap
                stopWallpaperAnimation()
                wallpaperAnimatedDrawable = null
                wallpaperView.setImageBitmap(bitmap)
                if (old != null && old !== bitmap && !old.isRecycled) old.recycle()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "壁纸读取失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    internal fun onSongCoverChanged() {
        runOnUiThread {
            if (isFinishing || !::wallpaperView.isInitialized) return@runOnUiThread
            syncSongCoverDisplay()
        }
    }

    /** 开关、封面地址变化时调用：有封面就下载替换壁纸，否则恢复原壁纸 */
    private fun syncSongCoverDisplay() {
        if (isFinishing || !::wallpaperView.isInitialized) return
        if (!MeSettings.isEnabled(this, MeSettings.KEY_SONG_COVER)) {
            hideSongCover()
            return
        }
        val url = MeService.me?.songCoverUrl.orEmpty()
        if (url.isEmpty()) {
            hideSongCover()
            return
        }
        if (coverUrl == url && (coverLoading || coverBitmap != null)) return
        coverLoadToken++
        val token = coverLoadToken
        coverActive = true
        coverLoading = true
        coverUrl = url
        val maxWidth = resources.displayMetrics.widthPixels
        val maxHeight = resources.displayMetrics.heightPixels
        Thread {
            val bitmap = SongCoverLoader.load(url, maxWidth, maxHeight)
            runOnUiThread {
                if (token != coverLoadToken) {
                    bitmap?.recycle()
                    return@runOnUiThread
                }
                if (isFinishing) {
                    bitmap?.recycle()
                    return@runOnUiThread
                }
                coverLoading = false
                if (bitmap == null) {
                    coverActive = false
                    coverUrl = ""
                    hideSongCover()
                    return@runOnUiThread
                }
                showSongCover(bitmap)
            }
        }.start()
    }

    private fun showSongCover(bitmap: Bitmap) {
        stopWallpaperAnimation()
        releaseWallpaperPlayer()
        videoWallpaperFile = null
        wallpaperVideoView.visibility = View.GONE
        wallpaperAnimatedDrawable = null
        val old = coverBitmap
        coverBitmap = bitmap
        wallpaperView.setImageBitmap(bitmap)
        wallpaperView.visibility = View.VISIBLE
        coverShown = true
        val previousWallpaper = wallpaperBitmap
        if (previousWallpaper != null && previousWallpaper !== bitmap && !previousWallpaper.isRecycled) {
            previousWallpaper.recycle()
        }
        wallpaperBitmap = null
        if (old != null && old !== bitmap && !old.isRecycled) old.recycle()
    }

    private fun hideSongCover() {
        val hadCover = coverActive || coverLoading || coverShown || coverBitmap != null
        coverLoadToken++
        coverActive = false
        coverLoading = false
        coverUrl = ""
        if (!hadCover) {
            recycleCoverBitmap()
            return
        }
        coverShown = false
        loadWallpaper()
        recycleCoverBitmap()
    }

    private fun recycleCoverBitmap() {
        val old = coverBitmap ?: return
        coverBitmap = null
        if (!old.isRecycled) old.recycle()
    }

    private fun isGifWallpaper(file: File): Boolean {
        return file.extension.equals("gif", ignoreCase = true)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeAnimatedWallpaper(file: File, width: Int, height: Int): Drawable? {
        if (!file.exists() || file.length() == 0L) return null
        return try {
            ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
                val sample = calculateSampleSize(info.size.width, info.size.height, width, height)
                if (sample > 1) {
                    try {
                        decoder.setTargetSampleSize(sample)
                    } catch (_: Exception) {
                        // 这个解码器不支持采样就按原尺寸解
                    }
                }
            }
        } catch (_: Exception) {
            // 解不了就退回下面按单帧图片处理
            null
        }
    }

    private fun showAnimatedWallpaper(drawable: Drawable) {
        stopWallpaperAnimation()
        val old = wallpaperBitmap
        wallpaperBitmap = null
        wallpaperAnimatedDrawable = drawable
        wallpaperView.setImageDrawable(drawable)
        wallpaperView.visibility = View.VISIBLE
        if (old != null && !old.isRecycled) old.recycle()
        startWallpaperAnimation()
    }

    private fun startWallpaperAnimation() {
        if (!isActivityStarted) return
        (wallpaperAnimatedDrawable as? Animatable)?.start()
    }

    private fun stopWallpaperAnimation() {
        (wallpaperAnimatedDrawable as? Animatable)?.stop()
    }

    private fun startVideoWallpaper() {
        val file = videoWallpaperFile ?: return
        if (!isActivityStarted || isFinishing || FramebufferFrameRenderer.isStreaming()) return
        wallpaperVideoView.visibility = View.VISIBLE
        if (!wallpaperSurfaceReady || wallpaperPlayer != null) return
        try {
            val player = MediaPlayer()
            wallpaperPlayer = player
            player.setDisplay(wallpaperVideoView.holder)
            player.setVolume(0f, 0f)
            player.setOnVideoSizeChangedListener { _, width, height ->
                updateVideoWallpaperSize(width, height)
            }
            player.setOnPreparedListener {
                if (wallpaperPlayer === it && isActivityStarted) {
                    it.setVolume(0f, 0f)
                    updateVideoWallpaperSize(it.videoWidth, it.videoHeight)
                    it.start()
                }
            }
            // 按要求在结束时回到起点，seek 完成后继续播放。
            player.setOnCompletionListener { it.seekTo(0) }
            player.setOnSeekCompleteListener {
                if (wallpaperPlayer === it && isActivityStarted) it.start()
            }
            player.setOnErrorListener { _, _, _ ->
                onVideoWallpaperFailed()
                true
            }
            player.setDataSource(file.absolutePath)
            player.prepareAsync()
        } catch (_: Exception) {
            onVideoWallpaperFailed()
        }
    }

    private fun updateVideoWallpaperSize(videoWidth: Int, videoHeight: Int) {
        wallpaperVideoView.setVideoSize(videoWidth, videoHeight)
    }

    private fun onVideoWallpaperFailed() {
        releaseWallpaperPlayer()
        videoWallpaperFile = null
        wallpaperVideoView.visibility = View.GONE
        loadImageWallpaper(File(filesDir, "desk.jpg"), false)
        Toast.makeText(this, "视频壁纸播放失败", Toast.LENGTH_LONG).show()
    }

    private fun releaseWallpaperPlayer() {
        wallpaperPlayer?.apply {
            setOnPreparedListener(null)
            setOnCompletionListener(null)
            setOnSeekCompleteListener(null)
            setOnErrorListener(null)
            setOnVideoSizeChangedListener(null)
            release()
        }
        wallpaperPlayer = null
    }

    internal fun showFramebufferFrame(bitmap: Bitmap): Bitmap? {
        if (FramebufferVideoRenderer.isActive()) {
            if (!bitmap.isRecycled) bitmap.recycle()
            return null
        }
        if (isFinishing) {
            if (!bitmap.isRecycled) bitmap.recycle()
            return null
        }
        val previous = framebufferBitmap
        framebufferBitmap = bitmap
        framebufferOverlay.setImageBitmap(bitmap)
        framebufferOverlay.visibility = View.VISIBLE
        return previous
    }

    internal fun setFramebufferStreaming(active: Boolean) {
        framebufferStreaming = active
        handler.removeCallbacks(hideFramebufferControlsRunnable)
        if (active) {
            releaseWallpaperPlayer()
            wallpaperVideoView.visibility = View.GONE
            framebufferOverlay.visibility = View.VISIBLE
            if (FramebufferVideoRenderer.isActive()) showFramebufferVideoView()
            if (alarmMode) {
                overlayContainer.visibility = View.VISIBLE
            } else {
                showFramebufferControlsForTenSeconds()
            }
        } else {
            hideFramebufferVideoView()
            overlayContainer.visibility = View.VISIBLE
            startVideoWallpaper()
        }
    }

    private fun setupFramebufferVideoView() {
        framebufferVideoView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                FramebufferVideoRenderer.onSurfaceCreated(holder, framebufferVideoView)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                FramebufferVideoRenderer.onSurfaceDestroyed(holder, framebufferVideoView)
            }
        })
    }

    internal fun showFramebufferVideoView() {
        if (isFinishing || !::framebufferVideoContainer.isInitialized) return
        framebufferVideoContainer.visibility = View.VISIBLE
        if (framebufferVideoView.parent == null) {
            // 重新挂回容器，让 SurfaceView 重建 Surface 并在回调里挂上解码器。
            framebufferVideoContainer.addView(
                framebufferVideoView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ).apply { gravity = Gravity.CENTER }
            )
        }
        framebufferVideoView.post {
            val holder = framebufferVideoView.holder
            if (FramebufferVideoRenderer.isActive() && holder.surface.isValid) {
                FramebufferVideoRenderer.onSurfaceCreated(holder, framebufferVideoView)
            }
        }
    }

    internal fun hideFramebufferVideoView() {
        if (!::framebufferVideoContainer.isInitialized) return
        if (framebufferVideoView.parent === framebufferVideoContainer) {
            framebufferVideoContainer.removeView(framebufferVideoView)
        }
        framebufferVideoContainer.visibility = View.GONE
    }

    private fun showFramebufferControlsForTenSeconds() {
        if (!framebufferStreaming) return
        overlayContainer.visibility = View.VISIBLE
        handler.removeCallbacks(hideFramebufferControlsRunnable)
        handler.postDelayed(hideFramebufferControlsRunnable, 10_000L)
    }

    internal fun hideFramebufferFrame() {
        setFramebufferStreaming(false)
        if (::framebufferOverlay.isInitialized) {
            framebufferOverlay.setImageDrawable(null)
            framebufferOverlay.visibility = View.GONE
        }
        val previous = framebufferBitmap
        framebufferBitmap = null
        FramebufferBitmapReaper.retire(previous)
    }

    private fun decodeSampledFileSafely(file: File, width: Int, height: Int): Bitmap? {
        return if (file.exists() && file.length() > 0L) {
            try {
                decodeSampledFile(file, width, height)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }

    private fun decodeSampledFile(file: File, width: Int, height: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, width, height)
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    private fun decodeSampledResource(resourceId: Int, width: Int, height: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(resources, resourceId, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, width, height)
        }
        return BitmapFactory.decodeResource(resources, resourceId, options)
    }

    private fun calculateSampleSize(sourceWidth: Int, sourceHeight: Int, width: Int, height: Int): Int {
        var sample = 1
        while (sourceWidth / (sample * 2) >= width && sourceHeight / (sample * 2) >= height) {
            sample *= 2
        }
        return sample
    }

    private fun applyMask() {
        maskView.visibility = if (MeSettings.isEnabled(this, MeSettings.KEY_DESK_MASK)) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun applyTextStyle() {
        val light = MeSettings.isEnabled(this, MeSettings.KEY_DESK_LIGHT_TEXT, true)
        val color = if (light) Color.WHITE else Color.BLACK
        val shadow = Color.argb(210, 0, 0, 0)
        listOf(
            timeView,
            dateView,
            lyricsView,
            todoView,
            echoView,
            volumePercentView,
            positionView,
            durationView
        ).forEach {
            it.setTextColor(color)
            if (light) {
                it.setShadowLayer(4f, 1f, 1f, shadow)
            } else {
                it.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            }
        }
        volumeIconView.drawable?.mutate()?.let { icon ->
            DrawableCompat.setTint(icon, color)
            volumeIconView.setImageDrawable(icon)
        }
        listOf(
            R.id.desk_prev to prevButton,
            R.id.desk_play to playButton,
            R.id.desk_next to nextButton,
            R.id.desk_stop to stopButton
        ).forEach { (id, button) ->
            val base = baseIconDrawables.getOrPut(id) {
                button.drawable.constantState?.newDrawable()?.mutate() ?: button.drawable.mutate()
            }
            val foreground = base.constantState?.newDrawable()?.mutate() ?: base.mutate()
            DrawableCompat.setTint(foreground, color)
            if (light) {
                val shadowDrawable = base.constantState?.newDrawable()?.mutate() ?: base.mutate()
                DrawableCompat.setTint(shadowDrawable, shadow)
                val layers = LayerDrawable(arrayOf(shadowDrawable, foreground))
                val offset = (resources.displayMetrics.density * 2f).toInt().coerceAtLeast(1)
                layers.setLayerInset(0, offset, offset, 0, 0)
                button.setImageDrawable(layers)
            } else {
                button.setImageDrawable(foreground)
            }
        }
        applyProgressFillColor(color)
        applyPinnedAppsTextStyle()
        alarmStopButton.setTextColor(color)
        if (light) {
            alarmStopButton.setShadowLayer(4f, 1f, 1f, shadow)
        } else {
            alarmStopButton.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }
    }

    fun updatePlaybackButton(showPause: Boolean) {
        runOnUiThread {
            if (::playButton.isInitialized) {
                if (playButton.isSelected != showPause) {
                    playButton.isSelected = showPause
                }
                val description = if (showPause) "暂停" else "播放"
                if (playButton.contentDescription?.toString() != description) {
                    playButton.contentDescription = description
                }
            }
        }
    }

    private fun applyProgressFillColor(color: Int) {
        listOf(progressView, volumeProgressView).forEach { seekBar ->
            val drawable = (seekBar.progressDrawable?.mutate() as? LayerDrawable) ?: return@forEach
            drawable.findDrawableByLayerId(android.R.id.progress)?.let { progressLayer ->
                DrawableCompat.setTint(progressLayer, color)
            }
            seekBar.progressDrawable = drawable
        }
    }

    private fun configureClockFormat() {
        val showSeconds = !MeSettings.isEnabled(this, MeSettings.KEY_TSS)
        val hour = if (MeSettings.isEnabled(this, MeSettings.KEY_T24)) "H:mm" else "h:mm"
        timeFormat = SimpleDateFormat(if (showSeconds) "$hour:ss" else hour, Locale.CHINA)
    }

    private fun updateVolumeControl() {
        if (!::volumeControlView.isInitialized || volumeControlView.visibility != View.VISIBLE) return
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        val percent = (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max)
            .roundToInt()
            .coerceIn(0, 100)
        if (!isUserAdjustingVolume && volumeProgressView.progress != percent) {
            volumeProgressView.progress = percent
        }
        setTextIfChanged(volumePercentView, "$percent%")
    }

    private fun currentVolumePercent(): Int {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return 0
        return (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max)
            .roundToInt()
            .coerceIn(0, 100)
    }

    private fun setMediaVolumePercent(percent: Int) {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        val volume = (max * percent.coerceIn(0, 100) / 100f).roundToInt()
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
    }

    private fun forwardTouchToVolume(event: MotionEvent): Boolean {
        val forwardedEvent = MotionEvent.obtain(event)
        val sourceLocation = IntArray(2)
        val targetLocation = IntArray(2)
        volumeControlView.getLocationOnScreen(sourceLocation)
        volumeProgressView.getLocationOnScreen(targetLocation)
        forwardedEvent.offsetLocation(
            (sourceLocation[0] - targetLocation[0]).toFloat(),
            (sourceLocation[1] - targetLocation[1]).toFloat()
        )
        return try {
            volumeProgressView.dispatchTouchEvent(forwardedEvent)
        } finally {
            forwardedEvent.recycle()
        }
    }

    private fun lockScreenIfPermitted() {
        val devicePolicyManager = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val adminComponent = ComponentName(this, MeDeviceAdminReceiver::class.java)
        if (!devicePolicyManager.isAdminActive(adminComponent)) return
        try {
            devicePolicyManager.lockNow()
        } catch (_: Exception) {
            // Double-tap lock is intentionally silent when the device rejects the request.
        }
    }

    private fun forwardTouchToProgress(event: MotionEvent): Boolean {
        if (!progressView.isEnabled || progressView.max <= 0) return false

        val forwardedEvent = MotionEvent.obtain(event)
        forwardedEvent.offsetLocation(
            (progressTimesView.left - progressView.left).toFloat(),
            (progressTimesView.top - progressView.top).toFloat()
        )
        return try {
            progressView.dispatchTouchEvent(forwardedEvent)
        } finally {
            forwardedEvent.recycle()
        }
    }

    private fun alignProgressTimesToTrack() {
        val trackBounds = progressView.progressDrawable?.bounds ?: return
        val trackStart = progressView.left + progressView.paddingLeft + trackBounds.left
        val trackEnd = progressView.left + progressView.paddingLeft + trackBounds.right
        progressTimesView.setPadding(
            (trackStart - progressTimesView.left).coerceAtLeast(0),
            progressTimesView.paddingTop,
            (progressTimesView.right - trackEnd).coerceAtLeast(0),
            progressTimesView.paddingBottom
        )
    }

    private fun updateProgress(position: Int?, duration: Int) {
        if (position == null || duration <= 0) {
            if (progressView.max != 0) progressView.max = 0
            if (progressView.progress != 0) progressView.progress = 0
            if (progressView.isEnabled) progressView.isEnabled = false
            val emptyTime = formatMusicTime(0)
            setTextIfChanged(positionView, emptyTime)
            setTextIfChanged(durationView, emptyTime)
            return
        }
        if (!progressView.isEnabled) progressView.isEnabled = true
        if (progressView.max != duration) progressView.max = duration
        if (!isUserSeeking) {
            val progress = position.coerceIn(0, duration)
            if (progressView.progress != progress) progressView.progress = progress
            setTextIfChanged(positionView, formatMusicTime(position))
        }
        setTextIfChanged(durationView, formatMusicTime(duration))
    }

    private fun setTextIfChanged(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    private fun formatMusicTime(millis: Int): String {
        val totalSeconds = millis.coerceAtLeast(0) / 1000
        val hours = totalSeconds / 3600
        val minutes = totalSeconds % 3600 / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.CHINA, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.CHINA, "%d:%02d", minutes, seconds)
        }
    }

    private fun showAboveLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
    }

    private fun hideSystemBars(targetWindow: Window) {
        targetWindow.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        WindowCompat.setDecorFitsSystemWindows(targetWindow, false)
        WindowInsetsControllerCompat(targetWindow, targetWindow.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun showImmersiveDialog(dialog: AlertDialog) {
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        systemNavigationDialogCount++
        dialog.setOnDismissListener {
            systemNavigationDialogCount = (systemNavigationDialogCount - 1).coerceAtLeast(0)
            if (systemNavigationDialogCount == 0) resetConfirmKeyLongPress()
            setFullscreen()
        }
        dialog.show()
        dialog.window?.let { dialogWindow ->
            hideSystemBars(dialogWindow)
            dialogWindow.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            dialogWindow.decorView.post { hideSystemBars(dialogWindow) }
        }
    }

    private fun setFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        hideSystemBars(window)
    }

    private fun restoreFullscreenAfterTransition() {
        setFullscreen()
        window.decorView.removeCallbacks(fullscreenRestoreRunnable)
        window.decorView.post(fullscreenRestoreRunnable)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) setFullscreen()
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        if (systemNavigationDialogCount > 0) {
            return super.dispatchKeyEvent(event)
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0 && confirmKeyDownCode == 0) {
                        // 小智启用时先判双击：第二击直接唤醒，不排菜单也不排队单击
                        if (MeSettings.xiaozhiEnabled &&
                            xiaozhiClickGate.onDown(
                                System.currentTimeMillis(),
                                true
                            ) == DoubleClickGate.DownResult.DOUBLE
                        ) {
                            resetConfirmKeyLongPress()
                            xiaozhiPressConsumed = true
                            MeService.me?.print2LogView("双击 唤醒小智")
                            XiaozhiAssistant.start()
                            return true
                        }
                        confirmKeyDownCode = event.keyCode
                        confirmKeyLongPressTriggered = false
                        handler.postDelayed(
                            confirmKeyLongPressRunnable,
                            CONFIRM_LONG_PRESS_DELAY_MS
                        )
                    }
                    return if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                        true
                    } else {
                        super.dispatchKeyEvent(event)
                    }
                }
                KeyEvent.ACTION_UP -> {
                    if (xiaozhiPressConsumed) {
                        xiaozhiPressConsumed = false
                        return true
                    }
                    if (confirmKeyDownCode == event.keyCode) {
                        handler.removeCallbacks(confirmKeyLongPressRunnable)
                        val wasLongPress = confirmKeyLongPressTriggered
                        resetConfirmKeyLongPress()
                        if (wasLongPress) return true
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                            if (MeSettings.xiaozhiEnabled) {
                                when (xiaozhiClickGate.onUp(
                                    System.currentTimeMillis(),
                                    true,
                                    false
                                )) {
                                    DoubleClickGate.UpResult.DEFER -> {
                                        val runnable = Runnable {
                                            pendingCenterClickRunnable = null
                                            if (xiaozhiClickGate.consumeSingle()) {
                                                MeService.me?.keyHandleAction(KeyEvent.KEYCODE_DPAD_CENTER)
                                            }
                                        }
                                        pendingCenterClickRunnable = runnable
                                        handler.postDelayed(runnable, 300L)
                                        return true
                                    }
                                    else -> return true
                                }
                            }
                            MeService.me?.keyHandleAction(KeyEvent.KEYCODE_DPAD_CENTER)
                            return true
                        }
                    }
                    return super.dispatchKeyEvent(event)
                }
            }
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (MeService.me?.keyHandle(event.keyCode, true, event.repeatCount) == true) return true
            KeyEvent.ACTION_UP -> if (MeService.me?.keyHandle(event.keyCode, false, event.repeatCount) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun resetConfirmKeyLongPress() {
        handler.removeCallbacks(confirmKeyLongPressRunnable)
        pendingCenterClickRunnable?.let { handler.removeCallbacks(it) }
        pendingCenterClickRunnable = null
        xiaozhiClickGate.reset()
        confirmKeyDownCode = 0
        confirmKeyLongPressTriggered = false
    }

    override fun onBackPressed() {
        if (queueOpen) {
            closePlayQueue()
            return
        }
        if (!returnPackage.isNullOrBlank()) {
            if (!HomeLauncherActivity.revealPreviousTask(this, returnPackage) &&
                !HomeLauncherActivity.returnToPreviousApp(this, returnPackage)) moveTaskToBack(true)
            return
        }

        if (MeSettings.isEnabled(this, MeSettings.KEY_CLOCK)) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        isActivityStarted = false
        CountdownStore.removeListener(countdownListener)
        releaseWallpaperPlayer()
        XiaozhiCaption.removeListener(xiaozhiCaptionListener)
        window.decorView.removeCallbacks(fullscreenRestoreRunnable)
        resetConfirmKeyLongPress()
        handler.removeCallbacks(refreshRunnable)
        clockTicker.cancel(nonLyricsRefreshRunnable)
        handler.removeCallbacks(hourlyUpdateRunnable)
        handler.removeCallbacks(hideFramebufferControlsRunnable)
        hideFramebufferFrame()
        wallpaperBitmap?.let { if (!it.isRecycled) it.recycle() }
        wallpaperBitmap = null
        coverLoadToken++
        recycleCoverBitmap()
        if (me === this) me = null
        super.onDestroy()
    }
}
