package com.zyyme.workdayalarmclock.xiaozhi

import org.json.JSONArray
import org.json.JSONObject

/**
 * 设备侧 MCP 服务端：给 AI 暴露六个工具
 * - `self.player.command` 播放器/闹钟命令（白名单校验后写 Go 命令管道）
 * - `self.get_device_status` 设备状态，只读
 * - `self.camera.take_photo` 拍照，只在「允许拍照」开关打开时才出现在 tools/list 里
 * - `self.app.list` / `self.app.launch` 列应用、按包名打开应用
 * - `self.app.clock` 回到时钟（用户说「回到桌面」时也用它）
 * - `self.countdown.remind` 倒计时提醒（「X分钟后提醒我签到」），到点显示提醒文字并响铃
 *
 * 交互全部跑在小智的 WebSocket 上，报文是 `{"type":"mcp","payload":{jsonrpc,id,method|result}}`。
 * 这里只做 JSON 拼装和命令校验，不碰网络与线程（便于 JVM 单测）。
 *
 * **两版都支持**：网关先发 `server/discover`，响应里列出两个版本，它挑新版；
 * 老网关不发发现、直接 `initialize`，那就还是旧版流程。回包形状按**每条请求**里的
 * `params._meta` 判断（新版每条请求都带版本标记），不依赖连接级状态，重连也不会串。
 *
 * 拍照走官方那套：声明 `me.xiaozhi/vision` 扩展 → 网关下发 vision 地址（含 token）
 * → 设备把 JPEG 以 multipart POST 上去 → 拿回文字。**不直接把图片塞进工具结果**，
 * 网关不认 image content（会回 "Image not supported"）。
 */
object XiaozhiMcp {

    /** 工具名，`module.action` 风格，和官方固件保持一致 */
    const val TOOL_NAME = "self.player.command"
    const val TOOL_STATUS = "self.get_device_status"
    const val TOOL_PHOTO = "self.camera.take_photo"
    const val TOOL_APP_LIST = "self.app.list"
    const val TOOL_APP_LAUNCH = "self.app.launch"
    const val TOOL_CLOCK = "self.app.clock"
    const val TOOL_COUNTDOWN = "self.countdown.remind"
    const val TOOL_SCREEN_DUMP = "self.screen.dump"
    const val TOOL_SCREEN_TAP = "self.screen.tap"
    const val TOOL_SCREEN_INPUT = "self.screen.input"
    const val TOOL_SCREEN_SCROLL = "self.screen.scroll"
    const val TOOL_SCREEN_SLIDE = "self.screen.slide"
    const val TOOL_SCREEN_KEY = "self.screen.key"

    private const val SERVER_NAME = "workday-alarm-clock"

    /** 包名长度上限，字符集校验在 [isPackageName] 里 */
    private const val MAX_PACKAGE_LENGTH = 128

    /** 工具目录缓存时长，网关按这个 TTL 失效重取 */
    private const val CACHE_TTL_MS = 60000

    /** 网关下发的视觉服务地址，空串表示还没下发 */
    @Volatile
    private var visionEndpoint = ""

    @Volatile
    private var visionAccessToken = ""

    /** 当前视觉地址，给宿主打日志/排查用 */
    fun visionUrl(): String = visionEndpoint

    /** 给模型看的工具说明：命令清单 */
    private const val TOOL_DESCRIPTION = """控制本机的音乐播放器和闹钟，优先使用，只能原样发送下面这些命令：
播放默认歌单：1key
播放歌曲：playmusic {歌曲id}
收到明确的歌曲id时直接执行 playmusic {歌曲id}，不要先查询或搜索歌曲信息，接口不互通
搜索播放：search {关键词}（用户只说歌名或歌手、没有给歌曲id时用它，搜索后会自动播放）
播放歌单：playlist {歌单id}
播放链接：play {音频url}
暂停播放：pause
继续播放：resume
下一首：next
上一首：prev
停止播放：stop
定时停止播放：stop {分钟}
音量加：volp
音量减：volm
设置音量：vol {1-100}
查询闹钟：alarmlist（返回一行json，格式 {"alarms":[{"time":"0730","types":["1","6"]}]}）
添加闹钟：alarmadd {HHmm} {类型,类型}
删除闹钟：alarmdel {HHmm} {类型,类型}（只删掉对得上的类型）
查询正在播放：nowplay（返回一行json，格式 {"nowPlaying":"歌名"}，没在播时为空）
收藏当前歌曲：like（把正在播的这首加进账号里"我喜欢"的歌单）
网络唤醒：wol {MAC地址}（发送魔术包唤醒局域网内的电脑让他开机，MAC地址格式 00:11:22:33:44:55）
闹钟时间用24小时制4位数字，例如0730
闹钟类型用半角逗号分隔：1法定工作日 2法定休息日 3仅一次 4每天 5周日 6周一 7周二 8周三 9周四 10周五 11周六，4位数字表示某月某日如0101
删除前先用alarmlist查一下，类型要和已有闹钟对得上才删"""

