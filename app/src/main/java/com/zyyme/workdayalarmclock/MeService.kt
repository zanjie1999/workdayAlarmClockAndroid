package com.zyyme.workdayalarmclock

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.app.admin.DevicePolicyManager
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.Camera
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.support.v4.media.session.PlaybackStateCompat
import android.util.DisplayMetrics
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.zyyme.workdayalarmclock.applist.AppListActivity
import com.zyyme.workdayalarmclock.camera.AmbientBrightnessController
import com.zyyme.workdayalarmclock.camera.LightSensorScreenController
import com.zyyme.workdayalarmclock.camera.CameraSizes
import com.zyyme.workdayalarmclock.camera.CameraStreamFormat
import com.zyyme.workdayalarmclock.camera.CameraStreamKey
import com.zyyme.workdayalarmclock.camera.FramebufferFrameRenderer
import com.zyyme.workdayalarmclock.camera.MjpegCameraPipeline
import com.zyyme.workdayalarmclock.camera.CameraHttpServer
import com.zyyme.workdayalarmclock.womic.WomicMicServer
import com.zyyme.workdayalarmclock.xiaozhi.DoubleClickGate
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiAssistant
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiCaption
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiDeviceInfo
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiHost
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.PrintWriter
import java.lang.reflect.Method
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.LockSupport
import kotlin.collections.iterator
import kotlin.jvm.java
import kotlin.math.sqrt

/**
 * 后台服务
 * 维持工作咩闹钟二进制文件运行
 */
class MeService : Service() {
    private data class LyricLine(val timeMs: Int, val text: String)

    private enum class PlayerState {
        IDLE,
        PREPARING,
        PREPARED,
        PLAYING,
        PAUSED,
        BUFFERING,
        ERROR
    }

    companion object {
//        var mediaButtonReceiverHandler: Handler? = null
        var me: MeService? = null

        /**
         * 唤醒用的 CPU 锁。放在静态里是因为闹钟广播可能是冷启动拉起的进程，
         * 那时 MeService 实例还不存在，但锁必须马上拿到。
         */
        private var wakeLockNext: PowerManager.WakeLock? = null
        private val nextWakeWifiLockGuard = Any()
        private val nextWakeWifiHandler = Handler(Looper.getMainLooper())
        private var nextWakeWifiLock: WifiManager.WifiLock? = null
        private var nextWakeWifiRelease: Runnable? = null

        fun acquireNextWakeLock(context: Context) {
            val appContext = context.applicationContext
            val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLockNext == null) {
                wakeLockNext = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "workDayAlarmClock:NextWake"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            wakeLockNext?.acquire(NEXT_WAKE_LOCK_MS)
        }

        /**
         * 预唤醒期间保持已经启用的 Wi-Fi 无线电工作，并在正式唤醒后延长一段时间，
         * 给系统重连和 Go 发起网络请求留余量。WifiLock 不会打开用户关闭的 Wi-Fi。
         */
        fun acquireNextWakeWifiLock(context: Context) {
            val appContext = context.applicationContext
            synchronized(nextWakeWifiLockGuard) {
                try {
                    if (nextWakeWifiLock == null) {
                        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                        nextWakeWifiLock = wifiManager.createWifiLock(
                            WifiManager.WIFI_MODE_FULL,
                            "workDayAlarmClock:NextWakeWifi"
                        ).apply {
                            setReferenceCounted(false)
                        }
                    }
                    if (nextWakeWifiLock?.isHeld != true) {
                        nextWakeWifiLock?.acquire()
                    }

                    nextWakeWifiRelease?.let(nextWakeWifiHandler::removeCallbacks)
                    val release = Runnable {
                        synchronized(nextWakeWifiLockGuard) {
                            if (nextWakeWifiLock?.isHeld == true) {
                                nextWakeWifiLock?.release()
                            }
                            nextWakeWifiRelease = null
                        }
                    }
                    nextWakeWifiRelease = release
                    nextWakeWifiHandler.postDelayed(release, NEXT_WAKE_WIFI_LOCK_MS)
                } catch (e: Exception) {
                    Log.w("workdayAlarmClock", "下次唤醒 WiFi 锁获取失败", e)
                }
            }
        }

        val logBuilder = StringBuilder()

        private const val DEFAULT_CONSOLE_PORT_SUFFIX = ":8080"

        /** Go 输出的 Web 端口（含冒号，如 :8080），收到 PORT 行后更新 */
        @Volatile private var consolePortSuffix = DEFAULT_CONSOLE_PORT_SUFFIX

        /** Go 启动后输出 PORT 8080 这样的行，这里只记录端口，IP 每次按当前网络实时获取 */
        fun onConsolePort(value: String) {
            val port = value.trim().toIntOrNull() ?: return
            if (port in 1..65535) {
                consolePortSuffix = ":$port"
            }
        }

        fun getRealtimeIp(): String {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val intf = interfaces.nextElement()
                    if (!intf.isUp || intf.isLoopback) continue
                    for (addr in intf.inetAddresses) {
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            return addr.hostAddress
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("workdayAlarmClock", "获取IP失败", e)
            }
            return "在Wi-Fi设置查看IP"
        }

        private fun isIpv4(ip: String): Boolean {
            val parts = ip.split(".")
            if (parts.size != 4) return false
            return parts.all { p ->
                p.isNotEmpty() && p.length <= 3 && (p.toIntOrNull() ?: -1) in 0..255
            }
        }

        /** 当前设备实时 IP + Go 保存的端口；拿不到 IP 时回退本机默认地址 */
        fun consoleHostUrl(): String {
            val ip = getRealtimeIp()
            return if (isIpv4(ip)) "http://$ip$consolePortSuffix" else "http://127.0.0.1$consolePortSuffix"
        }

        fun consoleUrl(path: String): String = consoleHostUrl() + path

        /** 本机回环地址 + Go 端口：内置浏览器、本机音频这类不用走局域网 IP 的地方用 */
        fun consoleLocalUrl(): String = "http://127.0.0.1$consolePortSuffix"

        fun consoleLocalUrl(path: String): String = consoleLocalUrl() + path

        const val ACTION_PLAY = "com.zyyme.workdayalarmclock.ACTION_PLAY"
        const val ACTION_NEXT = "com.zyyme.workdayalarmclock.ACTION_NEXT"
        const val ACTION_PREVIOUS = "com.zyyme.workdayalarmclock.ACTION_PREVIOUS"
        const val ACTION_STOP = "com.zyyme.workdayalarmclock.ACTION_STOP"
        const val ACTION_WAKE = "com.zyyme.workdayalarmclock.ACTION_WAKE"

        /** 提前唤醒：拉起服务并短暂保持 CPU、Wi-Fi 可用，给网络重连留时间，不发 wake */
        const val ACTION_PREWAKE = "com.zyyme.workdayalarmclock.ACTION_PREWAKE"

        /** 倒计时到点（CountdownStore 排的系统闹钟触发） */
        const val ACTION_COUNTDOWN_DONE = "com.zyyme.workdayalarmclock.ACTION_COUNTDOWN_DONE"

        /** 预唤醒提前量 */
        private const val PRE_WAKE_LEAD_MS = 60_000L
        /** CPU 唤醒锁时长；预唤醒和正式唤醒会分别续期 */
        private const val NEXT_WAKE_LOCK_MS = 75_000L
        /** 预唤醒及正式唤醒后为网络重连保留 Wi-Fi 的时长 */
        private const val NEXT_WAKE_WIFI_LOCK_MS = 75_000L

        const val ACTION_FORWARD = "com.zyyme.workdayalarmclock.ACTION_FORWARD"

        const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_CHANNEL_ID = "me_bg_media"
        private const val MAX_PLAYBACK_RETRIES = 1
        private const val PLAYBACK_RETRY_DELAY_MS = 1000L
        private const val PLAYBACK_RESUME_REWIND_MS = 2000
        private const val PLAYBACK_CHECKPOINT_INTERVAL_MS = 1000L
        /** PLAYAT 阻塞等待开播的上限和末端自旋窗口 单位是毫秒和纳秒 */
        private const val MAX_SYNC_BLOCK_MS = 10000L
        private const val SPIN_NANOS = 1_500_000L
        /** 开播后再按时间基准校正一次：起播后多久校正，偏差超过多少毫秒才 seek */
        private const val SYNC_CORRECT_AFTER_MS = 1000L
        private const val SYNC_CORRECT_THRESHOLD_MS = 20L

        /** 读主频的 sysfs 节点，按顺序试：硬件上限优先，没有再用当前策略上限 */
        private val CPU_FREQ_NODES = arrayOf("cpuinfo_max_freq", "scaling_max_freq")
        private const val WEATHER_UPDATE_INTERVAL_MS = 60L * 60L * 1000L
        /** 界面恢复时补 wake 的最小间隔 */
        private const val NEXT_WAKE_REFRESH_INTERVAL_MS = 60L * 1000L
        private const val MEDIA_TRACK_LONG_PRESS_DELAY_MS = 900L
        private const val MEDIA_TRACK_SEEK_INTERVAL_MS = 500L
        private const val MEDIA_TRACK_SEEK_STEP_MS = 5000
        /** 绑定的AI唤醒键按住超过这么久再松手，才结束聆听提交 */
        private const val AI_WAKE_KEY_HOLD_MS = 900L
        /** 命令写完等这么久，收 Go 的输出 */
        private const val COMMAND_OUTPUT_WAIT_MS = 500L
        /** 小智查应用列表的缓存时长，扫包要一两百毫秒，别每次调工具都扫 */
        private const val APP_LIST_CACHE_TTL_MS = 60_000L
        /** 辅助功能没开时，屏幕类工具统一回这句 */
        private const val ME_ACCESSIBILITY_OFF = "辅助功能未开启，读不到屏幕内容（要先在系统设置里打开）"
        /** 小智录音时的音乐音量，与 audiofocus ducking 保持一致 */
        private const val VOICE_DUCK_VOLUME = 0.3f
        /** 小智启用时，DPAD Center 单击延后这么久执行，用来等第二击 */
        private const val XIAOZHI_DOUBLE_CLICK_WINDOW_MS = 300L
        /** 蓝牙音响一次按键只发一个 PLAY 或 PAUSE，两击间隔比实体键大，双击窗口单独放宽 */
        private const val BLUETOOTH_DOUBLE_CLICK_WINDOW_MS = 600L
        // 在线播放与歌词请求共用，部分 CDN 会拒绝 MediaPlayer 默认的 stagefright UA
        private const val HTTP_USER_AGENT = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1"

        // 这些设备将默认启用时钟模式  两个拼起来
        // getprop ro.product.manufacturer
        // getprop ro.product.model
        //                                 绿色陪伴音箱            小魔镜                     法国闹钟                           小熊尼奥照照乐和Pro
        val clockModeModel = listOf<String>("softwinnerHPN_XH", "sprduws6137_1h10_64b_1g", "AllwinnerQUAD-CORE A64 ococci", "MAGNEOC110001", "MAGNEOMAGNEO")

        // 大屏时钟模式  默认勾选时钟模式和大屏时钟模式
        //                                  叮咚Play         Sayinfo音箱           国美云音箱
        val deskModeModel = listOf<String>("Intelcht_mrd", "rockchiprk3326_m2g", "rockchipGM800")

        // 无屏设备模式  电源键作为多击键 开机启动回到main 作为桌面时按home键触发1key
        //                                19元BodyGuargz监控
        val noScreenMode = listOf<String>("PUBLICTV5701")

    }

    var meMediaPlaybackManager: MeMediaPlaybackManager? = null
    private var player : MediaPlayer? = null
    private var eqPlayer : MePlayer? = null
    @Volatile private var eqSettings: PlayerEq.Settings? = null
    var writer : PrintWriter? = null
    var lastUrl : String? = null
    var shellThread : Thread? = null
    @Volatile
    var isStop = true
    lateinit var audioManager: AudioManager
    var mBreathLedsManager: Any? = null
    var wakeLock: PowerManager.WakeLock? = null
    var wakeLockPlay: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    var wifiLock: WifiManager.WifiLock? = null
    var shellProcess: Process? = null
    var loadProgress: Int = 0
    var defaultSeek: Int = 0

    // 用于展示的电池信息 有变化才有值，固定电量不显示
    var batInfo = ""
    var batLevel = -1
    @Volatile var lastEcho = ""
    // 小智执行命令时开一个窗口，把这期间 Go 打回来的行收下来当命令结果
    @Volatile private var commandOutput: StringBuilder? = null
    private val commandOutputLock = Any()
    // 小智查应用列表的结果缓存，见 listApps()
    @Volatile private var appListCache = ""
    @Volatile private var appListCacheTime = 0L
    private val appListLock = Any()
    @Volatile var weatherText = ""
    // 天气预警信息，显示在歌词条的位置
    @Volatile var weatherAlText = ""
    @Volatile var todoText = ""
    @Volatile private var lastWeatherRequestAt = 0L
    @Volatile private var lastTodoRequestAt = 0L
    @Volatile private var lastNextWakeRefreshAt = 0L
    @Volatile private var todoRequestInFlight = false

    val isBonjour = Build.MANUFACTURER + Build.MODEL == "AllwinnerQUAD-CORE A64 ococci"

    // 给OPPO擦屁股 没有放出声音时不能设置音量
    var lastSetVol = -1

    private var batteryReceiver: BroadcastReceiver? = null
    private var notificationManager: NotificationManager? = null
    private var notificationTitle: String = ""
    private var notificationLargeIcon: Bitmap? = null
    private var defaultNotificationIcon: Bitmap? = null
    private var notificationContentIntent: PendingIntent? = null
    private var nextWakePendingIntent: PendingIntent? = null
    private var preWakePendingIntent: PendingIntent? = null
    private var udpServerSocket: DatagramSocket? = null
    private var cameraHttpServer: CameraHttpServer? = null
    @Volatile private var framebufferStreaming = false
    @Volatile private var screenOffWhenStreamStop = false
    private lateinit var ambientBrightness: AmbientBrightnessController
    private lateinit var lightSensorScreen: LightSensorScreenController
    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoBackClockHandler = Handler(Looper.getMainLooper())
    private var autoBackClockRunnable: Runnable? = null
    private var startupClockReturnRunnable: Runnable? = null
    private val playbackHandler = Handler(Looper.getMainLooper())
    private var playerState = PlayerState.IDLE
        set(value) {
            field = value
            playbackStateSnapshot = value
        }

    /** 给其它线程看播放状态的快照（小智字幕/ducking 判断用） */
    @Volatile
    private var playbackStateSnapshot = PlayerState.IDLE

    /** 小智录音期间压低音乐音量 */
    @Volatile
    private var voiceDuckActive = false
    private var playWhenReady = false
        set(value) {
            if (field == value) return
            field = value
            MainActivity.me?.updatePlaybackButton(value)
            DeskActivity.me?.updatePlaybackButton(value)
            PlayListActivity.me?.updatePlaybackButton(value)
            refreshNotification()
        }
    private var resumeAfterAudioFocusGain = false
    private var playbackGeneration = 0
    private var retryCount = 0
    private var lastKnownPositionMs = 0
    private var playbackDurationMs = 0
    private var pendingSeekPositionMs: Int? = null
    // 全屋同步开播（PLAYAT）：基准时间 unix ms，0 表示当前没有待执行的开播
    private var syncPlayAtMs = 0L
    private var lastPlayAtMs = 0L
    private var syncCorrectRunnable: Runnable? = null
    @Volatile private var currentSongId: String? = null
    @Volatile private var currentMusicApi: String = "netease"
    @Volatile private var lyricSongId: String? = null
    @Volatile private var lyricLines = emptyList<LyricLine>()
    @Volatile private var lyricVersion = 0
    @Volatile private var hasPendingSongId = false
    /** Go 推来的当前歌曲封面地址，空串表示没有封面 */
    @Volatile var songCoverUrl: String = ""
        private set
    /** 当前歌曲封面（展示用，Desk 封面方格 / Clock 封面壁纸共用），null 表示没有封面或还在加载 */
    @Volatile var songCoverBitmap: Bitmap? = null
        private set
    private var coverLoadToken = 0

    // 存一下真实的屏幕尺寸，给fbinfo用
    var fbinfoX = 0
    var fbinfoY = 0

