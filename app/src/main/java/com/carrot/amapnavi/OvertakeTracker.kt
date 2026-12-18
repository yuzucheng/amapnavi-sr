package com.carrot.amapnavi

import kotlin.math.abs

/* ============================================================================
 * 车辆跟踪中心（由 Python 版 vehicle_tracker.py 移植）
 *
 * 目的：OP 每帧只给"当前有没有车 / 距离 / 速度"的瞬时值，直接用会抖：
 *   雷达某一帧漏检 → 误判"车道空了" → 变道；下一帧又出现 → 又想变回来。
 * 跟踪中心把连续若干帧合成一个"状态"：
 *   hasVehicle      平滑后的有无车（短时间内丢帧仍算有车，避免抖动）
 *   clearConfidence 畅通置信度 0~1（连续无车帧数越多越高）
 *   isReliablyClear 是否"可靠畅通"（连续无车帧数 + 置信度 + 盲区三重确认）
 *   rearOvertaken   侧后方目标是否已被本车超越（返回原车道的核心判据）
 *   hasOvertaken    侧后方已超越 **且** 侧前方畅通（可以安全切入该车道）
 *
 * 【关键设计：侧前方 / 侧后方必须分开跟踪】
 *   早期版本把两侧合并成"最近的一个目标"，会产生严重误判：
 *     右侧车道同时有 A(侧后方 -30m，已超越) 和 B(侧前方 +80m)
 *     → 取最近者 = A → 判定"已超越" → 触发返回 → 实际是切到 B 前面(cut-in)。
 *   所以这里拆成两个独立通道：
 *     侧前方通道：毫米波前角雷达 + 激光雷达前角   （决定"能不能切进去"）
 *     侧后方通道：激光雷达后角                    （决定"被超的车甩掉了没"）
 *
 * 与 App 原有的传感器判据(LaneChangeSafetyCheck / lidarSideHazard)是互补关系：
 *   原判据 = 硬门（盲区/实线/时距/TTC，任一成立直接禁止）
 *   跟踪中心 = 软判（这辆车是不是真的已经在我后面了）
 * 二者不是替代关系，超车时两者都要过。
 * ==========================================================================*/

// ---------- 跟踪参数（默认常量，后续可移到设置页） ----------
private const val TRACK_HISTORY_SIZE = 10        // 状态历史窗口（帧）
private const val TRACK_MIN_MISSING = 3          // 连续无车多少帧才认为"畅通"
private const val TRACK_CLEAR_CONF = 0.70f       // 畅通置信度阈值
private const val TRACK_KEEP_MS = 1500L          // 丢帧后仍按"有车"保持的时间(ms)
private const val TRACK_DISAPPEAR_MS = 2000L     // 目标消失多久后确认"已超越"(ms)
private const val TRACK_BEHIND_M = 3f            // 侧后方目标超过该距离(m)视为已超越
private const val TRACK_FRONT_CLEAR_M = 60f      // 侧前方目标远于该距离(m)视为可切入

enum class TrackSide { FRONT, LEFT, RIGHT }

/**
 * 单通道跟踪器：只负责一个方向（侧前方 或 侧后方）。
 * distance 统一为**正数**：
 *   侧前方通道：正数 = 前方距离(m)
 *   侧后方通道：正数 = 后方距离(m)
 */
class OvertakeChannel {
    var present = false          // 平滑后是否有车（丢帧保持时间内仍算有车）
    var distance: Float? = null  // 目标距离(m)，正数
    var vrel: Float? = null      // 相对本车速度(km/h)
    var clearConfidence = 0f     // 畅通置信度 0~1
    var isReliablyClear = false  // 该通道是否可靠畅通
    var framesTracked = 0        // 连续跟踪到的帧数

    private val history = ArrayList<Boolean>(TRACK_HISTORY_SIZE)
    private var lastSeenTime = 0L
    private var everSeen = false

