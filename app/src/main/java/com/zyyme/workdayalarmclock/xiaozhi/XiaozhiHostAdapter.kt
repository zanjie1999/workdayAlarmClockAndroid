package com.zyyme.workdayalarmclock.xiaozhi

/**
 * 小智模块与宿主之间唯一的接口。
 * 由 MeService 实现；xiaozhi 包里其余类不得直接碰 MeService / MeSettings。
 */
interface XiaozhiHost {

    /** 写进现有日志页 */
    fun log(message: String)

    /** 短暂提示（消息条），类似宿主里的 showMsg */
    fun showStatus(message: String)

    fun appVersion(): String

    /** 录音期间压低音乐音量（类似 AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK） */
    fun setVoiceDuck(on: Boolean)

    /** 会话开始暂停音乐；返回 true 表示这次确实暂停了（结束时需要恢复） */
    fun pauseMediaForVoice(): Boolean

    /** 会话结束恢复被 [pauseMediaForVoice] 暂停的音乐 */
    fun resumeMediaAfterVoice()

    /**
     * 执行一条音乐命令（已由 [XiaozhiPlayerCommands] 校验过），返回一句给模型看的结果。
     * 宿主内部走 Go 的命令管道。
     */
    fun runPlayerCommand(command: String): String

    fun isMediaPlaying(): Boolean

    /** 设备状态，一行紧凑 JSON，直接当 MCP 工具结果返回 */
    fun deviceStatusJson(): String

    /**
     * 本机可启动的应用，一行一个 `应用名|包名`，直接当 MCP 工具结果返回。
     * 宿主内部缓存，不要每次都扫包。
     */
    fun listApps(): String

    /**
     * 按包名打开应用（上游已校验过包名字符集），返回一句给模型看的结果。
     * 找不到可启动的界面要返回原因，不要静默失败。
     */
    fun openApp(packageName: String): String

    /**
     * 回到时钟界面（按「使用大屏时钟」开关选 ClockActivity / DeskActivity），
     * 返回一句给模型看的结果。
     */
    fun openClock(): String

    /**
     * 开始一个倒计时提醒，[minutes] 分钟后响铃，[text] 是到点时显示在屏幕上的提醒文字
     * （空串则显示「时间到」）。会替换掉当前正在跑的倒计时。返回一句给模型看的结果。
     */
    fun startCountdown(minutes: Float, text: String): String

    /**
     * 当前屏幕上能点的东西，一行一条 `序号|主文本|类型|副文本|中心点|动作`。
     * 辅助功能没开时返回一句原因。
     */
    fun screenDump(): String

    /** 点屏幕上第 [index] 条（序号来自最近一次 [screenDump]） */
    fun screenTap(index: Int): String

    /** 往清单里第 [index] 个输入框填 [text]，覆盖原有内容；密码框只报字符数不外传内容 */
    fun screenInput(index: Int, text: String): String

    /** 滚第 [index] 条所在的可滚区域，[forward] 为 true 看下面的内容 */
    fun screenScroll(index: Int, forward: Boolean): String

    /** 把清单里第 [index] 条滑块调到 [percent]%（0~100） */
    fun screenSlide(index: Int, percent: Int): String

    /** 全局按键：back / home / recents */
    fun screenKey(name: String): String

    /**
     * 拍一张照片，按网关下发的视觉地址上传，返回画面描述。
     * 没权限、相机不可用、上传失败都返回 null。
     *
     * @param cameraIndex 摄像头编号，和 `Camera.open` 的一致（0 后置、1 前置是常见情况）
     */
    fun capturePhoto(question: String, cameraIndex: Int, visionUrl: String, visionToken: String): String?

    /** 抢占麦克风（摄像头 /aac 推流等） */
    fun claimMicrophone()

    fun releaseMicrophone()

    /** Android 10+ 后台录音需要有 microphone 前台服务类型 */
    fun ensureForegroundMicType()
}
