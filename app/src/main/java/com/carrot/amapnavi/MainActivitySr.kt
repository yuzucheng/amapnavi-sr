package com.carrot.amapnavi

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.carrot.amapnavi.cpv2.AmapWebRouteClient
import com.carrot.amapnavi.cpv2.NaviV2Bridge
import com.carrot.amapnavi.ota.OtaUpdateManager
import com.carrot.amapnavi.sdk.AmapSdkConfig
import com.carrot.amapnavi.sdk.AmapSdkNavManager
import com.carrot.amapnavi.sdk.AmapSdkNaviActivity
import com.carrot.amapnavi.sdk.AmapSdkPoi
import com.carrot.amapnavi.sdk.AmapSdkRoutePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

/* =========================================================
 * 全屏 SR + 高德车道级融合 WebView 宿主模块（MainActivity 扩展）
 *
 * 职责：
 *  1. 启动直接全屏呈现 V27 SR 融合界面（底层 MainActivity 保持存活，所有广播/UDP/超车零损耗）
 *  2. 拦截 /three.min.js 从本地 assets 提供离线加载，避免离线断网白屏
 *  3. 20Hz 推送 window.updateSr（带 inFlight 丢帧保护） + 2Hz 推送 window.updateNav
 *  4. 响应 22 个交互按钮（手动变道、巡航加减5、超车/返回开关、限速微调、设置页、诊断页、搜地点）
 * ========================================================= */

