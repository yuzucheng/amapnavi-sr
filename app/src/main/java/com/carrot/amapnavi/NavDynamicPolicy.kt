package com.carrot.amapnavi

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 动态导航变道与通行效率策略（纯函数模块，便于实车复用与多场景仿真测试）。
 *
 * 设计理念：
 *  1. 靠边距离不再写死为固定 2000m / 500m，而是按「当前车速 × 需跨越车道数 × 单次变道安全耗时 + 实线/分流预留」
 *     动态计算；相邻目标车道有车/拥挤时自动提前，畅通且仅差 1 道时延迟并入慢车道，显著提升通行效率。
 *  2. 路口/匝道禁超不再写死 500m 盲目一刀切，而是按车速、道路类型与「超车方向 vs 即将转向方向」动态判断：
 *     - 背离即将出口/转向方向（如右出高速却想向左超车）：提前禁超，避免超完又要硬挤回出口；
 *     - 顺着即将出口/转向方向（如右出高速且右侧畅通）：在分流安全窗外允许顺路提效，贴近分流区再收紧。
 */
object NavDynamicPolicy {

    /**
     * 估算从当前车道到目标侧边缘/推荐车道还需要跨越多少条车道。
     * 返回 0 表示已在目标车道；返回 -1 表示视觉/导航车道信息不足（调用方按保守值兜底）。
     */
    fun estimateLanesToCross(
        edgeDir: LaneChangeAction,
        leftLaneCnt: Int,
        rightLaneCnt: Int,
        navLaneStrs: Array<String> = emptyArray(),
        navLaneValidCount: Int = 0,
        egoIdxFromLeft: Int = -1,
    ): Int {
        if (edgeDir != LaneChangeAction.LEFT && edgeDir != LaneChangeAction.RIGHT) return 0

        // 1) 优先利用高德推荐车道（*）精确计算还差几道
        if (navLaneValidCount > 0 && egoIdxFromLeft in 0 until navLaneValidCount) {
            val suggestedIndices = ArrayList<Int>(navLaneValidCount)
            for (i in 0 until navLaneValidCount) {
                val tag = navLaneStrs.getOrNull(i) ?: ""
                if (tag.contains("*")) suggestedIndices.add(i)
            }
            if (suggestedIndices.isNotEmpty()) {
                if (egoIdxFromLeft in suggestedIndices) return 0
                val dists = suggestedIndices.map { kotlin.math.abs(it - egoIdxFromLeft) }
                return dists.minOrNull() ?: 0
            }
        }

        // 2) 回退到视觉侧向车道数：高速右侧通常包含 1 条应急车道，因此 rightLaneCnt <= 1 时视为已在最右行车道
        return when (edgeDir) {
            LaneChangeAction.LEFT -> if (leftLaneCnt >= 0) leftLaneCnt else -1
            LaneChangeAction.RIGHT -> if (rightLaneCnt >= 0) rightLaneCnt else -1
            else -> 0
        }
    }

    /**
     * 动态计算「提前靠边（进入目标侧车道）」的触发距离（米）。
     *
     * @param isHighway       是否高速/快速路
     * @param vEgoKph         当前车速 (km/h)
     * @param lanesToCross    还需跨越的车道数（0=已在目标车道，-1=未知）
     * @param sideTrafficBusy 目标侧邻道是否繁忙/有车/盲区受阻
     * @param userMaxDistM    用户设定的上限（atc_dist_h / atc_dist_l），作为硬上限
     * @param forkDistM       进匝道/转弯执行距离下限（fork_dist_h / fork_dist_l）
     * @param nTurnDistMaxM   当前引导段总长（沿用 80% 路段上限保护）
     * @param isRightHighway  高速右侧靠边时，视觉 rightLaneCnt 常含 1 条应急车道，调用方已折算或按需扣减
     */
    fun computeDynamicMergeDistM(
        isHighway: Boolean,
        vEgoKph: Float,
        lanesToCross: Int,
        sideTrafficBusy: Boolean,
        userMaxDistM: Int,
        forkDistM: Int,
        nTurnDistMaxM: Int = 0,
    ): Int {
        var ceiling = userMaxDistM.coerceAtLeast(forkDistM)
        if (nTurnDistMaxM > 0) {
            val segCap = (nTurnDistMaxM * 0.8f).roundToInt().coerceAtLeast(forkDistM)
            ceiling = min(ceiling, segCap)
        }
        if (ceiling <= forkDistM) return forkDistM

        val vMps = (vEgoKph / 3.6f).coerceAtLeast(if (isHighway) 12.0f else 5.5f)
        // 分流导流线 / 路口实线区安全预留：必须在进入实线区前完成变道
        val solidReserveM = if (isHighway) {
            max(forkDistM.toFloat() + 100f, vMps * 6.0f).coerceIn(180f, 320f)
        } else {
            max(forkDistM.toFloat() + 55f, vMps * 5.0f).coerceIn(85f, 160f)
        }

        // 已在目标车道（lanesToCross == 0）：仅在临近分流/实线区保留确认窗口，不必提前 2km 锁定边缘模式
        if (lanesToCross == 0) {
            val holdDist = (solidReserveM + vMps * 3.0f).roundToInt()
            return holdDist.coerceIn(forkDistM, ceiling)
        }

        // 未知车道数时取保守估计：高速按 2 道，城郊/公路按 1.5 道
        val effLanes = when {
            lanesToCross > 0 -> lanesToCross.coerceAtMost(4).toFloat()
            isHighway -> 2.0f
            else -> 1.5f
        }

        // 单次变道所需时间预算（含寻隙 + 变道执行 + 稳定间隔）；邻道繁忙时提高 45% 提前寻隙
        val secPerLane = if (isHighway) {
            if (sideTrafficBusy) 13.0f else 9.0f
        } else {
            if (sideTrafficBusy) 10.5f else 7.0f
        }

        val rawDist = ceil((solidReserveM + effLanes * secPerLane * vMps).toDouble()).toInt()
        val floorDist = max(forkDistM, if (isHighway) 260 else 110)
        return rawDist.coerceIn(floorDist, ceiling)
    }