    fun update(now: Long, seen: Boolean, dist: Float?, vr: Float?, blindspot: Boolean) {
        // 1) 状态历史（滑动窗口）
        history.add(seen)
        if (history.size > TRACK_HISTORY_SIZE) history.removeAt(0)

        // 2) 数值更新：探测到就刷新；丢失超过保持时间则清空
        if (seen) {
            lastSeenTime = now
            everSeen = true
            framesTracked++
            if (dist != null) distance = dist
            if (vr != null) vrel = vr
        } else if (now - lastSeenTime > TRACK_KEEP_MS) {
            distance = null
            vrel = null
            framesTracked = 0
        }

        // 3) 平滑后的"是否有车"：本帧有车，或刚丢帧未超过保持时间
        present = seen || (everSeen && now - lastSeenTime <= TRACK_KEEP_MS)

        // 4) 畅通置信度 = 窗口内无车比例 × 0.5 + 连续无车帧数占比 × 0.5；盲区有车直接归零
        val missingRatio = if (history.isEmpty()) 0f
        else history.count { !it }.toFloat() / history.size
        val consecutiveRatio = (trailingMissing().toFloat() / TRACK_MIN_MISSING).coerceAtMost(1f)
        clearConfidence = if (blindspot) 0f else (missingRatio * 0.5f + consecutiveRatio * 0.5f)

        // 5) 可靠畅通：连续无车帧数 + 置信度 + 盲区 三重确认
        isReliablyClear = trailingMissing() >= TRACK_MIN_MISSING &&
                clearConfidence >= TRACK_CLEAR_CONF &&
                !blindspot
    }

    /** 历史末尾连续"无车"帧数 */
    private fun trailingMissing(): Int {
        var n = 0
        for (i in history.size - 1 downTo 0) {
            if (!history[i]) n++ else break
        }
        return n
    }

    /**
     * 供诊断显示用的"有效距离"。
     * distance 在丢帧保持期内会保留旧值，而通道可能已经判定"确认无车"，
     * 两者同时出现会让面板显示"前车 15m 却判定可切入"，非常误导。
     * 所以一旦本通道确认畅通，对外就不再暴露旧距离。
     */
    val liveDistance: Float? get() = if (isReliablyClear) null else distance

    fun reset() {
        history.clear()
        present = false
        distance = null
        vrel = null
        clearConfidence = 0f
        isReliablyClear = false
        framesTracked = 0
        lastSeenTime = 0L
        everSeen = false
    }
}

/**
 * 单侧（左/右/前）跟踪器：由"侧前方通道 + 侧后方通道"合成。
 * 对外保留与旧版一致的字段，内部改为双通道，避免上文描述的 cut-in 误判。
 */
class OvertakeSideTracker(val side: TrackSide) {

    val frontCh = OvertakeChannel()   // 侧前方（毫米波前角 + 激光前角）
    val rearCh = OvertakeChannel()    // 侧后方（激光后角；FRONT 侧不使用）

    // ---------- 对外状态 ----------
    var hasVehicle = false            // 平滑后该侧是否有车（前后任一）
    var distance: Float? = null       // 最近目标的有符号距离(m)：正=前方，负=后方（仅显示/日志用）
    var frontDist: Float? = null      // 侧前方最近目标距离(m)
    var rearDist: Float? = null       // 侧后方最近目标距离(m，正数)
    var speed: Float? = null          // 侧前方目标车速(km/h)
    var vrel: Float? = null           // 侧前方目标相对速度(km/h)
    var clearConfidence = 0f          // 畅通置信度 0~1（取前后通道中较差的一个）
    var isReliablyClear = false       // 前后两个通道都可靠畅通
    var rearOvertaken = false         // 侧后方目标已被本车超越(或后方确已无车)
    var hasOvertaken = false          // 侧后方已超越 且 侧前方畅通 → 可以安全切入
    var overtakeConfidence = 0f       // 超越置信度 0~1
    var framesTracked = 0             // 连续跟踪到的帧数

    private var rearDisappearStart = 0L

