package com.carrot.amapnavi

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** SR 显示专用。跨线、路幅变化和定位纠偏分别输出，禁止把纠偏当作车辆运动。 */
object SrLaneStabilizer {

    data class NeighborCar(
        val xRight: Float,
        val zM: Float,
        val vKph: Float,
        val isLidar: Boolean = false,
    )

    data class Input(
        val nowMs: Long,
        val navCnt: Int,
        val navEgoIdxHint: Int? = null,
        val isHighway: Boolean,
        val vEgoKph: Float,
        val yL1: Float?,               // laneLines[1] @ z=6m (右正，通常 ≈ -1.75m)
        val yR1: Float?,               // laneLines[2] @ z=6m (右正，通常 ≈ +1.75m)
        val p0: Float,                 // 左外车道线置信度
        val p3: Float,                 // 右外车道线置信度
        val yEdgeL: Float?,            // 左路沿 @ z=6~10m (右正，负值)
        val yEdgeR: Float?,            // 右路沿 @ z=6~10m (右正，正值)
        val edgeStdL: Float,
        val edgeStdR: Float,
        val laneChangeState: String,   // "off" | "preLaneChange" | "laneChangeStarting" | "laneChangeFinishing"
        val laneChangeDir: String,     // "none" | "left" | "right"
        val neighbors: List<NeighborCar>,
        val generation: Long = -1L,
        val manual: Boolean = false,
        val yL0: Float? = null,
        val yR3: Float? = null,
        val leftSolid: Boolean = false,
        val rightSolid: Boolean = false,
        val roadName: String = "",
        val hasEmergencyLane: Boolean = false,
        val offlineCnt: Int = 0,
        val offlineFromLearned: Boolean = false,
        val leftBlinker: Boolean = false,
        val rightBlinker: Boolean = false,
        val navIsJunction: Boolean = false,
        val profileCount: Int = 0,
        val weakMap: Boolean = false,
        val modelSeq: Int? = null,
        val nearExit: Boolean = false,
        val mapKey: Int = 0,
        val approachCount: Int = 0,
    )

    data class Output(
        val laneCount: Int,
        val egoLaneIdx: Int,
        val laneWidthM: Float,
        val leftLanes: Int,
        val rightLanes: Int,
        val event: String = "steady",
        val physicalCount: Int = 0,
        val source: String = "",
    )

    private var initialized = false
    private var initAtMs = 0L

    // 视觉侧车道宽度 & 左右视觉兜底计数
    private var smoothLaneW = 3.55f
    private var leftLanes = 1
    private var rightLanes = 1
    private var candLeft = -1
    private var candLeftSince = 0L
    private var candRight = -1
    private var candRightSince = 0L

    // L1 高德实时车道数锁（区分路口图 vs 纯主路图，杜绝 90s 死锁）
    private var generation = Long.MIN_VALUE
    private var lockedNavCnt = 0
    private var lockedNavRoad = ""
    private var lockedNavWasJunction = false
    private var lastNavAt = 0L
    private var candNavCnt = 0
    private var candNavSince = 0L

    // L2 离线确定性车道库锁
    private var lockedOfflineCnt = 0
    private var lockedOfflineLearned = false
    private var lastOfflineAt = 0L
    private var candOfflineCnt = 0
    private var candOfflineSince = 0L

    // 总车道数变更追踪（用于稳定侧锚定）
    private var prevTotalLanes = 0
    private var emaGapL: Float? = null
    private var emaGapR: Float? = null

    // 自车车道号与跨线状态
    private var egoIdx = 1
    private var prevDCenter: Float? = null
    private var peakDc = 0f
    private var peakDcAtMs = 0L
    private var lastCrossAtMs = 0L
    private var activeLcDir = "none"
    private var crossedInLc = false
    private var lastCenterTime = 0L
    private var lastSeq: Int? = null
    private var prevManual = false
    private var overrideCount = 0
    private var overrideAt = 0L
    private var previousMap = 0
    private val physical = LaneEvidence()
    private var neighborSince = 0L
    private var neighborMask = 0
    private var symShiftDelta = 0
    private var symShiftSince = 0L

    // 统一离散置信度纠偏门
    private var beliefTarget = -1
    private var beliefTargetSince = 0L
    private var lastBeliefSnapAtMs = 0L

    // 诊断溯源摘要
    @Volatile
    private var lastDebug = ""

    fun debugSummary(): String = lastDebug

