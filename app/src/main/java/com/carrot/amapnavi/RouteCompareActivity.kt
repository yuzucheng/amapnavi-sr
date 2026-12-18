package com.carrot.amapnavi

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import androidx.lifecycle.lifecycleScope
import com.carrot.amapnavi.cpv2.AmapStaticMapClient
import com.carrot.amapnavi.cpv2.AmapWebRouteClient
import com.carrot.amapnavi.cpv2.CoordinateConverter
import com.carrot.amapnavi.cpv2.PhoneFix
import com.carrot.amapnavi.cpv2.PhoneLocationClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot

/**
 * 导航式显示页：真实底图 + Web API 规划路线 + 当前车辆位置 + GPS 已行驶轨迹。
 *
 * 不做任何自动「是否一致」的判定 —— 由使用者把这个界面和车机版导航界面目视对照。
 *
 * 两种底图模式：
 *  1. 填了「Web端(JS API) Key」→ 高德 JS API 2.0 矢量地图：三角车标、车头朝上、实时跟随；
 *     加载失败 / 超时自动降级到静态地图，不会白屏。
 *  2. 没填 JS Key → 高德静态地图（复用 Web 服务 Key），再失败则退化到纯 Canvas 画布。
 */
class RouteCompareActivity : AppCompatActivity() {

    private lateinit var mapImage: ImageView
    private lateinit var mapCanvas: RouteCompareView
    private lateinit var webMap: WebView
    private lateinit var tvHead: TextView
    private lateinit var tvDetail: TextView
    private lateinit var btnFit: Button
    private lateinit var btnOrientation: Button
    private var refreshJob: Job? = null

    private var zoom = 15
    private var autoFit = false
    // JS 矢量地图默认车头朝上（上路有 bearing 后生效）；静态地图没有旋转能力
    private var northUp = false
    private var lastRenderedVersion = -1
    private var lastRouteGeneration = Long.MIN_VALUE
    private var lastZoom = zoom
    private var lastAutoFit = autoFit
    private var lastCenterLat = 0.0
    private var lastCenterLon = 0.0
    private var forceOnce = true
    private var mapWidthPx = 0
    private var mapHeightPx = 0

