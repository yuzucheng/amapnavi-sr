package com.carrot.amapnavi.cpv2

import android.content.Context
import android.util.Log
import com.carrot.amapnavi.RouteDisplay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 高德 Web 路径规划 → 7714 `route.polyline` 的短期补线方案。
 *
 * 背景：App 目前只监听高德车机版广播，广播里没有路线几何，导致 CP 侧
 * `navigation/source.py` 锁定外部空路线、mapsd 出黑图。这里用 Web 服务
 * 的驾车路径规划补一条折线，几何与 TBT 的一致性靠**路名门控**保证：
 * API 算出的前几段道路名若与广播 `CUR_ROAD_NAME` 对不上，宁可撤销折线，
 * 也不给模型喂「TBT 说右转、折线说直行」的矛盾输入。
 *
 * 关键约束（与 CP 侧对齐）：
 *  - CP `carrot_navi_cereal.py` 最多吃 256 个点，字段是 `lat`/`lon`，坐标系 WGS-84；
 *  - CP `navigation/source.py` 只要 v2 存在就锁外部路线，所以门控失败时必须
 *    主动把 polyline 清空（宁缺勿错），不能继续发错误几何；
 *  - CP `RouteTracker.update_pose` 有 50m 投影门限，折线起点必须贴着车位置。
 *
 * 事件驱动：只在导航开始 / 路线代次变化 / 终点变化 / 车辆前进超过阈值 / 前方
 * 折线快走完时请求，绝不在 200ms 的 publish tick 里发 HTTP。一次 1 小时高速
 * 大约几十次请求，远低于个人开发者 Web 服务日配额。
 */
object AmapWebRouteClient {
    private const val TAG = "AmapWebRoute"

    const val PREF_ENABLED = "amap_web_route_enabled"
    const val PREF_API_KEY = "amap_web_api_key"
    const val PREF_STRICT_GATE = "amap_web_route_gate_strict"

    private const val PREFS_NAME = "user_settings"
    private const val HOST = "restapi.amap.com"

    /** CP 侧硬上限，见 carrot_navi_cereal.py:MAX_ROUTE_POINTS */
    private const val MAX_ROUTE_POINTS = 256

    /** 只保留车前方 3km：模型每帧实际只看车周围约 256m，全程点串没有意义 */
    private const val AHEAD_METERS = 3000.0

    /** 明显不在同一条路上时拒发；50~150m 之间只告警（高架/主辅路并行会误杀） */
    private const val HARD_PROJECTION_METERS = 150.0
    private const val WARN_PROJECTION_METERS = 50.0

    private const val MIN_REQUEST_INTERVAL_MS = 15_000L
    private const val REFRESH_INTERVAL_MS = 90_000L
    private const val REFRESH_DISTANCE_M = 800.0
    private const val TAIL_REMAIN_M = 400.0
    private const val FAILURE_BACKOFF_MS = 60_000L
    private const val ROAD_GATE_LOOKAHEAD_STEPS = 8

    /** 与高德地图 App 默认策略一致：躲避拥堵、路程较短、尽量缩短时间 */
    private const val STRATEGY = "10"
    private val ROAD_BRACKET_RE = Regex("[（(][^）)]*[）)]")
    private val ROAD_SEP_RE = Regex("[\\s·・\\-—_/\\\\]")

    private val http = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = AtomicBoolean(false)

    @Volatile private var appContext: Context? = null
    @Volatile private var snapshot: RouteSnapshot? = null
    @Volatile private var lastGeneration: Long = -1L
    @Volatile private var lastRequestMs: Long = 0L
    @Volatile private var nextAllowedMs: Long = 0L
    @Volatile private var lastStatus: String = "idle"
    @Volatile private var lastGateReason: String = ""
    @Volatile private var lastProjectionM: Double = -1.0
    @Volatile private var requestCount: Int = 0