    private val playbackCheckpointRunnable = object : Runnable {
        override fun run() {
            if (playerState == PlayerState.PLAYING || playerState == PlayerState.BUFFERING) {
                val previousPositionMs = lastKnownPositionMs
                snapshotPlaybackPosition()
                if (lastSetVol != -1 && lastKnownPositionMs > previousPositionMs) {
                    val volume = lastSetVol
                    audioManager.setStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        volume,
                        AudioManager.FLAG_SHOW_UI
                    )
                    lastSetVol = -1
                    print2LogView("检测到播放进度变化，再次设置音量为$volume")
                }
                playbackHandler.postDelayed(this, PLAYBACK_CHECKPOINT_INTERVAL_MS)
            }
        }
    }

    // 多击检测状态
    private val multiClickHandler = Handler(Looper.getMainLooper())
    private var multiClickState = 0  // 0=IDLE, 1=KEY_DOWN, 2=WAIT_CLICKS, 3=LONG_PRESSED
    private var multiClickCount = 0
    private var multiClickKeyCode = 0
    private var longPressTriggered = false
    private var longPressDownTime = 0L
    private var longPressRunnable: Runnable? = null

    /** DPAD Center 单击/双击消歧（只有小智启用时才需要等第二击） */
    private val centerClickGate = DoubleClickGate(XIAOZHI_DOUBLE_CLICK_WINDOW_MS)
    private var centerSingleClickRunnable: Runnable? = null
    private var clickWindowRunnable: Runnable? = null

    /** 蓝牙音响 PLAY / PAUSE 的单击/双击消歧，窗口比实体键宽 */
    private val bluetoothClickGate = DoubleClickGate(BLUETOOTH_DOUBLE_CLICK_WINDOW_MS)
    private var bluetoothSingleClickRunnable: Runnable? = null
    private var bluetoothToggleKeyCode = 0

    // 实体上一首/下一首媒体键长按快退/快进状态
    private var mediaTrackKeyCode = 0
    private var mediaTrackLongPressTriggered = false
    private var mediaTrackLongPressRunnable: Runnable? = null
    private var mediaTrackSeekRunnable: Runnable? = null
    private var mediaPlayKeyCode = 0
    private var mediaPlayLongPressTriggered = false
    private var mediaPlayLongPressRunnable: Runnable? = null
    // 绑定的AI唤醒键：按下时刻，用来判断松手时是不是长按
    private var aiWakeKeyCode = 0
    private var aiWakeKeyDownAt = 0L

    override fun onCreate() {
        super.onCreate()
        // 尽早放宽 HTTPS 校验并打开 TLS1.2，老系统才能访问更新/歌词这些接口
        UnsafeHttps.install()
        // 按键绑定读进内存，之后按键只查内存表
        KeyBindings.ensureLoaded(this)
        // 按键路径要用的开关也读进内存
        MeSettings.ensureFlagsLoaded(this)
        ambientBrightness = AmbientBrightnessController(this) { message ->
            print2LogView(message)
        }
        lightSensorScreen = LightSensorScreenController(
            this,
            { message -> print2LogView(message) },
            { onResult -> ambientBrightness.confirmScreenOffByCamera(onResult) }
        )
        lightSensorScreen.syncSettings()
    }


    override fun onBind(intent: Intent): IBinder {
        me = this
        TODO("Return the communication channel to the service.")
    }

    private fun applyFirstLaunchModeDefaults() {
        val configFile = File(filesDir.absolutePath, "workdayAlarmClock.json")
        if (configFile.exists()) return

        val deviceModel = Build.MANUFACTURER + Build.MODEL
        val useDeskClockByModel = deskModeModel.contains(deviceModel)
        if (clockModeModel.contains(deviceModel) || useDeskClockByModel) {
            MeSettings.setEnabled(this, MeSettings.KEY_CLOCK, true)
        }
        if (noScreenMode.contains(deviceModel)) {
            MeSettings.setEnabled(this, MeSettings.KEY_NO_SCREEN, true)
        }
        if (useDeskClockByModel || isLargeLandscapeScreen()) {
            MeSettings.setEnabled(this, MeSettings.KEY_DESK_CLOCK, true)
            MeSettings.setEnabled(this, MeSettings.KEY_LYRICS, true)
        }
        // 圆切屏：物理是圆的、底部被裁掉，系统上报的是长方形，这里替用户把圆屏布局勾上
        if (isRoundCutScreen()) {
            MeSettings.setEnabled(this, MeSettings.KEY_ROUND, true)
        }
    }

    /**
     * 圆切屏判定：宽高比落在 (1.0, 1.18] 之间。
     * 底边切在内接方形那条边上时，高 = W(1 + 1/√2) ≈ 1.17W，留一点余量到 1.18；
     * 普通 4:3(1.33)、16:10(1.6)、16:9(1.78) 都落在这个区间外。
     */
    private fun isRoundCutScreen(): Boolean {
        val display = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay
        val metrics = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            display.getRealMetrics(metrics)
        } else {
            display.getMetrics(metrics)
        }
        if (metrics.heightPixels <= 0) return false
        val ratio = metrics.widthPixels.toFloat() / metrics.heightPixels
        return ratio > 1.0f && ratio <= 1.18f
    }

    private fun isLargeLandscapeScreen(): Boolean {
        val display = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay
        val metrics = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            display.getRealMetrics(metrics)
        } else {
            display.getMetrics(metrics)
        }
        if (metrics.widthPixels <= metrics.heightPixels || metrics.xdpi <= 0f || metrics.ydpi <= 0f) {
            return false
        }

        val widthInches = metrics.widthPixels / metrics.xdpi
        val heightInches = metrics.heightPixels / metrics.ydpi
        return sqrt(widthInches * widthInches + heightInches * heightInches) > 6.7f
    }

    @SuppressLint("WrongConstant")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startAction = intent?.action
        // 进程刚起来的话先把上次的倒计时状态读回来（到点闹钟可能马上要用）
        CountdownStore.ensureLoaded(this)
        // 预唤醒和正式唤醒都先拿 CPU 锁与限时 Wi-Fi 锁：冷启动时服务实例还不存在，
        // 预唤醒要撑过等待 WiFi 重连的 60 秒
        if (startAction == ACTION_WAKE || startAction == ACTION_PREWAKE) {
            acquireNextWakeLock(applicationContext)
            acquireNextWakeWifiLock(applicationContext)
        }
        if (startAction == ACTION_PREWAKE) {
            // 和 SCREENON 命令走同一套屏幕唤醒锁；只点亮屏幕，不启动任何 Activity。
            // 已有网络就不亮屏，没网才亮屏帮助 WiFi 重连。
            if (hasNetwork()) {
                print2LogView("预唤醒：已有网络，不点亮屏幕")
            } else {
                mainHandler.post { wakeScreen() }
            }
        }
        if (me != null) {
            // 服务已经在跑，如果是定时器请求给个wake
            if (startAction == ACTION_WAKE) {
                // getForegroundService 要求服务保持在前台，这里补一次（已在前台就是刷新通知）
                updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
                toGo("wake")
            } else if (startAction == ACTION_PREWAKE) {
                // 保持前台给 Wi-Fi 重连留时间，不触发 timeJob；不启动任何 Activity。
                updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
                print2LogView("预唤醒：等待 WiFi 重连")
            } else if (startAction == ACTION_COUNTDOWN_DONE) {
                // 倒计时到点：不是 wake，不惊动 Go；getForegroundService 同样要求保持前台
                updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
                mainHandler.post { CountdownStore.onAlarmFired(this) }
            }
            return 0
        }
        me = this
        applyFirstLaunchModeDefaults()

        // 初始化音频服务
        meMediaPlaybackManager = MeMediaPlaybackManager(this)

        // 播放控制通知同时承担保活通知：MediaStyle + MediaSession，8.0 开始 channel 不是个字符串 不会保持唤醒
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        defaultNotificationIcon = BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
        notificationLargeIcon = defaultNotificationIcon
        if (Build.VERSION.SDK_INT >= 26) {
            val importance = NotificationManager.IMPORTANCE_LOW
            val notificationChannel = NotificationChannel(NOTIFICATION_CHANNEL_ID, "播放控制通知", importance).apply {
                description = "播放控制和进度"
            }
            notificationManager?.createNotificationChannel(notificationChannel)
        }

        val mainIntent = MeSettings.createClockIntent(applicationContext)
        // 清除任务栈并创建新任务
        mainIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        notificationContentIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            mainIntent,
            PendingIntent.FLAG_IMMUTABLE
        )
        notificationTitle = getString(R.string.app_name)

        syncAmbientBrightnessSetting()
        ScreenTimer.sync(applicationContext)
        updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
        syncCameraServerSetting()
        syncWomicMicSetting()
        // 小智模块只需要上下文 + 宿主回调，放在"可能提前 return"之前接上
        XiaozhiAssistant.attach(this, buildXiaozhiHost())

        // 服务是被倒计时闹钟拉起来的（进程之前被回收了）：初始化完再处理到点
        if (startAction == ACTION_COUNTDOWN_DONE) {
            mainHandler.post { CountdownStore.onAlarmFired(this) }
        }

        // 如果不需要启动Go服务，这个服务将只有播放音频url的功能
        if (!MainActivity.startService) {
            return super.onStartCommand(intent, flags, startId)
        }

        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager

        // 创建 OnAudioFocusChangeListener
        val afChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    // 永久失去焦点，停止播放
                    print2LogView("AUDIOFOCUS_LOSS, stopping playback.")
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    // 短暂失去焦点，暂停播放
                    print2LogView("AUDIOFOCUS_LOSS_TRANSIENT, pausing playback.")
                    cancelAutoBackToClock()
                    pausePlaybackForAudioFocus()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    // 短暂失去焦点，可以降低音量 (如果你的播放器支持)
                    print2LogView("AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, ducking volume.")
                    cancelAutoBackToClock()
                    runOnPlaybackThread {
                        if (isPlayerControllable()) {
                            setActivePlayerVolume(0.3f)
                        }
                    }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    // 重新获得焦点，恢复播放 (如果之前暂停了或降低了音量)
                    print2LogView("AUDIOFOCUS_GAIN, resuming playback or restoring volume.")
                    resumePlaybackAfterAudioFocus()
                }
            }
        }

        // 注册电量变化监听
        batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val bat = intent.getIntExtra("level", -1)
                // 第一次不显示，有变化再显示
                if (bat != -1 && batLevel != -1 && bat != batLevel) {
                    batInfo = "$bat% "
                }
                batLevel = bat
            }
        }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))


        // 请求音频焦点
        val result = audioManager.requestAudioFocus(
            afChangeListener,
            AudioManager.STREAM_MUSIC, // 要播放的音频流类型
            AudioManager.AUDIOFOCUS_GAIN // 请求永久焦点 (或 AUDIOFOCUS_GAIN_TRANSIENT 等)
        )
//        print2LogView("获取音频焦点 " + (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED))

        // 抢夺音频焦点
//        player = MediaPlayer()
//        player!!.setDataSource("http://127.0.0.1:1")
//        player!!.start()
//        player!!.stop()
//        player!!.release()
//        player = null

        print2LogView("机型代号：" + Build.MANUFACTURER + Build.MODEL)

        // udp广播监听 群控
        startUdpServer()

        // 开一个新线程跑shell
        runShell()