    /** 设备状态工具说明 */
    private const val STATUS_DESCRIPTION = """查询本机的实时状态，用户问电量、有没有在充电、音量多大、IP地址是多少、屏幕亮没亮、亮度几档、还剩多少存储和内存、CPU忙不忙/几核/最高主频、现在几点几分几号星期几时都用它。
不需要参数，返回一行json，例如 {"battery":87,"charging":true,"volume":40,"screen":"on","brightness":3,"ip":"192.168.1.23","storageFreeMB":1024,"memFreeMB":210,"cpuCores":8,"cpuLoadPercent":37,"cpuMaxFreqMHz":2840,"time":"2026-11-17 03:04 周二","playing":false,"version":"1.4.2"}
cpuLoadPercent 是最近一秒的CPU占用百分比（0~100），cpuCores 是核心数，cpuMaxFreqMHz 是最高主频（MHz），version是当前App版本号
电量、音量、CPU 相关读不到时对应字段是 -1"""

    /** 拍照工具说明 */
    private const val PHOTO_DESCRIPTION = """用本机摄像头拍一张当前画面。用户问「你看到什么」「我手上拿的是什么」「前面有人吗」这类需要看画面的问题时用它。
把想问的问题放在 question 里，拍完会返回对画面的文字描述。
camera 是摄像头编号，默认 0；0 通常是后置，1 通常是前置，用户说「看看我」「看你自己」时用 1"""

    /** 应用列表工具说明 */
    private const val APP_LIST_DESCRIPTION = """列出本机所有有图标、能从桌面打开的应用。不需要参数，返回一行一个，格式 应用名|包名，例如：
微信|com.tencent.mm
用户说的应用名不完整（「抖音」「那个听歌的软件」）或者你不确定包名时，先用它查，再从结果里挑最像的那一个传给 self.app.launch，不要凭印象猜包名。"""

    /** 打开应用工具说明 */
    private const val APP_LAUNCH_DESCRIPTION = """按包名打开一个应用。package 必须是真实包名，一般先从 self.app.list 查出来再传。
例：package=com.tencent.mm
打不开会返回原因，不要反复重试同一个包名。"""

    /** 回到时钟工具说明 */
    private const val CLOCK_DESCRIPTION = """回到时钟界面。用户说「回到时钟」「回到桌面」「回主界面」「退出这个应用」时用它。
按设置里的「使用大屏时钟」开关打开对应的时钟界面，不需要参数。"""

    /** 倒计时提醒工具说明 */
    private const val COUNTDOWN_DESCRIPTION = """开始或取消倒计时提醒。用户说「X分钟后提醒我…」「倒计时X分钟」时用它；用户要取消当前倒计时时把 minutes 填 0。
minutes 是倒计时时长，单位为分钟，非负数，支持小数：半分钟填0.5，3分钟填3，一个半小时填90，0 表示取消当前倒计时并关闭倒计时弹窗。
text 是到点后显示在时钟屏幕上的提醒文字，填用户要提醒的事，尽量简短（比如「签到」「该吃药了」）。会替换掉之前设置的倒计时；固定时刻的闹钟不要用它，用 self.player.command 的 alarmadd。"""