    /**
     * 通道当前是否真的"看到"目标。
     * 注意与 distance 的区别：distance 在丢帧保持期内会保留上一次的旧值，
     * 而 present=false 表示这一帧没探测到。诊断显示必须看 present，
     * 否则会出现"显示前车 15m、却判定可切入"这种自相矛盾的面板。
     */
    val frontPresent: Boolean get() = frontCh.present
    val rearPresent: Boolean get() = rearCh.present

    fun update(
        now: Long,
        frontSeen: Boolean, frontDistance: Float?, frontVrel: Float?,
        rearSeen: Boolean, rearDistance: Float?, rearVrel: Float?,
        blindspot: Boolean
    ) {
        frontCh.update(now, frontSeen, frontDistance, frontVrel, blindspot)
        rearCh.update(now, rearSeen, rearDistance, rearVrel, blindspot)

        frontDist = frontCh.distance
        rearDist = rearCh.distance
        vrel = frontCh.vrel
        speed = frontVrel?.let { it + (vrelEgo ?: 0) }   // 相对速度 → 绝对车速
        framesTracked = maxOf(frontCh.framesTracked, rearCh.framesTracked)

        hasVehicle = frontCh.present || rearCh.present

        // 有符号距离只用于显示：前方取正、后方取负，取绝对值最小者
        val f = frontDist
        val r = rearDist?.let { -abs(it) }
        distance = when {
            f != null && r != null -> if (abs(f) <= abs(r)) f else r
            f != null -> f
            r != null -> r
            else -> null
        }

        // 畅通置信度取较差的一个通道（保守）
        clearConfidence = minOf(frontCh.clearConfidence, rearCh.clearConfidence)
        isReliablyClear = frontCh.isReliablyClear && rearCh.isReliablyClear

        updateOvertakeState(now)
    }

    /** 本车车速，由跟踪中心在 update 前写入（用于把相对速度换算成绝对车速） */
    private var vrelEgo: Int? = null

    fun setEgoSpeed(v: Int?) {
        vrelEgo = v
    }

    private fun updateOvertakeState(now: Long) {
        // ---- 侧后方：被超的那辆车甩掉了没 ----
        if (!rearCh.present) {
            if (rearDisappearStart == 0L) rearDisappearStart = now
        } else {
            rearDisappearStart = 0L
        }
        val rd = rearDist
        rearOvertaken = when {
            rearCh.isReliablyClear -> true                       // 后方确已无车
            rd != null && rd >= TRACK_BEHIND_M -> true           // 已在身后 3m 之外
            !rearCh.present && rearDisappearStart > 0L &&
                now - rearDisappearStart >= TRACK_DISAPPEAR_MS -> true  // 消失足够久
            else -> false
        }

        // ---- 侧前方：切进去会不会切到别人前面 ----
        val fd = frontDist
        val frontClear = frontCh.isReliablyClear || (fd != null && fd >= TRACK_FRONT_CLEAR_M)

        hasOvertaken = rearOvertaken && frontClear

        // 置信度：后方证据 0.7 + 前方证据 0.3
        val rearConf = when {
            rearCh.isReliablyClear -> 1f
            rd != null && rd >= TRACK_BEHIND_M * 4f -> 0.95f
            rd != null && rd >= TRACK_BEHIND_M -> 0.8f
            !rearCh.present && rearDisappearStart > 0L ->
                ((now - rearDisappearStart).toFloat() / TRACK_DISAPPEAR_MS).coerceAtMost(1f) * 0.7f
            else -> 0f
        }
        val frontConf = when {
            frontCh.isReliablyClear -> 1f
            fd == null -> 0.6f
            fd >= TRACK_FRONT_CLEAR_M -> 0.8f
            else -> 0f
        }
        overtakeConfidence = if (hasOvertaken) rearConf * 0.7f + frontConf * 0.3f else 0f
    }

