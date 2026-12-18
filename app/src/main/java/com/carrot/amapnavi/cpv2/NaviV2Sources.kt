package com.carrot.amapnavi.cpv2

/**
 * 导航源快照与「源新鲜度」追踪。
 *
 * 移植自 navipilot 的 `AmapNaviSourceData.kt` + `NaviSourceTracker.kt`，按本次范围（A+B+C）
 * 做了裁剪：
 *  - 去掉 cruise（巡航态）相关：AmapCruiseSnapshot / AmapCruiseRoad / AmapSectionDisplay
 *  - 去掉 roadNotice / trafficSegments（本次不下发这两条流）
 *  - 去掉 7711 世界量（车端灯态）相关，灯态只走高德 60073
 *
 * 保留的核心语义：**每个源各自独立的新鲜度时间戳**。导航正文、限速、SDI、区间测速、
 * 灯态、车道图互不续期；任何"刷新一下整体状态"都不能把旧源救活。
 */

private const val AMAP_EXPRESSWAY_TYPE = 6
private const val LAST_FIRST_GROUP_REGULAR_TYPE = 5
private const val FIRST_SECOND_GROUP_REGULAR_TYPE = 7
private const val LAST_SECOND_GROUP_REGULAR_TYPE = 9
private const val CARROT_REGULAR_CATEGORY = 6

internal const val MAX_SIGNAL_DIRECTION = 5
internal const val MAX_SIGNAL_SECONDS = 999
private const val MAX_RAW_LIMIT_KPH = 249
private const val MAX_LANE_COUNT = 16

// ─────────────────────────── 源数据结构 ───────────────────────────

data class AmapRouteSource(
    val remainingDistanceM: Int?,
    val remainingTimeSec: Int?,
    val totalDistanceM: Int?,
    val routeGeneration: Long,
    val receivedAtMs: Long,
)

data class AmapSdiSource(
    val type: Int,
    val distanceM: Int,
    val speedLimitKph: Int?,
    val routeGeneration: Long,
    val receivedAtMs: Long,
    val blockType: Int? = null,
    /** 区间测速状态：2=区间进行中（CP 的 sdi.section_type） */
    val sectionType: Int? = null,
    /** 区间总长度（CP 的 sdi.block_distance_m） */
    val blockDistanceM: Int? = null,
) {
    fun toJson() = org.json.JSONObject().apply {
        put("type", type)
        put("distance_m", distanceM)
        speedLimitKph?.let { put("speed_limit_kph", it) }
        blockType?.let {
            put("block_type", it)
            speedLimitKph?.let { limit -> put("block_speed_kph", limit) }
            put("block_distance_m", blockDistanceM ?: distanceM)
        }
        sectionType?.let { put("section_type", it) }
    }
}

data class AmapSectionSource(
    val speedLimitKph: Int,
    val remainingM: Double,
    val averageKph: Double?,
    val progress: Double?,
    val routeGeneration: Long,
    val receivedAtMs: Long,
)

data class AmapRoadCategorySource(
    val roadType: Int,
    val routeGeneration: Long,
    val receivedAtMs: Long,
) {
    fun carrotCategory(): Int? = when (roadType) {
        0, AMAP_EXPRESSWAY_TYPE -> 1
        in 1..LAST_FIRST_GROUP_REGULAR_TYPE,
        in FIRST_SECOND_GROUP_REGULAR_TYPE..LAST_SECOND_GROUP_REGULAR_TYPE -> CARROT_REGULAR_CATEGORY
        else -> null
    }
}

/** 高德道路限速原始观测，以及（可选的）已绑定源的策略调整值。 */
data class AmapRoadSpeedLimit(
    val limitKph: Int,
    val policyLimitKph: Int? = null,
    val policyReceivedAtMs: Long? = null,
    val routeGeneration: Long,
    val receivedAtMs: Long,
)