    /** 读屏幕工具说明 */
    private const val SCREEN_DUMP_DESCRIPTION = """读出当前屏幕上能操作的东西，一行一条，格式 序号|主文本|类型|副文本|中心点|动作，例如：
12|播放暂停|button||861,2122|click
5||switch:off|蓝牙|1240,610|click
1||list||540,1094|scroll+
类型：input 输入框、switch:on/off 开关、slider:百分比 滑块（音量条/亮度条/播放进度条这类）、button 按钮、list 能滚动的区域、row 整行、icon 没有文字的图形按钮
动作：click 能点、long 能长按、scroll+ 往后翻、scroll- 往前翻、text 能填字（用 self.screen.input）、slide 能调进度（用 self.screen.slide）
密码框的内容只会显示成「有n个字符」。
序号只对这一次结果有效，界面一变就要重新读。用户问「屏幕上有什么能点的」「帮我点那个」时先用它。
返回和主页这类系统动作不用找按钮，直接用 self.screen.key。"""

    /** 点击工具说明 */
    private const val SCREEN_TAP_DESCRIPTION = """点屏幕上清单里的第几条。id 必须是最近一次 self.screen.dump 返回的序号，界面变了序号就全变了。
拿不准序号时先 dump 一次再点，不要凭上一轮的序号硬点。
例：id=12"""

    /** 填字工具说明 */
    private const val SCREEN_INPUT_DESCRIPTION = """往清单里某一条输入框填文字。id 必须是最近一次 self.screen.dump 里类型是 input 的那条序号。
text 是完整要填的内容，会覆盖输入框原有内容；传空字符串清空输入框。
密码框也能填，读屏只会显示「有n个字符」，不要试图读取密码内容。
填完要搜索/提交时用 self.screen.key 的 enter。
填完界面可能会变，要继续操作先重新 dump。"""

    /** 滚动工具说明 */
    private const val SCREEN_SCROLL_DESCRIPTION = """把清单里某一条所在的可滚区域翻一页。id 一般填类型是 list 的那一条的序号。
direction 只填 up 或 down（down 是往后翻，看下面的内容）。
翻完界面会变，序号要重新 dump。"""

    /** 滑块工具说明 */
    private const val SCREEN_SLIDE_DESCRIPTION = """把清单里某一条滑块调到指定位置。id 必须是最近一次 self.screen.dump 里类型是 slider 的那条序号。
value 是 0 到 100 的整数百分比，例如 40 表示 40%。
例：id=3, value=40
调完界面可能变，要继续操作先重新 dump。"""

    /** 全局按键工具说明 */
    private const val SCREEN_KEY_DESCRIPTION = """按系统按键，不需要序号：
back 返回、home 回桌面、recents 打开多任务、enter 发送回车/搜索
用户说「返回」「回到桌面」「看后台」时用它，不要去屏幕上找返回按钮。
填完输入框要提交/搜索时用 enter。"""