    private data class Config(
        val enabled: Boolean,
        val key: String,
        val strictGate: Boolean,
    )

    private data class RouteRequest(
        val generation: Long,
        val latGcj: Double,
        val lonGcj: Double,
        val destLatGcj: Double,
        val destLonGcj: Double,
        val curRoadName: String,
        val nextRoadName: String,
        val key: String,
        val strictGate: Boolean,
        val requestedAtMs: Long,
    )

    /** polyline 为 WGS-84 的 (lat, lon) 对；polylineGcj 为同源的 GCJ-02，供静态地图渲染 */
    private data class RouteSnapshot(
        val generation: Long,
        val polyline: List<Pair<Double, Double>>,
        val polylineGcj: List<Pair<Double, Double>>,
        val apiRoads: List<String>,
        val originLatGcj: Double,
        val originLonGcj: Double,
        val destLatGcj: Double,
        val destLonGcj: Double,
        val receivedAtMs: Long,
        val tailM: Double,
    )

    private sealed class FetchResult {
        data class Ok(
            val polyline: List<Pair<Double, Double>>,
            val polylineGcj: List<Pair<Double, Double>>,
            val apiRoads: List<String>,
            val tailM: Double,
            val gateReason: String,
            val projectionM: Double,
        ) : FetchResult()
        data class Fail(val reason: String) : FetchResult()
    }

    // ─────────────────────────── 生命周期 ───────────────────────────

    /** 在 NaviV2Bridge.loadMode() 里调用；只保存 applicationContext。 */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /** 路线代次跳变（10003 指纹变化 / 10001 剩余里程突增）：旧几何立刻作废。 */
    fun onRouteGenerationChanged(generation: Long) {
        synchronized(this) {
            if (generation == lastGeneration) return
            lastGeneration = generation
            snapshot = null
            nextAllowedMs = 0L
            // 清掉上一程的节流/退避，让新路线立刻重算
            lastRequestMs = 0L
            lastGateReason = "generation_changed"
            Log.i(TAG, "route generation -> $generation, withdraw polyline")
        }
    }

    /** 导航结束 / v2 关闭：清空，避免下次导航用到上一程的点。 */
    fun reset() {
        synchronized(this) {
            snapshot = null
            lastGeneration = -1L
            nextAllowedMs = 0L
            lastGateReason = "reset"
        }
    }

    // ─────────────────────────── 主入口 ───────────────────────────