    @Synchronized
    fun reset() {
        initialized = false
        initAtMs = 0L
        smoothLaneW = 3.55f
        leftLanes = 1
        rightLanes = 1
        candLeft = -1
        candLeftSince = 0L
        candRight = -1
        candRightSince = 0L
        generation = Long.MIN_VALUE
        lockedNavCnt = 0
        lockedNavRoad = ""
        lockedNavWasJunction = false
        lastNavAt = 0L
        candNavCnt = 0
        candNavSince = 0L
        lockedOfflineCnt = 0
        lockedOfflineLearned = false
        lastOfflineAt = 0L
        candOfflineCnt = 0
        candOfflineSince = 0L
        prevTotalLanes = 0
        emaGapL = null
        emaGapR = null
        egoIdx = 1
        prevDCenter = null
        peakDc = 0f
        peakDcAtMs = 0L
        lastCrossAtMs = 0L
        activeLcDir = "none"
        crossedInLc = false
        lastCenterTime = 0L
        lastSeq = null
        prevManual = false
        overrideCount = 0
        overrideAt = 0L
        previousMap = 0
        neighborSince = 0L
        neighborMask = 0
        physical.clear()
        symShiftDelta = 0
        symShiftSince = 0L
        beliefTarget = -1
        beliefTargetSince = 0L
        lastBeliefSnapAtMs = 0L
        lastDebug = ""
    }