    /**
     * 处理一条 MCP 请求，返回要发回去的 JSON；返回 null 表示不用回（通知类消息）。
     *
     * @param allowPhoto 「允许拍照」开关，关着时工具列表里不出现拍照工具，也不声明视觉扩展
     * @param runCommand 执行一条已通过白名单校验的播放器命令，返回一句给模型看的结果
     * @param deviceStatus 读设备状态，返回一行 json
     * @param capturePhoto (问题, 摄像头编号, 视觉地址, token) → 画面描述；失败返回 null
     * @param listApps 列出可启动的应用，返回 `应用名|包名` 一行一个
     * @param openApp 按包名打开应用，返回一句给模型看的结果
     * @param openClock 回到时钟界面，返回一句给模型看的结果
     * @param startCountdown (分钟, 提醒文字) → 开始倒计时提醒，返回一句给模型看的结果
     * @param allowScreen 辅助功能是否在跑；没跑时屏幕类工具不出现，也不该被调用
     * @param screenDump 当前屏幕清单，一行一条
     * @param screenTap 点清单里的第几条
     * @param screenInput 往清单里的输入框填字
     * @param screenScroll 滚第几条所在的可滚区域
     * @param screenSlide 把第几条滑块调到指定百分比
     * @param screenKey back / home / recents
     */
    fun handle(
        request: XiaozhiProtocol.ServerEvent.Mcp,
        serverVersion: String,
        allowPhoto: Boolean,
        runCommand: (String) -> String,
        deviceStatus: () -> String,
        capturePhoto: (String, Int, String, String) -> String?,
        listApps: () -> String,
        openApp: (String) -> String,
        openClock: () -> String,
        startCountdown: (Float, String) -> String,
        allowScreen: Boolean,
        screenDump: () -> String,
        screenTap: (Int) -> String,
        screenInput: (Int, String) -> String,
        screenScroll: (Int, Boolean) -> String,
        screenSlide: (Int, Int) -> String,
        screenKey: (String) -> String
    ): String? {
        val id = request.id
        val sessionId = request.sessionId
        val params = request.params
        val modern = XiaozhiProtocol.isModernMcp(params)

        return when (request.method) {
            // 新版第一步：探测支持的版本与能力，不再走 initialize
            "server/discover" -> reply(
                id, sessionId, discoverResult(allowPhoto), true, serverVersion
            )

            // 旧版第一步；新版不会发这个
            "initialize" -> {
                applyVisionConfig(params?.optJSONObject("capabilities")?.optJSONObject("vision"))
                reply(id, sessionId, initializeResult(serverVersion), false, serverVersion)
            }

            "tools/list" -> reply(
                id, sessionId, toolsResult(params, allowPhoto, allowScreen, modern), modern, serverVersion
            )

            "tools/call" -> {
                // 新版每次调用都带 vision 配置
                applyVisionConfig(visionFromMeta(params))
                reply(
                    id, sessionId,
                    callResult(
                        params, modern, runCommand, deviceStatus, capturePhoto,
                        listApps, openApp, openClock, startCountdown,
                        screenDump, screenTap, screenInput, screenScroll, screenSlide, screenKey
                    ),
                    modern, serverVersion
                )
            }

            "ping" -> reply(id, sessionId, JSONObject(), modern, serverVersion)

            else -> {
                // notifications/* 没有 id，不能回包
                if (request.method.startsWith("notifications/")) {
                    null
                } else {
                    XiaozhiProtocol.mcpErrorJson(
                        id, -32601, "Method not found: ${request.method}", sessionId
                    )
                }
            }
        }
    }

    /** 从新版 `params._meta…clientCapabilities.extensions["me.xiaozhi/vision"]` 取视觉配置 */
    private fun visionFromMeta(params: JSONObject?): JSONObject? {
        val capabilities = params?.optJSONObject("_meta")
            ?.optJSONObject(XiaozhiProtocol.META_CLIENT_CAPABILITIES) ?: return null
        return capabilities.optJSONObject("extensions")
            ?.optJSONObject(XiaozhiProtocol.META_VISION_EXTENSION)
    }

    private fun applyVisionConfig(json: JSONObject?) {
        val url = json?.optString("url").orEmpty()
        if (url.isEmpty()) return
        visionEndpoint = url
        visionAccessToken = json?.optString("token").orEmpty()
    }

    /**
     * 回包。新版结果要带 `resultType: "complete"` 和 `_meta.serverInfo`，旧版什么都不加。
     */
    private fun reply(
        id: Any?,
        sessionId: String,
        result: JSONObject,
        modern: Boolean,
        serverVersion: String
    ): String {
        val body = if (modern) {
            result
                .put("resultType", "complete")
                .put(
                    "_meta",
                    JSONObject().put(
                        XiaozhiProtocol.META_SERVER_INFO,
                        JSONObject().put("name", SERVER_NAME).put("version", serverVersion)
                    )
                )
        } else {
            result
        }
        return XiaozhiProtocol.mcpResultJson(id, body, sessionId)
    }

    /**
     * `server/discover` 的响应：列出两个版本让网关挑，能力只声明 tools。
     * 有拍照工具时额外声明 `me.xiaozhi/vision`，网关才会下发视觉地址。
     */
    private fun discoverResult(allowPhoto: Boolean): JSONObject {
        val capabilities = JSONObject().put("tools", JSONObject())
        if (allowPhoto) {
            capabilities.put(
                "extensions",
                JSONObject().put(XiaozhiProtocol.META_VISION_EXTENSION, JSONObject())
            )
        }
        return JSONObject()
            .put(
                "supportedVersions",
                JSONArray()
                    .put(XiaozhiProtocol.MCP_VERSION_MODERN)
                    .put(XiaozhiProtocol.MCP_VERSION_LEGACY)
            )
            .put("capabilities", capabilities)
            .put("ttlMs", CACHE_TTL_MS)
            .put("cacheScope", "private")
    }

