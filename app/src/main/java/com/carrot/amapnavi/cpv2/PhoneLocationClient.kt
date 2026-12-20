package com.carrot.amapnavi.cpv2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.carrot.amapnavi.TrackPoint
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.hypot

/** 手机自身 GPS 的一个定位点，坐标一律 WGS-84。 */
data class PhoneFix(
    val latitude: Double,
    val longitude: Double,
    val headingDeg: Double?,
    val speedKph: Double?,
    val accuracyM: Float,
    val receivedAtMs: Long,
)

/**
 * 用手机自己的定位芯片产出 WGS-84 定位，替代 C3 内置 GPS（慢、易丢）。
 *
 * 不依赖 Google Play Services（本机环境未必有），直接用系统 `LocationManager`，
 * GPS_PROVIDER 为主、NETWORK_PROVIDER 补室内/隧道口。两条通道都注册，只保留
 * 最新且精度更好的一个 fix。
 *
 * 输出有两条去向，由 [onFix] 回调交给 MainActivity：
 *  1. 7714 的 `vehicle` 流（v2 模式主链路，CP 侧落到 `external_navi` GPS 源，优先级最高）；
 *  2. 7706 的纯定位包（CP 侧落到 `phone` GPS 源，v2 断流时自动接管）。
 *
 * CP 侧 `gps_sources.py` 的优先级是 external_navi > phone > vehicle > device，
 * 所以两条同时发不会互相干扰，反而形成冗余。
 */
object PhoneLocationClient {
    private const val TAG = "PhoneLocationClient"

    /** 采集间隔；CP 的 phone 源 3 秒过期，1Hz 足够。 */
    private const val MIN_TIME_MS = 1000L
    private const val MIN_DISTANCE_M = 0f

    /** 超过这个精度就不再往 CP 发（CP 只接受 0..30m 的 phone fix）。 */
    private const val MAX_USABLE_ACCURACY_M = 30f

    /**
     * 宽松上限：室内/隧道口的 WiFi 定位常有 40~100m，喂给模型不够准，
     * 但用来当 Web 路径规划的 origin、以及地图页的车标完全够。
     * 这一档只进 loose，绝不进 latest / 7706 / CP 定位源。
     */
    private const val MAX_LOOSE_ACCURACY_M = 100f

    /** 行驶轨迹：1Hz 下约 15 分钟，够画出与规划路线的形状差异 */
    private const val MAX_TRACK_POINTS = 900
    private const val MIN_TRACK_STEP_M = 1.5

    @Volatile private var latest: PhoneFix? = null
    @Volatile private var loose: PhoneFix? = null
    @Volatile private var started = false
    @Volatile private var appContext: Context? = null
    @Volatile var onFix: ((PhoneFix) -> Unit)? = null
    private val track = java.util.ArrayDeque<TrackPoint>()

    private var locationManager: LocationManager? = null
    private var listener: LocationListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 最近一次有效 fix（WGS-84），超过 ttl 视为失效。 */
    fun latest(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = 5000L): PhoneFix? =
        latest?.takeIf { nowMs - it.receivedAtMs in 0..ttlMs }

    /** 转 GCJ-02，用于给高德 Web 路径规划当 origin。返回 (lat, lon)。 */
    fun latestGcj(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = 5000L): Pair<Double, Double>? =
        latest(nowMs, ttlMs)?.let {
            CoordinateConverter.wgs84ToGcj02(it.latitude, it.longitude)
        }

    /** 宽松定位（≤100m）：仅供 Web 路径规划 origin 与地图页显示，绝不进 7706 / CP 定位源。 */
    fun latestLoose(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = 20000L): PhoneFix? =
        loose?.takeIf { nowMs - it.receivedAtMs in 0..ttlMs }

    fun latestLooseGcj(
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = 20000L,
    ): Pair<Double, Double>? = latestLoose(nowMs, ttlMs)?.let {
        CoordinateConverter.wgs84ToGcj02(it.latitude, it.longitude)
    }

    /** 7706 纯定位包。`gps_speed` 单位为 km/h（CP 会除以 3.6）。 */
    fun toLegacyJson(fix: PhoneFix): JSONObject = JSONObject().apply {
        put("latitude", fix.latitude)
        put("longitude", fix.longitude)
        fix.headingDeg?.let { put("heading", it) }
        put("accuracy", fix.accuracyM.toDouble())
        put("gps_speed", fix.speedKph ?: 0.0)
    }

    @Synchronized
    fun start(context: Context) {
        if (started) return
        val app = context.applicationContext
        appContext = app
        if (!hasPermission(app)) {
            Log.w(TAG, "location permission not granted, phone GPS disabled")
            return
        }
        val manager = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val callback = object : LocationListener {
            override fun onLocationChanged(location: Location) = accept(location)
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) {
            Log.w(TAG, "no location provider enabled")
            return
        }
        mainHandler.post {
            providers.forEach { provider ->
                runCatching {
                    manager.requestLocationUpdates(provider, MIN_TIME_MS, MIN_DISTANCE_M, callback,
                        Looper.getMainLooper())
                }.onFailure { Log.w(TAG, "requestLocationUpdates($provider) failed: ${it.message}") }
            }
        }
        locationManager = manager
        listener = callback
        started = true
        Log.i(TAG, "phone GPS started providers=$providers")
    }