data class AmapNavigationSignalSource(
    val status: Int,
    val direction: Int,
    val countdownSec: Int,
    val routeGeneration: Long,
    val receivedAtMs: Long,
) {
    fun toSignal(nowMs: Long): TrafficSignalData? {
        val ageMs = nowMs - receivedAtMs
        // 目前只有这两种相位有可验证的线上语义，其它方向码只有日志标签，不下发
        val verifiedPhase = status == 1 || (status == 2 && direction == 1)
        val timed = countdownSec in 1..MAX_SIGNAL_SECONDS && ageMs in 0 until countdownSec * 1000L
        if (!verifiedPhase || direction !in 0..MAX_SIGNAL_DIRECTION || !timed) return null
        val remaining = countdownSec - (ageMs / 1000).toInt()
        return TrafficSignalData(
            visible = true,
            redValid = status == 1, redOn = status == 1, redRemainSec = remaining,
            leftValid = status == 2 && direction == 1,
            leftOn = status == 2 && direction == 1, leftRemainSec = remaining,
        )
    }
}

/** 单条地图车道。`id` 保留源侧原始图标串，供 LaneTurnCode 翻译成 CP 转向码。 */
data class AmapLaneInfo(
    val driveWayNumber: Int,
    val id: String,
    val isRecommended: Boolean = false,
    val driveWayLaneExtended: String = "0",
    val trafficLaneExtendedNew: Int = 0,
    val trafficLaneType: Int = 0,
    /**
     * 该车道在本路口是否可通行。
     *
     * CP 的车道条只看 `available[i] > 0` 就点亮（绿底绿箭头），不看方向码，
     * 所以这里只给"能不能走"这一个布尔，不塞方向——塞方向等于猜 CP 的私有约定。
     * 灰道（X）、可变车道（V）、未知图标一律 false：不确定就不点亮。
     */
    val isAvailable: Boolean = true,
)

data class AmapLaneDisplaySnapshot(
    val lanes: List<AmapLaneInfo>,
    val routeGeneration: Long,
    val receivedAtMs: Long,
)

data class AmapGuideExtras(
    val routeGeneration: Long,
    val receivedAtMs: Long,
    val currentSegmentSec: Int? = null,
    val nextSegmentSec: Int? = null,
    /** 高德 10001 的 ROUTE_ALL_TIME（全程预估时间，秒）：route.moved_time_sec 的来源 */
    val totalTimeSec: Int? = null,
)

data class NaviPositionSample(
    val latitude: Double,
    val longitude: Double,
    val headingDeg: Double? = null,
    val speedKph: Double? = null,
    val roadName: String = "",
    val receivedAtMs: Long,
) {
    fun isFresh(nowMs: Long, timeoutMs: Long): Boolean =
        nowMs - receivedAtMs in 0..timeoutMs && validCoordinates(latitude, longitude)

    companion object {
        fun validCoordinates(latitude: Double, longitude: Double): Boolean =
            latitude.isFinite() && longitude.isFinite() &&
                latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
                (latitude != 0.0 || longitude != 0.0)
    }
}

// ─────────────────────────── 追踪器 ───────────────────────────

/**
 * 源时钟放在 `NaviFields` 之外：任何"整体刷新"都不会顺带把旧源续期。
 */
class NaviSourceTracker(private val clock: () -> Long = System::currentTimeMillis) {

    private val updatedAt = mutableMapOf<String, Long>()
    private val controlSourceReceipts = mutableMapOf<String, Long>()

    private var mapPosition: NaviPositionSample? = null

    /**
     * 高德车速，独立于位置保存。
     * 模拟导航/无 GPS 时高德会给 (0,0) 坐标（位置无效），但车速是有效的，
     * 所以车速不能跟着位置一起丢，否则 speed 流会缺 current_kph。
     */
    @Volatile
    private var mapSpeedKph: Double? = null

    @Volatile
    private var mapSpeedReceiptMs: Long = 0L
    private var phonePosition: NaviPositionSample? = null
    /** 手机自身 GPS（WGS-84）。独立于高德广播，导航结束后仍持续有效。 */
    private var phoneGpsPosition: NaviPositionSample? = null
    private var route: AmapRouteSource? = null
    private var sdi: AmapSdiSource? = null
    private var secondarySdi: AmapSdiSource? = null
    private var section: AmapSectionSource? = null
    private var roadCategory: AmapRoadCategorySource? = null
    private var roadSpeedLimit: AmapRoadSpeedLimit? = null
    private var navigationSignal: AmapNavigationSignalSource? = null
    private var laneCurrent: AmapLaneDisplaySnapshot? = null
    private var guideExtras: AmapGuideExtras? = null
    private var lastLaneDisplayReceiptMs: Long? = null
    private var lastAmapSelected: Boolean? = null
    private var lastPublicationMs: Long? = null

