package com.carrot.amapnavi.sdk

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest
import java.util.Locale
import com.carrot.amapnavi.cpv2.AmapLaneInfo
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.hypot

/**
 * 内置高德 Android 导航 SDK 配置、偏好与纯逻辑映射（与 Android View 解耦，便于单元测试）。
 *
 * 高德 Android Key 仅从用户设置读取。
 */
data class AmapSdkRoutePrefs(
    val avoidCongestion: Boolean = true,
    val avoidHighway: Boolean = false,
    val avoidCost: Boolean = false,
    val prioritiseHighway: Boolean = false,
    val innerVoiceEnabled: Boolean = true,
    val emulatorSpeedKph: Int = 75,
    // 原生高德导航引擎与 3D 视图设置
    val broadcastMode: Int = 2, // 1=简洁播报, 2=详细播报, 3=静音
    val cameraBroadcast: Boolean = true,
    val trafficBroadcast: Boolean = true,
    val trafficSignalEnabled: Boolean = true,
    val multiRouteNavi: Boolean = true,
    val naviViewMode: Int = 0, // 0=车头向上(3D), 1=正北向上(2D)
    val autoChangeZoom: Boolean = true,
    val realCrossShow: Boolean = true,
    val cameraBubbleShow: Boolean = true,
    val trafficLayerEnabled: Boolean = true,
    val nightMode: Int = 0, // 0=自动日夜, 1=白天, 2=夜间
    val screenAlwaysBright: Boolean = true,
)

data class AmapSdkPoi(
    val id: String,
    val name: String,
    val address: String,
    val district: String,
    val latGcj: Double,
    val lonGcj: Double,
    val distanceM: Int = -1,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("address", address)
        put("district", district)
        put("lat", latGcj)
        put("lon", lonGcj)
        if (distanceM >= 0) put("distanceM", distanceM)
    }

    companion object {
        fun fromJson(obj: JSONObject?): AmapSdkPoi? {
            if (obj == null) return null
            val name = obj.optString("name", "").trim()
            val lat = obj.optDouble("lat", Double.NaN)
            val lon = obj.optDouble("lon", Double.NaN)
            if (name.isEmpty() || !lat.isFinite() || !lon.isFinite()) return null
            if (lat !in 0.8..55.9 || lon !in 72.0..137.9) return null
            return AmapSdkPoi(
                id = obj.optString("id", ""),
                name = name,
                address = obj.optString("address", ""),
                district = obj.optString("district", ""),
                latGcj = lat,
                lonGcj = lon,
                distanceM = obj.optInt("distanceM", -1),
            )
        }
    }
}

data class AmapSdkRouteOption(
    val routeId: Int,
    val label: String,
    val lengthM: Int,
    val timeSec: Int,
    val trafficLightCount: Int,
    val tollCostYuan: Int,
    val selected: Boolean,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("routeId", routeId)
        put("label", label)
        put("lengthM", lengthM)
        put("timeSec", timeSec)
        put("lights", trafficLightCount)
        put("toll", tollCostYuan)
        put("selected", selected)
    }
}

object AmapSdkConfig {
    const val PREFS_NAME = "user_settings"
    const val PREF_ANDROID_KEY = "amap_android_sdk_key"
    const val PREF_AVOID_CONGESTION = "amap_sdk_avoid_congestion"
    const val PREF_AVOID_HIGHWAY = "amap_sdk_avoid_highway"
    const val PREF_AVOID_COST = "amap_sdk_avoid_cost"
    const val PREF_PRIORITISE_HIGHWAY = "amap_sdk_prioritise_highway"
    const val PREF_INNER_VOICE = "amap_sdk_inner_voice"
    const val PREF_EMULATOR_SPEED = "amap_sdk_emulator_speed"
    const val PREF_BROADCAST_MODE = "amap_sdk_broadcast_mode"
    const val PREF_CAMERA_BROADCAST = "amap_sdk_camera_broadcast"
    const val PREF_TRAFFIC_BROADCAST = "amap_sdk_traffic_broadcast"
    const val PREF_TRAFFIC_SIGNAL = "amap_sdk_traffic_signal"
    const val PREF_MULTI_ROUTE = "amap_sdk_multi_route"
    const val PREF_NAVI_VIEW_MODE = "amap_sdk_navi_view_mode"
    const val PREF_AUTO_ZOOM = "amap_sdk_auto_zoom"
    const val PREF_REAL_CROSS = "amap_sdk_real_cross"
    const val PREF_CAMERA_BUBBLE = "amap_sdk_camera_bubble"
    const val PREF_TRAFFIC_LAYER = "amap_sdk_traffic_layer"
    const val PREF_NIGHT_MODE = "amap_sdk_night_mode"
    const val PREF_SCREEN_BRIGHT = "amap_sdk_screen_bright"
    const val PREF_HISTORY_JSON = "amap_sdk_search_history"
    const val MAX_WAYPOINTS = 3
    const val MAX_HISTORY = 12

