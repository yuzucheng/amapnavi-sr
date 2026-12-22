package com.carrot.amapnavi.cpv2

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 高德「静态地图」客户端：把真实底图 + API 规划折线 + 实际行驶轨迹 + 车/终点标注
 * 一次性交给服务端渲染成一张 PNG。
 *
 * 为什么不让 App 自己画底图：静态地图用的就是设置页里已配置的 **Web 服务 Key**
 * （文档：restapi.amap.com/v3/staticmap，申请【Web服务API】密钥），不需要再申请
 * JS API / Android SDK Key；而且坐标对齐（GCJ-02 + 墨卡托）由服务端完成，
 * 不会出现自己算投影把路线画偏几百米的问题。
 *
 * 覆盖物参数（官方文档）：
 *  - paths   = weight,color,transparency,fillcolor,fillTransparency:lon,lat;lon,lat|...  最多 4 组
 *  - markers = size,color,label:lon,lat;lon,lat|...                                      最多 10 个
 *  - size    = 宽*高（用星号），最大 1024*1024；scale=2 出高清图，覆盖地理范围不变
 *  - 有覆盖物时 location/zoom 可省略，服务端自动框住所有点（「全览」用）
 */
object AmapStaticMapClient {
    private const val TAG = "AmapStaticMap"
    private const val HOST = "restapi.amap.com"

    /** 最小请求间隔：避免导航中每帧都打 HTTP，把日配额吃光 */
    private const val MIN_INTERVAL_MS = 12_000L
    private const val MAX_SIDE_PX = 1024
    private const val MIN_SIDE_PX = 200
    private const val MAX_PATH_POINTS = 80
    private const val MAX_TRACK_POINTS = 60

    private val http = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = AtomicBoolean(false)

    /** 最近一张底图；Activity 按 version 变化才 setImageBitmap，避免每帧重设 */
    @Volatile var bitmap: Bitmap? = null
        private set
    @Volatile var version: Int = 0
        private set
    @Volatile var status: String = "idle"
        private set
    @Volatile var requestCount: Int = 0
        private set
    @Volatile var lastRequestMs: Long = 0L
        private set
    @Volatile var lastBitmapMs: Long = 0L
        private set

    data class Params(
        val key: String,
        /** 地图中心（GCJ-02 经纬度），autoFit=true 时忽略 */
        val centerLon: Double,
        val centerLat: Double,
        val zoom: Int,
        /** true=不传 location/zoom，让服务端自动框住所有折线与标注 */
        val autoFit: Boolean = false,
        val viewWidthPx: Int,
        val viewHeightPx: Int,
        /** GCJ-02 的 (lat, lon) 点串 */
        val routeGcj: List<Pair<Double, Double>>,
        val trackGcj: List<Pair<Double, Double>>,
        val carGcj: Pair<Double, Double>?,
        val destGcj: Pair<Double, Double>?,
    )

    fun request(params: Params, force: Boolean = false) {
        if (params.key.isEmpty()) {
            status = "no_key"
            return
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastRequestMs < MIN_INTERVAL_MS) return
        if (!inFlight.compareAndSet(false, true)) return

        lastRequestMs = now
        requestCount += 1
        status = "loading"
        scope.launch {
            try {
                val url = buildUrl(params)
                val req = Request.Builder().url(url).get().build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        status = "http_${resp.code}"
                        Log.w(TAG, "static map http ${resp.code}")
                        return@launch
                    }
                    val bytes = resp.body?.bytes()
                    if (bytes == null || bytes.isEmpty()) {
                        status = "empty_body"
                        return@launch
                    }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp == null) {
                        // Key 无效 / 超配额时接口会返回 JSON，而不是图片
                        val head = String(bytes, 0, min(bytes.size, 160), Charsets.UTF_8)
                        status = "not_image:$head"
                        Log.w(TAG, "static map returned non-image: $head")
                        return@launch
                    }
                    bitmap = bmp
                    version += 1
                    lastBitmapMs = System.currentTimeMillis()
                    status = "ok"
                    Log.i(TAG, "static map ok ${bmp.width}x${bmp.height} ver=$version")
                }
            } catch (e: Exception) {
                status = "exception:${e.javaClass.simpleName}:${e.message ?: ""}"
                Log.w(TAG, "static map failed: ${e.message}")
            } finally {
                inFlight.set(false)
            }
        }
    }

    private fun buildUrl(p: Params): HttpUrl {
        val (sw, sh) = fitSize(p.viewWidthPx, p.viewHeightPx)
        val b = HttpUrl.Builder()
            .scheme("https")
            .host(HOST)
            .addPathSegments("v3/staticmap")
            .addQueryParameter("key", p.key)
            .addQueryParameter("size", "$sw*$sh")
            .addQueryParameter("scale", "2")
            .addQueryParameter("traffic", "0")

        if (!p.autoFit) {
            b.addQueryParameter("location", "${fmt(p.centerLon)},${fmt(p.centerLat)}")
                .addQueryParameter("zoom", p.zoom.coerceIn(1, 17).toString())
        }

        val pathGroups = mutableListOf<String>()
        if (p.routeGcj.size >= 2) {
            pathGroups.add("10,0x1E88E5,1,,:" + joinPoints(thin(p.routeGcj, MAX_PATH_POINTS)))
        }
        if (p.trackGcj.size >= 2) {
            pathGroups.add("6,0xFF7043,0.9,,:" + joinPoints(thin(p.trackGcj, MAX_TRACK_POINTS)))
        }
        if (pathGroups.isNotEmpty()) b.addQueryParameter("paths", pathGroups.joinToString("|"))

        val markers = mutableListOf<String>()
        p.carGcj?.let { markers.add("large,0x00C853,车:${fmt(it.second)},${fmt(it.first)}") }
        p.destGcj?.let { markers.add("mid,0xFF5252,终:${fmt(it.second)},${fmt(it.first)}") }
        if (markers.isNotEmpty()) b.addQueryParameter("markers", markers.joinToString("|"))

        return b.build()
    }

    /** 保持控件宽高比、且两边都 ≤1024，避免底图被拉伸变形 */
    private fun fitSize(w: Int, h: Int): Pair<Int, Int> {
        val vw = max(w, 1)
        val vh = max(h, 1)
        val k = min(1.0, MAX_SIDE_PX.toDouble() / max(vw, vh))
        return Pair(
            (vw * k).roundToInt().coerceIn(MIN_SIDE_PX, MAX_SIDE_PX),
            (vh * k).roundToInt().coerceIn(MIN_SIDE_PX, MAX_SIDE_PX),
        )
    }

    private fun thin(points: List<Pair<Double, Double>>, limit: Int): List<Pair<Double, Double>> {
        if (points.size <= limit) return points
        val out = ArrayList<Pair<Double, Double>>(limit)
        val step = (points.size - 1).toDouble() / (limit - 1)
        for (k in 0 until limit) out.add(points[(k * step).roundToInt()])
        return out
    }

    /** 内部统一 (lat, lon)，静态地图要求 lon,lat */
    private fun joinPoints(points: List<Pair<Double, Double>>): String =
        points.joinToString(";") { "${fmt(it.second)},${fmt(it.first)}" }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.6f", v)
}
