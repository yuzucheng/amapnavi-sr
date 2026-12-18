package com.carrot.amapnavi

import android.content.Context

/**
 * 「API 路线对比」页的数据契约。
 *
 * 用途：给「导航显示页」提供数据。页面只负责展示（底图 / API 规划路线 / 当前车位置 /
 * GPS 已行驶轨迹 / 车机版 TBT），由使用者自己与车机版导航界面目视对照，App 不做一致性判定。
 *
 * 说明：高德车机版广播里**没有路线几何**（只有 TBT、路名、单点定位、终点坐标），
 * 所以页面上的规划折线只能来自 Web API；手机 GPS 轨迹反映车实际走过的路。
 *
 * WGS-84 给 CP / Canvas 画布用，GCJ-02 给高德静态地图用，广播里带 Gcj 后缀的是 GCJ-02。
 */

/** 一次 10001 广播的车机版引导快照。 */
data class GuideSnapshot(
    val navigating: Boolean,
    val tbtDistM: Int,
    val tbtText: String,
    val curRoadName: String,
    val nextRoadName: String,
    val remainDistanceM: Int?,
    val destName: String?,
    val destLatGcj: Double?,
    val destLonGcj: Double?,
    val carLatGcj: Double?,
    val carLonGcj: Double?,
    val carHeadingDeg: Float?,
    val receivedAtMs: Long,
)

/** Web API 算出的折线快照，同时保留两个坐标系供不同渲染层使用。 */
data class RouteDisplay(
    val generation: Long,
    /** WGS-84 (lat, lon)：Canvas 降级视图用 */
    val polyline: List<Pair<Double, Double>>,
    /** GCJ-02 (lat, lon)：高德静态地图 paths 用 */
    val polylineGcj: List<Pair<Double, Double>>,
    val apiRoads: List<String>,
    val gateReason: String,
    val status: String,
    val projectionM: Double,
    val originWgs: Pair<Double, Double>?,
    val destWgs: Pair<Double, Double>?,
    val originGcj: Pair<Double, Double>?,
    val destGcj: Pair<Double, Double>?,
    val receivedAtMs: Long,
)

/** 手机 GPS 的一个历史轨迹点（原生 WGS-84）。 */
data class TrackPoint(
    val lat: Double,
    val lon: Double,
    val headingDeg: Double?,
    val atMs: Long,
)

/**
 * 广播解析发生在 MainActivity，对比页是独立 Activity，中间用一个轻量全局 holder 传递。
 * 只在 10001 到达时写一次，不做 any 持久化。
 */
data class JsMapSettings(
    val key: String,
    val securityCode: String,
    val baseUrl: String,
)

object JsMapConfig {
    const val PREFS_NAME = "user_settings"
    const val PREF_JS_KEY = "amap_js_api_key"
    const val PREF_JS_SECURITY_CODE = "amap_js_security_code"
    const val PREF_JS_BASE_URL = "amap_js_base_url"

    /** 固定一个 https 基址：file:// 的 referer 会被 JS API 的域名白名单直接拒掉。 */
    const val DEFAULT_BASE_URL = "https://webapi.amap.com/"

    /** 默认高德 JS API Key 留空（请在设置页「设备与密钥」中填入自己的高德 Web JS Key） */
    const val DEFAULT_JS_KEY = ""

    /** JS API Key 为空时自动使用预置 Key；可在设置页覆盖。 */
    fun read(context: Context): JsMapSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val base = prefs.getString(PREF_JS_BASE_URL, "")?.trim().orEmpty()
        val withScheme = if (base.isEmpty()) DEFAULT_BASE_URL else
            if (!base.startsWith("http://") && !base.startsWith("https://")) "https://$base" else base
        val savedKey = prefs.getString(PREF_JS_KEY, "")?.trim().orEmpty()
        return JsMapSettings(
            key = if (savedKey.isNotEmpty()) savedKey else DEFAULT_JS_KEY,
            securityCode = prefs.getString(PREF_JS_SECURITY_CODE, "")?.trim().orEmpty(),
            baseUrl = if (withScheme.endsWith("/")) withScheme else "$withScheme/",
        )
    }
}

object RouteCompareState {
    @Volatile var guide: GuideSnapshot? = null

    fun publishGuide(nav: NaviState, posValid: Boolean, navigating: Boolean) {
        val lat = nav.vpPosPointLat?.takeIf { posValid }
        val lon = nav.vpPosPointLon?.takeIf { posValid }
        guide = GuideSnapshot(
            navigating = navigating,
            tbtDistM = nav.nTBTDist.coerceAtLeast(0),
            tbtText = nav.szTBTMainText.orEmpty(),
            curRoadName = nav.szPosRoadName.orEmpty(),
            nextRoadName = nav.szNearDirName.orEmpty(),
            remainDistanceM = nav.nGoPosDist,
            destName = nav.szGoalName,
            destLatGcj = nav.goalPosY,
            destLonGcj = nav.goalPosX,
            carLatGcj = lat,
            carLonGcj = lon,
            carHeadingDeg = nav.nPosAngle,
            receivedAtMs = System.currentTimeMillis(),
        )
    }
}
