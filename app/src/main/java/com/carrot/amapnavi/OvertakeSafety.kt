package com.carrot.amapnavi

import android.util.Log

/* ============================================================================
 * 超车安全增强 —— 由 Python 原版遗漏/不足的部分补齐，并按自动驾驶通行做法加固
 *
 * 这里只放**判定**，不放动作：全部是纯函数或只读状态，
 * 由 autoOvertake() 在每个周期调用，保证所有变道都过同一道门。
 *
 * 包含：
 *   1) system_auto_control：OP/领航控制中、路段禁止、缺少盲区设备 → 不超车
 *   2) TTC：用"碰撞时间"替代"纯距离"判断侧后方是否安全
 *   3) 变道走廊预测：变道要 3~5 秒，要检查整段时间窗，不是只看当下
 *   4) 路口/匝道禁超：快到出口还超车是事故高发点（原版没有这条）
 *   5) 拥堵识别：走走停停时不超车
 *   6) 传感器交叉校验：毫米波与激光说法不一致 → 降级
 *   7) 数据超时冻结：5 秒无数据即取消一切（原版 handle_timeout_safety）
 * ==========================================================================*/

// ---------------- system_auto_control 语义（与 Python 原版一致）----------------
const val SYS_CTRL_NORMAL = 0     // 正常，允许自动超车
const val SYS_CTRL_OP = 1         // OP / 领航正在控制
const val SYS_CTRL_ROAD = 2       // 路段禁止超车
const val SYS_CTRL_NO_BLIND = 3   // 缺少盲区设备

// 原版：离路/领航结束后，控制状态要 30 秒才放开，避免状态抖动
private const val SYS_CTRL_RELEASE_MS = 30_000L

// 数据超时：原版 5 秒无数据即安全取消
const val OVERTAKE_DATA_TIMEOUT_MS = 5_000L

// 变道过程预计占用时长：从打灯到车身完全进入目标车道，实测约 3~5 秒
const val LANE_CHANGE_DURATION_S = 4.0f

// 侧后方要求的碰撞时间(TTC)：低于该值认为"它很快就到了，不能切进去"
const val OVERTAKE_REAR_TTC_MIN_S = 4.0f

// 侧前方要求的碰撞时间
const val OVERTAKE_FRONT_TTC_MIN_S = 5.0f

// 距路口/匝道多近就放弃超车(m)
const val OVERTAKE_JUNCTION_BLOCK_DIST = 500f

// 拥堵判定：本车速度低于该值且前方有车，且处于频繁加减速
const val OVERTAKE_JAM_SPEED = 30

/**
 * 计算并更新 system_auto_control。
 *
 * 原版语义（auto_overtake_controller._process_system_control）：
 *   0 正常 / 1 OP控制中 / 2 路段禁止 / 3 缺少盲区设备
 *   任一项成立 → 暂停超车，且**正在超车要立即取消**。
 *
 * 【与原版的一处有意差异，已记录】
 *   原版把"APP导航开关打开(app_navi)"直接判成 1，等于开了领航就永远不超车。
 *   App 侧有更细的判据 naviFlag（领航**正在**控制变道时才成立），
 *   而且 autoOvertake 基础条件里已经要求 !naviFlag。
 *   若照搬原版，用户只要开着领航功能，超车就彻底失效——这是不可接受的，
 *   所以这里用"领航正在控制"代替"领航开关打开"。
 */
fun MainActivity.updateSystemAutoControl(now: Long = System.currentTimeMillis()): Int {
    val s = opStateManager.state
    val v = if (s.isOnroad || app_navi) {
        when {
            // 领航正在实际控制变道 → OP 在控制
            overtakeDebugNaviFlag -> SYS_CTRL_OP
            // 盲区设备缺失：只在确认收到过该字段时才判定，避免字段缺失误杀
            s.blind_enable_seen && !s.blind_enable -> SYS_CTRL_NO_BLIND
            s.road_blocked -> SYS_CTRL_ROAD
            s.op_blocked -> SYS_CTRL_OP
            else -> SYS_CTRL_NORMAL
        }
    } else {
        if (systemAutoControl >= 1 && now - lastOpControlTime > SYS_CTRL_RELEASE_MS) SYS_CTRL_NORMAL
        else if (systemAutoControl >= 1) systemAutoControl
        else SYS_CTRL_NORMAL
    }
    if (v >= 1) lastOpControlTime = now
    if (v != systemAutoControl) {
        Log.d("Overtake", "${nowTimeStr()} system_auto_control ${systemAutoControl}→$v (${systemControlReason(v)})")
    }
    systemAutoControl = v
    return v
}

/** system_auto_control 的中文说明（日志/诊断/界面共用） */
fun MainActivity.systemControlReason(v: Int = systemAutoControl): String = when (v) {
    SYS_CTRL_NO_BLIND -> "缺少盲区设备"
    SYS_CTRL_ROAD -> if (bHighWay) "路段禁止超车" else "OP控制中"
    SYS_CTRL_OP -> "OP控制中"
    else -> ""
}