private const val SR_TAG = "MainActivitySr"
internal const val REQUEST_SR_VOICE_SEARCH = 9301
private val srEvalInFlight = AtomicBoolean(false)
@Volatile private var srEvalStartMs = 0L
@Volatile private var srModalOpen = false
@Volatile private var srLastRecreateMs = 0L
private var srManualLcJob: kotlinx.coroutines.Job? = null
@Volatile internal var srManualLcAction: LaneChangeAction = LaneChangeAction.KEEP
@Volatile internal var srManualLcUntilMs: Long = 0L

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
fun MainActivity.setupSrWebView() {
    val wv: WebView = findViewById(R.id.srWebView)
    srWebView = wv
    btnBackToSr = findViewById(R.id.btnBackToSr)

    btnBackToSr?.setOnClickListener {
        showSrFullscreen(true)
    }

    configureSrWebView(wv)
    loadSrHtml()
    showSrFullscreen(true)

    bindSrSdkCallbacks()
    OtaUpdateManager.scheduleStartupCheck(this)

    // 支持启动 Intent 传参或记住的手动 C3 IP（解决模拟器 NAT 无法收到局域网 UDP 广播的问题）
    val intentC3Ip = intent?.getStringExtra("c3_ip")?.trim().orEmpty()
    val prefs = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
    val savedC3Ip = if (intentC3Ip.isNotEmpty()) {
        prefs.edit().putString("sr_manual_c3_ip", intentC3Ip).apply()
        intentC3Ip
    } else {
        prefs.getString("sr_manual_c3_ip", "")?.trim().orEmpty()
    }
    if (savedC3Ip.isNotEmpty() && carrotManIp.isNullOrBlank()) {
        Log.d(SR_TAG, "Auto-connecting saved C3 IP: $savedC3Ip")
        carrotManIp = savedC3Ip
        naviSrvIp = savedC3Ip
        carrotManValid = true
        NaviV2Bridge.start(savedC3Ip)
        NaviV2Bridge.ensureCompact(savedC3Ip)
    }
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface", "ClickableViewAccessibility")
private fun MainActivity.configureSrWebView(wv: WebView) {
    // 防止车机桌面嵌入框(TaskView/VirtualDisplay)拦截横向滑动与点击事件
    wv.setOnTouchListener { v, _ ->
        v.parent?.requestDisallowInterceptTouchEvent(true)
        false
    }
    // 注意：WebView 默认已启用硬件加速，严禁设 LAYER_TYPE_HARDWARE（双层离屏 FBO 易引发 RenderThread ANR）
    wv.setLayerType(View.LAYER_TYPE_NONE, null)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
    }
    wv.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        cacheMode = WebSettings.LOAD_DEFAULT
        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        useWideViewPort = true
        loadWithOverviewMode = false
        builtInZoomControls = false
        setSupportZoom(false)
        allowFileAccess = true
    }

    wv.webChromeClient = WebChromeClient()
    wv.webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            val path = request?.url?.path ?: return null
            if (path.endsWith("/three.min.js") || path == "three.min.js") {
                return runCatching {
                    WebResourceResponse(
                        "application/javascript",
                        "UTF-8",
                        assets.open("three.min.js")
                    )
                }.getOrNull()
            }
            return null
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            srLastNavSig = ""
            srWebReady = true
            runOnUiThread { srSplit.pageReady() }
            syncSrThemeAndPrefs()
            deliverPlace()
            val otaJson = OtaUpdateManager.currentStateJson(this@configureSrWebView)
            view?.evaluateJavascript("window.onOtaState && window.onOtaState($otaJson)", null)
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            val crashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) detail?.didCrash() == true else true
            Log.e(SR_TAG, "SR WebView render process gone (didCrash=$crashed), recreating WebView")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val dead = view ?: srWebView ?: return@runOnUiThread
                stopSrPushLoops()
                srWebReady = false
                srLastNavSig = ""
                srEvalInFlight.set(false)
                srEvalStartMs = 0L
                val parent = dead.parent as? ViewGroup ?: return@runOnUiThread
                val idx = parent.indexOfChild(dead)
                val lp = dead.layoutParams
                val viewId = dead.id
                parent.removeView(dead)
                runCatching { dead.destroy() }

                val now = android.os.SystemClock.elapsedRealtime()
                val delayMs = if (now - srLastRecreateMs < 3500L) 1200L else 120L
                srLastRecreateMs = now

                val fresh = WebView(this@configureSrWebView).apply {
                    id = viewId
                    layoutParams = lp
                    visibility = if (srVisible) View.VISIBLE else View.GONE
                }
                if (idx >= 0) parent.addView(fresh, idx) else parent.addView(fresh)
                srWebView = fresh
                Toast.makeText(this@configureSrWebView, "渲染进程已自动恢复", Toast.LENGTH_SHORT).show()
                fresh.postDelayed({
                    if (!isFinishing && !isDestroyed && srWebView === fresh) {
                        configureSrWebView(fresh)
                        loadSrHtml()
                        if (srVisible) startSrPushLoops()
                    }
                }, delayMs)
            }
            return true
        }
    }

    wv.addJavascriptInterface(object : Any() {
        @JavascriptInterface fun boxSend(json:String){ runOnUiThread { if(!isDestroyed)boxLink.panel(json) } }
        @JavascriptInterface fun sdkRate(rate:Int){runOnUiThread{AmapSdkNavManager.sessionRate(applicationContext,rate)}}
        @JavascriptInterface fun xzWake(on:Boolean){
            runOnUiThread { if(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) xz.wake(on) }
        }
        @JavascriptInterface fun xzAction(action:String,arg:String){
            runOnUiThread { if(!isDestroyed && (action=="end" || lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))) xz.handle(action,arg) }
        }
        @JavascriptInterface
        fun onNavReady() {
            srWebReady = true
            runOnUiThread { srSplit.pageReady() }
            srLastNavSig = ""
            Log.i(SR_TAG, "SR WebView ready")
            runOnUiThread { syncSrThemeAndPrefs() }
        }

        @JavascriptInterface
        fun onNavError(msg: String?) {
            Log.w(SR_TAG, "SR map notice: ${msg.orEmpty()}")
        }

        @JavascriptInterface
        fun onSrAction(act: String?) {
            if (act.isNullOrBlank()) return
            runOnUiThread { handleSrAction(act) }
        }

        @JavascriptInterface
        fun onSearchDestination(query: String?) {
            val q = query?.trim().orEmpty()
            if (q.isEmpty()) return
            runOnUiThread { launchAmapSearch(q) }
        }

        @JavascriptInterface
        fun startVoiceSearch(): Boolean {
            var launched = false
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                launched = launchVoiceRecognition()
                latch.countDown()
            }
            runCatching { latch.await(1, java.util.concurrent.TimeUnit.SECONDS) }
            return launched
        }

        @JavascriptInterface
        fun getSettingsJson(): String = runCatching {
            buildFullSettingsJson().toString()
        }.getOrDefault("{}")

        @JavascriptInterface
        fun updateSetting(key: String?, value: String?): String {
            if (key.isNullOrBlank()) return getSettingsJson()
            applySingleSetting(key, value.orEmpty())
            // JS 侧 saveSetting 已同步收到返回值，不再回呼 syncSrThemeAndPrefs 避免触发重绘反馈环与高德重载样式
            runOnUiThread {
                loadUserSettings()
            }
            return getSettingsJson()
        }

        @JavascriptInterface
        fun syncSplitNight(dark:Boolean) {
            runOnUiThread { srSplit.syncNight(dark) }
        }

        @JavascriptInterface
        fun setModalOpen(open: Boolean) {
            srModalOpen = open
            runOnUiThread { srSplit.modal(open) }
            if (!open) {
                srEvalInFlight.set(false)
                srEvalStartMs = 0L
            }
        }

        @JavascriptInterface
        fun saveLaneTrace() {
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) {
                    runCatching {
                        val dir = File(requireNotNull(getExternalFilesDir(null)), "lane-replay")
                        "已保存 " + LaneTrace.save(dir).name
                    }.getOrElse { "暂无数据或保存失败" }
                }
                Toast.makeText(this@configureSrWebView, msg, Toast.LENGTH_LONG).show()
            }
        }

        @JavascriptInterface
        fun getDiagnosticsJson(): String = runCatching {
            buildFullDiagnosticsJson().toString()
        }.getOrDefault("{}")

        @JavascriptInterface
        fun getBugReportText(): String = runCatching {
            buildBugReportText()
        }.getOrDefault("诊断报告生成失败")

        @JavascriptInterface
        fun controlSimNav(mode: String?): String {
            val m = mode?.trim().orEmpty()
            runOnUiThread {
                if (m == "stop" || m == "off" || m.isEmpty()) {
                    SrNavSimulator.stop(this@configureSrWebView)
                    Toast.makeText(this@configureSrWebView, "模拟导航已停止", Toast.LENGTH_SHORT).show()
                } else {
                    SrNavSimulator.start(this@configureSrWebView, m)
                    Toast.makeText(this@configureSrWebView, "已启动模拟导航：$m", Toast.LENGTH_SHORT).show()
                }
                syncSrThemeAndPrefs()
            }
            return JSONObject().apply {
                put("running", m != "stop" && m != "off" && m.isNotEmpty())
                put("mode", if (m == "stop" || m == "off") "off" else m)
            }.toString()
        }

        @JavascriptInterface
        fun connectC3Ip(ip: String?): String {
            val check = IpInputValidator.validate(ip)
            if (!check.valid) {
                runOnUiThread {
                    androidx.appcompat.app.AlertDialog.Builder(this@configureSrWebView)
                        .setTitle("IP 地址格式不正确")
                        .setMessage(check.errorMessage)
                        .setPositiveButton("知道了", null)
                        .show()
                }
                return JSONObject().apply {
                    put("ok", false)
                    put("error", check.errorMessage)
                }.toString()
            }
            val host = check.normalizedIp
            runOnUiThread {
                getSharedPreferences("user_settings", Context.MODE_PRIVATE)
                    .edit().putString("sr_manual_c3_ip", host).apply()
                carrotManIp = host
                naviSrvIp = host
                carrotManValid = true
                NaviV2Bridge.start(host)
                NaviV2Bridge.ensureCompact(host)
                Toast.makeText(this@configureSrWebView, "已连接 C3：$host", Toast.LENGTH_SHORT).show()
            }
            return JSONObject().apply {
                put("ok", true)
                put("ip", host)
            }.toString()
        }

        @JavascriptInterface
        fun reloadMap() {
            runOnUiThread { loadSrHtml() }
        }

        // ── 内置高德 Android 导航 SDK（方案 B）全套控制接口 ──

        @JavascriptInterface
        fun sdkNavStatusJson(): String = runCatching {
            AmapSdkNavManager.buildStatusJson(this@configureSrWebView).toString()
        }.getOrDefault("{}")

        @JavascriptInterface
        fun pastePlace() {
            runOnUiThread {
                val manager = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = manager.primaryClip
                val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.take(2048)?.toString() else null
                if (text.isNullOrBlank()) Toast.makeText(this@configureSrWebView, "请先复制地点名称或地址", Toast.LENGTH_SHORT).show()
                else srWebView?.evaluateJavascript("window.receivePlace(" + JSONObject.quote(text) + ")", null)
            }
        }

        @JavascriptInterface
        fun sharePlace(json: String) {
            val poi = runCatching {
                com.carrot.amapnavi.sdk.AmapSdkPoi.fromJson(JSONObject(json))
            }.getOrNull() ?: return
            runOnUiThread {
                val pin = "https://uri.amap.com/marker?position=${poi.lonGcj},${poi.latGcj}&name=" +
                    android.net.Uri.encode(poi.name) + "&coordinate=gaode"
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, listOf(poi.name, poi.address, pin).filter { it.isNotBlank() }.joinToString("\n"))
                }
                startActivity(Intent.createChooser(share, "分享地点"))
            }
        }

        @JavascriptInterface
        fun sdkSearchPoi(keyword: String?, category: String?) {
            val q = keyword?.trim().orEmpty()
            if (q.isEmpty()) return
            runOnUiThread {
                AmapSdkNavManager.searchPoi(this@configureSrWebView, q, category?.trim().orEmpty())
            }
        }

        @JavascriptInterface
        fun sdkPlanRoute(poiJson: String?, autoStartMode: Int) {
            val poi = runCatching { AmapSdkPoi.fromJson(JSONObject(poiJson.orEmpty())) }.getOrNull() ?: return
            runOnUiThread {
                AmapSdkNavManager.planRouteTo(this@configureSrWebView, poi, autoStartMode)
            }
        }

        @JavascriptInterface
        fun sdkAddWaypoint(poiJson: String?) {
            val poi = runCatching { AmapSdkPoi.fromJson(JSONObject(poiJson.orEmpty())) }.getOrNull() ?: return
            runOnUiThread {
                AmapSdkNavManager.addWaypoint(this@configureSrWebView, poi)
            }
        }

        @JavascriptInterface
        fun sdkRemoveWaypoint(index: Int) {
            runOnUiThread {
                AmapSdkNavManager.removeWaypoint(this@configureSrWebView, index)
            }
        }

        @JavascriptInterface
        fun sdkSelectRoute(routeId: Int) {
            runOnUiThread {
                AmapSdkNavManager.selectRoute(routeId)
            }
        }

        @JavascriptInterface
        fun sdkStartNav(emulator: Boolean, openNativeView: Boolean) {
            runOnUiThread {
                val ok = AmapSdkNavManager.startNavigation(this@configureSrWebView, emulator = emulator)
                if (ok && openNativeView) {
                    startActivity(Intent(this@configureSrWebView, AmapSdkNaviActivity::class.java))
                }
            }
        }

        @JavascriptInterface
        fun sdkStopNav() {
            runOnUiThread {
                AmapSdkNavManager.stopNavigation(clearPlan = true)
            }
        }

        @JavascriptInterface
        fun sdkRecalcRoute() {
            runOnUiThread {
                AmapSdkNavManager.recalculateRoute(this@configureSrWebView)
            }
        }

        @JavascriptInterface
        fun sdkOpenNativeView() {
            runOnUiThread {
                if (!AmapSdkNavManager.isNavigating) {
                    Toast.makeText(this@configureSrWebView, "请先发起导航后再切换高德原生 3D 视图", Toast.LENGTH_SHORT).show()
                } else {
                    startActivity(Intent(this@configureSrWebView, AmapSdkNaviActivity::class.java))
                }
            }
        }

        @JavascriptInterface
        fun sdkToggleVoice(): Boolean {
            var res = true
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                res = AmapSdkNavManager.toggleInnerVoice(this@configureSrWebView)
                latch.countDown()
            }
            runCatching { latch.await(1, java.util.concurrent.TimeUnit.SECONDS) }
            return res
        }

        @JavascriptInterface
        fun sdkReadTraffic() {
            runOnUiThread { AmapSdkNavManager.readTrafficAhead() }
        }

        @JavascriptInterface
        fun sdkSwitchParallelRoad() {
            runOnUiThread { AmapSdkNavManager.switchParallelRoad() }
        }

        @JavascriptInterface
        fun openAmapPrivacy() {
            runOnUiThread {
                runCatching {
                    startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://lbs.amap.com/pages/privacy_no_device_id")))
                }.onFailure { copyText("高德隐私政策网址", "https://lbs.amap.com/pages/privacy_no_device_id") }
            }
        }

        @JavascriptInterface
        fun copyText(label: String?, text: String?) {
            val content = text?.trim().orEmpty()
            if (content.isEmpty()) return
            runOnUiThread {
                runCatching {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText(label ?: "AmapNavi", content))
                    Toast.makeText(this@configureSrWebView, "已复制：${label ?: content}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun sdkSetEmulatorSpeed(kph: Int) {
            runOnUiThread { AmapSdkNavManager.setEmulatorSpeed(this@configureSrWebView, kph) }
        }

        @JavascriptInterface
        fun sdkUpdatePrefs(prefsJson: String?) {
            val obj = runCatching { JSONObject(prefsJson.orEmpty()) }.getOrNull() ?: return
            runOnUiThread {
                val cur = AmapSdkConfig.readRoutePrefs(this@configureSrWebView)
                val next = AmapSdkRoutePrefs(
                    avoidCongestion = obj.optBoolean("avoidCongestion", cur.avoidCongestion),
                    avoidHighway = obj.optBoolean("avoidHighway", cur.avoidHighway),
                    avoidCost = obj.optBoolean("avoidCost", cur.avoidCost),
                    prioritiseHighway = obj.optBoolean("prioritiseHighway", cur.prioritiseHighway),
                    innerVoiceEnabled = obj.optBoolean("innerVoice", cur.innerVoiceEnabled),
                    emulatorSpeedKph = obj.optInt("emulatorSpeed", cur.emulatorSpeedKph),
                )
                AmapSdkNavManager.updateRoutePrefs(this@configureSrWebView, next, recalcIfActive = true)
            }
        }

        @JavascriptInterface
        fun otaGetState(): String {
            return OtaUpdateManager.currentStateJson(this@configureSrWebView)
        }

        @JavascriptInterface
        fun otaCheck(manual: Boolean) {
            OtaUpdateManager.checkForUpdate(this@configureSrWebView, manual = manual)
        }

        @JavascriptInterface
        fun otaStartDownload() {
            OtaUpdateManager.startDownload(this@configureSrWebView)
        }

        @JavascriptInterface
        fun otaCancelDownload() {
            OtaUpdateManager.cancelDownload(this@configureSrWebView)
        }

        @JavascriptInterface
        fun otaInstall(): Boolean {
            return OtaUpdateManager.installDownloadedApk(this@configureSrWebView)
        }

        @JavascriptInterface
        fun otaDismissPrompt() {
            OtaUpdateManager.dismissPrompt()
        }

        @JavascriptInterface
        fun getFloatingWindowEnabled(): Boolean {
            return FloatingNavOverlay.isEnabled(this@configureSrWebView)
        }

        @JavascriptInterface
        fun setFloatingWindowEnabled(enabled: Boolean): Boolean {
            FloatingNavOverlay.setEnabled(this@configureSrWebView, enabled)
            if (enabled && !FloatingNavOverlay.canDrawOverlays(this@configureSrWebView)) {
                runOnUiThread {
                    Toast.makeText(this@configureSrWebView, "请授予悬浮窗权限以启用退后台小窗", Toast.LENGTH_LONG).show()
                    FloatingNavOverlay.openOverlayPermissionSettings(this@configureSrWebView)
                }
            }
            return FloatingNavOverlay.isEnabled(this@configureSrWebView)
        }

        @JavascriptInterface
        fun getScreenOrientation(): String {
            return getSrScreenOrientation()
        }

        @JavascriptInterface
        fun toggleScreenOrientation(): String {
            val next = if (getSrScreenOrientation() == "land") "port" else "land"
            runOnUiThread { toggleSrScreenOrientation() }
            return next
        }
    }, "NavBridge")
}

