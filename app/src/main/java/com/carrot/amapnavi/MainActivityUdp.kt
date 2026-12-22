package com.carrot.amapnavi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.View
import androidx.lifecycle.lifecycleScope
import com.carrot.amapnavi.cpv2.NaviV2Bridge
import com.carrot.amapnavi.cpv2.isValidAmapCoordinate
import com.carrot.amapnavi.cpv2.normalizeAmapSpeedKph
import com.carrot.amapnavi.cpv2.normalizeRoadLimitKph
import com.carrot.amapnavi.cpv2.normalizeSdiSpeedLimitKph
import com.carrot.amapnavi.sdk.AmapSdkNavManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket

/* =========================================================
 * UDP / 广播数据处理模块
 * 说明：本文件中的函数均为 MainActivity 的扩展函数。
 * ========================================================= */

fun MainActivity.handleNaviUdpJson(json: JSONObject, packetAddress: String, packetPort: Int) {
    val device = json.optString("device", "")
    val resp = json.optString("resp", "")
    if (resp == "") {
        naviSrvIp = json.optString("ip", packetAddress)
        if (device == "navi") {
            naviSrvPort = json.optInt("port", packetPort)
        }
        NaviV2Bridge.ensureCompact(naviSrvIp ?: packetAddress)
    }

    //Op数据处理
    val hasIsOnroad = json.has("IsOnroad")
    if (hasIsOnroad && device == "op") {
        //更新OP状态
        opStateManager.updateFromJson(json)
        //视觉车道检测
        vLaneResult = opStateManager.visionLaneCalc(vision_lane_mode, navi_lane_cnt, bHighWay || road_median)
        //声音请求（原 Python sound_center：报文里的 sound 索引 → 播报）
        if (json.has("sound")) {
            SoundCenter.requestIndex(json.optInt("sound", 0))
        }
    }
}

fun MainActivity.handleLaneUdpJson(json: JSONObject, packetAddress: String, packetPort: Int) {
    val device = json.optString("device", "")
    val resp = json.optString("resp", "")
    if (resp == "") {
        laneSrvIp = json.optString("ip", packetAddress)
        if (device == "lane") {
            laneSrvPort = json.optInt("port", packetPort)
        }
        laneSrvValid = true
    }

    val str_echo_cmd = json.optString("echo_cmd", "")
    if (str_echo_cmd != "") {
        val echo_cmd_result = json.optString("result", "")
        if (echo_cmd_result != "") {
            setRawLogVisible(true)
            updateRawLog(str_echo_cmd, true)
            updateRawLog(echo_cmd_result, true)
        }
    }
}