    fun reset() {
        frontCh.reset()
        rearCh.reset()
        hasVehicle = false
        distance = null
        frontDist = null
        rearDist = null
        speed = null
        vrel = null
        clearConfidence = 0f
        isReliablyClear = false
        rearOvertaken = false
        hasOvertaken = false
        overtakeConfidence = 0f
        framesTracked = 0
        rearDisappearStart = 0L
        vrelEgo = null
    }
}

/** 三路跟踪器的统一入口 */
object OvertakeTrackingCenter {

    val front = OvertakeSideTracker(TrackSide.FRONT)
    val left = OvertakeSideTracker(TrackSide.LEFT)
    val right = OvertakeSideTracker(TrackSide.RIGHT)

    /** 从 OP 状态更新三路跟踪器（每控制周期调用一次即可） */
    fun update(s: OpState, now: Long) {
        // 前方：毫米波雷达（只有前方通道）
        val frontDist = if (s.lead1) s.drel?.takeIf { it > 0 }?.toFloat() else null
        front.setEgoSpeed(s.vEgo)
        front.update(
            now = now,
            frontSeen = frontDist != null, frontDistance = frontDist, frontVrel = s.vrel?.toFloat(),
            rearSeen = false, rearDistance = null, rearVrel = null,
            blindspot = false
        )
        // 前方通道的 speed 直接给绝对车速
        if (s.vlead != null) front.speed = s.vlead?.toFloat()

        updateSide(left, s, true, now)
        updateSide(right, s, false, now)
    }

    private fun updateSide(t: OvertakeSideTracker, s: OpState, isLeft: Boolean, now: Long) {
        // ---- 侧前方：毫米波前角(m) + 激光前角(mm，取更近者) ----
        val radarDist = (if (isLeft) s.l_drel else s.r_drel)?.takeIf { it > 0 }?.toFloat()
            ?.takeIf { (if (isLeft) s.l_lead else s.r_lead) }
        val lidarFront = (if (isLeft) s.lf_drel else s.rf_drel)?.takeIf { it > 0 }?.let { it / 1000f }
        val frontSeen = radarDist != null || lidarFront != null
        val frontDistance = listOfNotNull(radarDist, lidarFront).minOrNull()

        // ---- 侧后方：激光后角(mm，负=在后方) → 转成正数距离 ----
        val lidarRearRaw = (if (isLeft) s.lb_drel else s.rb_drel)?.takeIf { it < 0 }
        val rearDistance = lidarRearRaw?.let { abs(it) / 1000f }
        val rearSeen = rearDistance != null

        val frontVrel = (if (isLeft) (s.l_vrel ?: s.lf_vrel) else (s.r_vrel ?: s.rf_vrel))?.toFloat()
        val rearVrel = (if (isLeft) s.lb_vrel else s.rb_vrel)?.toFloat()

        val blind = if (isLeft) {
            s.l_front_blind || s.left_blindspot || s.lidar_lblind || s.lidar_lfblind || s.lidar_lbblind || s.blind_l
        } else {
            s.r_front_blind || s.right_blindspot || s.lidar_rblind || s.lidar_rfblind || s.lidar_rbblind || s.blind_r
        }

        t.setEgoSpeed(s.vEgo)
        t.update(
            now = now,
            frontSeen = frontSeen, frontDistance = frontDistance, frontVrel = frontVrel,
            rearSeen = rearSeen, rearDistance = rearDistance, rearVrel = rearVrel,
            blindspot = blind
        )
    }

    fun tracker(side: TrackSide): OvertakeSideTracker = when (side) {
        TrackSide.FRONT -> front
        TrackSide.LEFT -> left
        TrackSide.RIGHT -> right
    }

    /** LaneChangeAction → TrackSide（KEEP 返回 null） */
    fun sideOf(action: LaneChangeAction): TrackSide? = when (action) {
        LaneChangeAction.LEFT -> TrackSide.LEFT
        LaneChangeAction.RIGHT -> TrackSide.RIGHT
        else -> null
    }

    fun reset() {
        front.reset()
        left.reset()
        right.reset()
    }
}
