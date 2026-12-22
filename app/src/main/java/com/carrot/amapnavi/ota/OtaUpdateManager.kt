package com.carrot.amapnavi.ota

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class OtaManifest(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val changelog: String,
    val force: Boolean,
    val publishedAt: String,
)

data class OtaState(
    val status: String = "idle", // idle | checking | up_to_date | available | downloading | ready | error
    val localVersion: String = "",
    val localCode: Int = 0,
    val remoteVersion: String = "",
    val remoteCode: Int = 0,
    val apkUrl: String = "",
    val sha256: String = "",
    val changelog: String = "",
    val sizeBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val progress: Int = 0,
    val error: String = "",
    val checkedAtMs: Long = 0L,
    val manual: Boolean = false,
    val promptUser: Boolean = false,
    val promptKind: String = "", // "" | "available" | "ready"
    val force: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("status", status)
        put("localVersion", localVersion)
        put("localCode", localCode)
        put("remoteVersion", remoteVersion)
        put("remoteCode", remoteCode)
        put("apkUrl", apkUrl)
        put("sha256", sha256)
        put("changelog", changelog)
        put("sizeBytes", sizeBytes)
        put("downloadedBytes", downloadedBytes)
        put("progress", progress)
        put("error", error)
        put("checkedAtMs", checkedAtMs)
        put("manual", manual)
        put("promptUser", promptUser)
        put("promptKind", promptKind)
        put("force", force)
    }
}

object OtaManifestParser {
    fun parse(rawJson: String): OtaManifest? {
        val obj = runCatching { JsonParser.parseString(rawJson).asJsonObject }.getOrNull() ?: return null
        fun str(key: String): String =
            runCatching { obj.get(key)?.takeIf { !it.isJsonNull }?.asString?.trim() }.getOrNull().orEmpty()
        fun intVal(key: String): Int =
            runCatching { obj.get(key)?.takeIf { !it.isJsonNull }?.asInt }.getOrNull() ?: 0
        fun longVal(key: String): Long =
            runCatching { obj.get(key)?.takeIf { !it.isJsonNull }?.asLong }.getOrNull() ?: 0L
        fun boolVal(key: String): Boolean =
            runCatching { obj.get(key)?.takeIf { !it.isJsonNull }?.asBoolean }.getOrNull() ?: false

        val versionName = str("versionName")
        val apkUrl = str("apkUrl")
        if (versionName.isEmpty() || apkUrl.isEmpty()) return null
        return OtaManifest(
            versionName = OtaVersion.display(versionName),
            versionCode = intVal("versionCode"),
            apkUrl = apkUrl,
            sha256 = str("sha256").lowercase(),
            sizeBytes = longVal("sizeBytes"),
            changelog = str("changelog"),
            force = boolVal("force"),
            publishedAt = str("publishedAt"),
        )
    }

    fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * 后台 OTA 升级管理器：
 * - 启动自动检测云端 version.json（不阻塞主线程/导航启动）
 * - 发现新版本后弹窗提示（用户可选后台下载或取消）
 * - 后台流式下载 APK（独立 IO 协程，关闭弹窗/导航中完全不受影响）
 * - 校验 SHA-256 后通过 FileProvider 唤起系统安装器
 */
object OtaUpdateManager {

    private const val TAG = "OtaUpdateManager"
    const val DEFAULT_MANIFEST_URL = "https://carkeyai.cn/srv/amapnavi/version.json"
    private const val PREFS_NAME = "user_settings"
    private const val KEY_MANIFEST_URL = "ota_manifest_url"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val startupCheckTriggered = AtomicBoolean(false)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Volatile
    private var state: OtaState = OtaState()

    @Volatile
    private var lastManifest: OtaManifest? = null

    @Volatile
    private var readyApkFile: File? = null

    @Volatile
    private var checkJob: Job? = null

    @Volatile
    private var downloadJob: Job? = null

    @Volatile
    private var activeDownloadCall: Call? = null

    @Volatile
    private var dismissedPromptVersion: String = ""

    @Volatile
    var onStateChanged: ((String) -> Unit)? = null

    fun localVersionInfo(context: Context): Pair<String, Int> {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val name = OtaVersion.display(info.versionName)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
            name to code
        }.getOrDefault("0.0.00" to 0)
    }

