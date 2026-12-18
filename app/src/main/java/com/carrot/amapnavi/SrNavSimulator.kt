package com.carrot.amapnavi

import android.content.Intent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * 内置全景模拟导航引擎（专为台架 / 安卓模拟器无高德车机版时使用）。
 *
 * 通过发送真实的高德标准广播 `AUTONAVI_STANDARD_BROADCAST_SEND`（10001 引导 / 10065 定位 /
 * 60073 红绿灯读秒 / 99998 车道箭头 / 10042 结束导航），驱动整个 MainActivity、LaneFusion、
 * SrStateAssembler 与高德 3D 底图，100% 复现车机真实导航联动体验：
 *   - 阶段 1（高速匝道出口）：中州大道 4 车道（↑ ↑ ↑ ↗*），520m → 30m 平滑倒数，右侧出口匝道 + 限速 100
 *   - 阶段 2（城区红绿灯路口）：金水路 → 花园路 3 车道（←* ↑ ↗），180m → 25m 倒数 + 红灯读秒 12s→1s→绿灯 25s
 *   - 阶段 3（结束导航恢复自由巡航）：下发 10042 结束导航，验证导航卡片/光柱/出口徽章自动收起
 */
object SrNavSimulator {

    @Volatile var running: Boolean = false
        private set
    @Volatile var mode: String = "off" // "off" | "auto" | "highway" | "city"
        private set
    @Volatile var stageLabel: String = "未运行"
        private set

    @Volatile var simCarGcj: Pair<Double, Double>? = null
        private set
    @Volatile var simDestGcj: Pair<Double, Double>? = null
        private set
    @Volatile var simHeadingDeg: Double? = null
        private set
    @Volatile var simRouteGcj: List<Pair<Double, Double>> = emptyList()
        private set
    @Volatile var simTrackGcj: List<Pair<Double, Double>> = emptyList()
        private set

    private var job: Job? = null

    // 郑州中州大道（南→北高速高架段）→ 匝道右转 → 金水路（东→西城区段）真实 GCJ-02 路径点
    private val highwayRoute = listOf(
        34.7280 to 113.7118,
        34.7340 to 113.7118,
        34.7400 to 113.7119,
        34.7460 to 113.7121,
        34.7515 to 113.7126,
        34.7565 to 113.7142,
        34.7605 to 113.7178,
        34.7632 to 113.7235,
    )

    private val cityRoute = listOf(
        34.7628 to 113.7060,
        34.7629 to 113.6990,
        34.7630 to 113.6920,
        34.7631 to 113.6855,
        34.7631 to 113.6795,
        34.7602 to 113.6788,
        34.7560 to 113.6786,
        34.7510 to 113.6784,
    )

