package com.zyyme.workdayalarmclock

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.support.v4.media.session.MediaSessionCompat
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import androidx.core.view.ViewCompat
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
import kotlin.math.sqrt

/**
 * 时钟
 */
class ClockActivity : AppCompatActivity() {
    companion object {
        @Volatile
        var me: ClockActivity? = null

        private const val HOUR_MILLIS = 60L * 60L * 1000L

        private const val REQUEST_PICK_WALLPAPER = 201
        private const val REQUEST_CROP_WALLPAPER = 202

        /** 播放器遮罩无操作自动收起 */
        private const val OVERLAY_AUTO_HIDE_MILLIS = 5_000L

        /** 吧唧模式：0 只剩壁纸，1 时间，2 播放器 */
        private const val BADGE_STATE_WALLPAPER = 0
        private const val BADGE_STATE_CLOCK = 1
        private const val BADGE_STATE_PLAYER = 2

        /** 播放浮窗的理想方形边长（dp），短边放不下这个尺寸时交给小屏分支处理 */
        private const val PLAYER_PANEL_IDEAL_DP = 340f
        /** 播放浮窗边长相对屏幕短边的最大占比 */
        private const val PLAYER_PANEL_SIDE_RATIO = 0.88f
        /** 短边小于这个 dp 才算"小屏"（手表级），只有这种屏才可能铺满 */
        private const val PLAYER_PANEL_TINY_DP = 240f
        /** 长边/短边 不超过这个比例（4:3）才算"比例够正"，够正的小屏才铺满 */
        private const val PLAYER_PANEL_FULLSCREEN_MAX_ASPECT = 4f / 3f

        /** 确认键长按打开抽屉的判定时长，和在 desk 上打开菜单一致 */
        private const val CONFIRM_LONG_PRESS_DELAY_MS = 900L

        /** 小智启用时，确认键单击要等这个窗口确认不是双击 */
        private const val XIAOZHI_DOUBLE_CLICK_WINDOW_MS = 300L

        /** 缩小时钟时日期那一行往下压一点，缩小的倍数 */
        private const val SHRINK_DATE_TOP_PADDING_RATIO = 0.30f

        // 左右边缘滑动：各占屏宽 8%（比 Desk 的 4% 留白大一倍），左亮度、右音量
        private const val SIDE_GESTURE_WIDTH_RATIO = 0.08f
        // 滑过半屏高度即调满全程
        private const val SIDE_GESTURE_FULL_SWIPE_HEIGHT_RATIO = 0.5f
        private const val SIDE_GESTURE_NONE = 0
        private const val SIDE_GESTURE_BRIGHTNESS = 1
        private const val SIDE_GESTURE_VOLUME = 2
    }

    var mediaSessionCompat: MediaSessionCompat? = null
    var mediaComponentName: ComponentName? = null
    @Volatile var isActivityStarted = false

    private var timeHandler: Handler = Handler()
    private var runnable: Runnable? = null
    var sdfHmsmde = SimpleDateFormat("h:mm:ss.M月d日 E")

    /** 过渡结束后再补一次全屏，专治旧系统状态栏回弹 */
    private val fullscreenRestoreRunnable = Runnable {
        if (!isFinishing) setFullscreen()
    }

    var isKeepScreenOn = false

    private var showMsgUntil = 0L

    /** 小智对话状态/字幕变化时立刻刷一下顶部条（缩小时钟下顶部条收起了，改刷到日期行） */
    private val xiaozhiCaptionListener: () -> Unit = {
        runOnUiThread {
            val text = if (XiaozhiCaption.active) XiaozhiCaption.text else ""
            if (appliedShrink > 0) {
                // 字幕结束时留空，下一拍刷新会把日期写回去
                val date = findViewById<TextView>(R.id.tv_date)
                if (date.text.toString() != text) date.text = text
            } else {
                val top = findViewById<TextView>(R.id.tv_top)
                if (top.text.toString() != text) top.text = text
            }
            applyClockTopBarLayout()
        }
    }

    private var returnPackage: String? = null

    var enableTop = false

    private var showLyrics = false
    private var isVerticalLayout = false

    // 全屏布局计算出的内容高度，以及顶部歌词条的占位高度（tvTime 高度的四分之一）
    private var clockContentHeight = 0
    private var lyricsBarHeight = 0
    private var isRoundScreen = false

    private var isUserSeeking = false

    // 播放器遮罩
    private lateinit var playerOverlay: FrameLayout
    private lateinit var playerPanel: LinearLayout
    private lateinit var tvSongName: TextView
    private lateinit var playButton: ImageView
    // 单张卡片：播放控件 + 待播放列表
    private lateinit var playerCard: FrameLayout
    private lateinit var playerCardScroll: NestedScrollView
    private lateinit var playerCardContent: LinearLayout
    private lateinit var playerCardDivider: View
    private lateinit var queuePanel: LinearLayout
    private lateinit var queueList: RecyclerView
    private lateinit var queueFooter: TextView
    private lateinit var queueEmpty: PlaylistEmptyView
    private lateinit var queueAdapter: PlayQueueAdapter
    private var queueSideBySide = false
    /** 只有小屏/圆屏才让外层整张卡片上下滚（初始看播放控件，上滑露出列表）；普通竖屏播放控件固定，列表自己滚 */
    private var queueScrollStacked = false
    private val queueListener = object : PlayQueueStore.Listener {
        override fun onQueueChanged() = refreshQueueUi()
    }
    /** 圆屏用的圆形遮罩，颜色和 bg_player_panel 一致 */
    private val roundPanelMask by lazy { CircleMaskDrawable(0x99000000.toInt()) }
    private var roundPanelMaskApplied = false
    /** 时间层和播放器共用这一个计时器，超时一起收 */
    private val overlayAutoHideRunnable = Runnable { hideTransientUi() }

    // 倒计时浮窗（和播放器浮窗同级，点外面收起，不自动隐藏）
    private lateinit var countdownOverlay: FrameLayout
    private lateinit var countdownCard: FrameLayout
    private lateinit var countdownPanelRoot: View
    private lateinit var countdownPanel: CountdownPanel
    private var countdownOpen = false
    /** 圆屏用的圆形遮罩，颜色和 bg_player_panel 一致 */
    private val countdownMask by lazy { CircleMaskDrawable(0x99000000.toInt()) }
    private val countdownListener = object : CountdownStore.Listener {
        override fun onCountdownChanged() {
            if (countdownOpen) countdownPanel.render()
            // 到点时浮窗没开就弹出来（开着的由上面的 render 变成"时间到"）
            if (CountdownStore.state == CountdownStore.STATE_FINISHED && !countdownOpen) {
                showCountdownOverlay()
            }
        }
    }

    // 吧唧模式
    private var badgeMode = false
    private var badgeState = BADGE_STATE_CLOCK

    /**
     * 缩小时钟：0 关，1~10 是界面上显示的数字，实际分母是"数字 + 2"。
     * 时间和日期各占可用高度的 1/(N+2)，中间空出来给壁纸。
     */
    private var shrinkClock = 0
    /** 上一次真正生效的缩小值（圆屏不生效，这里会是 0），用来判断布局要不要重算 */
    private var appliedShrink = 0

    // 圆屏几何：圆心永远在 (W/2, W/2)，半径 R = W/2；圆切屏只是底部被裁掉，圆心位置不变
    private var roundScreenW = 0
    private var roundScreenH = 0
    private var roundTopPadding = 0
    private var roundBottomPadding = 0
    /** 圆屏默认的文字左右边距（不缩小时用） */
    private var roundTextPadding = 0
    private var roundEdgePadding = 0

    // 左右边缘滑动：左亮度、右音量
    private var sideGesture = SIDE_GESTURE_NONE
    private var sideGestureStartY = 0f
    private var sideGestureStartVolume = 0
    private var sideGestureStartBrightness = 0f
    private var sideGestureUseSystemBrightness = false
    private var sideGestureLastValue = -1

    // 上滑抽屉
    private lateinit var menuDrawer: LinearLayout
    private lateinit var drawerScrim: View
    private var drawerOpen = false
    private var screenReverseFlag = false

    // 确认键：长按打开抽屉，单击播放暂停，双击唤醒小智。
    // 和 DeskActivity 一样在 Activity 里自己接管，不再落到 MeService 的"长按一键"
    private val keyHandler = Handler(Looper.getMainLooper())
    private var confirmKeyDownCode = 0
    private var confirmKeyLongPressTriggered = false
    private val confirmKeyLongPressRunnable = Runnable {
        if (confirmKeyDownCode == 0 || confirmKeyLongPressTriggered) return@Runnable
        confirmKeyLongPressTriggered = true
        openClockDrawer()
    }
    private val xiaozhiClickGate = DoubleClickGate(XIAOZHI_DOUBLE_CLICK_WINDOW_MS)
    private var xiaozhiPressConsumed = false
    private var pendingCenterClickRunnable: Runnable? = null

    /** 抽屉里焦点还没落下时，那一次确认键只用来挪焦点，抬起要吞掉，别顺手点了第一行 */
    private var drawerFocusPressConsumed = false

    private var contentWidth = 0
    private var contentHeight = 0

    private var pendingWallpaperUri: Uri? = null

    private lateinit var wallpaperView: ImageView
    private lateinit var wallpaperVideoView: CenterCropVideoSurfaceView
    private var wallpaperPlayer: MediaPlayer? = null
    private var wallpaperSurfaceReady = false
    private var videoWallpaperFile: File? = null
    private lateinit var wallpaperMaskView: View
    /** 当前是否真的有一张壁纸在显示（图片或视频），决定压暗遮罩要不要出来 */
    private var wallpaperLoaded = false
    private var wallpaperBitmap: Bitmap? = null
    /** GIF 动图壁纸，交给系统的 AnimatedImageDrawable 自己逐帧播 */
    private var wallpaperAnimatedDrawable: Drawable? = null
    private var framebufferOverlay: ImageView? = null
    private var framebufferBitmap: Bitmap? = null
    private var framebufferVideoView: FramebufferVideoSurfaceView? = null
    private var framebufferVideoContainer: FrameLayout? = null
    private val autoWallpaperDirectory = File("/sdcard/zyymeWallpaper")
    private var autoWallpaperFiles = emptyList<File>()
    private var autoWallpaperIndex = -1
    private var currentAutoWallpaper: File? = null
    private val hourlyWallpaperRunnable = object : Runnable {
        override fun run() {
            if (isActivityStarted && isScreenInteractive()) {
                advanceAutoWallpaper()
            }
            scheduleHourlyWallpaperUpdates()
        }
    }

    fun showMsg(msg: String) {
        runOnUiThread {
            showMsgUntil = SystemClock.elapsedRealtime() + 3000
            if (enableTop && !lyricsBarActive()) {
                findViewById<TextView>(R.id.tv_top).text = msg
            } else {
                findViewById<TextView>(R.id.tv_date).text = msg
            }
        }
    }

    /**
     * 顶部歌词条的内容：这首歌有歌词就一直走歌词（当前这句没字就空着），
     * 只有这首歌完全没有歌词时才显示天气预警信息。
     */
    private fun lyricsBarText(position: Int?): String {
        if (XiaozhiCaption.active) return XiaozhiCaption.text
        val service = MeService.me ?: return ""
        if (showLyrics && service.hasLyrics()) {
            return service.getCurrentLyric(position).orEmpty()
        }
        return service.weatherAlText
    }

    /**
     * 这首歌有歌词（哪怕当前这句没字），或者有天气预警信息时，顶部歌词条才占位。
     */
    private fun lyricsBarWanted(): Boolean {
        if (XiaozhiCaption.active) return true
        val service = MeService.me ?: return false
        return (showLyrics && service.hasLyrics()) || service.weatherAlText.isNotEmpty()
    }