fun MainActivity.handleCarrotManUdpJson(json: JSONObject, packetAddress: String, packetPort: Int) {
    val device = json.optString("device", "")
    val resp = json.optString("resp", "")
    if (resp == "") {
        carrotManIp = json.optString("ip", packetAddress)
        if (device == "" || device == "navi") {
            carrotManPort = json.optInt("port", packetPort)
        }
        carrotManValid = true
        //Navi v2 需要 CP 的局域网地址：学到地址后把 7714/7000 两条链路拉起来（仅 v2 模式生效）
        val cpHost = carrotManIp ?: packetAddress
        NaviV2Bridge.start(cpHost)
        // SR 融合界面需要只读 :7000/ws/compact_state 遥测（旧 7706 模式下同样安全开启）
        NaviV2Bridge.ensureCompact(cpHost)
    }

    val auth = json.optBoolean("auth", true)
    val device_id = json.optString("device_id", "")

    // 验证不通过，退出软件
    if (!auth && device_id == Global.deviceId) {
        runOnUiThread {
            finishAffinity() // 安全退出
        }
        return
    }

    val hasIsOnroad = json.has("IsOnroad")

    if (resp == "app_param") {
        lane_detect_enable = json.optInt("lane_detect", 1)
        lane_show_enable = json.optInt("lane_show", 1)
    } else if (hasIsOnroad && device == "") {
        // -----------------------------
        // 解析车辆状态数据
        // -----------------------------
        val isOnroad = json.optBoolean("IsOnroad", false)
        val vCruise = json.optInt("v_cruise_kph", 0)
        val vEgo = json.optInt("v_ego_kph", 0)
        val active = json.optBoolean("active", false)
        xState = json.optInt("xState", -1)
        xTrafficState = json.optInt("trafficState", -1)

        carState.isOnroad = isOnroad
        carState.vCruise = vCruise
        carState.vEgo = vEgo
        carState.active = active
        carState.xState = xState
        carState.xTrafficState = xTrafficState

        // 摄像头编号变化处理
        if (bCameraIdChange) {
            bCameraIdChange = false
            nTrafficSpeedLimit = -1
            nTrafficSpeedLimitChange = true
            xTrafficRedState = false
            xTrafficRedStateTime = System.currentTimeMillis()
        }

        // 红灯停止信号处理
        if (navi_traffic_assist && naviState.roadcate !in 0..1) {
            naviTrafficAssistLast = navi_traffic_assist

            if ((xState == e2eStop && xTrafficState == traffic_red && cp_traffic_assist) ||
                (nTrafficCnt > 0 && nTrafficLightStatus == red_light && redlight_traffic_assist)
            ) {
                xTrafficRedState = true
                xTrafficRedStateTime = System.currentTimeMillis()

                nTrafficSpeedLimit = if (xState == e2eStop && xTrafficState == traffic_red && cp_traffic_assist) {
                    cp_min_speed_limit
                } else {
                    red_light_min_speed_limit
                }
                nTrafficSpeedLimitChange = true
            }

            // 超时处理
            val now = System.currentTimeMillis()
            val elapsed = now - xTrafficRedStateTime
            xTrafficRedStateTimeElapsed = (navi_traffic_assist_time - (elapsed / 1000))
            if (elapsed > navi_traffic_assist_time * 1000) {
                nTrafficSpeedLimit = -1
                xTrafficRedStateTimeElapsed = -1
                nTrafficSpeedLimitChange = true
                xTrafficRedState = false
                xTrafficRedStateTime = System.currentTimeMillis()
            }
        } else {
            nTrafficSpeedLimit = -1
            xTrafficRedStateTimeElapsed = -1
            if (naviTrafficAssistLast) {
                nTrafficSpeedLimitChange = true
            }
            naviTrafficAssistLast = navi_traffic_assist
        }
    }
}

/**
 * 把当前的高德导航全局状态组装成 Navi v2 快照。
 *
 * 位置字段是 GCJ-02，WGS-84 转换在 [NaviV2Bridge] 内部完成，这里只负责搬运。
 * SDI 的 type 用原始 `CAMERA_TYPE`（`nSdiTypeMain`），不是已经转成 CP 类型的 `naviState.nSdiType`。
 */
fun MainActivity.buildGuideInput(): NaviV2Bridge.GuideInput {
    val nav = naviState
    val sdiDist = nav.nSdiDist ?: -1
    // 坐标：高德模拟导航/无定位时会发 (0,0)，那是"没有位置"，不能当原点发出去
    val lat = nav.vpPosPointLat
    val lon = nav.vpPosPointLon
    val posValid = lat != null && lon != null && isValidAmapCoordinate(lat, lon)
    val navigating = !naviDataTimeout && (nav.nTBTDist >= 0 || nav.nGoPosDist != null)
    // 导航显示页是独立 Activity，通过全局 holder 拿车机版引导信息（不影响下发逻辑）
    RouteCompareState.publishGuide(nav, posValid, navigating)
    return NaviV2Bridge.GuideInput(
        navigating = navigating,
        dist = nav.nTBTDist,
        turnType = nav.nTBTTurnType,
        mainText = nav.szTBTMainText ?: "",
        nearDirName = nav.szNearDirName ?: "",
        farDirName = nav.szFarDirName ?: "",
        distNext = nav.nTBTDistNext ?: -1,
        turnTypeNext = nav.nTBTTurnTypeNext ?: -1,
        mainTextNext = nav.szTBTMainTextNext ?: "",
        remainDistanceM = nav.nGoPosDist,
        remainTimeSec = nav.nGoPosTime,
        //全程口径：高德 10001 的 ROUTE_ALL_DIS / ROUTE_ALL_TIME（缺 key 时按未知，不沿用旧值）
        totalDistanceM = nRouteAllDist.takeIf { it > 0 },
        totalTimeSec = nRouteAllTimeSec.takeIf { it > 0 },
        // 道路类型要传**高德原始 ROAD_TYPE**：v2 的 road_category 映射表是按原始值设计的
        // （0/6→高速类，1..5/7..9→普通）。传已转换的 roadcate 会把高速(0)误判成普通道路。
        roadType = rawRoadType.takeIf { it >= 0 },
        // 限速：导航启动前 4s 静默期暂不向 C3 下发限速与测速限速，避免刚开导航 GPS 未贴合瞬间误刹
        roadLimitKph = when {
            AmapSdkNavManager.isInLimitStartupHold() -> null
            AmapSdkNavManager.isNavigating -> AmapSdkNavManager.roadLimitKph
            else -> normalizeRoadLimitKph(nav.nRoadLimitSpeed)
        },
        policyLimitKph = if (AmapSdkNavManager.isNavigating && !AmapSdkNavManager.isInLimitStartupHold()) {
            nav.nRoadLimitSpeed
        } else null,
        sdiType = if (AmapSdkNavManager.isInLimitStartupHold()) null else nSdiTypeMain.takeIf { it >= 0 },
        sdiDistanceM = if (AmapSdkNavManager.isInLimitStartupHold()) null else sdiDist.takeIf { it >= 0 },
        sdiSpeedLimitKph = if (AmapSdkNavManager.isInLimitStartupHold()) null else normalizeSdiSpeedLimitKph(nav.nSdiSpeedLimit),
        lat = if (posValid) lat else null,
        lon = if (posValid) lon else null,
        headingDeg = nav.nPosAngle?.takeIf { it.isFinite() && it >= 0f && it < 360f },
        // 车速：高德 CUR_SPEED 常规是 km/h，超范围按 0.1km/h 编码折算
        speedKph = normalizeAmapSpeedKph(nav.nPosSpeed),
        roadName = nav.szPosRoadName,
        // 整条导航的终点（GCJ-02）：arrivePOILatitude / arrivePOILongitude。
        // 高德广播在部分 KEY_TYPE 里才会带，naviState 里保留的是最后一次有效值。
        destLat = nav.goalPosY?.takeIf { isValidAmapCoordinate(it, nav.goalPosX ?: 0.0) },
        destLon = nav.goalPosX?.takeIf { isValidAmapCoordinate(nav.goalPosY ?: 0.0, it) },
    )
}