    @Synchronized
    fun update(vararg names: String, nowMs: Long = clock()) {
        names.forEach { updatedAt[it] = nowMs }
    }

    @Synchronized
    fun invalidate(vararg names: String) {
        names.forEach { updatedAt.remove(it) }
        if ("lane_current" in names) laneCurrent = null
        if ("road_category" in names) roadCategory = null
        if ("route" in names) route = null
        if ("sdi" in names) sdi = null
        if ("sdi_secondary" in names) secondarySdi = null
        if ("section" in names) section = null
        if ("traffic_signal" in names) navigationSignal = null
    }

    private fun acceptControlReceipt(name: String, routeGeneration: Long, receivedAtMs: Long): Boolean {
        val boundary = updatedAt["ui_route_changed"]
        val equalAllowed = name != "lane_current" && receivedAtMs == boundary
        val afterBoundary = boundary == null || receivedAtMs > boundary || equalAllowed
        val advancing = controlSourceReceipts[name]?.let { receivedAtMs > it } ?: true
        val sameRoute = guideExtras?.let { it.routeGeneration == routeGeneration } ?: true
        if (!afterBoundary || !advancing || !sameRoute) return false
        controlSourceReceipts[name] = receivedAtMs
        return true
    }

    @Synchronized
    fun updateGuideExtras(extras: AmapGuideExtras) {
        if (guideExtras?.let {
                extras.routeGeneration != it.routeGeneration ||
                    extras.receivedAtMs - it.receivedAtMs !in 0..NaviV2Constants.STALE_TIMEOUT_MS
            } == true) {
            laneCurrent = null
        }
        guideExtras = extras
    }

    @Synchronized
    fun updateRoute(value: AmapRouteSource) {
        if (!acceptControlReceipt("route", value.routeGeneration, value.receivedAtMs)) return
        route = value
        update("route", nowMs = value.receivedAtMs)
    }

    /**
     * 10003 路线信息：只补"全程距离"，剩余距离/时间仍然由 10001 提供。
     * 不能走 updateRoute —— 那会把 remaining 一起覆盖掉。
     * 也不刷新 route 流的新鲜度：route 流的 present/撤销由 10001 决定。
     */
    @Synchronized
    fun updateRouteTotal(distanceM: Int) {
        val current = route ?: return
        if (current.totalDistanceM == distanceM) return
        route = current.copy(totalDistanceM = distanceM)
    }

    @Synchronized
    fun updateSdi(value: AmapSdiSource?, routeGeneration: Long, receivedAtMs: Long, secondary: Boolean = false) {
        val name = if (secondary) "sdi_secondary" else "sdi"
        if (!acceptControlReceipt(name, routeGeneration, receivedAtMs)) return
        if (secondary) secondarySdi = value else sdi = value
        if (value == null) invalidate(name) else update(name, nowMs = receivedAtMs)
    }

    @Synchronized
    fun updateRoadCategory(roadType: Int?, routeGeneration: Long, receivedAtMs: Long) {
        if (!acceptControlReceipt("road_category", routeGeneration, receivedAtMs)) return
        roadCategory = roadType?.takeIf { it in 0..10 }?.let {
            AmapRoadCategorySource(it, routeGeneration, receivedAtMs)
        }
        if (roadCategory != null) update("road_category", nowMs = receivedAtMs)
        else invalidate("road_category")
    }