//        mediaButtonReceiverHandler = Handler(Looper.getMainLooper()) { msg ->
//            keyHandle(msg.obj as Int)
//            true
//        }

        // 一说宝宝特有系统服务用于控制led灯板
        if (Build.MODEL == "S14G") {
            try {
                mBreathLedsManager = getSystemService("breath_leds")
                Log.d("mBreathLedsManager", "获取成功 $mBreathLedsManager")
                // 关灯
                ysSetLedsValue(MeYsLed.EMPTY)
            } catch (e: Exception) {
                Log.d("mBreathLedsManager", "获取失败")
                e.printStackTrace()
            }
        }

        // 自动开热点
        if (MeSettings.isEnabled(this, MeSettings.KEY_AP)) {
            startAp()
        }

        return super.onStartCommand(intent, flags, startId)
    }

    private fun scheduleAutoBackToClock() {
        cancelAutoBackToClock()
        if (!MeSettings.isEnabled(this, MeSettings.KEY_AUTO_BACK_CLOCK)) {
            return
        }
        autoBackClockRunnable = Runnable {
            autoBackClockRunnable = null
            if (!MeSettings.isEnabled(this, MeSettings.KEY_AUTO_BACK_CLOCK)) {
                return@Runnable
            }
            // 解决小爱的悬浮窗不会消失的bug  虽然不知道当前显示的app是什么，但是直接启动一下本应启动的小爱同学也无伤大雅
            val storedApps = this.getSharedPreferences("app_list", MODE_PRIVATE).getString("startup_apps", null).orEmpty().trim()
            Log.d("scheduleAutoBackToClock", "storedApps: $storedApps")
            if (storedApps.contains("\"com.xiaomi.xiaoailite\"")) {
                val intent = packageManager.getLaunchIntentForPackage("com.xiaomi.xiaoailite")
                if (intent != null) {
                    Log.d("scheduleAutoBackToClock", "给小米擦屁股")
                    startActivity(intent)
                    Thread.sleep(500)
                }
            }
            val intent = MeSettings.createClockIntent(this)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            intent.putExtra("clockMode", true)
            startActivity(intent)
            print2LogView("自动回到时钟")
        }
        autoBackClockHandler.postDelayed(autoBackClockRunnable!!, 10000)
    }

    private fun cancelAutoBackToClock() {
        autoBackClockRunnable?.let { autoBackClockHandler.removeCallbacks(it) }
        autoBackClockRunnable = null
    }

    /**
     * 有的开机启动app启动的比较慢，导致最后显示的界面是别的app
     */
    fun scheduleStartupClockReturn(delayMillis: Long = 10000L) {
        startupClockReturnRunnable?.let { mainHandler.removeCallbacks(it) }
        startupClockReturnRunnable = Runnable {
            startupClockReturnRunnable = null
            if (!MeSettings.isEnabled(this, MeSettings.KEY_CLOCK)) return@Runnable
            try {
                MeSettings.applyClockTheme(this)
                startActivity(MeSettings.createClockIntent(this).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra("clockMode", true)
                })
            } catch (e: Exception) {
                Log.v("workdayAlarmClock", "服务中切回时钟失败", e)
            }
        }
        mainHandler.postDelayed(startupClockReturnRunnable!!, delayMillis)
    }

    // 用于为通知操作创建 PendingIntent
    private fun createPendingIntentForAction(action: String): PendingIntent {
        val intent = Intent(this, MeMediaButtonReceiver::class.java).setAction(action)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        // 发送一个广播，让MediaButtonReceiver接收
        return PendingIntent.getBroadcast(this, action.hashCode(), intent, flags)
    }

    /**
     * 闹钟唤醒专用：用 getForegroundService 让系统直接把 MeService 当 FGS 启动，
     * 不经过广播中转。广播中转时 Android 12 会在服务里把 startForeground() 判成后台调用。
     */
    private fun createWakePendingIntent(): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(this, MeService::class.java).setAction(ACTION_WAKE)
            PendingIntent.getForegroundService(this, ACTION_WAKE.hashCode(), intent, flags)
        } else {
            // 8.0 以下没有 getForegroundService，只能广播 + receiver 拉服务
            val intent = Intent(this, MeMediaButtonReceiver::class.java).setAction(ACTION_WAKE)
            PendingIntent.getBroadcast(this, ACTION_WAKE.hashCode(), intent, flags)
        }
    }

    /**
     * 预唤醒专用：比闹钟提前 60 秒把服务拉起来，持有 CPU 锁和限时 Wi-Fi 锁，不发 wake。
     * 必须用 setAlarmClock，系统才会退出 Doze 恢复 WiFi 扫描；用
     * setAndAllowWhileIdle 只是临时放行，Doze 里仍然不扫 WiFi。
     */
    private fun createPreWakePendingIntent(): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(this, MeService::class.java).setAction(ACTION_PREWAKE)
            PendingIntent.getForegroundService(this, ACTION_PREWAKE.hashCode(), intent, flags)
        } else {
            val intent = Intent(this, MeMediaButtonReceiver::class.java).setAction(ACTION_PREWAKE)
            PendingIntent.getBroadcast(this, ACTION_PREWAKE.hashCode(), intent, flags)
        }
    }

    /**
     * 只有用户主动关闭（EXIT、退出应用）才置 true，
     * onDestroy 据此决定要不要把 NEXTWAKE 闹钟一起取消。
     */
    var cancelNextWakeOnDestroy = false

    fun cancelNextWakeAlarm() {
        val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        nextWakePendingIntent?.let {
            alarmManager.cancel(it)
            print2LogView("已取消下次唤醒")
        }
        nextWakePendingIntent = null
        preWakePendingIntent?.let {
            alarmManager.cancel(it)
            print2LogView("已取消预唤醒")
        }
        preWakePendingIntent = null
    }

    /**
     * Go 算好下一次该醒的绝对毫秒时间戳，这里排一个一次性精确闹钟。
     * 0 表示没有下一次。
     */
    private fun scheduleNextWake(ms: Long) {
        val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        nextWakePendingIntent?.let { alarmManager.cancel(it) }
        nextWakePendingIntent = null
        preWakePendingIntent?.let { alarmManager.cancel(it) }
        preWakePendingIntent = null
        if (ms <= 0L) {
            return
        }
        // 加 500ms 避开分钟边界：timeJob() 用 time.Now() 的 hh:mm 判闹钟，
        // 万一 RTC 在 07:59:59.999 醒，这一分钟的闹钟就漏了
        val trigger = maxOf(ms + 500L, System.currentTimeMillis() + 1000L)
        val pendingIntent = createWakePendingIntent()
        nextWakePendingIntent = pendingIntent
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !alarmManager.canScheduleExactAlarms()
            ) {
                // 没有精确闹钟权限，退化成不精确，总比没有强
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
                print2LogView("没有精确闹钟权限，使用不精确唤醒")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(trigger, null), pendingIntent)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                alarmManager.set(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
            }
            val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
            print2LogView("下次唤醒 " + fmt.format(Date(trigger)))
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                alarmManager.set(AlarmManager.RTC_WAKEUP, trigger, pendingIntent)
            }
            print2LogView("精确闹钟被拒绝: ${e.message}")
        }
        schedulePreWake(ms, alarmManager)
    }

    /**
     * 在原闹钟前 60 秒排一个只唤醒、不发 wake 的闹钟。
     * 不延期原闹钟：WiFi 没连上也照常响，只是歌单可能走默认铃声。
     */
    private fun schedulePreWake(ms: Long, alarmManager: AlarmManager) {
        if (ms <= 0L || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return
        }
        val preTrigger = ms - PRE_WAKE_LEAD_MS
        if (preTrigger <= System.currentTimeMillis() + 1000L) {
            print2LogView("距下次唤醒不足 60 秒，跳过预唤醒")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !alarmManager.canScheduleExactAlarms()
        ) {
            print2LogView("没有精确闹钟权限，跳过预唤醒")
            return
        }
        val pendingIntent = createPreWakePendingIntent()
        preWakePendingIntent = pendingIntent
        try {
            alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(preTrigger, null), pendingIntent)
//            val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
//            print2LogView("预唤醒 " + fmt.format(Date(preTrigger)))
        } catch (e: SecurityException) {
            preWakePendingIntent = null
            print2LogView("预唤醒被拒绝: ${e.message}")
        }
    }

    fun updateNotificationTitle(newTitle: String) {
        notificationTitle = newTitle
        refreshNotification()
    }

    /** 按当前播放状态重建同一条通知并刷新（前台服务通知 / 媒体控制通知共用） */
    private fun refreshNotification() {
        if (notificationManager == null) return
        val notification = buildNotification() ?: return
        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(): Notification? {
        if (notificationManager == null) return null
        val showPause = playWhenReady
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            // 他一定要设置一个图标
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setLargeIcon(notificationLargeIcon)
            .setSubText("正在运行")
            .setContentTitle(notificationTitle.ifEmpty { getString(R.string.app_name) })
            .setContentText("咩咩")
            .setUsesChronometer(true)
            .setContentIntent(notificationContentIntent)
            .setOnlyAlertOnce(true)

        if (Build.VERSION.SDK_INT >= 21) {
            // 媒体控制按钮
            val sessionToken = meMediaPlaybackManager?.getSessionToken()
            val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(sessionToken)

            builder.addAction(
                NotificationCompat.Action(
                    R.drawable.icon_previous,
                    "上一首",
                    createPendingIntentForAction(ACTION_PREVIOUS)
                )
            )
            builder.addAction(
                NotificationCompat.Action(
                    if (showPause) R.drawable.icon_pause else R.drawable.icon_play,
                    if (showPause) "暂停" else "播放",
                    createPendingIntentForAction(ACTION_PLAY)
                )
            )
            builder.addAction(
                NotificationCompat.Action(
                    R.drawable.icon_next,
                    "下一首",
                    createPendingIntentForAction(ACTION_NEXT)
                )
            )
            builder.addAction(
                NotificationCompat.Action(
                    R.drawable.icon_stop,
                    "停止",
                    createPendingIntentForAction(ACTION_STOP)
                )
            )
            // 设置显示的按钮 缩小的时候
            mediaStyle.setShowActionsInCompactView(0, 1, 2, 3)
            builder.setStyle(mediaStyle)
        }
        return builder.build()
    }

    fun syncCameraServerSetting() {
        val cameraConfigured = MeSettings.isEnabled(this, MeSettings.KEY_CAMERA_SERVER)
        val speakerConfigured = MeSettings.isEnabled(this, MeSettings.KEY_COMPUTER_SPEAKER)
        val cameraReady = !cameraConfigured || hasCameraPermission()
        if (cameraConfigured && !cameraReady) {
            MeSettings.setEnabled(this, MeSettings.KEY_CAMERA_SERVER, false)
            print2LogView("摄像头权限未授权，IP摄像头未启动")
        }

        updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
        if (!speakerConfigured && !MeSettings.isEnabled(this, MeSettings.KEY_CAMERA_SERVER)) {
            cameraHttpServer?.stop()
            cameraHttpServer = null
            return
        }

        val server = cameraHttpServer ?: CameraHttpServer(
            this,
            ambientBrightness,
            { message -> print2LogView(message) },
            { MeSettings.isEnabled(this, MeSettings.KEY_CAMERA_SERVER) },
            { MeSettings.isEnabled(this, MeSettings.KEY_COMPUTER_SPEAKER) },
            { frame, length -> FramebufferFrameRenderer.submit(frame, length) },
            { active ->
                framebufferStreaming = active
                FramebufferFrameRenderer.setStreaming(active)
                mainHandler.post { DeskActivity.me?.setFramebufferStreaming(active) }
                if (screenOffWhenStreamStop && !active && !ambientBrightness.markScreenKeptOnForAlarm() &&
                    !(::lightSensorScreen.isInitialized && lightSensorScreen.isWakeConditionMet())
                ) {
                    print2LogView("流停止且不满足亮屏条件 熄屏")
                    requestScreenOff()
                }
            },
            { XiaozhiAssistant.isSessionActive() },
            { XiaozhiAssistant.lendIdleMicForAac() },
            { XiaozhiAssistant.returnIdleMicFromAac() },
            { eqSettings }
        ).also { cameraHttpServer = it }
        server.start(MeSettings.getCameraPassword(this))
    }

    /** 设置页改动小智开关后：刷新前台服务类型 + 重新读配置 */
    fun syncXiaozhiSetting() {
        updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
        XiaozhiAssistant.reloadConfig()
    }

    /** 设置页改动 WoMic麦克风 开关 / 服务启动时：按开关起停 WO Mic 兼容服务 */
    fun syncWomicMicSetting() {
        if (MeSettings.isWomicMicEnabled(this) && !hasAudioPermission()) {
            MeSettings.setWomicMicEnabled(this, false)
            print2LogView("麦克风权限未授权，WoMic麦克风未启动")
        }
        val micEnabled = MeSettings.isWomicMicEnabled(this)
        // 蓝牙连接服务是WoMic麦克风的蓝牙功能开关，只在总开关打开时生效
        val bluetoothEnabled = micEnabled && MeSettings.isWomicBluetoothEnabled(this)
        updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
        if (micEnabled) {
            WomicMicServer.start(
                applicationContext,
                WomicMicServer.DEFAULT_PORT,
                bluetooth = bluetoothEnabled
            ) { message ->
                print2LogView(message)
            }
        } else {
            WomicMicServer.stop()
        }
    }

    private fun buildXiaozhiHost(): XiaozhiHost = object : XiaozhiHost {
        override fun log(message: String) {
            print2LogView(message)
        }

        override fun showStatus(message: String) {
            mainHandler.post {
                ClockActivity.me?.showMsg(message)
                DeskActivity.me?.showEcho(message)
            }
        }

        override fun appVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        } catch (e: Exception) {
            "1.0"
        }

        override fun setVoiceDuck(on: Boolean) {
            this@MeService.setVoiceDuck(on)
        }

        override fun pauseMediaForVoice(): Boolean = this@MeService.pauseMediaForVoice()

        override fun resumeMediaAfterVoice() = this@MeService.resumeMediaAfterVoice()

        override fun runPlayerCommand(command: String): String =
            this@MeService.runPlayerCommand(command)

        override fun isMediaPlaying(): Boolean = this@MeService.isMediaPlaying()

        override fun deviceStatusJson(): String = this@MeService.deviceStatusJson()

        override fun listApps(): String = this@MeService.listApps()

        override fun openApp(packageName: String): String = this@MeService.openApp(packageName)

        override fun openClock(): String = this@MeService.openClock()

        override fun startCountdown(minutes: Float, text: String): String {
            if (minutes < 0f) return "倒计时时长必须大于 0 分钟"
            if (minutes == 0f) {
                mainHandler.post { CountdownStore.cancelReminder(this@MeService) }
                return "已取消倒计时"
            }
            mainHandler.post { CountdownStore.startReminder(this@MeService, minutes, text) }
            val minutesText = if (minutes % 1f == 0f) minutes.toInt().toString() else minutes.toString()
            return if (text.isBlank()) {
                "已开始 ${minutesText} 分钟倒计时，到时间会响铃"
            } else {
                "已开始 ${minutesText} 分钟倒计时，到时间会响铃并显示：$text"
            }
        }

        override fun screenDump(): String = accessibleUi()?.dumpClickableNodes()?.joinToString("\n")
            ?: ME_ACCESSIBILITY_OFF

        override fun screenTap(index: Int): String =
            accessibleUi()?.tapNode(index) ?: ME_ACCESSIBILITY_OFF

        override fun screenInput(index: Int, text: String): String =
            accessibleUi()?.inputText(index, text) ?: ME_ACCESSIBILITY_OFF

        override fun screenScroll(index: Int, forward: Boolean): String =
            accessibleUi()?.scrollNode(index, forward) ?: ME_ACCESSIBILITY_OFF

        override fun screenSlide(index: Int, percent: Int): String =
            accessibleUi()?.setProgress(index, percent) ?: ME_ACCESSIBILITY_OFF

        override fun screenKey(name: String): String =
            accessibleUi()?.performGlobalKey(name) ?: ME_ACCESSIBILITY_OFF

        override fun capturePhoto(
            question: String,
            cameraIndex: Int,
            visionUrl: String,
            visionToken: String
        ): String? = this@MeService.capturePhoto(question, cameraIndex, visionUrl, visionToken)

        override fun claimMicrophone() {
            // 摄像头 /aac 推流占着麦克风时先让出去
            cameraHttpServer?.suspendAudioForExternalUser()
        }

        override fun releaseMicrophone() {
        }

        override fun ensureForegroundMicType() {
            updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
        }
    }

    fun syncAmbientBrightnessSetting() {
        if (MeSettings.isEnabled(this, MeSettings.KEY_CAMERA_AUTO_BRIGHTNESS) && !hasCameraPermission()) {
            MeSettings.setEnabled(this, MeSettings.KEY_CAMERA_AUTO_BRIGHTNESS, false)
            print2LogView("摄像头权限未授权，自动亮度未启动")
        }
        ambientBrightness.syncSettings()
        if (::lightSensorScreen.isInitialized) lightSensorScreen.syncSettings()
        updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
    }

    fun ambientBrightnessLevel(): Int = ambientBrightness.level

    fun ambientBrightnessValue(): Int = ambientBrightness.currentSystemBrightness()

    fun ambientFaceStatus(): String = ambientBrightness.faceStatusText()

    fun ambientLightLux(): Float? =
        if (::lightSensorScreen.isInitialized) lightSensorScreen.latestLux else null

    /**
     * 设备状态，一行紧凑 JSON，给小智的 MCP 工具直接当文本返回。
     * 所有字段都按 minSdk 14 能用的 API 取，别换成 19+ 才有的符号。
     */
    fun deviceStatusJson(): String {
        val json = JSONObject()

        // 电量/充电：读 ACTION_BATTERY_CHANGED 的粘性广播，API 1 就有
        try {
            val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            json.put("battery", if (level >= 0 && scale > 0) level * 100 / scale else -1)
            val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            json.put(
                "charging",
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
            )
        } catch (e: Exception) {
            json.put("battery", -1)
            json.put("charging", false)
        }

        // 音量：不能读 audioManager 字段，它在 onStartCommand 里才初始化，可能还没 init
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            json.put(
                "volume",
                if (max > 0) am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max else -1
            )
        } catch (e: Exception) {
            json.put("volume", -1)
        }

        json.put("ip", try { getIp() } catch (e: Exception) { "" })

        // 存储：availableBytes 是 API 18，老机器走 blocks*size
        json.put("storageFreeMB", try {
            val stat = StatFs(Environment.getDataDirectory().absolutePath)
            val freeBytes = if (Build.VERSION.SDK_INT >= 18) {
                stat.availableBytes
            } else {
                stat.availableBlocks.toLong() * stat.blockSize
            }
            freeBytes / 1048576L
        } catch (e: Exception) { -1L })

        json.put("memFreeMB", try {
            val info = ActivityManager.MemoryInfo()
            (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
            info.availMem / 1048576L
        } catch (e: Exception) { -1L })

        json.put("cpuCores", cpuCores())
        var cpuLoadPercent = cpuPercent()
        if (cpuLoadPercent == -1) {
            cpuLoadPercent = readLoadAvgPercent()
        }
        if (cpuLoadPercent == -1) {
            cpuLoadPercent = cpuLoadPercent()
        }
        json.put("cpuLoadPercent", cpuLoadPercent)
        json.put("cpuMaxFreqMHz", cpuMaxFreq())

        json.put("playing", isMediaPlaying())
        json.put("version", try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        } catch (e: Exception) { "1.0" })

        return json.toString()
    }

    // ---------------- CPU 状态（MCP 设备状态用） ----------------

    private var cpuCoresCache = -1
    private var cpuMaxFreqCache = -1

    /**
     * 本进程的 CPU 占用率：`Process.getElapsedCpuTime()` 是进程累计 CPU 毫秒数，
     * 只有真的有人问状态时才跑，不挂定时器。
     */
    private fun cpuLoadPercent(): Int {
        val firstCpuMs = android.os.Process.getElapsedCpuTime()
        val firstAt = SystemClock.elapsedRealtime()
        try {
            Thread.sleep(1000L)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1
        }
        val secondCpuMs = android.os.Process.getElapsedCpuTime()
        val cores = cpuCores()
        if (cores <= 0) return -1
        return ((secondCpuMs - firstCpuMs) * 100 / (1000L * cores)).toInt().coerceIn(0, 100)
    }

    /**
     * 整机 CPU 占用  新系统可能没权限
     */
    fun cpuPercent(): Int {
        fun read(): LongArray? {
            return try {
                val line = BufferedReader(FileReader("/proc/stat")).use { it.readLine() } ?: return null
                val parts = line.trim().split(' ').filter { it.isNotEmpty() }
                // cpu user nice system idle ...
                if (parts.size < 5) return null
                val busy = (parts[1].toLongOrNull() ?: return null) +
                        (parts[3].toLongOrNull() ?: return null)
                val idle = parts[4].toLongOrNull() ?: return null
                longArrayOf(busy, busy + idle)
            } catch (e: Exception) {
                null
            }
        }
        val first = read() ?: return -1
        try {
            Thread.sleep(1000L)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1
        }
        val second = read() ?: return -1
        val total = second[1] - first[1]
        if (total <= 0) return -1
        return ((second[0] - first[0]) * 100 / total).toInt().coerceIn(0, 100)
    }

    /**
     * 1分钟系统负载算的百分比
     */
    private fun readLoadAvgPercent(): Int {
        return try {
            val text = BufferedReader(FileReader("/proc/loadavg")).use { it.readLine() } ?: return -1
            val load = text.trim().split(' ').firstOrNull()?.toDoubleOrNull() ?: return -1
            val cores = cpuCores()
            if (cores <= 0) -1 else (load * 100 / cores).toInt().coerceIn(0, 100)
        } catch (e: Exception) {
            -1
        }
    }

    /** 物理核数：/sys/devices/system/cpu/present，读不到退 availableProcessors */
    private fun cpuCores(): Int {
        if (cpuCoresCache > 0) return cpuCoresCache
        var cores = -1
        try {
            cores = parseCpuList(File("/sys/devices/system/cpu/present").readText().trim())
        } catch (e: Exception) {
        }
        if (cores <= 0) cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        cpuCoresCache = cores
        return cores
    }

    /** "0-3" → 4，"0-1,4-5" → 4，"0" → 1；解析不出来给 -1 */
    private fun parseCpuList(raw: String): Int {
        if (raw.isEmpty()) return -1
        var count = 0
        for (part in raw.split(',')) {
            val range = part.trim()
            if (range.isEmpty()) continue
            val dash = range.indexOf('-')
            if (dash < 0) {
                if (range.toIntOrNull() == null) return -1
                count++
            } else {
                val from = range.substring(0, dash).trim().toIntOrNull() ?: return -1
                val to = range.substring(dash + 1).trim().toIntOrNull() ?: return -1
                if (to < from) return -1
                count += to - from + 1
            }
        }
        return if (count > 0) count else -1
    }

    /**
     * 最高主频（MHz）：直接读最后一个核的 cpuinfo_max_freq。
     * 大小核的编号是"小核在前、大核在后"，最后一个就是最大核；
     * 那个节点读不到（个别 ROM 藏了 cpufreq）再往前一个个试，全都没有给 -1。
     */
    private fun cpuMaxFreq(): Int {
        if (cpuMaxFreqCache > 0) return cpuMaxFreqCache
        val cores = cpuCores()
        if (cores <= 0) return -1
        for (index in cores - 1 downTo 0) {
            for (node in CPU_FREQ_NODES) {
                val khz = readNumberFile("/sys/devices/system/cpu/cpu$index/cpufreq/$node")
                if (khz > 0) {
                    cpuMaxFreqCache = (khz / 1000).toInt()
                    return cpuMaxFreqCache
                }
            }
        }
        return -1
    }

    private fun readNumberFile(path: String): Long {
        return try {
            File(path).readText().trim().toLong()
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * 拍照并上传到网关下发的视觉地址，返回画面描述；任何一步失败返回 null。
     *
     * @param cameraIndex 摄像头编号，直接给 `Camera.open`
     */
    fun capturePhoto(
        question: String,
        cameraIndex: Int,
        visionUrl: String,
        visionToken: String
    ): String? {
        if (visionUrl.isEmpty()) {
            print2LogView("拍照失败：网关没有下发视觉地址")
            return null
        }
        // 负数表示没有摄像头
        if (cameraIndex < 0) {
            print2LogView("拍照失败：没有摄像头")
            return null
        }
        // 编号超出就退到最后一个摄像头，免得模型瞎猜一个不存在的高编号
        val cameraCount = Camera.getNumberOfCameras()
        val index = if (cameraCount > 0 && cameraIndex >= cameraCount) cameraCount - 1
        else cameraIndex
        val jpeg = captureJpeg(index) ?: return null
        return uploadPhoto(question, jpeg, visionUrl, visionToken)
    }

    /** 拍一帧，返回 MJPEG 管线出的原始 JPEG */
    private fun captureJpeg(cameraIndex: Int): ByteArray? {
        if (!hasCameraPermission()) {
            print2LogView("拍照失败：没有相机权限")
            return null
        }
        var pipeline: MjpegCameraPipeline? = null
        try {
            // 实测小智最大可用分辨率1440x1080 大概278k
            // 档位是 CameraSizes 排好序的下标（面积降序），挑离 1440x1080 最近的那个。
            // 都比 1440x1080 小时，最近的自然就是最大那档
            val sizes = CameraSizes.cachedMjpeg(cameraIndex)
                ?: MjpegCameraPipeline.supportedResolutions(cameraIndex)
            val resolutionIndex = sizes.indices.minByOrNull {
                Math.abs(sizes[it].first - 1440) +
                    Math.abs(sizes[it].second - 1080)
            }
            val created = MjpegCameraPipeline(
                CameraStreamKey(CameraStreamFormat.MJPEG, cameraIndex, resolutionIndex),
                { message -> print2LogView(message) }
            )
            pipeline = created
            if (!created.start()) {
                XiaozhiCaption.set("打不开摄像头呢!")
                print2LogView("拍照失败：相机打不开，可能被 IP 摄像头或摄像头自动亮度占着")
                return null
            }
            // 队列里还没有帧时会最多等 3 秒
            var packet = created.awaitPacket(0)
            XiaozhiCaption.set("正在拍...")
            // 头几帧自动曝光还没收敛，容易全黑，往后多取两帧
            repeat(12) {
                val next = created.awaitPacket(packet?.sequence ?: 0)
                if (next != null) packet = next
            }
            val frame = packet ?: run {
                print2LogView("拍照失败：没拿到预览帧")
                return null
            }
            // 更新歌词栏
            XiaozhiCaption.set("拍好了!")
            return frame.data
        } catch (e: Exception) {
            print2LogView("拍照失败 $e")
            return null
        } finally {
            try {
                pipeline?.stop()
            } catch (e: Exception) {
                Log.w("MeService", "stop camera pipeline failed", e)
            }
        }
    }

    /**
     * 按官方固件的格式上传：multipart/form-data，`question` 文本字段 + `file` 图片字段。
     * 显式给 Content-Length（服务端不接受 chunked），token 走 Bearer。
     */
    private fun uploadPhoto(
        question: String,
        jpeg: ByteArray,
        visionUrl: String,
        visionToken: String
    ): String? {
        var conn: HttpURLConnection? = null
        try {
            val boundary = "----XiaozhiAndroidBoundary"
            val head = (
                "--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"question\"\r\n\r\n" +
                    question + "\r\n" +
                    "--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"file\"; filename=\"camera.jpg\"\r\n" +
                    "Content-Type: image/jpeg\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
            val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)

            conn = URL(visionUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 5000
            conn.readTimeout = 20000
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setRequestProperty("Device-Id", XiaozhiDeviceInfo.deviceMac(this))
            conn.setRequestProperty("Client-Id", XiaozhiDeviceInfo.clientId(this))
            if (visionToken.isNotEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer $visionToken")
            }
            conn.setFixedLengthStreamingMode(head.size + jpeg.size + tail.size)

            val out = conn.outputStream
            out.write(head)
            out.write(jpeg)
            out.write(tail)
            out.flush()
            out.close()

            val code = conn.responseCode
            val body = try {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            } catch (e: Exception) {
                ""
            }
            if (code !in 200..299) {
                print2LogView("拍照失败：视觉服务返回 $code $body")
                return null
            }
            return parseVisionReply(body)
        } catch (e: Exception) {
            print2LogView("拍照失败：上传异常 $e")
            return null
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
            }
        }
    }

    /** 视觉服务回的是 {"success":true,"response":"..."}，取 response；不是 json 就把原文给模型 */
    private fun parseVisionReply(body: String): String? {
        if (body.isBlank()) {
            print2LogView("拍照失败：视觉服务返回空内容")
            return null
        }
        return try {
            val json = JSONObject(body)
            val text = json.optString("response")
            if (text.isNotEmpty()) text else json.optString("message").ifEmpty { body }
        } catch (e: Exception) {
            body
        }
    }

    private fun shouldKeepScreenOnForAlarm(): Boolean {
        mainHandler.post {
            // 取消ALARM给时钟模式的保持亮屏flag
            if (ClockActivity.me?.isKeepScreenOn == true) {
                ClockActivity.me?.isKeepScreenOn = false
                ClockActivity.me?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            if (DeskActivity.me?.isKeepScreenOn == true) {
                DeskActivity.me?.isKeepScreenOn = false
                DeskActivity.me?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        // 满足亮屏条件的会标记成因条件而亮（环境光满足亮屏条件同样不熄屏）
        if (!ambientBrightness.markScreenKeptOnForAlarm() &&
            !(::lightSensorScreen.isInitialized && lightSensorScreen.isWakeConditionMet())
        ) {
            if (framebufferStreaming) {
                // 流停止且不满足亮屏条件后熄屏
                screenOffWhenStreamStop = true
                print2LogView("不满足亮屏条件 但是在串流 不熄屏")
                return true
            }
            print2LogView("不满足亮屏条件 熄屏")
            return false
        }
        print2LogView("满足亮屏条件 不熄屏")
        return true
    }

    private fun requestScreenOff() {
                val devicePolicyManager = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
                val adminComponentName = ComponentName(this, MeDeviceAdminReceiver::class.java)
                if (devicePolicyManager.isAdminActive(adminComponentName)) {
                    try {
                        mainHandler.post {
                            // 取消ALARM给时钟模式的保持亮屏flag
                            if (ClockActivity.me?.isKeepScreenOn == true) {
                                ClockActivity.me?.isKeepScreenOn = false
                                ClockActivity.me?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                            if (DeskActivity.me?.isKeepScreenOn == true) {
                                DeskActivity.me?.isKeepScreenOn = false
                                DeskActivity.me?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                            devicePolicyManager.lockNow()
                            print2LogView("已锁屏")
                        }
                    } catch (e: Exception) {
                        print2LogView("锁屏失败: ${e.message}")
                    }
                } else {
                    print2LogView("设备管理员未激活，无法锁屏")
                    Handler(Looper.getMainLooper()).post {
                        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponentName)
                            putExtra(
                                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                "远程锁屏需要这个权限"
                            )
                        }
                        startActivity(intent)
                        Toast.makeText(this,"请激活设备管理员权限\n远程锁屏需要这个权限\n卸载app需要在这里卸载", Toast.LENGTH_LONG).show()
                    }
                }
    }

    fun startAmbientBrightnessPreview() {
        ambientBrightness.beginLivePreview()
    }

    fun stopAmbientBrightnessPreview() {
        ambientBrightness.endLivePreview()
    }

    fun setAmbientPreviewFaceWakeEnabled(enabled: Boolean) {
        ambientBrightness.setPreviewFaceWakeEnabled(enabled)
    }

    fun beginLightSensorPreview() {
        if (::lightSensorScreen.isInitialized) lightSensorScreen.beginPreview()
    }

    fun endLightSensorPreview() {
        if (::lightSensorScreen.isInitialized) lightSensorScreen.endPreview()
    }

    private fun cameraFeaturesEnabled(): Boolean {
        return (MeSettings.isEnabled(this, MeSettings.KEY_CAMERA_SERVER) ||
            MeSettings.isEnabled(this, MeSettings.KEY_CAMERA_AUTO_BRIGHTNESS) ||
            MeSettings.isXiaozhiAllowPhoto(this)) && hasCameraPermission()
    }

    private fun microphoneFeaturesEnabled(): Boolean {
        if (!hasAudioPermission()) return false
        if (MeSettings.isEnabled(this, MeSettings.KEY_XIAOZHI)) return true
        if (MeSettings.isWomicMicEnabled(this)) return true
        return MeSettings.isEnabled(this, MeSettings.KEY_CAMERA_SERVER)
    }

    fun updateCameraPassword() {
        cameraHttpServer?.updatePassword(MeSettings.getCameraPassword(this))
    }

    private fun hasCameraPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasAudioPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasAnyMediaPermission(): Boolean = hasCameraPermission() || hasAudioPermission()

    private fun updateForegroundServiceType(cameraEnabled: Boolean, microphoneEnabled: Boolean) {
        val notification = buildNotification() ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                if (cameraEnabled) {
                    serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (microphoneEnabled) {
                    serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIFICATION_ID, notification, serviceType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            print2LogView("切换前台服务失败 $e")
            e.printStackTrace()
        }
    }

    /**
     * App 有可见界面时把服务拉回前台。
     * 冷启动时进程是 BFGS，系统不让转前台；界面起来后进程变 TOP 才允许。
     */
    fun restoreForeground() {
        updateForegroundServiceType(cameraFeaturesEnabled(), microphoneFeaturesEnabled())
    }

    override fun onDestroy() {
        WomicMicServer.stop()
        XiaozhiAssistant.shutdown()
        stopMediaTrackLongPress()
        stopMediaPlayLongPress()
        cameraHttpServer?.stop()
        cameraHttpServer = null
        if (::ambientBrightness.isInitialized) {
            ambientBrightness.shutdown()
        }
        if (::lightSensorScreen.isInitialized) {
            lightSensorScreen.shutdown()
        }
        cancelAutoBackToClock()
        startupClockReturnRunnable?.let { mainHandler.removeCallbacks(it) }
        startupClockReturnRunnable = null
        playbackGeneration++
        playbackHandler.removeCallbacksAndMessages(null)
        releasePlayer()
        shellProcess?.destroy()
        shellThread?.interrupt()
        MainActivity.me?.finish()
        ClockActivity.me?.finish()
        DeskActivity.me?.finish()
        udpServerSocket?.close()
        wakeLock?.release()
        wakeLockPlay?.release()
        if (wakeLockNext?.isHeld == true) {
            wakeLockNext?.release()
        }
        wakeLockNext = null
        if (screenWakeLock?.isHeld == true) {
            screenWakeLock?.release()
        }
        screenWakeLock = null
        wifiLock?.release()
        unregisterReceiver(batteryReceiver)
        stopForeground(true)
        // 只有用户主动退出才取消闹钟。普通重启、被系统停掉要留着，
        // 否则下一次 NEXTWAKE 永远不会来
        if (cancelNextWakeOnDestroy) {
            cancelNextWakeAlarm()
        } else {
            nextWakePendingIntent = null
            preWakePendingIntent = null
        }
        me = null
        super.onDestroy()
        // 不知道为什么服务进程不退出 给他退出强制回收掉
        System.exit(0)
    }

    /** 当前是否有可用的已连接网络（Wi-Fi、移动数据等都算） */
    private fun hasNetwork(): Boolean {
        val cm = applicationContext.getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        @Suppress("DEPRECATION")
        return cm.activeNetworkInfo?.isConnected == true
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        try {
            if (screenWakeLock == null) {
                val powerManager = getSystemService(POWER_SERVICE) as PowerManager
                screenWakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "workDayAlarmClock:ScreenWake"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            screenWakeLock?.acquire(5000L)
            print2LogView("已请求唤醒屏幕")
        } catch (e: Exception) {
            print2LogView("唤醒屏幕失败: ${e.message}")
            e.printStackTrace()
        }
    }

    /**
     * 反射调用一说宝宝设置灯板
     * end小于start的时候将直接设置
     */
    var ysLedThread: Thread? = null
    fun ysSetLedsValue(start: Int, end: Int=start, delay: Long=300, reverse: Boolean=false) {
        if (Build.MODEL != "S14G") {
            return
        }
        if (mBreathLedsManager != null) {
            if (ysLedThread != null) {
                ysLedThread?.interrupt()
                ysLedThread = null
            }
            val c = Class.forName("android.app.BreathLedsManager")
            val m = c.getDeclaredMethod("setLedsValue", Int::class.javaPrimitiveType)
            m.setAccessible(true)
            if (end != start) {
                var meThread: Thread? = null
                meThread = Thread(Runnable {
                    try {
                        while (true) {
                            for (i in start..end) {
                                m.invoke(mBreathLedsManager, i)
                                Thread.sleep(delay)
                            }
                            if (reverse) {
                                for (i in end downTo start) {
                                    m.invoke(mBreathLedsManager, i)
                                    Thread.sleep(delay)
                                }
                            }
                            if (meThread != this.ysLedThread) {
                                // 防止多线程冲突没interrupt到
                                m.invoke(mBreathLedsManager, MeYsLed.EMPTY)
                                break
                            }
                        }
                    } catch (e: InterruptedException) {
                        // interrupt必会抛出异常
                    }
                })
                ysLedThread = meThread
                meThread.start()
            } else {
                m.invoke(mBreathLedsManager, start)
            }
        }
    }

    /**
     * 使用灯板展示状态
     */
    fun ysLedStatus(): Boolean {
        if (Build.MODEL != "S14G") {
            return false
        }
        if (ysLedThread != null) {
            return true
        }
        if (mBreathLedsManager != null && Build.VERSION.SDK_INT >= 21) {
             ysLedThread = Thread(Runnable {
                try {
                    val c = Class.forName("android.app.BreathLedsManager")
                    val m = c.getDeclaredMethod("setLedsValue", Int::class.javaPrimitiveType)
                    m.setAccessible(true)
                    // 因为一说系统6.0并且其他设备也不走这里那就怎么简单怎么来了
                    val batLevel =(applicationContext.getSystemService(BATTERY_SERVICE) as BatteryManager)
                        .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    val v :Int =  16 + (6 * batLevel / 100)
                    if (v == 16) {
                        m.invoke(mBreathLedsManager, MeYsLed.CRY_1)
                        Thread.sleep(200)
                        m.invoke(mBreathLedsManager, MeYsLed.CRY_2)
                        Thread.sleep(200)
                    } else {
                        m.invoke(mBreathLedsManager, v)
                        Thread.sleep(400)
                    }
                    m.invoke(mBreathLedsManager, MeYsLed.EMPTY)
                    Thread.sleep(150)
//                    for (three in 1..2) {
                        for (i in 4 downTo 1) {
                            if (i == 2) {continue}
                            m.invoke(mBreathLedsManager, i)
                            Thread.sleep(200)
                        }
                        Thread.sleep(1000)
                        for (i in 1..4) {
                            if (i == 2) {continue}
                            m.invoke(mBreathLedsManager, i)
                            Thread.sleep(200)
                        }
                        m.invoke(mBreathLedsManager, MeYsLed.EMPTY)
                        Thread.sleep(200)
//                    }
                } catch (e: InterruptedException) {
                    // interrupt必会抛出异常
                } finally {
                    ysLedThread = null
                }
            })
            ysLedThread!!.start()
            return true
        }
        return false
    }


    fun getIp(): String = getRealtimeIp()

    fun print2LogView(inp:String) {
        // go获取不到ip，得靠Android了
        var s = inp
        if (inp.contains("设备ip")) {
            s = inp.replace("设备ip", getIp())
        }
        Log.d("logView", s)
        synchronized(logBuilder) {
            logBuilder.append(s).append('\n')
            // 检查长度并截断
            val maxLogLength = 10000
            if (logBuilder.length > maxLogLength) {
                // 找到第一个换行符的位置，从那里开始截断
                val firstNewLine = logBuilder.indexOf("\n", logBuilder.length - maxLogLength)
                if (firstNewLine != -1) {
                    logBuilder.delete(0, firstNewLine + 1) // +1 是\n
                } else {
                    // 如果没有找到换行符，直接截断到最大长度
                    logBuilder.delete(0, logBuilder.length - maxLogLength)
                }
            }
        }
        // checkAction() can be called by UDP/shell worker threads. View updates
        // must always be dispatched to the thread that created the hierarchy.
        mainHandler.post {
            MainActivity.me?.show2LogView()
        }
    }

    /**
     * Go控制台输出调用App
     */
    fun checkAction(s: String?, fromPipe: Boolean) {
        if (s != null) {
            // 待播放列表的拉取回复：只给 PlayQueueStore，不走下面别的逻辑
            if (s.startsWith("QLIST ") || s.startsWith("QITEM ") || s.startsWith("QEND") ||
                s.startsWith("QJUMP ")
            ) {
                PlayQueueStore.onLine(s)
                return
            }
            if (fromPipe) {
                // 小智正在等这条命令的输出，顺手收一份（不影响下面原有的处理）
                // 前两个字符是大写的是 PLAY/VOL/SONGID/WEATHER/ECHO 这类协议行，别塞给模型
                val buffer = commandOutput
                if (buffer != null && !isProtocolLine(s)) {
                    synchronized(commandOutputLock) { buffer.append(s).append('\n') }
                }
                // 在本机发送udp广播时本机也会收到，过滤重复的内容
                cmdLastT = System.currentTimeMillis()
                cmdLastMsg = s
            }
            if (s.startsWith("SONGID ")) {
                // Go 格式：SONGID <歌曲id> <musicApi>，兼容旧的只有 id 的行
                val parts = s.substring(7).trim().split(Regex("\\s+"))
                val songId = parts.getOrNull(0).orEmpty()
                val musicApi = parts.getOrNull(1)?.lowercase(Locale.ROOT) ?: "netease"
                if (songId.isNotEmpty()) {
                    hasPendingSongId = true
                    synchronized(this) {
                        currentSongId = songId
                        currentMusicApi = musicApi
                        lyricSongId = null
                        lyricLines = emptyList()
                        lyricVersion++
                    }
                    syncLyricsSetting()
                } else {
                    hasPendingSongId = false
                    print2LogView("歌曲ID无效: $s")
                }
            } else if (s == "SONGCV" || s.startsWith("SONGCV ")) {
                // 空地址表示封面查不到/切到本地文件或直链，清掉旧封面
                updateSongCover(if (s.length > 7) s.substring(7).trim() else "")
            } else if (s.startsWith("EQ ")) {
                val settings = PlayerEq.Settings.parse(s.substring(3))
                eqSettings = settings
                if (settings == null) {
                    print2LogView("均衡器配置解析失败")
                } else {
                    print2LogView(if (settings.enabled) "均衡器已启用" else "均衡器已关闭")
                    runOnPlaybackThread { applyEqSettings(settings) }
                }
            } else if (s.startsWith("PLAY ")) {
                playUrl(s.substring(5), true, hasPendingSongId)
                hasPendingSongId = false
                PlayQueueStore.onPlaybackChanged()
            } else if (s.startsWith("LOAD ")) {
                playUrl(s.substring(5), false, hasPendingSongId)
                hasPendingSongId = false
                PlayQueueStore.onPlaybackChanged()
            } else if (s.startsWith("VOL ")) {
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val per = s.substring(4).toInt()
                val set = (max * per / 100)
                lastSetVol = set
                print2LogView("音量最高" + max + "对应" + per + "%设置为" + set)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, set, AudioManager.FLAG_SHOW_UI);
            } else if (s.startsWith("PORT ")) {
                onConsolePort(s.substring(5))
                PlayQueueStore.onPlaybackChanged()
            } else if (s.startsWith("WEATHER ")) {
                weatherText = s.substring(8).trim()
            } else if (s == "WEATHERAL" || s.startsWith("WEATHERAL ")) {
                // 和歌词共用一条显示位置，空内容时两个界面都会收起这条
                weatherAlText = s.substring(9).trim()
                mainHandler.post {
                    DeskActivity.me?.refreshLyricsBar()
                }
            } else if (s.startsWith("ECHO ")) {
                var msg = s.substring(5)
                // go获取不到ip，得靠Android了
                if (msg.contains("设备ip")) {
                    msg = msg.replace("设备ip", getIp())
                }
                lastEcho = msg
                updateNotificationTitle(msg)
                mainHandler.post {
                    DeskActivity.me?.showEcho(msg)
                    if (ClockActivity.me != null) {
                        if ("工作咩闹钟" != msg) {
                            ClockActivity.me?.showMsg(msg)
                        }
                    }
                }
                meMediaPlaybackManager?.updateMediaMetadata(
                    playbackDurationMs.coerceAtLeast(0).toLong(),
                    msg,
                    null,
                    null
                )
                PlayQueueStore.onPlaybackChanged()
            } else if (s.startsWith("SEEK ")) {
                // 移动进度条 单位是ms
                val seek = s.substring(5)
                seekPlaybackTo(seek.toInt())
            } else if (s.startsWith("DSEEK ")) {
                // 移动进度条的默认值
                val seek = s.substring(6)
                defaultSeek = seek.toInt()
            } else if (s == "SYSINFO") {
                // 输出系统信息
                print2LogView(deviceStatusJson())
            } else if (s == "STOP") {
                print2LogView("停止播放")
                updateSongCover("")
                stopPlayback()
                PlayQueueStore.onPlaybackChanged()
                // 给超大的闹钟停止收起来
                mainHandler.post {
                    if (DeskActivity.me?.alarmMode == true) {
                        DeskActivity.me?.showAlarmControls(false)
                    }
                    ClockActivity.me?.showAlarmControls(false)
                }
            } else if (s == "SEEK") {
                // 全屋同步播放补偿
                if (defaultSeek < 0) {
                    Thread.sleep(defaultSeek * -1L)
                    seekPlaybackTo(0)
                } else {
                    seekPlaybackTo(defaultSeek)
                }
            } else if (s.startsWith("PLAYAT ")) {
                // 全屋同步开播：PLAYAT <unix_ms>，各机按时间和自己的同步偏移算从哪开播
                val t = s.substring(7).trim().toLongOrNull()
                if (t != null) {
                    print2LogView("同步开播 $t")
                    runOnPlaybackThread { handlePlayAt(t) }
                }
            } else if (s == "PAUSE") {
                // Go 端已经置了 IsPaused，这里只做本地暂停，不能再回传 pause1
                print2LogView("暂停播放")
                requestPausePlayback(notifyGo = false)
            } else if (s == "RESUME") {
                print2LogView("恢复播放")
                if (!isStop) {
                    requestResumePlayback()
                } else {
                    // 触发一键 即播放默认歌单
                    toGo("1key")
                }
            } else if (s == "VOLP") {
                print2LogView("音量加")
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_RAISE,
                    AudioManager.FLAG_SHOW_UI);
            } else if (s == "VOLM") {
                print2LogView("音量减")
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI);
            } else if (s.startsWith("YSLED ")) {
                val n = s.substring(6).split("-")
                ysSetLedsValue(n[0].toInt(), n.last().toInt())
            } else if (s.startsWith("YSLEDRE ")) {
                val n = s.substring(8).split("-")
                ysSetLedsValue(n[0].toInt(), n.last().toInt(), n[1].toLong(), true)
            } else if (s == "WAKELOCK") {
                // 加cpu唤醒锁 2000mah电池平均每小时耗电1% 但工作稳定
                wakeLock = (getSystemService(POWER_SERVICE) as PowerManager).run {
                    newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "workDayAlarmClock::MeService").apply {
                        acquire()
                        print2LogView("已启用CPU唤醒锁")
                    }
                }
                wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL, "workDayAlarmClock:WifiLock")
                wifiLock?.acquire()
            } else if (s.startsWith("NEXTWAKE ")) {
                val ms = s.substring(9).trim().toLongOrNull()
                if (ms != null) {
                    scheduleNextWake(ms)
                }
            } else if (s == "ALARM") {
                val devicePolicyManager = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
                val adminComponentName = ComponentName(this, MeDeviceAdminReceiver::class.java)
                if (devicePolicyManager.isAdminActive(adminComponentName)) {
                    Handler(Looper.getMainLooper()).post {
                        // 闹钟时，有关闭屏幕权限再打开屏幕
                        MeSettings.applyClockTheme(this)
                        val intent = MeSettings.createClockIntent(this)
                        intent.flags =
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                        intent.putExtra("clockMode", true)
                        intent.putExtra("keepOn", true)
                        intent.putExtra(DeskActivity.EXTRA_ALARM_MODE, true)
                        wakeScreen()
                        startActivity(intent)
                        print2LogView("已亮屏")
                    }
                }
            } else if (s == "SCREENON") {
                Handler(Looper.getMainLooper()).post {
                    wakeScreen()
                }
                print2LogView("已亮屏")
            } else if (s == "SCREENOFF") {
                requestScreenOff()
            } else if (s == "ALARMSTOP") {
                mainHandler.post {
                    DeskActivity.me?.showAlarmControls(false)
                    ClockActivity.me?.showAlarmControls(false)
                }
                if (!shouldKeepScreenOnForAlarm()) {
                    requestScreenOff()
                }
            } else if (s == "EXIT") {
                cancelNextWakeOnDestroy = true
                stopSelf()
//                System.exit(0)
            } else if (s == "RESTART") {
                restartApp()
            } else if (s == "REWIFI") {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "svc wifi disable&&svc wifi enable"))
            } else if (s == "READB") {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "settings put global adb_enabled 1;stop adbd;start adbd"))
            } else if (s == "REBOOT") {
                Runtime.getRuntime().exec("reboot")
                Runtime.getRuntime().exec(arrayOf("su", "-c", "reboot"))
            } else if (s == "STARTAP") {
                startAp()
            } else if (s.startsWith("MESETTING ")) {
                // MESETTING <key>        读当前值到日志
                // MESETTING <key> <值>   写入；值为 null 时删除，恢复默认
                val rest = s.substring(10)
                val sep = rest.indexOf(' ')
                if (sep <= 0) {
                    val key = rest.trim()
                    if (key.isNotEmpty()) {
                        print2LogView("$key=${MeSettings.getRaw(this, key) ?: "null"}")
                    }
                } else {
                    val key = rest.substring(0, sep)
                    val value = rest.substring(sep + 1).trim()
                    if (value == "null") {
                        if (MeSettings.removeRaw(this, key)) {
                            print2LogView("已恢复默认 $key")
                        } else {
                            print2LogView("未删除（未知键）: $key")
                        }
                    } else if (MeSettings.setRaw(this, key, value.replace("\\n", "\n"))) {
                        print2LogView("已保存设置 $key=$value")
                    } else {
                        print2LogView("设置未写入（未知键或值类型不对）: $key=$value")
                    }
                }
            } else if (s == "HASUPDATE") {
                // go检测到有新版本，在菜单里「立即更新」的显示
                MeUpdater.onHasUpdate()
                print2LogView("点击右上角菜单「立即更新」")
                // root 设备自动静默更新（下载→静默安装→重启）
                MeUpdater.autoSilentUpdate(this)
            } else if (s == "AI" || s.startsWith("AI ")) {
                // Go 侧将来的唤醒入口
                XiaozhiAssistant.onPipeCommand(if (s.length > 3) s.substring(3) else "")
            } else if (s == "AISTOP") {
                // Go 侧 /aistop 的停止入口
                XiaozhiAssistant.stop("收到AISTOP")
            } else if (s == "DUMPUI") {
                // Go 侧导出当前界面的可点节点清单，打日志页（调试用，不做任何动作）
                dumpAccessibleUi()
            } else if (s == "Segmentation fault") {
                print2LogView("出现系统错误，进行重启")
                Thread {
                    Thread.sleep(1000)
                    runShell()
                }.start()
                shellProcess?.destroy()
                shellThread?.interrupt()
            } else {
                print2LogView(s)
            }
        }
    }

    /**
     * UDP广播接收器 群控
     */
    var cmdLastT = 0L
    var cmdLastMsg = "";
    private fun startUdpServer() {
        Thread {
            try {
                // 广播端口监听
                udpServerSocket = DatagramSocket(25525).apply {
                    broadcast = true
                }
                val buffer = ByteArray(1024)
                val packet = DatagramPacket(buffer, buffer.size)

                while (udpServerSocket != null && !udpServerSocket!!.isClosed) {
                    udpServerSocket?.receive(packet)
                    val msg = String(packet.data, 0, packet.length)

                    val t = System.currentTimeMillis()
                    if (t - cmdLastT < 1000 && msg == cmdLastMsg) {
                        // 去重
                        packet.length = buffer.size
                        continue
                    }
                    cmdLastT = t
                    cmdLastMsg = msg
                    print2LogView("从 ${packet.address.hostAddress} 收到广播 ${msg}")
                    try {
                        checkAction(msg, false)
                    } catch (e: Exception) {
                        e.printStackTrace()
                        print2LogView("广播解析出错 $e")
                    }
                    // 重置包
                    packet.length = buffer.size
                }
            } catch (e: Exception) {
                print2LogView("UDP广播接收器出错 ${e.message}")
                e.printStackTrace()
            }
        }.start()
        print2LogView("UDP广播接收器启动")
    }

    /**
     * 暂停时调用 锁处理
     */
    fun onPause() {
        Log.d("logView MeService", "onPause")
        snapshotPlaybackPosition()
        meMediaPlaybackManager?.updatePlaybackState(PlaybackStateCompat.STATE_PAUSED, lastKnownPositionMs.toLong())
        if (wakeLockPlay != null) {
            wakeLockPlay!!.release()
            wakeLockPlay = null
            // 如果启动时加了cpu唤醒锁，则保持wifi锁
            if (wakeLock == null) {
                wifiLock?.release()
                wifiLock = null
            }
        }

    }

    /**
     * 播放或恢复播时调用 锁处理
     */
    fun onPlay() {
        Log.d("logView MeService", "onPlay")
        meMediaPlaybackManager?.updatePlaybackState(PlaybackStateCompat.STATE_PLAYING, currentPlaybackPositionForState())
        // 如果没有唤醒锁，在开播时增加唤醒锁
        if (wakeLock == null && wakeLockPlay == null) {
            wakeLockPlay = (getSystemService(POWER_SERVICE) as PowerManager).run {
                newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "workDayAlarmClock::MeServicePlay").apply {
                    acquire()
                }
            }
            if (wifiLock == null) {
                wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "workDayAlarmClock:WifiLock")
                wifiLock?.acquire()
            }
        }
    }

    /** 停止倒计时到点的提示音播放（不走停止键的按键绑定/小智逻辑） */
    fun stopCountdownAlert() {
        stopPlayback()
        PlayQueueStore.onPlaybackChanged()
    }

    /**
     * 播放器播放url
     */
    fun playUrl(url:String, autoPlay:Boolean, keepLyrics:Boolean = false) {
        if (!keepLyrics) {
            clearLyrics()
        }
        runOnPlaybackThread {
            clearSyncPlay()
            lastPlayAtMs = 0L
            playbackGeneration++
            retryCount = 0
            lastKnownPositionMs = 0
            playbackDurationMs = 0
            pendingSeekPositionMs = null
            playWhenReady = autoPlay
            resumeAfterAudioFocusGain = false
            lastUrl = url
            startPlaybackAttempt(playbackGeneration, url, 0)
        }
    }

    private fun startPlaybackAttempt(generation: Int, url: String, resumePositionMs: Int) {
        if (generation != playbackGeneration) {
            return
        }

        releasePlayer()
        loadProgress = -1
        isStop = false
        playerState = PlayerState.PREPARING
        meMediaPlaybackManager?.updatePlaybackState(PlaybackStateCompat.STATE_BUFFERING, lastKnownPositionMs.coerceAtLeast(0).toLong())

        val eq = eqSettings
        if (Build.VERSION.SDK_INT >= 16) {
            startMePlaybackAttempt(generation, url, resumePositionMs, eq ?: PlayerEq.Settings.OFF)
            return
        }

        val mediaPlayer = MediaPlayer()
        player = mediaPlayer

        try {
            ysSetLedsValue(MeYsLed.VIOLENCE_1, MeYsLed.VIOLENCE_4, 500)
            print2LogView("play播放 $url")
            mediaPlayer.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)

            if (url.startsWith("./")) {
                mediaPlayer.setDataSource(filesDir.absolutePath + "/" + url)
            } else if (url.startsWith("http://") || url.startsWith("https://")) {
                // 带个UA
                // 必须是可变map：MTK的OMA定制层会往这个map里put自己的头，不可变map会抛UnsupportedOperationException
                mediaPlayer.setDataSource(
                    applicationContext,
                    Uri.parse(url),
                    hashMapOf("User-Agent" to HTTP_USER_AGENT)
                )
            } else {
                mediaPlayer.setDataSource(url)
            }

            mediaPlayer.setOnCompletionListener { completedPlayer ->
                if (!isCurrentPlayer(generation, completedPlayer)) {
                    return@setOnCompletionListener
                }
                finishPlaybackAndGoNext(completedPlayer, false)
            }

            mediaPlayer.setOnPreparedListener { preparedPlayer ->
                if (!isCurrentPlayer(generation, preparedPlayer)) {
                    return@setOnPreparedListener
                }
                handlePlayerPrepared(
                    generation,
                    preparedPlayer.duration,
                    resumePositionMs,
                    { pos -> preparedPlayer.seekTo(pos) },
                    { startPreparedPlayer(preparedPlayer) }
                )
            }

            mediaPlayer.setOnBufferingUpdateListener { bufferingPlayer, percent ->
                if (!isCurrentPlayer(generation, bufferingPlayer)) {
                    return@setOnBufferingUpdateListener
                }
                if (percent != 100 && percent > loadProgress) {
                    loadProgress = percent
                    print2LogView("play加载音频 $percent%")
                }
            }

            mediaPlayer.setOnInfoListener { infoPlayer, what, extra ->
                if (!isCurrentPlayer(generation, infoPlayer)) {
                    return@setOnInfoListener true
                }
                print2LogView("play信息: what=$what, extra=$extra")
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                        snapshotPlaybackPosition()
                        playerState = PlayerState.BUFFERING
                        meMediaPlaybackManager?.updatePlaybackState(
                            PlaybackStateCompat.STATE_BUFFERING,
                            lastKnownPositionMs.toLong()
                        )
                        print2LogView("play正在缓冲")
                        true
                    }
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                        playerState = if (playWhenReady) {
                            PlayerState.PLAYING
                        } else {
                            PlayerState.PAUSED
                        }
                        if (playWhenReady) {
                            meMediaPlaybackManager?.updatePlaybackState(
                                PlaybackStateCompat.STATE_PLAYING,
                                lastKnownPositionMs.toLong()
                            )
                        }
                        print2LogView("play缓冲结束")
                        true
                    }
                    else -> false
                }
            }

            mediaPlayer.setOnErrorListener { errorPlayer, what, extra ->
                if (!isCurrentPlayer(generation, errorPlayer)) {
                    return@setOnErrorListener true
                }
                print2LogView("play播放错误: what=$what, extra=$extra")
                handlePlaybackError(generation, errorPlayer, what, extra)
                true
            }

            mediaPlayer.prepareAsync()
        } catch (e: IOException) {
            e.printStackTrace()
            print2LogView("播放失败$e")
            handlePlaybackError(
                generation,
                mediaPlayer,
                MediaPlayer.MEDIA_ERROR_UNKNOWN,
                MediaPlayer.MEDIA_ERROR_IO
            )
        } catch (e: Exception) {
            e.printStackTrace()
            print2LogView("播放失败$e")
            handlePlaybackError(
                generation,
                mediaPlayer,
                MediaPlayer.MEDIA_ERROR_UNKNOWN,
                0
            )
        }
    }

    /** Go 推来新的均衡器配置：当前播放器在跑就直接热更新，停止状态则等下次起播读取 */
    private fun applyEqSettings(settings: PlayerEq.Settings) {
        eqPlayer?.updateSettings(settings)
    }

    private fun startMePlaybackAttempt(
        generation: Int,
        url: String,
        resumePositionMs: Int,
        settings: PlayerEq.Settings
    ) {
        loadProgress = -1
        isStop = false
        playerState = PlayerState.PREPARING
        meMediaPlaybackManager?.updatePlaybackState(PlaybackStateCompat.STATE_BUFFERING, lastKnownPositionMs.coerceAtLeast(0).toLong())
        ysSetLedsValue(MeYsLed.VIOLENCE_1, MeYsLed.VIOLENCE_4, 500)
        print2LogView("play播放 $url")
        val pcmPlayer = MePlayer(
            applicationContext,
            url,
            settings,
            HTTP_USER_AGENT,
            object : MePlayer.Listener {
                override fun onPrepared(player: MePlayer, durationMs: Int) {
                    runOnPlaybackThread {
                        if (player !== eqPlayer || generation != playbackGeneration) {
                            return@runOnPlaybackThread
                        }
                        handlePlayerPrepared(
                            generation,
                            durationMs,
                            resumePositionMs,
                            { pos -> player.seekTo(pos) },
                            { startEqPlayer(player) }
                        )
                    }
                }

                override fun onCompletion(player: MePlayer) {
                    runOnPlaybackThread {
                        if (player !== eqPlayer) return@runOnPlaybackThread
                        finishPlaybackAndGoNext(false)
                    }
                }

                override fun onError(player: MePlayer, message: String) {
                    runOnPlaybackThread {
                        if (player !== eqPlayer || generation != playbackGeneration) {
                            return@runOnPlaybackThread
                        }
                        handlePlaybackFailure(generation, message)
                    }
                }
            }
        )
        eqPlayer = pcmPlayer
    }

    private fun handlePlayerPrepared(
        generation: Int,
        durationMs: Int,
        resumePositionMs: Int,
        seekAction: (Int) -> Unit,
        startAction: () -> Unit
    ) {
        if (generation != playbackGeneration) return
        playerState = PlayerState.PREPARED
        playbackDurationMs = durationMs.coerceAtLeast(0)
        print2LogView("play音频时长 ${playbackDurationMs / 1000}")
        meMediaPlaybackManager?.updateMediaMetadata(
            playbackDurationMs.toLong(),
            meMediaPlaybackManager!!.lastTitle,
            null,
            null
        )

        val requestedPosition = pendingSeekPositionMs ?: resumePositionMs
        pendingSeekPositionMs = null
        if (requestedPosition > 0) {
            val seekPosition = if (playbackDurationMs > 0) {
                requestedPosition.coerceAtMost(playbackDurationMs - 1)
            } else {
                requestedPosition
            }
            try {
                seekAction(seekPosition)
                lastKnownPositionMs = seekPosition
                print2LogView("play重试续播 ${seekPosition / 1000}秒")
            } catch (e: RuntimeException) {
                lastKnownPositionMs = 0
                print2LogView("play续播失败，从头播放: $e")
            }
        }

        if (playWhenReady) {
            startAction()
        } else if (syncPlayAtMs != 0L) {
            // 同步开播指令已经到了：按现在的时间重新算等待/追进度
            scheduleSyncPlay()
        } else {
            meMediaPlaybackManager?.updatePlaybackState(
                PlaybackStateCompat.STATE_PAUSED,
                lastKnownPositionMs.coerceAtLeast(0).toLong()
            )
        }
    }

    private fun handlePlaybackError(
        generation: Int,
        errorPlayer: MediaPlayer,
        what: Int,
        extra: Int
    ) {
        if (!isCurrentPlayer(generation, errorPlayer)) {
            return
        }
        val errorMessage = when {
            what == MediaPlayer.MEDIA_ERROR_SERVER_DIED -> "服务器连接断开"
            extra == MediaPlayer.MEDIA_ERROR_IO -> "文件或网络读取失败"
            extra == MediaPlayer.MEDIA_ERROR_MALFORMED -> "音频数据损坏"
            extra == MediaPlayer.MEDIA_ERROR_UNSUPPORTED -> "不支持的格式"
            extra == MediaPlayer.MEDIA_ERROR_TIMED_OUT -> "操作超时"
            extra == -38 -> "播放器状态异常"
            else -> "未知错误 ($what, $extra)"
        }
        handlePlaybackFailure(generation, errorMessage)
    }

    private fun handlePlaybackFailure(generation: Int, errorMessage: String) {
        playerState = PlayerState.ERROR
        stopPlaybackCheckpoint()
        print2LogView("play错误: $errorMessage")
        meMediaPlaybackManager?.updatePlaybackState(
            PlaybackStateCompat.STATE_ERROR,
            lastKnownPositionMs.toLong(),
            errorMessage
        )

        val retryUrl = lastUrl
        val retryPosition = (lastKnownPositionMs - PLAYBACK_RESUME_REWIND_MS).coerceAtLeast(0)
        releasePlayer()

        if (retryUrl != null && retryCount < MAX_PLAYBACK_RETRIES) {
            retryCount++
            print2LogView("play将在1秒后重试，位置 ${retryPosition / 1000}秒")
            playbackHandler.postDelayed({
                if (generation == playbackGeneration && lastUrl == retryUrl && !isStop) {
                    startPlaybackAttempt(generation, retryUrl, retryPosition)
                }
            }, PLAYBACK_RETRY_DELAY_MS)
        } else {
            finishPlaybackAndGoNext(true)
        }
    }

    private fun finishPlaybackAndGoNext(mediaPlayer: MediaPlayer, fromError: Boolean) {
        if (!fromError && mediaPlayer !== player) {
            return
        }
        finishPlaybackAndGoNext(fromError)
    }

    private fun finishPlaybackAndGoNext(fromError: Boolean) {
        clearSyncPlay()
        stopPlaybackCheckpoint()
        releasePlayer()
        playerState = PlayerState.IDLE
        isStop = true
        playWhenReady = false
        resumeAfterAudioFocusGain = false
        retryCount = 0
        lastKnownPositionMs = 0
        playbackDurationMs = 0
        pendingSeekPositionMs = null
        clearLyrics()
        updateSongCover("")

        print2LogView(if (fromError) "play重试失败，跳到下一首" else "play播放完成")
        onPause()
        meMediaPlaybackManager?.updateMediaMetadata(1, null, null, null)
        meMediaPlaybackManager?.updatePlaybackState(PlaybackStateCompat.STATE_BUFFERING, 1)
        if (!MainActivity.startService) {
            MainActivity.me?.finish()
        }
        toGo("next")
    }

    private fun startPreparedPlayer(mediaPlayer: MediaPlayer) {
        if (mediaPlayer !== player ||
            (playerState != PlayerState.PREPARED && playerState != PlayerState.PAUSED)
        ) {
            return
        }

        try {
            mediaPlayer.start()
            onPlayerStarted()
        } catch (e: IllegalStateException) {
            print2LogView("play启动失败: $e")
        }
    }

    private fun startEqPlayer(pcmPlayer: MePlayer) {
        if (pcmPlayer !== eqPlayer ||
            (playerState != PlayerState.PREPARED && playerState != PlayerState.PAUSED)
        ) {
            return
        }
        pcmPlayer.start()
        onPlayerStarted()
    }

    private fun onPlayerStarted() {
        playerState = PlayerState.PLAYING
        playWhenReady = true
        // 小智会话中，中途起播的新歌也要立刻压到 duck 音量
        if (voiceDuckActive) {
            try {
                setActivePlayerVolume(VOICE_DUCK_VOLUME)
            } catch (ignored: RuntimeException) {
            }
        }
        onPlay()
        startPlaybackCheckpoint()
        ysSetLedsValue(MeYsLed.EMPTY)
        MeViomiLed.off()
        // 播放器一出声，小智这轮就收场：聆听中直接关，正在播报的说完再关
        XiaozhiAssistant.onMediaPlaybackStarted()
    }

    private fun isCurrentPlayer(generation: Int, mediaPlayer: MediaPlayer): Boolean {
        return generation == playbackGeneration && mediaPlayer === player
    }

    private fun releasePlayer() {
        stopPlaybackCheckpoint()
        val oldPlayer = player
        val oldEqPlayer = eqPlayer
        player = null
        eqPlayer = null
        try {
            oldPlayer?.release()
        } catch (e: RuntimeException) {
            Log.w("MeService", "release player failed", e)
        }
        try {
            oldEqPlayer?.release()
        } catch (e: RuntimeException) {
            Log.w("MeService", "release eq player failed", e)
        }
    }

    private fun pauseActivePlayer() {
        player?.pause()
        eqPlayer?.pause()
    }

    private fun setActivePlayerVolume(volume: Float) {
        player?.setVolume(volume, volume)
        eqPlayer?.setVolume(volume)
    }

    private fun activePlayerPosition(): Int? {
        return eqPlayer?.currentPosition() ?: player?.currentPosition
    }

    private fun runOnPlaybackThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            playbackHandler.post(action)
        }
    }

    private fun startPlaybackCheckpoint() {
        playbackHandler.removeCallbacks(playbackCheckpointRunnable)
        playbackHandler.postDelayed(
            playbackCheckpointRunnable,
            PLAYBACK_CHECKPOINT_INTERVAL_MS
        )
    }

    private fun stopPlaybackCheckpoint() {
        playbackHandler.removeCallbacks(playbackCheckpointRunnable)
    }

    private fun snapshotPlaybackPosition() {
        if (!isPlayerControllable()) {
            return
        }
        try {
            lastKnownPositionMs = activePlayerPosition()?.coerceAtLeast(0)
                ?: lastKnownPositionMs
        } catch (e: RuntimeException) {
            Log.w("MeService", "read playback position failed", e)
        }
    }

    /** 给 MediaSession 的 PlaybackState 用：优先读播放器实时位置，读不到时退回上次记录的位置 */
    private fun currentPlaybackPositionForState(): Long {
        if (isPlayerControllable()) {
            try {
                activePlayerPosition()?.let { return it.coerceAtLeast(0).toLong() }
            } catch (e: RuntimeException) {
                Log.w("MeService", "read playback position failed", e)
            }
        }
        return lastKnownPositionMs.coerceAtLeast(0).toLong()
    }

    private fun isPlayerControllable(): Boolean {
        return playerState == PlayerState.PREPARED ||
            playerState == PlayerState.PLAYING ||
            playerState == PlayerState.PAUSED ||
            playerState == PlayerState.BUFFERING
    }

    private fun isPlaybackPlaying(): Boolean {
        return playerState == PlayerState.PLAYING || playerState == PlayerState.BUFFERING
    }

    fun wakeScreenForAmbient() {
        Handler(Looper.getMainLooper()).post {
            wakeScreen()
        }
    }

    fun shouldShowPauseIcon(): Boolean = playWhenReady

    /** 当前是否真的在出声（可跨线程读） */
    fun isMediaPlaying(): Boolean =
        playbackStateSnapshot == PlayerState.PLAYING ||
            playbackStateSnapshot == PlayerState.BUFFERING

    /** 是否完全没有音源 */
    fun isMediaIdle(): Boolean = isStop

    /**
     * 小智会话期间压低音乐音量（等同 AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK 的处理），
     * 从开始对话一直压到会话结束（WS 断开）才还原。
     * 刻意不做"拦截 Go 起播"：它想播就播，只是这段时间声音小一点。
     */
    fun setVoiceDuck(on: Boolean) {
        if (voiceDuckActive == on) return
        voiceDuckActive = on
        runOnPlaybackThread {
            if (isPlayerControllable()) {
                val volume = if (on) VOICE_DUCK_VOLUME else 1.0f
                try {
                    setActivePlayerVolume(volume)
                } catch (e: RuntimeException) {
                    Log.w("MeService", "set duck volume failed", e)
                }
            }
        }
    }

    /**
     * 小智会话开始：暂停音乐，返回 true 表示这次真的停了（会话结束要接着播）。
     * 没在播就不动，免得把用户自己暂停的状态当成"要恢复"。
     */
    fun pauseMediaForVoice(): Boolean {
        if (!isMediaPlaying()) return false
        print2LogView("小智对话，暂停播放")
        requestPausePlayback()
        return true
    }

    /** 小智会话结束：把 [pauseMediaForVoice] 暂停的播放接着放下去 */
    fun resumeMediaAfterVoice() {
        if (isStop) return
        print2LogView("小智对话结束，恢复播放")
        requestResumePlayback()
    }

    /**
     * 本机可启动的应用，一行一个「应用名|包名」，给小智的 self.app.list 用。
     * 扫包要一两百毫秒，模型一句话里可能连问几次，所以缓存 [APP_LIST_CACHE_TTL_MS]；
     * 装了/卸了应用最多等一分钟才刷新，够用。
     */
    fun listApps(): String {
        synchronized(appListLock) {
            if (appListCache.isNotEmpty() &&
                System.currentTimeMillis() - appListCacheTime < APP_LIST_CACHE_TTL_MS
            ) {
                return appListCache
            }
        }
        val text = try {
            val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
            packageManager.queryIntentActivities(intent, 0)
                .asSequence()
                .map { "${it.loadLabel(packageManager)}|${it.activityInfo.packageName}" }
                .distinctBy { it.substringAfterLast('|') }
                .sortedBy { it.substringBefore('|') }
                .joinToString("\n")
                .ifEmpty { "本机没有可启动的应用" }
        } catch (e: Exception) {
            Log.w("MeService", "list apps failed", e)
            print2LogView("读取应用列表失败 $e")
            return "读取应用列表失败：${e.message}"
        }
        synchronized(appListLock) {
            appListCache = text
            appListCacheTime = System.currentTimeMillis()
        }
        return text
    }

    /** 辅助功能服务实例，没开时为 null */
    private fun accessibleUi(): MeAccessibilityService? = MeAccessibilityService.instance

    /**
     * DUMPUI 的落地：把辅助功能看到的当前界面剪枝成清单，一行一条打进日志页。
     * 纯读，不点任何东西；辅助功能没开时如实打出来。
     */
    private fun dumpAccessibleUi() {
        val service = MeAccessibilityService.instance
        if (service == null) {
            print2LogView("DUMPUI：辅助功能未开启，读不到界面")
            return
        }
        val lines = try {
            service.dumpClickableNodes()
        } catch (e: Exception) {
            Log.w("MeService", "dump ui failed", e)
            listOf("DUMPUI 出错 $e")
        }
        print2LogView("DUMPUI：当前界面 ${lines.size} 条，格式 序号|主文本|类型|副文本|中心点|动作")
        lines.forEach { print2LogView(it) }
    }

    /** 按包名打开应用，给小智的 self.app.launch 用 */
    fun openApp(packageName: String): String {
        val launchIntent = try {
            packageManager.getLaunchIntentForPackage(packageName)
        } catch (e: Exception) {
            Log.w("MeService", "get launch intent failed", e)
            null
        } ?: return "打不开：$packageName（没有可启动的界面，可能已停用、未安装或没有桌面图标）"
        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
        } catch (e: Exception) {
            packageName
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        mainHandler.post {
            try {
                startActivity(launchIntent)
                print2LogView("打开应用 $label")
            } catch (e: Exception) {
                Log.w("MeService", "open app failed", e)
                print2LogView("打开应用失败 $label $e")
            }
        }
        return "正在打开 $label"
    }

    /**
     * 回到时钟，给小智的 self.app.clock 用。
     * 走和「自动回到时钟」同一套：按「使用大屏时钟」开关在 DeskActivity / ClockActivity 之间选。
     */
    fun openClock(): String {
        val deskClock = MeSettings.isEnabled(this, MeSettings.KEY_DESK_CLOCK)
        mainHandler.post {
            try {
                MeSettings.applyClockTheme(this)
                startActivity(MeSettings.createClockIntent(this).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra("clockMode", true)
                })
                print2LogView("回到时钟")
            } catch (e: Exception) {
                Log.w("MeService", "open clock failed", e)
                print2LogView("回到时钟失败 $e")
            }
        }
        return if (deskClock) "已回到大屏时钟" else "已回到时钟"
    }

    /**
     * 小智 MCP 工具下发的命令（上游已按白名单校验过）。
     * 走和按键/语音同一条 Go 命令管道，所以界面上看到的状态是同步的。
     * Go 处理都很快，写完等 500ms 把它这期间打回来的行一起交给模型；
     * 一条都没有就说明这条命令本来就没输出。
     */
    fun runPlayerCommand(command: String): String {
        if (writer == null) return "播放器未启动"
        val buffer = StringBuilder()
        synchronized(commandOutputLock) { commandOutput = buffer }
        return try {
            if (!writeGoCommand(command)) {
                "播放器未启动"
            } else {
                // 等的时候不能占着 MeService 的锁，读管道那头的线程要用
                Thread.sleep(COMMAND_OUTPUT_WAIT_MS)
                val text = synchronized(commandOutputLock) { buffer.toString().trim() }
                if (text.isEmpty()) "已执行 $command" else text
            }
        } catch (e: Exception) {
            Log.w("MeService", "run player command failed", e)
            "命令发送失败：${e.message}"
        } finally {
            synchronized(commandOutputLock) { commandOutput = null }
        }
    }

    /** 待播放列表的 qlist / qjump 走这里写进 Go 命令管道 */
    fun sendQueueCommand(command: String): Boolean = writeGoCommand(command)

    /** 只负责把命令写进 Go 的命令管道，返回 false 表示没写成功 */
    @Synchronized
    private fun writeGoCommand(command: String): Boolean {
        val out = writer ?: return false
        out.println(command)
        out.flush()
        return true
    }

    /** Go 给 App 的协议行都是大写开头的（PLAY / VOL / SONGID / WEATHER ...），这些不给模型看 */
    private fun isProtocolLine(line: String): Boolean =
        line.length >= 2 && line[0] in 'A'..'Z' && line[1] in 'A'..'Z'

    /**
     * 全屋同步开播：T 时刻偏移为 0 的设备应在曲目 0ms，本机偏移 defaultSeek，
     * 任意时刻应在的位置 = 当前unix_ms - T + defaultSeek，负的就等到点从 0 播，正的就 seek 追进度。
     */
    private fun handlePlayAt(t: Long) {
        if (isStop) return
        if (t == lastPlayAtMs) return // 同一条指令的重复广播
        lastPlayAtMs = t
        syncPlayAtMs = t
        scheduleSyncPlay()
    }

    private fun clearSyncPlay() {
        syncPlayAtMs = 0L
        syncCorrectRunnable?.let { playbackHandler.removeCallbacks(it) }
        syncCorrectRunnable = null
    }

    // 开播后等 SYNC_CORRECT_AFTER_MS 再校一次：AudioTrack/硬件起播有延迟，
    // 到那时按时间基准算出该在的位置，实际落后/超前就 seek 一次补齐
    private fun scheduleSyncCorrection() {
        syncCorrectRunnable?.let { playbackHandler.removeCallbacks(it) }
        syncCorrectRunnable = null
        val t = lastPlayAtMs
        if (t == 0L || isStop) return
        val due = t + SYNC_CORRECT_AFTER_MS
        val delay = (due - System.currentTimeMillis()).coerceAtLeast(0L)
        val runnable = Runnable {
            syncCorrectRunnable = null
            if (isStop || lastPlayAtMs != t || playerState != PlayerState.PLAYING) return@Runnable
            val expected = System.currentTimeMillis() - t + defaultSeek
            val actual = try {
                activePlayerPosition()?.toLong()
            } catch (e: IllegalStateException) {
                null
            }
            if (actual == null) return@Runnable
            val diff = expected - actual
            print2LogView("同步校正 期望 ${expected}ms 实际 ${actual}ms 差 ${diff}ms")
            if (kotlin.math.abs(diff) < SYNC_CORRECT_THRESHOLD_MS) return@Runnable
            if (expected < 0) return@Runnable
            if (playbackDurationMs > 0 && expected >= playbackDurationMs - 200) return@Runnable
            seekPlaybackTo(expected.toInt())
        }
        syncCorrectRunnable = runnable
        playbackHandler.postDelayed(runnable, delay)
    }

    private fun scheduleSyncPlay() {
        val t = syncPlayAtMs
        if (t == 0L || isStop) return
        var elapsed = System.currentTimeMillis() - t + defaultSeek
        if (elapsed < 0) {
            // 定时器精度不够，直接阻塞，最多2秒
            // 用单调时钟 + parkNanos，最后 1.5ms 自旋，避免 Handler/Thread.sleep 的唤醒误差
            val waitMs = (-elapsed).coerceAtMost(MAX_SYNC_BLOCK_MS)
            val deadlineNanos = SystemClock.elapsedRealtimeNanos() + waitMs * 1_000_000L
            while (true) {
                val remain = deadlineNanos - SystemClock.elapsedRealtimeNanos()
                if (remain <= 0L) break
                if (remain > SPIN_NANOS) {
                    LockSupport.parkNanos(remain - SPIN_NANOS / 2)
                }
            }
            if (syncPlayAtMs != t || isStop) return
            elapsed = if (-elapsed > MAX_SYNC_BLOCK_MS) 0L
            else (SystemClock.elapsedRealtimeNanos() - deadlineNanos) / 1_000_000L
        }
        startPlaybackAt(elapsed.coerceAtLeast(0))
    }



    private fun startPlaybackAt(positionMs: Long) {
        if (isStop) {
            clearSyncPlay()
            return
        }
        // 还没加载好：保留 syncPlayAtMs，等 handlePlayerPrepared 时再按当时时间追进度
        if (playerState != PlayerState.PREPARED &&
            playerState != PlayerState.PAUSED &&
            playerState != PlayerState.PLAYING
        ) {
            return
        }
        val clamped = if (playbackDurationMs > 0) {
            positionMs.coerceAtMost((playbackDurationMs - 1).toLong())
        } else {
            positionMs
        }
        val pos = clamped.coerceAtLeast(0).toInt()
        syncPlayAtMs = 0L
        playWhenReady = true
        resumeAfterAudioFocusGain = false
        print2LogView("同步开播 位置 ${pos}ms 偏移 ${defaultSeek}ms")
        val alreadyPlaying = playerState == PlayerState.PLAYING
        // 正在播时点“尝试对齐”等场景 pos 会是 0，也必须 seek 回 0 才有效果
        if ((pos > 0 || alreadyPlaying) && (player != null || eqPlayer != null)) {
            try {
                player?.seekTo(pos)
                eqPlayer?.seekTo(pos)
                lastKnownPositionMs = pos
                meMediaPlaybackManager?.updatePlaybackState(
                    PlaybackStateCompat.STATE_PLAYING,
                    pos.toLong()
                )
            } catch (e: IllegalStateException) {
                print2LogView("同步开播跳转失败: $e")
            }
        }
        if (alreadyPlaying) {
            scheduleSyncCorrection()
            return
        }
        val currentPlayer = player
        val currentEqPlayer = eqPlayer
        if (currentPlayer != null) {
            startPreparedPlayer(currentPlayer)
        } else if (currentEqPlayer != null) {
            startEqPlayer(currentEqPlayer)
        }
        scheduleSyncCorrection()
    }

    private fun requestPausePlayback(
        resumeAfterFocusGain: Boolean = false,
        // Go 自己发来的 PAUSE 不能再回传 pause1，否则这条命令会在
        // 下一次 PlayUrl 之后才被 Go 读到，把 IsPaused 永久置为 true
        notifyGo: Boolean = true
    ) {
        if (notifyGo) {
            toGo("pause1")
        }
        runOnPlaybackThread {
            clearSyncPlay()
            this.resumeAfterAudioFocusGain = resumeAfterFocusGain && playWhenReady
            playWhenReady = false
            if (isPlaybackPlaying()) {
                snapshotPlaybackPosition()
                try {
                    pauseActivePlayer()
                    playerState = PlayerState.PAUSED
                    stopPlaybackCheckpoint()
                    onPause()
                } catch (e: IllegalStateException) {
                    print2LogView("play暂停失败: $e")
                }
            }
        }
    }

    private fun requestResumePlayback() {
        toGo("pause0")
        runOnPlaybackThread {
            clearSyncPlay()
            playWhenReady = true
            resumeAfterAudioFocusGain = false
            val currentPlayer = player
            val currentEqPlayer = eqPlayer
            if (currentPlayer != null &&
                (playerState == PlayerState.PREPARED || playerState == PlayerState.PAUSED)
            ) {
                startPreparedPlayer(currentPlayer)
            } else if (currentEqPlayer != null &&
                (playerState == PlayerState.PREPARED || playerState == PlayerState.PAUSED)
            ) {
                startEqPlayer(currentEqPlayer)
            }
        }
    }

    private fun pausePlaybackForAudioFocus() {
        requestPausePlayback(true)
    }

    private fun resumePlaybackAfterAudioFocus() {
        runOnPlaybackThread {
            if (isPlayerControllable()) {
                setActivePlayerVolume(1.0f)
            }
            if (resumeAfterAudioFocusGain) {
                requestResumePlayback()
            }
            // 无论之前是否在播放，重新获得焦点后都要安排自动回到时钟
            scheduleAutoBackToClock()
        }
    }

    fun seekPlaybackTo(positionMs: Int) {
        runOnPlaybackThread {
            val target = positionMs.coerceAtLeast(0)
            if (playerState == PlayerState.PREPARING) {
                pendingSeekPositionMs = target
                return@runOnPlaybackThread
            }
            if (!isPlayerControllable()) {
                return@runOnPlaybackThread
            }
            try {
                val clampedTarget = if (playbackDurationMs > 0) {
                    target.coerceAtMost(playbackDurationMs - 1)
                } else {
                    target
                }
                player?.seekTo(clampedTarget)
                eqPlayer?.seekTo(clampedTarget)
                lastKnownPositionMs = clampedTarget
                val playbackState = when (playerState) {
                    PlayerState.PLAYING -> PlaybackStateCompat.STATE_PLAYING
                    PlayerState.PAUSED, PlayerState.PREPARED -> PlaybackStateCompat.STATE_PAUSED
                    else -> -1
                }
                if (playbackState != -1) {
                    meMediaPlaybackManager?.updatePlaybackState(playbackState, clampedTarget.toLong())
                }
            } catch (e: IllegalStateException) {
                print2LogView("play跳转失败: $e")
            }
        }
    }

    fun getPlaybackPosition(): Int? {
        if (!isPlayerControllable()) {
            return null
        }
        return try {
            activePlayerPosition()
        } catch (e: IllegalStateException) {
            null
        }
    }

    fun getPlaybackDuration(): Int {
        return if (isPlayerControllable()) playbackDurationMs else 0
    }

    fun getCurrentLyric(positionMs: Int?): String? {
        if (positionMs == null || !MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)) {
            return null
        }
        val lines = lyricLines
        if (lines.isEmpty()) return null
        val result = lines.binarySearchBy(positionMs + 200) { it.timeMs }
        val index = if (result >= 0) result else -result - 2
        return if (index >= 0) lines[index].text else ""
    }

    /**
     * 当前这首歌有没有歌词（与播到哪一句无关），用于让歌词条常驻占位。
     */
    fun hasLyrics(): Boolean {
        return MeSettings.isEnabled(this, MeSettings.KEY_LYRICS) && lyricLines.isNotEmpty()
    }

    @Synchronized
    fun syncLyricsSetting() {
        if (!MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)) {
            clearLyrics(false)
            return
        }
        val songId = currentSongId
        val musicApi = currentMusicApi
        if (songId != null && lyricSongId != "$musicApi:$songId") {
            loadLyrics(songId, musicApi)
        }
    }

    /**
     * 更新当前歌曲封面地址。地址为空表示没有封面，
     * Desk/Clock 和通知媒体控件都会恢复默认 app logo。
     */
    private fun updateSongCover(cover: String) {
        val normalized = cover.trim()
        if (songCoverUrl == normalized) return
        songCoverUrl = normalized
        loadSongCover(normalized)
    }

    /** 统一下载当前歌曲封面，供界面和通知/媒体控件共用 */
    private fun loadSongCover(url: String) {
        mainHandler.post {
            coverLoadToken++
            val token = coverLoadToken
            songCoverBitmap = null
            applySongCoverArt(null)
            notifySongCoverChanged()
            if (url.isEmpty()) return@post
            val metrics = resources.displayMetrics
            val coverSize = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(512)
            Thread {
                val bitmap = SongCoverLoader.load(url, coverSize, coverSize)
                mainHandler.post {
                    if (token != coverLoadToken) {
                        bitmap?.recycle()
                        return@post
                    }
                    if (bitmap == null) return@post
                    songCoverBitmap = bitmap
                    applySongCoverArt(bitmap)
                    notifySongCoverChanged()
                }
            }.start()
        }
    }

    /** 更新通知大图标和系统媒体控件的封面，art 为 null 时通知用默认 app logo、album art 清空 */
    private fun applySongCoverArt(art: Bitmap?) {
        notificationLargeIcon = art ?: defaultNotificationIcon
        meMediaPlaybackManager?.updateAlbumArt(art)
        refreshNotification()
    }

    /** 让正在显示的封面按当前状态重新应用 */
    fun notifySongCoverChanged() {
        mainHandler.post {
            DeskActivity.me?.onSongCoverChanged()
            ClockActivity.me?.onSongCoverChanged()
        }
    }

    @Synchronized
    private fun clearLyrics(clearSongId: Boolean = true) {
        lyricVersion++
        lyricSongId = null
        lyricLines = emptyList()
        if (clearSongId) {
            currentSongId = null
            hasPendingSongId = false
        }
    }

    private fun loadLyrics(songId: String, musicApi: String) {
        val key = "$musicApi:$songId"
        val version = synchronized(this) {
            lyricVersion++
            lyricSongId = key
            lyricLines = emptyList()
            lyricVersion
        }
        Thread {
            try {
                val result = when (musicApi) {
                    "qq" -> parseLyric(fetchQqLyric(songId))
                    "kugou" -> parseLyric(fetchKugouLyric(songId))
                    else -> fetchNeteaseLyric(songId)
                }

                // 切歌后丢弃旧请求返回的歌词
                synchronized(this) {
                    if (version == lyricVersion && lyricSongId == key &&
                        MeSettings.isEnabled(this, MeSettings.KEY_LYRICS)) {
                        lyricLines = result
                    }
                }
            } catch (e: Exception) {
                print2LogView("获取歌词失败: ${e.message}")
            }
        }.start()
    }

    private fun httpGetText(url: String, referer: String? = null): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            UnsafeHttps.configure(connection)
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.setRequestProperty("User-Agent", HTTP_USER_AGENT)
            if (referer != null) connection.setRequestProperty("Referer", referer)
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun decodeBase64Text(text: String): String {
        if (text.isEmpty()) return ""
        return try {
            String(Base64.decode(text, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: Exception) {
            text
        }
    }

    private fun fetchNeteaseLyric(songId: String): List<LyricLine> {
        val json = JSONObject(httpGetText("https://music.163.com/api/song/lyric?lv=-1&tv=-1&id=$songId"))
        if (json.optBoolean("pureMusic")) return emptyList()
        val original = parseLyric(json.optJSONObject("lrc")?.optString("lyric").orEmpty())
        val translated = parseLyric(json.optJSONObject("tlyric")?.optString("lyric").orEmpty())
            .associateBy { it.timeMs }
        val hasTranslation = translated.values.any { it.text.isNotBlank() }
        return original.map { line ->
            val translatedLine = translated[line.timeMs]
            val translation = translatedLine?.text
            when {
                line.text.isBlank() -> line
                !translation.isNullOrBlank() && translation != line.text -> {
                    line.copy(text = line.text + "\n" + translation)
                }
                translatedLine != null -> line
                // 双语歌词可能只有部分原文行能在 tlyric 中找到对应翻译，
                // 这些行也保留双语布局所需的末尾换行；单语歌词不补换行。
                hasTranslation -> line.copy(text = line.text + "\n")
                else -> line
            }
        }
    }

    private fun fetchQqLyric(songId: String): String {
        val mid = URLEncoder.encode(songId, "UTF-8")
        val url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$mid" +
            "&format=json&nobase64=1&g_tk=5381&loginUin=0&hostUin=0" +
            "&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0"
        val json = JSONObject(httpGetText(url, "https://y.qq.com/portal/player.html"))
        val retcode = json.optInt("retcode", 0)
        if (retcode != 0) throw IOException("QQ歌词接口 retcode=$retcode")
        val lyric = json.optString("lyric")
        // nobase64=1 时直接是 LRC；若接口仍返回 Base64 则兜底解码
        return if (lyric.contains("[")) lyric else decodeBase64Text(lyric)
    }

    private fun fetchKugouLyric(songId: String): String {
        val hash = songId.substringBefore('_')
        val searchUrl = "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=&duration=&hash=" +
            URLEncoder.encode(hash, "UTF-8") + "&album_audio_id="
        val searchJson = JSONObject(httpGetText(searchUrl))
        val candidates = searchJson.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) return ""
        val candidate = candidates.optJSONObject(0) ?: return ""
        val id = candidate.optString("id")
        val accesskey = candidate.optString("accesskey")
        if (id.isEmpty() || accesskey.isEmpty()) return ""
        val downloadUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id=" +
            URLEncoder.encode(id, "UTF-8") + "&accesskey=" + URLEncoder.encode(accesskey, "UTF-8") +
            "&fmt=lrc&charset=utf8"
        val downloadJson = JSONObject(httpGetText(downloadUrl))
        return decodeBase64Text(downloadJson.optString("content"))
    }

    private fun parseLyric(text: String): List<LyricLine> {
        val timeRegex = Regex("\\[(\\d+):(\\d{2})(?:[.:](\\d{1,3}))?]")
        val offset = Regex("\\[offset:([+-]?\\d+)]", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val result = mutableListOf<LyricLine>()

        // 一行可能对应多个时间点
        text.lineSequence().forEach { row ->
            val times = timeRegex.findAll(row).toList()
            if (times.isEmpty()) return@forEach
            val content = row.substring(times.last().range.last + 1).trim()
            times.forEach { match ->
                val fraction = match.groupValues[3].padEnd(3, '0').take(3).toInt()
                val timeMs = (match.groupValues[1].toInt() * 60000 +
                    match.groupValues[2].toInt() * 1000 + fraction + offset).coerceAtLeast(0)
                result.add(LyricLine(timeMs, content))
            }
        }
        return result.groupBy { it.timeMs }
            .map { it.value.last() }
            .sortedBy { it.timeMs }
    }

    private fun stopPlayback(resetProgress: Boolean = true) {
        clearLyrics()
        updateSongCover("")
        runOnPlaybackThread {
            clearSyncPlay()
            playbackGeneration++
            releasePlayer()
            playerState = PlayerState.IDLE
            playWhenReady = false
            resumeAfterAudioFocusGain = false
            retryCount = 0
            pendingSeekPositionMs = null
            isStop = true
            if (resetProgress) {
                lastKnownPositionMs = 0
                playbackDurationMs = 0
            }
            onPause()
            meMediaPlaybackManager?.updateMediaMetadata(0, null, null, null)
            meMediaPlaybackManager?.updatePlaybackState(PlaybackStateCompat.STATE_CONNECTING, 0)
            ysSetLedsValue(MeYsLed.EMPTY)
            MeViomiLed.off()
        }
    }

    private fun requestTrackChange(action: String) {
        // 停止键：正在播放就先照常停止，只有已经停下来了才轮到小智
        // 开了「触发智能启停」时，这一下按会话状态决定 唤醒 / 结束 / 打断
        if (action == "stop" && isStop && MeSettings.xiaozhiEnabled) {
            print2LogView(
                if (MeSettings.isXiaozhiSmartToggle(this)) "停止状态下 触发智能启停"
                else "停止状态下 唤醒小智"
            )
            if (XiaozhiAssistant.smartToggle()) return
        }
        clearLyrics()
        updateSongCover("")
        runOnPlaybackThread {
            clearSyncPlay()
            playbackGeneration++
            releasePlayer()
            playerState = PlayerState.IDLE
            playWhenReady = false
            resumeAfterAudioFocusGain = false
            retryCount = 0
            lastKnownPositionMs = 0
            playbackDurationMs = 0
            pendingSeekPositionMs = null
            isStop = true
            toGo(action)
        }
    }

    /**
     * 在shell中运行主程序
     */
    private fun runShell() {
        shellThread = Thread(Runnable {
            try {
                // 因为经常只更新android app，传个版本号进去
                val versionName = packageManager.getPackageInfo(packageName, 0).versionName
                // 输入start可以启动 exit可以退出
                val workdayAlarmClock = applicationInfo.nativeLibraryDir + "/libWorkdayAlarmClock.so app "
                val command = "alias exit='echo EXIT'\n" +
                        "alias run='cd " + filesDir.absolutePath + ";pwd;getprop ro.product.cpu.abilist;getprop ro.product.cpu.abi;ip a|grep \"et \";" + workdayAlarmClock + versionName + "||" + workdayAlarmClock + "'\n" +
                        "run"
                shellProcess = ProcessBuilder("sh")
                    .redirectErrorStream(true)
                    .start()

                val reader = BufferedReader(InputStreamReader(shellProcess!!.inputStream))
                writer = PrintWriter(shellProcess!!.outputStream)
                send2Shell(command)

                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    try {
                        checkAction(line, true)
                    } catch (e: Exception) {
                        e.printStackTrace()
                        print2LogView("Shell解析出错 $e")
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                print2LogView("Shell运行出错 $e")
            }
        })
        shellThread!!.start()
    }

    private fun readProcessOutput(process: Process) {
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                try {
                    checkAction(line, true)
                } catch (e: Exception) {
                    e.printStackTrace()
                    print2LogView("进程输出解析出错 $e")
                }
            }
        }
    }

    /**
     * 向shell输入
     */
    fun send2Shell(cmd: String) {
        try {
            // 内部指令
            if (cmd.startsWith("ysled ")) {
                val n = cmd.substring(6).split("-")
                print2LogView("设置一说led ${n[0]}到${n.last()} $mBreathLedsManager")
                ysSetLedsValue(n[0].toInt(), n.last().toInt())
                return
            } else if (cmd.startsWith("ysledre ")) {
                val n = cmd.substring(8).split("-")
                print2LogView("设置一说led重复 ${n[0]}到${n.last()} 延迟${n[1]}ms ")
                ysSetLedsValue(n[0].toInt(), n.last().toInt(), n[1].toLong(), true)
                return
            } else if (cmd == "app") {
                // 打开应用列表
                val appListIntent = Intent(this, AppListActivity::class.java)
                startActivity(appListIntent)
                return
            }
            writer?.println(cmd)
            writer?.flush()
        } catch (e: Exception) {
            e.printStackTrace()
            print2LogView("Shell执行出错 $e")
        }
    }


    /**
     * 响应按键 (统一入口)
     * 有长按检测，UI按钮不能用这个
     * @param keyCode 按键码
     * @param isDown true=按下, false=抬起
     * @param repeatCount 长按重复次数，绑定键按住不重复触发
     */
    fun keyHandle(keyCode: Int, isDown: Boolean, repeatCount: Int = 0): Boolean {
        // 抓键弹窗开着时只让弹窗收键，别把已经绑定的动作又执行一遍
        if (KeyBindings.capturing) {
            if (isDown && repeatCount == 0) {
                KeyBindings.offerKeyToCapture(keyCode)
            }
            return true
        }
        // 按键绑定优先：命中的键直接执行绑定动作，不再走下面的硬编码逻辑
        val boundAction = KeyBindings.actionOf(keyCode)
        if (boundAction != null && boundAction != KeyBindings.ACTION_MULTI_CLICK) {
            if (boundAction == KeyBindings.ACTION_NEXT || boundAction == KeyBindings.ACTION_PREVIOUS) {
                // 绑定的上下曲键也支持长按快进快退
                return handleMediaTrackKey(
                    keyCode,
                    isDown,
                    if (boundAction == KeyBindings.ACTION_NEXT) 1 else -1
                )
            }
            if (boundAction == KeyBindings.ACTION_AI_WAKE) {
                return handleBoundAiWakeKey(keyCode, isDown, repeatCount)
            }
            if (!isDown) return true
            if (repeatCount > 0) return true
            return performBoundAction(boundAction)
        }
        if (boundAction == null && cameraHttpServer?.handleSensorKeyEvent(keyCode, isDown) == true) {
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            // 蓝牙音响一次按键只发一个码，双击要跨 PLAY / PAUSE 配对
            return keyHandleBluetoothToggle(keyCode, isDown)
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
            || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            return handleMediaPlayKey(keyCode, isDown)
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
            || keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            return handleMediaTrackKey(keyCode, isDown)
        }
        // 维护多击键 一键 1key键
        val isMultiClick = keyCode in setOf(
            // 叮咚Play
            KeyEvent.KEYCODE_SOFT_SLEEP,
            // 照照乐
            KeyEvent.KEYCODE_ZENKAKU_HANKAKU,
            if (isBonjour) KeyEvent.KEYCODE_VOLUME_MUTE else 0,
            if (Build.MODEL == "S14G") 0 else KeyEvent.KEYCODE_FOCUS,
            // 国美云
            KeyEvent.KEYCODE_F11
        ) || KeyBindings.isMultiClickKey(keyCode) || ((keyCode == KeyEvent.KEYCODE_POWER ||
                keyCode == KeyEvent.KEYCODE_HOME) && MeSettings.noScreenEnabled)
        val isVolKey = keyCode in setOf(
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN
        )

        // === 按下 ===
        if (isDown) {
            if (isMultiClick || isVolKey) {
                if (multiClickKeyCode == keyCode) {
                    return true
                }
                if (multiClickKeyCode == KeyEvent.KEYCODE_VOLUME_UP && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                    || multiClickKeyCode == KeyEvent.KEYCODE_VOLUME_DOWN && keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    // 同时按下两个音量键
                    resetMultiClickState()
                    print2LogView("两个音量键 停止")
                    ClockActivity.me?.showMsg("停止")
                    toGo("stop")
                    return true
                }
                // 取消已有窗口定时器
                if (multiClickState == 2) {
                    clickWindowRunnable?.let { multiClickHandler.removeCallbacks(it) }
                    clickWindowRunnable = null
                }
                multiClickKeyCode = keyCode
                longPressDownTime = System.currentTimeMillis()
                longPressTriggered = false
                multiClickState = 1 // KEY_DOWN
                // 启动900ms长按定时器
                longPressRunnable = Runnable {
                    if (multiClickKeyCode != keyCode || multiClickState != 1) {
                        return@Runnable
                    }
                    if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                        ClockActivity.me?.showMsg("下一首")
                        print2LogView("长按音量加 下一首")
                        requestTrackChange("next")
                        longPressTriggered = true
                    } else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                        ClockActivity.me?.showMsg("上一首")
                        print2LogView("长按音量减 上一首")
                        requestTrackChange("prev")
                        longPressTriggered = true
                    } else {
                        print2LogView("长按停止")
                        ClockActivity.me?.showMsg("停止")
                        requestTrackChange("stop")
                        longPressTriggered = true
                    }
                    multiClickState = 3 // LONG_PRESSED
                }
                multiClickHandler.postDelayed(longPressRunnable!!, 900)
                return true
            }
            // 非多击/音量键: 按下立即响应
            return keyHandleAction(keyCode)
        }

        // === 抬起 ===
        if (isMultiClick) {
            longPressRunnable?.let { multiClickHandler.removeCallbacks(it) }
            longPressRunnable = null
            if (longPressTriggered) {
                if (keyCode == KeyEvent.KEYCODE_ZENKAKU_HANKAKU) {
                    val holdTime = System.currentTimeMillis() - longPressDownTime
                    if (holdTime > 11000) {
                        try {
                            val intent = Intent()
                            intent.component = ComponentName("com.zyyme.moonlight.unofficial", "com.limelight.PcView")
                            startActivity(intent)
                        } catch (e: Exception) {
                            print2LogView("启动咩Moonlight失败")
                            e.printStackTrace()
                        }
                    } else if (holdTime > 9000) {
                        try {
                            val intent = Intent()
                            intent.component = ComponentName("com.example.kenna", "com.example.kenna.activity.SecondActivity")
                            startActivity(intent)
                        } catch (e: Exception) {
                            print2LogView("启动小魔镜应用失败")
                            e.printStackTrace()
                        }
                    } else if (holdTime > 7000) {
                        startAp()
                    }
                }
                resetMultiClickState()
                return true
            }
            multiClickCount++
            multiClickState = 2 // WAIT_CLICKS
            clickWindowRunnable = Runnable {
                processMultiClick(multiClickKeyCode, multiClickCount)
            }
            multiClickHandler.postDelayed(clickWindowRunnable!!, 600)
            return true
        }

        if (isVolKey) {
            longPressRunnable?.let { multiClickHandler.removeCallbacks(it) }
            longPressRunnable = null
            if (longPressTriggered) {
                resetMultiClickState()
                return true
            }
            // 立即调音量
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            } else {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            }
            val per = (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 100).toInt()
            ClockActivity.me?.showMsg("音量${per}%")
            print2LogView("音量${if (keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_VOLUME_UP)) "加" else "减"} ${per}%")
            resetMultiClickState()
            return true
        }

        // 其他键 up不处理
        return false
    }

    /**
     * 绑定的AI唤醒键：按下触发唤醒；按住超过 [AI_WAKE_KEY_HOLD_MS] 后松手，
     * 结束聆听并提交给小智。
     */
    private fun handleBoundAiWakeKey(keyCode: Int, isDown: Boolean, repeatCount: Int): Boolean {
        if (isDown) {
            if (repeatCount > 0 || aiWakeKeyCode == keyCode) return true
            aiWakeKeyCode = keyCode
            aiWakeKeyDownAt = System.currentTimeMillis()
            print2LogView("按键绑定 唤醒小智")
            XiaozhiAssistant.smartToggle(chime = true)
            return true
        }
        if (aiWakeKeyCode != keyCode) return true
        val held = System.currentTimeMillis() - aiWakeKeyDownAt >= AI_WAKE_KEY_HOLD_MS
        aiWakeKeyCode = 0
        if (held) {
            print2LogView("按键绑定 AI唤醒 松手 结束聆听")
            XiaozhiAssistant.finishListening()
        }
        return true
    }

    /**
     * 处理上一首、下一首键。短按在抬起时切歌，长按后连续 seek。
     * [directionOverride] 非 0 时按它定方向（绑定键用），否则按 keyCode 判断。
     */
    private fun handleMediaTrackKey(keyCode: Int, isDown: Boolean, directionOverride: Int = 0): Boolean {
        val direction = if (directionOverride != 0) {
            directionOverride
        } else if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            1
        } else {
            -1
        }
        if (isDown) {
            // 部分设备会重复发送 ACTION_DOWN，保持同一次按键状态即可。
            if (mediaTrackKeyCode == keyCode) return true
            stopMediaTrackLongPress()
            mediaTrackKeyCode = keyCode
            mediaTrackLongPressTriggered = false
            mediaTrackLongPressRunnable = Runnable {
                if (mediaTrackKeyCode != keyCode || mediaTrackLongPressTriggered) return@Runnable
                mediaTrackLongPressTriggered = true
                print2LogView(if (direction > 0) "长按媒体按键 快进" else "长按媒体按键 快退")
                seekMediaTrack(direction)
                mediaTrackSeekRunnable = object : Runnable {
                    override fun run() {
                        if (mediaTrackKeyCode != keyCode || !mediaTrackLongPressTriggered) return
                        seekMediaTrack(direction)
                        multiClickHandler.postDelayed(this, MEDIA_TRACK_SEEK_INTERVAL_MS)
                    }
                }
                multiClickHandler.postDelayed(mediaTrackSeekRunnable!!, MEDIA_TRACK_SEEK_INTERVAL_MS)
            }
            multiClickHandler.postDelayed(mediaTrackLongPressRunnable!!, MEDIA_TRACK_LONG_PRESS_DELAY_MS)
            return true
        }

        if (mediaTrackKeyCode != keyCode) return true
        val wasLongPress = mediaTrackLongPressTriggered
        stopMediaTrackLongPress()
        if (!wasLongPress) {
            if (direction > 0) {
                ClockActivity.me?.showMsg("下一首")
                print2LogView("媒体按键 下一首")
                requestTrackChange("next")
            } else {
                ClockActivity.me?.showMsg("上一首")
                print2LogView("媒体按键 上一首")
                requestTrackChange("prev")
            }
        }
        return true
    }

    private fun seekMediaTrack(direction: Int) {
        getPlaybackPosition()?.let { position ->
            seekPlaybackTo(position + direction * MEDIA_TRACK_SEEK_STEP_MS)
        }
    }

    /**
     * 实体播放键：
     * - 双击（确认键 / 播放暂停 / 播放）= 唤醒小智 / 打断（仅小智模块启用时，单击会因此延后 [XIAOZHI_DOUBLE_CLICK_WINDOW_MS]）
     * - 长按 900ms = 一键（保持原样）
     * - 短按 = 播放/暂停（保持原样）
     *
     * 只有多击键和播放控制键会进这个方法
     */
    private fun handleMediaPlayKey(keyCode: Int, isDown: Boolean): Boolean {
        val xiaozhiEnabled = MeSettings.xiaozhiEnabled
        if (isDown) {
            if (mediaPlayKeyCode == keyCode) return true
            if (xiaozhiEnabled &&
                centerClickGate.onDown(
                    System.currentTimeMillis(),
                    true
                ) == DoubleClickGate.DownResult.DOUBLE
            ) {
                // 第一击排队的单击要作废，这一击的长按也不要
                stopMediaPlayLongPress()
                print2LogView("双击 唤醒小智")
                XiaozhiAssistant.start()
                return true
            }
            stopMediaPlayLongPress()
            mediaPlayKeyCode = keyCode
            mediaPlayLongPressTriggered = false
            mediaPlayLongPressRunnable = Runnable {
                if (mediaPlayKeyCode != keyCode || mediaPlayLongPressTriggered) return@Runnable
                mediaPlayLongPressTriggered = true
                print2LogView("长按媒体按键 一键")
                ClockActivity.me?.showMsg("一键")
                toGo("1key")
            }
            multiClickHandler.postDelayed(mediaPlayLongPressRunnable!!, MEDIA_TRACK_LONG_PRESS_DELAY_MS)
            return true
        }
        if (mediaPlayKeyCode != keyCode) return true
        val wasLongPress = mediaPlayLongPressTriggered
        stopMediaPlayLongPress()
        if (wasLongPress) {
            centerClickGate.reset()
            return true
        }
        if (xiaozhiEnabled) {
            when (centerClickGate.onUp(System.currentTimeMillis(), true, false)) {
                DoubleClickGate.UpResult.DEFER -> {
                    val runnable = Runnable {
                        centerSingleClickRunnable = null
                        if (centerClickGate.consumeSingle()) keyHandleAction(keyCode)
                    }
                    centerSingleClickRunnable = runnable
                    multiClickHandler.postDelayed(runnable, XIAOZHI_DOUBLE_CLICK_WINDOW_MS)
                    return true
                }
                else -> return true
            }
        }
        keyHandleAction(keyCode)
        return true
    }

    /**
     * 蓝牙音响/耳机发来的独立 PLAY / PAUSE（不是 PLAY_PAUSE）：
     * 双击唤醒小智。这类设备一次按键只发一个码，两击间隔也比实体键大，
     * 所以用单独的 [BLUETOOTH_DOUBLE_CLICK_WINDOW_MS] 窗口配对。
     * 小智没启用时原样走 [keyHandle]，行为和以前完全一致。
     */
    fun keyHandleBluetoothToggle(keyCode: Int, isDown: Boolean): Boolean {
        if (!MeSettings.xiaozhiEnabled) {
            // 小智没开：保持原来的处理，PLAY 走长按/单击，PAUSE 按下即响应
            return if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) {
                handleMediaPlayKey(keyCode, isDown)
            } else {
                if (isDown) keyHandleAction(keyCode) else false
            }
        }
        if (isDown) {
            // 部分设备会重复发送 ACTION_DOWN，保持同一次按键状态即可
            if (bluetoothToggleKeyCode == keyCode) return true
            if (bluetoothClickGate.onDown(
                    System.currentTimeMillis(),
                    true
                ) == DoubleClickGate.DownResult.DOUBLE
            ) {
                // 第一击排队的单击要作废
                bluetoothSingleClickRunnable?.let { multiClickHandler.removeCallbacks(it) }
                bluetoothSingleClickRunnable = null
                bluetoothToggleKeyCode = keyCode
                print2LogView("双击 唤醒小智")
                XiaozhiAssistant.start(chime = true)
                return true
            }
            bluetoothToggleKeyCode = keyCode
            return true
        }
        if (bluetoothToggleKeyCode != keyCode) return true
        bluetoothToggleKeyCode = 0
        if (bluetoothClickGate.onUp(
                System.currentTimeMillis(),
                true,
                false
            ) == DoubleClickGate.UpResult.DEFER
        ) {
            val runnable = Runnable {
                bluetoothSingleClickRunnable = null
                if (bluetoothClickGate.consumeSingle()) keyHandleAction(keyCode)
            }
            bluetoothSingleClickRunnable = runnable
            multiClickHandler.postDelayed(runnable, BLUETOOTH_DOUBLE_CLICK_WINDOW_MS)
        }
        return true
    }

    private fun stopMediaPlayLongPress() {
        mediaPlayLongPressRunnable?.let { multiClickHandler.removeCallbacks(it) }
        mediaPlayLongPressRunnable = null
        centerSingleClickRunnable?.let { multiClickHandler.removeCallbacks(it) }
        centerSingleClickRunnable = null
        mediaPlayKeyCode = 0
        mediaPlayLongPressTriggered = false
    }

    private fun stopMediaTrackLongPress() {
        mediaTrackLongPressRunnable?.let { multiClickHandler.removeCallbacks(it) }
        mediaTrackSeekRunnable?.let { multiClickHandler.removeCallbacks(it) }
        mediaTrackLongPressRunnable = null
        mediaTrackSeekRunnable = null
        mediaTrackKeyCode = 0
        mediaTrackLongPressTriggered = false
    }

    /**
     * 执行按键绑定里的动作
     * 多击键不是立即动作，走 [keyHandle] 里的多击流程，不会进这里
     */
    private fun performBoundAction(actionId: String): Boolean {
        when (actionId) {
            KeyBindings.ACTION_AI_WAKE -> {
                print2LogView("按键绑定 唤醒小智")
                XiaozhiAssistant.smartToggle(chime = true)
            }
            KeyBindings.ACTION_STOP -> {
                ClockActivity.me?.showMsg("停止")
                print2LogView("按键绑定 停止")
                requestTrackChange("stop")
            }
            KeyBindings.ACTION_PLAY_PAUSE ->
                return keyHandleAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            KeyBindings.ACTION_VOLUME_UP -> adjustVolume(2147483647)
            KeyBindings.ACTION_VOLUME_DOWN -> adjustVolume(2147483646)
            KeyBindings.ACTION_PREVIOUS ->
                return keyHandleAction(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            KeyBindings.ACTION_NEXT ->
                return keyHandleAction(2147483645)
            else -> return false
        }
        return true
    }

    /**
     * 非多击/音量键的立即响应逻辑
     * 直接触发，跳过长按检测
     */
    fun keyHandleAction(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_DPAD_CENTER -> {
                if (!isStop) {
                    print2LogView("媒体按键 播放暂停")
                    if (playWhenReady) {
                        ClockActivity.me?.showMsg("暂停")
                        requestPausePlayback()
                    } else {
                        ClockActivity.me?.showMsg("播放")
                        requestResumePlayback()
                    }
                    return true
                } else {
                    print2LogView("媒体按键 一键")
                    ClockActivity.me?.showMsg("一键")
                    toGo("1key")
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                print2LogView("媒体按键 播放")
                if (!isStop) {
                    ClockActivity.me?.showMsg("播放")
                    requestResumePlayback()
                } else {
                    ClockActivity.me?.showMsg("一键")
                    toGo("1key")
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                print2LogView("媒体按键 暂停")
                ClockActivity.me?.showMsg("暂停")
                if (!isStop) {
                    requestPausePlayback()
                }
                return true
            }
            2147483645, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isPlaybackPlaying() || keyCode == 2147483645) {
                    ClockActivity.me?.showMsg("下一首")
                    print2LogView("媒体按键 下一首")
                    requestTrackChange("next")
                } else {
                    ClockActivity.me?.showMsg("触发停止")
                    print2LogView("媒体按键 下一首 触发停止")
                    requestTrackChange("stop")
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_DPAD_LEFT -> {
                ClockActivity.me?.showMsg("上一首")
                print2LogView("媒体按键 上一首")
                requestTrackChange("prev")
                return true
            }
            // 自定义音量键（按钮栏用，立即响应，无长按）
            2147483647, 2147483646, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                adjustVolume(keyCode)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                ClockActivity.me?.showMsg("停止")
                print2LogView("媒体按键 停止")
                requestTrackChange("stop")
                return true
            }
            KeyEvent.KEYCODE_FOCUS -> {
                print2LogView("媒体按键 鼻子")
                requestTrackChange("stop")
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (ysLedStatus()) {
                    print2LogView("菜单 一说宝宝摸头")
                } else if (isBonjour) {
                    // 触摸太灵了，不用
                } else {
                    print2LogView("菜单 停止")
                    requestTrackChange("stop")
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                print2LogView("媒体按键 快进")
                getPlaybackPosition()?.let { seekPlaybackTo(it + 5000) }
                return true
            }
        }
        print2LogView("未知按键 $keyCode")
        return false
    }

    /**
     * 多击窗口到期处理
     */
    private fun processMultiClick(keyCode: Int, count: Int) {
        when (count) {
            1 -> {
                // 无屏设备的电源键基本只能按一下：开小智就是唤醒，没开就一键
                // 有的板子这个键上报的是 Home，无屏模式下一起处理
                val noScreenPower = MeSettings.noScreenEnabled &&
                        (keyCode == KeyEvent.KEYCODE_POWER || keyCode == KeyEvent.KEYCODE_HOME)
                val powerKeyName = if (keyCode == KeyEvent.KEYCODE_HOME) "Home键" else "电源键"
                when {
                    noScreenPower && MeSettings.xiaozhiEnabled -> {
                        // 和停止键/双击一样走智能启停：唤醒 / 结束 / 打断按会话状态决定
                        print2LogView(
                            if (MeSettings.isXiaozhiSmartToggle(this)) "$powerKeyName 触发智能启停"
                            else "$powerKeyName 唤醒小智"
                        )
                        if (!XiaozhiAssistant.smartToggle(chime = true)) {
                            print2LogView("$powerKeyName 小智不可用 一键")
                            ClockActivity.me?.showMsg("一键")
                            toGo("1key")
                        }
                    }
                    noScreenPower -> {
                        print2LogView("$powerKeyName 一键")
                        ClockActivity.me?.showMsg("一键")
                        toGo("1key")
                    }
                    !isStop -> {
                        if (playWhenReady) {
                            ClockActivity.me?.showMsg("暂停")
                            print2LogView("单击 暂停")
                            requestPausePlayback()
                        } else {
                            ClockActivity.me?.showMsg("播放")
                            print2LogView("单击 播放")
                            requestResumePlayback()
                        }
                    }
                    else -> {
                        print2LogView("单击 一键")
                        ClockActivity.me?.showMsg("一键")
                        toGo("1key")
                    }
                }
            }
            2 -> {
                ClockActivity.me?.showMsg("下一首")
                print2LogView("双击 下一首")
                requestTrackChange("next")
            }
            3 -> {
                ClockActivity.me?.showMsg("上一首")
                print2LogView("三击 上一首")
                requestTrackChange("prev")
            }
            4 -> {
                // 只有播放键/确认键能用的设备靠这个唤醒；未启用小智时保持原来的无动作
                if (MeSettings.xiaozhiEnabled) {
                    print2LogView("四击 唤醒小智")
                    XiaozhiAssistant.start(chime = true)
                }
            }
        }
        resetMultiClickState()
    }

    private fun resetMultiClickState() {
        multiClickKeyCode = 0
        longPressRunnable?.let { multiClickHandler.removeCallbacks(it) }
        clickWindowRunnable?.let { multiClickHandler.removeCallbacks(it) }
        multiClickState = 0
        multiClickCount = 0
        longPressTriggered = false
        longPressRunnable = null
        clickWindowRunnable = null
    }

    private fun adjustVolume(keyCode: Int) {
        if (keyCode in setOf(2147483647, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_VOLUME_UP)) {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
        } else {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        }
        val per = (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 100).toInt()
        ClockActivity.me?.showMsg("音量${per}%")
        print2LogView("按键 音量${if (keyCode in setOf(2147483647, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_VOLUME_UP)) "加" else "减"} ${per}%")
    }

    /**
     * 开热点
     */
    fun startAp() {
        try {
            // 用反射开热点
            val wifiManager: WifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            var wifiCfg: WifiConfiguration? = null
            try {
                // 获取系统热点设置  新系统大概率是不行的
                val method: Method = WifiManager::class.java.getMethod("getWifiApConfiguration")
                wifiCfg = method.invoke(wifiManager) as? WifiConfiguration
            } catch (e: Exception) {
                print2LogView("获取系统设置出错，使用Sparkle密码password")
                wifiCfg = WifiConfiguration().apply {
                    SSID = "Sparkle"
                    preSharedKey = "password"
                    hiddenSSID = false
                }
                e.printStackTrace()
            }
            val method: Method = wifiManager.javaClass.getMethod(
                "setWifiApEnabled",
                WifiConfiguration::class.java,
                Boolean::class.javaPrimitiveType
            )
            if (method.invoke(wifiManager, wifiCfg, true) as Boolean) {
                print2LogView("热点已开启")
                ClockActivity.me?.showMsg("热点已开启")
                return
            } else {
                print2LogView("热点开启失败")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            print2LogView("热点开启出错，没有修改系统设置的权限")
        }
        Handler(Looper.getMainLooper()).post {
            print2LogView("如果没有自动点击，请确保无障碍服务已开启")
            Toast.makeText(this, "如果没有自动点击，请确保无障碍服务已开启", Toast.LENGTH_LONG).show()
            MeAccessibilityService.beginApTask()
            openTetherSettings()
        }
    }

    /**
     * 打开系统热点设置页。
     * 各 ROM 的 settings 类名不一致，先走隐式 action（最通用），再逐级退回。
     * 必须在主线程调用。
     */
    private fun openTetherSettings() {
        val candidates = listOf(
            // AOSP 里 Settings$TetherSettingsActivity 注册的 action，绝大多数 ROM 都认
            Intent("android.settings.TETHER_SETTINGS"),
            Intent().setComponent(
                ComponentName("com.android.settings", "com.android.settings.Settings\$TetherSettingsActivity")
            ),
            // 退到无线设置首页，由无障碍点进「热点和网络共享」
            Intent("android.settings.WIRELESS_SETTINGS"),
            Intent().setComponent(
                ComponentName("com.android.settings", "com.android.settings.Settings\$NetworkDashboardActivity")
            )
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                print2LogView("打开热点设置：${intent.action ?: intent.component?.className}")
                return
            } catch (e: Exception) {
                print2LogView("打开热点设置失败：${e.message}")
            }
        }
        print2LogView("找不到系统热点设置页")
    }



    /**
     * 调用Go Api
     */
    fun toGo(action : String) {
        // 改用shell通信
        writer?.println(action)
        writer?.flush()
//        Thread(Runnable {
//            try {
//                val conn = URL("http://127.0.0.1:8080/" + action).openConnection() as HttpURLConnection
//                conn.requestMethod = "GET"
//                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
//                    print2LogView("Failed : HTTP error code : " + conn.responseCode)
//                }
//                val br = BufferedReader(InputStreamReader(conn.inputStream))
//                var output: String?
//                while (br.readLine().also { output = it } != null) {
////                    checkAction(output)
//                }
//                conn.disconnect()
//            } catch (e: Exception) {
//                e.printStackTrace()
//                print2LogView(e.toString())
//            }
//        }).start()
    }

    /**
     * 界面恢复到前台时补一次 wake。Go 侧会去重，收到 wake 后重新下发 NEXTWAKE，
     * 用来兜住「NEXTWAKE 闹钟被系统/ROM 清掉，之后永远不会再唤醒」的情况。
     * 60s 内只补一次，避免来回切界面反复触发 Go 的唤醒流程。
     */
    @Synchronized
    fun requestNextWakeRefresh() {
        if (writer == null) return
        val now = System.currentTimeMillis()
        if (now - lastNextWakeRefreshAt < NEXT_WAKE_REFRESH_INTERVAL_MS) {
            return
        }
        lastNextWakeRefreshAt = now
        acquireNextWakeLock(applicationContext)
        toGo("wake")
//        print2LogView("界面恢复，补一次唤醒检查")
    }

    @Synchronized
    fun requestWeatherIfNeeded(): Boolean {
        val now = System.currentTimeMillis()
        if (writer == null || (now >= lastWeatherRequestAt &&
                    now - lastWeatherRequestAt < WEATHER_UPDATE_INTERVAL_MS)
        ) {
            return false
        }
        lastWeatherRequestAt = now
        toGo("weather")
        return true
    }

    @Synchronized
    fun requestTodoIfNeeded(): Boolean {
        val url = MeSettings.getTodoUrl(this)
        if (url.isEmpty()) {
            if (todoText.isNotEmpty()) publishTodoText("")
            lastTodoRequestAt = 0L
            return false
        }
        val now = System.currentTimeMillis()
        if (todoRequestInFlight || now - lastTodoRequestAt < WEATHER_UPDATE_INTERVAL_MS ||
            !isDeskScreenInteractive()
        ) {
            return false
        }
        lastTodoRequestAt = now
        todoRequestInFlight = true
        Thread {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(url).openConnection() as HttpURLConnection
                UnsafeHttps.configure(connection)
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                connection.requestMethod = "GET"
                val responseCode = connection.responseCode
                val stream = if (responseCode in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val result = if (responseCode in 200..299) {
                    formatTodoResponse(body)
                } else {
                    if (body.isBlank()) "HTTP $responseCode" else body
                }
                if (MeSettings.getTodoUrl(this) == url) {
                    publishTodoText(result)
                }
            } catch (e: Exception) {
                if (MeSettings.getTodoUrl(this) == url) {
                    publishTodoText(e.message ?: e.toString())
                }
            } finally {
                connection?.disconnect()
                todoRequestInFlight = false
            }
        }.start()
        return true
    }

    fun refreshTodoNow() {
        synchronized(this) {
            lastTodoRequestAt = 0L
        }
        requestTodoIfNeeded()
    }

    private fun formatTodoResponse(body: String): String {
        return try {
            val array = JSONArray(body)
            buildString {
                for (index in 0 until array.length()) {
                    if (index > 0) append('\n')
                    append(index + 1).append(". ").append(array.opt(index)?.toString().orEmpty())
                }
            }
        } catch (_: Exception) {
            body
        }
    }

    private fun publishTodoText(value: String) {
        todoText = value
        mainHandler.post {
            if (isDeskScreenInteractive()) {
                DeskActivity.me?.updateTodoText(value)
            }
        }
    }

    private fun isDeskScreenInteractive(): Boolean {
        val desk = DeskActivity.me ?: return false
        if (!desk.isActivityStarted) return false
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            powerManager.isInteractive
        } else {
            powerManager.isScreenOn
        }
    }

    /**
     * 重启自己
     */
    fun restartApp() {
        val intent = Intent(this, MainActivity::class.java)
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK
                    or Intent.FLAG_ACTIVITY_CLEAR_TASK
//                    or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        )
        var pendingIntent: PendingIntent;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        } else {
            pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE);
        }
        val manager = getSystemService(ALARM_SERVICE) as AlarmManager
        manager[AlarmManager.RTC, System.currentTimeMillis() + 2000] = pendingIntent
//        System.exit(0)
        onDestroy()
        Thread.sleep(1000)
        stopSelf()
    }
}