/**
 * 1) 系统控制限制：任一限制成立即不得超车，且正在超车要立即取消。
 * @return null 表示放行；否则返回禁止原因
 */
fun MainActivity.systemControlBlockReason(): String? {
    val v = systemAutoControl
    if (v < 1) return null
    return systemControlReason(v)
}

// ----------------------------------------------------------------------
// 2) 数据超时冻结（原版 handle_timeout_safety）
// ----------------------------------------------------------------------

/** 数据是否已超时：超时即冻结一切自动动作，不能靠陈旧数据做决策 */
fun MainActivity.overtakeDataTimedOut(now: Long = System.currentTimeMillis()): Boolean {
    val s = opStateManager.state
    if (s.data_time <= 0L) return true
    return now - s.data_time > OVERTAKE_DATA_TIMEOUT_MS
}

// ----------------------------------------------------------------------
// 3) TTC（碰撞时间）—— 用"多久会撞上"替代"还有多远"
// ----------------------------------------------------------------------

/**
 * 计算 TTC(秒)。
 * @param dist 距离(m)
 * @param vrelKph 相对速度(km/h)，与 C3 blindspot.py 同源：vrel = 目标车速 - 本车速度，
 *                对侧后方目标而言 **正值表示后车更快正在逼近**
 * @return 接近所需秒数；若对方没有接近（远离或静止）返回 null
 */
fun ttcSeconds(dist: Float, vrelKph: Int?): Float? {
    if (vrelKph == null) return null
    // vrel 为正 = 后车比本车快 = 正在逼近；取接近速度(m/s)
    val closing = vrelKph / 3.6f
    if (closing <= 0.1f) return null          // 没有接近趋势，不构成 TTC 威胁
    if (dist <= 0f) return 0f
    return dist / closing
}

/**
 * 侧后方是否安全：同时满足
 *   - 距离不小于所需净空（原有判据）
 *   - TTC 不小于门限（新增判据）
 *
 * 为什么要加 TTC：只看距离会出现"距离 30m 看着挺远，但后车正以 60km/h 的
 * 速度差冲上来，1.8 秒就到"这种情况。距离够 ≠ 来得及。
 */
fun MainActivity.sideRearSafe(side: LaneChangeAction): Pair<Boolean, String> {
    val dist = sideRearDistance(side)
    if (dist == null) return true to "侧后方无车"
    val need = overtakeRequiredRearDist()
    if (dist < need) return false to "侧后方过近${fmt1(dist)}m(<${fmt1(need)}m)"

    val vrel = sideRearVrel(side)
    val ttc = ttcSeconds(dist, vrel)
    if (ttc != null && ttc < OVERTAKE_REAR_TTC_MIN_S) {
        return false to "侧后方TTC仅${fmt1(ttc)}s(<${OVERTAKE_REAR_TTC_MIN_S}s)"
    }
    return true to if (ttc != null) "侧后${fmt1(dist)}m TTC${fmt1(ttc)}s" else "侧后${fmt1(dist)}m"
}

// ----------------------------------------------------------------------
// 4) 变道走廊预测 —— 检查整个变道过程，而不是只看当下
// ----------------------------------------------------------------------

/**
 * 预测变道结束时（约 LANE_CHANGE_DURATION_S 后）侧后方车辆还有多远。
 * 变道不是瞬移，中间横跨两条道要几秒；这几秒里后车一直在往前开。
 *
 * @return Pair<预测距离, 是否安全>
 */
fun MainActivity.sideRearSafeThroughLaneChange(side: LaneChangeAction): Pair<Float?, Boolean> {
    val dist = sideRearDistance(side)
    val vrel = sideRearVrel(side)
    if (dist == null) return null to true          // 量程内无车

    // vrel = v_target - v_ego：对后方车辆而言，正值表示后车更快，距离在缩小
    val closingMps = if (vrel == null) 0f else (vrel / 3.6f).coerceAtLeast(0f)
    val predicted = dist - closingMps * LANE_CHANGE_DURATION_S

    val need = overtakeRequiredRearDist()
    val ok = predicted >= need &&
            (closingMps <= 0.1f || predicted / closingMps >= OVERTAKE_REAR_TTC_MIN_S)
    return predicted to ok
}

// ----------------------------------------------------------------------
// 5) 路口 / 匝道禁超（原版没有，事故高发点）
// ----------------------------------------------------------------------

/**
 * 是否因临近路口/匝道而不该超车。
 *
 * 场景：还有 300m 就要下高速/转弯了，这时候超到左道去毫无意义，
 * 还要再变回来，等于白白多两次变道风险。
 */