    @Synchronized
    fun update(inp: Input): Output {
        val now = inp.nowMs
        val oldIdx = egoIdx
        val oldTotal = prevTotalLanes
        val fresh = inp.modelSeq == null || inp.modelSeq != lastSeq
        lastSeq = inp.modelSeq
        if (generation != inp.generation || inp.manual != prevManual) {
            overrideCount = 0
            prevManual = inp.manual
            physical.clear()
            generation = inp.generation
            lockedNavCnt = 0
            lockedNavRoad = ""
            lockedNavWasJunction = false
            candNavCnt = 0
            lastNavAt = 0L
        }
        if (!initialized) {
            initialized = true
            initAtMs = now
        }
        val inBootstrap = (now - initAtMs) < 1500L

        // ── 1. 本车道宽度平滑 ─────────────────────────────────
        if (fresh && inp.yL1 != null && inp.yR1 != null) {
            val rawW = (inp.yR1 - inp.yL1).coerceIn(2.95f, 4.15f)
            smoothLaneW = smoothLaneW * 0.90f + rawW * 0.10f
        }
        val laneW = smoothLaneW
        val dCenter = if (inp.yL1 != null && inp.yR1 != null) (inp.yL1 + inp.yR1) * 0.5f else null
        val egoC = dCenter ?: 0f

        // ── 2. 真实同向邻车提取（严格剔除四角盲区激光雷达与高速静态护栏反射） ──
        var carMinLeft = 0
        var carMinRight = 0
        var leftOccluded = false
        var rightOccluded = false
        for (c in inp.neighbors) {
            if (c.isLidar) continue
            if (c.zM < -9f || c.zM > 46f) continue
            if (inp.vEgoKph > 15f && c.vKph < -8f) continue
            if (inp.vEgoKph > 45f && c.vKph < 20f) continue
            val x = c.xRight
            if (x <= -1.95f && x >= -5.3f) {
                if (carMinLeft < 1) carMinLeft = 1
                leftOccluded = true
            } else if (x < -5.3f && x >= -9.0f) {
                if (carMinLeft < 2) carMinLeft = 2
                leftOccluded = true
            } else if (x >= 1.95f && x <= 5.3f) {
                if (carMinRight < 1) carMinRight = 1
                rightOccluded = true
            } else if (x > 5.3f && x <= 9.0f) {
                if (carMinRight < 2) carMinRight = 2
                rightOccluded = true
            }
        }

        // ── 3. 左右路沿几何 + 应急车道贴线/护栏自适应识别 ──────────
        // 单帧邻车仅遮挡边缘，持续存在才可参与评分。
        val mask = carMinLeft * 4 + carMinRight
        if (mask != neighborMask) {
            neighborMask = mask
            neighborSince = now
        }
        if (now - neighborSince < 550L) {
            carMinLeft = 0
            carMinRight = 0
        }
        val edgeValidL = inp.yEdgeL != null && inp.edgeStdL < 2.2f
        val edgeValidR = inp.yEdgeR != null && inp.edgeStdR < 2.2f
        val leftBorder = inp.yL1 ?: (egoC - 0.5f * laneW)
        val rightBorder = inp.yR1 ?: (egoC + 0.5f * laneW)
        val gapL = if (edgeValidL) (leftBorder - inp.yEdgeL!!).coerceAtLeast(0f) else null
        val rawGapR = if (edgeValidR) (inp.yEdgeR!! - rightBorder).coerceAtLeast(0f) else null

        val outerWidthL = if (inp.yL0 != null && inp.yL1 != null) (inp.yL1 - inp.yL0) else null
        val outerWidthR = if (inp.yR3 != null && inp.yR1 != null) (inp.yR3 - inp.yR1) else null
        val yL0InsideRoad = inp.yL0 == null || !edgeValidL || inp.yL0 >= inp.yEdgeL!! - 0.35f
        val hasOuterLineL = yL0InsideRoad && inp.p0 >= 0.52f && (outerWidthL == null || outerWidthL in 2.20f..4.60f)

        // 右外车道线校验：不提前盲扣 2.95m，先确认 yR3 是否确实在右路沿内侧构成一条真实行车道！
        val yR3InsideRoad = inp.yR3 == null || !edgeValidR || inp.yR3 <= inp.yEdgeR!! + 0.35f
        val hasOuterLineR = yR3InsideRoad && inp.p3 >= 0.52f && (outerWidthR == null || outerWidthR in 2.20f..4.60f)

        // 应急车道自适应扣除：
        // - 若看到右外行车道线 yR3，检查 yEdgeR 超出 yR3 的余量：
        //   >= 2.1m 说明 yEdgeR 贴的是外侧护栏（含应急车道）→ 扣 2.95m；
        //   <  1.8m 说明 yEdgeR 直接贴在应急车道白实线上（不含应急车道）→ 不扣！
        // - 若未看到 yR3，则有应急车道时将右侧单条应急宽度扣除（避免把应急车道误算成行车道）。
        val emgDeductR: Float = if (!inp.hasEmergencyLane || rawGapR == null || (inp.nearExit && (hasOuterLineR || carMinRight > 0))) {
            0f
        } else if (hasOuterLineR) {
            if (inp.yR3 != null && inp.yEdgeR != null) {
                val marginBeyondR3 = inp.yEdgeR - inp.yR3
                when {
                    marginBeyondR3 >= 2.10f -> 2.95f
                    marginBeyondR3 <= 1.65f -> 0f
                    else -> ((marginBeyondR3 - 1.65f) / 0.45f) * 2.95f
                }
            } else {
                // 无 yR3 具体坐标但 p3 强：若总余量足够容纳 1 条行车道 + 应急车道则扣，否则认为贴白实线不扣
                if (rawGapR >= 5.6f) 2.95f else 0f
            }
        } else {
            2.95f
        }
        val effGapR = rawGapR?.let { (it - emgDeductR).coerceAtLeast(0f) }

        val hardLeftEdge = edgeValidL && inp.edgeStdL < 1.35f && !leftOccluded && carMinLeft == 0 &&
            gapL != null && gapL < 2.20f && !hasOuterLineL
        val hardRightEdge = edgeValidR && inp.edgeStdR < 1.35f && !rightOccluded && carMinRight == 0 &&
            effGapR != null && effGapR < 2.20f && !hasOuterLineR

        val leftSolidEdgeProof = inp.leftSolid && inp.p0 < 0.25f && !leftOccluded && carMinLeft == 0 &&
            (gapL == null || gapL < 4.35f)
        val rightSolidEdgeProof = inp.rightSolid && inp.p3 < 0.25f && !rightOccluded && carMinRight == 0 &&
            (effGapR == null || effGapR < 2.40f)

        val shoulderCapL = if (inp.leftSolid) 4.35f else 3.75f
        val rawEdgeL = if (gapL != null) {
            when {
                hardLeftEdge || leftSolidEdgeProof -> 0
                inp.p0 < 0.28f && carMinLeft == 0 && gapL < shoulderCapL -> 0
                else -> floor(((gapL - 0.50f + 0.28f * laneW).coerceAtLeast(0f)) / laneW).toInt().coerceIn(0, 5)
            }
        } else null

        val shoulderCapR = if (inp.hasEmergencyLane) 2.25f else if (inp.isHighway || inp.rightSolid) 4.25f else 3.65f
        val rawEdgeR = if (effGapR != null) {
            when {
                hardRightEdge || rightSolidEdgeProof -> 0
                inp.p3 < 0.28f && carMinRight == 0 && effGapR < shoulderCapR -> 0
                else -> floor(((effGapR - 0.50f + 0.28f * laneW).coerceAtLeast(0f)) / laneW).toInt().coerceIn(0, 5)
            }
        } else null

        // ── 4. 视觉左右车道数非对称稳定锁（仅作为 L3 兜底与跨线同步） ──
        val obsLeft = maxOf(
            carMinLeft,
            if (hasOuterLineL && !hardLeftEdge) 1 else 0,
            if (hardLeftEdge || leftSolidEdgeProof) 0 else (rawEdgeL ?: leftLanes)
        ).coerceIn(0, 3)
        val obsRight = maxOf(
            carMinRight,
            if (hasOuterLineR && !hardRightEdge) 1 else 0,
            if (hardRightEdge || rightSolidEdgeProof) 0 else (rawEdgeR ?: rightLanes)
        ).coerceIn(0, 3)

        val leftDecAllowed = !leftOccluded &&
            (hardLeftEdge || leftSolidEdgeProof || (inp.p0 < 0.25f && edgeValidL && inp.edgeStdL < 1.35f))
        val rightDecAllowed = !rightOccluded &&
            (hardRightEdge || rightSolidEdgeProof || (inp.p3 < 0.25f && edgeValidR && inp.edgeStdR < 1.35f))

        leftLanes = updateSideLock(
            now = now,
            current = leftLanes,
            observed = obsLeft,
            isCand = { candLeft },
            setCand = { c, ts -> candLeft = c; candLeftSince = ts },
            candSince = { candLeftSince },
            carProvedIncrease = obsLeft <= carMinLeft && obsLeft > leftLanes,
            decreaseAllowed = leftDecAllowed,
            inBootstrap = inBootstrap,
            fastEdgeDecrease = leftSolidEdgeProof && obsLeft == 0,
        )
        rightLanes = updateSideLock(
            now = now,
            current = rightLanes,
            observed = obsRight,
            isCand = { candRight },
            setCand = { c, ts -> candRight = c; candRightSince = ts },
            candSince = { candRightSince },
            carProvedIncrease = obsRight <= carMinRight && obsRight > rightLanes,
            decreaseAllowed = rightDecAllowed,
            inBootstrap = inBootstrap,
            fastEdgeDecrease = rightSolidEdgeProof && obsRight == 0,
        )
        if (inp.isHighway && inp.vEgoKph > 65f && leftLanes == 0 && rightLanes == 0 &&
            !(leftDecAllowed && rightDecAllowed)
        ) {
            rightLanes = 1
        }

        // ── 5. 模块一：总车道数 N 严格四层权威仲裁 (L0 > L1 > L2 > L3) ──
        val cleanRoad = inp.roadName.trim().takeIf { it.isNotEmpty() && it != "当前道路" && it != "无名道路" } ?: ""
        val physicalCount = physical.observe(now, fresh, inp.profileCount, inp.vEgoKph,
            inp.laneChangeState == "off" && !leftOccluded && !rightOccluded && !inp.manual &&
                !inp.leftBlinker && !inp.rightBlinker && now - lastCrossAtMs >= 1500L)
        if (inp.mapKey != 0 && previousMap != inp.mapKey) {
            previousMap = inp.mapKey
            candOfflineCnt = 0
        }
        if (inp.navCnt in 1..16) {
            lastNavAt = now
            if (candNavCnt != inp.navCnt) {
                candNavCnt = inp.navCnt
                candNavSince = now
            }
            if (inp.manual || now - candNavSince >= if (lockedNavCnt == 0) 220L else 420L) {
                lockedNavCnt = candNavCnt
                lockedNavWasJunction = inp.navIsJunction
                if (cleanRoad.isNotEmpty()) lockedNavRoad = cleanRoad
            }
        } else {
            candNavCnt = 0
            val diffRoad = cleanRoad.isNotEmpty() && lockedNavRoad.isNotEmpty() && cleanRoad != lockedNavRoad
            val sameRoad = cleanRoad.isNotEmpty() && cleanRoad == lockedNavRoad
            // 路口/匝道图离开后 1.8s 立刻释放，绝不把路口加宽车道带到下一段直行主路
            val keepMs = when {
                lockedNavWasJunction -> 1800L
                diffRoad -> 1000L
                lockedOfflineCnt in 1..8 -> 3000L
                sameRoad -> 18_000L
                else -> 3000L
            }
            if (now - lastNavAt > keepMs) {
                lockedNavCnt = 0
                lockedNavRoad = ""
                lockedNavWasJunction = false
            }
        }

        if (inp.offlineCnt in 1..8) {
            lastOfflineAt = now
            if (candOfflineCnt != inp.offlineCnt) {
                candOfflineCnt = inp.offlineCnt
                candOfflineSince = now
            }
            val needOffMs = when {
                inp.weakMap -> 1600L
                inp.offlineFromLearned -> 200L
                lockedOfflineCnt == 0 -> 350L
                else -> 600L
            }
            if (now - candOfflineSince >= needOffMs) {
                lockedOfflineCnt = candOfflineCnt
                lockedOfflineLearned = inp.offlineFromLearned
            }
        } else {
            candOfflineCnt = 0
            if (now - lastOfflineAt > 2600L) {
                lockedOfflineCnt = 0
                lockedOfflineLearned = false
            }
        }

        val minByCars = if (now - neighborSince >= 1000L)
            1 + maxOf(leftLanes, carMinLeft) + maxOf(rightLanes, carMinRight) else 1
        if (inp.manual || lockedNavCnt > 0 || now - overrideAt !in 0..2800L ||
            physicalCount > 0 && physicalCount != overrideCount) overrideCount = 0
        if (!inp.manual && lockedNavCnt == 0 && physicalCount > 0 &&
            physical.stableFor(now) >= (if (inp.weakMap) 1800L else 4200L)) {
            overrideCount = physicalCount
            overrideAt = now
        }
        val totalSource: String
        val totalLanes: Int = when {
            inp.manual && inp.navCnt in 1..16 -> {
                totalSource = "手动"
                inp.navCnt
            }
            inp.navIsJunction && inp.approachCount == physicalCount && physicalCount > 0 -> {
                totalSource = "路口实测"
                physicalCount
            }
            lockedNavCnt in 1..16 -> {
                totalSource = if (lockedNavWasJunction) "高德路口" else "高德主路"
                lockedNavCnt
            }
            overrideCount > 0 && overrideCount != lockedOfflineCnt -> {
                totalSource = "多点视觉"
                overrideCount
            }
            lockedOfflineCnt in 1..8 -> {
                totalSource = if (lockedOfflineLearned) "自学习" else "离线库"
                lockedOfflineCnt
            }
            else -> {
                totalSource = "视觉"
                maxOf(1 + leftLanes + rightLanes, minByCars).coerceIn(1, 7)
            }
        }

        // ── 6. 总车道数 N 变化时的「稳定侧路沿锚定」 ────────────────
        if (prevTotalLanes > 0 && totalLanes != prevTotalLanes) {
            val dN = totalLanes - prevTotalLanes
            val prevGL = emaGapL
            val prevGR = emaGapR
            val dL = if (gapL != null && prevGL != null) abs(gapL - prevGL) else Float.MAX_VALUE
            val dR = if (effGapR != null && prevGR != null) abs(effGapR - prevGR) else Float.MAX_VALUE
            val anchoredRight = when {
                hardRightEdge && !hardLeftEdge -> true
                hardLeftEdge && !hardRightEdge -> false
                dL < Float.MAX_VALUE && dR < Float.MAX_VALUE && (dR + 0.85f < dL) -> true
                else -> false
            }
            if (inp.laneChangeState == "off" && inp.profileCount == totalLanes &&
                rawEdgeL != null && rawEdgeR != null && rawEdgeL + 1 + rawEdgeR == totalLanes &&
                !leftOccluded && !rightOccluded) {
                egoIdx = rawEdgeL
            } else if (anchoredRight) {
                egoIdx = (egoIdx + dN).coerceIn(0, totalLanes - 1)
            } else {
                egoIdx = egoIdx.coerceIn(0, totalLanes - 1)
            }
            beliefTarget = -1
            beliefTargetSince = 0L
        } else if (prevTotalLanes == 0) {
            // 首帧快速初始化到最合理的初始车道
            egoIdx = when {
                hardLeftEdge || leftSolidEdgeProof -> 0
                hardRightEdge || rightSolidEdgeProof -> totalLanes - 1
                rawEdgeL != null && rawEdgeR != null && (1 + rawEdgeL + rawEdgeR) == totalLanes -> rawEdgeL
                else -> egoIdx.coerceIn(0, totalLanes - 1)
            }
        }
        prevTotalLanes = totalLanes

        // 更新稳定侧基准 EMA（仅无遮挡、清晰且未变道时）
        if (inp.laneChangeState == "off") {
            if (gapL != null && edgeValidL && inp.edgeStdL < 1.35f && !leftOccluded) {
                emaGapL = emaGapL?.let { it * 0.88f + gapL * 0.12f } ?: gapL
            }
            if (effGapR != null && edgeValidR && inp.edgeStdR < 1.35f && !rightOccluded) {
                emaGapR = emaGapR?.let { it * 0.88f + effGapR * 0.12f } ?: effGapR
            }
        }

        // ── 7. 模块二 A：真实跨线事件驱动（唯一直接改 egoIdx ±1 的通路） ──
        var crossedDelta = 0
        val lcIntent = inp.leftBlinker || inp.rightBlinker || inp.laneChangeState != "off"
        if (inp.laneChangeState == "off") {
            activeLcDir = "none"
            crossedInLc = false
        } else if (inp.laneChangeDir in listOf("left", "right") && activeLcDir != inp.laneChangeDir) {
            activeLcDir = inp.laneChangeDir
            crossedInLc = false
        }
        if (now - lastCenterTime > 650L || inp.vEgoKph < 3f || oldTotal != totalLanes) {
            prevDCenter = null
            peakDc = 0f
        }
        val prevDc = prevDCenter
        if (dCenter != null && fresh && inp.vEgoKph >= 3f) {
            lastCenterTime = now
            if (now - peakDcAtMs > 1200L) peakDc = 0f
            val canCross = !crossedInLc && (now - lastCrossAtMs) >= 1200L
            val jumpThresh = if (lcIntent) 1.40f else 1.55f
            val spanThresh = if (lcIntent) 1.45f else 1.65f
            val peakMin = if (lcIntent) 0.65f else 0.80f
            val crossMin = if (lcIntent) 0.45f else 0.55f

            if (canCross && prevDc != null) {
                val jump = dCenter - prevDc
                if (jump < -jumpThresh && prevDc > 0.30f && dCenter < -0.30f) {
                    crossedDelta = -1
                } else if (jump > jumpThresh && prevDc < -0.30f && dCenter > 0.30f) {
                    crossedDelta = +1
                }
            }
            if (canCross && crossedDelta == 0 && (now - peakDcAtMs) <= 1200L) {
                if (peakDc >= peakMin && dCenter <= -crossMin && (peakDc - dCenter) >= spanThresh) {
                    crossedDelta = -1
                } else if (peakDc <= -peakMin && dCenter >= crossMin && (dCenter - peakDc) >= spanThresh) {
                    crossedDelta = +1
                }
            }
            if (crossedDelta != 0) {
                lastCrossAtMs = now
                peakDc = 0f
                peakDcAtMs = 0L
            } else if (abs(dCenter) >= peakMin && (peakDc == 0f || dCenter * peakDc < 0f || abs(dCenter) >= abs(peakDc) - 0.15f)) {
                peakDc = dCenter
                peakDcAtMs = now
            }
            prevDCenter = dCenter
        }

        // 变道状态机兜底（无车道线/模糊线时）
        // 完成与取消都不产生位移。丢失跨线时，后面的路沿证据只能触发定位纠偏。
        if (egoIdx + crossedDelta !in 0 until totalLanes) crossedDelta = 0
        val actualCross = crossedDelta != 0
        if (actualCross && activeLcDir != "none") crossedInLc = true

        val bilateralExact = edgeValidL && edgeValidR && inp.edgeStdL < 1.35f && inp.edgeStdR < 1.35f &&
            !leftOccluded && !rightOccluded && rawEdgeL != null && rawEdgeR != null &&
            (1 + rawEdgeL + rawEdgeR) == totalLanes
        if (inp.vEgoKph >= 3f && inp.laneChangeState == "off" && crossedDelta == 0 && (now - lastCrossAtMs) >= 1200L && bilateralExact && abs(rawEdgeL!! - egoIdx) == 1) {
            val dSym = rawEdgeL - egoIdx
            if (symShiftDelta != dSym) {
                symShiftDelta = dSym
                symShiftSince = now
            } else if (now - symShiftSince >= 650L) {
                crossedDelta = dSym
                lastCrossAtMs = now
                symShiftDelta = 0
                symShiftSince = 0L
            }
        } else {
            symShiftDelta = 0
            symShiftSince = 0L
        }

        if (crossedDelta != 0) {
            egoIdx = (egoIdx + crossedDelta).coerceIn(0, totalLanes - 1)
            if (crossedDelta < 0 && leftLanes > 0) {
                leftLanes -= 1
                rightLanes += 1
            } else if (crossedDelta > 0 && rightLanes > 0) {
                rightLanes -= 1
                leftLanes += 1
            }
            candLeft = -1
            candRight = -1
            beliefTarget = -1
            beliefTargetSince = 0L
            lastBeliefSnapAtMs = now
        }

        // ── 8. 模块二 B：4 项正交物理证据统一离散置信度打分 ──────────
        val scores = FloatArray(totalLanes)
        val leftReliable = edgeValidL && inp.edgeStdL < 1.35f && !leftOccluded
        val rightReliable = edgeValidR && inp.edgeStdR < 1.35f && !rightOccluded
        val rightSupportsLeftmost = !rightReliable || rawEdgeR == null || rawEdgeR >= (totalLanes - 1).coerceAtMost(2)
        val leftSupportsRightmost = !leftReliable || rawEdgeL == null || rawEdgeL >= (totalLanes - 1).coerceAtMost(2)

        // 证据 ①：左侧物理路沿 + 左外线 + 实线（若右侧清晰路沿反证自车不在最左道，不让单侧阴影硬拉）
        if ((hardLeftEdge && rightSupportsLeftmost) || leftSolidEdgeProof) {
            scores[0] += 4.5f
            for (i in 1 until totalLanes) scores[i] -= 3.5f
        } else {
            if (leftReliable && rawEdgeL != null) {
                val estL = rawEdgeL.coerceIn(0, totalLanes - 1)
                scores[estL] += if (hardLeftEdge) 1.5f else 2.2f
                if (estL - 1 >= 0) scores[estL - 1] += 0.5f
                if (estL + 1 < totalLanes) scores[estL + 1] += 0.5f
            }
            if (hasOuterLineL) {
                scores[0] -= 3.0f
                for (i in 1 until totalLanes) scores[i] += 1.2f
            }
        }

        // 证据 ②：右侧物理路沿（含应急车道自适应）+ 右外线 + 实线（同上防单侧阴影反证硬拉）
        if ((hardRightEdge && leftSupportsRightmost) || rightSolidEdgeProof) {
            scores[totalLanes - 1] += 4.5f
            for (i in 0 until totalLanes - 1) scores[i] -= 3.5f
        } else {
            if (rightReliable && rawEdgeR != null) {
                val estR = (totalLanes - 1 - rawEdgeR).coerceIn(0, totalLanes - 1)
                scores[estR] += if (hardRightEdge) 1.5f else 2.2f
                if (estR - 1 >= 0) scores[estR - 1] += 0.5f
                if (estR + 1 < totalLanes) scores[estR + 1] += 0.5f
            }
            if (hasOuterLineR) {
                scores[totalLanes - 1] -= 3.0f
                for (i in 0 until totalLanes - 1) scores[i] += 1.2f
            }
        }

        // 证据 ③：双侧路沿联合几何（精确总宽匹配 或 多车道比例定位中间道！）
        if (bilateralExact && rawEdgeL != null) {
            val bIdx = rawEdgeL.coerceIn(0, totalLanes - 1)
            scores[bIdx] += 3.6f
        } else if (leftReliable && rightReliable && gapL != null && effGapR != null && totalLanes >= 3) {
            val span = gapL + effGapR
            if (span >= laneW * 0.8f) {
                val ratioIdx = ((gapL / span) * (totalLanes - 1)).roundToInt().coerceIn(0, totalLanes - 1)
                scores[ratioIdx] += 2.0f
            }
        }

        // 证据 ④：同向真实雷达/视觉邻车（0 盲区激光雷达，不覆盖硬贴边）
        if (carMinLeft > 0 && !hardLeftEdge) {
            for (i in 0 until totalLanes) {
                if (i < carMinLeft) scores[i] -= 4.0f else scores[i] += 1.2f
            }
        }
        if (carMinRight > 0 && !hardRightEdge) {
            val maxAllow = totalLanes - 1 - carMinRight
            for (i in 0 until totalLanes) {
                if (i > maxAllow) scores[i] -= 4.0f else scores[i] += 1.2f
            }
        }

        // 兜底：仅当双侧物理路沿全部缺失且外部明确传入有效 hint 时才低权参考（实车 SrStateAssembler 已传 null 切断老后门）
        val explicitHint = inp.navEgoIdxHint?.takeIf { !leftReliable && !rightReliable && it in 0 until totalLanes }
        if (explicitHint != null) {
            scores[explicitHint] += 2.6f
        }

        // ── 9. 强迟滞纠偏门（杜绝 0↔1 反复横跳） ──────────────────
        val canBeliefSnap = (inBootstrap || inp.vEgoKph >= 3f) && inp.laneChangeState == "off" &&
            (now - lastCrossAtMs) >= 1200L &&
            (now - lastBeliefSnapAtMs) >= (if (inBootstrap) 300L else 1500L)

        var bestIdx = egoIdx.coerceIn(0, totalLanes - 1)
        var bestScore = scores[bestIdx]
        for (i in 0 until totalLanes) {
            if (scores[i] > bestScore + 0.01f) {
                bestScore = scores[i]
                bestIdx = i
            }
        }
        val margin = bestScore - scores[egoIdx.coerceIn(0, totalLanes - 1)]

        if (inp.laneChangeState == "off" && (now - lastCrossAtMs) >= 1200L && bestIdx != egoIdx && margin >= 2.1f) {
            val isHardBoundary = (bestIdx == 0 && ((hardLeftEdge && rightSupportsLeftmost) || leftSolidEdgeProof)) ||
                (bestIdx == totalLanes - 1 && ((hardRightEdge && leftSupportsRightmost) || rightSolidEdgeProof))
            val needMs = when {
                inBootstrap -> 350L
                explicitHint == bestIdx && !leftReliable && !rightReliable -> 800L
                bilateralExact && margin >= 3.5f -> 850L
                isHardBoundary && margin >= 3.8f -> 950L
                margin >= 4.5f -> 1150L
                else -> 1650L
            }
            if (beliefTarget != bestIdx) {
                beliefTarget = bestIdx
                beliefTargetSince = now
            } else if (canBeliefSnap && now - beliefTargetSince >= needMs) {
                egoIdx = bestIdx
                lastBeliefSnapAtMs = now
                beliefTarget = -1
                beliefTargetSince = 0L
            }
        } else {
            beliefTarget = -1
            beliefTargetSince = 0L
        }

        // 仅限制到合法道号，邻车不直接修改位置。
        egoIdx = egoIdx.coerceIn(0, totalLanes - 1)

        // 更新诊断溯源（极轻字符串，仅在调试或诊断页可见）
        val gLStr = gapL?.let { String.format("%.1f", it) } ?: "-"
        val gRStr = effGapR?.let { String.format("%.1f", it) } ?: "-"
        val scStr = scores.joinToString(",") { String.format("%.1f", it) }
        val event = when {
            oldTotal == 0 -> "init"
            oldTotal != totalLanes -> "width"
            oldIdx == egoIdx -> "steady"
            actualCross -> "cross"
            else -> "correct"
        }
        lastDebug = "高德${inp.approachCount} 离线${inp.offlineCnt}${if(inp.weakMap) "弱" else ""} 多点${inp.profileCount}/${physicalCount} 道宽${"%.2f".format(laneW)}m | " +
            "$totalSource:$totalLanes 道${egoIdx + 1} | L=${gLStr}m(p0=${String.format("%.1f", inp.p0)}${if (inp.leftSolid) ",实" else ""}) R=${gRStr}m(p3=${String.format("%.1f", inp.p3)}${if (inp.rightSolid) ",实" else ""}${if (emgDeductR > 0.5f) ",扣应" else ""}) | [$scStr]"

        return Output(
            laneCount = totalLanes,
            egoLaneIdx = egoIdx,
            laneWidthM = laneW,
            leftLanes = leftLanes,
            rightLanes = rightLanes,
            event = event, physicalCount = physicalCount, source = totalSource,
        )
    }

    private inline fun updateSideLock(
        now: Long,
        current: Int,
        observed: Int,
        isCand: () -> Int,
        setCand: (Int, Long) -> Unit,
        candSince: () -> Long,
        carProvedIncrease: Boolean,
        decreaseAllowed: Boolean,
        inBootstrap: Boolean,
        fastEdgeDecrease: Boolean = false,
    ): Int {
        if (observed == current) {
            setCand(-1, 0L)
            return current
        }
        if (observed < current && !decreaseAllowed && !inBootstrap) {
            setCand(-1, 0L)
            return current
        }
        val needMs = when {
            inBootstrap -> 400L
            observed > current && carProvedIncrease -> 1000L
            observed > current -> 2200L
            fastEdgeDecrease -> 1400L
            else -> 4500L
        }
        if (isCand() != observed) {
            setCand(observed, now)
            return current
        }
        return if (now - candSince() >= needMs) {
            setCand(-1, 0L)
            observed
        } else {
            current
        }
    }
}
