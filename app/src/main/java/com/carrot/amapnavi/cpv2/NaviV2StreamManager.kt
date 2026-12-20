package com.carrot.amapnavi.cpv2

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Navi v2 的 13 条 JSON 流装配器。
 *
 * 移植自 navipilot `NaviStreamManager.kt`，按本次范围（A+B+C）裁剪：
 *  - 去掉模型车道（LaneCountSource / LaneFusion）：amapnavi 的车道数只来自高德 13012
 *  - 去掉 7711 车端灯态（SignalWorldSource）：灯态只走高德 60073
 *  - 其余节流 / 去重 / present+absent 撤销 / source_timestamp 绑定逻辑保持原样
 */

internal data class NaviDeliverySnapshot(
    val ready: Boolean = false,
    val enqueuedStreams: Set<String> = emptySet(),
    val withdrawnStreams: Set<String> = emptySet(),
)

class NaviV2StreamManager(
    private val client: NaviV2WsClient,
    private val sources: NaviSourceTracker = NaviSourceTracker(),
    private val clock: () -> Long = System::currentTimeMillis,
    // 默认不抑制：旧格式会把高速上的左转引导照原样发出，v2 也不该在这一步改变行为。
    // 需要时由调用方通过构造参数打开。
    private val suppressHighwayLeftGuidance: () -> Boolean = { false },
) {
    companion object {
        private const val TAG = "NaviV2StreamMgr"
        const val CHECK_INTERVAL_MS = 200L
    }

    private data class SentState(
        val present: Boolean,
        val value: String?,
        val sentAtMs: Long,
        val sourceTimestampMs: Long,
        val reason: String? = null,
    )

    private val sent = mutableMapOf<String, SentState>()
    private val enabled = mutableMapOf<String, Boolean>()
    private val sourceReceipts = mutableMapOf<String, Long>()
    private var running = false
    private var foreground = false
    private var invalidRoadLimit: Int? = null

    /** 最近一次 traffic_signal 的相位来源诊断值 */
    private var lastSignalChosen: String = "none"

    @Synchronized
    fun start() {
        running = true
        sent.clear()
        sourceReceipts.clear()
    }

    @Synchronized
    fun stop() {
        // 断开前把仍然 present 的流显式撤销：否则 CP 侧会一直保留断线前的限速/引导/车道，
        // 直到它自己的 stale_timeout 兜底。撤销不参与节流。
        if (running && client.isReady()) {
            val now = clock()
            sent.filterValues { it.present }.keys.forEach { name ->
                runCatching {
                    client.sendJsonData(name, false, null, reason = "stream_stopped", sourceTimestampMs = now)
                }
            }
        }
        running = false
        sent.clear()
        sourceReceipts.clear()
    }

    @Synchronized
    fun setStreamEnabled(name: String, enabled: Boolean) {
        this.enabled[name] = enabled
    }

    @Synchronized
    fun sendAppStatus(foreground: Boolean) {
        this.foreground = foreground
        if (running && client.isReady()) publish("app_status", AppStatusData(foreground).toJson())
    }

    @Synchronized
    fun update(
        fields: NaviFields,
        amapSelected: Boolean = true,
        routePolyline: List<Pair<Double, Double>> = emptyList(),
    ) {
        if (!running || !client.isReady()) return
        val now = clock()
        val source = sources.publicationSnapshot(now, amapSelected)

        fun fresh(sourceName: String, streamName: String = sourceName): Boolean =
            amapSelected && source.isFresh(sourceName, now, staleTimeout(streamName)) &&
                (source.updatedAt[sourceName] ?: Long.MIN_VALUE) >=
                (source.updatedAt["ui_route_changed"] ?: Long.MIN_VALUE)

        val position = source.position(now, staleTimeout("vehicle"), amapSelected)
        // 车速独立于位置：高德模拟导航/无 GPS 时坐标无效，但车速有效
        val mapSpeed = source.mapSpeed(now, staleTimeout("speed"))
        sourceReceipts.clear()
        sourceReceipts.putAll(source.updatedAt)
        position?.let { sourceReceipts["vehicle"] = it.receivedAtMs }

        val extras = source.guideExtras?.takeIf {
            it.routeGeneration == fields.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("guidance_current")
        }
        fun segmentTime(stream: String, value: Int?): Int? =
            value?.takeIf { extras?.receivedAtMs == source.updatedAt[stream] }

        publish("vehicle", position?.let {
            VehicleData(it.latitude, it.longitude, it.headingDeg, mapSpeed ?: it.speedKph,
                roadName = it.roadName).toJson()
        })

        val categorySource = source.roadCategory?.takeIf {
            amapSelected && fields.isNavigating && it.routeGeneration == fields.noaRouteGeneration &&
                fresh("road_category", "lane_current") &&
                now - it.receivedAtMs in 0..staleTimeout("lane_current")
        }
        val filterLeft = suppressHighwayLeftGuidance()
        val suppressCurrent = LeftGuidancePolicy.suppress(fields.nTBTTurnType, categorySource, filterLeft)
        val suppressNext = LeftGuidancePolicy.suppress(fields.nTBTTurnTypeNext, categorySource, filterLeft)
        val currentSourceValid = fields.isNavigating && fresh("guidance_current") &&
            fields.nTBTTurnType >= 0 && fields.nTBTDist >= 0
        val currentValid = currentSourceValid && !suppressCurrent
        val nextValid = !suppressNext && fields.isNavigating && fresh("guidance_next") &&
            fields.nTBTTurnTypeNext >= 0 && fields.nTBTDistNext >= 0

        fun bindCategoryReceipt(stream: String, turnCode: Int) {
            if (LeftGuidancePolicy.suppress(turnCode, null, filterLeft)) {
                categorySource?.let {
                    sourceReceipts[stream] = minOf(sourceReceipts[stream] ?: now, it.receivedAtMs)
                }
            }
        }
        bindCategoryReceipt("guidance_current", fields.nTBTTurnType)
        bindCategoryReceipt("guidance_next", fields.nTBTTurnTypeNext)

        publish("guidance_current", if (currentValid) GuidanceData(
            distanceM = fields.nTBTDist,
            turnType = fields.nTBTTurnType,
            mainText = fields.szTBTMainText,
            nearDirection = fields.szNearDirName,
            farDirection = fields.szFarDirName,
            roadName = fields.szNearDirName,
            timeSec = segmentTime("guidance_current", extras?.currentSegmentSec),
        ).toJson() else null,
            if (suppressCurrent) LeftGuidancePolicy.WITHDRAWAL_REASON else "source_absent_or_stale")

        publish("guidance_next", if (nextValid) GuidanceData(
            distanceM = fields.nTBTDistNext,
            turnType = fields.nTBTTurnTypeNext,
            mainText = fields.szTBTMainTextNext,
            roadName = fields.szFarDirName,
            timeSec = segmentTime("guidance_next", extras?.nextSegmentSec),
        ).toJson() else null,
            if (suppressNext) LeftGuidancePolicy.WITHDRAWAL_REASON else "source_absent_or_stale")

        val route = source.route?.takeIf {
            fields.isNavigating && it.routeGeneration == fields.noaRouteGeneration && fresh("route") &&
                it.remainingDistanceM != null && it.remainingTimeSec != null
        }
        val routeValid = route != null
        publish("route", route?.let {
            val remaining = requireNotNull(it.remainingDistanceM)
            val remainTime = requireNotNull(it.remainingTimeSec)
            // 全程口径（ROUTE_ALL_DIS / ROUTE_ALL_TIME）必须不小于剩余值才发：
            // 高德按路况重估会出现"全程 < 剩余"，那时算出的进度是假的，整键省略而不是硬凑。
            val total = it.totalDistanceM?.takeIf { distance -> distance >= remaining }
            val totalTime = extras?.totalTimeSec?.takeIf { time -> time >= remainTime }
            RouteData(
                remainDistanceM = remaining,
                remainTimeSec = remainTime,
                totalDistanceM = total,
                movedDistanceM = total?.minus(remaining),
                movedTimeSec = totalTime?.minus(remainTime),
                // 高德 Web 路径规划补出的前方折线（WGS-84、≤256 点）。
                // 门控失败/代次不符时为空数组：CP 侧会出黑图而不是错误几何。
                polyline = routePolyline.take(256),
            ).toJson()
        })

        val guiding = fields.isNavigating && (currentSourceValid || routeValid) &&
            fresh("navigation_status")
        publish("navigation_status", NavigationStatusData(
            mode = if (guiding) "guiding" else "idle",
            guidanceActive = guiding,
            routePresent = routeValid,
        ).toJson())

        val rawLimit = source.roadSpeedLimit?.takeIf {
            amapSelected && fields.isNavigating && it.routeGeneration == fields.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("speed")
        }
        // 原始快照始终是"地图观测"；只有显式绑定到源的导航策略才能替换线上值
        val policyLimit = rawLimit?.policyLimitKph?.takeIf {
            rawLimit.policyReceivedAtMs?.let { receipt ->
                now - receipt in 0..staleTimeout("speed")
            } == true
        }
        val roadLimit = policyLimit ?: rawLimit?.limitKph
        val compatibleLimit = wireRoadLimit(roadLimit)
        if (roadLimit != null && compatibleLimit == null && invalidRoadLimit != roadLimit) {
            Log.w(TAG, "carrot v2 不支持道路限速 $roadLimit，撤销该字段而不是伪造限速")
            invalidRoadLimit = roadLimit
        } else if (compatibleLimit != null) {
            invalidRoadLimit = null
        }

        val sdi = source.sdi?.takeIf {
            fields.isNavigating && it.routeGeneration == fields.noaRouteGeneration && fresh("sdi", "speed")
        }
        val secondary = source.secondarySdi?.takeIf {
            fields.isNavigating && it.routeGeneration == fields.noaRouteGeneration &&
                fresh("sdi_secondary", "speed")
        }
        val section = source.section?.takeIf {
            fields.isNavigating && it.routeGeneration == fields.noaRouteGeneration && fresh("section", "speed")
        }
        listOfNotNull(
            position?.receivedAtMs,
            mapSpeed?.let { source.mapSpeedReceiptMs },
            rawLimit?.let {
                if (policyLimit != null) minOf(it.receivedAtMs, it.policyReceivedAtMs!!) else it.receivedAtMs
            }?.takeIf { compatibleLimit != null },
            sdi?.receivedAtMs,
            secondary?.receivedAtMs,
            section?.receivedAtMs,
        ).minOrNull()?.let { sourceReceipts["speed"] = it }

        val speed = SpeedData(
            currentKph = mapSpeed ?: position?.speedKph,
            roadLimitKph = compatibleLimit,
            primarySdi = sdi?.toJson(),
            sectionActive = section != null,
            sectionSpeedLimitKph = section?.speedLimitKph ?: 0,
            sectionAverageKph = section?.averageKph,
            sectionRemainingDistanceM = section?.remainingM,
            sectionProgress = section?.progress,
            secondarySdi = secondary?.toJson(),
        )
        publish("speed", if (compatibleLimit != null || sdi != null || secondary != null || section != null ||
                mapSpeed != null) {
            speed.toJson()
        } else null)

        val signalSource = source.navigationSignal?.takeIf {
            amapSelected && fields.isNavigating && it.routeGeneration == fields.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("traffic_signal")
        }
        signalSource?.let { sourceReceipts["traffic_signal"] = it.receivedAtMs }
        val amapSignal = signalSource?.toSignal(now)
        lastSignalChosen = TrafficSignalComposer.chosenSource(amapSignal)
        val composedSignal = TrafficSignalComposer.compose(amapSignal)
        publish("traffic_signal", composedSignal?.toJson(), when {
            composedSignal != null -> "source_absent_or_stale"
            else -> "signal_source_missing_unverified_or_expired"
        })

        val laneSource = source.laneCurrent?.takeIf {
            fields.isNavigating && it.routeGeneration == fields.noaRouteGeneration &&
                fresh("lane_current") && now - it.receivedAtMs in 0..staleTimeout("lane_current")
        }
        val orderedLanes = laneSource?.lanes?.takeIf { lanes ->
            lanes.map { it.driveWayNumber }.sorted() == lanes.indices.toList()
        }?.sortedBy { it.driveWayNumber }.orEmpty()
        val lanes = orderedLanes.mapIndexed { index, lane ->
            LaneItem(
                index = index,
                direction = lane.id,
                isRecommended = lane.isRecommended,
                driveWayNumber = lane.driveWayNumber,
                driveWayLaneExtended = lane.driveWayLaneExtended,
                trafficLaneExtendedNew = lane.trafficLaneExtendedNew,
                trafficLaneType = lane.trafficLaneType,
                isAvailable = lane.isAvailable,
            )
        }
        val laneValid = fields.isNavigating && fresh("lane_current") &&
            !fields.laneInfoFromCache && lanes.isNotEmpty()

        val roadCategory = categorySource?.carrotCategory()
        listOfNotNull(
            laneSource?.receivedAtMs?.takeIf { laneValid },
            categorySource?.receivedAtMs?.takeIf { roadCategory != null },
            source.updatedAt["guidance_current"]?.takeIf { laneValid && currentValid },
        ).minOrNull()?.let { sourceReceipts["lane_current"] = it }

        val knownLanes = if (laneValid) lanes else emptyList()
        val laneCount = knownLanes.size
        val turnInfo = if (laneValid) LaneTurnCode.all(knownLanes.map { it.direction }) else null
        // 接收端 control 只读 road_category；没有类别时宁可不发，也不要瞎猜一个类别。
        // 注意：类别有效就必须发，车道图缺失时发 count=0 / visible=false 的"空车道图 + 类别"。
        publish("lane_current", if (roadCategory != null) LaneData(
            laneCount = laneCount,
            lanes = knownLanes,
            recommendedLane = knownLanes.indexOfFirst { it.isRecommended },
            distanceM = fields.nTBTDist.takeIf { laneValid && currentValid },
            visible = laneValid,
            lanePlay = laneValid,
            currentLane = -1,
            turnCode = if (laneValid && currentValid) fields.nTBTTurnType else -1,
            roadCategory = roadCategory,
            turnInfo = turnInfo,
            laneSource = if (laneValid) "map" else "none",
        ).toJson() else null,
            if (laneValid && roadCategory == null) "unknown_road_category_receiver_compat"
            else "source_absent_or_stale")

        // 下一路口车道组：当前没有任何已接入的来源（高德 13012 只给当前路口图），仍然撤销。
        publish("lane_ahead", null, "next_junction_lane_map_absent")
        publish("crossroad", null, "source_unavailable")
        publish("camera_state", null, "source_unavailable")
        publish("composition_state", null, "capture_unavailable")
        publish("app_status", AppStatusData(foreground).toJson())
    }

    private fun config(name: String): StreamConfig? = client.getSession()?.streams?.get("json:$name")

    private fun staleTimeout(name: String): Long =
        (config(name)?.params?.get("stale_timeout_ms") as? Number)?.toLong()?.coerceAtLeast(1)
            ?: NaviV2Constants.STALE_TIMEOUT_MS

    private fun publish(name: String, value: JSONObject?, reason: String = "source_absent_or_stale") {
        val config = config(name)?.takeIf { it.enabled && enabled[name] != false } ?: return
        val now = clock()
        val present = value != null
        val text = value?.toString()
        val sourceTimestampMs = if (present && name != "app_status") sourceReceipts[name] ?: now else now
        val previous = sent[name]

        // 组合值字段减少（例如限速被撤销）时必须显式撤销，即使仍在节流窗口内
        val removesFields = previous?.value?.let {
            present && previous.present && fieldsWithdrawn(JSONObject(it), value)
        } == true
        if (removesFields) {
            if (!client.sendJsonData(name, false, null, reason = "source_fields_withdrawn",
                    sourceTimestampMs = now)) return
            sent[name] = SentState(false, null, now, now, "source_fields_withdrawn")
        }

        val effectivePrevious = sent[name]
        val changed = previous == null || previous.present != present || previous.value != text ||
            (present && name != "app_status" && previous.sourceTimestampMs != sourceTimestampMs) ||
            (!present && previous.reason != reason)
        val interval = (config.params["interval_ms"] as? Number)?.toLong()?.coerceAtLeast(0) ?: 1000L
        val mode = config.params["delivery_mode"] as? String ?: "on_change"
        val timed = name != "lane_current" && mode in setOf("periodic", "on_change_with_heartbeat") &&
            (previous == null || now - previous.sentAtMs >= interval)
        if (!changed && !timed) return
        // 撤销不能排在活数据节流后面
        if (present && effectivePrevious?.present == true && now - effectivePrevious.sentAtMs < interval) return

        if (client.sendJsonData(name, present, value, reason = if (present) null else reason,
                sourceTimestampMs = sourceTimestampMs)) {
            sent[name] = SentState(present, text, now, sourceTimestampMs, reason.takeIf { !present })
            if(name=="speed")Log.d("SrLimit","v2 sent="+value?.opt("road_limit_kph"))
            //route 的派生值与 lane 的转向码只能靠现场核对，加一条日志便于取证
            if (name == "route" || name == "lane_current") {
                Log.d(TAG, "$name -> ${if (present) text else "absent:$reason"}")
            }
        }
    }

    @Synchronized
    internal fun sentLimitKph():Int? {
        if(!running || !client.isReady())return null
        val item=sent["speed"]?.takeIf { it.present && clock()-it.sentAtMs in 0..staleTimeout("speed") } ?: return null
        return item.value?.let { wireRoadLimit(JSONObject(it).optInt("road_limit_kph")) }
    }

    @Synchronized
    internal fun deliverySnapshot(): NaviDeliverySnapshot {
        if (!running || !client.isReady()) return NaviDeliverySnapshot()
        val tracked = setOf("route", "guidance_current", "guidance_next", "lane_current")
        return NaviDeliverySnapshot(
            true,
            sent.filter { (name, state) -> name in tracked && state.present }.keys.toSet(),
            sent.filter { (name, state) -> name in tracked && !state.present }.keys.toSet(),
        )
    }

    @Synchronized
    fun debugSnapshot(): JSONObject = JSONObject().apply {
        val now = clock()
        put("streamCount", sent.size)
        put("presentCount", sent.values.count { it.present })
        put("signalChosen", lastSignalChosen)
        NaviV2Constants.JSON_NAMES.forEach { name ->
            val state = sent[name]
            put(name, JSONObject().apply {
                put("present", state?.present ?: false)
                put("ageMs", state?.let { now - it.sentAtMs } ?: -1)
                put("value", state?.value ?: JSONObject.NULL)
                put("reason", state?.reason ?: JSONObject.NULL)
            })
        }
    }
}

private val BOOLEAN_FLAG_KEYS = setOf(
    "visible", "lane_play", "active", "guidance_active", "route_present",
)

private fun fieldsWithdrawn(previous: JSONObject, value: JSONObject?): Boolean {
    if (value == null) return true
    val keys = previous.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        if (!value.has(key)) return true
        val old = previous.opt(key)
        val current = value.opt(key)
        if (key in BOOLEAN_FLAG_KEYS && old == true && current == false) return true
        // route.polyline 由有变无是「撤销几何」，发空数组即可：CP 侧会清空外部
        // 几何（黑图），但若把整条 route 流撤成 present=false，会连带把
        // remain_distance_m / remain_time_sec 清零，反而影响 HUD 与 TBT。
        if (key == "polyline") continue
        if (old is JSONArray && current is JSONArray && old.length() > 0 && current.length() == 0) return true
        if (old is JSONObject && current is JSONObject && fieldsWithdrawn(old, current)) return true
    }
    return false
}
