package com.carrot.amapnavi

import com.carrot.amapnavi.cpv2.AmapWebRouteClient
import com.carrot.amapnavi.cpv2.CompactFrame
import com.carrot.amapnavi.cpv2.CoordinateConverter
import com.carrot.amapnavi.cpv2.NaviV2Bridge
import com.carrot.amapnavi.cpv2.PhoneLocationClient
import com.carrot.amapnavi.sdk.AmapSdkNavManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * SR + 高德车道级融合状态装配器。
 *
 * 将多路真实数据统一装配为 route_map.html 的 window.updateSr / window.updateNav / window.updateSrPrefs 载荷：
 *  - 主遥测：C3 :7000/ws/compact_state（只读，含 modelV2 / radarState / carState / lateralPlan / carrotNavi）
 *  - 兜底 + 四角激光雷达：UDP 7706 OpState（激光 mm→m，即使 :7000 未连通仍保持实时渲染）
 *  - 车道融合：LaneFusion（高德导航车道 + C3 视觉车道 + 决策侧本车道防抖）
 *  - 导航引导：高德车机版广播（naviState / navLane / 红绿灯读秒 / RouteCompareState / Web 折线）
 *  - 超车与返回状态：OvertakeTracker / OvertakeReturn / overtakeDebug*
 */
object SrStateAssembler {

    private var lastFrameSeq = -1
    private var hzWindowStart = 0L
    private var hzFrameCount = 0
    private var measuredHz = 0f

    fun resetHzStats() {
        lastFrameSeq = -1
        hzWindowStart = 0L
        hzFrameCount = 0
    }

    private var laneChangeStartMs = 0L
    private var lastLcState = "off"