// -----------------------------
// 高德广播监听（导航 / 红绿灯数据）
// -----------------------------
fun MainActivity.startListening() {
    val filter = IntentFilter().apply {
        addAction("AUTONAVI_STANDARD_BROADCAST_SEND")
        addAction("AUTONAVI_STANDARD_BROADCAST_RECV")
    }

    if (receiver != null) return // 防重复注册

    receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val rawData = mutableMapOf<String, Any?>()
            rawData["action"] = intent.action
            val extras = mutableMapOf<String, Any?>()
            intent.extras?.keySet()?.forEach { key ->
                extras[key] = intent.extras?.get(key)
            }

            // === 新增：仅当 KEY_TYPE == 10001 时才更新和发送 ===
            val keyType = extras["KEY_TYPE"]?.toString()?.toIntOrNull()
            // 内置高德 SDK 正在导航时，忽略外部车机高德广播（保留 99998/99999 台架调试广播），避免双源冲突
            if (com.carrot.amapnavi.sdk.AmapSdkNavManager.isNavigating && keyType != 99998 && keyType != 99999) {
                return
            }

            //红绿灯消息
            if (keyType == 60073){
                updateTrafficState(extras)
                lastTrafficRecvTime = System.currentTimeMillis()
            }

            //10065 定位：独立位置源。10001 的坐标在未定位/模拟导航时是 0.0，
            //真实定位由 10065 单独下发，缺了它 vehicle 流会一直撤销
            if (keyType == 10065) {
                updatePositionState(extras)
            }

            //10042 导航状态：导航结束立刻撤流，不能等 10001 超时
            if (keyType == 10042) {
                updateNavigationStatusState(extras)
            }

            //10003 路线信息：换路线判定（路线代次）+ 全程距离
            if (keyType == 10003) {
                updateRouteInfoState(extras)
            }

            //10019 地图状态：导航结束(9)/到达目的地(39)立刻撤流
            if (keyType == 10019) {
                updateMapState(extras)
            }

            //12110 限速/区间测速：区间三态 + SDI 的 section/block 细节
            if (keyType == 12110) {
                updateSpeedLimitInfo(extras)
            }

            //13005 电子眼：主 SDI 的独立来源（已驶过则清空）
            if (keyType == 13005) {
                updateCameraInfoState(extras)
            }

            //10007 SDI Plus：次级 SDI
            if (keyType == 10007) {
                updateSdiPlusState(extras)
            }

            //台架调试：--ei KEY_TYPE 99998 --es LANE_SPEC "L,S*,R" 直接构造车道图（SR/旧协议/v2 均生效）
            if (keyType == 99998) {
                extras["LANE_SPEC"]?.toString()?.let { simulateDriveWayFromSpec(it) }
            }

            //台架调试：仅限 ADB 广播触发，不在正式菜单暴露（--ei KEY_TYPE 99999 --es SIM_NAV auto|highway|city|stop）
            if (keyType == 99999) {
                val simMode = extras["SIM_NAV"]?.toString()?.trim().orEmpty()
                if (simMode == "stop" || simMode == "off" || simMode.isEmpty()) {
                    SrNavSimulator.stop(this@startListening)
                } else {
                    SrNavSimulator.start(this@startListening, simMode)
                }
            }

            //车道级引导（13012）：SR 融合与 Navi v2 均需解析车道图（v2 内部自行判断是否推 7714）
            if (keyType == 13012) {
                runCatching { parseDriveWay(extras) }
                    .onFailure { android.util.Log.w("NaviV2Bridge", "parseDriveWay failed: ${it.message}") }
            }

            //导航消息
            if (keyType == 10001) {
                val (changed, jsonStr) = updateNaviState(extras)
                if (changed && jsonStr != null) {
                    lastJsonToSend = jsonStr
                    //Navi v2 模式下导航正文走 7714，7706 不再发整包 NaviState
                    if (!NaviV2Bridge.isNaviV2) {
                        //cmUdpService.send(jsonStr)
                        cmUdpServiceSend(jsonStr, port=carrotManOpPort)
                        lastUdpSendTime = System.currentTimeMillis()
                    }
                    updateRawLog(jsonStr, bShowRawLog)
                }

                lastNaviReceiveTime = System.currentTimeMillis()
                naviDataTimeout = false
                //Navi v2：每条 10001 都算一次"源新鲜"回执，不能只在字段变化时才更新，
                //否则直路行驶时字段不变会导致流在 stale_timeout 后被撤销
                if (NaviV2Bridge.isNaviV2) {
                    NaviV2Bridge.onGuide(buildGuideInput())
                }

                //接收到高德导航广播后才启动UDP通讯
                if(0 == navDataCount){
                    //cmUdpService.start()
                    cmUdpServiceSendEnable = true
                    keepAliveService?.cmUdpService?.sendEnable = true
                }

                //广播消息计数
                navDataCount++
                if (navDataCount >= 100) {
                    navDataCount = 1
                }
            }

            //日志显示
            rawData["extras"] = extras
            val text = formatAmapData(rawData)
            updateRawLog(text, bShowRawLog)

            //UI界面显示
            lifecycleScope.launch(Dispatchers.Main) {
                tvNavData.text = "${getRoadTypeDesc(naviState.roadcate)}," +
                                 "限速:${nRoadLimitSpeed ?: "-"}->${nRoadLimitSpeedRamp}(${naviState.nRoadLimitSpeed ?: "-"})(上次:${nRoadLimitSpeedLast ?: "-"})," +
                                 "${getTurnIconDesc(nTBTTurnTypeMain)}(${nTBTTurnTypeMain}->${naviState.nTBTTurnType})," +
                                 "距离:${naviState.nTBTDist ?: "-"}"

                tvNavInfo.text = "${getTurnIconDesc(nTBTTurnTypeMain)}"
                var now = System.currentTimeMillis()
                if(now - lastUpdateTvDistanceTime > 1000) {
                    tvDistance.text = "${naviState.nTBTDist ?: "-"}m"
                }
                var limit_speed = naviState.nRoadLimitSpeed?:0
                if(limit_speed < 0) limit_speed = 0
                tvSpeedRight.text = "${limit_speed}"

                if (keepAliveService?.isCmAvtive() == true) {
                    val navStr = String.format("%02d", navDataCount ?: 0)
                    if (udpStateShow.isEmpty()) {
                        tvUdpStatus.text = "高德:$navStr"
                    } else {
                        tvUdpStatus.text = "$udpStateShow,高德:$navStr"
                    }
                }
            }
        }
    }

    registerReceiver(receiver, filter)

    // 启动定时检测超时
    startTimeoutChecker()

    // 启动正常循环发送任务
    //startSendJob()

    //startSendingDeviceId()
}