    @Volatile private var cachedSha1: String? = null

    @Suppress("DEPRECATION")
    fun signingSha1(context: Context): String {
        cachedSha1?.let { return it }
        return runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val raw: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = info.signingInfo
                val sig = if (si != null) {
                    (if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory)?.firstOrNull()
                } else null
                sig?.toByteArray()
            } else {
                null
            } ?: run {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                info.signatures?.firstOrNull()?.toByteArray()
            }
            if (raw == null || raw.isEmpty()) return ""
            formatSha1(raw).also { cachedSha1 = it }
        }.getOrDefault("")
    }

    internal fun formatSha1(certDer: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(certDer)
            .joinToString(":") { "%02X".format(Locale.US, it.toInt() and 0xFF) }

    fun readApiKey(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_ANDROID_KEY, "")?.trim().orEmpty()

    fun saveApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(PREF_ANDROID_KEY, key.trim()).apply()
    }

    fun readRoutePrefs(context: Context): AmapSdkRoutePrefs {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val avoidHw = p.getBoolean(PREF_AVOID_HIGHWAY, false)
        val prioHw = if (avoidHw) false else p.getBoolean(PREF_PRIORITISE_HIGHWAY, false)
        return AmapSdkRoutePrefs(
            avoidCongestion = p.getBoolean(PREF_AVOID_CONGESTION, true),
            avoidHighway = avoidHw,
            avoidCost = p.getBoolean(PREF_AVOID_COST, false),
            prioritiseHighway = prioHw,
            innerVoiceEnabled = p.getBoolean(PREF_INNER_VOICE, true),
            emulatorSpeedKph = p.getInt(PREF_EMULATOR_SPEED, 75).coerceIn(30, 120),
            broadcastMode = p.getInt(PREF_BROADCAST_MODE, 2).coerceIn(1, 3),
            cameraBroadcast = p.getBoolean(PREF_CAMERA_BROADCAST, true),
            trafficBroadcast = p.getBoolean(PREF_TRAFFIC_BROADCAST, true),
            trafficSignalEnabled = p.getBoolean(PREF_TRAFFIC_SIGNAL, true),
            multiRouteNavi = p.getBoolean(PREF_MULTI_ROUTE, true),
            naviViewMode = p.getInt(PREF_NAVI_VIEW_MODE, 0).coerceIn(0, 1),
            autoChangeZoom = p.getBoolean(PREF_AUTO_ZOOM, true),
            realCrossShow = p.getBoolean(PREF_REAL_CROSS, true),
            cameraBubbleShow = p.getBoolean(PREF_CAMERA_BUBBLE, true),
            trafficLayerEnabled = p.getBoolean(PREF_TRAFFIC_LAYER, true),
            nightMode = p.getInt(PREF_NIGHT_MODE, 0).coerceIn(0, 2),
            screenAlwaysBright = p.getBoolean(PREF_SCREEN_BRIGHT, true),
        )
    }

    fun saveRoutePrefs(context: Context, prefs: AmapSdkRoutePrefs) {
        val avoidHw = prefs.avoidHighway
        val prioHw = if (avoidHw) false else prefs.prioritiseHighway
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_AVOID_CONGESTION, prefs.avoidCongestion)
            .putBoolean(PREF_AVOID_HIGHWAY, avoidHw)
            .putBoolean(PREF_AVOID_COST, prefs.avoidCost)
            .putBoolean(PREF_PRIORITISE_HIGHWAY, prioHw)
            .putBoolean(PREF_INNER_VOICE, prefs.innerVoiceEnabled)
            .putInt(PREF_EMULATOR_SPEED, prefs.emulatorSpeedKph.coerceIn(30, 120))
            .putInt(PREF_BROADCAST_MODE, prefs.broadcastMode.coerceIn(1, 3))
            .putBoolean(PREF_CAMERA_BROADCAST, prefs.cameraBroadcast)
            .putBoolean(PREF_TRAFFIC_BROADCAST, prefs.trafficBroadcast)
            .putBoolean(PREF_TRAFFIC_SIGNAL, prefs.trafficSignalEnabled)
            .putBoolean(PREF_MULTI_ROUTE, prefs.multiRouteNavi)
            .putInt(PREF_NAVI_VIEW_MODE, prefs.naviViewMode.coerceIn(0, 1))
            .putBoolean(PREF_AUTO_ZOOM, prefs.autoChangeZoom)
            .putBoolean(PREF_REAL_CROSS, prefs.realCrossShow)
            .putBoolean(PREF_CAMERA_BUBBLE, prefs.cameraBubbleShow)
            .putBoolean(PREF_TRAFFIC_LAYER, prefs.trafficLayerEnabled)
            .putInt(PREF_NIGHT_MODE, prefs.nightMode.coerceIn(0, 2))
            .putBoolean(PREF_SCREEN_BRIGHT, prefs.screenAlwaysBright)
            .apply()
    }

    fun readHistory(context: Context): List<AmapSdkPoi> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_HISTORY_JSON, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<AmapSdkPoi>(arr.length())
            for (i in 0 until arr.length()) {
                AmapSdkPoi.fromJson(arr.optJSONObject(i))?.let { list.add(it) }
            }
            list
        }.getOrDefault(emptyList())
    }

    fun pushHistory(context: Context, poi: AmapSdkPoi) {
        val cur = readHistory(context).filterNot {
            (poi.id.isNotEmpty() && it.id == poi.id) || it.name == poi.name
        }
        val next = (listOf(poi) + cur).take(MAX_HISTORY)
        val arr = JSONArray()
        next.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(PREF_HISTORY_JSON, arr.toString()).apply()
    }
}