    fun start(act: MainActivity, targetMode: String) {
        stopInternal(act, sendEndBroadcast = false)
        val normalized = when (targetMode) {
            "highway", "city", "auto" -> targetMode
            else -> "auto"
        }
        mode = normalized
        running = true
        val track = ArrayList<Pair<Double, Double>>(64)
        var tick = 0

        job = act.lifecycleScope.launch {
            while (isActive && running) {
                val stage: String
                val stageTick: Int
                when (normalized) {
                    "highway" -> {
                        stage = "highway"
                        stageTick = tick % 24
                    }
                    "city" -> {
                        stage = "city"
                        stageTick = tick % 24
                    }
                    else -> {
                        val cycle = tick % 54
                        when {
                            cycle < 22 -> { stage = "highway"; stageTick = cycle }
                            cycle < 44 -> { stage = "city"; stageTick = cycle - 22 }
                            else -> { stage = "free"; stageTick = cycle - 44 }
                        }
                    }
                }

                when (stage) {
                    "highway" -> {
                        stageLabel = "高速巡航 · 右侧匝道出口 (${stageTick + 1}/22s)"
                        val frac = (stageTick / 22.0).coerceIn(0.0, 0.96)
                        val (pos, hdg) = interpolateAlong(highwayRoute, frac)
                        simRouteGcj = highwayRoute
                        simDestGcj = highwayRoute.last()
                        simCarGcj = pos
                        simHeadingDeg = hdg
                        if (stageTick == 0) track.clear()
                        track.add(pos)
                        if (track.size > 48) track.removeAt(0)
                        simTrackGcj = track.toList()

                        val segDist = (540 - stageTick * 23).coerceAtLeast(30)
                        val remDist = (28400 - stageTick * 240).coerceAtLeast(500)
                        val remTime = (remDist / 22.0).roundToInt().coerceAtLeast(60)

                        sendLocBroadcast(act, pos.first, pos.second, hdg.toFloat(), 88f, "中州大道高架")
                        sendLaneBroadcast(act, "S,S,S,R*")
                        sendTrafficLightClear(act)
                        sendNav10001(
                            act = act,
                            curRoad = "中州大道高架",
                            nextRoad = "金水立交右转出口",
                            icon = 5, // 右前方出口
                            segRemainDis = segDist,
                            routeRemainDis = remDist,
                            routeRemainTime = remTime,
                            routeAllDis = 32000,
                            routeAllTime = 1680,
                            roadType = 0, // 高速/快速路
                            limitSpeed = 100,
                            curSpeed = 88,
                            trafficLights = 2,
                            destLat = highwayRoute.last().first,
                            destLon = highwayRoute.last().second,
                        )
                    }

                    "city" -> {
                        stageLabel = "城区路口 · 红绿灯读秒左转 (${stageTick + 1}/22s)"
                        val frac = (stageTick / 22.0).coerceIn(0.0, 0.85)
                        val (pos, hdg) = interpolateAlong(cityRoute, frac)
                        simRouteGcj = cityRoute
                        simDestGcj = cityRoute.last()
                        simCarGcj = pos
                        simHeadingDeg = hdg
                        if (stageTick == 0) track.clear()
                        track.add(pos)
                        if (track.size > 48) track.removeAt(0)
                        simTrackGcj = track.toList()

                        val segDist = (185 - stageTick * 8).coerceAtLeast(22)
                        val remDist = (4600 - stageTick * 90).coerceAtLeast(400)
                        val remTime = (remDist / 11.0).roundToInt().coerceAtLeast(60)
                        val isGreen = stageTick >= 12
                        val lightSec = if (!isGreen) (12 - stageTick).coerceAtLeast(1) else (26 - (stageTick - 12)).coerceAtLeast(5)

                        sendLocBroadcast(act, pos.first, pos.second, hdg.toFloat(), 48f, "金水路")
                        sendLaneBroadcast(act, "L*,S,R")
                        sendNav10001(
                            act = act,
                            curRoad = "金水路",
                            nextRoad = "花园路左转",
                            icon = 2, // 左转
                            segRemainDis = segDist,
                            routeRemainDis = remDist,
                            routeRemainTime = remTime,
                            routeAllDis = 6200,
                            routeAllTime = 780,
                            roadType = 2, // 城区主干道
                            limitSpeed = 60,
                            curSpeed = 48,
                            trafficLights = 4,
                            destLat = cityRoute.last().first,
                            destLon = cityRoute.last().second,
                        )
                        sendTrafficLightBroadcast(act, isRed = !isGreen, seconds = lightSec)
                    }

                    else -> {
                        stageLabel = "导航已结束 · 自由巡航 (${stageTick + 1}/10s)"
                        if (stageTick == 0) {
                            sendNavEnd(act)
                            simRouteGcj = emptyList()
                            simDestGcj = null
                            simTrackGcj = emptyList()
                        }
                    }
                }
                tick++
                delay(1000L)
            }
        }
    }

    fun stop(act: MainActivity) {
        stopInternal(act, sendEndBroadcast = true)
    }

    private fun stopInternal(act: MainActivity, sendEndBroadcast: Boolean) {
        running = false
        mode = "off"
        stageLabel = "未运行"
        job?.cancel()
        job = null
        simRouteGcj = emptyList()
        simDestGcj = null
        simTrackGcj = emptyList()
        simCarGcj = null
        simHeadingDeg = null
        if (sendEndBroadcast) {
            sendNavEnd(act)
        }
    }

    private fun sendNav10001(
        act: MainActivity,
        curRoad: String,
        nextRoad: String,
        icon: Int,
        segRemainDis: Int,
        routeRemainDis: Int,
        routeRemainTime: Int,
        routeAllDis: Int,
        routeAllTime: Int,
        roadType: Int,
        limitSpeed: Int,
        curSpeed: Int,
        trafficLights: Int,
        destLat: Double,
        destLon: Double,
    ) {
        val intent = Intent("AUTONAVI_STANDARD_BROADCAST_SEND").apply {
            putExtra("KEY_TYPE", 10001)
            putExtra("CUR_ROAD_NAME", curRoad)
            putExtra("NEXT_ROAD_NAME", nextRoad)
            putExtra("ICON", icon)
            putExtra("SEG_REMAIN_DIS", segRemainDis)
            putExtra("ROUTE_REMAIN_DIS", routeRemainDis)
            putExtra("ROUTE_REMAIN_TIME", routeRemainTime)
            putExtra("ROUTE_ALL_DIS", routeAllDis)
            putExtra("ROUTE_ALL_TIME", routeAllTime)
            putExtra("ROAD_TYPE", roadType)
            putExtra("LIMITED_SPEED", limitSpeed)
            putExtra("CUR_SPEED", curSpeed)
            putExtra("ROUTE_REMAIN_LIGHT_COUNT", trafficLights)
            putExtra("arrivePOILatitude", destLat)
            putExtra("arrivePOILongitude", destLon)
        }
        act.sendBroadcast(intent)
    }