/**
 * 供内置高德 Android 导航 SDK（[com.carrot.amapnavi.sdk.AmapSdkNavManager]）在每帧 `onNaviInfoUpdate`
 * 时走完全一致的 10001 分发链路：刷新超时计时、7706 UDP 推送、7714 NaviV2 推送、经典主界面状态文本。
 */
fun MainActivity.dispatchSdkGuideUpdate(extras: Map<String, Any?>, mainText: String, destName: String) {
    naviState.szTBTMainText = mainText
    naviState.szGoalName = destName
    val (changed, jsonStr) = updateNaviState(extras)
    if (changed && jsonStr != null) {
        lastJsonToSend = jsonStr
        if (!NaviV2Bridge.isNaviV2) {
            cmUdpServiceSend(jsonStr, port = carrotManOpPort)
            lastUdpSendTime = System.currentTimeMillis()
        }
        updateRawLog(jsonStr, bShowRawLog)
    }
    lastNaviReceiveTime = System.currentTimeMillis()
    naviDataTimeout = false
    if (NaviV2Bridge.isNaviV2) {
        NaviV2Bridge.onGuide(buildGuideInput())
    }
    if (0 == navDataCount) {
        cmUdpServiceSendEnable = true
        keepAliveService?.cmUdpService?.sendEnable = true
    }
    navDataCount++
    if (navDataCount >= 100) navDataCount = 1
    updateMapState(mapOf("EXTRA_STATE" to 40))
}