    @Synchronized
    fun updateRoadSpeedLimit(limitKph: Int?, routeGeneration: Long, receivedAtMs: Long,
                             policyLimitKph: Int? = null, policyReceivedAtMs: Long? = null) {
        val valid = limitKph?.takeIf { it in 1..MAX_RAW_LIMIT_KPH }
        roadSpeedLimit = valid?.let {
            AmapRoadSpeedLimit(
                limitKph = it,
                policyLimitKph = policyLimitKph?.takeIf { p -> p in 10..200 && p % 10 == 0 },
                policyReceivedAtMs = policyReceivedAtMs,
                routeGeneration = routeGeneration,
                receivedAtMs = receivedAtMs,
            )
        }
        if (valid != null) update("road_limit", nowMs = receivedAtMs) else invalidate("road_limit")
    }

    @Synchronized
    fun updateNavigationSignal(
        status: Int?, direction: Int?, countdownSec: Int?, routeGeneration: Long, receivedAtMs: Long,
    ) {
        if (!acceptControlReceipt("traffic_signal", routeGeneration, receivedAtMs)) return
        val received = if (status != null && direction != null && countdownSec != null) {
            AmapNavigationSignalSource(status, direction, countdownSec, routeGeneration, receivedAtMs)
        } else null
        navigationSignal = received
        if (received != null) update("traffic_signal", nowMs = receivedAtMs)
        else invalidate("traffic_signal")
    }

    @Synchronized
    fun updateSection(remainingM: Double?, averageKph: Double?, progress: Double?,
                      speedLimitKph: Int?, routeGeneration: Long,
                      nowMs: Long = clock()) {
        if (!acceptControlReceipt("section", routeGeneration, nowMs)) return
        val validRemaining = remainingM?.takeIf { it.isFinite() && it >= 1 }
        val validLimit = speedLimitKph?.takeIf { it in 1..MAX_RAW_LIMIT_KPH }
        section = if (validRemaining != null && validLimit != null) {
            AmapSectionSource(validLimit, validRemaining, averageKph, progress, routeGeneration, nowMs)
        } else null
        update("section", nowMs = nowMs)
    }

    @Synchronized
    fun updateLaneDisplay(lanes: List<AmapLaneInfo>?, routeGeneration: Long, nowMs: Long) {
        val boundary = updatedAt["ui_route_changed"]
        laneCurrent = lanes?.takeIf {
            it.size in 1..MAX_LANE_COUNT && (boundary == null || nowMs > boundary) &&
                (lastLaneDisplayReceiptMs == null || nowMs > lastLaneDisplayReceiptMs!!)
        }?.let { AmapLaneDisplaySnapshot(it.toList(), routeGeneration, nowMs) }
        lastLaneDisplayReceiptMs = maxOf(lastLaneDisplayReceiptMs ?: Long.MIN_VALUE, nowMs)
    }

    @Synchronized
    fun updatePosition(sample: NaviPositionSample, mapMatched: Boolean) {
        if (mapMatched) {
            // 10065 只带坐标/车速，不带路名；路名来自 10001，
            // 所以新样本没路名时要沿用旧值，不能把 vehicle.road_name 冲掉。
            val old = mapPosition
            mapPosition = if (old != null && sample.roadName.isEmpty()) {
                sample.copy(roadName = old.roadName)
            } else {
                sample
            }
        } else phonePosition = sample
    }

    /**
     * 手机自身 GPS 定位（WGS-84，无需 GCJ-02 转换）。
     * 路名沿用高德广播，避免把 vehicle.road_name 冲空；CP 的 HUD/隧道判定要用它。
     */
    @Synchronized
    fun updatePhoneGpsPosition(sample: NaviPositionSample) {
        val name = sample.roadName.ifEmpty { mapPosition?.roadName.orEmpty() }
        phoneGpsPosition = sample.copy(roadName = name)
    }

    /** 记录高德车速（与位置解耦）。传 null 表示这次没有车速。 */
    @Synchronized
    fun updateMapSpeed(kph: Double?, receivedAtMs: Long) {
        if (kph != null && kph.isFinite() && kph >= 0.0) {
            mapSpeedKph = kph
            mapSpeedReceiptMs = receivedAtMs
        }
    }

    /** 路线切换 / 退出导航：把所有控制类源一起作废，并打一个 ui_route_changed 边界。 */
    @Synchronized
    fun resetGuideDisplay(nowMs: Long = clock()) {
        invalidate("guidance_current", "guidance_next", "route", "lane_current", "road_category",
            "traffic_signal", "road_limit", "sdi", "sdi_secondary", "section")
        guideExtras = null
        roadSpeedLimit = null
        lastLaneDisplayReceiptMs = null
        controlSourceReceipts.clear()
        update("ui_route_changed", nowMs = nowMs)
    }