internal fun MainActivity.bindSrSdkCallbacks() {
    AmapSdkNavManager.attachHost(this)
    AmapSdkNavManager.onStateChanged = { json ->
        srSplit.sync()
        srWebView?.evaluateJavascript("window.onSdkNavState && window.onSdkNavState($json)", null)
    }
    AmapSdkNavManager.onSearchResults = { json ->
        srWebView?.evaluateJavascript("window.onSdkPoiResults && window.onSdkPoiResults($json)", null)
    }
    AmapSdkNavManager.onToast = { msg ->
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
    OtaUpdateManager.onStateChanged = { json ->
        srWebView?.evaluateJavascript("window.onOtaState && window.onOtaState($json)", null)
    }
    AmapSdkNavManager.emitCurrentState()
}

fun MainActivity.loadSrHtml() {
    val wv = srWebView ?: return
    srWebReady = false
    srLastNavSig = ""
    srModalOpen = false
    val cfg = JsMapConfig.read(this)
    val html = runCatching {
        assets.open("sr_fusion.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            .replace("""<script src="vision/sr-vision.js"></script>""",
                "<script>" + assets.open("vision/sr-vision.js").bufferedReader().use { it.readText() } + "</script>")
            .replace("__JS_KEY__", cfg.key)
            .replace("__SECURITY_CODE__", cfg.securityCode)
    }.getOrElse {
        Log.e(SR_TAG, "读取 sr_fusion.html 失败: ${it.message}")
        showSrFullscreen(false)
        return
    }
    wv.loadDataWithBaseURL(cfg.baseUrl, html, "text/html", "UTF-8", null)
}

fun MainActivity.showSrFullscreen(show: Boolean) {
    val wv = srWebView ?: return
    srVisible = show
    if(!show)xz.background()
    val xzState = if(show) "foreground" else "background"
    wv.evaluateJavascript("window.xzReceive && window.xzReceive({type:'$xzState'})",null)
    srSplit.modal(false)
    srSplit.sync()
    btnBackToSr?.visibility = if (show) View.GONE else View.VISIBLE
    if (show) {
        srModalOpen = false
        srEvalInFlight.set(false)
        srEvalStartMs = 0L
        // 仅当经典主界面里的 OP 参数 WebView 处于可见时才暂停它，避免无谓触发 Chromium 共享渲染进程节流
        runCatching { if (webView.visibility == View.VISIBLE) webView.onPause() }
        wv.visibility = View.VISIBLE
        wv.bringToFront()
        runCatching {
            wv.onResume()
            wv.resumeTimers()
        }
        wv.invalidate()
        SrStateAssembler.resetHzStats()
        wv.post {
            if (!srVisible || isFinishing || isDestroyed) return@post
            wv.evaluateJavascript("window.setSrPaused && window.setSrPaused(false)", null)
            syncSrThemeAndPrefs()
            startSrPushLoops()
        }
    } else {
        stopSrPushLoops()
        srEvalInFlight.set(false)
        srEvalStartMs = 0L
        wv.evaluateJavascript("window.setSrPaused && window.setSrPaused(true)", null)
        // 用 INVISIBLE 而不是 GONE：保留 WebView 尺寸与 CompositorFrameSink，彻底消除返回 SR 时卡死 1Hz/0Hz！
        wv.visibility = View.INVISIBLE
        btnBackToSr?.bringToFront()
        runCatching { if (webView.visibility == View.VISIBLE) webView.onResume() }
    }
}

fun MainActivity.syncSrThemeAndPrefs() {
    val wv = srWebView ?: return
    if (!srWebReady) return
    val nightFlags = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    val isSysNight = nightFlags == Configuration.UI_MODE_NIGHT_YES
    val themePref = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
        .getString("sr_theme_mode", "auto") ?: "auto"
    val prefsJson = SrStateAssembler.buildPrefsJson(this)
    prefsJson.put("systemNight", isSysNight)
    prefsJson.put("themeMode", themePref)
    wv.evaluateJavascript("window.updateSrPrefs && window.updateSrPrefs($prefsJson)", null)
}

fun MainActivity.startSrPushLoops() {
    val wv = srWebView ?: return
    if (!srVisible) return
    if (srPushJob?.isActive == true) return
    srEvalInFlight.set(false)
    srPushJob = lifecycleScope.launch {
        while (isActive && srVisible) {
            if (srModalOpen) {
                delay(120L)
                continue
            }
            val nowMs = System.currentTimeMillis()
            // 仅当 evaluateJavascript 超过 2 秒未回调（异常丢失）时才复位，严禁短超时复位导致 IPC 队列堆积卡死！
            if (srEvalInFlight.get() && srEvalStartMs > 0L && (nowMs - srEvalStartMs) > 2000L) {
                srEvalInFlight.set(false)
            }
            if (srWebReady && srEvalInFlight.compareAndSet(false, true)) {
                srEvalStartMs = nowMs
                val payload = runCatching {
                    withContext(Dispatchers.Default) {
                        SrStateAssembler.buildSrJson(this@startSrPushLoops)
                            .put("srHeat",SrBoxThermal.sample()).toString()
                    }
                }.getOrNull()
                if (payload != null) {
                    wv.evaluateJavascript("window.updateSr($payload)") {
                        srEvalInFlight.set(false)
                    }
                } else {
                    srEvalInFlight.set(false)
                }
            }
            delay(when(SrBoxThermal.level) { 2 -> 130L; 1 -> 100L; else -> 66L })
        }
    }
    if (srNavJob?.isActive != true) {
        srNavJob = lifecycleScope.launch {
            while (isActive && srVisible) {
                if (!srModalOpen && srWebReady) {
                    val prevSig = srLastNavSig
                    val res = runCatching {
                        withContext(Dispatchers.Default) {
                            SrStateAssembler.buildMapNavPayload(
                                northUp = false,
                                fit = false,
                                lastSig = prevSig,
                            )?.let { (sig, obj) -> sig to obj.toString() }
                        }
                    }.getOrNull()
                    if (res != null && isActive && srVisible) {
                        srLastNavSig = res.first
                        wv.evaluateJavascript("window.updateNav(${res.second})", null)
                    }
                }
                delay(500L) // 2 Hz 底图/路线/轨迹更新
            }
        }
    }
}

fun MainActivity.stopSrPushLoops() {
    srPushJob?.cancel()
    srPushJob = null
    srNavJob?.cancel()
    srNavJob = null
    srEvalInFlight.set(false)
}

fun MainActivity.triggerManualLaneChange(action: LaneChangeAction) {
    val isLeft = (action == LaneChangeAction.LEFT)
    val dirZh = if (isLeft) "左" else "右"
    val st = opStateManager.state
    val blindHazard = if (isLeft) {
        st.left_blindspot || st.blind_car_l || st.lidar_lblind
    } else {
        st.right_blindspot || st.blind_car_r || st.lidar_rblind
    }
    if (blindHazard) {
        // 盲区有车时仅打灯警示并拦截强制变道，保障安全
        SendBlinkerControl(action)
        Toast.makeText(this, "${dirZh}侧盲区有车，已拦截变道！", Toast.LENGTH_SHORT).show()
        Log.w(SR_TAG, "Manual lane change blocked by blindspot: $action")
        return
    }

    srManualLcJob?.cancel()
    val now = System.currentTimeMillis()
    srManualLcAction = action
    srManualLcUntilMs = now + 3400L

    // 立即下发：1) 转向灯信号  2) LANECHANGE 变道命令
    // 不污染 overtakeCmdSent，避免自动超车关闭时标志残留或与超车状态机并发重发
    SendBlinkerControl(action)
    sendOvertakeActionCmd(action)
    Toast.makeText(this, "已打${dirZh}转向灯并下发向${dirZh}变道指令", Toast.LENGTH_SHORT).show()
    Log.d(SR_TAG, "Manual lane change fired immediately: action=$action")

    // CP(desire_helper.py) 在 Prepare 阶段保活重发，每次重发前均复检完整安全门（盲区 + 实线 + 激光）
    srManualLcJob = lifecycleScope.launch(Dispatchers.Main) {
        var aborted = false
        try {
            val deadline = System.currentTimeMillis() + 2400L
            while (isActive && System.currentTimeMillis() < deadline) {
                delay(250L)
                val atc = opStateManager.state.atc_state ?: LaneChangeOff
                if (atc >= LaneChangeStarting) {
                    // CP 已正式进入变道执行阶段，停止重发
                    break
                }
                val safeCode = LaneChangeSafetyCheck(action, LaneChangePurpose.OVERTAKE)
                if (safeCode < 0) {
                    Log.w(SR_TAG, "Manual lane change keepalive aborted: unsafe code=$safeCode ($action)")
                    aborted = true
                    sendLaneCancelCmd()
                    break
                }
                SendBlinkerControl(action)
                sendOvertakeActionCmd(action)
            }
            if (!aborted) {
                delay(800L)
            }
        } finally {
            SendBlinkerControl(LaneChangeAction.KEEP)
            if (srManualLcAction == action) {
                srManualLcAction = LaneChangeAction.KEEP
                srManualLcUntilMs = 0L
            }
        }
    }
}

fun MainActivity.handleSrAction(act: String) {
    Log.d(SR_TAG, "SR action: $act")
    when (act) {
        "lane_left" -> triggerManualLaneChange(LaneChangeAction.LEFT)
        "lane_right" -> triggerManualLaneChange(LaneChangeAction.RIGHT)
        "speed_up" -> sendCruiseSpeedStep("UP")
        "speed_down" -> sendCruiseSpeedStep("DOWN")

        "toggle_overtake" -> {
            val hw = bHighWay
            val next = !(if (hw) app_overtake else app_road_overtake)
            OvertakeWebSettings.saveAutoSwitch(this, highway = hw, value = next)
            if (hw && !next) OvertakeWebSettings.saveReturnSwitch(this, false)
            syncSrThemeAndPrefs()
            Toast.makeText(this, "${if (hw) "高速" else "公路"}自动超车：${if (next) "已开启" else "已关闭"}", Toast.LENGTH_SHORT).show()
        }
        "toggle_hw_overtake" -> {
            val next = !app_overtake
            OvertakeWebSettings.saveAutoSwitch(this, highway = true, value = next)
            if (!next) OvertakeWebSettings.saveReturnSwitch(this, false)
            syncSrThemeAndPrefs()
        }
        "toggle_road_overtake" -> {
            val next = !app_road_overtake
            OvertakeWebSettings.saveAutoSwitch(this, highway = false, value = next)
            syncSrThemeAndPrefs()
        }
        "toggle_return_lane" -> {
            val next = !webReturnToLane
            if (next && !(bHighWay && app_overtake)) {
                Toast.makeText(this, "需先开启高速超车后才能启用自动返回", Toast.LENGTH_SHORT).show()
                syncSrThemeAndPrefs()
            } else {
                OvertakeWebSettings.saveReturnSwitch(this, next)
                syncSrThemeAndPrefs()
            }
        }

        "limit_up" -> {
            if (roadLimitBtnsBound()) btnIncRoadLimit.performClick()
            else {
                bRoadLimitIncDec = true
                nRoadLimitOffset = (nRoadLimitOffset + 5).coerceAtMost(60)
                refreshRoadLimitBtnUi()
            }
            syncSrThemeAndPrefs()
            Toast.makeText(this, "道路限速偏移：${if (nRoadLimitOffset >= 0) "+$nRoadLimitOffset" else "$nRoadLimitOffset"} km/h", Toast.LENGTH_SHORT).show()
        }
        "limit_down" -> {
            if (roadLimitBtnsBound()) btnDecRoadLimit.performClick()
            else {
                bRoadLimitIncDec = true
                nRoadLimitOffset = (nRoadLimitOffset - 5).coerceAtLeast(-60)
                refreshRoadLimitBtnUi()
            }
            syncSrThemeAndPrefs()
            Toast.makeText(this, "道路限速偏移：${if (nRoadLimitOffset >= 0) "+$nRoadLimitOffset" else "$nRoadLimitOffset"} km/h", Toast.LENGTH_SHORT).show()
        }
        "limit_reset" -> {
            nRoadLimitOffset = 0
            bRoadLimitIncDec = false
            refreshRoadLimitBtnUi()
            syncSrThemeAndPrefs()
            Toast.makeText(this, "道路限速偏移已重置", Toast.LENGTH_SHORT).show()
        }

        "open_overtake_setting" -> startActivity(Intent(this, OvertakeSettingActivity::class.java))
        "open_overtake_debug" -> setOvertakeDebugPanelVisible(true)
        "open_nav_setting" -> startActivity(Intent(this, NavSettingActivity::class.java))
        "open_setting" -> startActivity(Intent(this, SettingActivity::class.java))
        "open_device" -> startActivity(Intent(this, UdpDeviceActivity::class.java))
        "open_logs" -> startActivity(Intent(this, LogManagerActivity::class.java))
        "open_c3_web", "open_c3_search", "open_cp_params" -> {
            val ip = (carrotManIp ?: naviSrvIp)?.takeIf { it.isNotBlank() }
                ?: getSharedPreferences("user_settings", Context.MODE_PRIVATE)
                    .getString("sr_manual_c3_ip", "")?.trim()?.takeIf { it.isNotEmpty() }
            if (ip.isNullOrBlank()) {
                Toast.makeText(this, "尚未发现 C3 IP，请先在「连接与密钥」查找设备或输入 IP", Toast.LENGTH_SHORT).show()
            } else {
                val url = when (act) {
                    "open_c3_search" -> "http://$ip:7000/search"
                    "open_cp_params" -> "http://$ip:8088/nav_params"
                    else -> "http://$ip:7000"
                }
                startActivity(Intent(this, WebViewActivity::class.java).apply {
                    putExtra("url", url)
                })
            }
        }
        "open_nav_state" -> showSrStatusDialog()
        "sdk_stop_nav" -> AmapSdkNavManager.stopNavigation(clearPlan = true)
        "sdk_recalc_nav" -> AmapSdkNavManager.recalculateRoute(this)
        "sdk_open_native_nav" -> {
            if (AmapSdkNavManager.isNavigating) {
                startActivity(Intent(this, AmapSdkNaviActivity::class.java))
            } else {
                Toast.makeText(this, "请先通过「搜地点」发起内置导航", Toast.LENGTH_SHORT).show()
            }
        }
        "sdk_toggle_voice" -> {
            AmapSdkNavManager.toggleInnerVoice(this)
        }
        "sdk_read_traffic" -> AmapSdkNavManager.readTrafficAhead()
        "close" -> showSrFullscreen(false)
    }
}

private fun MainActivity.sendCruiseSpeedStep(arg: String) {
    // CP 侧 cruise.py 只消费来自 UDP 7706 (carrotMan) 的 carrotCmd="SPEED", carrotArg="UP"|"DOWN"
    val idx = nextLaneCmdIndex()
    val payload = JSONObject().apply {
        put("carrotIndex", idx)
        put("carrotCmd", "SPEED")
        put("carrotArg", arg)
    }.toString()
    cmUdpServiceSend(payload, port = carrotManOpPort)
    Toast.makeText(this, if (arg == "UP") "巡航速度 +5" else "巡航速度 -5", Toast.LENGTH_SHORT).show()
}

private fun MainActivity.launchVoiceRecognition(): Boolean {
    val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(
            android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
            android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
        )
        putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
        putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "请说出目的地，例如：郑州东站、加油站")
        putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }
    return runCatching {
        if (intent.resolveActivity(packageManager) != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_SR_VOICE_SEARCH)
            true
        } else {
            false
        }
    }.getOrDefault(false)
}

internal fun MainActivity.deliverSrVoiceResult(spoken: String) {
    val wv = srWebView ?: return
    val quoted = JSONObject.quote(spoken)
    wv.evaluateJavascript("window.onVoiceSearchResult && window.onVoiceSearchResult($quoted)", null)
}

private fun MainActivity.launchAmapSearch(query: String) {
    val encoded = runCatching { URLEncoder.encode(query, "UTF-8") }.getOrDefault(query)
    val amapUri = Uri.parse("androidamap://poi?sourceApplication=AmapNaviSR&keywords=$encoded&dev=0")
    val autoIntent = Intent(Intent.ACTION_VIEW, amapUri).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    if (autoIntent.resolveActivity(packageManager) != null) {
        startActivity(autoIntent)
        return
    }
    val geoIntent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded")).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    if (geoIntent.resolveActivity(packageManager) != null) {
        startActivity(geoIntent)
        return
    }
    Toast.makeText(this, "未检测到高德地图，请打开高德车机版搜索：$query", Toast.LENGTH_LONG).show()
}

private fun MainActivity.buildFullSettingsJson(): JSONObject {
    val prefs = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
    val legacyHint = prefs.getBoolean("overtake_block_on_nav_lane_hint", true)
    return JSONObject().apply {
        // 自动超车
        put("app_overtake", prefs.getBoolean("app_overtake", app_overtake))
        put("app_road_overtake", prefs.getBoolean("app_road_overtake", app_road_overtake))
        put("return_to_lane", webReturnToLane)
        put("overtake_mode", prefs.getInt("overtake_mode", 2))
        put("app_lidar_self_check", prefs.getBoolean("app_lidar_self_check", true))
        put("app_thresh_follow_cp", prefs.getBoolean("app_thresh_follow_cp", true))
        put("overtake_block_on_blocked_lane", prefs.getBoolean("overtake_block_on_blocked_lane", legacyHint))
        put("overtake_block_on_suggest_lane", prefs.getBoolean("overtake_block_on_suggest_lane", legacyHint))
        put("overtake_reverse_cooldown_s", prefs.getInt("overtake_reverse_cooldown_s", 20))
        put("lidar_front_dist_mode", prefs.getInt("lidar_front_dist_mode", 0))
        put("lidar_front_dist_m", prefs.getFloat("lidar_front_dist_m", 5f).toDouble())
        put("lidar_front_time_s", prefs.getFloat("lidar_front_time_s", 1.2f).toDouble())
        put("lidar_rear_dist_mode", prefs.getInt("lidar_rear_dist_mode", 0))
        put("lidar_rear_dist_m", prefs.getFloat("lidar_rear_dist_m", 10f).toDouble())
        put("lidar_rear_time_s", prefs.getFloat("lidar_rear_time_s", 1.5f).toDouble())
        put("lidar_front_vrel_time_s", prefs.getFloat("lidar_front_vrel_time_s", 4f).toDouble())
        put("lidar_rear_vrel_time_s", prefs.getFloat("lidar_rear_vrel_time_s", 4f).toDouble())

        // 车道领航与匝道
        put("app_navi", prefs.getBoolean("app_navi", false))
        put("app_road_navi", prefs.getBoolean("app_road_navi", false))
        put("navi_v2", NaviV2Bridge.isNaviV2)
        put("navi_send_mode", NaviV2Bridge.configuredMode)
        put("navi_proto_label", NaviV2Bridge.statusLabel())
        put("nav_mode", prefs.getInt("nav_mode", 2))
        put("nav_turn",prefs.getBoolean("nav_turn",false))
        put("suggest_lane_en", prefs.getBoolean("suggest_lane_en", false))
        put("dis_lane_en", prefs.getBoolean("dis_lane_en", false))
        put("keep_left_en", prefs.getBoolean("keep_left_en", false))
        put("keep_right_en", prefs.getBoolean("keep_right_en", false))
        put("navi_speak", prefs.getBoolean("navi_speak", true))
        put("navi_speak_first", prefs.getBoolean("navi_speak_first", true))
        put("navi_blind_dec_speed", prefs.getBoolean("navi_blind_dec_speed", false))
        put("last_lane_suppress_en", prefs.getBoolean("last_lane_suppress_en", true))
        put("road_median", prefs.getBoolean("road_median", true))
        put("road_right_first", prefs.getBoolean("road_right_first", true))
        put("ramp_slowdown_en", prefs.getBoolean("ramp_slowdown_en", true))
        put("ramp_slowdown_left_fork_en", prefs.getBoolean("ramp_slowdown_left_fork_en", false))
        put("navi_min_speed", prefs.getInt("navi_min_speed", 20))
        put("atc_dist_h", prefs.getInt("atc_dist_h", 2000))
        put("atc_dist_l", prefs.getInt("atc_dist_l", 500))
        put("fork_dist_h", prefs.getInt("fork_dist_h", 80))
        put("fork_dist_l", prefs.getInt("fork_dist_l", 30))
        put("ramp_slowdown_dist_h", prefs.getInt("ramp_slowdown_dist_h", 400))
        put("ramp_slowdown_dist_l", prefs.getInt("ramp_slowdown_dist_l", 200))
        put("ramp_slowdown_speed_h", prefs.getInt("ramp_slowdown_speed_h", 60))
        put("ramp_slowdown_speed_l", prefs.getInt("ramp_slowdown_speed_l", 45))
        put("ramp_hold_time", prefs.getInt("ramp_hold_time", 6))

        // 限速、收费站与红灯辅助
        put("road_limit_offset", nRoadLimitOffset)
        put("offset_highway", prefs.getInt("offset_highway", 20))
        put("offset_road", prefs.getInt("offset_road", 15))
        put("min_speed_limit", prefs.getInt("min_speed_limit", 30))
        put("max_speed_limit", prefs.getInt("max_speed_limit", 130))
        put("road_speed_limit_kph", prefs.getInt("road_speed_limit_kph", 0))
        put("road_speed_limit_percent", prefs.getInt("road_speed_limit_percent", 0))
        put("station_dist_offset", prefs.getInt("station_dist_offset", 0))
        put("station_speed", prefs.getInt("station_speed", 0))
        put("station_keep_time", prefs.getInt("station_keep_time", 15))
        put("tunnel_dec_speed", prefs.getBoolean("tunnel_dec_speed", true))
        put("smooth_speed_limit", prefs.getBoolean("smooth_speed_limit", false))
        put("navi_traffic_assist", prefs.getBoolean("navi_traffic_assist", false))
        put("cp_traffic_assist", prefs.getBoolean("cp_traffic_assist", false))
        put("redlight_traffic_assist", prefs.getBoolean("redlight_traffic_assist", false))
        put("red_light_min_speed_limit", prefs.getInt("red_light_min_speed_limit", 1))
        put("cp_min_speed_limit", prefs.getInt("cp_min_speed_limit", 20))
        put("navi_traffic_assist_time", prefs.getInt("navi_traffic_assist_time", 10))
        put("vision_lane_mode", prefs.getInt("vision_lane_mode", 1))

        // 画面 / 日志 / 语音
        put("sr_theme_mode", prefs.getString("sr_theme_mode", "auto") ?: "auto")
        put("app_speak", prefs.getBoolean("app_speak", false))
        put("app_log", prefs.getBoolean("app_log", true))
        put("drive_log_en", prefs.getBoolean("drive_log_en", true))
        put("lane_detect", prefs.getBoolean("lane_detect", true))
        put("lane_color", prefs.getBoolean("lane_color", true))
        put("lane_type_publish_en", prefs.getBoolean("lane_type_publish_en", true))

        // 连接与高德 Key（仅保留唯一 Android 平台 SDK Key）
        val sdkPrefs = AmapSdkConfig.readRoutePrefs(this@buildFullSettingsJson)
        put("c3_ip", carrotManIp ?: naviSrvIp ?: "")
        put("c3_connected", NaviV2Bridge.isCompactConnected())
        put("amap_android_key", AmapSdkConfig.readApiKey(this@buildFullSettingsJson))
        put("amap_android_pkg", this@buildFullSettingsJson.packageName)
        put("amap_android_sha1", AmapSdkConfig.signingSha1(this@buildFullSettingsJson))
        put("amap_sdk_avoid_congestion", sdkPrefs.avoidCongestion)
        put("amap_sdk_avoid_highway", sdkPrefs.avoidHighway)
        put("amap_sdk_avoid_cost", sdkPrefs.avoidCost)
        put("amap_sdk_prioritise_highway", sdkPrefs.prioritiseHighway)
        put("amap_sdk_inner_voice", sdkPrefs.innerVoiceEnabled)
        put("amap_sdk_emulator_speed", sdkPrefs.emulatorSpeedKph)
        put("amap_sdk_broadcast_mode", sdkPrefs.broadcastMode)
        put("amap_sdk_camera_broadcast", sdkPrefs.cameraBroadcast)
        put("amap_sdk_traffic_broadcast", sdkPrefs.trafficBroadcast)
        put("amap_sdk_traffic_signal", sdkPrefs.trafficSignalEnabled)
        put("amap_sdk_multi_route", sdkPrefs.multiRouteNavi)
        put("amap_sdk_navi_view_mode", sdkPrefs.naviViewMode)
        put("amap_sdk_auto_zoom", sdkPrefs.autoChangeZoom)
        put("amap_sdk_real_cross", sdkPrefs.realCrossShow)
        put("amap_sdk_camera_bubble", sdkPrefs.cameraBubbleShow)
        put("amap_sdk_traffic_layer", sdkPrefs.trafficLayerEnabled)
        put("amap_sdk_night_mode", sdkPrefs.nightMode)
        put("amap_sdk_screen_bright", sdkPrefs.screenAlwaysBright)

        // 模拟导航状态与版本信息
        val (verName, verCode) = OtaUpdateManager.localVersionInfo(this@buildFullSettingsJson)
        put("app_version", verName)
        put("app_version_code", verCode)
        put("sim_running", SrNavSimulator.running)
        put("sim_mode", SrNavSimulator.mode)
        put("sim_stage", SrNavSimulator.stageLabel)
        put("is_highway", bHighWay)
    }
}

private fun MainActivity.applySingleSetting(key: String, raw: String) {
    val prefs = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
    val ed = prefs.edit()
    fun asBool() = raw == "1" || raw.equals("true", ignoreCase = true)
    fun asInt(def: Int) = raw.toIntOrNull() ?: def
    fun asFloat(def: Float) = raw.toFloatOrNull() ?: def

    when (key) {
        "app_overtake" -> {
            val v = asBool()
            OvertakeWebSettings.saveAutoSwitch(this, highway = true, value = v)
            if (!v) OvertakeWebSettings.saveReturnSwitch(this, false)
            return
        }
        "app_road_overtake" -> {
            OvertakeWebSettings.saveAutoSwitch(this, highway = false, value = asBool())
            return
        }
        "return_to_lane" -> {
            OvertakeWebSettings.saveReturnSwitch(this, asBool())
            return
        }
        "navi_send_mode" -> {
            val m = asInt(NaviV2Bridge.MODE_AUTO).coerceIn(NaviV2Bridge.MODE_LEGACY, NaviV2Bridge.MODE_AUTO)
            NaviV2Bridge.setMode(this, m)
            if (m != NaviV2Bridge.MODE_LEGACY) {
                (carrotManIp ?: naviSrvIp)?.takeIf { it.isNotBlank() }?.let { NaviV2Bridge.start(it) }
            }
            return
        }
        "navi_v2" -> {
            val enableV2 = asBool()
            NaviV2Bridge.setMode(this, if (enableV2) NaviV2Bridge.MODE_NAVI_V2 else NaviV2Bridge.MODE_LEGACY)
            if (enableV2) {
                (carrotManIp ?: naviSrvIp)?.takeIf { it.isNotBlank() }?.let { NaviV2Bridge.start(it) }
            }
            return
        }
        "road_limit_offset" -> {
            val v = asInt(0).coerceIn(-60, 60)
            nRoadLimitOffset = v
            bRoadLimitIncDec = (v != 0)
            runOnUiThread { refreshRoadLimitBtnUi() }
            return
        }
        "sr_theme_mode" -> {
            val mode = when (raw.trim().lowercase()) {
                "day", "night", "auto" -> raw.trim().lowercase()
                else -> "auto"
            }
            ed.putString("sr_theme_mode", mode)
        }
        "amap_android_key" -> {
            AmapSdkConfig.saveApiKey(this, raw.trim())
            if (raw.isNotBlank()) runOnUiThread {
                AmapSdkNavManager.ensureInitialized(this, forceReload = true, silent = false)
            }
            return
        }
        "amap_sdk_avoid_congestion", "amap_sdk_avoid_highway", "amap_sdk_avoid_cost",
        "amap_sdk_prioritise_highway", "amap_sdk_inner_voice", "amap_sdk_emulator_speed",
        "amap_sdk_broadcast_mode", "amap_sdk_camera_broadcast", "amap_sdk_traffic_broadcast",
        "amap_sdk_traffic_signal", "amap_sdk_multi_route", "amap_sdk_navi_view_mode",
        "amap_sdk_auto_zoom", "amap_sdk_real_cross", "amap_sdk_camera_bubble",
        "amap_sdk_traffic_layer", "amap_sdk_night_mode", "amap_sdk_screen_bright" -> {
            val cur = AmapSdkConfig.readRoutePrefs(this)
            val strategyKey = key in setOf(
                "amap_sdk_avoid_congestion", "amap_sdk_avoid_highway",
                "amap_sdk_avoid_cost", "amap_sdk_prioritise_highway",
            )
            val next = when (key) {
                "amap_sdk_avoid_congestion" -> cur.copy(avoidCongestion = asBool())
                "amap_sdk_avoid_highway" -> cur.copy(avoidHighway = asBool(), prioritiseHighway = if (asBool()) false else cur.prioritiseHighway)
                "amap_sdk_avoid_cost" -> cur.copy(avoidCost = asBool())
                "amap_sdk_prioritise_highway" -> cur.copy(prioritiseHighway = asBool(), avoidHighway = if (asBool()) false else cur.avoidHighway)
                "amap_sdk_inner_voice" -> cur.copy(innerVoiceEnabled = asBool())
                "amap_sdk_emulator_speed" -> cur.copy(emulatorSpeedKph = asInt(75).coerceIn(30, 120))
                "amap_sdk_broadcast_mode" -> {
                    val m = asInt(2).coerceIn(1, 3)
                    cur.copy(broadcastMode = m, innerVoiceEnabled = m != 3)
                }
                "amap_sdk_camera_broadcast" -> cur.copy(cameraBroadcast = asBool())
                "amap_sdk_traffic_broadcast" -> cur.copy(trafficBroadcast = asBool())
                "amap_sdk_traffic_signal" -> cur.copy(trafficSignalEnabled = asBool())
                "amap_sdk_multi_route" -> cur.copy(multiRouteNavi = asBool())
                "amap_sdk_navi_view_mode" -> cur.copy(naviViewMode = asInt(0).coerceIn(0, 1))
                "amap_sdk_auto_zoom" -> cur.copy(autoChangeZoom = asBool())
                "amap_sdk_real_cross" -> cur.copy(realCrossShow = asBool())
                "amap_sdk_camera_bubble" -> cur.copy(cameraBubbleShow = asBool())
                "amap_sdk_traffic_layer" -> cur.copy(trafficLayerEnabled = asBool())
                "amap_sdk_night_mode" -> cur.copy(nightMode = asInt(0).coerceIn(0, 2))
                "amap_sdk_screen_bright" -> cur.copy(screenAlwaysBright = asBool())
                else -> cur
            }
            AmapSdkNavManager.updateRoutePrefs(this, next, recalcIfActive = strategyKey)
            return
        }
        "lidar_front_dist_mode", "lidar_rear_dist_mode" -> ed.putInt(key, asInt(0).coerceIn(0, 1))
        "lidar_front_dist_m" -> ed.putFloat(key, asFloat(5f).coerceIn(1f, 50f))
        "lidar_front_time_s" -> ed.putFloat(key, asFloat(1.2f).coerceIn(0.2f, 5f))
        "lidar_rear_dist_m" -> ed.putFloat(key, asFloat(10f).coerceIn(1f, 50f))
        "lidar_rear_time_s" -> ed.putFloat(key, asFloat(1.5f).coerceIn(0.2f, 5f))
        "lidar_front_vrel_time_s" -> ed.putFloat(key, asFloat(4f).coerceIn(0f, 8f))
        "lidar_rear_vrel_time_s" -> ed.putFloat(key, asFloat(4f).coerceIn(0f, 8f))
        "overtake_mode", "nav_mode", "vision_lane_mode" -> ed.putInt(key, asInt(2).coerceIn(1, 3))
        "overtake_reverse_cooldown_s" -> ed.putInt(key, asInt(20).coerceIn(0, 120))
        "navi_min_speed" -> ed.putInt(key, asInt(20).coerceIn(0, 120))
        "atc_dist_h" -> ed.putInt(key, asInt(2000).coerceIn(200, 10000))
        "atc_dist_l" -> ed.putInt(key, asInt(500).coerceIn(100, 5000))
        "fork_dist_h" -> ed.putInt(key, asInt(80).coerceIn(20, 500))
        "fork_dist_l" -> ed.putInt(key, asInt(30).coerceIn(10, 300))
        "ramp_slowdown_dist_h" -> ed.putInt(key, asInt(400).coerceIn(100, 1500))
        "ramp_slowdown_dist_l" -> ed.putInt(key, asInt(200).coerceIn(50, 800))
        "ramp_slowdown_speed_h" -> ed.putInt(key, asInt(60).coerceIn(30, 110))
        "ramp_slowdown_speed_l" -> ed.putInt(key, asInt(45).coerceIn(20, 90))
        "ramp_hold_time" -> ed.putInt(key, asInt(6).coerceIn(0, 30))
        "offset_highway" -> ed.putInt(key, asInt(20).coerceIn(-30, 60))
        "offset_road" -> ed.putInt(key, asInt(15).coerceIn(-30, 60))
        "min_speed_limit" -> ed.putInt(key, asInt(30).coerceIn(10, 80))
        "max_speed_limit" -> ed.putInt(key, asInt(130).coerceIn(60, 150))
        "road_speed_limit_kph" -> ed.putInt(key, asInt(0).coerceIn(0, 40))
        "road_speed_limit_percent" -> ed.putInt(key, asInt(0).coerceIn(-30, 50))
        "station_dist_offset" -> ed.putInt(key, asInt(0).coerceIn(0, 500))
        "station_speed" -> ed.putInt(key, asInt(0).coerceIn(0, 60))
        "station_keep_time" -> ed.putInt(key, asInt(15).coerceIn(0, 60))
        "red_light_min_speed_limit" -> ed.putInt(key, asInt(1).coerceIn(0, 30))
        "cp_min_speed_limit" -> ed.putInt(key, asInt(20).coerceIn(0, 40))
        "navi_traffic_assist_time" -> ed.putInt(key, asInt(10).coerceIn(3, 60))
        "last_lane_suppress_en" -> {
            val v = asBool()
            ed.putBoolean(key, v)
            last_lane_suppress_en = v
        }
        "drive_log_en" -> {
            val v = asBool()
            ed.putBoolean(key, v)
            drive_log_en = v
        }
        else -> ed.putBoolean(key, asBool())
    }
    ed.apply()
}

private fun readTailLines(file: File, maxLines: Int, maxBytes: Long = 65_536L): List<String> {
    val len = file.length()
    if (len <= 0L) return emptyList()
    val start = (len - maxBytes).coerceAtLeast(0L)
    val buf = ByteArray((len - start).toInt())
    java.io.RandomAccessFile(file, "r").use { raf ->
        raf.seek(start)
        raf.readFully(buf)
    }
    var text = String(buf, Charsets.UTF_8)
    if (start > 0L) {
        val nl = text.indexOf('\n')
        if (nl >= 0) text = text.substring(nl + 1)
    }
    val lines = text.lines()
    val trimmed = if (lines.isNotEmpty() && lines.last().isEmpty()) lines.dropLast(1) else lines
    return trimmed.takeLast(maxLines)
}

private fun MainActivity.buildFullDiagnosticsJson(): JSONObject {
    val op = opStateManager.state
    val sr = SrStateAssembler.latestDisplay ?: SrStateAssembler.buildSrJson(this)
    val ego = sr.optJSONObject("ego") ?: JSONObject()
    val nav = sr.optJSONObject("nav") ?: JSONObject()
    val cars = sr.optJSONArray("cars") ?: JSONArray()

    // 读取最新行车日志文件尾部 15 行（轻量快速，供 1.5s 自动刷新展示）
    val recentLogs = JSONArray()
    runCatching {
        val logDir = File(getExternalFilesDir(null), "logs")
        val latest = logDir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
        if (latest != null) {
            readTailLines(latest, 15).forEach { recentLogs.put(it) }
        }
    }

    val (verName, verCode) = OtaUpdateManager.localVersionInfo(this)
    val rt = Runtime.getRuntime()
    val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
    val maxMb = rt.maxMemory() / (1024 * 1024)
    val gpuModels = listOf(
        "LANE:${if (SrGpu.isReady(SrGpu.Model.LANE)) "CL" else "CPU"}",
        "VEH:${if (SrGpu.isReady(SrGpu.Model.VEHICLE)) "CL" else "CPU"}",
        "CONE:${if (SrGpu.isReady(SrGpu.Model.CONE)) "CL" else "OFF"}",
        "LSTR:${if (SrGpu.isReady(SrGpu.Model.LSTR)) "CL" else "CPU"}",
    ).joinToString(" ")
    val tierNames = arrayOf("全速(T0)", "均衡4模型(T1)", "省算力(T2)", "保底虚实线(T3)")
    val tierLabel = tierNames.getOrElse(SrVision.localTier) { "T${SrVision.localTier}" }
    val offloadLabel = when {
        SrVision.isRemoteLaneActive() -> "C3分担虚实线"
        SrVision.wantC3Lane() -> "请求C3分担中"
        else -> "本机独立跑满"
    }
    fun laneCn(t: Int) = when (t) { 1 -> "实"; 0 -> "虚"; else -> "无" }
    val laneStateStr = "左:${laneCn(left_lane_type)} 右:${laneCn(right_lane_type)} (${if (laneTypeFresh()) "有效" else "超时"})"

    return JSONObject().apply {
        put("appVersion", "V$verName (build $verCode)")
        put("deviceModel", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE}")
        put("memInfo", "${usedMb}/${maxMb}MB")
        put("thermalLevel", SrBoxThermal.level)
        put("gpuModels", gpuModels)
        put("visionTier", "$tierLabel · $offloadLabel")
        put("laneLineState", laneStateStr)
        put("amapKeySet", AmapSdkConfig.readApiKey(this@buildFullDiagnosticsJson).isNotBlank())
        put("c3Ip", carrotManIp ?: naviSrvIp ?: "未发现")
        put("compactConnected", NaviV2Bridge.isCompactConnected())
        put("hz", sr.optDouble("hz", 0.0))
        put("source", sr.optString("source", "idle"))
        put("protocol", if (NaviV2Bridge.isNaviV2) "Navi v2 (7714)" else "经典协议 (7706)")
        put("vKph", ego.optDouble("vKph", 0.0))
        put("cruiseKph", ego.optDouble("cruiseKph", 0.0))
        put("limitKph", ego.optDouble("limitKph", 0.0))
        put("cruiseMode", ego.optString("cruiseMode", "standby"))
        put("latActive", ego.optBoolean("latActive", false))
        put("longActive", ego.optBoolean("longActive", false))
        put("gear", ego.optString("gear", "-"))
        put("laneCount", sr.optInt("laneCount", 0))
        put("egoLaneIdx", sr.optInt("egoLaneIdx", 0) + 1)
        put("laneDebug", SrLaneStabilizer.debugSummary())
        val diagram=AmapSdkNavManager.srLaneDiagram()
        val recommended=diagram?.let { lanes ->
            (0 until lanes.validCount).filter { !AmapSdkNavManager.srHighlight(lanes,it).isNullOrBlank() }
                .joinToString("/") { (it+1).toString() }
        }.orEmpty()
        val gate=when {
            naviDataTimeout -> "导航数据超时"
            !op.engaged -> "C3 未接管"
            !op.lidar_l || !op.lidar_r -> "雷达未齐"
            !(if(bHighWay) app_navi else app_road_navi) -> "当前道路领航关闭"
            app_navi_valid==0 -> "低于领航速度"
            app_navi_valid<0 -> "领航未生效"
            else -> "基础条件通过"
        }
        put("laneStatus",listOf(
            if(diagram==null)"无 SDK 车道图" else "推荐车道 "+recommended.ifEmpty{"未提供"},
            if(suggest_lane_en)"跟随推荐开" else "跟随推荐关",
            if(nav_turn)"转弯打灯开" else "转弯打灯关", gate,
            "最近请求",srLaneRequest,UdpService.lastLaneUdp,srLightRequest,UdpService.lastLightUdp
        ).joinToString(" · "))
        put("navLaneCount", navLane.validCount)
        put("visLaneCount", vLaneResult.laneCnt)
        put("carCount", cars.length())
        put("lidarL", op.lidar_l)
        put("lidarR", op.lidar_r)
        put("navActive", nav.optBoolean("active", false))
        put("navRoad", nav.optString("curRoad", "-"))
        put("navNext", nav.optString("road", "-"))
        put("navDistM", nav.optInt("distM", 0))
        put("overtakeStage", overtakeDebugStage.ifEmpty { "待机" })
        put("overtakeDecision", overtakeDebugDecision.ifEmpty { "-" })
        put("overtakeReason", overtakeLastReason.ifEmpty { "-" })
        put("simRunning", SrNavSimulator.running)
        put("simStage", SrNavSimulator.stageLabel)
        put("recentLogs", recentLogs)
    }
}

private fun scrubSensitiveKey(text: String): String =
    text.replace(Regex("""\b[0-9a-fA-F]{32}\b"""), "***KEY***")

private fun MainActivity.buildBugReportText(): String {
    val d = buildFullDiagnosticsJson()
    val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())
    val keyFilter = Regex("SrGpu|SrVision|LaneLine|AmapAlert|CpNet|NaviV2|OtaUpdate|AndroidRuntime|FATAL|Exception|Error", RegexOption.IGNORE_CASE)
    val sysLines = runCatching {
        val pid = android.os.Process.myPid()
        val p = ProcessBuilder("logcat", "-d", "-t", "120", "--pid=$pid", "-v", "time").redirectErrorStream(true).start()
        val raw = p.inputStream.bufferedReader().use { it.readLines() }
        p.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        raw.filter { keyFilter.containsMatchIn(it) }.takeLast(25)
    }.getOrDefault(emptyList())

    val driveLines = runCatching {
        val logDir = File(getExternalFilesDir(null), "logs")
        val latest = logDir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
        if (latest != null) readTailLines(latest, 20) else emptyList()
    }.getOrDefault(emptyList())

    val rawReport = buildString {
        appendLine("【AmapNavi SR 诊断报告】$ts")
        appendLine("版本: ${d.optString("appVersion")} | 平台: Android")
        appendLine("设备: ${d.optString("deviceModel")} | 内存: ${d.optString("memInfo")} | 温控级别: ${d.optInt("thermalLevel")}")
        appendLine("C3连接: IP=${d.optString("c3Ip")} | WS7000=${if (d.optBoolean("compactConnected")) "在线" else "离线"} (${d.optDouble("hz").toInt()}Hz) | 协议=${d.optString("protocol")}")
        appendLine("车辆: 速度=${d.optDouble("vKph").toInt()} 巡航=${d.optDouble("cruiseKph").toInt()} 限速=${d.optDouble("limitKph").toInt()} 挡位=${d.optString("gear")} 模式=${d.optString("cruiseMode")} 雷达=L:${d.optBoolean("lidarL")}/R:${d.optBoolean("lidarR")}")
        appendLine("前视4模型: ${d.optString("gpuModels")} | 档位: ${d.optString("visionTier")} | 虚实线: ${d.optString("laneLineState")}")
        appendLine("导航: Key=${if (d.optBoolean("amapKeySet")) "已配" else "未配"} | 状态=${if (d.optBoolean("navActive")) "导航中" else "巡航"} | 道路=${d.optString("navRoad")} -> ${d.optString("navNext")} (${d.optInt("navDistM")}m)")
        appendLine("车道: 第${d.optInt("egoLaneIdx")}/${d.optInt("laneCount")}道 | 溯源=${d.optString("laneDebug")}")
        appendLine("领航门控: ${d.optString("laneStatus")}")
        appendLine("超车: ${d.optString("overtakeStage")} -> ${d.optString("overtakeDecision")} | 原因=${d.optString("overtakeReason")}")
        if (sysLines.isNotEmpty()) {
            appendLine("--- 关键运行日志 (logcat) ---")
            sysLines.forEach { appendLine(it) }
        }
        if (driveLines.isNotEmpty()) {
            appendLine("--- 最近行车日志 ---")
            driveLines.forEach { appendLine(it) }
        }
    }
    return scrubSensitiveKey(rawReport).take(4500)
}

private fun MainActivity.showSrStatusDialog() {
    val op = opStateManager.state
    val msg = buildString {
        append("C3 IP: ").append(carrotManIp ?: naviSrvIp ?: "未连接").append('\n')
        append("C3 :7000 遥测: ").append(if (NaviV2Bridge.isCompactConnected()) "已连接" else "等待连接").append('\n')
        append("导航协议: ").append(if (NaviV2Bridge.isNaviV2) "Navi v2 (7714)" else "经典协议 (7706)").append('\n')
        append("高德广播: ").append(if (!naviDataTimeout) "在线" else "无信号").append('\n')
        append("道路: ").append(naviState.szPosRoadName ?: "-").append(" (").append(if (bHighWay) "高速" else "公路").append(")\n")
        append("激光雷达: 左=").append(if (op.lidar_l) "在线" else "离线")
            .append(" / 右=").append(if (op.lidar_r) "在线" else "离线").append('\n')
        append("超车状态: 高速=").append(if (app_overtake) "开" else "关")
            .append(" 公路=").append(if (app_road_overtake) "开" else "关")
            .append(" 返回=").append(if (webReturnToLane) "开" else "关").append('\n')
        append("超车阶段: ").append(overtakeDebugStage.ifEmpty { "-" })
            .append(" → ").append(overtakeDebugDecision.ifEmpty { "-" })
    }
    AlertDialog.Builder(this)
        .setTitle("SR 融合与导航诊断")
        .setMessage(msg)
        .setPositiveButton("确定", null)
        .setNeutralButton("刷新地图") { _, _ -> loadSrHtml() }
        .show()
}