// ========================== UDP 接收回调 ==========================
fun MainActivity.onCmUdpReceive(json: JSONObject, packet: DatagramPacket) {
    handleCarrotManUdpJson(json, packet.address.hostAddress, packet.port)
    handleLaneUdpJson(json, packet.address.hostAddress, packet.port)
    handleNaviUdpJson(json, packet.address.hostAddress, packet.port)
    updateUIAfterUdp(json, source = "CM")
}

// ========================== 统一 UI 更新函数 ==========================
fun MainActivity.updateUIAfterUdp(json: JSONObject, source: String) {
    val now = System.currentTimeMillis()
    val elapsed = now - lastUiUpdateTime

    if (elapsed >= UI_UPDATE_INTERVAL_MS) {
        // 超过间隔，直接更新
        doUpdateUI(json, source)
        lastUiUpdateTime = now
        // 取消任何待定的延迟更新
        pendingUiUpdateJob?.cancel()
        pendingUiUpdateJob = null
    } else {
        // 时间没到，安排一次延迟更新
        pendingUiUpdateJob?.cancel() // 取消之前的延迟
        pendingUiUpdateJob = lifecycleScope.launch(Dispatchers.Main) {
            delay(UI_UPDATE_INTERVAL_MS - elapsed) // 等到间隔时间
            doUpdateUI(json, source)
            lastUiUpdateTime = System.currentTimeMillis()
            pendingUiUpdateJob = null
        }
    }
}