    // JS 矢量地图运行时状态
    private var jsKey = ""
    private var jsSecurity = ""
    private var jsBaseUrl = JsMapConfig.DEFAULT_BASE_URL
    private var jsEnabled = false
    private var jsLoadAtMs = 0L
    private var jsFallbackReason = ""
    private var webViewCreated = false
    @Volatile private var jsReady = false
    @Volatile private var jsError = ""
    @Volatile private var lastNavKey = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_route_compare)

        mapImage = findViewById(R.id.ivRcMap)
        mapCanvas = findViewById(R.id.routeCompareView)
        webMap = findViewById(R.id.wvRcMap)
        tvHead = findViewById(R.id.tvRcHead)
        tvDetail = findViewById(R.id.tvRcDetail)
        btnFit = findViewById(R.id.btnRcFit)
        btnOrientation = findViewById(R.id.btnRcOrientation)

        val cfg = JsMapConfig.read(this)
        jsKey = cfg.key
        jsSecurity = cfg.securityCode
        jsBaseUrl = cfg.baseUrl
        jsEnabled = jsKey.isNotEmpty()

        findViewById<Button>(R.id.btnRcClose).setOnClickListener { finish() }
        btnOrientation.setOnClickListener {
            northUp = !northUp
            // 按钮显示的是「点一下会变成什么」
            btnOrientation.text = if (northUp) "车头朝上" else "北向上"
            lastNavKey = ""
        }
        btnFit.setOnClickListener {
            autoFit = !autoFit
            btnFit.text = if (autoFit) "跟随" else "全览"
            forceOnce = true
            lastNavKey = ""
        }
        findViewById<Button>(R.id.btnRcZoomIn).setOnClickListener { changeZoom(1) }
        findViewById<Button>(R.id.btnRcZoomOut).setOnClickListener { changeZoom(-1) }
        findViewById<Button>(R.id.btnRcClearTrack).setOnClickListener {
            PhoneLocationClient.clearTrack()
            forceOnce = true
            lastNavKey = ""
        }
        findViewById<Button>(R.id.btnRcRefresh).setOnClickListener {
            if (jsEnabled) loadJsHtml() else forceOnce = true
        }

        // 顶部/底部文字条会盖住降级画布，把实际高度传给它避开图例与比例尺
        val top = findViewById<View>(R.id.rcTopBar)
        val bottom = findViewById<View>(R.id.rcBottomBar)
        findViewById<View>(R.id.rcRoot).doOnLayout { root ->
            mapCanvas.topInsetPx = top.height.toFloat()
            mapCanvas.bottomInsetPx = bottom.height.toFloat()
            mapWidthPx = root.width
            mapHeightPx = root.height
            // 布局完成才有真实宽高，强制按屏幕比例重取一张底图
            forceOnce = true
        }

        if (jsEnabled) {
            Log.i(TAG, "js map enabled base=$jsBaseUrl keyLen=${jsKey.length}")
            initJsMap()
        } else {
            webMap.visibility = View.GONE
            btnOrientation.visibility = View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        forceOnce = true
        lastNavKey = ""
        if (webViewCreated) runCatching { webMap.onResume() }
        startRefresh()
    }

    override fun onPause() {
        refreshJob?.cancel()
        refreshJob = null
        if (webViewCreated) runCatching { webMap.onPause() }
        super.onPause()
    }

    override fun onDestroy() {
        if (webViewCreated) {
            runCatching {
                webMap.stopLoading()
                webMap.removeAllViews()
                webMap.destroy()
            }
        }
        super.onDestroy()
    }

    private fun changeZoom(delta: Int) {
        if (jsEnabled) {
            webMap.evaluateJavascript("window.navZoom($delta)", null)
            autoFit = false
            btnFit.text = "全览"
            lastNavKey = ""
        } else {
            zoom = (zoom + delta).coerceIn(10, 17)
            autoFit = false
            btnFit.text = "全览"
            forceOnce = true
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun initJsMap() {
        webViewCreated = true
        webMap.visibility = View.VISIBLE
        mapImage.visibility = View.GONE
        mapCanvas.visibility = View.GONE
        btnOrientation.visibility = View.VISIBLE
        btnOrientation.text = if (northUp) "车头朝上" else "北向上"

        webMap.settings.apply {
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
        webMap.webChromeClient = WebChromeClient()
        webMap.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) { lastNavKey = "" }
        }
        // JS → Kotlin 的就绪/错误信号：比 WebViewClient.onPageFinished 更可靠，
        // 因为 AMap 脚本可能加载成功但 Key 校验失败，页面仍会 onPageFinished。
        webMap.addJavascriptInterface(object : Any() {
            @JavascriptInterface
            fun onNavReady() {
                jsReady = true
                lastNavKey = ""
                Log.i(TAG, "js map ready")
            }

            @JavascriptInterface
            fun onNavError(msg: String?) {
                jsError = msg.orEmpty()
                Log.w(TAG, "js map error: $jsError")
            }
        }, "NavBridge")
        loadJsHtml()
    }

    private fun loadJsHtml() {
        jsReady = false
        jsError = ""
        jsLoadAtMs = System.currentTimeMillis()
        lastNavKey = ""
        val html = runCatching {
            assets.open("route_map.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                .replace("__JS_KEY__", jsKey)
                .replace("__SECURITY_CODE__", jsSecurity)
        }.getOrElse {
            jsError = "读取 route_map.html 失败: ${it.message}"
            fallbackToStatic()
            return
        }
        // 固定 https 基址：file:// 的 referer 一定过不了 JS API Key 的域名白名单
        webMap.loadDataWithBaseURL(jsBaseUrl, html, "text/html", "UTF-8", null)
    }

    /** JS 地图不可用时退回原来的静态地图链路，保证界面永远有东西可看。 */
    private fun fallbackToStatic() {
        jsEnabled = false
        jsFallbackReason = jsError.ifEmpty {
            "JS 地图 ${JS_READY_TIMEOUT_MS / 1000}s 未就绪（检查 Key / 安全密钥 / 域名 / 网络）"
        }
        Log.w(TAG, "fallback to static map: $jsFallbackReason")
        jsError = ""
        webMap.visibility = View.GONE
        btnOrientation.visibility = View.GONE
        runCatching { webMap.stopLoading() }
        forceOnce = true
    }

    private fun startRefresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = lifecycleScope.launch {
            while (isActive) {
                refresh()
                delay(250L)
            }
        }
    }

    private fun refresh() {
        val route = AmapWebRouteClient.displaySnapshot()
        val track = PhoneLocationClient.trackSnapshot()
        val fix = PhoneLocationClient.latest()
        val guide = RouteCompareState.guide
        val now = System.currentTimeMillis()

        // 手机 GPS 是 WGS-84；高德地图是 GCJ-02，必须转换后再上传。
        // carGcj 只表示真实车位置；没有定位时地图中心可以退到路线起点，但绝不画假车标。
        val carGcj = fix?.let {
            CoordinateConverter.wgs84ToGcj02(it.latitude, it.longitude)
        } ?: PhoneLocationClient.latestLooseGcj() ?: guide?.let { g ->
            if (g.carLatGcj != null && g.carLonGcj != null) g.carLatGcj to g.carLonGcj else null
        }

        val trackGcj = track.map { CoordinateConverter.wgs84ToGcj02(it.lat, it.lon) }
        val destGcj = route?.destGcj ?: guide?.let { g ->
            if (g.destLatGcj != null && g.destLonGcj != null) g.destLatGcj to g.destLonGcj else null
        }
        val centerGcj = carGcj ?: route?.polylineGcj?.firstOrNull() ?: destGcj

        val key = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
            .getString(AmapWebRouteClient.PREF_API_KEY, "")?.trim().orEmpty()

        if (jsEnabled) {
            if (!jsReady && now - jsLoadAtMs > JS_READY_TIMEOUT_MS) fallbackToStatic()
            if (jsEnabled) {
                pushNav(route, track, fix, guide, carGcj, trackGcj, destGcj)
                tvHead.text = "导航显示 | JS 地图 ${if (jsReady) "就绪" else "加载中"} | " +
                    "${if (northUp) "北向上" else "车头朝上"} | " +
                    "API ${route?.polylineGcj?.size ?: 0} 点 | 轨迹 ${track.size} 点"
                tvDetail.text = buildDetail(route, track, fix, guide, key, now)
                return
            }
        }

        val centerLat = centerGcj?.first ?: 0.0
        val centerLon = centerGcj?.second ?: 0.0

        // 用根布局的真实宽高：ImageView 初始是 gone，width 恒为 0，
        // 拿它做条件会让静态地图永远不发请求，只剩降级网格画布
        if (centerGcj != null && mapWidthPx > 0 && mapHeightPx > 0) {
            val params = AmapStaticMapClient.Params(
                key = key,
                centerLon = centerLon,
                centerLat = centerLat,
                zoom = zoom,
                autoFit = autoFit,
                viewWidthPx = mapWidthPx,
                viewHeightPx = mapHeightPx,
                routeGcj = route?.polylineGcj ?: emptyList(),
                trackGcj = trackGcj,
                carGcj = carGcj,
                destGcj = destGcj,
            )
            val gen = route?.generation ?: -1L
            val structural = forceOnce || gen != lastRouteGeneration ||
                zoom != lastZoom || autoFit != lastAutoFit
            val movedM = hypot(
                (centerLat - lastCenterLat) * 111320.0,
                (centerLon - lastCenterLon) * 111320.0 *
                    cos(Math.toRadians((centerLat + lastCenterLat) / 2.0)),
            )
            val lastReq = AmapStaticMapClient.lastRequestMs
            val due = now - lastReq > 20_000L
            if (structural || (movedM > 60.0 && now - lastReq > 12_000L) || due) {
                AmapStaticMapClient.request(params, force = structural)
                lastRouteGeneration = gen
                lastZoom = zoom
                lastAutoFit = autoFit
                lastCenterLat = centerLat
                lastCenterLon = centerLon
                forceOnce = false
            }
        }

        val bmp = AmapStaticMapClient.bitmap
        val ver = AmapStaticMapClient.version
        if (bmp != null) {
            if (ver != lastRenderedVersion) {
                mapImage.setImageBitmap(bmp)
                lastRenderedVersion = ver
            }
            mapImage.visibility = View.VISIBLE
            mapCanvas.visibility = View.GONE
        } else {
            mapImage.visibility = View.GONE
            mapCanvas.visibility = View.VISIBLE
            mapCanvas.render(route, track, fix, guide)
        }

        tvHead.text = "导航显示 | 底图 ${AmapStaticMapClient.status} | " +
            "zoom ${if (autoFit) "自动" else zoom} | " +
            "API ${route?.polylineGcj?.size ?: 0} 点 | 轨迹 ${track.size} 点"
        tvDetail.text = buildDetail(route, track, fix, guide, key, now)
    }

    /** 数据签名不变就不重复 evaluateJavascript，静止时几乎零开销。 */
    private fun pushNav(
        route: RouteDisplay?,
        track: List<TrackPoint>,
        fix: PhoneFix?,
        guide: GuideSnapshot?,
        carGcj: Pair<Double, Double>?,
        trackGcj: List<Pair<Double, Double>>,
        destGcj: Pair<Double, Double>?,
    ) {
        if (!jsReady) return
        val heading = fix?.headingDeg
            ?: PhoneLocationClient.latestLoose()?.headingDeg
            ?: guide?.carHeadingDeg?.toDouble()
            ?: 0.0
        val carText = carGcj?.let { String.format(Locale.US, "%.6f,%.6f", it.first, it.second) } ?: "-"
        val destText = destGcj?.let { String.format(Locale.US, "%.6f,%.6f", it.first, it.second) } ?: "-"
        val sig = "${route?.generation ?: -1L}|${track.size}|$carText|$destText|" +
            "${heading.toInt()}|$northUp|$autoFit"
        if (sig == lastNavKey) return
        lastNavKey = sig

        val d = JSONObject().apply {
            put("route", toLngLatArray(route?.polylineGcj ?: emptyList()))
            put("track", toLngLatArray(trackGcj))
            put("car", pointArray(carGcj))
            put("dest", pointArray(destGcj))
            put("heading", heading)
            put("northUp", northUp)
            put("fit", autoFit)
            put("hint", "")
        }
        webMap.evaluateJavascript("window.updateNav($d)", null)
    }

    /** (lat, lon) → JS API 需要的 [lng, lat]。 */
    private fun toLngLatArray(points: List<Pair<Double, Double>>): JSONArray = JSONArray().apply {
        points.forEach { (lat, lon) -> put(JSONArray().apply { put(lon); put(lat) }) }
    }

    private fun pointArray(p: Pair<Double, Double>?): Any =
        p?.let { JSONArray().apply { put(it.second); put(it.first) } } ?: JSONObject.NULL

    private fun buildDetail(
        route: RouteDisplay?,
        track: List<TrackPoint>,
        fix: PhoneFix?,
        guide: GuideSnapshot?,
        key: String,
        now: Long,
    ): String {
        val sb = StringBuilder()
        if (jsEnabled) {
            sb.append("底图: JS 矢量地图 ").append(if (jsReady) "已就绪" else "加载中")
                .append(" | ").append(if (northUp) "北向上" else "车头朝上")
                .append(" | JSKey 已填 | 安全密钥 ")
                .append(if (jsSecurity.isEmpty()) "未填" else "已填")
            if (!jsReady && jsError.isNotEmpty()) sb.append("\nJS 提示: ").append(jsError.take(160))
        } else {
            sb.append("底图: ${AmapStaticMapClient.status} | ")
                .append("Key ${if (key.isEmpty()) "未填" else "已填"} | ")
                .append("请求 ${AmapStaticMapClient.requestCount} 次 | ")
                .append("龄期 ${((now - AmapStaticMapClient.lastBitmapMs) / 1000).coerceAtLeast(0)}s")
            if (jsFallbackReason.isNotEmpty()) {
                sb.append("\n（已从 JS 地图降级到静态地图：$jsFallbackReason）")
            }
        }

        sb.append("\nAPI 规划: ")
        if (route == null) {
            val dbg = AmapWebRouteClient.debugSnapshot()
            sb.append("无折线 原因=${dbg.optString("gateReason")} | ")
                .append("状态=${dbg.optString("status")} | ")
                .append("开关=${dbg.optBoolean("enabled")} Key=${dbg.optBoolean("hasKey")} | ")
                .append("请求=${dbg.optInt("requestCount")}次")
        } else {
            sb.append("${route.polylineGcj.size} 点 | 代次 ${route.generation} | ")
                .append("门控 ${route.gateReason} | 投影 ${route.projectionM.toInt()}m | ")
                .append("龄期 ${(now - route.receivedAtMs) / 1000}s")
        }

        sb.append("\n车机版引导: ")
        if (guide == null) {
            sb.append("无引导快照（需 Navi v2 模式）")
        } else {
            sb.append("当前路[${guide.curRoadName}] 下一段[${guide.nextRoadName}] | ")
                .append("TBT ${guide.tbtDistM}m ${guide.tbtText}")
        }

        sb.append("\n当前位置: ")
        if (fix == null) {
            val looseFix = PhoneLocationClient.latestLoose()
            if (looseFix == null) {
                sb.append("无手机 GPS fix")
            } else {
                sb.append("WGS ")
                    .append(String.format(Locale.US, "%.5f,%.5f", looseFix.latitude, looseFix.longitude))
                    .append(" | 精度 ").append(String.format(Locale.US, "%.0f", looseFix.accuracyM))
                    .append("m（宽松，仅显示/算路，未下发 CP）")
            }
        } else {
            sb.append("WGS ${String.format(Locale.US, "%.5f", fix.latitude)},")
                .append(String.format(Locale.US, "%.5f", fix.longitude))
                .append(" | 精度 ${String.format(Locale.US, "%.1f", fix.accuracyM)}m")
                .append(" | 航向 ${fix.headingDeg?.toInt() ?: "-"}°")
        }

        sb.append(if (jsEnabled) {
            "\n图例: 蓝=API 规划路线 | 橙=GPS 已行驶轨迹 | 蓝飞镖=当前车 | 红=终点"
        } else {
            "\n图例: 蓝=API 规划路线 | 橙=GPS 已行驶轨迹 | 绿=当前车 | 红=终点"
        })
        if (!jsEnabled && AmapStaticMapClient.bitmap == null) {
            sb.append("\n（底图未就绪时显示网格画布：路线/车/轨迹一样可看，只是没有地图）")
        }
        return sb.toString()
    }

    companion object {
        private const val TAG = "RouteCompareActivity"
        private const val JS_READY_TIMEOUT_MS = 15_000L
    }
}