/**
 * 高德 Android 导航 SDK 数据 → 现有 AmapNavi/SR/C3 协议映射工具（纯函数，全单测覆盖）。
 */
object AmapSdkMapper {

    /**
     * 高德 SDK `IconType` → 现有广播协议 `ICON`（供 `MainActivityAmap.updateNaviState` 与 `SrStateAssembler` 复用）。
     *
     * 注意差异点：
     *  - SDK `IconType.STRAIGHT = 9`，广播协议 `1 = 直行`（广播里 `9 = 右掉头`）
     *  - SDK `IconType.ENTER_ROUNDABOUT = 11`, `OUT_ROUNDABOUT = 12`（广播为 12 / 13）
     *  - SDK `IconType.U_TURN_RIGHT = 19`（广播为 9）
     */
    fun mapSdkIconToBroadcastIcon(sdkIconType: Int): Int = when (sdkIconType) {
        1, 9, 20 -> 1          // 直行 / 默认
        2, 59, 61, 63 -> 2     // 左转
        3, 60, 62, 64 -> 3     // 右转
        4 -> 4                 // 左前方 / 靠左
        5 -> 5                 // 右前方 / 靠右
        6 -> 6                 // 左后方
        7 -> 7                 // 右后方
        8 -> 8                 // 左转掉头
        19 -> 9                // 右转掉头
        10 -> 10               // 途经点
        11, 17, 21, 22, 23, 24, 25, 26, 27, 28 -> 12 // 进入环岛
        12, 18 -> 13           // 驶出环岛
        13 -> 13               // 服务区（高速下会被现有逻辑转为靠右变道）
        14 -> 14               // 收费站
        15 -> 15               // 到达目的地
        16 -> 16               // 隧道
        65 -> 65               // 左侧分叉 / 汇入
        66 -> 66               // 右侧分叉 / 汇入
        else -> 1
    }