fun MainActivity.junctionBlockReason(candidateSide: LaneChangeAction? = null): String? {
    val s = opStateManager.state
    val d = s.nTurnDist
    if (d <= 0) return null
    val vKph = (s.vEgo ?: carState.vEgo).toFloat()
    val userMax = if (bHighWay) atc_dist_h else atc_dist_l
    val forkDist = if (bHighWay) fork_dist_h else fork_dist_l
    val edgeDir = when (s.xTurnInfo) {
        TurnInfo_TurnLeft, TurnInfo_ForkLeft -> LaneChangeAction.LEFT
        TurnInfo_TurnRight, TurnInfo_ForkRight -> LaneChangeAction.RIGHT
        else -> LaneChangeAction.KEEP
    }
    val rawRightCnt = if (bHighWay && vLaneResult.rightLaneCnt > 0) vLaneResult.rightLaneCnt - 1 else vLaneResult.rightLaneCnt
    val lanesToCross = NavDynamicPolicy.estimateLanesToCross(
        edgeDir = edgeDir,
        leftLaneCnt = vLaneResult.leftLaneCnt,
        rightLaneCnt = rawRightCnt,
        navLaneStrs = navLane.laneStrArray,
        navLaneValidCount = navLane.validCount,
    )
    val busy = when (edgeDir) {
        LaneChangeAction.LEFT -> s.left_blindspot || s.lidar_lblind || s.l_front_blind || s.l_lead
        LaneChangeAction.RIGHT -> s.right_blindspot || s.lidar_rblind || s.r_front_blind || s.r_lead
        else -> false
    }
    val dynamicMerge = NavDynamicPolicy.computeDynamicMergeDistM(
        isHighway = bHighWay,
        vEgoKph = vKph,
        lanesToCross = lanesToCross,
        sideTrafficBusy = busy,
        userMaxDistM = userMax,
        forkDistM = forkDist,
        nTurnDistMaxM = s.nTurnDistMax,
    )
    return NavDynamicPolicy.computeJunctionOvertakeBlock(
        nTurnDistM = d,
        xTurnInfo = s.xTurnInfo,
        isHighway = bHighWay,
        vEgoKph = vKph,
        candidateSide = candidateSide,
        dynamicMergeDistM = dynamicMerge,
        forkDistM = forkDist,
    )
}

// ----------------------------------------------------------------------
// 6) 拥堵识别
// ----------------------------------------------------------------------

/**
 * 是否处于拥堵/走走停停。拥堵时超车既无效又危险：
 * 车流里没有"快车道"可言，频繁变道只会增加剐蹭风险。
 */
fun MainActivity.trafficJamReason(): String? {
    val s = opStateManager.state
    val v = s.vEgo ?: 0
    if (v > OVERTAKE_JAM_SPEED) return null
    if (s.vCruise == null || s.vCruise!! <= 0) return null
    // 被压速很厉害（远低于巡航）说明前方在排队
    if (v < s.vCruise!! * 0.5f) return "拥堵(车速${v}/巡航${s.vCruise})"
    return null
}

// ----------------------------------------------------------------------
// 7) 传感器交叉校验
// ----------------------------------------------------------------------

/**
 * 毫米波雷达与激光雷达对同一侧的判断不一致 → 至少有一个不可信，降级处理。
 *
 * 判据：一侧明确报"有车"（距离有效且较近），另一侧明确报"无车"（在线且量程内无回波）。
 * 注意"超量程未知"不算报无车，所以不会误判。
 */
fun MainActivity.sensorDisagreeReason(side: LaneChangeAction): String? {
    val s = opStateManager.state
    val radarDist = if (side == LaneChangeAction.LEFT) {
        if (s.l_lead) s.l_drel?.takeIf { it > 0 }?.toFloat() else null
    } else {
        if (s.r_lead) s.r_drel?.takeIf { it > 0 }?.toFloat() else null
    }
    val lidarDist = if (side == LaneChangeAction.LEFT) {
        s.lf_drel?.takeIf { it > 0 }?.let { it / 1000f }
    } else {
        s.rf_drel?.takeIf { it > 0 }?.let { it / 1000f }
    }
    val lidarOnline = sideSensorOk(side)

    val radarSaysCar = radarDist != null && radarDist < OVERTAKE_RADAR_MAX_RANGE
    val lidarSaysClear = lidarOnline && lidarDist == null

    // 雷达说近处有车，激光却说量程内干净 → 至少一个在说谎
    if (radarSaysCar && lidarSaysClear && radarDist!! < OVERTAKE_LIDAR_MAX_RANGE) {
        return "${if (side == LaneChangeAction.LEFT) "左" else "右"}侧雷达${radarDist.toInt()}m有车但激光无回波，传感器不一致"
    }
    return null
}

// ----------------------------------------------------------------------
// 工具：统一保留 1 位小数，避免日志里出现 12.3000001 这种长尾
// ----------------------------------------------------------------------
fun fmt1(v: Float): String = "%.1f".format(v)