    @Synchronized
    fun stopNavigation(nowMs: Long = clock()) {
        invalidate("guidance_current", "guidance_next", "route", "road_limit", "sdi", "sdi_secondary",
            "section", "traffic_signal", "lane_current", "road_category")
        mapSpeedKph = null
        mapSpeedReceiptMs = 0L
        guideExtras = null
        roadSpeedLimit = null
        lastLaneDisplayReceiptMs = null
        controlSourceReceipts.clear()
        invalidate("ui_route_changed")
        update("navigation_status", nowMs = nowMs)
    }

    /**
     * 发布前采样。高德未被选中（切到其它导航 App）或时钟回退时，整体作废并打边界，
     * 避免把上一轮的数据继续当成有效值发出去。
     */
    @Synchronized
    fun publicationSnapshot(nowMs: Long, amapSelected: Boolean): Snapshot {
        if ((!amapSelected && lastAmapSelected != false) || lastPublicationMs?.let { nowMs < it } == true) {
            stopNavigation(nowMs)
            update("ui_route_changed", nowMs = nowMs)
        }
        lastAmapSelected = amapSelected
        lastPublicationMs = nowMs
        return snapshot()
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        updatedAt = updatedAt.toMap(),
        mapPosition = mapPosition,
        phonePosition = phonePosition,
        phoneGpsPosition = phoneGpsPosition,
        mapSpeedKph = mapSpeedKph,
        mapSpeedReceiptMs = mapSpeedReceiptMs,
        guideExtras = guideExtras,
        roadSpeedLimit = roadSpeedLimit,
        roadCategory = roadCategory,
        navigationSignal = navigationSignal,
        laneCurrent = laneCurrent,
        route = route,
        sdi = sdi,
        secondarySdi = secondarySdi,
        section = section,
    )

    data class Snapshot(
        val updatedAt: Map<String, Long>,
        val mapPosition: NaviPositionSample? = null,
        val phonePosition: NaviPositionSample? = null,
        val phoneGpsPosition: NaviPositionSample? = null,
        val mapSpeedKph: Double? = null,
        val mapSpeedReceiptMs: Long = 0L,
        val guideExtras: AmapGuideExtras? = null,
        val roadSpeedLimit: AmapRoadSpeedLimit? = null,
        val roadCategory: AmapRoadCategorySource? = null,
        val navigationSignal: AmapNavigationSignalSource? = null,
        val laneCurrent: AmapLaneDisplaySnapshot? = null,
        val route: AmapRouteSource? = null,
        val sdi: AmapSdiSource? = null,
        val secondarySdi: AmapSdiSource? = null,
        val section: AmapSectionSource? = null,
    ) {
        fun isFresh(name: String, nowMs: Long, timeoutMs: Long): Boolean =
            updatedAt[name]?.let { nowMs - it in 0..timeoutMs } == true

        /**
         * 手机自身 GPS 优先：C3 内置 GPS 慢且易丢，高德广播在模拟导航/无定位时
         * 还会给 (0,0)。手机 fix 新鲜时就用它，高德地图匹配位置只作兜底。
         * 注意手机定位不随 amapSelected 撤销——定位源与导航源是两回事。
         */
        fun position(nowMs: Long, timeoutMs: Long, amapSelected: Boolean = true): NaviPositionSample? =
            phoneGpsPosition?.takeIf { it.isFresh(nowMs, timeoutMs) }
                ?: mapPosition?.takeIf { amapSelected && it.isFresh(nowMs, timeoutMs) }
                ?: phonePosition?.takeIf { it.isFresh(nowMs, timeoutMs) }

        /** 高德车速（与位置无关），超时就返回 null。 */
        fun mapSpeed(nowMs: Long, timeoutMs: Long): Double? =
            mapSpeedKph?.takeIf { nowMs - mapSpeedReceiptMs in 0..timeoutMs }
    }
}
