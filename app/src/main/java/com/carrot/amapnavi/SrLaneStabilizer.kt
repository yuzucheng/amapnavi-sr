package com.carrot.amapnavi

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 物理约束车道数 & 自车车道号稳定器（专治 C3 视觉车道数跳变与自车无故飘移）。
 *
 * 核心原则：
 * 1. **高德车道图权威优先**：有稳定高德导航车道数 (`navCnt > 0`) 时优先采用，仅需 1.0s 确认防单帧毛刺。
 * 2. **邻车证明 + 遮挡免疫**：雷达/视觉检测到左/右侧同向邻道车辆时，直接证明该侧至少存在对应车道，
 *    同时屏蔽旁车遮挡 `roadEdge` 造成的“车道突然变少”误判。
 * 3. **左右车道数独立长窗口共识锁**：
 *    - 增加车道需连续 2.8s 一致（若有同向邻车直接实证则 1.0s 即可确认）；
 *    - 减少车道需连续 5.0s 一致、且该侧无邻车遮挡、且路沿置信度高（`edgeStd < 1.35m`），
 *      彻底杜绝过桥、阴影、超车大车时车道凭空消失。
 * 4. **自车车道号物理守恒（跨线事件驱动）**：
 *    - 正常车道内行驶时 `egoLaneIdx` 严格锁死，绝不随外侧车道线闪烁乱跳；
 *    - 仅当检测到真实跨线跃变（`dCenter` 跨过 ±1.7m 阈值）或 `laneChangeState` 完成变道时，
 *      才触发 `egoLaneIdx ± 1`（带 1.8s 冷却防重复计数）；
 *    - 仅当真实左车道数变化或连续 6.0s 强路沿贴边证据时，才做缓慢边界校对。
 */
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
        val navEgoIdxHint: Int?,       // 决策侧/高德明确给的自车车道索引 (0-based)，无则 null
        val isHighway: Boolean,
        val vEgoKph: Float,
        val yL1: Float?,               // laneLines[1] @ z=6m (右正，通常 ≈ -1.75m)
        val yR1: Float?,               // laneLines[2] @ z=6m (右正，通常 ≈ +1.75m)
        val p0: Float,                 // 左外车道线置信度
        val p3: Float,                 // 右外车道线置信度
        val yEdgeL: Float?,            // 左路沿 @ z=10m (右正，负值)
        val yEdgeR: Float?,            // 右路沿 @ z=10m (右正，正值)
        val edgeStdL: Float,
        val edgeStdR: Float,
        val laneChangeState: String,   // "off" | "preLaneChange" | "laneChangeStarting" | "laneChangeFinishing"
        val laneChangeDir: String,     // "none" | "left" | "right"
        val neighbors: List<NeighborCar>,
        val generation:Long=-1L,
        val manual:Boolean=false,
        val yL0: Float? = null,
        val yR3: Float? = null,
        val leftSolid: Boolean = false,
        val rightSolid: Boolean = false,
        val roadName: String = "",
        val hasEmergencyLane: Boolean = false,
        val offlineCnt: Int = 0,
    )

    data class Output(
        val laneCount: Int,
        val egoLaneIdx: Int,
        val laneWidthM: Float,
        val leftLanes: Int,
        val rightLanes: Int,
    )

    private var initialized = false
    private var initAtMs = 0L

    private var leftLanes = 1
    private var rightLanes = 1
    private var smoothLaneW = 3.55f

    // 独立左右车道数候选与持续计时
    private var candLeft = -1
    private var candLeftSince = 0L
    private var candRight = -1
    private var candRightSince = 0L

    // 高德导航总车道数防抖（同路段记忆：高德隐藏路口车道图后在同道路上保留已知车道数，避免回落视觉乱跳）
    private var lockedNavCnt = 0
    private var lockedNavRoad = ""
    private var generation=Long.MIN_VALUE
    private var lastNavAt=0L
    private var hint:Int?=null
    private var hintSince=0L
    private var candNavCnt = 0
    private var candNavSince = 0L

    // 离线微缩车道库防抖（800ms 确认、跨高架/桥下保留 2.6s 防瞬间跳变）
    private var lockedOfflineCnt = 0
    private var lastOfflineAt = 0L
    private var candOfflineCnt = 0
    private var candOfflineSince = 0L

    // 自车车道索引（0-based）与跨线状态
    private var egoIdx = 1
    private var prevDCenter: Float? = null
    private var peakDc: Float = 0f
    private var peakDcAtMs: Long = 0L
    private var lastCrossAtMs = 0L
    private var activeLcDir = "none"
    private var activeLcStartMs = 0L

    // 对称路沿平移确认（左减1且右加1、总车道数不变 → 真实变道，0.65s 快速确认）
    private var symShiftDelta = 0
    private var symShiftSince = 0L

    // 边界强校对计时（防止长时间漂移）
    private var edgeSnapLStart = 0L
    private var edgeSnapRStart = 0L
    private var edgeFullTarget = -1
    private var edgeFullSince = 0L
    private var lastEdgeSnapAtMs = 0L

    @Synchronized
    fun reset() {
        lastNavAt=0L
        hint=null
        hintSince=0L
        initialized = false
        initAtMs = 0L
        leftLanes = 1
        rightLanes = 1
        smoothLaneW = 3.55f
        candLeft = -1
        candLeftSince = 0L
        candRight = -1
        candRightSince = 0L
        lockedNavCnt = 0
        lockedNavRoad = ""
        candNavCnt = 0
        candNavSince = 0L
        lockedOfflineCnt = 0
        lastOfflineAt = 0L
        candOfflineCnt = 0
        candOfflineSince = 0L
        egoIdx = 1
        prevDCenter = null
        peakDc = 0f
        peakDcAtMs = 0L
        lastCrossAtMs = 0L
        activeLcDir = "none"
        activeLcStartMs = 0L
        symShiftDelta = 0
        symShiftSince = 0L
        edgeSnapLStart = 0L
        edgeSnapRStart = 0L
        edgeFullTarget = -1
        edgeFullSince = 0L
        lastEdgeSnapAtMs = 0L
    }

    @Synchronized
    fun update(inp: Input): Output {
        val now = inp.nowMs
        if(generation!=inp.generation){
            generation=inp.generation
            lockedNavCnt=0
            lockedNavRoad=""
            candNavCnt=0
            lastNavAt=0L
            hint=null
        }
        if (!initialized) {
            initialized = true
            initAtMs = now
        }
        val inBootstrap = (now - initAtMs) < 1800L

        // 1. 平滑更新本车道宽度（抗单帧抖动）
        if (inp.yL1 != null && inp.yR1 != null) {
            val rawW = (inp.yR1 - inp.yL1).coerceIn(2.95f, 4.15f)
            smoothLaneW = smoothLaneW * 0.92f + rawW * 0.08f
        }
        val laneW = smoothLaneW
        val dCenter = if (inp.yL1 != null && inp.yR1 != null) (inp.yL1 + inp.yR1) * 0.5f else null

        // 2. 邻车证明 & 遮挡检测（同向车证明该侧必有车道，同时禁止该侧因遮挡减道）
        //    注意：四角盲区激光雷达(isLidar)在高速最左/最右道极易误打到护栏/隔离带，绝不能用来凭空捏造车道或推挤自车！
        var carMinLeft = 0
        var carMinRight = 0
        var leftOccluded = false
        var rightOccluded = false
        for (c in inp.neighbors) {
            if (c.isLidar) continue
            if (c.zM < -9f || c.zM > 46f) continue
            // 排除明显对向来车，以及高速场景下速度过低的疑似护栏/路牌静态反射点
            if (inp.vEgoKph > 15f && c.vKph < -8f) continue
            if (inp.vEgoKph > 45f && c.vKph < 15f) continue
            val x = c.xRight
            if (x <= -1.9f && x >= -5.3f) {
                if (carMinLeft < 1) carMinLeft = 1
                leftOccluded = true
            } else if (x < -5.3f && x >= -9.0f) {
                if (carMinLeft < 2) carMinLeft = 2
                leftOccluded = true
            } else if (x >= 1.9f && x <= 5.3f) {
                if (carMinRight < 1) carMinRight = 1
                rightOccluded = true
            } else if (x > 5.3f && x <= 9.0f) {
                if (carMinRight < 2) carMinRight = 2
                rightOccluded = true
            }
        }

        // 3. 检测真实跨线 / 变道完成事件（支持单帧跳变 + 多帧平滑过零窗口，解决 modelV2 缓变跨线漏检！）
        var crossedDelta = 0
        val prevDc = prevDCenter
        if (dCenter != null) {
            if (now - peakDcAtMs > 1100L) peakDc = 0f
            val canCross = (now - lastCrossAtMs) >= 1200L
            // 3a. 单帧直接跳变（传统突变型）
            if (canCross && prevDc != null) {
                val jump = dCenter - prevDc
                if (jump < -1.55f && prevDc > 0.30f && dCenter < -0.30f) {
                    crossedDelta = -1
                } else if (jump > 1.55f && prevDc < -0.30f && dCenter > 0.30f) {
                    crossedDelta = +1
                }
            }
            // 3b. 多帧平滑过零（1.1s 滑窗内从 +0.80m 以上跨到 -0.55m 以下且总摆幅 >= 1.65m）
            if (canCross && crossedDelta == 0 && (now - peakDcAtMs) <= 1100L) {
                if (peakDc >= 0.80f && dCenter <= -0.55f && (peakDc - dCenter) >= 1.65f) {
                    crossedDelta = -1
                } else if (peakDc <= -0.80f && dCenter >= 0.55f && (dCenter - peakDc) >= 1.65f) {
                    crossedDelta = +1
                }
            }
            if (crossedDelta != 0) {
                lastCrossAtMs = now
                peakDc = 0f
                peakDcAtMs = 0L
            } else if (abs(dCenter) >= 0.75f && (peakDc == 0f || dCenter * peakDc < 0f || abs(dCenter) >= abs(peakDc) - 0.15f)) {
                peakDc = dCenter
                peakDcAtMs = now
            }
            prevDCenter = dCenter
        }

        // 变道状态机兜底（若视觉车道线弱导致未抓到过零，由 laneChangeState 完成事件补齐）
        if (inp.laneChangeState == "laneChangeStarting" && (inp.laneChangeDir == "left" || inp.laneChangeDir == "right")) {
            if (activeLcDir == "none") {
                activeLcDir = inp.laneChangeDir
                activeLcStartMs = now
            }
        } else if (activeLcDir != "none" && (inp.laneChangeState == "laneChangeFinishing" || inp.laneChangeState == "off")) {
            val dur = now - activeLcStartMs
            if (dur in 500L..10000L && (now - lastCrossAtMs) >= 1200L && crossedDelta == 0) {
                crossedDelta = if (activeLcDir == "left") -1 else +1
                lastCrossAtMs = now
                peakDc = 0f
            }
            activeLcDir = "none"
            activeLcStartMs = 0L
        }

        if (crossedDelta != 0) {
            egoIdx += crossedDelta
            // 同步微调左右视觉余量（向左变道 → 左减1右加1，保持总车道数不变！）
            if (crossedDelta < 0 && leftLanes > 0) {
                leftLanes -= 1
                rightLanes += 1
            } else if (crossedDelta > 0 && rightLanes > 0) {
                rightLanes -= 1
                leftLanes += 1
            }
            candLeft = -1
            candRight = -1
        }

        // 4. 视觉原始估计左/右车道数（路沿物理边缘宽度硬锚定 + 高速应急车道从实测总宽中划出而非额外叠加 + 外侧车道线在路内校验）
        val egoC = dCenter ?: 0f
        val edgeValidL = inp.yEdgeL != null && inp.edgeStdL < 2.2f
        val edgeValidR = inp.yEdgeR != null && inp.edgeStdR < 2.2f
        val leftBorder = inp.yL1 ?: (egoC - 0.5f * laneW)
        val rightBorder = inp.yR1 ?: (egoC + 0.5f * laneW)
        val outerGapL = if (edgeValidL) (leftBorder - inp.yEdgeL!!).coerceAtLeast(0f) else null
        val outerGapR = if (edgeValidR) (inp.yEdgeR!! - rightBorder).coerceAtLeast(0f) else null
        // 高速场景：C3 右路沿在护栏外侧，实测宽度已包含右侧应急车道；从中扣出 1 条应急车道宽度(2.95m)作为应急车道，绝不额外再多画一条！
        val emgReserveR = if (inp.hasEmergencyLane) 2.95f else 0f
        val drivableGapR = outerGapR?.let { (it - emgReserveR).coerceAtLeast(0f) }

        val outerWidthL = if (inp.yL0 != null && inp.yL1 != null) (inp.yL1 - inp.yL0) else null
        val outerWidthR = if (inp.yR3 != null && inp.yR1 != null) (inp.yR3 - inp.yR1) else null
        val yL0InsideRoad = inp.yL0 == null || !edgeValidL || inp.yL0 >= inp.yEdgeL!! - 0.35f
        val rightLineLimit = if (edgeValidR) {
            if (inp.hasEmergencyLane) inp.yEdgeR!! - 1.35f else inp.yEdgeR!! + 0.35f
        } else Float.POSITIVE_INFINITY
        val yR3InsideRoad = inp.yR3 == null || !edgeValidR || inp.yR3 <= rightLineLimit

        val hardLeftEdge = edgeValidL && inp.edgeStdL < 1.45f && !leftOccluded && carMinLeft == 0 &&
            outerGapL != null && outerGapL < 2.25f
        val hardRightEdge = edgeValidR && inp.edgeStdR < 1.45f && !rightOccluded && carMinRight == 0 &&
            drivableGapR != null && (if (inp.hasEmergencyLane) (drivableGapR < 1.85f && !(yR3InsideRoad && inp.p3 >= 0.52f)) else drivableGapR < 2.25f)
        val hasOuterLineL = !hardLeftEdge && yL0InsideRoad && inp.p0 >= 0.52f && (outerWidthL == null || outerWidthL >= 2.20f)
        val hasOuterLineR = !hardRightEdge && yR3InsideRoad && inp.p3 >= 0.52f && (outerWidthR == null || outerWidthR >= 2.20f)

        // 左侧隔离带/路肩免疫：边缘宽度 < 2.25m 直接硬判无左车道；无外侧左车道线(p0<0.28)且左侧无车时，路肩/绿化带绝不误算为车道
        val shoulderCapL = if (inp.leftSolid) 4.35f else 3.85f
        val rawEdgeL = if (outerGapL != null) {
            when {
                hardLeftEdge -> 0
                inp.p0 < 0.28f && carMinLeft == 0 && outerGapL < shoulderCapL -> 0
                else -> floor(((outerGapL - 0.55f + 0.28f * laneW).coerceAtLeast(0f)) / laneW).toInt().coerceIn(0, 5)
            }
        } else null
        // 右侧路肩/高速应急车道：高速已先扣出 2.95m 应急车道宽度，再算纯行车道数，彻底消除“多算1条+额外再加1条”
        val shoulderCapR = if (inp.hasEmergencyLane) 2.25f else if (inp.isHighway || inp.rightSolid) 4.35f else 3.65f
        val rawEdgeR = if (drivableGapR != null) {
            when {
                hardRightEdge -> 0
                inp.p3 < 0.28f && carMinRight == 0 && drivableGapR < shoulderCapR -> 0
                else -> floor(((drivableGapR - 0.55f + 0.28f * laneW).coerceAtLeast(0f)) / laneW).toInt().coerceIn(0, 5)
            }
        } else null

        // 4b. 双侧路沿对称平移快速确认：若左减1且右加1（或反之），总车道数守恒 → 真实变道（0.65s 确认，无需等 5s！）
        val canSymShift = (now - lastCrossAtMs) >= 1200L && rawEdgeL != null && rawEdgeR != null &&
            (rawEdgeL + rawEdgeR) == (leftLanes + rightLanes) && abs(rawEdgeL - leftLanes) == 1
        val desiredSym = if (canSymShift) (rawEdgeL!! - leftLanes) else 0
        val symBlocked = (desiredSym < 0 && leftOccluded) || (desiredSym > 0 && rightOccluded)
        if (desiredSym != 0 && !symBlocked) {
            if (symShiftDelta != desiredSym) {
                symShiftDelta = desiredSym
                symShiftSince = now
            } else if (now - symShiftSince >= 650L) {
                leftLanes = rawEdgeL!!
                rightLanes = rawEdgeR!!
                egoIdx += desiredSym
                lastCrossAtMs = now
                candLeft = -1
                candRight = -1
                symShiftDelta = 0
                symShiftSince = 0L
            }
        } else {
            symShiftDelta = 0
            symShiftSince = 0L
        }

        val leftSolidEdgeProof = inp.leftSolid && inp.p0 < 0.22f && !leftOccluded && carMinLeft == 0
        val rightSolidEdgeProof = inp.rightSolid && inp.p3 < 0.22f && !rightOccluded && carMinRight == 0
        val curEstTotal = (1 + leftLanes + rightLanes).coerceIn(1, 7)
        val preLeftClear = edgeValidL && inp.edgeStdL <= 1.2f && !leftOccluded && rawEdgeL != null
        val preRightClear = edgeValidR && inp.edgeStdR <= 1.2f && !rightOccluded && rawEdgeR != null
        val preRightSupportsLeftmost = !preRightClear || rawEdgeR!! >= (curEstTotal - 1).coerceAtMost(2)
        val preLeftSupportsRightmost = !preLeftClear || rawEdgeL!! >= (curEstTotal - 1).coerceAtMost(2)

        val obsLeft = maxOf(
            carMinLeft,
            if (hasOuterLineL) 1 else 0,
            if ((hardLeftEdge || leftSolidEdgeProof) && (rawEdgeL == null || rawEdgeL == 0)) 0 else (rawEdgeL ?: leftLanes)
        ).coerceIn(0, 3)

        val obsRight = maxOf(
            carMinRight,
            if (hasOuterLineR) 1 else 0,
            if ((hardRightEdge || rightSolidEdgeProof) && (rawEdgeR == null || rawEdgeR == 0)) 0 else (rawEdgeR ?: rightLanes)
        ).coerceIn(0, 3)

        // 5. 独立左右车道数非对称共识锁（加道 2.8s / 邻车实证 1.0s；减道 5.0s 或强贴边/实线贴边 1.4s，且严禁遮挡期减道！）
        val prevLeft = leftLanes
        val leftDecAllowed = !leftOccluded &&
            (hardLeftEdge || (inp.p0 < 0.22f && ((edgeValidL && inp.edgeStdL < 1.35f) || leftSolidEdgeProof)))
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
            fastSolidEdgeDecrease = (leftSolidEdgeProof || (hardLeftEdge && preRightSupportsLeftmost)) &&
                obsLeft == 0 && (rawEdgeL == null || rawEdgeL == 0),
        )

        val rightDecAllowed = !rightOccluded &&
            (hardRightEdge || (inp.p3 < 0.22f && ((edgeValidR && inp.edgeStdR < 1.35f) || rightSolidEdgeProof)))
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
            fastSolidEdgeDecrease = (rightSolidEdgeProof || (hardRightEdge && preLeftSupportsRightmost)) &&
                obsRight == 0 && (rawEdgeR == null || rawEdgeR == 0),
        )

        // 高速防误缩成单车道（除非持续强路沿证明）
        if (inp.isHighway && inp.vEgoKph > 65f && leftLanes == 0 && rightLanes == 0 &&
            !(leftDecAllowed && rightDecAllowed)
        ) {
            rightLanes = 1
        }

        // 若左侧真实增减了车道，平移 egoIdx 保持物理车道不变
        if (leftLanes != prevLeft && lockedNavCnt == 0 && inp.navCnt == 0 && lockedOfflineCnt == 0 && inp.offlineCnt == 0) {
            egoIdx += (leftLanes - prevLeft)
        }

        // 高德车道数锁 + 同路段记忆：高德在路口间隐藏车道图时，只要仍在同一条道路上，保留已知车道数最长 90 秒！
        val cleanRoad = inp.roadName.trim().takeIf { it.isNotEmpty() && it != "当前道路" && it != "无名道路" } ?: ""
        if(inp.navCnt in 1..16){
            lastNavAt=now
            if(candNavCnt!=inp.navCnt){
                candNavCnt=inp.navCnt
                candNavSince=now
            }
            if(inp.manual || now-candNavSince>=if(lockedNavCnt==0)450L else 900L){
                lockedNavCnt=candNavCnt
                if(cleanRoad.isNotEmpty()) lockedNavRoad=cleanRoad
            }
        }else{
            candNavCnt=0
            val sameRoadMemo = cleanRoad.isNotEmpty() && cleanRoad == lockedNavRoad
            val keepMs = if (sameRoadMemo) 90_000L else 3200L
            if(now-lastNavAt>keepMs){
                lockedNavCnt=0
                lockedNavRoad=""
            }
        }
        // 离线车道库防抖锁（当高德未下发车道图时接管，避免立交跨线瞬间跳变）
        if (inp.offlineCnt in 1..8) {
            lastOfflineAt = now
            if (candOfflineCnt != inp.offlineCnt) {
                candOfflineCnt = inp.offlineCnt
                candOfflineSince = now
            }
            val needOffMs = if (lockedOfflineCnt == 0) 450L else 850L
            if (now - candOfflineSince >= needOffMs) {
                lockedOfflineCnt = candOfflineCnt
            }
        } else {
            candOfflineCnt = 0
            if (now - lastOfflineAt > 2600L) {
                lockedOfflineCnt = 0
            }
        }
        val minByCars = (1 + carMinLeft + carMinRight).coerceIn(1, 7)
        val totalLanes = when {
            lockedNavCnt > 0 -> maxOf(lockedNavCnt, minByCars)
            lockedOfflineCnt > 0 -> maxOf(lockedOfflineCnt, minByCars)
            else -> maxOf((1 + leftLanes + rightLanes).coerceIn(1, 7), minByCars)
        }

        // Decision / vision ego lane indexes are zero-based. Require persistence & physical edge consistency;
        // never let noisy vision hints pull ego off a confirmed leftmost/rightmost edge!
        val leftClear = edgeValidL && inp.edgeStdL <= 1.2f && !leftOccluded && rawEdgeL != null
        val rightClear = edgeValidR && inp.edgeStdR <= 1.2f && !rightOccluded && rawEdgeR != null
        val rightSupportsLeftmost = !rightClear || rawEdgeR!! >= (totalLanes - 1).coerceAtMost(2)
        val leftSupportsRightmost = !leftClear || rawEdgeL!! >= (totalLanes - 1).coerceAtMost(2)
        val nearLeftEdgeBand = edgeValidL && inp.edgeStdL < 1.55f && !leftOccluded && carMinLeft == 0 &&
            outerGapL != null && outerGapL < 2.85f
        val nearRightEdgeBand = edgeValidR && inp.edgeStdR < 1.55f && !rightOccluded && carMinRight == 0 &&
            drivableGapR != null && drivableGapR < (if (inp.hasEmergencyLane) 2.55f else 2.85f)

        val rawFresh = inp.navEgoIdxHint?.takeIf {
            it in 0 until totalLanes && inp.laneChangeState == "off"
        }
        val fresh = rawFresh?.takeIf { h ->
            when {
                h > 0 && ((hardLeftEdge && rightSupportsLeftmost) || (egoIdx == 0 && nearLeftEdgeBand)) -> false
                h < totalLanes - 1 && ((hardRightEdge && leftSupportsRightmost) || (egoIdx == totalLanes - 1 && nearRightEdgeBand)) -> false
                h == 0 && edgeValidL && inp.edgeStdL < 1.25f && outerGapL != null && outerGapL > 4.20f && (hasOuterLineL || carMinLeft > 0) -> false
                h == totalLanes - 1 && edgeValidR && inp.edgeStdR < 1.25f && drivableGapR != null && drivableGapR > 4.20f && (hasOuterLineR || carMinRight > 0) -> false
                else -> true
            }
        }
        if (hint != fresh) { hint = fresh; hintSince = now }
        val needHintMs = when {
            fresh == null -> Long.MAX_VALUE
            fresh == 0 && hardLeftEdge && rightSupportsLeftmost -> 700L
            fresh == totalLanes - 1 && hardRightEdge && leftSupportsRightmost -> 700L
            fresh == egoIdx || (!edgeValidL && !edgeValidR) -> 750L
            else -> 1150L
        }
        val hintCooldownMs = if (!edgeValidL && !edgeValidR) 1500L else 2200L
        if (fresh != null && now - hintSince >= needHintMs && now - lastCrossAtMs > 1800L && (fresh == egoIdx || now - lastEdgeSnapAtMs > hintCooldownMs)) {
            if (fresh != egoIdx) lastEdgeSnapAtMs = now
            egoIdx = fresh
            edgeSnapLStart = 0L
            edgeSnapRStart = 0L
            edgeFullTarget = -1
            edgeFullSince = 0L
        } else {
            // Even during active navigation (lockedNavCnt > 0), honor clear road-edge width & solid-line
            // evidence (bilateral or non-contradicted single-side) so ego anchors stably without ping-ponging.
            val bilateralMatch = edgeValidL && edgeValidR && !leftOccluded && !rightOccluded &&
                rawEdgeL != null && rawEdgeR != null && (1 + rawEdgeL + rawEdgeR) == totalLanes
            val canEdgeSnap = inp.laneChangeState == "off" && (now - lastCrossAtMs) > 1400L && (now - lastEdgeSnapAtMs) > 1800L
            val candidateEdgeEgo: Int? = if (canEdgeSnap) {
                when {
                    bilateralMatch ->
                        rawEdgeL
                    hardLeftEdge && rightSupportsLeftmost ->
                        0
                    hardRightEdge && leftSupportsRightmost ->
                        totalLanes - 1
                    leftSolidEdgeProof && (rawEdgeL == null || rawEdgeL == 0) && rightSupportsLeftmost ->
                        0
                    rightSolidEdgeProof && (rawEdgeR == null || rawEdgeR == 0) && leftSupportsRightmost ->
                        totalLanes - 1
                    edgeValidL && inp.edgeStdL < 1.15f && !leftOccluded && rawEdgeL == 0 && inp.p0 < 0.25f && carMinLeft == 0 && rightSupportsLeftmost ->
                        0
                    edgeValidR && inp.edgeStdR < 1.15f && !rightOccluded && rawEdgeR == 0 && inp.p3 < 0.25f && carMinRight == 0 && leftSupportsRightmost ->
                        totalLanes - 1
                    edgeValidL && inp.edgeStdL < 1.05f && !leftOccluded && rawEdgeL == 1 && hasOuterLineL && totalLanes >= 3 &&
                        (!rightClear || rawEdgeR!! >= totalLanes - 2 || (lockedNavCnt > 0 && rawEdgeR >= 2)) ->
                        1
                    edgeValidR && inp.edgeStdR < 1.05f && !rightOccluded && rawEdgeR == 1 && hasOuterLineR && totalLanes >= 3 &&
                        (!leftClear || rawEdgeL!! >= totalLanes - 2 || (lockedNavCnt > 0 && rawEdgeL >= 2)) ->
                        totalLanes - 2
                    else -> null
                }
            } else null

            if (candidateEdgeEgo != null && candidateEdgeEgo != egoIdx) {
                val needEdgeMs = when {
                    bilateralMatch -> 900L
                    (hardLeftEdge && candidateEdgeEgo == 0) || (hardRightEdge && candidateEdgeEgo == totalLanes - 1) -> 850L
                    (leftSolidEdgeProof && candidateEdgeEgo == 0) || (rightSolidEdgeProof && candidateEdgeEgo == totalLanes - 1) -> 1100L
                    lockedNavCnt > 0 -> 1450L
                    else -> 2800L
                }
                if (edgeFullTarget != candidateEdgeEgo) {
                    edgeFullTarget = candidateEdgeEgo
                    edgeFullSince = now
                } else if (now - edgeFullSince >= needEdgeMs) {
                    egoIdx = candidateEdgeEgo
                    lastEdgeSnapAtMs = now
                    edgeFullTarget = -1
                    edgeFullSince = 0L
                }
            } else {
                edgeFullTarget = -1
                edgeFullSince = 0L
            }

            if (leftLanes == 0 && leftDecAllowed && (rawEdgeL == 0 || leftSolidEdgeProof || hardLeftEdge)) {
                if (edgeSnapLStart == 0L) edgeSnapLStart = now
                if (now - edgeSnapLStart >= 950L) egoIdx = 0
            } else {
                edgeSnapLStart = 0L
            }
            if (rightLanes == 0 && rightDecAllowed && (rawEdgeR == 0 || rightSolidEdgeProof || hardRightEdge)) {
                if (edgeSnapRStart == 0L) edgeSnapRStart = now
                if (now - edgeSnapRStart >= 950L) egoIdx = totalLanes - 1
            } else {
                edgeSnapRStart = 0L
            }
        }

        // Physical neighbor-car lower/upper bounds: a same-direction car beside us proves a lane exists on that side
        if (carMinLeft + carMinRight < totalLanes) {
            if (egoIdx < carMinLeft) egoIdx = carMinLeft
            if (egoIdx > totalLanes - 1 - carMinRight) egoIdx = totalLanes - 1 - carMinRight
        }
        egoIdx = egoIdx.coerceIn(0, totalLanes - 1)
        return Output(
            laneCount = totalLanes,
            egoLaneIdx = egoIdx,
            laneWidthM = laneW,
            leftLanes = leftLanes,
            rightLanes = rightLanes,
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
        fastSolidEdgeDecrease: Boolean = false,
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
            inBootstrap -> 450L
            observed > current && carProvedIncrease -> 1000L
            observed > current -> 2800L
            fastSolidEdgeDecrease -> 1600L
            else -> 5000L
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
