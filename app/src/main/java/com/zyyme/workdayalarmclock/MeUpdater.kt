package com.zyyme.workdayalarmclock

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * 从 GitHub Releases 检查新版本、加速下载 apk 并调起安装
 * 进度全部输出到控制台(logView)
 */
object MeUpdater {
    private const val REPO = "zanjie1999/workdayAlarmClockAndroid"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO/releases/latest"

    /** 语音唤醒插件：单独一个 release，tag 固定为 voicewake */
    const val PLUGIN_PKG = "com.zyyme.workdayalarmclock.voicewake"

    /**
     * 唤醒插件的最低 versionCode。插件每次加功能都把这个数字抬到新的 versionCode，
     * 低于它的插件一律按「没装」处理，逼用户更新——老插件缺新接口、缺模型，
     * 放过它只会在运行时炸出更难查的问题（AbstractMethodError / 模型找不到）。
     */
    const val PLUGIN_MIN_VERSION_CODE = 5
    private const val PLUGIN_RELEASE_TAG = "voicewake"
    private const val PLUGIN_RELEASE_API =
        "https://api.github.com/repos/$REPO/releases/tags/$PLUGIN_RELEASE_TAG"
    private const val PLUGIN_APK_FALLBACK_NAME = "voicewake.apk"
    // 加速下载，拼在完整的 github 地址前面
    private const val ACCELERATE_PREFIX = "https://gh-proxy.com/"
    // 下载用浏览器的UA，部分镜像会按UA分流
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    private const val CONNECT_TIMEOUT_MS = 15000
    private const val READ_TIMEOUT_MS = 30000
    private const val BUFFER_SIZE = 64 * 1024
    private const val PROGRESS_MIN_INTERVAL_MS = 500L

    // 无障碍自动安装的窗口期：发起安装后的这段时间内，无障碍服务才允许点安装器
    private const val AUTO_INSTALL_TIMEOUT_MS = 120_000L

    // root 静默更新相关
    private const val ROOT_CHECK_TIMEOUT_MS = 60_000L
    private const val ROOT_INSTALL_TIMEOUT_MS = 120_000L
    private const val SILENT_INSTALL_TMP_PATH = "/data/local/tmp/workdayalarmclock_update.apk"
    private const val APP_MAIN_ACTIVITY = "com.zyyme.workdayalarmclock/.MainActivity"

    /**
     * [size]/[sha256] 来自 GitHub release asset 的 size/digest 字段，
     * 只有接口里有资产信息时才有，用来校验本地已下载的安装包
     */
    private data class ReleaseInfo(
        val version: String,
        val apkUrl: String,
        val apkName: String,
        val size: Long = -1L,
        val sha256: String? = null
    )

    private data class PickedAsset(
        val url: String,
        val name: String,
        val size: Long,
        val sha256: String?
    )