    /**
     * 方向感知 + 车速感知的路口/匝道禁超判断。
     *
     * @param nTurnDistM    距下个引导点距离 (m)，<=0 表示无导航引导
     * @param xTurnInfo     CP 引导类型（1左转 2右转 3左岔/匝道 4右岔/匝道 5环岛 6收费站 7/8掉头/到达）
     * @param isHighway     是否高速/快速路
     * @param vEgoKph       当前车速 (km/h)
     * @param candidateSide 候选超车方向（null 表示全局预检，只拦截极近路口；具体方向时做方向感知）
     * @param dynamicMergeDistM 当前动态靠边距离 (m)，用于防止背离出口方向超车
     * @param forkDistM     进匝道/转弯距离 (m)
     * @return 若应禁超则返回原因文本，否则返回 null（允许）
     */
    fun computeJunctionOvertakeBlock(
        nTurnDistM: Int,
        xTurnInfo: Int,
        isHighway: Boolean,
        vEgoKph: Float,
        candidateSide: LaneChangeAction? = null,
        dynamicMergeDistM: Int = if (isHighway) 600 else 250,
        forkDistM: Int = if (isHighway) 80 else 30,
    ): String? {
        if (nTurnDistM <= 0) return null

        val vMps = (vEgoKph / 3.6f).coerceAtLeast(if (isHighway) 12.0f else 5.5f)
        // 无转向/直行类引导：只有收费站/环岛/到达近距离才禁超
        if (xTurnInfo <= 0) return null
        if (xTurnInfo == 5 || xTurnInfo == 6 || xTurnInfo == 7 || xTurnInfo == 8) {
            val specialBlock = (vMps * 10f).roundToInt().coerceIn(if (isHighway) 260 else 120, 450)
            return if (nTurnDistM <= specialBlock) {
                "距特殊路口/收费站${nTurnDistM}m(<=${specialBlock}m)不超车"
            } else null
        }

        val turnNeedLeft = (xTurnInfo == 1 || xTurnInfo == 3)
        val turnNeedRight = (xTurnInfo == 2 || xTurnInfo == 4)

        // 贴近路口/分流区硬禁超窗（任何方向都不再发起新超车）
        val hardNearBlock = max(forkDistM + if (isHighway) 140 else 90, (vMps * 7.5f).roundToInt())
            .coerceIn(if (isHighway) 220 else 120, if (isHighway) 420 else 260)

        if (nTurnDistM <= hardNearBlock) {
            return "临近路口/匝道${nTurnDistM}m(<=${hardNearBlock}m)不超车"
        }

        if (candidateSide == null) {
            // 阶段 1.7 全局预检：仅拦截极近硬窗，将方向感知放行留到阶段 7 逐侧判定（提升通行效率）
            return null
        }

        val movingAwayFromTurn = (turnNeedRight && candidateSide == LaneChangeAction.LEFT) ||
            (turnNeedLeft && candidateSide == LaneChangeAction.RIGHT)
        val movingTowardTurn = (turnNeedRight && candidateSide == LaneChangeAction.RIGHT) ||
            (turnNeedLeft && candidateSide == LaneChangeAction.LEFT)

        if (movingAwayFromTurn) {
            // 背离出口方向超车：需在「动态靠边距离 + 超车回切预留(约 8 秒)」外才允许，
            // 避免刚向左超车又立刻被迫跨道右切下匝道（同时杜绝与 C3 右切 ATC 冲突）。
            val awayBlock = max(dynamicMergeDistM + (vMps * 8.0f).roundToInt(), hardNearBlock)
                .coerceAtMost(if (isHighway) 1600 else 500)
            if (nTurnDistM <= awayBlock) {
                val exitSide = if (turnNeedRight) "右" else "左"
                return "距${exitSide}侧出口/路口${nTurnDistM}m(<=${awayBlock}m)，禁止背离方向超车"
            }
        } else if (movingTowardTurn) {
            // 顺着出口/转向方向：只要在 hardNearBlock 外即放行，顺路切道兼顾安全与效率
            return null
        }

        return null
    }
}