    /**
     * 顶部这一条现在是不是由歌词条在用（用来决定 tvTop 放歌词还是电池信息）。
     * 竖屏/圆屏顶部条一直都在，横屏时只有歌词条要占位时才在。
     */
    private fun lyricsBarActive(): Boolean {
        return lyricsBarWanted()
    }

    /**
     * 全屏时顶部条是否显示：圆屏/竖屏一直有，横屏只有在要显示歌词或天气预警时才有。
     * 收起时把占位还给 tvTime（tvTime 用两份高度切换）。
     * 缩小时钟生效时顶部条一律收起，时间和日期各占 1/(N+2)，中间的空白用 tvDate 的上边距顶出来。
     * 圆屏下两块文字的左右边距按弦宽算，越靠上下边缘留得越多，保证不出圈。
     */
    private fun applyClockTopBarLayout(force: Boolean = false) {
        if (clockContentHeight <= 0) return
        val shrink = shrinkClock
        val showTop = shrink == 0 && (isRoundScreen || isVerticalLayout || lyricsBarWanted())
        if (!force && showTop == enableTop && shrink == appliedShrink) return
        val tvTop = findViewById<TextView>(R.id.tv_top)
        val tvTime = findViewById<TextView>(R.id.tv_time)
        val tvDate = findViewById<TextView>(R.id.tv_date)
        enableTop = showTop
        appliedShrink = shrink
        tvTop.visibility = if (showTop) View.VISIBLE else View.GONE
        tvTop.layoutParams.height = if (showTop) lyricsBarHeight else 0
        if (shrink > 0) {
            val slot = clockContentHeight / (shrink + 2)
            tvTime.layoutParams.height = slot
            tvDate.layoutParams.height = slot
            // 日期顶到屏幕底部，中间那段留空露壁纸；高度总和正好是可用高度，weight 分不到余量
            val gap = (clockContentHeight - slot * 2).coerceAtLeast(0)
            (tvDate.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != gap) {
                    lp.topMargin = gap
                    tvDate.layoutParams = lp
                }
            }
            // 日期的字缩小一点 和时间统一字重（手搓的时间字体比较细）
            val dateTopPad = (slot * SHRINK_DATE_TOP_PADDING_RATIO).toInt()
            if (isRoundScreen) {
                // 圆屏贴边显示：按文字块中线取弦宽
                val radius = roundScreenW / 2f
                val timeCenter = roundTopPadding + slot / 2f
                val dateCenter = roundScreenH - roundBottomPadding - slot / 2f
                val padTime = roundHorizontalPad(radius, radius - timeCenter)
                val padDate = roundHorizontalPad(radius, dateCenter - radius)
                tvTime.setPadding(padTime, tvTime.paddingTop, padTime, tvTime.paddingBottom)
                tvDate.setPadding(padDate, dateTopPad, padDate, tvDate.paddingBottom)
            } else {
                tvDate.setPadding(tvDate.paddingLeft, dateTopPad, tvDate.paddingRight, tvDate.paddingBottom)
            }
        } else {
            tvTime.layoutParams.height = (clockContentHeight * (if (showTop) 0.5 else 0.75)).toInt()
            tvDate.layoutParams.height = (clockContentHeight * 0.25).toInt()
            (tvDate.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != 0) {
                    lp.topMargin = 0
                    tvDate.layoutParams = lp
                }
            }
            if (isRoundScreen) {
                // 缩小时钟关掉后把圆屏原来那套固定边距还回去
                tvTime.setPadding(roundTextPadding, tvTime.paddingTop, roundTextPadding, tvTime.paddingBottom)
                tvDate.setPadding(roundEdgePadding, 0, roundEdgePadding, tvDate.paddingBottom)
            } else {
                tvDate.setPadding(tvDate.paddingLeft, 0, tvDate.paddingRight, tvDate.paddingBottom)
            }
        }
        tvTop.requestLayout()
        tvTime.requestLayout()
        tvDate.requestLayout()
    }

    /**
     * 圆屏上下边距：不缩小时按 H/8 收进来（圆切屏按 W-H 保持上下到圆心等距）；
     * 缩小时钟时贴着圆环内沿，边距取圆环线宽，正好让文字压在进度条里面。
     */
    private fun applyRoundVerticalLayout() {
        if (!isRoundScreen || roundScreenH <= 0) return
        val shrink = shrinkClock
        val top: Int
        val bottom: Int
        if (shrink > 0) {
            val ring = findViewById<CircularMusicProgressView>(R.id.circular_music_progress)
            top = ring.strokeWidthPx.toInt()
            bottom = top
        } else {
            top = roundScreenH / 8
            bottom = (top - (roundScreenW - roundScreenH).coerceAtLeast(0)).coerceAtLeast(0)
        }
        roundTopPadding = top
        roundBottomPadding = bottom
        findViewById<LinearLayout>(R.id.root_layout).setPadding(0, top, 0, bottom)
        clockContentHeight = roundScreenH - top - bottom
        lyricsBarHeight = (clockContentHeight * 0.25).toInt()
    }

    /**
     * 圆屏上距圆心 y 处要留的左右边距：pad = R - √(R² - y²)，也就是弦宽之外剩下的那截。
     * y 传该行离圆心更远的那条边的距离，这样整块文字都在圆里。
     */
    private fun roundHorizontalPad(radius: Float, y: Float): Int {
        if (radius <= 0f) return 0
        val d = y.coerceIn(-radius, radius)
        val half = sqrt((radius * radius - d * d).coerceAtLeast(0f))
        return (radius - half).toInt().coerceAtLeast(0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        me = this

        super.onCreate(savedInstanceState)
        MeSettings.ensureFlagsLoaded(this)
        returnPackage = intent.getStringExtra(HomeLauncherActivity.EXTRA_RETURN_PACKAGE)

        // 启动Go服务 如果App以特殊方式启动
        if (MeService.me == null) {
            startService(Intent(this, MeService::class.java))
        }

        // 可以显示在锁屏上
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        // 横屏flag 会根据重力自动选择时钟模式的横屏方向
        if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE && MeSettings.isEnabled(this, MeSettings.KEY_LANDSCAPE)) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }


        setFullscreen()

        setContentView(R.layout.activity_clock)