    // 常见 su 路径，存在即认为可能已 root（文件检测不弹框）
    private val SU_PATHS = arrayOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/data/adb/magisk",
        "/data/adb/ksu",
        "/data/adb/modules"
    )

    private data class RootResult(val exitCode: Int, val output: String)

    @Volatile
    private var updating = false

    // go 发了 HASUPDATE 说明有新版本，只用来决定菜单里「立即更新」是否显示
    @Volatile
    var hasUpdate = false
        private set

    // 启动语音唤醒时发现唤醒插件版本过旧，用来决定菜单里「立即更新」是否显示
    @Volatile
    var pluginOutdated = false
        private set

    // 等用户授权「安装未知应用」的安装包，授权返回后自动继续装
    @Volatile
    private var pendingApk: File? = null

    // pendingApk 是插件包还是主包：插件装完不需要重启自己
    @Volatile
    private var pendingIsPlugin = false

    // 无障碍自动安装窗口期的截止时间。放内存不落盘：安装完进程本来就会被杀，标志自然消失
    @Volatile
    private var autoInstallDeadline = 0L

    /**
     * go 侧检测到有新版本，这里只记标志，不打日志
     */
    fun onHasUpdate() {
        hasUpdate = true
    }

    /** 语音唤醒启动时发现插件已装但版本低于最低要求 */
    fun onPluginOutdated() {
        pluginOutdated = true
    }

    /** 插件版本已满足要求（例如更新完成后再次启动唤醒），收起插件更新提示 */
    fun clearPluginOutdated() {
        pluginOutdated = false
    }

    /**
     * 无障碍服务判断当前是否处于自动安装窗口期
     */
    fun isAutoInstallActive(): Boolean = System.currentTimeMillis() < autoInstallDeadline

    /**
     * 调起安装器前记一个窗口期，超时自动失效，避免残留标志误点别家的安装
     */
    private fun beginAutoInstall() {
        autoInstallDeadline = System.currentTimeMillis() + AUTO_INSTALL_TIMEOUT_MS
    }

    /**
     * 文件检测 su 是否存在（不执行 su，不弹授权框）
     */
    fun hasSuBinary(): Boolean = SU_PATHS.any { File(it).exists() }

    /**
     * 执行一次 su 确认 root 授权；未授权设备会弹授权框
     */
    fun requestRootPermission(): Boolean {
        val result = runAsRoot("id", ROOT_CHECK_TIMEOUT_MS)
        return result.exitCode == 0
    }

    /**
     * 用 su 执行命令，返回退出码与输出；带超时（用轮询避免依赖 Java8 的 waitFor(timeout)，兼容 Android4.0）
     */
    private fun runAsRoot(command: String, timeoutMs: Long): RootResult {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            val reader = Thread {
                try {
                    process.inputStream.bufferedReader().use { br ->
                        br.forEachLine { output.appendLine(it) }
                    }
                } catch (_: Exception) {
                }
            }
            reader.start()

            var exitCode = -1
            var exited = false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    exitCode = process.exitValue()
                    exited = true
                    break
                } catch (_: IllegalThreadStateException) {
                    Thread.sleep(50)
                }
            }
            if (!exited) {
                process.destroy()
            }
            try {
                reader.join(2000)
            } catch (_: InterruptedException) {
            }
            RootResult(if (exited) exitCode else -1, output.toString())
        } catch (e: Exception) {
            RootResult(-1, e.message ?: "")
        }
    }

    /**
     * 复制到 /data/local/tmp 后静默安装，成功后拉起 MainActivity
     */
    private fun silentInstallAndRestart(apk: File): Boolean {
        val command = "cp '${apk.absolutePath}' $SILENT_INSTALL_TMP_PATH" +
            " && chmod 644 $SILENT_INSTALL_TMP_PATH" +
            " && pm install -r $SILENT_INSTALL_TMP_PATH" +
            " && am start -n $APP_MAIN_ACTIVITY"
        log("开始静默安装 ${apk.name}")
        val result = runAsRoot(command, ROOT_INSTALL_TIMEOUT_MS)
        val success = result.exitCode == 0
        log(if (success) "静默安装成功，正在重启" else "静默安装失败：${result.output.trim()}")
        return success
    }

    fun log(msg: String) {
        val service = MeService.me
        if (service != null) {
            service.print2LogView(msg)
            return
        }
        Log.d("logView", msg)
        MainActivity.print2LogViewHandler?.obtainMessage(0, msg)?.sendToTarget()
    }

    /**
     * 检查并更新 会开线程跑，日志输出到控制台
     */
    fun checkAndUpdate(context: Context) {
        if (updating) {
            log("正在更新中，请稍候…")
            return
        }
        updating = true
        val appContext = context.applicationContext
        Thread {
            try {
                log("TLS：${UnsafeHttps.capabilityText()}")
                doUpdate(appContext)
            } catch (e: Exception) {
                log("更新出错：$e")
                e.printStackTrace()
            } finally {
                updating = false
            }
        }.start()
    }

    /**
     * 下载并安装语音唤醒插件（独立 APK）。release 走固定 tag，跟主包更新互不影响。
     */
    fun installPlugin(context: Context) {
        if (updating) {
            log("正在下载中，请稍候…")
            return
        }
        updating = true
        val appContext = context.applicationContext
        Thread {
            try {
                doInstallPlugin(appContext)
            } catch (e: Exception) {
                log("插件下载出错：$e")
                e.printStackTrace()
            } finally {
                updating = false
            }
        }.start()
    }

    private fun doInstallPlugin(context: Context) {
        val info = fetchPluginRelease()
        if (info == null) {
            log("没找到插件 release（tag=$PLUGIN_RELEASE_TAG），请检查仓库 Releases")
            return
        }
        log("插件包 ${info.apkName}")
        val apk = download(context, info) ?: return
        log("插件安装包就绪 ${apk.absolutePath}")
        // 有 root 就静默安装并拉起主界面，root 不可用或失败再走普通安装器
        if (requestRootPermission()) {
            if (silentInstallAndRestart(apk)) return
            log("root 静默安装失败，改用普通安装")
        }
        install(context, apk, forPlugin = true)
    }

    /**
     * 从固定 tag 的 release 里挑第一个 apk，没有 assets 就拼默认地址
     */
    private fun fetchPluginRelease(): ReleaseInfo? {
        val obj = try {
            JSONObject(httpGetString(PLUGIN_RELEASE_API))
        } catch (e: Exception) {
            log("读取插件 release 失败：${e.message}")
            return null
        }
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (!name.endsWith(".apk", ignoreCase = true) || url.isEmpty()) continue
                return ReleaseInfo(
                    PLUGIN_RELEASE_TAG,
                    url,
                    name,
                    asset.optLong("size", -1L),
                    parseSha256(asset.optString("digest"))
                )
            }
        }
        return ReleaseInfo(
            PLUGIN_RELEASE_TAG,
            "https://github.com/$REPO/releases/download/$PLUGIN_RELEASE_TAG/$PLUGIN_APK_FALLBACK_NAME",
            PLUGIN_APK_FALLBACK_NAME
        )
    }

    /**
     * 已安装的插件版本号，没装返回 null
     */
    fun pluginVersionName(context: Context): String? = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(PLUGIN_PKG, 0).versionName
    } catch (e: Exception) {
        null
    }

    /** 已安装插件的 versionCode，没装返回 -1 */
    fun pluginVersionCode(context: Context): Int = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(PLUGIN_PKG, 0).versionCode
    } catch (e: Exception) {
        -1
    }

    /** 装了但版本低于 [PLUGIN_MIN_VERSION_CODE] 也算没装，否则宿主会用到插件里没有的能力 */
    fun isPluginInstalled(context: Context): Boolean =
        pluginVersionCode(context) >= PLUGIN_MIN_VERSION_CODE

    /** 插件装了，但版本低于 [PLUGIN_MIN_VERSION_CODE] */
    fun isPluginOutdated(context: Context): Boolean {
        val code = pluginVersionCode(context)
        return code >= 0 && code < PLUGIN_MIN_VERSION_CODE
    }

    private fun doUpdate(context: Context, silent: Boolean = false) {
        val currentVersion = versionName(context)
        val info = resolveReleaseInfo(currentVersion)
        if (info == null) {
            // 主包已是最新版本，但语音唤醒插件还是旧的：这次「立即更新」改为更新插件
            if (!silent && pluginOutdated) {
                if (isPluginOutdated(context)) {
                    log("主程序已是最新版本，开始更新语音唤醒插件")
                    doInstallPlugin(context)
                } else {
                    clearPluginOutdated()
                }
            }
            return
        }
        val apk = download(context, info) ?: return
        log("安装包就绪 ${apk.absolutePath}")
        if (silent) {
            silentInstallAndRestart(apk)
        } else {
            install(context, apk)
        }
    }

    /**
     * 收到 HASUPDATE 后：有 root 走静默安装，没 root 但开着无障碍就调起安装器让无障碍自动点
     */
    fun autoSilentUpdate(context: Context) {
        if (updating) {
            log("正在更新中，请稍候…")
            return
        }
        updating = true
        val appContext = context.applicationContext
        Thread {
            try {
                if (requestRootPermission()) {
                    // 有 root：静默安装后直接拉起
                    doUpdate(appContext, silent = true)
                } else if (MeAccessibilityService.isRunning) {
                    // 没 root 但有无障碍：调起安装器，由无障碍服务自动点安装
                    log("没有 root，改用无障碍自动安装")
                    doUpdate(appContext, silent = false)
                } else {
                    log("没有 root 也没有无障碍，不自动更新")
                }
            } catch (e: Exception) {
                log("静默更新出错：$e")
                e.printStackTrace()
            } finally {
                updating = false
            }
        }.start()
    }

    /**
     * 一律以 GitHub API 的最新 release 为准
     */
    private fun resolveReleaseInfo(currentVersion: String): ReleaseInfo? {
        log("当前版本 $currentVersion，正在检查新版本…")
        val latest = fetchLatestRelease()
        if (!isNewer(latest.version, currentVersion)) {
            log("已是最新版本 ${latest.version}，无需更新")
            return null
        }
        log("发现新版本 ${latest.version}（当前 $currentVersion）")
        return latest
    }

    /**
     * 获取最新的release信息
     */
    private fun fetchLatestRelease(): ReleaseInfo {
        val obj = JSONObject(httpGetString(LATEST_RELEASE_API))
        val version = obj.optString("tag_name").trim()
            .ifEmpty { obj.optString("name").trim() }
            .removePrefix("v")
        val assets = obj.optJSONArray("assets")
        val picked = if (assets == null) null else pickAsset(assets)
        val apkName = picked?.name ?: "app-${apkFlavor()}-release.apk"
        val apkUrl = picked?.url
            ?: "https://github.com/$REPO/releases/download/$version/$apkName"
        return ReleaseInfo(version, apkUrl, apkName, picked?.size ?: -1L, picked?.sha256)
    }

    /**
     * 按设备架构挑对应的apk x86/x86_64用x86，arm32用arm7，其他(arm64等)用full
     */
    private fun pickAsset(assets: JSONArray): PickedAsset? {
        val flavor = apkFlavor()
        var fallback: PickedAsset? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (!name.endsWith(".apk") || url.isEmpty()) continue
            val picked = PickedAsset(
                url,
                name,
                asset.optLong("size", -1L),
                parseSha256(asset.optString("digest"))
            )
            if (name.contains("-${flavor}-")) return picked
            if (fallback == null) fallback = picked
        }
        return fallback
    }

    /** GitHub release asset 的 digest，形如 "sha256:xxxx"；没有或格式不对返回 null */
    private fun parseSha256(digest: String?): String? {
        val text = digest?.trim().orEmpty()
        if (!text.startsWith("sha256:", ignoreCase = true)) return null
        val hex = text.substring("sha256:".length).trim()
        if (hex.length != 64) return null
        if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return hex.lowercase(Locale.US)
    }

    private fun apkFlavor(): String {
        val abis = if (Build.VERSION.SDK_INT >= 21) {
            Build.SUPPORTED_ABIS
        } else {
            arrayOf(Build.CPU_ABI ?: "")
        }
        return when {
            abis.any { it.startsWith("x86") } -> "x86"
            abis.any { it.startsWith("arm64") } -> "full"
            abis.any { it.startsWith("arm") } -> "arm7"
            else -> "full"
        }
    }

    /**
     * 先走加速地址，失败再用github原始地址
     */
    private fun download(context: Context, info: ReleaseInfo): File? {
        val dir = updateDir(context)
        val file = File(dir, info.apkName)
        // 目标目录里已有这个安装包且校验通过（sha256 优先，没有就比大小）：不用重新下载
        if (file.exists() && verifyApk(file, info)) {
            log("已存在校验通过的安装包 ${file.name}，跳过下载")
            return file
        }
        if (file.exists()) {
            log("已有安装包未通过校验，重新下载 ${file.name}")
            if (!file.delete()) {
                log("删除旧安装包失败 ${file.absolutePath}")
            }
        }
        val urls = ArrayList<String>(2)
        // 已经是加速地址或非github地址就不要重复加前缀
        if (info.apkUrl.contains("github.com/") && !info.apkUrl.startsWith(ACCELERATE_PREFIX)) {
            urls.add(ACCELERATE_PREFIX + info.apkUrl)
        }
        urls.add(info.apkUrl)
        urls.forEach { url ->
            log("开始下载${if (url.startsWith(ACCELERATE_PREFIX)) "（加速）" else "（直连）"} $url")
            try {
                if (downloadTo(url, file)) {
                    if (!hasVerificationInfo(info) || verifyApk(file, info)) return file
                    log("下载完成但安装包校验失败，删除后重试")
                    file.delete()
                }
            } catch (e: Exception) {
                log("下载出错：${e.message}")
            }
        }
        log("下载失败，请稍后再试")
        return null
    }

    /** 有没有可以用来校验安装包的信息；接口没给 size 和 digest 时只能信下载结果 */
    private fun hasVerificationInfo(info: ReleaseInfo): Boolean =
        info.sha256 != null || info.size > 0

    /** 校验本地安装包：有 sha256 比 sha256，否则比文件大小，都没信息算不通过 */
    private fun verifyApk(file: File, info: ReleaseInfo): Boolean {
        if (!file.exists()) return false
        val expectedSha = info.sha256
        if (expectedSha != null) {
            return sha256Hex(file) == expectedSha
        }
        if (info.size > 0) {
            return file.length() == info.size
        }
        return false
    }

    private fun sha256Hex(file: File): String? = try {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        val bytes = digest.digest()
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val value = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[value ushr 4])
            sb.append("0123456789abcdef"[value and 0x0F])
        }
        sb.toString()
    } catch (_: Exception) {
        null
    }

    private fun downloadTo(urlStr: String, file: File): Boolean {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            setRequestProperty("Accept", "*/*")
        }
        UnsafeHttps.configure(conn)
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                log("下载返回 HTTP $code")
                return false
            }
            val total = conn.contentLength.toLong()
            log("安装包大小 ${if (total > 0) sizeText(total) else "未知"}")
            var done = 0L
            var lastLog = 0L
            val buffer = ByteArray(BUFFER_SIZE)
            conn.inputStream.use { input ->
                FileOutputStream(file).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        done += read
                        val now = System.currentTimeMillis()
                        if (now - lastLog >= PROGRESS_MIN_INTERVAL_MS) {
                            lastLog = now
                            if (total > 0) {
                                val percent = (done * 100 / total).toInt().coerceIn(0, 100)
                                log("下载进度 $percent% ${sizeText(done)}/${sizeText(total)}")
                            } else {
                                log("已下载 ${sizeText(done)}")
                            }
                        }
                    }
                }
            }
            if (total > 0 && file.length() != total) {
                log("下载不完整 ${file.length()}/$total")
                return false
            }
            log("下载进度 100% ${sizeText(file.length())}")
            return true
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 优先放到 /sdcard/Download，没有存储权限就放到应用自己的目录
     */
    private fun updateDir(context: Context): File {
        if (canWritePublicStorage(context)) {
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (ensureDir(downloadDir)) return downloadDir
        }
        val externalDir = context.getExternalFilesDir("update")
        if (externalDir != null && ensureDir(externalDir)) return externalDir
        val cacheDir = File(context.cacheDir, "update")
        ensureDir(cacheDir)
        return cacheDir
    }

    private fun ensureDir(dir: File): Boolean = dir.exists() || dir.mkdirs()

    private fun canWritePublicStorage(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) return true
        }
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun install(context: Context, apk: File, forPlugin: Boolean = false) {
        if (!canInstallPackages(context)) {
            // 记下来，用户授权完回到前台自动继续装
            pendingApk = apk
            pendingIsPlugin = forPlugin
            log("请允许「安装未知应用」权限，授权返回后自动继续安装")
            openInstallPermissionSettings(context)
            return
        }
        pendingApk = null
        pendingIsPlugin = false
        try {
            val uri: Uri = if (Build.VERSION.SDK_INT >= 24) {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
            } else {
                Uri.fromFile(apk)
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            log("开始安装 ${apk.name}")
            beginAutoInstall()
            context.startActivity(intent)
        } catch (e: Exception) {
            log("调起安装失败：${e.message}")
            e.printStackTrace()
        }
    }

    /**
     * 回到前台时调用，用户刚授权「安装未知应用」的话继续装
     */
    fun resumePendingInstall(context: Context) {
        val apk = pendingApk ?: return
        if (!apk.exists()) {
            pendingApk = null
            log("安装包不存在了 ${apk.absolutePath}")
            return
        }
        if (!canInstallPackages(context)) return
        install(context, apk, pendingIsPlugin)
    }

    fun canInstallPackages(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    fun openInstallPermissionSettings(context: Context) {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${context.packageName}".toUri()
            )
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Exception) {
            // 部分rom没有这个页面，退回到应用详情
            log("打开安装权限设置失败：${e.message}")
            try {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:${context.packageName}".toUri()
                )
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (e2: Exception) {
                log("打开应用详情失败：${e2.message}")
            }
        }
    }

    private fun versionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    /**
     * 版本号比较 latest 比 current 新返回true
     */
    fun isNewer(latest: String, current: String): Boolean {
        val l = parseVersion(latest)
        val c = parseVersion(current)
        val size = maxOf(l.size, c.size)
        for (i in 0 until size) {
            val a = l.getOrElse(i) { 0 }
            val b = c.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parseVersion(version: String): List<Int> =
        version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .split('.', '-', '_', '+')
            .map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }

    private fun httpGetString(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "workdayAlarmClockAndroid")
        }
        UnsafeHttps.configure(conn)
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun sizeText(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1fMB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0fKB", bytes / 1024.0)
        else -> "${bytes}B"
    }
}