    private fun sendLocBroadcast(
        act: MainActivity,
        lat: Double,
        lon: Double,
        heading: Float,
        speedKph: Float,
        roadName: String,
    ) {
        val intent = Intent("AUTONAVI_STANDARD_BROADCAST_SEND").apply {
            putExtra("KEY_TYPE", 10065)
            putExtra("LAT", lat)
            putExtra("LON", lon)
            putExtra("BEARING", heading)
            putExtra("SPEED", speedKph)
            putExtra("ROAD_NAME", roadName)
        }
        act.sendBroadcast(intent)
    }

    private fun sendLaneBroadcast(act: MainActivity, spec: String) {
        val intent = Intent("AUTONAVI_STANDARD_BROADCAST_SEND").apply {
            putExtra("KEY_TYPE", 99998)
            putExtra("LANE_SPEC", spec)
        }
        act.sendBroadcast(intent)
    }

    private fun sendTrafficLightBroadcast(act: MainActivity, isRed: Boolean, seconds: Int) {
        val status = if (isRed) red_light else green_light
        val json = """{"trafficLightInfos":[{"dir":2,"status":$status,"redCountdown":${if (isRed) seconds else 0},"greenCountdown":${if (!isRed) seconds else 0},"waitRound":0}]}"""
        val intent = Intent("AUTONAVI_STANDARD_BROADCAST_SEND").apply {
            putExtra("KEY_TYPE", 60073)
            putExtra("TRAFFIC_LIGHT_INFO", json)
            putExtra("EXTRA_TRAFFIC_LIGHT_STATUS", status)
            putExtra("EXTRA_TRAFFIC_LIGHT_SECONDS", seconds)
        }
        act.sendBroadcast(intent)
        // 同步写入 MainActivity 字段，确保各版高德字段名差异下红绿灯 100% 即时显示
        act.nTrafficLightStatus = status
        act.nTrafficLightSeconds = seconds
        act.nTrafficCnt = 1
        act.lastTrafficRecvTime = System.currentTimeMillis()
    }

    private fun sendTrafficLightClear(act: MainActivity) {
        act.nTrafficLightStatus = 0
        act.nTrafficLightSeconds = 0
        act.nTrafficCnt = 0
    }

    private fun sendNavEnd(act: MainActivity) {
        sendTrafficLightClear(act)
        navLane = NavLane(laneStrArray = arrayOf(), validCount = 0)
        act.naviState.nTBTDist = -1
        act.naviState.szTBTMainText = ""
        act.naviState.szNearDirName = ""
        act.naviState.szPosRoadName = ""
        act.naviState.nGoPosDist = null
        act.naviState.nGoPosTime = null
        act.naviDataTimeout = true
        val end1 = Intent("AUTONAVI_STANDARD_BROADCAST_SEND").apply {
            putExtra("KEY_TYPE", 10042)
            putExtra("NAVI_STATUS", 0)
        }
        val end2 = Intent("AUTONAVI_STANDARD_BROADCAST_SEND").apply {
            putExtra("KEY_TYPE", 10019)
            putExtra("EXTRA_STATE", 9)
        }
        act.sendBroadcast(end1)
        act.sendBroadcast(end2)
    }

    private fun interpolateAlong(
        pts: List<Pair<Double, Double>>,
        frac: Double,
    ): Pair<Pair<Double, Double>, Double> {
        if (pts.size < 2) return (pts.firstOrNull() ?: (34.7466 to 113.6253)) to 0.0
        val segCount = pts.size - 1
        val scaled = frac.coerceIn(0.0, 0.9999) * segCount
        val idx = scaled.toInt().coerceIn(0, segCount - 1)
        val u = scaled - idx
        val a = pts[idx]
        val b = pts[idx + 1]
        val lat = a.first + (b.first - a.first) * u
        val lon = a.second + (b.second - a.second) * u
        val dLat = b.first - a.first
        val dLon = (b.second - a.second) * cos(Math.toRadians(lat))
        val hdg = (Math.toDegrees(atan2(dLon, dLat)) + 360.0) % 360.0
        return (lat to lon) to hdg
    }
}