    private fun initializeResult(serverVersion: String): JSONObject = JSONObject()
        .put("protocolVersion", XiaozhiProtocol.MCP_VERSION_LEGACY)
        .put("capabilities", JSONObject().put("tools", JSONObject()))
        .put("serverInfo", JSONObject()
            .put("name", SERVER_NAME)
            .put("version", serverVersion))

    private fun toolsResult(
        params: JSONObject?,
        allowPhoto: Boolean,
        allowScreen: Boolean,
        modern: Boolean
    ): JSONObject {
        // 带 cursor 说明网关在翻页；我们不分页，第二页直接给空表
        if (modern && !params?.optString("cursor").isNullOrEmpty()) {
            return JSONObject().put("tools", JSONArray())
        }
        val tools = JSONArray().put(playerTool()).put(statusTool())
        if (allowPhoto) tools.put(photoTool())
        tools.put(appListTool()).put(appLaunchTool()).put(clockTool()).put(countdownTool())
        if (allowScreen) {
            tools.put(screenDumpTool()).put(screenTapTool()).put(screenInputTool())
                .put(screenScrollTool()).put(screenSlideTool()).put(screenKeyTool())
        }
        val result = JSONObject().put("tools", tools)
        if (modern) {
            result.put("ttlMs", CACHE_TTL_MS).put("cacheScope", "private")
        }
        return result
    }