//        mediaButtonReceiverInit()

        wallpaperView = findViewById(R.id.clock_wallpaper)
        wallpaperMaskView = findViewById(R.id.clock_wallpaper_mask)
        wallpaperVideoView = findViewById(R.id.clock_wallpaper_video)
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
        val tvTop = findViewById<TextView>(R.id.tv_top)
        val tvTime = findViewById<TextView>(R.id.tv_time)
        val tvDate = findViewById<TextView>(R.id.tv_date)
        val circularMusicProgress = findViewById<CircularMusicProgressView>(R.id.circular_music_progress)
        showLyrics = MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)
        badgeMode = MeSettings.isEnabled(this, MeSettings.KEY_BADGE_MODE)
        shrinkClock = MeSettings.getInt(this, MeSettings.KEY_CLOCK_SHRINK, 0).coerceIn(0, 10)
        badgeState = if (badgeMode) BADGE_STATE_WALLPAPER else BADGE_STATE_CLOCK
        setupClockTextAutoSize(tvTop, tvTime, tvDate)

        // 播放器遮罩、上滑抽屉、整屏手势
        setupPlayerOverlay()
        setupCountdownOverlay()
        setupClockDrawer()
        setupClockGestures()
        // 亮/暗色按存下来的设置自己上色，跟主题的夜间模式解耦
        applyClockThemeColors()
        // 抽屉里的"保持亮屏"开关，进来先按设置生效
        if (MeSettings.isEnabled(this, MeSettings.KEY_DESK_KEEP_SCREEN_ON)) {
            applyKeepScreenOn(true)
        }

        val musicSeekBar = findViewById<SeekBar>(R.id.sb_music_progress)
        val tvMusicPosition = findViewById<TextView>(R.id.tv_music_position)
        val tvMusicDuration = findViewById<TextView>(R.id.tv_music_duration)
        musicSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvMusicPosition.text = formatMusicTime(progress)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
                timeHandler.removeCallbacks(overlayAutoHideRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekMusicTo(seekBar?.progress ?: 0)
                isUserSeeking = false
                scheduleOverlayAutoHide()
            }
        })
        musicSeekBar.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                isUserSeeking = true
                tvMusicPosition.text = formatMusicTime(musicSeekBar.progress)
                false
            } else if (event.action == KeyEvent.ACTION_UP && (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                seekMusicTo(musicSeekBar.progress)
                isUserSeeking = false
                true
            } else {
                false
            }
        }

        val rootLayout = findViewById<LinearLayout>(R.id.root_layout)
        rootLayout.post {
            // 延迟进行字体大小调整  初始化完后延时执行
            setFullScreenClock()
            // 保持亮屏flag
            if (intent.getBooleanExtra("keepOn", false)) {
                Log.d("intent", "收到keepOn")
                isKeepScreenOn = true
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            // 清空
            intent.replaceExtras(Intent())

            // 计算一下实际的宽和高存起来
            MeService.me?.fbinfoX = rootLayout.width
            MeService.me?.fbinfoY = rootLayout.height

            // 总有人不看文档
            if (MeSettings.zyymetip) {
                Toast.makeText(this, "在哔哩哔哩/公众号关注 郑羊羊 查看使用教程", Toast.LENGTH_LONG).show()
                Toast.makeText(this, "免费开源，禁止商用，如为购买所得，请举报退款", Toast.LENGTH_LONG).show()
                Toast.makeText(this, "访问：" + MeService.consoleHostUrl(), Toast.LENGTH_LONG).show()
                MeSettings.zyymetip = false
            }
            if (MeSettings.zyymetip(this,"clock")) {
                listOf(
                    "点击屏幕 显示播放控件",
                    "长按 任意位置熄屏",
                    "向上滑动 播放控件 查看播放列表",
                    "在时钟处 上划显示菜单",
                    "在屏幕两侧边缘 上下滑动 调节亮度和音量",
                    "更多操作请看 使用教程"
                ).forEach { msg ->
                    repeat(2) { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                }
            }
        }



        // 歌词播放时提高刷新频率，其余情况仍按秒刷新
        runnable = object : Runnable {
            override fun run() {
                val hmsmde = sdfHmsmde.format(Date()).split(".")
                setTextIfChanged(tvTime, hmsmde[0])
                val service = MeService.me
                val millis = service?.getPlaybackPosition()
                val duration = service?.getPlaybackDuration() ?: 0
                updateMusicProgress(musicSeekBar, tvMusicPosition, tvMusicDuration, millis, duration)
                circularMusicProgress.setProgress(millis, duration)
                setTextIfChanged(tvSongName, service?.lastEcho.orEmpty())
                val showPause = service?.shouldShowPauseIcon() == true
                if (playButton.isSelected != showPause) playButton.isSelected = showPause
                // 歌词固定只走顶部条，tvDate 不再放歌词
                // 这首歌有歌词（或来了天气预警）时这条常驻占位，里面有没有字按下面的刷新逻辑
                // 缩小时钟下顶部条是收起的，这条不用刷
                if (appliedShrink == 0) {
                    if (lyricsBarActive()) {
                        val text = lyricsBarText(millis)
                        if (tvTop.text.toString() != text) tvTop.text = text
                    } else if (tvTop.text.isNotEmpty()) {
                        tvTop.text = ""
                    }
                }
                // 切歌后歌词是异步加载的，加载完/清空时高度要跟着切换
                applyClockTopBarLayout()
                if (SystemClock.elapsedRealtime() >= showMsgUntil) {
                    val batInfo = service?.batInfo.orEmpty()
                    val playTime = millis?.let {
                        String.format("%2d:%02d", it / 60000, (it % 60000) / 1000)
                    }
                    if (appliedShrink > 0 && XiaozhiCaption.active) {
                        // 缩小时钟下顶部条没了，小智字幕借日期这一行显示（和以前的逻辑一样）
                        setTextIfChanged(tvDate, XiaozhiCaption.text)
                    } else if (isRoundScreen && appliedShrink > 0) {
                        // 圆屏缩小时钟：日期不显示，这一行只留给电量/播放进度/小智这些
                        setTextIfChanged(tvDate, batInfo + (playTime?.let { " ▷$it" } ?: ""))
                    } else if (lyricsBarActive()) {
                        if (isVerticalLayout && appliedShrink == 0) {
                            // 竖屏/圆屏：有电量就另起一行；没有电量时不换行，
                            // 该行的播放时间也跟在星期后面，不留空行
                            val playSuffix = playTime?.let { "▷$it" }.orEmpty()
                            val text = if (batInfo.isBlank()) {
                                hmsmde[1] + (playSuffix.takeIf { it.isNotEmpty() }?.let { " $it" } ?: "")
                            } else {
                                hmsmde[1] + "\n" + (batInfo + playSuffix).trimEnd()
                            }
                            setTextIfChanged(tvDate, text)
                        } else {
                            setTextIfChanged(tvDate, batInfo + hmsmde[1] + (playTime?.let { " ▷$it" } ?: ""))
                        }
                    } else if (enableTop) {
                        setTextIfChanged(tvTop, batInfo + (playTime?.let { "▷$it" } ?: ""))
                        setTextIfChanged(tvDate, hmsmde[1])
                    } else {
                        setTextIfChanged(tvDate, batInfo + hmsmde[1] + (playTime?.let { " ▷$it" } ?: ""))
                    }
                    // 日期行数跟着内容走：只有日期时锁成一行（不让它自己折行），
                    // 带电量或播放进度时才放开第二行
                    val dateLines = tvDate.text.count { it == '\n' } + 1
                    if (tvDate.maxLines != dateLines) tvDate.maxLines = dateLines
                }
                if ((showLyrics && millis != null) || service?.weatherAlText?.isNotEmpty() == true) {
                    timeHandler.postDelayed(this, 250)
                } else {
                    timeHandler.postDelayed(this, 1000 - System.currentTimeMillis() % 1000)
                }
            }
        }
        timeHandler.postDelayed(runnable as Runnable, 1000 - System.currentTimeMillis() % 1000)

    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            returnPackage = intent.getStringExtra(HomeLauncherActivity.EXTRA_RETURN_PACKAGE)
        }
        restoreFullscreenAfterTransition()
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        startVideoWallpaper()
        startWallpaperAnimation()
        FramebufferFrameRenderer.requestLatestFrame()
        CountdownStore.ensureLoaded(this)
        CountdownStore.addListener(countdownListener)
        if (countdownOpen) countdownPanel.attach()
        // 到点那会儿不在这个界面：回来时把"时间到"补出来
        if (CountdownStore.state == CountdownStore.STATE_FINISHED && !countdownOpen) {
            showCountdownOverlay()
        }
    }

    override fun onStop() {
        isActivityStarted = false
        CountdownStore.removeListener(countdownListener)
        if (::countdownPanel.isInitialized) countdownPanel.detach()
        PlayQueueStore.setActive(false)
        stopWallpaperAnimation()
        releaseWallpaperPlayer()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        MeService.me?.restoreForeground()
        // NEXTWAKE 闹钟可能被系统清掉，每次恢复都补一次唤醒检查，Go 会去重并重新下发。
        // 闹钟响铃拉起这个界面时不能再补（keepOn 只有 ALARM 才会带），否则可能重复触发响铃
        val alarmLaunch = intent.getBooleanExtra("keepOn", false)
        if (!alarmLaunch) MeService.me?.requestNextWakeRefresh()
        showLyrics = MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)
        MeService.me?.syncLyricsSetting()
        restoreFullscreenAfterTransition()
        AmbientBrightnessController.applyLatestTo(window)
        XiaozhiCaption.addListener(xiaozhiCaptionListener)
        // 歌词开关、这首歌有没有歌词都可能在这期间变过，重算一次顶部条
        applyClockTopBarLayout(true)
        // 播放器遮罩还开着（比如切后台再回来）就把列表请求重新激活
        if (::playerOverlay.isInitialized && playerOverlay.visibility == View.VISIBLE) {
            PlayQueueStore.setActive(true)
        }
        wallpaperView.post {
            loadClockWallpaper()
            scheduleHourlyWallpaperUpdates()
        }
    }

    override fun onBackPressed() {
        // 抽屉、播放器遮罩开着的时候，返回先收起来
        if (drawerOpen) {
            closeClockDrawer()
            return
        }
        if (countdownOpen) {
            hideCountdownOverlay()
            return
        }
        if (::playerOverlay.isInitialized && playerOverlay.visibility == View.VISIBLE) {
            hidePlayerOverlay()
            return
        }
        leaveClock()
    }

    /** 返回：有来源App就回来源，否则回main控制台 */
    private fun leaveClock() {
        if (!returnPackage.isNullOrBlank()) {
            if (!HomeLauncherActivity.revealPreviousTask(this, returnPackage) &&
                !HomeLauncherActivity.returnToPreviousApp(this, returnPackage)) moveTaskToBack(true)
            return
        }
        val intent: Intent = Intent(this, MainActivity::class.java)
        // 清除任务栈并创建新任务
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        startActivity(intent)
    }

    private fun setFullScreenClock() {
        showLyrics = MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)
        loadClockWallpaper()
        scheduleHourlyWallpaperUpdates()

        val displayMetrics = DisplayMetrics()
        windowManager.defaultDisplay.getMetrics(displayMetrics)
        val tvTop = findViewById<TextView>(R.id.tv_top)
        val tvTime = findViewById<TextView>(R.id.tv_time)
        val tvDate = findViewById<TextView>(R.id.tv_date)
        val circularMusicProgress = findViewById<CircularMusicProgressView>(R.id.circular_music_progress)
        val rootLayout = findViewById<LinearLayout>(R.id.root_layout)
        var realHeightPixels = rootLayout.height
        var realWidthPixels = rootLayout.width
        if (Build.MODEL == "HPN_XH") {
            // Android4.4的HPN_XH少了一个状态栏的高度
            val statusBarId = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (statusBarId != 0) {
                realHeightPixels += resources.getDimensionPixelSize(statusBarId)
            }
        }
        MeService.me?.fbinfoX = realWidthPixels
        MeService.me?.fbinfoY = realHeightPixels
        isVerticalLayout = displayMetrics.heightPixels / displayMetrics.widthPixels.toFloat() > 1.15 ||  MeSettings.isEnabled(this, MeSettings.KEY_VERTICAL)
        // 强制圆屏布局 会反转计算结果 这样方屏手表勾上就不会显示圆形的控件
        val autoRound = rootLayout.height == rootLayout.width
        val isRound = if (MeSettings.isEnabled(this, MeSettings.KEY_ROUND)) !autoRound else autoRound
        isRoundScreen = isRound
        circularMusicProgress.visibility = if (isRound) View.VISIBLE else View.GONE
        Log.d("ClockActivity", "realHeight: $realHeightPixels realWidth: ${realWidthPixels} height: ${displayMetrics.heightPixels} width: ${displayMetrics.widthPixels} density: ${displayMetrics.density} 比例:${displayMetrics.heightPixels / displayMetrics.widthPixels.toFloat()}")
        if (isRound) {
            // 圆形屏幕 增加上下边距
            Log.d("ClockActivity", "圆形屏幕")
            // 自动计算大小 搞个左右的边距
            val textHorizontalPadding = 10
            val edgeHorizontalPadding = (realWidthPixels / 7) + textHorizontalPadding
            tvTop.setPadding(edgeHorizontalPadding, tvTop.paddingTop, edgeHorizontalPadding, tvTop.paddingBottom)
            tvTime.setPadding(textHorizontalPadding, tvTime.paddingTop, textHorizontalPadding, tvTime.paddingBottom)
            tvDate.setPadding(edgeHorizontalPadding, tvDate.paddingTop, edgeHorizontalPadding, tvDate.paddingBottom)
            // 圆屏几何记下来，缩小时钟要按弦宽重算左右边距
            roundScreenW = realWidthPixels
            roundScreenH = realHeightPixels
            roundTextPadding = textHorizontalPadding
            roundEdgePadding = edgeHorizontalPadding
            applyRoundVerticalLayout()
            realHeightPixels = clockContentHeight
        } else {
            // 从圆屏切回普通布局时把上下边距还回去，别留着上一次的
            rootLayout.setPadding(0, 0, 0, 0)
        }
        if (isRound || isVerticalLayout) {
            // 圆屏、竖屏：顶部一直有这一条
            tvTime.layoutParams.height = (realHeightPixels * 0.5).toInt()
            tvTop.layoutParams.height = (realHeightPixels * 0.25).toInt()
            tvTop.visibility = View.VISIBLE
            enableTop = true
        } else {
            // 横屏：顶部条按需显示，收起时 tvTime 用两份高度
            tvTime.layoutParams.height = (realHeightPixels * 0.75).toInt()
            tvTop.layoutParams.height = 0
            tvTop.visibility = View.GONE
            enableTop = false
        }
        tvDate.layoutParams.height = (realHeightPixels * 0.25).toInt()
        clockContentHeight = realHeightPixels
        lyricsBarHeight = (realHeightPixels * 0.25).toInt()

        if (isRound) {
            // 用竖屏布局，让tvDate元素换行
            isVerticalLayout = true
        }
        // 时间格式：圆屏按横屏走，竖屏才换行；这里必须在 isRound 判定之后算
        applyClockTimeFormat()
        setupClockTextAutoSize(tvTop, tvTime, tvDate)
        // 顶部条是否显示取决于这首歌有没有歌词/天气预警，可能和上面按方向算出来的不一样
        // 高度刚按新屏幕重算过，这里必须强制走一遍，不然缩小模式会留着旧高度
        applyClockTopBarLayout(true)

        // 遮罩里的播放器和抽屉按实际屏幕大小算一遍
        contentWidth = rootLayout.width
        contentHeight = rootLayout.height
        applyPlayerPanelLayout()
        applyDrawerLayout()
        applyCountdownLayout()
        // 吧唧模式在"只剩壁纸"那一档时不显示时间层
        setBadgeClockVisible(!badgeMode || badgeState != BADGE_STATE_WALLPAPER)
    }

    /**
     * 播放器面板：只有"手表级小屏 + 比例不超过 4:3"才铺满；其余一律方形浮窗。
     * 比例按分辨率的长短边算，和屏幕方向无关，横竖屏结果一致。
     */
    private fun applyPlayerPanelLayout() {
        if (!::playerPanel.isInitialized || !::playerOverlay.isInitialized ||
            !::playerCard.isInitialized || !::playerCardContent.isInitialized ||
            !::queuePanel.isInitialized || !::queueList.isInitialized ||
            contentWidth <= 0 || contentHeight <= 0
        ) return
        val density = resources.displayMetrics.density
        val shortSidePx = minOf(contentWidth, contentHeight)
        val longSidePx = maxOf(contentWidth, contentHeight)
        val shortSideDp = shortSidePx / density
        val longByShort = longSidePx.toFloat() / shortSidePx
        val tinyScreen = shortSideDp < PLAYER_PANEL_TINY_DP
        // 圆屏的圆遮罩/卡片直径 = 当前宽度 × 0.88，圆心固定在 (W/2, W/2)；
        // 圆切屏在系统里是 W×H（H<W）的长方形，只是底部被切掉，圆本身不变，
        // 卡片高度要减掉底部被切掉的高度，不能按整圆高度算。
        val roundDiameter = if (isRoundScreen) {
            (contentWidth * PLAYER_PANEL_SIDE_RATIO).toInt().coerceAtLeast(0)
        } else 0
        var panelWidth: Int
        var panelHeight: Int
        if (tinyScreen && longByShort <= PLAYER_PANEL_FULLSCREEN_MAX_ASPECT) {
            // 又小又接近正方：再留边距没意义，直接铺满
            panelWidth = contentWidth
            panelHeight = contentHeight
        } else if (tinyScreen) {
            // 小屏但比例很偏（长条屏）：方形边长吃满短边，铺满会被拉得很抽象
            panelWidth = shortSidePx
            panelHeight = shortSidePx
        } else {
            // 大屏走旧公式：边长取"短边占比"和理想边长的较小值
            val sideDp = minOf(shortSideDp * PLAYER_PANEL_SIDE_RATIO, PLAYER_PANEL_IDEAL_DP)
            panelWidth = (sideDp * density).toInt().coerceAtMost(shortSidePx)
            panelHeight = panelWidth
        }
        if (isRoundScreen && !tinyScreen) {
            // 圆切屏的直径可能比短边占比还小，播放控件不能比卡片还大
            panelWidth = panelWidth.coerceAtMost(roundDiameter)
            panelHeight = panelHeight.coerceAtMost(roundDiameter)
        }
        // 一整张卡片：播放控件和待播放列表共用背景
        // 横屏且宽度够放两个现有方形控件 → 左右并排；其余（竖屏/小屏/圆屏/宽度不够）→ 上下
        val dividerPx = maxOf(1, (1 * density).toInt())
        val marginPx = (8 * density).toInt()
        val sideBySide = contentWidth > contentHeight &&
            contentWidth >= panelWidth * 2 + dividerPx + marginPx * 2
        queueSideBySide = sideBySide
        val availableHeight = (contentHeight - marginPx * 2).coerceAtLeast(panelHeight)
        // 非圆屏上下排但屏幕高度装不下两个方形（播放控件 + 列表）时，和圆屏/小屏一样整卡连起来滚，
        // 否则列表只剩一条缝根本没法看
        val needCardScroll = !isRoundScreen && availableHeight < panelHeight * 2 + dividerPx
        // 普通竖屏：卡片内上面播放控件固定，下面列表自己滚动；小屏/圆屏/装不下两个方形才整卡上下滚
        val scrollStacked = !sideBySide && (isRoundScreen || tinyScreen || needCardScroll)
        queueScrollStacked = scrollStacked
        val cardWidth: Int
        val cardHeight: Int
        val cardGravity: Int
        val cardTopMargin: Int
        if (sideBySide) {
            cardWidth = panelWidth * 2 + dividerPx
            cardHeight = panelHeight
            cardGravity = Gravity.CENTER
            cardTopMargin = 0
        } else {
            if (isRoundScreen) {
                if (tinyScreen) {
                    // 手表级小屏仍然铺满整屏，只是裁成圆形（圆切屏底部按屏幕高度截断）
                    cardWidth = contentWidth
                    cardHeight = contentHeight
                    cardGravity = Gravity.CENTER
                    cardTopMargin = 0
                } else {
                    // 圆屏：卡片做成和圆遮罩一样大的正方形并裁成圆形，圆心对齐 (W/2, W/2)。
                    // 圆切屏底部被切掉，卡片可见高度 = 直径 - 被切掉的高度（即到屏幕底边为止），
                    // 不能继续用整圆高度，否则底部内容会超出可见区域
                    val top = ((contentWidth - roundDiameter) / 2f).toInt()
                    val maxHeight = (contentHeight - top).coerceAtLeast(0)
                    cardWidth = roundDiameter
                    cardHeight = minOf(roundDiameter, maxHeight)
                    cardGravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    cardTopMargin = top
                }
            } else if (tinyScreen) {
                // 小屏全屏逻辑优先：保持原来的占满可用高度
                cardWidth = panelWidth
                cardHeight = minOf(availableHeight, panelHeight * 2)
                cardGravity = Gravity.CENTER
                cardTopMargin = 0
            } else if (contentWidth == contentHeight) {
                // 方屏：卡片用单个方形的大小（长等于宽），装不下的列表靠整卡滚动看
                cardWidth = panelWidth
                cardHeight = panelWidth
                cardGravity = Gravity.CENTER
                cardTopMargin = 0
            } else {
                cardWidth = panelWidth
                // 竖屏不占满整屏：卡片高度最多两个方块（上面播放控件 + 下面列表各占一个方块高）
                // 装不下两个时高度就是可用高度，内容超出部分靠整卡滚动看
                cardHeight = minOf(availableHeight, panelHeight * 2)
                cardGravity = Gravity.CENTER
                cardTopMargin = 0
            }
        }
        val cardLp = playerCard.layoutParams as? FrameLayout.LayoutParams
        if (cardLp != null) {
            if (cardLp.gravity != cardGravity || cardLp.topMargin != cardTopMargin ||
                cardLp.width != cardWidth || cardLp.height != cardHeight
            ) {
                cardLp.gravity = cardGravity
                cardLp.topMargin = cardTopMargin
                cardLp.width = cardWidth
                cardLp.height = cardHeight
                playerCard.layoutParams = cardLp
            }
        }
        // 卡片内部方向：左右或上下
        playerCardContent.orientation =
            if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        // 上下布局时播放控件比卡片窄（圆屏/非小屏圆屏）要水平居中
        // 不能读 LinearLayout.getGravity()：API 24 才有，老设备会 NoSuchMethodError，直接设
        playerCardContent.gravity = if (sideBySide) Gravity.NO_GRAVITY else Gravity.CENTER_HORIZONTAL
        // 播放控件区维持原来的方形尺寸
        val panelLp = playerPanel.layoutParams as? LinearLayout.LayoutParams
        if (panelLp != null) {
            if (panelLp.width != panelWidth || panelLp.height != panelHeight) {
                panelLp.width = panelWidth
                panelLp.height = panelHeight
                playerPanel.layoutParams = panelLp
            }
        }
        // 中间细分隔线
        val divLp = playerCardDivider.layoutParams as? LinearLayout.LayoutParams
        if (divLp != null) {
            val wantW = if (sideBySide) dividerPx else LinearLayout.LayoutParams.MATCH_PARENT
            val wantH = if (sideBySide) panelHeight else dividerPx
            if (divLp.width != wantW || divLp.height != wantH) {
                divLp.width = wantW
                divLp.height = wantH
                playerCardDivider.layoutParams = divLp
            }
        }
        // 待播放列表区：
        // 左右并排/普通竖屏固定卡片时高度撑满剩余空间，列表自己滚；
        // 小屏/圆屏/装不下两个方形时整卡滚动，列表按内容撑开，跟着外层一起滚
        val qpLp = queuePanel.layoutParams as? LinearLayout.LayoutParams
        if (qpLp != null) {
            val wantW = if (sideBySide) panelWidth else LinearLayout.LayoutParams.MATCH_PARENT
            val wantH = when {
                sideBySide -> panelHeight
                scrollStacked -> LinearLayout.LayoutParams.WRAP_CONTENT
                else -> (cardHeight - panelHeight - dividerPx).coerceAtLeast(0)
            }
            if (qpLp.width != wantW || qpLp.height != wantH) {
                qpLp.width = wantW
                qpLp.height = wantH
                queuePanel.layoutParams = qpLp
            }
        }
        val listLp = queueList.layoutParams as? LinearLayout.LayoutParams
        if (listLp != null) {
            val innerScroll = !scrollStacked
            val wantH = if (innerScroll) 0 else LinearLayout.LayoutParams.WRAP_CONTENT
            val wantWeight = if (innerScroll) 1f else 0f
            if (listLp.width != LinearLayout.LayoutParams.MATCH_PARENT ||
                listLp.height != wantH || listLp.weight != wantWeight
            ) {
                listLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                listLp.height = wantH
                listLp.weight = wantWeight
                queueList.layoutParams = listLp
            }
        }
        queueList.isNestedScrollingEnabled = !scrollStacked
        // 圆屏把圆遮罩挂在整屏的遮罩层上，卡片本身透明；非圆屏用整张圆角矩形卡片背景
        // 小屏全屏时遮罩也铺满整屏（直径 = W），非全屏才是 0.88W 的圆
        if (isRoundScreen) {
            val maskDiameter = if (tinyScreen) contentWidth.toFloat() else (contentWidth * PLAYER_PANEL_SIDE_RATIO)
            roundPanelMask.setCircle(maskDiameter, contentWidth / 2f)
        }
        if (isRoundScreen != roundPanelMaskApplied) {
            if (isRoundScreen) {
                ViewCompat.setBackground(playerOverlay, roundPanelMask)
                ViewCompat.setBackground(playerCard, null)
                // 非全屏圆屏：内容和圆遮罩对齐，裁成圆，列表滚动时不会超出圆外
                // 小屏全屏时不需要额外裁剪，超出屏幕范围的部分本来就看不到，保持原样
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    if (!tinyScreen) {
                        playerCard.outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                // 圆切屏时卡片高度比宽度小，圆的直径仍按宽度算，底部由卡片边界裁掉
                                outline.setOval(0, 0, view.width, view.width)
                            }
                        }
                        playerCard.clipToOutline = true
                    } else {
                        playerCard.clipToOutline = false
                    }
                }
            } else {
                ViewCompat.setBackground(playerOverlay, null)
                playerCard.setBackgroundResource(R.drawable.bg_player_panel)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    playerCard.clipToOutline = false
                }
            }
            roundPanelMaskApplied = isRoundScreen
        }
        // 圆屏四个角在屏幕外，上下多留一点，别让歌名和音量键被切掉
        val horizontalPadding = (panelWidth * if (isRoundScreen) 0.06f else 0.07f).toInt()
        val verticalPadding = (panelHeight * if (isRoundScreen) 0.10f else 0.03f).toInt()
        if (playerPanel.paddingLeft != horizontalPadding || playerPanel.paddingTop != verticalPadding) {
            playerPanel.setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
        }
        // 圆屏顶部的歌名按时钟顶部条一样的宽度收窄，不然会被圆边切掉
        val edgeWidth = if (isRoundScreen) (contentWidth / 7) + 10 else 0
        val namePadding = (edgeWidth - horizontalPadding).coerceAtLeast(0)
        if (tvSongName.paddingLeft != namePadding) {
            tvSongName.setPadding(namePadding, tvSongName.paddingTop, namePadding, tvSongName.paddingBottom)
        }
        // 列表区：圆屏底部多留一点（H/8 最多 56dp），往上滑到中间就能看全，左右不用额外收
        val queuePadH = (10 * density).toInt()
        val queuePadV = (6 * density).toInt()
        val queuePadBottom = if (isRoundScreen) ((contentHeight / 8).coerceAtMost((56 * density).toInt())) else queuePadV
        if (queuePanel.paddingLeft != queuePadH || queuePanel.paddingRight != queuePadH ||
            queuePanel.paddingTop != queuePadV || queuePanel.paddingBottom != queuePadBottom
        ) {
            queuePanel.setPadding(queuePadH, queuePadV, queuePadH, queuePadBottom)
        }
    }

    /** 抽屉：行高固定 48dp，整体放不下就滚动；圆屏两侧和底部让出圆弧 */
    private fun applyDrawerLayout() {
        if (!::menuDrawer.isInitialized || contentHeight <= 0) return
        val rows = drawerRows
        if (rows.isEmpty()) return
        val density = resources.displayMetrics.density
        val verticalPadding = (8 * density).toInt()
        // 圆屏：左右参照时钟文字那套算法（W/7 + 10dp）再减半收窄，底部让出圆弧
        // （跟 rootLayout 的 bottomPadding 一致），不然最后一行和右侧的"开/关"会被圆边切掉。
        // 背景仍然全宽贴底，只缩内容
        val horizontalInset = if (isRoundScreen) (contentWidth / 8) else 0
        val bottomInset = if (isRoundScreen) contentHeight / 8 else 0
        val targetBottom = if (isRoundScreen) bottomInset else verticalPadding
        if (menuDrawer.paddingLeft != horizontalInset || menuDrawer.paddingBottom != targetBottom) {
            menuDrawer.setPadding(horizontalInset, verticalPadding, horizontalInset, targetBottom)
        }
        // 圆屏的缩进全部交给抽屉这一层，行内不再叠加 XML 里那 20dp，免得两层加起来过大
        val rowPadding = if (isRoundScreen) 0 else (20 * density).toInt()
        rows.forEach { row ->
            if (row.paddingLeft != rowPadding) {
                row.setPadding(rowPadding, row.paddingTop, rowPadding, row.paddingBottom)
            }
        }
        // 行高是 XML 里写死的 48dp，这里只算滚动区能不能全放下（隐藏的行不占位）
        val visibleCount = rows.count { it.visibility == View.VISIBLE }
        val contentNeeded = visibleCount * (48 * density).toInt()
        // 圆屏底部那段圆弧不参与可用高度
        val maxHeight = ((contentHeight - bottomInset) * 0.82f).toInt()
        val scroll = findViewById<ScrollView>(R.id.drawer_scroll)
        val lp = scroll.layoutParams
        val targetHeight = minOf(contentNeeded, maxHeight)
        if (lp.height != targetHeight) {
            lp.height = targetHeight
            scroll.layoutParams = lp
        }
    }

    /** "下一张壁纸"和 desk 一样，只有轮换目录里不止一张时才出现 */
    private fun updateNextWallpaperRow() {
        val visible = listAutoWallpaperFiles().size > 1
        val row = findViewById<View>(R.id.row_next_wallpaper)
        val target = if (visible) View.VISIBLE else View.GONE
        if (row.visibility != target) row.visibility = target
    }

    private val drawerRows: List<View>
        get() = listOf(
            findViewById(R.id.row_return),
            findViewById(R.id.row_countdown),
            findViewById(R.id.row_applist),
            findViewById(R.id.row_rotation),
            findViewById(R.id.row_dark),
            findViewById(R.id.row_lyrics),
            findViewById(R.id.row_no_seconds),
            findViewById(R.id.row_24h),
            findViewById(R.id.row_keep_screen),
            findViewById(R.id.row_badge),
            findViewById(R.id.row_shrink_clock),
            findViewById(R.id.row_wallpaper),
            findViewById(R.id.row_reset_wallpaper),
            findViewById(R.id.row_next_wallpaper)
        )

    // ---------------- 播放器遮罩 ----------------

    private fun setupPlayerOverlay() {
        playerOverlay = findViewById(R.id.player_overlay)
        playerPanel = findViewById(R.id.player_panel)
        // 面板本身吃掉点击，点面板外面才算"点空白"
        playerPanel.isClickable = true
        playerCard = findViewById(R.id.player_card)
        playerCardScroll = findViewById(R.id.player_card_scroll)
        playerCardContent = findViewById(R.id.player_card_content)
        playerCardDivider = findViewById(R.id.player_card_divider)
        queuePanel = findViewById(R.id.queue_panel)
        queueList = findViewById(R.id.queue_list)
        queueFooter = findViewById(R.id.queue_footer)
        queueEmpty = findViewById(R.id.queue_empty)
        queueEmpty.setHintColor(0x99FFFFFF.toInt())
        playerCard.setOnClickListener { }
        // 列表和它里面可点的行都不要抢焦点：否则数据一变 RecyclerView 拿到焦点，
        // 外层 ScrollView 会自动滚到它那里，把上面的播放控件滚出屏幕
        playerCardScroll.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        queueList.isFocusable = false
        queueList.isFocusableInTouchMode = false
        queueList.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        queueList.layoutManager = LinearLayoutManager(this)
        queueAdapter = PlayQueueAdapter { item ->
            PlayQueueStore.jump(item.index)
            if (queueScrollStacked) playerCardScroll.scrollTo(0, 0) else queueList.scrollToPosition(0)
            scheduleOverlayAutoHide()
        }
        queueList.adapter = queueAdapter
        queueList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy == 0) return
                scheduleOverlayAutoHide()
                if (!queueScrollStacked && !recyclerView.canScrollVertically(1)) {
                    PlayQueueStore.loadMore()
                }
            }
        })
        // 小屏/圆屏上下布局时整张卡片一起滚，滚到底再补一页
        playerCardScroll.viewTreeObserver.addOnScrollChangedListener {
            scheduleOverlayAutoHide()
            if (!queueScrollStacked) return@addOnScrollChangedListener
            val child = playerCardScroll.getChildAt(0) ?: return@addOnScrollChangedListener
            val trigger = (24 * resources.displayMetrics.density).toInt()
            if (playerCardScroll.scrollY + playerCardScroll.height >= child.height - trigger) {
                PlayQueueStore.loadMore()
            }
        }
        PlayQueueStore.addListener(queueListener)
        tvSongName = findViewById(R.id.tv_song_name)
        playButton = findViewById(R.id.btn_play)
        playerOverlay.setOnClickListener { hideTransientUi() }
        findViewById<View>(R.id.overlay_scrim).setOnClickListener { hideTransientUi() }
        // 顶部歌名那一条也算"点空白"，点了就收起
        tvSongName.setOnClickListener { hideTransientUi() }
        bindPlayerButton(R.id.btn_prev, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        bindPlayerButton(R.id.btn_play, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        bindPlayerButton(R.id.btn_next, 2147483645)
        bindPlayerButton(R.id.btn_stop, KeyEvent.KEYCODE_MEDIA_STOP)
        bindPlayerButton(R.id.btn_volm, 2147483646)
        bindPlayerButton(R.id.btn_volp, 2147483647)
    }

    private fun bindPlayerButton(id: Int, keyCode: Int) {
        findViewById<View>(id).setOnClickListener {
            MeService.me?.keyHandleAction(keyCode)
            scheduleOverlayAutoHide()
        }
    }

    private fun showPlayerOverlay() {
        if (!::playerOverlay.isInitialized) return
        closeClockDrawer()
        hideCountdownOverlay()
        updatePlayerOverlay()
        // 每次打开都从播放控件开始显示（上次可能滑到了列表）
        if (::playerCardScroll.isInitialized) playerCardScroll.scrollTo(0, 0)
        if (badgeMode) {
            badgeState = BADGE_STATE_PLAYER
            // 播放器底下留着时间，收起来时一起淡掉
            setBadgeClockVisible(true)
        }
        playerOverlay.animate().cancel()
        if (playerOverlay.visibility != View.VISIBLE) {
            playerOverlay.visibility = View.VISIBLE
            playerOverlay.alpha = 0f
        }
        playerOverlay.animate().alpha(1f).setDuration(160).start()
        refreshQueueUi()
        PlayQueueStore.setActive(true)
        scheduleOverlayAutoHide()
    }

    /** 待播放列表变了：刷新列表与页脚（主线程） */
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

    /** 时间层/播放器一起收掉；吧唧模式下收完只剩壁纸 */
    private fun hideTransientUi() {
        if (badgeMode) badgeState = BADGE_STATE_WALLPAPER
        hidePlayerOverlay()
        if (badgeMode) setBadgeClockVisible(false)
    }

    private fun setBadgeClockVisible(visible: Boolean) {
        val root = findViewById<View>(R.id.root_layout)
        val target = if (visible) View.VISIBLE else View.GONE
        if (root.visibility != target) root.visibility = target
        // 圆屏那圈环形进度也算时间层的一部分，收起来时一起藏
        val progress = findViewById<CircularMusicProgressView>(R.id.circular_music_progress)
        val progressTarget = if (visible && isRoundScreen) View.VISIBLE else View.GONE
        if (progress.visibility != progressTarget) progress.visibility = progressTarget
        // 壁纸上那层压暗遮罩只给时间层用，吧唧模式只剩壁纸时一起收掉
        applyWallpaperMaskVisibility()
    }

    /** 壁纸压暗遮罩：有壁纸、且时间层在用的时候才显示 */
    private fun applyWallpaperMaskVisibility() {
        if (!::wallpaperMaskView.isInitialized) return
        val needMask = wallpaperLoaded && (!badgeMode || badgeState != BADGE_STATE_WALLPAPER)
        val target = if (needMask) View.VISIBLE else View.GONE
        if (wallpaperMaskView.visibility != target) wallpaperMaskView.visibility = target
    }

    /** 整屏单击：普通模式直接出播放器，吧唧模式按 壁纸→时间→播放器 轮 */
    private fun onClockTapped() {
        if (!badgeMode) {
            showPlayerOverlay()
            return
        }
        when (badgeState) {
            BADGE_STATE_WALLPAPER -> {
                badgeState = BADGE_STATE_CLOCK
                setBadgeClockVisible(true)
                scheduleOverlayAutoHide()
            }
            BADGE_STATE_CLOCK -> showPlayerOverlay()
            else -> hideTransientUi()
        }
    }

    private fun hidePlayerOverlay() {
        if (!::playerOverlay.isInitialized) return
        PlayQueueStore.setActive(false)
        timeHandler.removeCallbacks(overlayAutoHideRunnable)
        if (playerOverlay.visibility != View.VISIBLE) return
        playerOverlay.animate().cancel()
        playerOverlay.animate().alpha(0f).setDuration(160).withEndAction {
            if (!isFinishing && playerOverlay.visibility == View.VISIBLE && playerOverlay.alpha == 0f) {
                playerOverlay.visibility = View.GONE
            }
        }.start()
    }

    private fun scheduleOverlayAutoHide() {
        if (!::playerOverlay.isInitialized) return
        timeHandler.removeCallbacks(overlayAutoHideRunnable)
        val overlayVisible = playerOverlay.visibility == View.VISIBLE
        val badgeShowing = badgeMode && badgeState != BADGE_STATE_WALLPAPER
        if ((overlayVisible || badgeShowing) && !drawerOpen) {
            timeHandler.postDelayed(overlayAutoHideRunnable, OVERLAY_AUTO_HIDE_MILLIS)
        }
    }

    private fun updatePlayerOverlay() {
        val service = MeService.me
        setTextIfChanged(tvSongName, service?.lastEcho.orEmpty())
        playButton.isSelected = service?.shouldShowPauseIcon() == true
    }

    // ---------------- 倒计时浮窗 ----------------

    private fun setupCountdownOverlay() {
        countdownOverlay = findViewById(R.id.countdown_overlay)
        countdownCard = findViewById(R.id.countdown_card)
        countdownPanelRoot = findViewById(R.id.clock_countdown_panel)
        countdownPanel = CountdownPanel(this, countdownPanelRoot) { hideCountdownOverlay() }
        countdownCard.setOnClickListener { }
        countdownOverlay.setOnClickListener { hideCountdownOverlay() }
        findViewById<View>(R.id.countdown_scrim).setOnClickListener { hideCountdownOverlay() }
    }

    private fun showCountdownOverlay() {
        if (!::countdownOverlay.isInitialized) return
        closeClockDrawer()
        hidePlayerOverlay()
        applyCountdownLayout()
        countdownOpen = true
        countdownPanel.attach()
        countdownOverlay.animate().cancel()
        if (countdownOverlay.visibility != View.VISIBLE) {
            countdownOverlay.visibility = View.VISIBLE
            countdownOverlay.alpha = 0f
        }
        countdownOverlay.animate().alpha(1f).setDuration(160).start()
    }

    /** 收起只是隐藏，倒计时状态不动、继续跑 */
    private fun hideCountdownOverlay() {
        if (!::countdownOverlay.isInitialized || !countdownOpen) return
        countdownOpen = false
        countdownPanel.detach()
        countdownOverlay.animate().cancel()
        countdownOverlay.animate().alpha(0f).setDuration(160).withEndAction {
            if (!isFinishing && !countdownOpen &&
                countdownOverlay.visibility == View.VISIBLE && countdownOverlay.alpha == 0f
            ) {
                countdownOverlay.visibility = View.GONE
            }
        }.start()
    }

    /**
     * 倒计时浮窗的尺寸：手表级小屏铺满；圆屏和播放器卡片一样裁成圆形暗底；
     * 其余居中一张方形卡片。
     */
    private fun applyCountdownLayout() {
        if (!::countdownOverlay.isInitialized || !::countdownCard.isInitialized ||
            !::countdownPanelRoot.isInitialized || contentWidth <= 0 || contentHeight <= 0
        ) return
        val density = resources.displayMetrics.density
        val shortSidePx = minOf(contentWidth, contentHeight)
        val shortSideDp = shortSidePx / density
        val tinyScreen = shortSideDp < PLAYER_PANEL_TINY_DP
        val roundDiameter = if (isRoundScreen) {
            (contentWidth * PLAYER_PANEL_SIDE_RATIO).toInt().coerceAtLeast(0)
        } else 0
        var cardWidth: Int
        var cardHeight: Int
        var cardGravity = Gravity.CENTER
        var cardTopMargin = 0
        if (tinyScreen) {
            cardWidth = contentWidth
            cardHeight = contentHeight
        } else if (isRoundScreen) {
            // 圆屏：卡片做成和圆遮罩一样大的正方形并裁成圆形，圆心对齐 (W/2, W/2)；
            // 圆切屏底部被切掉，卡片高度不能超过屏幕底边
            val top = ((contentWidth - roundDiameter) / 2f).toInt()
            val maxHeight = (contentHeight - top).coerceAtLeast(0)
            cardWidth = roundDiameter
            cardHeight = minOf(roundDiameter, maxHeight)
            cardGravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            cardTopMargin = top
        } else {
            val sideDp = minOf(shortSideDp * 0.62f, 360f)
            val side = (sideDp * density).toInt().coerceAtMost(shortSidePx)
            cardWidth = side
            cardHeight = minOf(side, contentHeight)
        }
        val cardLp = countdownCard.layoutParams as? FrameLayout.LayoutParams
        if (cardLp != null) {
            if (cardLp.width != cardWidth || cardLp.height != cardHeight ||
                cardLp.gravity != cardGravity || cardLp.topMargin != cardTopMargin
            ) {
                cardLp.width = cardWidth
                cardLp.height = cardHeight
                cardLp.gravity = cardGravity
                cardLp.topMargin = cardTopMargin
                countdownCard.layoutParams = cardLp
            }
        }
        // 圆屏把圆遮罩挂在整屏的遮罩层上，卡片本身透明；非圆屏用整张圆角矩形卡片背景
        if (isRoundScreen) {
            val maskDiameter = if (tinyScreen) contentWidth.toFloat() else (contentWidth * PLAYER_PANEL_SIDE_RATIO)
            countdownMask.setCircle(maskDiameter, contentWidth / 2f)
            ViewCompat.setBackground(countdownOverlay, countdownMask)
            ViewCompat.setBackground(countdownCard, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                if (!tinyScreen) {
                    countdownCard.outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setOval(0, 0, view.width, view.width)
                        }
                    }
                    countdownCard.clipToOutline = true
                } else {
                    countdownCard.clipToOutline = false
                }
            }
        } else {
            ViewCompat.setBackground(countdownOverlay, null)
            countdownCard.setBackgroundResource(R.drawable.bg_player_panel)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                countdownCard.clipToOutline = false
            }
        }
        // 圆屏四个角在屏幕外，上下多留一点，别让内容被圆边切掉
        val horizontalPadding = (cardWidth * if (isRoundScreen) 0.07f else 0.08f).toInt()
        val verticalPadding = (cardHeight * if (isRoundScreen) 0.10f else 0.06f).toInt()
        if (countdownPanelRoot.paddingLeft != horizontalPadding ||
            countdownPanelRoot.paddingTop != verticalPadding
        ) {
            countdownPanelRoot.setPadding(
                horizontalPadding, verticalPadding, horizontalPadding, verticalPadding
            )
        }
    }

    // ---------------- 上滑抽屉 ----------------

    private fun setupClockDrawer() {
        menuDrawer = findViewById(R.id.menu_drawer)
        drawerScrim = findViewById(R.id.drawer_scrim)
        drawerScrim.setOnClickListener { closeClockDrawer() }
        findViewById<View>(R.id.row_return).setOnClickListener {
            closeClockDrawer()
            leaveClock()
        }
        findViewById<View>(R.id.row_applist).setOnClickListener {
            closeClockDrawer()
            startActivity(Intent(this, AppListActivity::class.java).apply {
                putExtra(HomeLauncherActivity.EXTRA_RETURN_PACKAGE, returnPackage)
            })
        }
        findViewById<View>(R.id.row_countdown).setOnClickListener {
            closeClockDrawer()
            showCountdownOverlay()
        }
        findViewById<View>(R.id.row_rotation).setOnClickListener { rotateScreen() }
        findViewById<View>(R.id.row_dark).setOnClickListener { toggleDarkMode() }
        findViewById<View>(R.id.row_lyrics).setOnClickListener { toggleLyrics() }
        findViewById<View>(R.id.row_no_seconds).setOnClickListener { toggleShowSeconds() }
        findViewById<View>(R.id.row_24h).setOnClickListener { toggle24Hour() }
        findViewById<View>(R.id.row_keep_screen).setOnClickListener { toggleKeepScreenOn() }
        findViewById<View>(R.id.row_badge).setOnClickListener { toggleBadgeMode() }
        findViewById<View>(R.id.row_shrink_clock).setOnClickListener { cycleShrinkClock() }
        findViewById<View>(R.id.row_wallpaper).setOnClickListener {
            closeClockDrawer()
            chooseWallpaper()
        }
        findViewById<View>(R.id.row_reset_wallpaper).setOnClickListener { resetWallpaperToDefault() }
        findViewById<View>(R.id.row_next_wallpaper).setOnClickListener { advanceAutoWallpaper() }
    }

    private fun openClockDrawer() {
        if (!::menuDrawer.isInitialized || drawerOpen) return
        timeHandler.removeCallbacks(overlayAutoHideRunnable)
        hidePlayerOverlay()
        hideCountdownOverlay()
        if (badgeMode) {
            // 抽屉开在壁纸上，关掉之后回到只显示壁纸
            badgeState = BADGE_STATE_WALLPAPER
            setBadgeClockVisible(false)
        }
        updateDrawerValues()
        // 壁纸目录可能刚变过，行数和高度都要重算
        updateNextWallpaperRow()
        applyDrawerLayout()
        drawerFocusPressConsumed = false
        drawerOpen = true
        drawerScrim.visibility = View.VISIBLE
        drawerScrim.alpha = 0f
        drawerScrim.animate().alpha(1f).setDuration(180).start()
        menuDrawer.visibility = View.VISIBLE
        // 每次滑出都从第一项开始，不保留上次的滚动位置
        findViewById<ScrollView>(R.id.drawer_scroll).scrollTo(0, 0)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(contentWidth.coerceAtLeast(1), View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(contentHeight.coerceAtLeast(1), View.MeasureSpec.AT_MOST)
        menuDrawer.measure(widthSpec, heightSpec)
        menuDrawer.translationY = menuDrawer.measuredHeight.toFloat()
        menuDrawer.animate().translationY(0f).setDuration(180).start()
    }

    private fun closeClockDrawer() {
        if (!::menuDrawer.isInitialized || !drawerOpen) return
        drawerOpen = false
        // 焦点留在收起的行上会一直"闪"，收起来就交还给窗口
        drawerRows.firstOrNull { it.hasFocus() }?.clearFocus()
        menuDrawer.animate().cancel()
        val hideOffset = if (menuDrawer.height > 0) menuDrawer.height else menuDrawer.measuredHeight
        drawerScrim.animate().alpha(0f).setDuration(150).withEndAction {
            if (!drawerOpen) drawerScrim.visibility = View.GONE
        }.start()
        menuDrawer.animate().translationY(hideOffset.toFloat()).setDuration(150).withEndAction {
            if (!drawerOpen) menuDrawer.visibility = View.GONE
        }.start()
    }

    private fun updateDrawerValues() {
        findViewById<TextView>(R.id.tv_dark_value).text = if (isDarkModeOn()) "开" else "关"
        findViewById<TextView>(R.id.tv_lyrics_value).text =
            if (MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)) "开" else "关"
        findViewById<TextView>(R.id.tv_no_seconds_value).text =
            if (MeSettings.isEnabled(this, MeSettings.KEY_TSS)) "开" else "关"
        findViewById<TextView>(R.id.tv_24h_value).text =
            if (MeSettings.isEnabled(this, MeSettings.KEY_T24)) "开" else "关"
        findViewById<TextView>(R.id.tv_keep_screen_value).text =
            if (MeSettings.isEnabled(this, MeSettings.KEY_DESK_KEEP_SCREEN_ON)) "开" else "关"
        findViewById<TextView>(R.id.tv_badge_value).text = if (badgeMode) "开" else "关"
        findViewById<TextView>(R.id.tv_shrink_value).text =
            if (shrinkClock > 0) shrinkClock.toString() else "关"
    }

    /** 暗色模式开 = 时钟亮色主题关（和 main 菜单里那个开关同一套变量） */
    private fun isDarkModeOn(): Boolean = !MeSettings.isEnabled(this, MeSettings.KEY_WHITE)

    private fun toggleDarkMode() {
        MeSettings.setEnabled(this, MeSettings.KEY_WHITE, isDarkModeOn())
        // 只换颜色，不切 AppCompat 的夜间模式，避免整个界面重载
        applyClockThemeColors()
        updateDrawerValues()
    }

    /** 亮色/暗色就地换色：背景和时钟文字跟着来，不重载 Activity */
    private fun applyClockThemeColors() {
        val dark = isDarkModeOn()
        val background = if (dark) Color.BLACK else Color.WHITE
        val foreground = if (dark) Color.WHITE else Color.BLACK
        window.setBackgroundDrawable(ColorDrawable(background))
        findViewById<TextView>(R.id.tv_top).setTextColor(foreground)
        findViewById<TextView>(R.id.tv_time).setTextColor(foreground)
        findViewById<TextView>(R.id.tv_date).setTextColor(foreground)
    }

    private fun toggleLyrics() {
        val enabled = !MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)
        MeSettings.setEnabled(this, MeSettings.KEY_LYRICS, enabled)
        showLyrics = enabled
        MeService.me?.syncLyricsSetting()
        applyClockTopBarLayout(true)
        updateDrawerValues()
    }

    private fun toggleShowSeconds() {
        val enabled = !MeSettings.isEnabled(this, MeSettings.KEY_TSS)
        MeSettings.setEnabled(this, MeSettings.KEY_TSS, enabled)
        applyClockTimeFormat()
        updateDrawerValues()
    }

    private fun toggle24Hour() {
        val enabled = !MeSettings.isEnabled(this, MeSettings.KEY_T24)
        MeSettings.setEnabled(this, MeSettings.KEY_T24, enabled)
        applyClockTimeFormat()
        updateDrawerValues()
    }

    /** 按"不显示秒/24小时制"和当前布局重算时间格式，改完立刻生效 */
    private fun applyClockTimeFormat() {
        val flag24 = MeSettings.isEnabled(this, MeSettings.KEY_T24)
        val showSeconds = !MeSettings.isEnabled(this, MeSettings.KEY_TSS)
        val hour = if (flag24) "H:mm" else "h:mm"
        // 圆屏走横屏格式（时间一行）；不是圆屏才看比例决定竖屏格式，竖屏时秒单独一行。
        // 缩小时钟生效时也按横屏走，时间和日期都不换行
        // 日期一直是"12月1日 周二"，要不要换行由 tvDate 的 maxLines 按内容决定
        val portraitFormat = isVerticalLayout && !isRoundScreen && shrinkClock == 0
        sdfHmsmde = if (portraitFormat && showSeconds) {
            SimpleDateFormat("$hour\nss.M月d日 E")
        } else if (portraitFormat) {
            // 不显示秒时用MD3锁屏时钟风格
            SimpleDateFormat((if (flag24) "HH" else "hh") + "\nmm.M月d日 E")
        } else {
            SimpleDateFormat(if (showSeconds) "$hour:ss.M月d日 E" else "$hour.M月d日 E")
        }
        findViewById<TextView>(R.id.tv_time).maxLines = if (portraitFormat) 2 else 1
    }

    /** 保持亮屏，设置项和 DeskActivity 共用同一个 key */
    private fun toggleKeepScreenOn() {
        val enabled = !MeSettings.isEnabled(this, MeSettings.KEY_DESK_KEEP_SCREEN_ON)
        MeSettings.setEnabled(this, MeSettings.KEY_DESK_KEEP_SCREEN_ON, enabled)
        applyKeepScreenOn(enabled)
        updateDrawerValues()
    }

    private fun applyKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** 吧唧模式：默认只显示壁纸，点一下出时间，再点一下出播放器 */
    private fun toggleBadgeMode() {
        badgeMode = !badgeMode
        MeSettings.setEnabled(this, MeSettings.KEY_BADGE_MODE, badgeMode)
        timeHandler.removeCallbacks(overlayAutoHideRunnable)
        if (badgeMode) {
            badgeState = BADGE_STATE_WALLPAPER
            hidePlayerOverlay()
            setBadgeClockVisible(false)
        } else {
            badgeState = BADGE_STATE_CLOCK
            setBadgeClockVisible(true)
        }
        updateDrawerValues()
    }

    /**
     * 缩小时钟：0→1→2…→10→0，分母是"数字 + 2"。
     * 缩小之后顶部条收起，歌词没地方显示了，所以顺手把歌词关一次（不锁定，用户还能再打开）。
     */
    private fun cycleShrinkClock() {
        shrinkClock = if (shrinkClock >= 10) 0 else shrinkClock + 1
        MeSettings.setInt(this, MeSettings.KEY_CLOCK_SHRINK, shrinkClock)
        if (shrinkClock > 0 && MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)) {
            MeSettings.setEnabled(this, MeSettings.KEY_LYRICS, false)
            showLyrics = false
            MeService.me?.syncLyricsSetting()
        }
        // 缩小开关会改变时间/日期要不要换行，格式得跟着重算
        applyClockTimeFormat()
        // 圆屏上缩小与否决定上下边距（贴边 / H/8），可用高度跟着变
        applyRoundVerticalLayout()
        applyClockTopBarLayout(true)
        updateDrawerValues()
    }

    private fun rotateScreen() {
        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT && !screenReverseFlag) {
            screenReverseFlag = true
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        } else if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE && !screenReverseFlag) {
            screenReverseFlag = true
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        } else if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT && screenReverseFlag) {
            // 重载会自动 screenReverseFlag = false
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            // 重载会自动 screenReverseFlag = false
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    // ---------------- 整屏手势 ----------------

    private fun setupClockGestures() {
        val touchLayer = findViewById<View>(R.id.clock_touch_layer)
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                // 小智启用时把单击延后到"确认不是双击"再执行，给双击唤醒让路；
                // 未启用时保持原来的零延迟
                if (MeSettings.xiaozhiEnabled) return false
                onClockTapped()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!MeSettings.xiaozhiEnabled) return false
                onClockTapped()
                return true
            }

            /** 双击：唤醒小智（会话中则打断重听） */
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val handled = XiaozhiAssistant.smartToggle()
                if (handled) MeService.me?.print2LogView("双击时间区 唤醒小智")
                return handled
            }

            /** 长按：熄屏 */
            override fun onLongPress(e: MotionEvent?) {
                lockScreen()
            }

            /** 上滑：拉出抽屉 */
            override fun onFling(
                e1: MotionEvent,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                val diffY = e2.y - e1.y
                if (diffY < -100 && velocityY < -100) {
                    openClockDrawer()
                    return true
                }
                return false
            }
        })
        touchLayer.setOnTouchListener { v, event ->
            // 左右边缘 8% 内按下：整次手势归边缘滑动，不再喂给 GestureDetector
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val w = v.width
                    val edge = w * SIDE_GESTURE_WIDTH_RATIO
                    sideGesture = when {
                        w <= 0 -> SIDE_GESTURE_NONE
                        event.x <= edge -> SIDE_GESTURE_BRIGHTNESS
                        event.x >= w - edge -> SIDE_GESTURE_VOLUME
                        else -> SIDE_GESTURE_NONE
                    }
                    if (sideGesture != SIDE_GESTURE_NONE) {
                        sideGestureStartY = event.y
                        sideGestureLastValue = -1
                        if (sideGesture == SIDE_GESTURE_BRIGHTNESS) {
                            beginBrightnessGesture()
                        } else {
                            sideGestureStartVolume = currentVolumePercent()
                        }
                        return@setOnTouchListener true
                    }
                }
                MotionEvent.ACTION_MOVE -> if (sideGesture != SIDE_GESTURE_NONE) {
                    updateSideGesture(event.y, v.height)
                    return@setOnTouchListener true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (sideGesture != SIDE_GESTURE_NONE) {
                    sideGesture = SIDE_GESTURE_NONE
                    return@setOnTouchListener true
                }
            }
            // 非边缘手势（或边缘手势之外的事件）：始终消费，保证所有事件都喂给 GestureDetector（双击才判得出来）
            detector.onTouchEvent(event)
            true
        }
    }

    // ---------------- 左右边缘滑动：左亮度、右音量 ----------------

    /** 媒体音量百分比 0~100，和 Desk 的 volumePercentView 同一套换算 */
    private fun currentVolumePercent(): Int {
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return 0
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return 0
        return (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max)
            .roundToInt()
            .coerceIn(0, 100)
    }

    private fun setVolumePercent(percent: Int) {
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        val volume = (max * percent.coerceIn(0, 100) / 100f).roundToInt()
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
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
                setVolumePercent(target)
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

    private fun lockScreen() {
        val devicePolicyManager = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val adminComponentName = ComponentName(this, MeDeviceAdminReceiver::class.java)
        if (devicePolicyManager.isAdminActive(adminComponentName)) {
            try {
                devicePolicyManager.lockNow()
            } catch (e: Exception) {
                showMsg("锁屏失败: ${e.message}")
            }
        }
    }

    // ---------------- 设置壁纸（和 DeskActivity 同一套文件） ----------------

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
            contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null)?.use {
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
                timeHandler.post { onWallpaperSaved() }
            } catch (e: Exception) {
                timeHandler.post { Toast.makeText(this, "壁纸设置失败：${e.message}", Toast.LENGTH_LONG).show() }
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
                timeHandler.post { onWallpaperSaved() }
            } catch (e: Exception) {
                timeHandler.post { Toast.makeText(this, "壁纸设置失败：${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun onWallpaperSaved() {
        pendingWallpaperUri = null
        loadClockWallpaper()
        Toast.makeText(this, "壁纸已设置", Toast.LENGTH_SHORT).show()
    }

    /**
     * 恢复默认壁纸：把手动设置的 desk.jpg / desk.mp4 删掉，回到轮换目录或纯背景。
     * 这两个文件是和 desk 共用的，desk 下次 onResume 会跟着变回默认。
     */
    private fun resetWallpaperToDefault() {
        Thread {
            try {
                File(filesDir, "desk.jpg").delete()
                File(filesDir, "desk.mp4").delete()
                timeHandler.post {
                    if (isFinishing) return@post
                    loadClockWallpaper()
                    Toast.makeText(this, "已恢复默认壁纸", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                timeHandler.post {
                    Toast.makeText(this, "恢复默认壁纸失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun scheduleHourlyWallpaperUpdates() {
        timeHandler.removeCallbacks(hourlyWallpaperRunnable)
        val remainder = System.currentTimeMillis() % HOUR_MILLIS
        val delay = (HOUR_MILLIS - remainder).coerceAtLeast(1000L)
        timeHandler.postDelayed(hourlyWallpaperRunnable, delay)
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
            loadClockWallpaper()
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
        loadClockWallpaper()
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

    private fun loadClockWallpaper() {
        if (isFinishing) return
        hideClockWallpaper()
        val auto = selectAutoWallpaper()
        val savedVideo = File(filesDir, "desk.mp4")
        val selected = auto ?: savedVideo.takeIf { it.isFile } ?: File(filesDir, "desk.jpg")
        if (selected.extension.equals("mp4", ignoreCase = true)) {
            videoWallpaperFile = selected
            wallpaperVideoView.visibility = if (FramebufferFrameRenderer.isStreaming()) View.GONE else View.VISIBLE
            wallpaperLoaded = true
            applyWallpaperMaskVisibility()
            startVideoWallpaper()
            return
        }
        loadImageWallpaper(selected, auto != null)
    }

    private fun loadImageWallpaper(selected: File, fallbackToSaved: Boolean) {
        val width = wallpaperView.width.coerceAtLeast(resources.displayMetrics.widthPixels)
        val height = wallpaperView.height.coerceAtLeast(resources.displayMetrics.heightPixels)
        // GIF 走系统的动图解码，BitmapFactory 只解第一帧所以不能用
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isGifWallpaper(selected)) {
            val animated = decodeAnimatedWallpaper(selected, width, height)
            if (animated != null) {
                showAnimatedWallpaper(animated)
                return
            }
        }
        val bitmap = decodeSampledFileSafely(selected, width, height)
            ?: if (fallbackToSaved) {
                decodeSampledFileSafely(File(filesDir, "desk.jpg"), width, height)
            } else {
                null
            }

        if (bitmap == null) {
            hideClockWallpaper()
            return
        }

        val old = wallpaperBitmap
        wallpaperBitmap = bitmap
        stopWallpaperAnimation()
        wallpaperAnimatedDrawable = null
        wallpaperView.setImageBitmap(bitmap)
        wallpaperView.visibility = View.VISIBLE
        wallpaperLoaded = true
        applyWallpaperMaskVisibility()
        if (old != null && old !== bitmap && !old.isRecycled) old.recycle()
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
        wallpaperLoaded = true
        applyWallpaperMaskVisibility()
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

    private fun hideClockWallpaper() {
        releaseWallpaperPlayer()
        videoWallpaperFile = null
        wallpaperLoaded = false
        wallpaperVideoView.visibility = View.GONE
        wallpaperView.visibility = View.GONE
        wallpaperMaskView.visibility = View.GONE
        stopWallpaperAnimation()
        wallpaperAnimatedDrawable = null
        wallpaperView.setImageDrawable(null)
        wallpaperBitmap?.let { if (!it.isRecycled) it.recycle() }
        wallpaperBitmap = null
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
        hideClockWallpaper()
        loadImageWallpaper(File(filesDir, "desk.jpg"), false)
        showMsg("视频壁纸播放失败")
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

    internal fun setFramebufferStreaming(active: Boolean) {
        if (active) {
            releaseWallpaperPlayer()
            wallpaperVideoView.visibility = View.GONE
            if (FramebufferVideoRenderer.isActive()) showFramebufferVideoView()
        } else {
            hideFramebufferVideoView()
            startVideoWallpaper()
        }
    }

    internal fun showFramebufferVideoView() {
        if (isFinishing) return
        val content = findViewById<FrameLayout>(android.R.id.content)
        // 黑色留边由外层容器负责，SurfaceView 只负责画面本身。
        val container = framebufferVideoContainer ?: FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            content.addView(this)
        }.also { framebufferVideoContainer = it }
        val view = framebufferVideoView ?: FramebufferVideoSurfaceView(this).apply {
            val self = this
            contentDescription = "电脑屏幕串流"
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply { gravity = android.view.Gravity.CENTER }
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    FramebufferVideoRenderer.onSurfaceCreated(holder, self)
                }

                override fun surfaceChanged(
                    holder: SurfaceHolder,
                    format: Int,
                    width: Int,
                    height: Int
                ) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    FramebufferVideoRenderer.onSurfaceDestroyed(holder, self)
                }
            })
            container.addView(this)
        }
        framebufferVideoView = view
        container.visibility = View.VISIBLE
        view.visibility = View.VISIBLE
        view.post {
            val holder = view.holder
            if (FramebufferVideoRenderer.isActive() && holder.surface.isValid) {
                FramebufferVideoRenderer.onSurfaceCreated(holder, view)
            }
        }
    }

    internal fun hideFramebufferVideoView() {
        val container = framebufferVideoContainer
        framebufferVideoContainer = null
        framebufferVideoView = null
        (container?.parent as? android.view.ViewGroup)?.removeView(container)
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
        val content = findViewById<FrameLayout>(android.R.id.content)
        val overlay = framebufferOverlay ?: ImageView(this).apply {
            contentDescription = "电脑屏幕串流"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            content.addView(this)
        }.also { framebufferOverlay = it }
        val previous = framebufferBitmap
        framebufferBitmap = bitmap
        overlay.setImageBitmap(bitmap)
        return previous
    }

    internal fun hideFramebufferFrame() {
        hideFramebufferVideoView()
        framebufferOverlay?.let { overlay ->
            (overlay.parent as? android.view.ViewGroup)?.removeView(overlay)
            overlay.setImageDrawable(null)
        }
        framebufferOverlay = null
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
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, width, height)
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    private fun calculateSampleSize(sourceWidth: Int, sourceHeight: Int, width: Int, height: Int): Int {
        var sample = 1
        while (sourceWidth / (sample * 2) >= width && sourceHeight / (sample * 2) >= height) {
            sample *= 2
        }
        return sample
    }

    private fun setupClockTextAutoSize(tvTop: TextView, tvTime: TextView, tvDate: TextView) {
        // 修改字号需要同步修改
        setUniformAutoSize(tvTop, 8, 80)
        setUniformAutoSize(tvTime, 18, 400)
        setUniformAutoSize(tvDate, 8, 80)
    }

    private fun setUniformAutoSize(textView: TextView, minSp: Int, maxSp: Int) {
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            textView,
            minSp,
            maxSp,
            1,
            TypedValue.COMPLEX_UNIT_SP
        )
    }


    private fun updateMusicProgress(
        seekBar: SeekBar,
        positionView: TextView,
        durationView: TextView,
        position: Int?,
        duration: Int
    ) {
        if (position == null || duration <= 0) {
            if (seekBar.max != 0) seekBar.max = 0
            if (seekBar.progress != 0) seekBar.progress = 0
            if (seekBar.isEnabled) seekBar.isEnabled = false
            val emptyTime = formatMusicTime(0)
            setTextIfChanged(positionView, emptyTime)
            setTextIfChanged(durationView, emptyTime)
            return
        }

        if (!seekBar.isEnabled) seekBar.isEnabled = true
        if (seekBar.max != duration) {
            seekBar.max = duration
        }
        if (!isUserSeeking) {
            val progress = position.coerceIn(0, duration)
            if (seekBar.progress != progress) seekBar.progress = progress
            setTextIfChanged(positionView, formatMusicTime(position))
        }
        setTextIfChanged(durationView, formatMusicTime(duration))
    }

    private fun setTextIfChanged(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    private fun seekMusicTo(target: Int) {
        MeService.me?.seekPlaybackTo(target)
    }

    private fun formatMusicTime(millis: Int): String {
        val totalSeconds = millis.coerceAtLeast(0) / 1000
        val hours = totalSeconds / 3600
        val minutes = totalSeconds % 3600 / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%d:%02d", minutes, seconds)
        }
    }

    private fun setFullscreen() {
        // 这个音箱刚需overscan，为了这个特殊处理一下
        if (Build.MODEL == "HPN_XH") {
            window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        } else {
            window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION         // 添加此行以隐藏导航栏
                            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)


            // 新版Android
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            // false时按钮会显示到挖孔的区域
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, window.decorView).let { controller ->
                controller.hide(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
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

    override fun onDestroy() {
        isActivityStarted = false
        CountdownStore.removeListener(countdownListener)
        if (::countdownPanel.isInitialized) countdownPanel.detach()
        if (::queueAdapter.isInitialized) PlayQueueStore.removeListener(queueListener)
        PlayQueueStore.setActive(false)
        window.decorView.removeCallbacks(fullscreenRestoreRunnable)
        XiaozhiCaption.removeListener(xiaozhiCaptionListener)
//        mediaButtonReceiverDestroy()
        // 时间计时器回收
        resetConfirmKeyLongPress()
        timeHandler.removeCallbacks(hourlyWallpaperRunnable)
        timeHandler.removeCallbacks(overlayAutoHideRunnable)
        if (runnable != null) {
            timeHandler.removeCallbacks(runnable!!)
        }
        hideFramebufferFrame()
        if (::wallpaperView.isInitialized) hideClockWallpaper()
//        stopService(Intent(this, MeService::class.java))
//        Toast.makeText(this, "${this.getString(R.string.app_name)} 在后台运行", Toast.LENGTH_SHORT).show()
        me = null
        super.onDestroy()
    }

    /**
     * 确认键在这里自己扛：900ms 长按拉出抽屉（和 desk 上打开菜单同一套），
     * 单击播放暂停、双击唤醒小智照旧，所以 DPAD_CENTER 不再交给 MeService.
     */
    override fun dispatchKeyEvent(keyEvent: KeyEvent?): Boolean {
        if (keyEvent == null) return false
        // 抽屉开着：确认键落在焦点行上，上下键在行之间移动（同在 desk 菜单里用确认键选中）
        if (drawerOpen) {
            when (keyEvent.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER -> {
                    when (keyEvent.action) {
                        KeyEvent.ACTION_DOWN -> {
                            // 拉出抽屉的那次长按还没抬起，重复的按下直接丢
                            if (confirmKeyLongPressTriggered) return true
                            if (!menuDrawer.hasFocus() && moveDrawerFocus(true)) {
                                // 焦点还没进抽屉：这一次只给高亮，不当成点击
                                drawerFocusPressConsumed = true
                                return true
                            }
                            return super.dispatchKeyEvent(keyEvent)
                        }
                        KeyEvent.ACTION_UP -> {
                            if (confirmKeyLongPressTriggered) {
                                // 长按开抽屉的那一次抬起，吞掉，别去点第一行
                                resetConfirmKeyLongPress()
                                return true
                            }
                            if (drawerFocusPressConsumed) {
                                drawerFocusPressConsumed = false
                                return true
                            }
                            return super.dispatchKeyEvent(keyEvent)
                        }
                    }
                    return super.dispatchKeyEvent(keyEvent)
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (keyEvent.action == KeyEvent.ACTION_DOWN) {
                        return moveDrawerFocus(keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                    }
                    return true
                }
            }
        }
        if (keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            when (keyEvent.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (keyEvent.repeatCount == 0 && confirmKeyDownCode == 0) {
                        // 小智启用时先判双击：第二击直接唤醒，不排抽屉也不排队单击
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
                        confirmKeyDownCode = keyEvent.keyCode
                        confirmKeyLongPressTriggered = false
                        keyHandler.postDelayed(confirmKeyLongPressRunnable, CONFIRM_LONG_PRESS_DELAY_MS)
                    }
                    return true
                }
                KeyEvent.ACTION_UP -> {
                    if (xiaozhiPressConsumed) {
                        xiaozhiPressConsumed = false
                        return true
                    }
                    if (confirmKeyDownCode == keyEvent.keyCode) {
                        keyHandler.removeCallbacks(confirmKeyLongPressRunnable)
                        val wasLongPress = confirmKeyLongPressTriggered
                        resetConfirmKeyLongPress()
                        if (wasLongPress) return true
                        if (MeSettings.xiaozhiEnabled) {
                            // 启用双击后单击要等一个双击窗口，确认不是双击再执行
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
                                    keyHandler.postDelayed(runnable, XIAOZHI_DOUBLE_CLICK_WINDOW_MS)
                                    return true
                                }
                                else -> return true
                            }
                        }
                        MeService.me?.keyHandleAction(KeyEvent.KEYCODE_DPAD_CENTER)
                        return true
                    }
                    return true
                }
            }
            return super.dispatchKeyEvent(keyEvent)
        }
        when (keyEvent.action) {
            KeyEvent.ACTION_DOWN -> {
                if (MeService.me?.keyHandle(keyEvent.keyCode, true, keyEvent.repeatCount) == true) {
                    return true
                }
            }
            KeyEvent.ACTION_UP -> {
                if (MeService.me?.keyHandle(keyEvent.keyCode, false, keyEvent.repeatCount) == true) {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(keyEvent)
    }

    private fun resetConfirmKeyLongPress() {
        keyHandler.removeCallbacks(confirmKeyLongPressRunnable)
        pendingCenterClickRunnable?.let { keyHandler.removeCallbacks(it) }
        pendingCenterClickRunnable = null
        xiaozhiClickGate.reset()
        confirmKeyDownCode = 0
        confirmKeyLongPressTriggered = false
    }

    /**
     * 抽屉里的焦点行：焦点还没进来时先落到第一行（或者反向时的最后一行），
     * 之后每次上下移动一行，到头就停住，不循环。
     */
    private fun moveDrawerFocus(forward: Boolean): Boolean {
        val rows = drawerRows.filter { it.visibility == View.VISIBLE }
        if (rows.isEmpty()) return false
        val current = rows.indexOfFirst { it.hasFocus() }
        val next = when {
            current < 0 -> if (forward) 0 else rows.lastIndex
            forward -> (current + 1).coerceAtMost(rows.lastIndex)
            else -> (current - 1).coerceAtLeast(0)
        }
        return rows[next].requestFocus()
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
                    MediaSessionCompat(this@ClockActivity, "WorkdayAlarmClock", this, null).apply {
                        //指明支持的按键信息类型
                        setFlags(
                            MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
                        )

                        setCallback(object : MediaSessionCompat.Callback() {
                            override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
                                MeMediaButtonReceiver().onReceive(this@ClockActivity, mediaButtonEvent)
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

    /**
     * 圆屏的圆遮罩，挂在整屏的 playerOverlay 上，所有尺寸都取当前 activity 坐标（与物理朝向无关）：
     * 圆心固定在 (W/2, W/2)，直径由 activity 传入（非全屏 = W × 0.88，小屏全屏 = W），
     * 当前屏幕比圆矮时（圆切屏）只在当前底边被裁。用 shape=oval 会被拉成椭圆，所以自己画。
     */
    private class CircleMaskDrawable(color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        private var circleDiameter = 0f
        private var circleCenterY = 0f

        fun setCircle(diameter: Float, centerY: Float) {
            if (circleDiameter == diameter && circleCenterY == centerY) return
            circleDiameter = diameter
            circleCenterY = centerY
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            if (circleDiameter <= 0f) return
            canvas.drawCircle(bounds.exactCenterX(), circleCenterY, circleDiameter / 2f, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