    /** 高德 SDK `IconType` 中文主转向文案。 */
    fun iconTypeToText(sdkIconType: Int): String = when (sdkIconType) {
        2, 59, 61, 63 -> "左转"
        3, 60, 62, 64 -> "右转"
        4 -> "向左前方行驶"
        5 -> "向右前方行驶"
        6 -> "向左后方行驶"
        7 -> "向右后方行驶"
        8 -> "左转掉头"
        19 -> "右转掉头"
        10 -> "到达途经点"
        11, 17, 21, 22, 23, 24, 25, 26, 27, 28 -> "进入环岛"
        12, 18 -> "驶出环岛"
        13 -> "进入服务区"
        14 -> "前方收费站"
        15 -> "到达目的地"
        16 -> "进入隧道"
        65 -> "靠左行驶"
        66 -> "靠右行驶"
        else -> "直行"
    }

    /**
     * 高德 SDK `RoadClass` → 广播协议 `ROAD_TYPE`（供 `roadcate_conv` 判断高速/快速路/国道/省道等）。
     * 两者枚举定义同源：0=高速 1=国道 2=省道 3=县道 4=乡道 5=村道 6=城市快速路 7=主干道 8=次干道 9=普通路。
     */
    fun mapSdkRoadClassToRoadType(roadClass: Int): Int = when (roadClass) {
        in 0..9 -> roadClass
        else -> 8
    }

    /** 高德 SDK `CameraType` → 广播协议 `CAMERA_TYPE`（供 `convert_sdi_type` 与 `buildCameraJson` 复用）。 */
    fun mapSdkCameraType(sdkCameraType: Int): Int = when (sdkCameraType) {
        0 -> 0   // 测速拍照
        1 -> 1   // 监控拍照
        2 -> 2   // 闯红灯拍照
        3 -> 3   // 违章拍照
        4 -> 3   // 公交车道拍照
        5 -> 3   // 应急车道拍照
        8 -> 5   // 区间测速起点
        9 -> 6   // 区间测速终点
        10 -> 4  // 流动测速
        else -> 1
    }

    /**
     * 高德 SDK `LaneAction`（0~25, 255=NULL）→ 现有车道语义集合（`S`/`L`/`R`/`U`/`V`/`X`）。
     * 用于把 `AMapNaviListener.showLaneInfo(AMapLaneInfo)` 转为现有 `NavLane` 和 `NaviV2Bridge.onLane`。
     */
    fun laneActionToSemantics(action: Int): Set<String> = when (action) {
        0, 13 -> setOf("S")
        1 -> setOf("L")
        2, 14 -> setOf("S", "L")
        3 -> setOf("R")
        4 -> setOf("S", "R")
        5, 8 -> setOf("U")
        6 -> setOf("L", "R")
        7 -> setOf("S", "L", "R")
        9, 10 -> setOf("S", "U")
        11, 20 -> setOf("L", "U")
        12, 17 -> setOf("R", "U")
        16 -> setOf("S", "L", "U")
        18 -> setOf("L", "R", "U")
        19 -> setOf("S", "R", "U")
        23, 25 -> setOf("V")
        21, 22, 24, 255 -> setOf("X")
        else -> setOf("S")
    }

    data class ConvertedLanes(
        val laneStrings: Array<String>,
        val laneInfos: List<AmapLaneInfo>,
        val displayIconBar: String,
    )