    private fun playerTool(): JSONObject {
        val commandProperty = JSONObject()
            .put("type", "string")
            .put("description", "完整命令原文，例如 1key、playmusic 1234、stop 30、vol 40、alarmlist、alarmadd 0730 1,6")
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("command", commandProperty))
            .put("required", JSONArray().put("command"))
        return JSONObject()
            .put("name", TOOL_NAME)
            .put("description", TOOL_DESCRIPTION)
            .put("inputSchema", schema)
    }

    private fun statusTool(): JSONObject = JSONObject()
        .put("name", TOOL_STATUS)
        .put("description", STATUS_DESCRIPTION)
        .put("inputSchema", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()))

    private fun photoTool(): JSONObject {
        val questionProperty = JSONObject()
            .put("type", "string")
            .put("description", "想问的画面问题，例如「你看到了什么」")
        val cameraProperty = JSONObject()
            .put("type", "integer")
            .put("description", "摄像头编号，默认 0（后置），1 一般是前置")
        return JSONObject()
            .put("name", TOOL_PHOTO)
            .put("description", PHOTO_DESCRIPTION)
            .put("inputSchema", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("question", questionProperty)
                    .put("camera", cameraProperty))
                .put("required", JSONArray().put("question")))
    }

    private fun appListTool(): JSONObject = JSONObject()
        .put("name", TOOL_APP_LIST)
        .put("description", APP_LIST_DESCRIPTION)
        .put("inputSchema", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()))

    private fun appLaunchTool(): JSONObject {
        val packageProperty = JSONObject()
            .put("type", "string")
            .put("description", "要打开的应用包名，例如 com.tencent.mm")
        return JSONObject()
            .put("name", TOOL_APP_LAUNCH)
            .put("description", APP_LAUNCH_DESCRIPTION)
            .put("inputSchema", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("package", packageProperty))
                .put("required", JSONArray().put("package")))
    }

    private fun clockTool(): JSONObject = JSONObject()
        .put("name", TOOL_CLOCK)
        .put("description", CLOCK_DESCRIPTION)
        .put("inputSchema", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()))

    private fun countdownTool(): JSONObject {
        val minutesProperty = JSONObject()
            .put("type", "number")
            .put("minimum", 0)
            .put("description", "倒计时时长（分钟，非负数，可带小数）；0 表示取消当前倒计时，例如 0.5、3、30")
        val textProperty = JSONObject()
            .put("type", "string")
            .put("description", "到点后显示的提醒文字，例如「提醒我签到」；不传则显示「时间到」")
        return JSONObject()
            .put("name", TOOL_COUNTDOWN)
            .put("description", COUNTDOWN_DESCRIPTION)
            .put("inputSchema", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("minutes", minutesProperty)
                    .put("text", textProperty))
                .put("required", JSONArray().put("minutes")))
    }

    private fun screenDumpTool(): JSONObject = JSONObject()
        .put("name", TOOL_SCREEN_DUMP)
        .put("description", SCREEN_DUMP_DESCRIPTION)
        .put("inputSchema", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()))

    private fun screenTapTool(): JSONObject {
        val idProperty = JSONObject()
            .put("type", "integer")
            .put("description", "最近一次 self.screen.dump 结果里的序号")
        return JSONObject()
            .put("name", TOOL_SCREEN_TAP)
            .put("description", SCREEN_TAP_DESCRIPTION)
            .put("inputSchema", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("id", idProperty))
                .put("required", JSONArray().put("id")))
    }

    private fun screenInputTool(): JSONObject {
        val idProperty = JSONObject()
            .put("type", "integer")
            .put("description", "最近一次 self.screen.dump 里类型是 input 的那条序号")
        val textProperty = JSONObject()
            .put("type", "string")
            .put("description", "完整要填的内容，覆盖原有内容；空字符串清空输入框")
        return JSONObject()
            .put("name", TOOL_SCREEN_INPUT)
            .put("description", SCREEN_INPUT_DESCRIPTION)
            .put("inputSchema", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("id", idProperty)
                    .put("text", textProperty))
                .put("required", JSONArray().put("id").put("text")))
    }

    private fun screenScrollTool(): JSONObject {
        val idProperty = JSONObject()
            .put("type", "integer")
            .put("description", "清单里的序号，一般填类型是 list 的那一条")
        val directionProperty = JSONObject()
            .put("type", "string")
            .put("description", "down 往后翻看下面的内容，up 往前翻")
        return JSONObject()
            .put("name", TOOL_SCREEN_SCROLL)
            .put("description", SCREEN_SCROLL_DESCRIPTION)
            .put("inputSchema", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("id", idProperty)
                    .put("direction", directionProperty))
                .put("required", JSONArray().put("id")))
    }

    private fun screenSlideTool(): JSONObject {
        val idProperty = JSONObject()
            .put("type", "integer")
            .put("description", "最近一次 self.screen.dump 里类型是 slider 的那条序号")
        val valueProperty = JSONObject()
            .put("type", "integer")
            .put("minimum", 0)
            .put("maximum", 100)
            .put("description", "目标百分比，0 到 100 的整数")
        return JSONObject()
            .put("name", TOOL_SCREEN_SLIDE)
            .put("description", SCREEN_SLIDE_DESCRIPTION)
            .put("inputSchema", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("id", idProperty)
                    .put("value", valueProperty))
                .put("required", JSONArray().put("id").put("value")))
    }

    private fun screenKeyTool(): JSONObject {
        val keyProperty = JSONObject()
            .put("type", "string")
            .put("description", "back 返回、home 回桌面、recents 多任务、enter 回车/搜索")
        return JSONObject()
            .put("name", TOOL_SCREEN_KEY)
            .put("description", SCREEN_KEY_DESCRIPTION)
            .put("inputSchema", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("key", keyProperty))
                .put("required", JSONArray().put("key")))
    }

    private fun callResult(
        params: JSONObject?,
        modern: Boolean,
        runCommand: (String) -> String,
        deviceStatus: () -> String,
        capturePhoto: (String, Int, String, String) -> String?,
        listApps: () -> String,
        openApp: (String) -> String,
        openClock: () -> String,
        startCountdown: (Float, String) -> String,
        screenDump: () -> String,
        screenTap: (Int) -> String,
        screenInput: (Int, String) -> String,
        screenScroll: (Int, Boolean) -> String,
        screenSlide: (Int, Int) -> String,
        screenKey: (String) -> String
    ): JSONObject {
        val name = params?.optString("name").orEmpty()
        return when (name) {
            TOOL_NAME -> {
                val raw = params?.optJSONObject("arguments")?.optString("command").orEmpty()
                val command = XiaozhiPlayerCommands.parse(raw)
                    ?: return errorResult("不支持的播放器命令：$raw")
                textResult(runCommand(command), isError = false)
            }

            TOOL_STATUS -> textResult(deviceStatus(), isError = false)

            TOOL_PHOTO -> {
                val arguments = params?.optJSONObject("arguments")
                val question = arguments?.optString("question").orEmpty()
                val cameraIndex = arguments?.optInt("camera", 0) ?: 0
                val description =
                    capturePhoto(question, cameraIndex, visionEndpoint, visionAccessToken)
                        ?: return errorResult("拍照失败，相机或视觉服务不可用")
                textResult(description, isError = false)
            }

            TOOL_APP_LIST -> textResult(listApps(), isError = false)

            TOOL_APP_LAUNCH -> {
                val packageName = params?.optJSONObject("arguments")
                    ?.optString("package").orEmpty().trim()
                if (!isPackageName(packageName)) {
                    return errorResult("包名不合法：$packageName（先用 self.app.list 查真实包名）")
                }
                textResult(openApp(packageName), isError = false)
            }

            TOOL_CLOCK -> textResult(openClock(), isError = false)

            TOOL_COUNTDOWN -> {
                val arguments = params?.optJSONObject("arguments")
                val rawMinutes = arguments?.opt("minutes")
                if (rawMinutes !is Number) return errorResult("minutes 必须是非负数（分钟，可带小数）")
                val number = rawMinutes.toDouble()
                if (number < 0.0 || number > 100000.0 || !number.isFinite()) {
                    return errorResult("minutes 必须是不小于 0 的数字（分钟，可带小数）；0 表示取消倒计时")
                }
                val text = arguments?.optString("text").orEmpty().trim()
                textResult(startCountdown(number.toFloat(), text), isError = false)
            }

            TOOL_SCREEN_DUMP -> textResult(screenDump(), isError = false)

            TOOL_SCREEN_TAP -> {
                val id = params?.optJSONObject("arguments")?.optInt("id", -1) ?: -1
                if (id <= 0) return errorResult("id 必须是 self.screen.dump 结果里的序号")
                textResult(screenTap(id), isError = false)
            }

            TOOL_SCREEN_INPUT -> {
                val arguments = params?.optJSONObject("arguments")
                val id = arguments?.optInt("id", -1) ?: -1
                if (id <= 0) return errorResult("id 必须是 self.screen.dump 结果里的序号")
                val rawText = arguments?.opt("text")
                if (rawText !is String) return errorResult("text 参数必须是字符串")
                textResult(screenInput(id, rawText), isError = false)
            }

            TOOL_SCREEN_SCROLL -> {
                val arguments = params?.optJSONObject("arguments")
                val id = arguments?.optInt("id", -1) ?: -1
                if (id <= 0) return errorResult("id 必须是 self.screen.dump 结果里的序号")
                // 没填方向按「往下翻」算，读不到内容时模型多半是想继续往下看
                val forward = arguments?.optString("direction").orEmpty().trim().lowercase() != "up"
                textResult(screenScroll(id, forward), isError = false)
            }

            TOOL_SCREEN_SLIDE -> {
                val arguments = params?.optJSONObject("arguments")
                val id = arguments?.optInt("id", -1) ?: -1
                if (id <= 0) return errorResult("id 必须是 self.screen.dump 结果里类型是 slider 的序号")
                val rawValue = arguments?.opt("value")
                if (rawValue !is Number) return errorResult("value 必须是 0 到 100 的整数")
                val number = rawValue.toDouble()
                if (number < 0 || number > 100 || number != number.toInt().toDouble()) {
                    return errorResult("value 必须是 0 到 100 的整数")
                }
                textResult(screenSlide(id, number.toInt()), isError = false)
            }

            TOOL_SCREEN_KEY -> {
                val key = params?.optJSONObject("arguments")?.optString("key").orEmpty().trim()
                textResult(screenKey(key), isError = false)
            }

            else -> errorResult("未知工具：$name")
        }
    }

    /** 包名：字母数字和 `.` `_` `-`，长度有限，挡住换行、空格这类能拼出别的东西的字符 */
    private fun isPackageName(packageName: String): Boolean {
        if (packageName.length !in 3..MAX_PACKAGE_LENGTH) return false
        for (c in packageName) {
            val ok = (c in '0'..'9') || (c in 'a'..'z') || (c in 'A'..'Z') ||
                c == '.' || c == '_' || c == '-'
            if (!ok) return false
        }
        return true
    }

    private fun textResult(text: String, isError: Boolean): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        .put("isError", isError)

    private fun errorResult(message: String): JSONObject = textResult(message, isError = true)
}