// ---------- 真正的 UI 更新逻辑，保留你原来的代码 ----------
fun MainActivity.doUpdateUI(json: JSONObject, source: String) {
    runOnUiThread {
        // 更新车辆状态 UI（CarrotMan UDP）
        if (source == "CM") {
            tvServerData.text =
                "车辆:上线-${if (carState.isOnroad) "是" else "否"}, " +
                        "巡航-${if (carState.active) "是" else "否"}, " +
                        "定速:${carState.vCruise} km/h, 速度:${carState.vEgo} km/h"

            tvCpData.text =
                "状态:${getCpXStateDesc(carState.xState)}(${carState.xState})," +
                        "信号=${getCpTrafficDesc(carState.xTrafficState)}(${carState.xTrafficState})," +
                        "限速:${nTrafficSpeedLimit}km/h," +
                        "时间:${xTrafficRedStateTimeElapsed}秒"

            tvSpeedLeft.text = "${carState.vEgo}"
        }

        // 更新 UDP 通讯状态 UI
        val cmService = keepAliveService?.cmUdpService
        //val laneService = keepAliveService?.laneUdpService
        //val naviService = keepAliveService?.naviUdpService
        val cmRecv = cmService?.recvCount ?: 0
        //val laneRecv = laneService?.recvCount ?: 0
        //val naviRecv = naviService?.recvCount ?: 0
        val cmSend = cmService?.sendCount ?: 0
        //val laneSend = laneService?.sendCount ?: 0
        //val naviSend = naviService?.sendCount ?: 0

        udpStateShow = run {
            val cmPortUsed = cmService?.isPortInUse ?: true
            //val lanePortUsed = laneService?.isPortInUse ?: true
            //val naviPortUsed = naviService?.isPortInUse ?: true

            //if (!cmPortUsed && !lanePortUsed && !naviPortUsed) {
            if (!cmPortUsed) {
                "OP: ${carrotManIp ?: "-"}," +
                        "接收:${String.format("%02d", cmRecv)}," +
                        //"${String.format("%02d", laneRecv)}," +
                        //"${String.format("%02d", naviRecv)}," +
                        "发送:${String.format("%02d", cmSend)}"
                        //"${String.format("%02d", laneSend)}," +
                        //"${String.format("%02d", naviSend)}"
            } else {
                val occupiedPorts = mutableListOf<String>()
                if (cmPortUsed) occupiedPorts.add("CM")
                //if (lanePortUsed) occupiedPorts.add("Lane")
                //if (naviPortUsed) occupiedPorts.add("Navi")
                "通讯: ${occupiedPorts.joinToString("/")}端口被占用"
            }
        }

        tvUdpStatus.text =
            udpStateShow + ",高德:${navDataCount?.let { String.format("%02d", it) } ?: "-"}"

        //Navi v2 状态放到独立的固定宽度单行控件里：
        //内容出现/消失都不会改变这一行的行数，下面的按钮不会跟着跳
        tvNaviV2Status.text = if (NaviV2Bridge.isNaviV2) NaviV2Bridge.statusText() else ""

        tvDistance.text = "${opStateManager.state.xTurnDist?.toInt()}m"
        lastUpdateTvDistanceTime = System.currentTimeMillis()

        // 更新 CarrotMan 日志（echo_cmd / result）
        val echoCmd = json.optString("echo_cmd", "")
        if (echoCmd.isNotEmpty()) {
            val result = json.optString("result", "")
            setRawLogVisible(true)
            updateRawLog(echoCmd, true)
            if (result.isNotEmpty()) updateRawLog(result, true)
        }

        // 可扩展：更新 Lane / Navi 特定 UI
        when (source) {
            "LANE" -> updateLaneUIIfNeeded(json)
            "NAVI" -> updateNaviUIIfNeeded(json)
        }

        //显示当前车辆所在车道
        var laneText = buildLaneText(vLaneResult, laneAction, visualLaneIdx)
        vLaneText = laneText
        if(laneText != ""){
            vLaneTextView.text = "视觉: ${laneText}"
            vLaneTextView.visibility = View.VISIBLE
            vLaneTextViewLayout.visibility = View.VISIBLE
        }else{
            vLaneTextView.visibility = View.GONE
            if(driveWayTextView.visibility == View.GONE && vLaneTextView.visibility == View.GONE){
                vLaneTextViewLayout.visibility = View.GONE
            }
        }
    }
}

fun MainActivity.buildLaneText(result: LaneCalcResult, _laneAction: LaneChangeAction, visualIdx:Int): String {
    val total = result.laneCnt
    val current = result.leftLaneId  // 从左数第几条车道（1-based）

    if (total <= 0) return ""

    // 把视觉索引(右->左) 转成 左->右索引
    val targetFromLeft = total - visualIdx

    val sb = StringBuilder()
    for (i in 1..total) {

        val isCurrent = (i == current)
        val isTarget = (i == targetFromLeft)

        val ch = if (isCurrent) {
            val car = when (_laneAction) {
                LaneChangeAction.LEFT  -> "←\uD83D\uDE98"
                LaneChangeAction.LEFT_TURN  -> "←\uD83D\uDE98"
                LaneChangeAction.RIGHT -> "\uD83D\uDE98→"
                LaneChangeAction.RIGHT_TURN -> "\uD83D\uDE98→"
                LaneChangeAction.KEEP  -> "\uD83D\uDE98"
            }
            if (isTarget) "$car*" else car
        } else {
            if (isTarget) "*" else "x"
        }

        sb.append("| ").append(ch).append(" ")
    }
    sb.append("|")

    return sb.toString()
}

// ========================== Lane / Navi 特定 UI 更新 ==========================
fun MainActivity.updateLaneUIIfNeeded(json: JSONObject) {
    // 如果你有 lane 的显示控件，这里更新
}

fun MainActivity.updateNaviUIIfNeeded(json: JSONObject) {
    // 如果你有 Navi 的显示控件，这里更新
}


fun MainActivity.onUdpStatusUpdate() {

}