    /**
     * 将 SDK 车道数组（backgroundLane + frontLane）转为现有 `NavLane` 与 `AmapLaneInfo` 列表。
     * `frontLane[i] != 255` 表示该车道为当前推荐通行车道（高亮 `*`）。
     */
    fun convertSdkLanes(backgroundLane: IntArray, frontLane: IntArray?): ConvertedLanes {
        val count = backgroundLane.size.coerceAtMost(16)
        val strArr = Array(count) { "" }
        val infos = ArrayList<AmapLaneInfo>(count)
        val iconBar = StringBuilder()

        for (i in 0 until count) {
            val bg = backgroundLane[i]
            val fg = frontLane?.getOrNull(i) ?: 255
            val advised = fg != 255 && fg != 22 && fg >= 0
            val sem = laneActionToSemantics(bg)
            val passable = sem.any { it in "SLRU" }
            val rawStr = sem.joinToString("/") + if (advised) "*" else ""
            strArr[i] = rawStr

            val icons = sem.joinToString("/") {
                when (it) {
                    "L" -> "←"
                    "R" -> "→"
                    "S" -> "↑"
                    "U" -> "↶"
                    "X" -> "⛔"
                    else -> it
                }
            }
            iconBar.append("| ").append(icons).append(if (advised) "* " else " ")

            infos.add(
                AmapLaneInfo(
                    driveWayNumber = i,
                    id = rawStr,
                    isRecommended = advised,
                    driveWayLaneExtended = "0",
                    trafficLaneExtendedNew = 0,
                    trafficLaneType = bg.coerceAtLeast(0),
                    isAvailable = passable,
                )
            )
        }
        iconBar.append("|")
        return ConvertedLanes(strArr, infos, iconBar.toString())
    }

    /**
     * 截取车前方 `aheadMeters` 米内的折线并按弧长重采样至最多 `maxPoints` 点（与 C3 `MAX_ROUTE_POINTS = 256` 对齐）。
     */
    fun sliceAndResampleAhead(
        points: List<Pair<Double, Double>>,
        startIndex: Int,
        aheadMeters: Double = 3200.0,
        maxPoints: Int = 240,
    ): List<Pair<Double, Double>> {
        if (points.size < 2) return points
        val idx0 = startIndex.coerceIn(0, points.lastIndex - 1)
        val sliced = ArrayList<Pair<Double, Double>>(minOf(points.size - idx0, 512))
        sliced.add(points[idx0])
        var acc = 0.0
        for (i in idx0 + 1 until points.size) {
            val prev = points[i - 1]
            val cur = points[i]
            acc += distanceM(prev.first, prev.second, cur.first, cur.second)
            sliced.add(cur)
            if (acc >= aheadMeters && sliced.size >= 8) break
        }
        if (sliced.size <= maxPoints) return sliced

        val cum = DoubleArray(sliced.size)
        for (i in 1 until sliced.size) {
            cum[i] = cum[i - 1] + distanceM(
                sliced[i - 1].first, sliced[i - 1].second,
                sliced[i].first, sliced[i].second,
            )
        }
        val total = cum.last()
        if (total <= 0.0) return listOf(sliced.first(), sliced.last())
        val step = total / (maxPoints - 1)
        val out = ArrayList<Pair<Double, Double>>(maxPoints)
        out.add(sliced.first())
        var seg = 1
        for (k in 1 until maxPoints - 1) {
            val target = k * step
            while (seg < cum.size - 1 && cum[seg] < target) seg++
            val prev = seg - 1
            val span = cum[seg] - cum[prev]
            val t = if (span > 0.0) ((target - cum[prev]) / span).coerceIn(0.0, 1.0) else 0.0
            out.add(
                Pair(
                    sliced[prev].first + (sliced[seg].first - sliced[prev].first) * t,
                    sliced[prev].second + (sliced[seg].second - sliced[prev].second) * t,
                )
            )
        }
        out.add(sliced.last())
        return out
    }

    /** 平面距离近似（米）。 */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = (lat2 - lat1) * 111320.0
        val dLon = (lon2 - lon1) * 111320.0 * cos(Math.toRadians((lat1 + lat2) / 2.0))
        return hypot(dLat, dLon)
    }
}