    @Synchronized
    fun stop() {
        if (!started) return
        val manager = locationManager
        val callback = listener
        mainHandler.post {
            if (manager != null && callback != null) {
                runCatching { manager.removeUpdates(callback) }
            }
        }
        locationManager = null
        listener = null
        latest = null
        started = false
        Log.i(TAG, "phone GPS stopped")
    }

    /** 最近一段时间的行驶轨迹（WGS-84），供导航显示页画「车实际走过的路」。 */
    @Synchronized
    fun trackSnapshot(): List<TrackPoint> = ArrayList(track)

    @Synchronized
    fun clearTrack() {
        track.clear()
    }

    @Synchronized
    private fun appendTrack(fix: PhoneFix) {
        val last = track.lastOrNull()
        if (last != null &&
            approxDistanceM(last.lat, last.lon, fix.latitude, fix.longitude) < MIN_TRACK_STEP_M) return
        track.addLast(TrackPoint(fix.latitude, fix.longitude, fix.headingDeg, fix.receivedAtMs))
        while (track.size > MAX_TRACK_POINTS) track.removeFirst()
    }

    private fun approxDistanceM(
        lat1: Double, lon1: Double, lat2: Double, lon2: Double,
    ): Double {
        val dy = (lat2 - lat1) * 111320.0
        val dx = (lon2 - lon1) * 111320.0 * cos(Math.toRadians((lat1 + lat2) / 2.0))
        return hypot(dx, dy)
    }

    fun debugSnapshot(): JSONObject = JSONObject().apply {
        val fix = latest()
        put("started", started)
        put("hasPermission", appContext?.let { hasPermission(it) } ?: false)
        put("fixAgeMs", fix?.let { System.currentTimeMillis() - it.receivedAtMs } ?: -1)
        put("lat", fix?.latitude ?: JSONObject.NULL)
        put("lon", fix?.longitude ?: JSONObject.NULL)
        put("accuracyM", fix?.accuracyM ?: JSONObject.NULL)
        put("speedKph", fix?.speedKph ?: JSONObject.NULL)
        put("headingDeg", fix?.headingDeg ?: JSONObject.NULL)
    }

    private fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun accept(location: Location) {
        val lat = location.latitude
        val lon = location.longitude
        val accuracy = location.accuracy
        if (lat == 0.0 && lon == 0.0) return
        if (!lat.isFinite() || !lon.isFinite() || lat !in -85.0..85.0 || lon !in -180.0..180.0) return
        if (!accuracy.isFinite() || accuracy <= 0f || accuracy > MAX_LOOSE_ACCURACY_M) return

        val nowMs = System.currentTimeMillis()
        val previous = latest ?: loose
        val heading = location.bearing.takeIf {
            location.hasBearing() && it.isFinite() && it >= 0f && it < 360f
        }?.toDouble()
        val rawSpeedKph: Double? = when {
            location.hasSpeed() && location.speed.isFinite() && location.speed >= 0f ->
                if (location.speed < 0.25f) 0.0 else location.speed.toDouble() * 3.6
            previous != null && accuracy <= 25f -> {
                val dtSec = (nowMs - previous.receivedAtMs) / 1000.0
                if (dtSec in 0.5..6.0) {
                    val distM = approxDistanceM(previous.latitude, previous.longitude, lat, lon)
                    if (distM >= 2.5) ((distM / dtSec) * 3.6).coerceIn(0.0, 200.0)
                    else if (dtSec >= 2.5 && distM < 1.2) 0.0
                    else previous.speedKph
                } else null
            }
            else -> null
        }
        val speedKph = rawSpeedKph ?: previous?.speedKph

        val fix = PhoneFix(
            latitude = lat,
            longitude = lon,
            headingDeg = heading ?: previous?.headingDeg,
            speedKph = speedKph,
            accuracyM = accuracy,
            receivedAtMs = nowMs,
        )
        // 宽松档始终更新，供算路 origin / 显示页使用
        loose = fix
        // 但只有 ≤30m 才进入下发链路，CP 的定位源质量不变
        if (accuracy > MAX_USABLE_ACCURACY_M) return
        // 新点比旧点差太多时忽略，避免 NETWORK_PROVIDER 把 GPS 的点拉偏
        if (previous != null && accuracy > previous.accuracyM + 10f &&
            System.currentTimeMillis() - previous.receivedAtMs < 3000L) return

        latest = fix
        appendTrack(fix)
        runCatching { onFix?.invoke(fix) }
            .onFailure { Log.w(TAG, "onFix callback failed: ${it.message}") }
    }
}