    /**
     * 每条 10001 调用一次。只做条件判断与投递，真正的 HTTP 在 IO 线程。
     *
     * @param generation NaviV2Bridge.routeGeneration，结果必须绑定到同一代次
     * @param latGcj/lonGcj 当前位置（GCJ-02），优先手机 GPS 转换值
     * @param destLatGcj/destLonGcj arrivePOILatitude/arrivePOILongitude（整条导航终点，GCJ-02）
     * @param curRoadName CUR_ROAD_NAME，路名门控的主依据
     * @param nextRoadName NEXT_ROAD_NAME，辅助校验
     */
    fun onGuide(
        generation: Long,
        navigating: Boolean,
        latGcj: Double?,
        lonGcj: Double?,
        destLatGcj: Double?,
        destLonGcj: Double?,
        curRoadName: String?,
        nextRoadName: String?,
    ) {
        val config = config()
        if (config == null || !config.enabled || config.key.isEmpty() || !navigating) {
            val reason = when {
                config == null -> "no_context"
                !config.enabled -> "web_route_disabled"
                config.key.isEmpty() -> "no_api_key"
                else -> "not_navigating"
            }
            // 开关关掉 / Key 清空 / 退出导航时，不能继续下发上一程的几何
            synchronized(this) {
                snapshot = null
                lastGateReason = reason
            }
            markSkip(reason)
            return
        }
        val lat = latGcj ?: run { markSkip("no_origin_lat"); return }
        val lon = lonGcj ?: run { markSkip("no_origin_lon"); return }
        val destLat = destLatGcj ?: run { markSkip("no_dest_lat"); return }
        val destLon = destLonGcj ?: run { markSkip("no_dest_lon"); return }
        if (!validGcj(lat, lon) || !validGcj(destLat, destLon)) {
            markSkip("invalid_gcj_coords")
            return
        }

        val now = System.currentTimeMillis()
        val request = synchronized(this) {
            if (generation != lastGeneration) {
                lastGeneration = generation
                snapshot = null
                nextAllowedMs = 0L
                // 重规划必须马上重算，不能被上一程的节流窗口拖 15 秒黑图
                lastRequestMs = 0L
                lastGateReason = "generation_changed"
            }
            if (!shouldRequestLocked(now, lat, lon, destLat, destLon)) return
            lastRequestMs = now
            requestCount += 1
            RouteRequest(
                generation = generation,
                latGcj = lat,
                lonGcj = lon,
                destLatGcj = destLat,
                destLonGcj = destLon,
                curRoadName = curRoadName.orEmpty(),
                nextRoadName = nextRoadName.orEmpty(),
                key = config.key,
                strictGate = config.strictGate,
                requestedAtMs = now,
            )
        }

        if (!inFlight.compareAndSet(false, true)) return
        Log.i(TAG, "request #$requestCount gen=$generation origin=$lat,$lon " +
            "dest=$destLat,$destLon strict=${request.strictGate}")
        scope.launch {
            try {
                val result = try {
                    fetch(request)
                } catch (e: Exception) {
                    FetchResult.Fail("exception:${e.javaClass.simpleName}:${e.message ?: ""}")
                }
                applyResult(request, result)
            } finally {
                inFlight.set(false)
            }
        }
    }

    /** 提前 return 时留下可诊断原因，避免「无折线但日志空白」；同一原因只打一条日志。 */
    private fun markSkip(reason: String) {
        synchronized(this) {
            if (lastStatus == reason) return
            lastStatus = reason
            lastGateReason = reason
        }
        Log.w(TAG, "skip: $reason")
    }

    /** 只返回与当前代次绑定的折线；不匹配时 CP 收到空数组（黑图，宁缺勿错）。 */
    fun polylineFor(generation: Long): List<Pair<Double, Double>> {
        val s = snapshot ?: return emptyList()
        if (s.generation != generation) return emptyList()
        return s.polyline
    }

    /** 导航显示页用：同时给出 WGS-84 / GCJ-02 两份折线与端点，纯读不改下发逻辑。 */
    fun displaySnapshot(): RouteDisplay? = synchronized(this) {
        val s = snapshot ?: return null
        RouteDisplay(
            generation = s.generation,
            polyline = s.polyline,
            polylineGcj = s.polylineGcj,
            apiRoads = s.apiRoads,
            gateReason = lastGateReason,
            status = lastStatus,
            projectionM = lastProjectionM,
            originWgs = CoordinateConverter.gcj02ToWgs84(s.originLatGcj, s.originLonGcj),
            destWgs = CoordinateConverter.gcj02ToWgs84(s.destLatGcj, s.destLonGcj),
            originGcj = s.originLatGcj to s.originLonGcj,
            destGcj = s.destLatGcj to s.destLonGcj,
            receivedAtMs = s.receivedAtMs,
        )
    }

    fun debugSnapshot(): JSONObject = JSONObject().apply {
        val cfg = config()
        val s = snapshot
        put("enabled", cfg?.enabled == true)
        put("hasKey", cfg?.key?.isEmpty() == false)
        put("strictGate", cfg?.strictGate == true)
        put("status", lastStatus)
        put("gateReason", lastGateReason)
        put("projectionM", if (lastProjectionM >= 0) lastProjectionM else JSONObject.NULL)
        put("generation", s?.generation ?: JSONObject.NULL)
        put("points", s?.polyline?.size ?: 0)
        put("tailM", s?.tailM ?: JSONObject.NULL)
        put("requestCount", requestCount)
        put("inFlight", inFlight.get())
        put("lastRequestAgeMs", if (lastRequestMs > 0) System.currentTimeMillis() - lastRequestMs else -1)
    }