    private val etaFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm", Locale.US)
    }

    fun buildSrJson(act: MainActivity): JSONObject {
        val now = System.currentTimeMillis()
        val op = opStateManager.state

        val carState = NaviV2Bridge.compactLatest("carState")
        val controls = NaviV2Bridge.compactLatest("controlsState")
        val selfdrive = NaviV2Bridge.compactLatest("selfdriveState")
        val longPlan = NaviV2Bridge.compactLatest("longitudinalPlan")
        val modelV2 = NaviV2Bridge.compactLatest("modelV2", 650L)
        val latPlan = NaviV2Bridge.compactLatest("lateralPlan", 800L)
        val radar = NaviV2Bridge.compactLatest("radarState", 550L)
        val carControl = NaviV2Bridge.compactLatest("carControl")
        val carrotMan = NaviV2Bridge.compactLatest("carrotMan")
        val carrotNavi = NaviV2Bridge.compactLatest("carrotNavi")

        // 计算 C3 compact_state 实际帧率（优先使用 WebSocket 接收层真实帧率，避免切换界面暂停恢复时误显 0Hz/1Hz）
        val wireHz = NaviV2Bridge.compactMeasuredHz()
        val sampleFrame = modelV2 ?: carState ?: controls
        if (wireHz > 0.1f) {
            measuredHz = wireHz
        } else if (sampleFrame != null) {
            if (hzWindowStart == 0L) hzWindowStart = now
            if (sampleFrame.sequence != lastFrameSeq) {
                lastFrameSeq = sampleFrame.sequence
                hzFrameCount++
            }
            val dt = now - hzWindowStart
            if (dt >= 1000L) {
                measuredHz = (hzFrameCount * 1000f) / dt.toFloat()
                hzWindowStart = now
                hzFrameCount = 0
            }
        } else if (now - hzWindowStart > 2500L) {
            measuredHz = 0f
            hzFrameCount = 0
            hzWindowStart = now
        }

        val hasCompact = sampleFrame != null
        val hasFreshUdp = op.data_time > 0L && (now - op.data_time) < 5000L
        val source = when {
            hasCompact -> "c3"
            hasFreshUdp -> "udp"
            else -> "idle"
        }

        // ── 1. 本车状态 (ego) ──────────────────────────────────────
        // openpilot carState.vEgoCluster 与 vEgo 单位均为 m/s（见 carrot_man.py: vEgoCluster * 3.6）
        val c3OrUdpKph = if (hasCompact || hasFreshUdp) {
            (carState?.num("vEgoCluster")?.takeIf { it > 0.05f }
                ?: carState?.num("vEgo")?.takeIf { it >= 0f })?.let { it * 3.6f }
                ?: if (op.isOnroad) op.vEgo?.toFloat() else null
        } else {
            null
        }
        val phoneGpsKph = PhoneLocationClient.latest(nowMs = now, ttlMs = 6000L)
            ?.speedKph?.toFloat()?.takeIf { it.isFinite() && it >= 0f }
        val sdkBgFresh = (now - AmapSdkNavManager.currentSpeedUpdatedAtMs) in 0L..6000L
        val sdkSpeedKph = when {
            AmapSdkNavManager.isNavigating && AmapSdkNavManager.currentSpeedKph > 0.5f ->
                AmapSdkNavManager.currentSpeedKph
            AmapSdkNavManager.isNavigating && AmapSdkNavManager.isEmulatorMode ->
                com.carrot.amapnavi.sdk.AmapSdkConfig.readRoutePrefs(act).emulatorSpeedKph.toFloat()
            sdkBgFresh && AmapSdkNavManager.currentSpeedKph > 0.5f ->
                AmapSdkNavManager.currentSpeedKph
            else -> null
        }
        val liveRealKph = c3OrUdpKph ?: phoneGpsKph ?: sdkSpeedKph
        if (AmapSdkNavManager.arrived && !AmapSdkNavManager.isNavigating && (liveRealKph ?: 0f) > 3.5f) {
            AmapSdkNavManager.clearArrivedState()
        }
        val vEgoKph = c3OrUdpKph ?: if (AmapSdkNavManager.arrived && AmapSdkNavManager.arrivedInSimulation) 0f
            else sdkSpeedKph ?: phoneGpsKph ?: carStateFallbackKph()

        // openpilot vCruiseCluster 为 km/h，未激活/未设定哨兵值为 255（需过滤 >= 250）
        val rawCruiseKph = controls?.num("vCruiseCluster")?.takeIf { it in 1f..249f }
            ?: carState?.num("vCruiseCluster")?.takeIf { it in 1f..249f }
            ?: op.vCruise?.toFloat()?.takeIf { it in 1f..249f }
            ?: com.carrot.amapnavi.carState.vCruise.takeIf { it in 1..249 }?.toFloat()
            ?: 0f

        val sdkActive=AmapSdkNavManager.isNavigating
        val limitKph = if(AmapSdkNavManager.keepPanel) (AmapSdkNavManager.roadLimitKph ?: 0).toFloat()
            else act.naviState.nRoadLimitSpeed?.takeIf { it in 10..150 }?.toFloat()
            ?: carrotMan?.int("nRoadLimitSpeed")?.takeIf { it in 20..150 }?.toFloat()
            ?: 0f

        val sdEnabled = selfdrive?.bool("enabled")
        val ctEnabled = controls?.bool("enabled")
        val carrotCruise = carState?.int("carrotCruise") ?: 0
        val udpActive = com.carrot.amapnavi.carState.active || op.engaged

        val latActive = carControl?.bool("latActive")
            ?: (sdEnabled == true || ctEnabled == true || udpActive)
        val longActive = carControl?.bool("longActive")
            ?: (carrotCruise > 0 || sdEnabled == true || ctEnabled == true || udpActive)
        val engaged = latActive || longActive
        val cruiseMode = when {
            latActive && longActive -> "active"
            latActive && !longActive -> "lat_only"
            !latActive && longActive -> "acc_only"
            else -> "standby"
        }
        val cruiseKph = if (engaged || rawCruiseKph in 20f..200f) rawCruiseKph else 0f

        val gear = when (carState?.str("gearShifter")) {
            "park" -> "P"
            "reverse" -> "R"
            "neutral" -> "N"
            "drive", "sport", "low", "eco", "manumatic", "brake" -> "D"
            else -> if (AmapSdkNavManager.isNavigating || vEgoKph > 1.0f) "D" else ""
        }

        val steerDeg = carState?.num("steeringAngleDeg")
            ?: op.steer_angle
            ?: 0f

        val curvature = controls?.num("curvature")
            ?: controls?.num("desiredCurvature")
            ?: (carControl?.map("actuators")?.get("curvature") as? Number)?.toFloat()
            ?: op.max_curve?.let { it * 0.002f }
            ?: 0f

        val aEgo = carState?.num("aEgo")
            ?: (carControl?.map("actuators")?.get("accel") as? Number)?.toFloat()
            ?: 0f
        val longAccels = longPlan?.floatList("accels")
        val planAccel = longAccels?.firstOrNull() ?: aEgo
        val planAccelsJson = JSONArray()
        if (longAccels != null && longAccels.isNotEmpty()) {
            val sampleCount = minOf(8, longAccels.size)
            val denom = (sampleCount - 1).coerceAtLeast(1)
            for (si in 0 until sampleCount) {
                val idx = ((si.toFloat() / denom) * (longAccels.size - 1)).toInt().coerceIn(0, longAccels.size - 1)
                planAccelsJson.put(round2(longAccels[idx]))
            }
        }
        val gasPressed = carState?.bool("gasPressed") == true
        val brakePressed = (carState?.bool("brakePressed") == true) || op.break_press
        val brakeHoldActive = (carState?.bool("brakeHoldActive") == true) || ((carState?.int("softHoldActive") ?: 0) > 0)
        val allowThrottle = longPlan?.bool("allowThrottle") ?: true
        val xState = longPlan?.str("xState").orEmpty()
        val activeLaneLine = controls?.bool("activeLaneLine") == true

        val manualLcActive = (srManualLcAction != LaneChangeAction.KEEP && now < srManualLcUntilMs)
        val leftBlinker = (carState?.bool("leftBlinker") == true) ||
            (manualLcActive && srManualLcAction == LaneChangeAction.LEFT) ||
            (act.overtakeCmdSent && act.overtakeAction == LaneChangeAction.LEFT)
        val rightBlinker = (carState?.bool("rightBlinker") == true) ||
            (manualLcActive && srManualLcAction == LaneChangeAction.RIGHT) ||
            (act.overtakeCmdSent && act.overtakeAction == LaneChangeAction.RIGHT)
        val brakeLights = (carState?.bool("brakeLights") == true) || brakePressed || (aEgo < -0.6f)

        val leftBlind = (carState?.bool("leftBlindspot") == true) || op.left_blindspot || op.blind_car_l || op.lidar_lblind
        val rightBlind = (carState?.bool("rightBlindspot") == true) || op.right_blindspot || op.blind_car_r || op.lidar_rblind

        val leftLineType = resolveLineType(carState?.int("leftLaneLine"), op.blind_lane_l, left_lane_type)
        val rightLineType = resolveLineType(carState?.int("rightLaneLine"), op.blind_lane_r, right_lane_type)

        val baseLcState = latPlan?.str("laneChangeState") ?: atcStateToStr(op.atc_state)
        val rawLcState = if (baseLcState == "off" && manualLcActive) "preLaneChange" else baseLcState
        val rawLcDir = latPlan?.str("laneChangeDirection")?.takeIf { it != "none" } ?: when {
            manualLcActive && srManualLcAction == LaneChangeAction.LEFT -> "left"
            manualLcActive && srManualLcAction == LaneChangeAction.RIGHT -> "right"
            rawLcState != "off" && leftBlinker -> "left"
            rawLcState != "off" && rightBlinker -> "right"
            rawLcState != "off" && act.overtakeAction == LaneChangeAction.LEFT -> "left"
            rawLcState != "off" && act.overtakeAction == LaneChangeAction.RIGHT -> "right"
            else -> "none"
        }
        if (rawLcState == "laneChangeStarting" && lastLcState != "laneChangeStarting") {
            laneChangeStartMs = now
        } else if (rawLcState == "off") {
            laneChangeStartMs = 0L
        }
        lastLcState = rawLcState
        val lcProgress = when (rawLcState) {
            "preLaneChange" -> 0.10f
            "laneChangeStarting" -> {
                val elapsed = if (laneChangeStartMs > 0L) (now - laneChangeStartMs) / 3400f else 0.35f
                elapsed.coerceIn(0.15f, 0.85f)
            }
            "laneChangeFinishing" -> 0.92f
            else -> 0f
        }

        val holdText = when {
            AmapSdkNavManager.arrived -> "已到达目的地"
            carState?.bool("brakeHoldActive") == true -> "驻车保持"
            (carState?.int("softHoldActive") ?: 0) > 0 -> "柔停保持"
            carState?.str("gearShifter") == "park" -> "P 挡驻车"
            !hasCompact && !hasFreshUdp && AmapSdkNavManager.isNavigating && AmapSdkNavManager.isEmulatorMode -> "高德模拟导航中"
            !hasCompact && !hasFreshUdp && AmapSdkNavManager.isNavigating -> "高德导航中"
            !hasCompact && !hasFreshUdp -> "等待 C3 连接"
            else -> ""
        }

        // ── 2. 周围车辆融合 (先组装供车道稳定器做邻车证明 & 遮挡免疫) ──
        val carsJson = buildCarsArray(radar, modelV2, op, vEgoKph, leftBlind, rightBlind)
        val neighbors = ArrayList<SrLaneStabilizer.NeighborCar>(carsJson.length())
        for (ci in 0 until carsJson.length()) {
            val c = carsJson.optJSONObject(ci) ?: continue
            neighbors.add(
                SrLaneStabilizer.NeighborCar(
                    xRight = c.optDouble("x", 0.0).toFloat(),
                    zM = c.optDouble("z", 0.0).toFloat(),
                    vKph = c.optDouble("vKph", 0.0).toFloat(),
                    isLidar = c.optString("src") == "lidar",
                )
            )
        }

        // ── 3. modelV2 车道线 & 规划路径 + 物理约束车道稳定器 ──────
        val lanesJson = JSONArray()
        val laneProbsJson = JSONArray()
        val modelLaneLines = modelV2?.listOfMaps("laneLines")
        val modelLaneProbs = modelV2?.floatList("laneLineProbs")
        if (modelLaneLines != null && modelLaneLines.size >= 4) {
            for (i in 0 until 4) {
                lanesJson.put(xyzToPairs(modelLaneLines[i]))
                laneProbsJson.put((modelLaneProbs?.getOrNull(i) ?: 0f).toDouble())
            }
        } else {
            for (i in 0 until 4) {
                lanesJson.put(JSONArray())
                laneProbsJson.put(0.0)
            }
        }

        val pathMap = latPlan?.map("position") ?: modelV2?.map("position")
        val pathJson = if (pathMap != null) xyzToPairs(pathMap) else JSONArray()

        val nl = if(AmapSdkNavManager.isNavigating) AmapSdkNavManager.srLaneDiagram() ?: NavLane(emptyArray(),0) else navLane
        val navCnt = nl.validCount.coerceAtLeast(0)
        val carrotLaneCount = (carrotNavi?.map("laneCurrent")?.get("count") as? Number)?.toInt() ?: 0
        val manualCnt = webManualLaneCount ?: 0
        val effectiveNavCnt: Int = when {
            manualCnt in 1..6 -> manualCnt
            navCnt in 1..16 -> navCnt
            carrotLaneCount in 1..16 -> carrotLaneCount
            else -> 0
        }
        val decFresh = decisionEgoIdx >= 0 && (now - decisionEgoIdxTs) in 0..4000L
        val visionEgoHint: Int? = if (hasFreshUdp) {
            val vc = vLaneResult.laneCnt
            val lid = vLaneResult.leftLaneId
            val rid = vLaneResult.rightLaneId
            if (vc in 1..7 && lid in 1..vc) {
                when {
                    effectiveNavCnt <= 0 || vc == effectiveNavCnt -> (lid - 1)
                    lid == 1 && vLaneResult.leftLaneCnt <= 0 -> 0
                    rid == 1 && vLaneResult.rightLaneCnt <= 0 -> (effectiveNavCnt - 1)
                    else -> null
                }
            } else null
        } else null
        val navEgoHint = when {
            effectiveNavCnt > 0 && decFresh && decisionEgoIdx in 0 until effectiveNavCnt -> decisionEgoIdx
            visionEgoHint != null -> visionEgoHint
            else -> null
        }

        val p0 = modelLaneProbs?.getOrNull(0) ?: 0f
        val p1 = modelLaneProbs?.getOrNull(1) ?: 0f
        val p2 = modelLaneProbs?.getOrNull(2) ?: 0f
        val p3 = modelLaneProbs?.getOrNull(3) ?: 0f
        val edges = modelV2?.listOfMaps("roadEdges")
        val edgeStds = modelV2?.floatList("roadEdgeStds")

        val yL0 = if (p0 > 0.25f) sampleXyzYAt(modelLaneLines?.getOrNull(0), 6f) else null
        val yL1 = if (p1 > 0.25f) sampleXyzYAt(modelLaneLines?.getOrNull(1), 6f) else null
        val yR1 = if (p2 > 0.25f) sampleXyzYAt(modelLaneLines?.getOrNull(2), 6f) else null
        val yR3 = if (p3 > 0.25f) sampleXyzYAt(modelLaneLines?.getOrNull(3), 6f) else null
        val yEdgeL = sampleXyzYAt(edges?.getOrNull(0), 6f) ?: sampleXyzYAt(edges?.getOrNull(0), 10f)
        val yEdgeR = sampleXyzYAt(edges?.getOrNull(1), 6f) ?: sampleXyzYAt(edges?.getOrNull(1), 10f)
        val edgeStdL = edgeStds?.getOrNull(0) ?: 9f
        val edgeStdR = edgeStds?.getOrNull(1) ?: 9f

        val leftSolidEdge = (leftLineType == 1) && p0 < 0.22f
        val rightSolidEdge = (rightLineType == 1) && p3 < 0.22f
        val guardedNavEgoHint = when {
            leftSolidEdge && navEgoHint != null && navEgoHint > 0 -> null
            rightSolidEdge && effectiveNavCnt > 0 && navEgoHint != null && navEgoHint < effectiveNavCnt - 1 -> null
            else -> navEgoHint
        }
        val curRoadName = act.naviState.szPosRoadName.orEmpty()

        val stab = SrLaneStabilizer.update(
            SrLaneStabilizer.Input(
                nowMs = now,
                navCnt = effectiveNavCnt,
                navEgoIdxHint = guardedNavEgoHint,
                isHighway = act.rawRoadType==0 || act.rawRoadType==6,
                generation=if(AmapSdkNavManager.isNavigating)AmapSdkNavManager.activeRouteGeneration else -1L,
                manual=manualCnt in 1..6,
                vEgoKph = vEgoKph,
                yL1 = yL1,
                yR1 = yR1,
                p0 = p0,
                p3 = p3,
                yEdgeL = yEdgeL,
                yEdgeR = yEdgeR,
                edgeStdL = edgeStdL,
                edgeStdR = edgeStdR,
                laneChangeState = rawLcState,
                laneChangeDir = rawLcDir,
                neighbors = neighbors,
                yL0 = yL0,
                yR3 = yR3,
                leftSolid = (leftLineType == 1),
                rightSolid = (rightLineType == 1),
                roadName = curRoadName,
            )
        )
        val resolvedLaneCount = stab.laneCount
        val resolvedEgoIdx = stab.egoLaneIdx
        val laneArrows = if(navCnt==resolvedLaneCount)buildLaneArrows(nl, resolvedLaneCount) else JSONArray()

        // ── 5. 导航 TBT + 分叉再分叉 + 电子眼/区间测速 + 多相位红绿灯 ──
        val navJson = buildNavInfoJson(act, carrotMan, carrotNavi, op)
        val signalJson = buildSignalJson(act, carrotNavi)
        val cameraJson = buildCameraJson(act, now)

        // ── 6. 超车 / 返回 / 预警状态 ─────────────────────────────
        val overtakeJson = buildOvertakeJson(act, selfdrive, leftBlinker, rightBlinker, leftBlind, rightBlind, aEgo)

        val code=if(AmapSdkNavManager.isNavigating) AmapSdkNavManager.srStep()?.roadCode else act.rawRoadType
        val roadClass=com.carrot.amapnavi.sdk.SrRoadContext.category(code)
        val hasEmergencyLane = (roadClass == "highway")
        val isElevated = (roadClass == "expressway") ||
            curRoadName.contains("高架") || curRoadName.contains("立交") ||
            curRoadName.contains("大桥") || curRoadName.contains("快速")

        return JSONObject().apply {
            put("source", source)
            put("hz", round1(measuredHz))
            put("isHighway", act.bHighWay)
            put("roadClass", roadClass)
            put("hasEmergencyLane", hasEmergencyLane)
            put("isElevated", isElevated)
            put("laneCount", resolvedLaneCount)
            put("egoLaneIdx", resolvedEgoIdx)
            put("laneWidthM", round2(stab.laneWidthM))
            put("laneArrows", laneArrows)
            put("lanes", lanesJson)
            put("laneProbs", laneProbsJson)
            put("path", pathJson)
            put("cars", carsJson)
            put("nav", navJson)
            put("signal", signalJson ?: JSONObject.NULL)
            put("camera", cameraJson ?: JSONObject.NULL)
            put("overtake", overtakeJson)
            put("ego", JSONObject().apply {
                put("vKph", round1(vEgoKph))
                put("cruiseKph", round1(cruiseKph))
                put("limitKph", round1(limitKph))
                val speed=carrotNavi?.map("speed")
                val legacyOnline=(carrotMan?.int("activeCarrot") ?: 0)>1
                val rx=if(!NaviV2Bridge.isNaviV2 && legacyOnline)carrotMan?.int("nRoadLimitSpeed")
                    else if(NaviV2Bridge.isNaviV2 && carrotNavi?.bool("connected")==true && speed?.get("roadLimitValid")==true)
                    (speed["roadLimitKph"] as? Number)?.toInt() else null
                val tx=if(NaviV2Bridge.isNaviV2)NaviV2Bridge.sentLimitKph() else UdpService.recentLimit()
                put("limitTx",if(sdkActive)tx ?: 0 else 0)
                put("limitRx",rx ?: 0)
                put("limitV2",NaviV2Bridge.isNaviV2)
                put("limitOnline",if(NaviV2Bridge.isNaviV2)carrotNavi?.bool("connected")==true else legacyOnline)
                put("engaged", engaged)
                put("latActive", latActive)
                put("longActive", longActive)
                put("cruiseMode", cruiseMode)
                put("carrotCruise", carrotCruise)
                put("gear", gear)
                put("steerDeg", round1(steerDeg))
                put("curvature", round4(curvature))
                put("leftBlinker", leftBlinker)
                put("rightBlinker", rightBlinker)
                put("brakeLights", brakeLights)
                put("leftBlind", leftBlind)
                put("rightBlind", rightBlind)
                put("leftLineType", leftLineType)
                put("rightLineType", rightLineType)
                put("laneChangeState", rawLcState)
                put("laneChangeDir", rawLcDir)
                put("laneChangeProgress", round2(lcProgress))
                put("aEgo", round2(aEgo))
                put("planAccel", round2(planAccel))
                put("planAccels", planAccelsJson)
                put("gasPressed", gasPressed)
                put("brakePressed", brakePressed)
                put("brakeHold", brakeHoldActive)
                put("allowThrottle", allowThrottle)
                put("xState", xState)
                put("activeLaneLine", activeLaneLine)
                put("holdText", holdText)
            })
        }
    }

    /** 组装高德底图导航位置/折线/轨迹载荷（供 window.updateNav，约 2Hz）。签名未变时提前返回 null。 */
    fun buildMapNavPayload(
        northUp: Boolean,
        fit: Boolean,
        lastSig: String? = null,
    ): Pair<String, JSONObject>? {
        val route = AmapWebRouteClient.displaySnapshot()
        val track = PhoneLocationClient.trackSnapshot()
        val fix = PhoneLocationClient.latest()
        val guide = RouteCompareState.guide
        val simOn = SrNavSimulator.running
        val sdkOn = AmapSdkNavManager.isNavigating || AmapSdkNavManager.activeRouteGcj.size >= 2

        fun inChina(p: Pair<Double, Double>?): Pair<Double, Double>? =
            p?.takeIf { it.first in 15.0..55.0 && it.second in 72.0..136.0 }

        val sdkCar = if (sdkOn) {
            val la = AmapSdkNavManager.currentLatGcj
            val lo = AmapSdkNavManager.currentLonGcj
            if (la != null && lo != null) inChina(la to lo) else null
        } else null

        val carGcj = (if (simOn) SrNavSimulator.simCarGcj else null)
            ?: sdkCar
            ?: inChina(guide?.let { g ->
                if (g.carLatGcj != null && g.carLonGcj != null) g.carLatGcj to g.carLonGcj else null
            })
            ?: inChina(fix?.let {
                CoordinateConverter.wgs84ToGcj02(it.latitude, it.longitude)
            }) ?: inChina(PhoneLocationClient.latestLooseGcj())

        val sdkRouteGcj = if (sdkOn && AmapSdkNavManager.activeRouteGcj.size >= 2) {
            AmapSdkNavManager.activeRouteGcj
        } else null
        val routeGcj = (if (simOn && SrNavSimulator.simRouteGcj.size >= 2) SrNavSimulator.simRouteGcj else null)
            ?: sdkRouteGcj
            ?: route?.polylineGcj
            ?: emptyList()
        val simTrack = if (simOn) SrNavSimulator.simTrackGcj else null
        val sdkTrack = if (!simOn && sdkOn && AmapSdkNavManager.activeTrackGcj.isNotEmpty()) AmapSdkNavManager.activeTrackGcj else null
        val trackSize = simTrack?.size ?: sdkTrack?.size ?: track.size
        val sdkDest = if (sdkOn) AmapSdkNavManager.activeDest?.let { it.latGcj to it.lonGcj } else null
        val destGcj = (if (simOn) SrNavSimulator.simDestGcj else null)
            ?: sdkDest
            ?: route?.destGcj ?: guide?.let { g ->
            if (g.destLatGcj != null && g.destLonGcj != null) g.destLatGcj to g.destLonGcj else null
        }
        val heading = (if (simOn) SrNavSimulator.simHeadingDeg else null)
            ?: (if (sdkOn) AmapSdkNavManager.currentBearing.toDouble() else null)
            ?: guide?.carHeadingDeg?.toDouble()
            ?: fix?.headingDeg
            ?: PhoneLocationClient.latestLoose()?.headingDeg
            ?: 0.0

        val carText = carGcj?.let { String.format(Locale.US, "%.5f,%.5f", it.first, it.second) } ?: "-"
        val destText = destGcj?.let { String.format(Locale.US, "%.5f,%.5f", it.first, it.second) } ?: "-"
        val genTag = when {
            simOn -> "sim"
            sdkOn -> "sdk:${AmapSdkNavManager.activeRouteGeneration}"
            else -> "${route?.generation ?: -1L}"
        }
        val sig = "$genTag|${routeGcj.size}|$trackSize|$carText|$destText|${heading.toInt()}|$northUp|$fit"
        if (lastSig != null && sig == lastSig) return null

        val trackGcj = simTrack ?: sdkTrack ?: track.map { CoordinateConverter.wgs84ToGcj02(it.lat, it.lon) }
        val obj = JSONObject().apply {
            put("route", toLngLatArray(routeGcj))
            put("track", toLngLatArray(trackGcj))
            put("car", pointArray(carGcj))
            put("dest", pointArray(destGcj))
            put("heading", heading)
            put("northUp", northUp)
            put("fit", fit)
        }
        return sig to obj
    }

    /** 组装菜单/快捷开关实时同步载荷（供 window.updateSrPrefs）。 */
    fun buildPrefsJson(act: MainActivity): JSONObject {
        val ovtOn = if (act.bHighWay) act.app_overtake else act.app_road_overtake
        return JSONObject().apply {
            put("hwOvertake", act.app_overtake)
            put("roadOvertake", act.app_road_overtake)
            put("returnLane", webReturnToLane)
            put("overtakeEnabled", ovtOn)
            put("overtakeMode", act.overtake_mode)
            put("roadLimitOffset", act.nRoadLimitOffset)
            put("isHighway", act.bHighWay)
        }
    }

    // ──────────────────────── 辅助装配函数 ────────────────────────

    private fun carStateFallbackKph(): Float =
        if (com.carrot.amapnavi.carState.vEgo > 0) com.carrot.amapnavi.carState.vEgo.toFloat() else 0f

    private fun resolveLineType(c3Type: Int?, cpSolid: Boolean, appType: Int): Int {
        if (cpSolid) return 1
        if (c3Type != null && c3Type > 0) return if (c3Type >= 2) 1 else 0
        if (appType >= 1) return 1
        return 0
    }

    private fun atcStateToStr(atc: Int?): String = when (atc) {
        PreLaneChange -> "preLaneChange"
        LaneChangeStarting -> "laneChangeStarting"
        LaneChangeFinishing -> "laneChangeFinishing"
        else -> "off"
    }

    private fun buildLaneArrows(nl: NavLane, laneCount: Int): JSONArray {
        val arr = JSONArray()
        if (nl.validCount > 0 && nl.laneStrArray.isNotEmpty()) {
            val count = minOf(nl.validCount, laneCount)
            for (i in 0 until count) {
                val raw = nl.laneStrArray.getOrNull(i).orEmpty()
                val advised = raw.contains("*")
                val clean = raw.replace("*", "").trim()
                val tokens = clean.split('/').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                val blocked = tokens.contains("X") || clean.endsWith("(X)")
                val isVar = tokens.contains("V")
                val hasS = tokens.contains("S")
                val hasL = tokens.contains("L")
                val hasR = tokens.contains("R")
                val hasU = tokens.contains("U")
                val (icon, kind) = when {
                    blocked -> "✕" to "blocked"
                    isVar -> "↕" to "variable"
                    hasS && hasL && hasR -> "↖↑↗" to "slr"
                    hasS && hasL && hasU -> "↶↖↑" to "slu"
                    hasS && hasL -> "↖↑" to "sl"
                    hasS && hasR -> "↑↗" to "sr"
                    hasL && hasR -> "←→" to "lr"
                    hasS && hasU -> "↶↑" to "su"
                    hasL && hasU -> "↶←" to "lu"
                    hasR && hasU -> "→↷" to "ru"
                    hasU -> "↶" to "uturn"
                    hasL -> "←" to "left"
                    hasR -> "→" to "right"
                    else -> "↑" to "straight"
                }
                arr.put(JSONObject().apply {
                    put("icon", icon)
                    put("kind", kind)
                    put("ok", !blocked)
                    put("advised", advised)
                    if(advised) put("white",AmapSdkNavManager.srHighlight(nl,i).orEmpty())
                })
            }
        }
        return arr
    }

    private fun xyzToPairs(xyz: Map<String, Any?>): JSONArray {
        val xs = (xyz["x"] as? List<*>) ?: return JSONArray()
        val ys = (xyz["y"] as? List<*>) ?: return JSONArray()
        val n = minOf(xs.size, ys.size)
        if (n < 2) return JSONArray()
        val out = JSONArray()
        // 取约 12 个采样点（JS 侧拟合平滑三次曲线，体积减半、WebView 解析耗时减半且弧度无损）
        val step = if (n > 13) (n / 12).coerceAtLeast(1) else 1
        var i = 0
        while (i < n) {
            val z = (xs[i] as? Number)?.toFloat() ?: break
            val x = (ys[i] as? Number)?.toFloat() ?: break
            if (z.isFinite() && x.isFinite() && z in -5f..210f && abs(x) < 40f) {
                out.put(JSONArray().apply {
                    put(round2(z))
                    put(round2(x))
                })
            }
            if (i == n - 1) break
            i = minOf(i + step, n - 1)
        }
        return out
    }

    private fun sampleXyzYAt(xyz: Map<String, Any?>?, zTarget: Float): Float? {
        if (xyz == null) return null
        val xs = xyz["x"] as? List<*> ?: return null
        val ys = xyz["y"] as? List<*> ?: return null
        val n = minOf(xs.size, ys.size)
        if (n < 2) return null
        for (i in 0 until n - 1) {
            val x0 = (xs[i] as? Number)?.toFloat() ?: continue
            val x1 = (xs[i + 1] as? Number)?.toFloat() ?: continue
            if (x1 >= zTarget) {
                val y0 = (ys[i] as? Number)?.toFloat() ?: return null
                val y1 = (ys[i + 1] as? Number)?.toFloat() ?: return null
                val u = if (x1 - x0 > 0.01f) ((zTarget - x0) / (x1 - x0)).coerceIn(0f, 1f) else 0f
                return y0 + (y1 - y0) * u
            }
        }
        return (ys[n - 1] as? Number)?.toFloat()
    }

    private fun buildCarsArray(
        radar: CompactFrame?,
        modelV2: CompactFrame?,
        op: OpState,
        vEgoKph: Float,
        leftBlind: Boolean,
        rightBlind: Boolean,
    ): JSONArray {
        val out = JSONArray()
        val seenTrackIds = HashSet<Int>()
        val acceptedPos = ArrayList<Pair<Float, Float>>(16)
        var hasRadarLead = false
        val modelEdges = modelV2?.listOfMaps("roadEdges")
        val modelEdgeStds = modelV2?.floatList("roadEdgeStds")
        val edgeStdL = modelEdgeStds?.getOrNull(0) ?: 9f
        val edgeStdR = modelEdgeStds?.getOrNull(1) ?: 9f

        fun isCrowded(xR: Float, zM: Float): Boolean {
            for (p in acceptedPos) {
                if (abs(p.first - xR) < 2.35f && abs(p.second - zM) < 7.0f) return true
            }
            return false
        }

        fun addRadarLead(
            lead: Map<String, Any?>?,
            idPrefix: String,
            role: String,
            cutIn: Boolean = false,
        ) {
            if (lead == null) return
            val status = lead["status"] as? Boolean ?: false
            if (!status) return
            val dRel = (lead["dRel"] as? Number)?.toFloat() ?: return
            // 前视雷达/视觉 dRel 为本车前杠到目标车尾净距；侧车驶过前杠后 (< -2.2m) 立即释放避免滞留，远端放宽至 175m
            val minDRel = if (role == "lead1") -1.0f else -2.2f
            if (!dRel.isFinite() || dRel < minDRel || dRel > 175f) return
            // radarState.yRel 为左正，SR 为右正 → 取负！
            val yRelLeft = (lead["yRel"] as? Number)?.toFloat() ?: 0f
            val xRight = (-yRelLeft).coerceIn(-16f, 16f)
            val trackId = (lead["radarTrackId"] as? Number)?.toInt() ?: -1
            if (trackId >= 0 && !seenTrackIds.add(trackId)) return
            val vLeadMps = (lead["vLead"] as? Number)?.toFloat() ?: 0f
            val vRelMps = (lead["vRel"] as? Number)?.toFloat() ?: (vLeadMps - vEgoKph / 3.6f)
            val vLeadKph = vLeadMps * 3.6f
            val isRadarOnly = (lead["radar"] as? Boolean) == true
            val modelProb = (lead["modelProb"] as? Number)?.toFloat() ?: 0f

            // 过滤护栏/路沿外侧的雷达幽灵车（仅对侧车生效，绝不过滤正前车 lead1！）
            if (role != "lead1") {
                val zSample = dRel.coerceIn(4f, 60f)
                if (edgeStdL < 2.0f) {
                    val eL = sampleXyzYAt(modelEdges?.getOrNull(0), zSample)
                    if (eL != null && xRight < eL - 0.15f) return
                }
                if (edgeStdR < 2.0f) {
                    val eR = sampleXyzYAt(modelEdges?.getOrNull(1), zSample)
                    if (eR != null && xRight > eR + 0.15f) return
                }
                // 高速行驶时过滤纯雷达无视觉佐证的静止护栏/路牌反射点
                if (vEgoKph > 35f && isRadarOnly && modelProb < 0.35f && vLeadKph < 10f && abs(xRight) > 1.8f) return
            }

            // 正前车保持精确物理中心距 (+4.65m) 防跟车穿模；侧车适当拉近 (+1.0m) 抵消长车/雷达质心偏远观感
            val zCenter = if (role == "lead1") (dRel + 4.65f) else (dRel + 1.0f)
            if (role != "lead1" && isCrowded(xRight, zCenter)) return
            val aRel = (lead["aRel"] as? Number)?.toFloat() ?: 0f
            val fcw = (lead["fcw"] as? Boolean) == true
            val id = if (trackId >= 0) "rt_$trackId" else idPrefix
            val isBraking = aRel < -1.2f || (vLeadKph < 8f && dRel < 35f)
            hasRadarLead = true
            acceptedPos.add(xRight to zCenter)
            out.put(JSONObject().apply {
                put("id", id)
                put("x", round2(xRight))
                put("z", round2(zCenter))
                put("dRel", round1(dRel))
                put("vRel", round2(vRelMps))
                put("vKph", round1(vLeadKph))
                put("aRel", round2(aRel))
                put("role", role)
                put("src", if ((lead["radar"] as? Boolean) == true) "radar" else "c3")
                put("fcw", fcw)
                put("cutIn", cutIn)
                put("danger", fcw)
                put("brakeLights", isBraking)
            })
        }

        if (radar != null) {
            addRadarLead(radar.map("leadOne"), "lead1", "lead1")
            addRadarLead(radar.map("leadTwo"), "lead2", "other")
            addRadarLead(radar.map("leadLeft"), "leadL", "left")
            addRadarLead(radar.map("leadRight"), "leadR", "right")
            radar.listOfMaps("leadsCutIn")?.forEachIndexed { idx, m ->
                addRadarLead(m, "cutin_$idx", "other", cutIn = true)
            }
            radar.listOfMaps("leadsLeft")?.take(3)?.forEachIndexed { idx, m ->
                addRadarLead(m, "ll_$idx", "left")
            }
            radar.listOfMaps("leadsRight")?.take(3)?.forEachIndexed { idx, m ->
                addRadarLead(m, "lr_$idx", "right")
            }
            radar.listOfMaps("leadsLeft2")?.take(2)?.forEachIndexed { idx, m ->
                addRadarLead(m, "ll2_$idx", "left")
            }
            radar.listOfMaps("leadsRight2")?.take(2)?.forEachIndexed { idx, m ->
                addRadarLead(m, "lr2_$idx", "right")
            }
            radar.listOfMaps("leadsCenter")?.take(2)?.forEachIndexed { idx, m ->
                addRadarLead(m, "lc_$idx", "other")
            }
        }
        if (!hasRadarLead && modelV2 != null) {
            // 若 radarState 未检出车辆，用 modelV2.leadsV3 补视觉前车
            val leadsV3 = modelV2.listOfMaps("leadsV3")
            leadsV3?.firstOrNull()?.let { l0 ->
                val prob = (l0["prob"] as? Number)?.toFloat() ?: 0f
                val xs = l0["x"] as? List<*>
                val ys = l0["y"] as? List<*>
                val vs = l0["v"] as? List<*>
                val d = (xs?.firstOrNull() as? Number)?.toFloat()
                if (prob >= 0.45f && d != null && d in 1f..175f) {
                    val xRight = ((ys?.firstOrNull() as? Number)?.toFloat() ?: 0f)
                    val vKph = ((vs?.firstOrNull() as? Number)?.toFloat() ?: 0f) * 3.6f
                    hasRadarLead = true
                    out.put(JSONObject().apply {
                        put("id", "m_lead1")
                        put("x", round2(xRight))
                        put("z", round2(d + 4.65f))
                        put("dRel", round1(d))
                        put("vKph", round1(vKph))
                        put("role", "lead1")
                        put("src", "c3")
                    })
                }
            }
        }

        // UDP OpState 兜底（当 :7000 尚未连通时依然能渲染前车与左右前车）
        if (!hasRadarLead) {
            if (op.lead1 && op.drel != null && op.drel!! in 1..140) {
                out.put(JSONObject().apply {
                    put("id", "op_lead1")
                    put("x", 0.0)
                    put("z", op.drel!!.toDouble())
                    put("vKph", (op.vlead ?: (vEgoKph.toInt() + (op.vrel ?: 0))).coerceAtLeast(0))
                    put("role", "lead1")
                    put("src", "radar")
                })
            }
            if (op.l_lead && op.l_drel != null && op.l_drel!! in 1..110) {
                out.put(JSONObject().apply {
                    put("id", "op_l_lead")
                    put("x", -3.55)
                    put("z", op.l_drel!!.toDouble())
                    put("vKph", (op.l_vlead ?: (vEgoKph.toInt() + (op.l_vrel ?: 0))).coerceAtLeast(0))
                    put("role", "left")
                    put("src", "radar")
                })
            }
            if (op.r_lead && op.r_drel != null && op.r_drel!! in 1..110) {
                out.put(JSONObject().apply {
                    put("id", "op_r_lead")
                    put("x", 3.55)
                    put("z", op.r_drel!!.toDouble())
                    put("vKph", (op.r_vlead ?: (vEgoKph.toInt() + (op.r_vrel ?: 0))).coerceAtLeast(0))
                    put("role", "right")
                    put("src", "radar")
                })
            }
        }

        // 四角激光雷达目标（mm → m，左右符号按角位强制对齐，并按路沿边缘宽度过滤高速护栏/隔离带误报）
        val modelLinesForLidar = modelV2?.listOfMaps("laneLines")
        val modelProbsForLidar = modelV2?.floatList("laneLineProbs")
        val lidarLeftBorder = if ((modelProbsForLidar?.getOrNull(1) ?: 0f) > 0.25f) {
            sampleXyzYAt(modelLinesForLidar?.getOrNull(1), 6f) ?: -1.78f
        } else -1.78f
        val lidarRightBorder = if ((modelProbsForLidar?.getOrNull(2) ?: 0f) > 0.25f) {
            sampleXyzYAt(modelLinesForLidar?.getOrNull(2), 6f) ?: 1.78f
        } else 1.78f
        val lidarEdgeL6 = if (edgeStdL < 1.55f) sampleXyzYAt(modelEdges?.getOrNull(0), 6f) else null
        val lidarEdgeR6 = if (edgeStdR < 1.55f) sampleXyzYAt(modelEdges?.getOrNull(1), 6f) else null
        val lidarGapL = lidarEdgeL6?.let { (lidarLeftBorder - it).coerceAtLeast(0f) }
        val lidarGapR = lidarEdgeR6?.let { (it - lidarRightBorder).coerceAtLeast(0f) }

        fun addLidarCorner(
            id: String,
            online: Boolean,
            drelMm: Int?,
            xrelMm: Int?,
            vrelKph: Int?,
            isLeft: Boolean,
            isRear: Boolean,
            blind: Boolean,
        ) {
            if (!online || drelMm == null || drelMm == 0) return
            val zM = drelMm / 1000f
            if (isRear && (zM >= 0f || zM < -12f)) return
            if (!isRear && (zM <= 0f || zM > 52f)) return
            val rawLat = xrelMm?.let { abs(it) / 1000f }
            if (rawLat != null && rawLat > 5.5f) return
            // 边缘宽度 < 2.25m 说明该侧已贴护栏/路沿、物理上没有行车道 → 丢弃护栏激光误报幽灵车
            if (isLeft && lidarGapL != null && lidarGapL < 2.25f) return
            if (!isLeft && lidarGapR != null && lidarGapR < 2.25f) return
            if (isLeft && lidarEdgeL6 != null && rawLat != null && -rawLat < lidarEdgeL6 - 0.10f) return
            if (!isLeft && lidarEdgeR6 != null && rawLat != null && rawLat > lidarEdgeR6 + 0.10f) return
            val targetVKph = (vEgoKph + (vrelKph ?: 0)).coerceAtLeast(0f)
            // 高速巡航时过滤相对地速接近静止的护栏柱/路牌激光点
            if (vEgoKph > 40f && vrelKph != null && targetVKph < 10f) return
            val latMag = if (rawLat != null && rawLat >= 1.6f) rawLat else 3.55f
            val xM = if (isLeft) -latMag else latMag
            val danger = blind || abs(zM) < 10f
            out.put(JSONObject().apply {
                put("id", id)
                put("x", round2(xM))
                put("z", round2(zM))
                put("vKph", round1(targetVKph))
                put("role", if (isLeft) "left" else "right")
                put("src", "lidar")
                put("danger", danger)
            })
        }

        addLidarCorner("lid_lf", op.lidar_l, op.lf_drel, op.lf_xrel, op.lf_vrel, isLeft = true, isRear = false, blind = leftBlind)
        addLidarCorner("lid_lb", op.lidar_l, op.lb_drel, op.lb_xrel, op.lb_vrel, isLeft = true, isRear = true, blind = leftBlind)
        addLidarCorner("lid_rf", op.lidar_r, op.rf_drel, op.rf_xrel, op.rf_vrel, isLeft = false, isRear = false, blind = rightBlind)
        addLidarCorner("lid_rb", op.lidar_r, op.rb_drel, op.rb_xrel, op.rb_vrel, isLeft = false, isRear = true, blind = rightBlind)

        return out
    }

    private fun buildNavInfoJson(
        act: MainActivity,
        carrotMan: CompactFrame?,
        carrotNavi: CompactFrame?,
        op: OpState,
    ): JSONObject {
        val ns = act.naviState
        val guide = RouteCompareState.guide
        val cGuide = carrotNavi?.map("guidanceCurrent")
        val cRoute = carrotNavi?.map("route")

        val active = AmapSdkNavManager.isNavigating || (!act.naviDataTimeout && (
            guide?.navigating == true ||
                ns.nTBTDist > 0 ||
                !ns.szTBTMainText.isNullOrBlank() ||
                (cGuide?.get("present") as? Boolean) == true
            ))

        val sdkStep=AmapSdkNavManager.srStep()
        val slip=(sdkStep?.slip ?: 0)>0
        val distM = when {
            sdkStep!=null && sdkStep.maneuverStep!=sdkStep.step -> 0
            sdkStep!=null -> sdkStep.meters
            ns.nTBTDist > 0 -> ns.nTBTDist
            (cGuide?.get("distanceM") as? Number)?.toInt()?.let { it > 0 } == true ->
                (cGuide["distanceM"] as Number).toInt()
            op.xTurnDist > 0f -> op.xTurnDist.roundToInt()
            else -> 0
        }

        val turnType = if(slip) "right" else if(sdkStep!=null) mapTurnType(sdkStep.icon,0,act.bHighWay) else mapTurnType(act.nTBTTurnTypeMain, op.xTurnInfo, act.bHighWay)
        val isExit = turnType == "slight_right" || turnType == "fork_right" ||
            turnType == "slight_left" || turnType == "fork_left" ||
            op.xTurnInfo == TurnInfo_ForkRight || op.xTurnInfo == TurnInfo_ForkLeft ||
            (ns.szTBTMainText?.contains("出口") == true) ||
            (ns.szTBTMainText?.contains("匝道") == true)

        fun cleanRoadName(raw: String?): String? {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty() || s.length > 36) return null
            if (s.contains('=') || s.contains(':') || s.startsWith("route", ignoreCase = true) ||
                s.startsWith("debug", ignoreCase = true) || s.all { it.isDigit() || it == '.' || it == '-' }
            ) return null
            return s
        }

        val road = cleanRoadName(ns.szNearDirName)
            ?: cleanRoadName(ns.szTBTMainText)
            ?: cleanRoadName(cGuide?.get("mainText") as? String)
            ?: cleanRoadName(carrotMan?.str("szTBTMainText"))
            ?: if (active) "沿当前道路行驶" else "点击搜索目的地"

        val curRoad = cleanRoadName(ns.szPosRoadName)
            ?: cleanRoadName(guide?.curRoadName)
            ?: cleanRoadName(carrotMan?.str("szPosRoadName"))
            ?: "当前道路"

        val inTunnel = (act.nTBTTurnTypeMain == 16 && distM in 0..45) || curRoad.contains("隧道")

        // 次级连续引导（分叉中再分叉 / 连续转弯预告）
        val nextDist = ns.nTBTDistNext ?: -1
        val nextRawIcon = act.nTBTTurnTypeNextMain.takeIf { it > 0 } ?: -1
        val nextCpXTurn = convert_x_tbt_type(ns.nTBTTurnTypeNext ?: -1)
        val nextRoad = cleanRoadName(ns.szFarDirName) ?: cleanRoadName(ns.szTBTMainTextNext)
        val nextTurnJson: JSONObject? = if (active && (nextRawIcon > 0 || nextCpXTurn > 0) && nextDist in 1..800) {
            val nextType = mapTurnType(nextRawIcon.takeIf { it > 0 }, nextCpXTurn, act.bHighWay)
            if (nextType != "straight") {
                JSONObject().apply {
                    put("turnType", nextType)
                    put("amapIcon", nextRawIcon)
                    put("distM", nextDist)
                    put("road", nextRoad ?: "")
                }
            } else null
        } else null

        val remainDistM = AmapSdkNavManager.latestRemainDistM.takeIf { AmapSdkNavManager.isNavigating && it >= 0 }
            ?: ns.nGoPosDist?.takeIf { it > 0 }
            ?: (cRoute?.get("remainingDistanceM") as? Number)?.toInt()?.takeIf { it > 0 }
            ?: carrotMan?.int("nGoPosDist")?.takeIf { it > 0 }
            ?: 0
        val totalDistM = AmapSdkNavManager.tripTotalDistM.takeIf { AmapSdkNavManager.isNavigating && it > 0 }
            ?: act.nRouteAllDist.takeIf { it > 0 }
            ?: AmapSdkNavManager.routeOptions.firstOrNull { it.selected }?.lengthM?.takeIf { AmapSdkNavManager.isNavigating && it > 0 }
            ?: (cRoute?.get("totalDistanceM") as? Number)?.toInt()?.takeIf { it > 0 }
            ?: 0
        val remainTimeSec = ns.nGoPosTime?.takeIf { it > 0 }
            ?: (cRoute?.get("remainingTimeSec") as? Number)?.toInt()?.takeIf { it > 0 }
            ?: carrotMan?.int("nGoPosTime")?.takeIf { it > 0 }
            ?: 0

        val remainText = if (active && (remainDistM > 0 || remainTimeSec > 0)) {
            val dStr = if (remainDistM >= 1000) String.format(Locale.US, "%.1f公里", remainDistM / 1000.0)
            else "${remainDistM}米"
            val tStr = if (remainTimeSec >= 3600) "${remainTimeSec / 3600}时${(remainTimeSec % 3600) / 60}分"
            else "${(remainTimeSec / 60).coerceAtLeast(1)}分"
            "$dStr $tStr"
        } else if (active) {
            "导航中"
        } else {
            "自由巡航 · 点击设目的地"
        }

        val etaText = if (active && remainTimeSec > 0) {
            etaFmt.get()!!.format(Date(System.currentTimeMillis() + remainTimeSec * 1000L)) + "到"
        } else {
            "--"
        }

        return JSONObject().apply {
            put("active", active)
            put("srTripKey", if(AmapSdkNavManager.isNavigating) AmapSdkNavManager.activeRouteGeneration.toString() else "")
            put("srNextTurn",sdkStep?.nextTurn?.let { (icon,length) ->
                JSONObject().put("turnType",if(icon==2) "left" else "right").put("meters",length)
            } ?: JSONObject.NULL)
            put("srCross",AmapSdkNavManager.srCrossVisible())
            put("srAngle",sdkStep?.junctionAngle ?: JSONObject.NULL)
            put("srStepKey",sdkStep?.let { "${it.generation}/${it.maneuverStep}" }.orEmpty())
            put("sdkActive", AmapSdkNavManager.isNavigating)
            put("arrived",AmapSdkNavManager.arrived)
            put("sdkEmulator", AmapSdkNavManager.isEmulatorMode)
            put("destName", AmapSdkNavManager.activeDest?.name ?: ns.szGoalName.orEmpty())
            put("waypointCount", AmapSdkNavManager.waypoints.size)
            put("distM", distM)
            put("turnType", turnType)
            put("amapIcon", act.nTBTTurnTypeMain)
            put("road", road)
            put("curRoad", curRoad)
            put("remainText", remainText)
            put("remainDistM", if (active) remainDistM else 0)
            put("totalDistM", if (active && totalDistM > 0) maxOf(totalDistM, remainDistM) else 0)
            put("remainTimeSec", if (active) remainTimeSec else 0)
            put("trafficSegs", JSONArray().apply {
                if (active && AmapSdkNavManager.isNavigating) {
                    AmapSdkNavManager.trafficBarSegs.forEach { (st, len) ->
                        put(JSONArray().put(st).put(len))
                    }
                }
            })
            put("serviceAreas", JSONArray().apply {
                if (active && AmapSdkNavManager.isNavigating) {
                    AmapSdkNavManager.liveServiceAreas().forEach { sa ->
                        put(JSONObject().apply {
                            put("name", sa.name)
                            put("distM", sa.remainDistM)
                            put("timeSec", sa.remainTimeSec)
                            put("type", sa.type)
                            put("detail", sa.detail)
                            if (sa.poiId.isNotEmpty()) put("poiId", sa.poiId)
                            if (sa.lat != null && sa.lon != null) {
                                put("lat", sa.lat)
                                put("lon", sa.lon)
                            }
                        })
                    }
                }
            })
            put("etaText", etaText)
            put("lights", if (active) maxOf(act.nTotalTrafficCnt, act.nTrafficCnt, 0) else 0)
            put("isExit", isExit && !slip)
            put("inTunnel", inTunnel)
            put("nextTurn", if(slip) JSONObject.NULL else nextTurnJson ?: JSONObject.NULL)
        }
    }

    private fun mapTurnType(amapIcon: Int?, xTurnInfo: Int, isHighway: Boolean = false): String {
        when (amapIcon) {
            1 -> return "straight"
            2 -> return "left"
            3 -> return "right"
            4 -> return "slight_left"
            5 -> return "slight_right"
            6 -> return "sharp_left"
            7 -> return "sharp_right"
            8 -> return "uturn"
            9 -> return "right_uturn"
            10 -> return "keep_left"
            11 -> return "keep_right"
            12 -> return "roundabout_enter"
            13 -> return if (isHighway) "slight_right" else "roundabout_exit"
            14 -> return "toll"
            15 -> return "arrive"
            16 -> return "tunnel"
            65 -> return "fork_left"
            66 -> return "fork_right"
        }
        return when (xTurnInfo) {
            TurnInfo_TurnLeft -> "left"
            TurnInfo_TurnRight -> "right"
            TurnInfo_ForkLeft -> "fork_left"
            TurnInfo_ForkRight -> "fork_right"
            else -> "straight"
        }
    }

    private fun buildCameraJson(act: MainActivity, nowMs: Long): JSONObject? {
        val snap = NaviV2Bridge.sourceSnapshot()
        val sdi = snap.sdi?.takeIf { nowMs - it.receivedAtMs in 0..10_000L && it.distanceM in 5..800 }
        val sec = snap.section?.takeIf { nowMs - it.receivedAtMs in 0..15_000L && it.remainingM > 5.0 }

        val rawType: Int
        val rawDist: Int
        val rawSpeed: Int
        if (sdi != null) {
            rawType = sdi.type
            rawDist = sdi.distanceM
            rawSpeed = sdi.speedLimitKph ?: 0
        } else {
            val ns = act.naviState
            val d = ns.nSdiDist ?: -1
            val t = act.nSdiTypeMain
            if (d !in 5..800 || t < 0) {
                rawType = -1; rawDist = -1; rawSpeed = 0
            } else {
                rawType = t
                rawDist = d
                rawSpeed = ns.nSdiSpeedLimit ?: 0
            }
        }
        if (rawType < 0 && sec == null) return null

        val (kind, label) = when (rawType) {
            0 -> "speed" to "测速拍照"
            1 -> "monitor" to "电子眼监控"
            2, 13 -> "red_light" to "闯红灯拍照"
            3 -> "monitor" to "违章拍照"
            4 -> "mobile_speed" to "流动测速"
            5 -> "section_start" to "区间测速起点"
            6 -> "section_end" to "区间测速终点"
            7 -> "section_mid" to "区间测速中"
            else -> if (rawSpeed > 0) ("speed" to "限速拍照") else ("monitor" to "电子眼")
        }

        return JSONObject().apply {
            if (rawType >= 0 && rawDist > 0) {
                put("kind", kind)
                put("label", label)
                put("distM", rawDist)
                put("speedLimit", rawSpeed)
            }
            if (sec != null) {
                put("section", JSONObject().apply {
                    put("active", true)
                    put("speedLimit", sec.speedLimitKph)
                    sec.averageKph?.let { put("averageKph", round1(it.toFloat())) }
                    put("remainM", sec.remainingM.roundToInt())
                    sec.progress?.let { put("progress", round2(it.toFloat())) }
                })
            }
        }
    }

    private fun buildSignalJson(act: MainActivity, carrotNavi: CompactFrame?): JSONObject? {
        if(AmapSdkNavManager.isNavigating){
            val step=AmapSdkNavManager.srStep() ?: return null
            val metres=step.signalMeters ?: return null
            return JSONObject().put("distM",metres).put("mapped",true)
                .put("stepKey","${step.generation}/${step.maneuverStep}")
        }
        // 60073 uses its own status codes. Do not mix these with CP signal codes.
        val age=android.os.SystemClock.elapsedRealtime()-act.srSignalTime
        val remaining=act.nTrafficLightSeconds-(age/1000).toInt()
        if(age in 0..2500 && remaining in 1..300 && act.naviState.nTBTDist in 0..250){
            val prefix=when(act.srSignalDir){1->"left";2->"right";3->"uturn";4->"";else->null}
            val color=when(act.nTrafficLightStatus){red_light->"Red";yellow_light->"Yellow";green_light->"Green";else->null}
            if(prefix!=null && color!=null)return JSONObject()
                .put(if(prefix.isEmpty())color.lowercase() else prefix+color,remaining)
                .put("distM",act.naviState.nTBTDist)
        }
        val cSig = carrotNavi?.map("trafficSignal")
        if (cSig != null && (cSig["visible"] as? Boolean) == true) {
            val redSec = if ((cSig["redOn"] as? Boolean) == true)
                ((cSig["redRemainSec"] as? Number)?.toInt() ?: 0).coerceIn(0,300) else 0
            val greenSec = if ((cSig["greenOn"] as? Boolean) == true)
                ((cSig["greenRemainSec"] as? Number)?.toInt() ?: 0).coerceIn(0,300) else 0
            val leftSec = if ((cSig["leftOn"] as? Boolean) == true)
                ((cSig["leftRemainSec"] as? Number)?.toInt() ?: 0).coerceIn(0,300) else 0
            val rightSec = if ((cSig["rightOn"] as? Boolean) == true)
                ((cSig["rightRemainSec"] as? Number)?.toInt() ?: 0).coerceIn(0,300) else 0
            val uturnSec = if ((cSig["uturnOn"] as? Boolean) == true)
                ((cSig["uturnRemainSec"] as? Number)?.toInt() ?: 0).coerceIn(0,300) else 0
            val distM = (cSig["distanceM"] as? Number)?.toInt() ?: 0
            if (redSec > 0 || greenSec > 0 || leftSec > 0 || rightSec > 0 || uturnSec > 0) {
                return JSONObject().apply {
                    put("red", redSec)
                    put("green", greenSec)
                    put("leftGreen", leftSec)
                    put("rightGreen", rightSec)
                    put("uturnGreen", uturnSec)
                    put("distM", distM.coerceAtLeast(0))
                }
            }
        }
        return null
    }

    private fun buildOvertakeJson(
        act: MainActivity,
        selfdrive: CompactFrame?,
        leftBlinker: Boolean,
        rightBlinker: Boolean,
        leftBlind: Boolean,
        rightBlind: Boolean,
        aEgo: Float,
    ): JSONObject {
        val ovtEnabled = if (act.bHighWay) act.app_overtake else act.app_road_overtake
        val alertStatus = selfdrive?.str("alertStatus").orEmpty()
        val alertText1 = selfdrive?.str("alertText1").orEmpty()

        var state = "idle"
        var text = ""
        var sub = ""
        var targetDir = "none"

        when {
            alertStatus == "critical" || aEgo < -2.6f -> {
                state = "danger"
                text = alertText1.ifEmpty { "紧急制动预警" }
            }
            (leftBlind && (leftBlinker || act.overtakeAction == LaneChangeAction.LEFT)) ||
                (rightBlind && (rightBlinker || act.overtakeAction == LaneChangeAction.RIGHT)) -> {
                state = "warn"
                text = if (leftBlind) "左侧盲区来车预警" else "右侧盲区来车预警"
            }
            overtakeReturn.returning -> {
                state = "active"
                targetDir = if (overtakeNetLaneChanges > 0) "left" else "right"
                text = "自动返回原车道中"
                sub = overtakeReturn.reason
            }
            act.overtakeCmdSent || overtakeInProgress -> {
                state = "active"
                targetDir = when (act.overtakeAction) {
                    LaneChangeAction.LEFT -> "left"
                    LaneChangeAction.RIGHT -> "right"
                    else -> "none"
                }
                text = if (targetDir == "left") "智能超车 · 向左变道" else if (targetDir == "right") "智能超车 · 向右变道" else "自动超车中"
                sub = overtakeLastReason
            }
            overtakeNetLaneChanges != 0 && overtakeReturn.returnReady -> {
                state = "preparing"
                text = "已超越前车 · 准备返回原车道"
                sub = overtakeReturn.reason
            }
            alertText1.isNotEmpty() -> {
                state = if (alertStatus == "userPrompt") "warn" else "idle"
                text = alertText1
            }
        }

        return JSONObject().apply {
            put("enabled", ovtEnabled)
            put("state", state)
            put("text", text)
            put("sub", sub)
            put("targetDir", targetDir)
        }
    }

    // ──────────────────────── JSON/类型读取小工具 ────────────────────────

    private fun CompactFrame.num(key: String): Float? = (values[key] as? Number)?.toFloat()
    private fun CompactFrame.int(key: String): Int? = (values[key] as? Number)?.toInt()
    private fun CompactFrame.bool(key: String): Boolean? = values[key] as? Boolean
    private fun CompactFrame.str(key: String): String? = values[key] as? String

    @Suppress("UNCHECKED_CAST")
    private fun CompactFrame.map(key: String): Map<String, Any?>? = values[key] as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun CompactFrame.listOfMaps(key: String): List<Map<String, Any?>>? =
        values[key] as? List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun CompactFrame.floatList(key: String): List<Float>? =
        (values[key] as? List<*>)?.mapNotNull { (it as? Number)?.toFloat() }

    private fun toLngLatArray(points: List<Pair<Double, Double>>): JSONArray = JSONArray().apply {
        points.forEach { (lat, lon) -> put(JSONArray().apply { put(lon); put(lat) }) }
    }

    private fun pointArray(p: Pair<Double, Double>?): Any =
        p?.let { JSONArray().apply { put(it.second); put(it.first) } } ?: JSONObject.NULL

    private fun round1(v: Float): Double = (v * 10f).roundToInt() / 10.0
    private fun round2(v: Float): Double = (v * 100f).roundToInt() / 100.0
    private fun round4(v: Float): Double = (v * 10000f).roundToInt() / 10000.0
}