    fun getManifestUrl(context: Context): String {
        val custom = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MANIFEST_URL, "")
            ?.trim()
            .orEmpty()
        return if (custom.startsWith("http://") || custom.startsWith("https://")) {
            custom
        } else {
            DEFAULT_MANIFEST_URL
        }
    }

    fun currentStateJson(context: Context): String {
        val (localVer, localCode) = localVersionInfo(context)
        val cur = if (state.localVersion.isEmpty()) {
            state.copy(localVersion = localVer, localCode = localCode)
        } else {
            state
        }
        return cur.toJson().toString()
    }

    fun scheduleStartupCheck(context: Context) {
        val appCtx = context.applicationContext
        val (localVer, localCode) = localVersionInfo(appCtx)
        if (state.localVersion.isEmpty()) {
            updateState(state.copy(localVersion = localVer, localCode = localCode))
        }
        if (!startupCheckTriggered.compareAndSet(false, true)) return
        scope.launch {
            delay(2500L)
            checkForUpdate(appCtx, manual = false)
        }
    }

    fun checkForUpdate(context: Context, manual: Boolean) {
        val appCtx = context.applicationContext
        val (localVer, localCode) = localVersionInfo(appCtx)

        // 若正在下载中，保留当前下载进度不打断
        if (state.status == "downloading") {
            notifyListeners()
            return
        }

        checkJob?.cancel()
        if (manual) {
            dismissedPromptVersion = ""
        }

        updateState(
            state.copy(
                status = "checking",
                localVersion = localVer,
                localCode = localCode,
                error = "",
                manual = manual,
                promptUser = false,
                promptKind = "",
            )
        )

        checkJob = scope.launch {
            val baseUrl = getManifestUrl(appCtx)
            val sep = if (baseUrl.contains("?")) "&" else "?"
            val reqUrl = "${baseUrl}${sep}t=${System.currentTimeMillis()}"
            try {
                val request = Request.Builder()
                    .url(reqUrl)
                    .header("Cache-Control", "no-cache")
                    .header("Pragma", "no-cache")
                    .get()
                    .build()

                val bodyText = httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    resp.body?.string().orEmpty()
                }

                val manifest = OtaManifestParser.parse(bodyText)
                    ?: throw IllegalStateException("版本清单格式无效")
                lastManifest = manifest

                val hasNewer = OtaVersion.isNewer(
                    remoteVersionName = manifest.versionName,
                    localVersionName = localVer,
                    remoteVersionCode = manifest.versionCode.takeIf { it > 0 },
                    localVersionCode = localCode.takeIf { it > 0 },
                )

                val now = System.currentTimeMillis()
                if (!hasNewer) {
                    readyApkFile = null
                    updateState(
                        OtaState(
                            status = "up_to_date",
                            localVersion = localVer,
                            localCode = localCode,
                            remoteVersion = manifest.versionName,
                            remoteCode = manifest.versionCode,
                            changelog = manifest.changelog,
                            checkedAtMs = now,
                            manual = manual,
                            promptUser = false,
                            promptKind = "",
                        )
                    )
                    return@launch
                }

                // 若该版本安装包已提前完整下载且校验通过，直接进入可安装状态
                val existingApk = resolveTargetApkFile(appCtx, manifest.versionName)
                val alreadyReady = isApkVerified(existingApk, manifest)
                if (alreadyReady) {
                    readyApkFile = existingApk
                }

                val shouldPrompt = manual || dismissedPromptVersion != manifest.versionName
                updateState(
                    OtaState(
                        status = if (alreadyReady) "ready" else "available",
                        localVersion = localVer,
                        localCode = localCode,
                        remoteVersion = manifest.versionName,
                        remoteCode = manifest.versionCode,
                        apkUrl = manifest.apkUrl,
                        sha256 = manifest.sha256,
                        changelog = manifest.changelog,
                        sizeBytes = if (alreadyReady) existingApk.length() else manifest.sizeBytes,
                        downloadedBytes = if (alreadyReady) existingApk.length() else 0L,
                        progress = if (alreadyReady) 100 else 0,
                        checkedAtMs = now,
                        manual = manual,
                        promptUser = shouldPrompt,
                        promptKind = if (shouldPrompt) (if (alreadyReady) "ready" else "available") else "",
                        force = manifest.force,
                    )
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "OTA check failed: ${t.message}")
                val reason = humanizeNetworkError(t)
                updateState(
                    state.copy(
                        status = "error",
                        localVersion = localVer,
                        localCode = localCode,
                        error = "检测更新失败：$reason",
                        checkedAtMs = System.currentTimeMillis(),
                        manual = manual,
                        promptUser = false,
                        promptKind = "",
                    )
                )
            }
        }
    }

    fun dismissPrompt() {
        val cur = state
        if (cur.remoteVersion.isNotEmpty()) {
            dismissedPromptVersion = cur.remoteVersion
        }
        if (cur.promptUser) {
            updateState(cur.copy(promptUser = false, promptKind = ""))
        }
    }

    fun startDownload(context: Context) {
        val appCtx = context.applicationContext
        val manifest = lastManifest
        if (manifest == null || manifest.apkUrl.isEmpty()) {
            checkForUpdate(appCtx, manual = true)
            return
        }
        if (state.status == "downloading") {
            return
        }

        val targetApk = resolveTargetApkFile(appCtx, manifest.versionName)
        if (isApkVerified(targetApk, manifest)) {
            readyApkFile = targetApk
            updateState(
                state.copy(
                    status = "ready",
                    sizeBytes = targetApk.length(),
                    downloadedBytes = targetApk.length(),
                    progress = 100,
                    error = "",
                    promptUser = false,
                    promptKind = "",
                )
            )
            installDownloadedApk(appCtx)
            return
        }

        showToast(appCtx, "正在后台下载 V${manifest.versionName}，不影响导航")
        updateState(
            state.copy(
                status = "downloading",
                downloadedBytes = 0L,
                progress = 0,
                error = "",
                promptUser = false,
                promptKind = "",
            )
        )

        downloadJob?.cancel()
        downloadJob = scope.launch {
            val partFile = File(targetApk.parentFile, "${targetApk.name}.part")
            try {
                targetApk.parentFile?.mkdirs()
                if (partFile.exists()) partFile.delete()

                val request = Request.Builder()
                    .url(manifest.apkUrl)
                    .get()
                    .build()
                val call = httpClient.newCall(request)
                activeDownloadCall = call

                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("下载失败 HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IllegalStateException("安装包响应为空")
                    val contentLen = body.contentLength().takeIf { it > 0L } ?: manifest.sizeBytes
                    val digest = MessageDigest.getInstance("SHA-256")

                    var downloaded = 0L
                    var lastReportMs = 0L
                    var lastPct = -1

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                if (!isActive) throw CancellationException("User cancelled download")
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                digest.update(buf, 0, read)
                                downloaded += read

                                val now = System.currentTimeMillis()
                                val pct = if (contentLen > 0L) {
                                    ((downloaded * 100L) / contentLen).toInt().coerceIn(0, 99)
                                } else {
                                    0
                                }
                                if (now - lastReportMs >= 250L || pct != lastPct) {
                                    lastReportMs = now
                                    lastPct = pct
                                    updateState(
                                        state.copy(
                                            status = "downloading",
                                            sizeBytes = if (contentLen > 0L) contentLen else downloaded,
                                            downloadedBytes = downloaded,
                                            progress = pct,
                                            error = "",
                                            promptUser = false,
                                            promptKind = "",
                                        )
                                    )
                                }
                            }
                            output.flush()
                        }
                    }

                    if (downloaded < 1024L * 1024L) {
                        throw IllegalStateException("安装包体积异常，请重试")
                    }
                    if (manifest.sizeBytes > 0L && downloaded != manifest.sizeBytes) {
                        throw IllegalStateException("安装包大小不完整，请重试")
                    }
                    val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                    if (manifest.sha256.isNotEmpty() && !actualSha256.equals(manifest.sha256, ignoreCase = true)) {
                        throw IllegalStateException("安装包 SHA-256 校验失败，请重试")
                    }

                    if (targetApk.exists()) targetApk.delete()
                    if (!partFile.renameTo(targetApk)) {
                        partFile.copyTo(targetApk, overwrite = true)
                        partFile.delete()
                    }
                    cleanupOldApks(targetApk.parentFile, keepName = targetApk.name)
                    readyApkFile = targetApk

                    updateState(
                        state.copy(
                            status = "ready",
                            sizeBytes = targetApk.length(),
                            downloadedBytes = targetApk.length(),
                            progress = 100,
                            error = "",
                            promptUser = true,
                            promptKind = "ready",
                        )
                    )
                    showToast(appCtx, "V${manifest.versionName} 下载完成，点击立即安装")
                }
            } catch (ce: CancellationException) {
                runCatching { partFile.delete() }
                updateState(
                    state.copy(
                        status = "available",
                        downloadedBytes = 0L,
                        progress = 0,
                        error = "",
                        promptUser = false,
                        promptKind = "",
                    )
                )
            } catch (t: Throwable) {
                Log.w(TAG, "OTA download failed: ${t.message}")
                runCatching { partFile.delete() }
                val reason = humanizeNetworkError(t)
                updateState(
                    state.copy(
                        status = "error",
                        downloadedBytes = 0L,
                        progress = 0,
                        error = "后台下载失败：$reason",
                        promptUser = false,
                        promptKind = "",
                    )
                )
                showToast(appCtx, "更新下载失败：$reason")
            } finally {
                activeDownloadCall = null
            }
        }
    }

    fun cancelDownload(context: Context) {
        activeDownloadCall?.cancel()
        downloadJob?.cancel()
        downloadJob = null
        activeDownloadCall = null
        if (state.status == "downloading") {
            updateState(
                state.copy(
                    status = if (lastManifest != null) "available" else "idle",
                    downloadedBytes = 0L,
                    progress = 0,
                    error = "",
                    promptUser = false,
                    promptKind = "",
                )
            )
            showToast(context.applicationContext, "已取消后台下载")
        }
    }

    fun installDownloadedApk(context: Context): Boolean {
        val appCtx = context.applicationContext
        val manifest = lastManifest
        val apk = readyApkFile
            ?: manifest?.let { resolveTargetApkFile(appCtx, it.versionName) }?.takeIf { it.exists() }
        if (apk == null || !apk.exists()) {
            updateState(
                state.copy(
                    status = if (manifest != null) "available" else "error",
                    error = "安装包不存在，请重新下载",
                    promptUser = false,
                    promptKind = "",
                )
            )
            showToast(appCtx, "安装包不存在，请重新下载")
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appCtx.packageManager.canRequestPackageInstalls()) {
            showToast(appCtx, "请先开启「允许安装未知应用」权限，返回后点击立即安装")
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appCtx.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { appCtx.startActivity(permIntent) }
            return false
        }

        return runCatching {
            val contentUri = FileProvider.getUriForFile(
                appCtx,
                "${appCtx.packageName}.fileprovider",
                apk
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appCtx.startActivity(intent)
            updateState(state.copy(promptUser = false, promptKind = ""))
            true
        }.getOrElse { err ->
            Log.e(TAG, "Launch APK installer failed: ${err.message}", err)
            showToast(appCtx, "无法打开安装器：${err.message ?: "未知错误"}")
            false
        }
    }

    private fun resolveTargetApkFile(context: Context, versionName: String): File {
        val safeVer = versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
        val extBase = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        val dir = if (extBase != null) File(extBase, "ota") else File(context.cacheDir, "ota")
        return File(dir, "AmapNavi-SR-V$safeVer.apk")
    }

    private fun isApkVerified(file: File, manifest: OtaManifest): Boolean {
        if (!file.exists() || file.length() < 1024L * 1024L) return false
        if (manifest.sizeBytes > 0L && file.length() != manifest.sizeBytes) return false
        if (manifest.sha256.isNotEmpty()) {
            val actual = runCatching { OtaManifestParser.sha256OfFile(file) }.getOrDefault("")
            if (!actual.equals(manifest.sha256, ignoreCase = true)) return false
        }
        return true
    }

    private fun cleanupOldApks(dir: File?, keepName: String) {
        dir?.listFiles()?.forEach { f ->
            if (f.name != keepName && (f.name.endsWith(".apk") || f.name.endsWith(".part"))) {
                runCatching { f.delete() }
            }
        }
    }

    private fun humanizeNetworkError(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            msg.contains("Unable to resolve host", ignoreCase = true) -> "网络未连接或域名不可达"
            msg.contains("timeout", ignoreCase = true) -> "服务器连接超时"
            msg.contains("HTTP 404", ignoreCase = true) -> "服务端未发布版本清单"
            msg.isNotEmpty() -> msg
            else -> t.javaClass.simpleName
        }
    }

    private fun updateState(next: OtaState) {
        state = next
        notifyListeners()
    }

    private fun notifyListeners() {
        val json = state.toJson().toString()
        val cb = onStateChanged ?: return
        mainHandler.post { cb(json) }
    }

    private fun showToast(context: Context, msg: String) {
        mainHandler.post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