    // ─────────────────────────── 请求决策 ───────────────────────────

    private fun config(): Config? {
        val ctx = appContext ?: return null
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return Config(
            enabled = prefs.getBoolean(PREF_ENABLED, true),
            key = prefs.getString(PREF_API_KEY, "")?.trim().orEmpty(),
            strictGate = prefs.getBoolean(PREF_STRICT_GATE, true),
        )
    }

    private fun shouldRequestLocked(
        now: Long,
        lat: Double,
        lon: Double,
        destLat: Double,
        destLon: Double,
    ): Boolean {
        if (now < nextAllowedMs || now - lastRequestMs < MIN_REQUEST_INTERVAL_MS) return false
        val s = snapshot
        if (s == null) return true
        if (distanceM(s.destLatGcj, s.destLonGcj, destLat, destLon) > 50.0) return true
        if (s.tailM < TAIL_REMAIN_M) return true
        val moved = distanceM(s.originLatGcj, s.originLonGcj, lat, lon)
        if (moved > REFRESH_DISTANCE_M && now - s.receivedAtMs > REFRESH_INTERVAL_MS) return true
        return false
    }

    // ─────────────────────────── HTTP / 解析 ───────────────────────────

    private fun fetch(request: RouteRequest): FetchResult {
        val url = HttpUrl.Builder()
            .scheme("https")
            .host(HOST)
            .addPathSegments("v3/direction/driving")
            .addQueryParameter("key", request.key)
            .addQueryParameter("origin", coord(request.lonGcj, request.latGcj))
            .addQueryParameter("destination", coord(request.destLonGcj, request.destLatGcj))
            .addQueryParameter("extensions", "all")
            .addQueryParameter("strategy", STRATEGY)
            .addQueryParameter("output", "json")
            .build()

        val httpRequest = Request.Builder().url(url).get().build()
        http.newCall(httpRequest).execute().use { response ->
            if (!response.isSuccessful) return FetchResult.Fail("http_${response.code}")
            val body = response.body?.string().orEmpty()
            if (body.isEmpty()) return FetchResult.Fail("empty_body")
            val root = try {
                JSONObject(body)
            } catch (e: Exception) {
                return FetchResult.Fail("bad_json")
            }
            if (root.optString("status") != "1") {
                return FetchResult.Fail("api_${root.optString("infocode")}_${root.optString("info")}")
            }
            val paths = root.optJSONObject("route")?.optJSONArray("paths")
                ?: return FetchResult.Fail("no_paths")
            val path = paths.optJSONObject(0) ?: return FetchResult.Fail("no_path")
            val steps = path.optJSONArray("steps") ?: return FetchResult.Fail("no_steps")

            // 拼接所有 step 的 polyline（GCJ-02 的 "lon,lat;lon,lat"），同时收集道路名
            val raw = mutableListOf<Pair<Double, Double>>()  // (lat, lon) GCJ-02
            val roads = mutableListOf<String>()
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                step.optString("road").takeIf { it.isNotBlank() }?.let { roads.add(it) }
                val poly = step.optString("polyline")
                for (segment in poly.split(';')) {
                    val parts = segment.split(',')
                    if (parts.size != 2) continue
                    val pLon = parts[0].toDoubleOrNull() ?: continue
                    val pLat = parts[1].toDoubleOrNull() ?: continue
                    if (!validGcj(pLat, pLon)) continue
                    val point = pLat to pLon
                    if (raw.isEmpty() ||
                        distanceM(raw.last().first, raw.last().second, pLat, pLon) > 0.1) {
                        raw.add(point)
                    }
                }
            }
            if (raw.size < 2) return FetchResult.Fail("no_polyline")

            // ── 门控 1：折线必须贴着车（CP 的 50m 投影门限）──
            var nearest = 0
            var nearestM = Double.MAX_VALUE
            for (i in raw.indices) {
                val d = distanceM(request.latGcj, request.lonGcj, raw[i].first, raw[i].second)
                if (d < nearestM) {
                    nearestM = d
                    nearest = i
                }
            }
            if (nearestM > HARD_PROJECTION_METERS) {
                return FetchResult.Fail("projection_${nearestM.roundToInt()}m")
            }

            // ── 门控 2：道路名一致（API 路线 vs 车机版 TBT 同源校验）──
            val gate = roadGate(request.curRoadName, request.nextRoadName, roads,
                request.strictGate)
            if (!gate.ok) return FetchResult.Fail("road_gate_${gate.reason}")

            // ── 裁剪：车后留几个点给 RouteTracker 投影，前方取 AHEAD_METERS ──
            val start = max(0, nearest - 3)
            val clipped = mutableListOf(raw[start])
            var length = 0.0
            var tail = 0.0
            for (i in start + 1 until raw.size) {
                val seg = distanceM(raw[i - 1].first, raw[i - 1].second, raw[i].first, raw[i].second)
                tail += seg
                if (length >= AHEAD_METERS) break
                length += seg
                clipped.add(raw[i])
            }
            if (clipped.size < 2) return FetchResult.Fail("clip_too_short")

            // ── 按弧长抽稀到 ≤256 点，再逐点转 WGS-84 ──
            val thinned = resampleByDistance(clipped, MAX_ROUTE_POINTS)
            val wgs = thinned.map { (gcjLat, gcjLon) ->
                CoordinateConverter.gcj02ToWgs84(gcjLat, gcjLon)
            }
            if (wgs.size < 2) return FetchResult.Fail("thin_too_short")

            val reason = buildString {
                append(gate.reason)
                if (nearestM > WARN_PROJECTION_METERS) append("_projection_warn")
            }
            return FetchResult.Ok(
                polyline = wgs,
                polylineGcj = thinned,
                apiRoads = roads.take(ROAD_GATE_LOOKAHEAD_STEPS),
                tailM = tail,
                gateReason = reason,
                projectionM = nearestM,
            )
        }
    }

    private fun applyResult(request: RouteRequest, result: FetchResult) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            // 迟到结果：代次已变，不能再覆盖新路线的几何
            if (request.generation != lastGeneration) {
                lastStatus = "stale_result_ignored"
                return
            }
            when (result) {
                is FetchResult.Ok -> {
                    snapshot = RouteSnapshot(
                        generation = request.generation,
                        polyline = result.polyline,
                        polylineGcj = result.polylineGcj,
                        apiRoads = result.apiRoads,
                        originLatGcj = request.latGcj,
                        originLonGcj = request.lonGcj,
                        destLatGcj = request.destLatGcj,
                        destLonGcj = request.destLonGcj,
                        receivedAtMs = now,
                        tailM = result.tailM,
                    )
                    lastStatus = "ok"
                    lastGateReason = result.gateReason
                    lastProjectionM = result.projectionM
                    nextAllowedMs = 0L
                    Log.i(TAG, "route ok points=${result.polyline.size} tail=${result.tailM.roundToInt()}m " +
                        "projection=${result.projectionM.roundToInt()}m gate=${result.gateReason}")
                }
                is FetchResult.Fail -> {
                    // 冲突/失败时主动撤销几何，CP 侧会出黑图，但不会喂错误折线
                    snapshot = null
                    lastStatus = result.reason
                    lastGateReason = result.reason
                    nextAllowedMs = now + FAILURE_BACKOFF_MS
                    Log.w(TAG, "route withdrawn: ${result.reason}")
                }
            }
        }
    }

    // ─────────────────────────── 门控与几何 ───────────────────────────

    private data class GateResult(val ok: Boolean, val reason: String)

    private fun roadGate(
        curRoad: String,
        nextRoad: String,
        apiRoads: List<String>,
        strict: Boolean,
    ): GateResult {
        val normalizedApi = apiRoads.take(ROAD_GATE_LOOKAHEAD_STEPS)
            .map { normalizeRoad(it) }
            .filter { it.length >= 2 }
        val cur = normalizeRoad(curRoad)
        val next = normalizeRoad(nextRoad)

        if (normalizedApi.isEmpty()) {
            return if (strict) GateResult(false, "no_api_road")
            else GateResult(true, "no_api_road_permissive")
        }
        if (cur.length < 2) {
            return if (strict) GateResult(false, "no_broadcast_road")
            else GateResult(true, "no_broadcast_road_permissive")
        }
        if (normalizedApi.any { roadMatches(cur, it) }) {
            // 下一段路名能对上则置信度更高，但对不上只告警（NEXT_ROAD_NAME 可能是交叉路名）
            val nextHit = next.length >= 2 && apiRoads.any { roadMatches(next, normalizeRoad(it)) }
            return GateResult(true, if (nextHit) "road_match_next_hit" else "road_match")
        }
        // 当前路名对不上时，用下一段路名再给一次机会（有时车机版 CUR_ROAD_NAME 滞后）
        if (next.length >= 2 && normalizedApi.any { roadMatches(next, it) }) {
            return GateResult(true, "next_road_match")
        }
        return GateResult(false, "road_mismatch")
    }

    private fun normalizeRoad(value: String): String {
        val noBracket = ROAD_BRACKET_RE.replace(value, "")
        return noBracket
            .replace(ROAD_SEP_RE, "")
            .replace("辅路", "")
            .replace("主路", "")
            .trim()
    }

    private fun roadMatches(a: String, b: String): Boolean {
        if (a.length < 2 || b.length < 2) return false
        return a == b || a.contains(b) || b.contains(a)
    }

    /** 按累计弧长等距重采样，保持弯道形状的同时把点数压到 maxCount 以内。 */
    private fun resampleByDistance(
        points: List<Pair<Double, Double>>,
        maxCount: Int,
    ): List<Pair<Double, Double>> {
        if (points.size <= maxCount) return points
        val cum = DoubleArray(points.size)
        for (i in 1 until points.size) {
            cum[i] = cum[i - 1] +
                distanceM(points[i - 1].first, points[i - 1].second, points[i].first, points[i].second)
        }
        val total = cum.last()
        if (total <= 0.0) return listOf(points.first(), points.last())

        val stepM = total / (maxCount - 1)
        val out = ArrayList<Pair<Double, Double>>(maxCount)
        out.add(points.first())
        var seg = 1
        for (k in 1 until maxCount - 1) {
            val target = k * stepM
            while (seg < cum.size - 1 && cum[seg] < target) seg++
            val prev = seg - 1
            val span = cum[seg] - cum[prev]
            val t = if (span > 0.0) ((target - cum[prev]) / span).coerceIn(0.0, 1.0) else 0.0
            out.add(Pair(
                points[prev].first + (points[seg].first - points[prev].first) * t,
                points[prev].second + (points[seg].second - points[prev].second) * t,
            ))
        }
        out.add(points.last())
        return out
    }

    private fun validGcj(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && lat in 0.8293..55.8271 && lon in 72.004..137.8347

    /** 平面近似距离（米），用于找最近点/累计弧长，足够这个尺度用。 */
    private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = (lat2 - lat1) * 111320.0
        val dLon = (lon2 - lon1) * 111320.0 * cos(Math.toRadians((lat1 + lat2) / 2.0))
        return hypot(dLat, dLon)
    }

    private fun coord(lon: Double, lat: Double): String =
        String.format(Locale.US, "%.6f,%.6f", lon, lat)
}
