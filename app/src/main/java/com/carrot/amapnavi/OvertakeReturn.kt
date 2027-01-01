package com.carrot.amapnavi

import android.util.Log

/* ============================================================================
 * 返回原车道（由 Python 版 return_strategy.py + 控制器里的 _handle_return_logic
 * 移植）
 *
 * 解决的问题：变道超车过去以后，车就一直停在超车道上，需要人工变回来。
 * 本模块记住"超车前在哪条车道"，超车完成后持续观察被超的那辆车，
 * 确认已经把它甩在身后（或该侧车道确认空了）就自动变回去。
 *
 * 核心记账：overtakeNetLaneChanges（净变道数）
 *   向左变道 +1，向右变道 -1，回到 0 即表示已回到原车道。
 * 被超车辆在"变道方向的反侧"：往左超的，目标在右侧观察。
 *
 * 安全约束（比 Python 版更严）：
 *   1) 返回也是一次变道，必须过与超车完全相同的硬门：
 *      LaneChangeSafetyCheck（盲区/实线/激光时距TTC）
 *   2) 必须确认确实已超越目标（跟踪中心 hasOvertaken / isReliablyClear）
 *   3) 60 秒还没条件就放弃返回，不再惦记（避免长时间惦记导致乱变道）
 *   4) 驾驶员工干预、手动变道、开关关闭、道路类型切换 → 立即清零记账
 * ==========================================================================*/

// ---------- 默认参数（未接设置页，后续可移入 OvertakeParams） ----------
const val OVERTAKE_RETURN_TIMEOUT_MS = 60_000L      // 从开始等待到放弃返回的总时长
const val OVERTAKE_RETURN_TARGET_WAIT_MS = 15_000L  // 多久没看到被超车辆就认为车道已空
const val OVERTAKE_RETURN_DISAPPEAR_MS = 2_000L     // 目标消失且盲区为空多久后确认已超越
const val OVERTAKE_RETURN_MIN_CONF = 0.4f           // 跟踪中心"已超越"的最低置信度
const val OVERTAKE_RETURN_MIN_HOLD_MS = 8_000L      // 变道完成后至少稳定行驶这么久才允许往回变

/** 返回原车道的运行态 */
data class OvertakeReturnState(
    var needReturn: Boolean = false,      // 是否需要返回（净变道数 != 0）
    var targetSide: LaneChangeAction = LaneChangeAction.KEEP, // 被超车辆所在侧(即返回方向：往左超的车在右边)
    var trackingTarget: Boolean = false,  // 是否已锁定被超车辆
    var overtakingComplete: Boolean = false, // 是否已确认超越
    var targetLost: Boolean = false,      // 目标已消失
    var returnReady: Boolean = false,     // 条件满足，可以返回
    var returning: Boolean = false,       // 返回变道命令已发出
    var timeoutStart: Long = 0L,          // 开始等待返回条件的时刻
    var targetDisappearStart: Long = 0L,  // 目标消失的时刻
    var returnStartTime: Long = 0L,       // 返回命令发出的时刻
    var lastLaneNumber: Int = 0,          // 上一次看到的车道号（用于识别手动变道）
    var reason: String = "",              // 当前状态说明（界面/日志用）
    var progress: Int = 0                 // 返回进度 0~100（仅用于显示）
)

/** KT超车接管标记的原因串(与 MainActivityNaviProcess 中写入的一致) */
private const val OVERTAKE_TAKEOVER_REASON = "KT超车已接管"

/**
 * "返回原车道"总开关：真源只有一个 —— webReturnToLane。
 *   网页上改它 → OvertakeWebSettings.saveReturnSwitch() 落盘并更新它；
 *   本模块与 UI 只读它，避免"设置里关了、App 还在往回变道"。
 */

/**
 * 返回功能是否可用：只在高速开启（与 Python 的 RETURN_STRATEGY 一致）
 *
 * 【注意】不能直接用 py_overtake_disable 当门限：KT 超车一旦打开，
 * autoOvertake 每个周期都会把它置为 true(原因"KT超车已接管")，
 * 用它判断会让返回功能永远失效。真正要避让的是"领航模块正在控制变道"
 * (准备靠左行驶/进岔路/转弯)，所以只排除非本模块自己写入的原因。
 */
fun MainActivity.overtakeReturnEnabled(): Boolean {
    // 网页界面上的「返回原车道」开关（默认开）
    if (!webReturnToLane) return false
    if (!bHighWay) return false
    if (!app_overtake) return false
    // 领航正在控制变道时不抢方向盘（本模块自己打的接管标记不算）
    if (py_overtake_disable && py_overtake_disable_reason != OVERTAKE_TAKEOVER_REASON) return false
    // 领航/自动转弯的变道命令还在飞时，不叠加返回动作
    if (laneCmdSent) return false
    return overtakeNetLaneChanges != 0
}

/**
 * 由超车变道完成回调调用：记录一次净变道
 *
 * 【时间源】now 由调用方传入（默认取当前时钟）。之前这里自己调
 * System.currentTimeMillis()，与调用方 finishOvertake() 里的 now 不是同一时刻，
 * 既造成记账时间与决策时间轴不一致，也让状态机无法在仿真里用虚拟时钟驱动。
 */
fun MainActivity.noteOvertakeLaneChanged(
    dir: LaneChangeAction,
    success: Boolean,
    now: Long = System.currentTimeMillis()
) {
    if (dir != LaneChangeAction.LEFT && dir != LaneChangeAction.RIGHT) return
    if (!success) return
    // 只有自动超车产生的变道才记账；手动变道在漂移检测里会清零
    if (!overtakeCmdSent && !overtakeActionPause) return

    if (overtakeNetLaneChanges == 0) {
        overtakeOriginalLane = vLaneResult.leftLaneId   // 记住超车前所在车道
        overtakeReturn.timeoutStart = now
    }
    overtakeNetLaneChanges += if (dir == LaneChangeAction.LEFT) 1 else -1
    overtakeReturn.trackingTarget = false
    overtakeReturn.returnReady = false
    overtakeReturn.returning = false
    overtakeReturn.targetDisappearStart = 0L
    overtakeReturn.lastLaneNumber = vLaneResult.leftLaneId

    val msg = "${nowTimeStr()} 净变道记账 ${if (dir == LaneChangeAction.LEFT) "左" else "右"}，" +
            "净变道=$overtakeNetLaneChanges（原车道=${overtakeOriginalLane}）"
    Log.d("OvertakeRet", msg)
    showLaneDebug(msg)
}

/** 清零返回记账（手动变道/用户取消/开关关闭/超时/道路切换时调用） */
fun MainActivity.resetOvertakeReturn(reason: String) {
    if (overtakeNetLaneChanges != 0 || overtakeReturn.needReturn) {
        val msg = "${nowTimeStr()} 清除返回原车道记账($reason)"
        Log.d("OvertakeRet", msg)
        showLaneDebug(msg)
    }
    overtakeNetLaneChanges = 0
    overtakeOriginalLane = 0
    overtakeReturn = OvertakeReturnState()
}

/**
 * 识别"不是我们发起的车道变化"（用户自己打了方向盘 / 领航变了道）：
 * 车道号变了但当前并没有超车命令在飞 → 记账失效，立即清零。
 * 这一步是避免"用户自己变道后，系统还按旧账把车往回带"的关键。
 */
fun MainActivity.checkOvertakeLaneDrift() {
    val lane = vLaneResult.leftLaneId
    if (lane <= 0) return
    val last = overtakeReturn.lastLaneNumber
    overtakeReturn.lastLaneNumber = lane
    if (last <= 0 || lane == last) return

    // 【2026-10-01 重写】原来是"车道号变了 + 没有变道命令在飞 + 有欠账 → 一律清零"，
    // 有三个问题：
    //   1) 条件里有 !overtakeCmdSent && !overtakeActionPause ——
    //      **超车进行中 / 暂停期间的人工变道根本检测不到**，账本会留下陈旧值，
    //      之后返回原车道会按错账往回带（用户 2026-10-01 明确要求：人工变道也要能推理出位置变化）；
    //   2) 判据只看"有没有命令在飞"，不看"方向对不对"，所以命令在飞时被人反向变道也漏掉；
    //   3) 命中只做重置、不区分"是不是自己造成的"，日志也少，出问题难排查。
    //
    // 口径（与 overtakeNetLaneChanges 保持一致）：
    //   vLaneResult.leftLaneId 是"从左数第几条"，所以往左变小、往右变大；
    //   overtakeNetLaneChanges 约定"左 +1 / 右 -1"；因此 delta = last - lane。
    val delta = last - lane

    // 是不是我们自己发起的变道？命令在飞 + 方向一致 → 是自己的，账目交给完成流程记，别在这里动
    val ourDir = when (overtakeAction) {
        LaneChangeAction.LEFT -> 1
        LaneChangeAction.RIGHT -> -1
        else -> 0
    }
    if ((overtakeCmdSent || overtakeActionPause) && ourDir != 0 && delta == ourDir) return

    // 走到这里 = "不是我们发起的"：人工打方向的变道（可能压根没打灯）、领航变道、或方向相反。
    if (overtakeNetLaneChanges == 0 && !overtakeReturn.needReturn) {
        // 本来就没有超车欠账，位置变了也无需处理；但**必须记一条**，
        // 否则"人工变道后系统不知道位置变了"这种情况在日志里完全看不见。
        val msg = "${nowTimeStr()} 车道位置变化(${last}→${lane}, delta=$delta)，当前无超车欠账(人工/领航变道)"
        Log.d("OvertakeRet", msg)
        showLaneDebug(msg)
        return
    }

    resetOvertakeReturn("检测到非超车引起的车道变化(${last}→${lane}, delta=$delta)")
}

/**
 * 每个控制周期更新一次返回状态。
 * 返回方向 = 净变道数的反方向：净>0（往左超的）→ 往右返回。
 */
fun MainActivity.updateOvertakeReturnState(now: Long) {
    val rs = overtakeReturn

    // 1) 是否还需要返回
    val need = overtakeNetLaneChanges != 0
    rs.needReturn = need
    if (!need) {
        if (rs.returning || rs.returnReady) resetOvertakeReturn("已回到原车道")
        rs.progress = 0
        return
    }

    // 1.5) 离开高速 / 关闭超车开关 / 领航接管 → 立即放弃返回，
    //      否则会一直惦记着往回变道（例如刚下高速匝道时非常危险）
    if (!bHighWay || !app_overtake) {
        resetOvertakeReturn(if (!bHighWay) "已离开高速" else "超车开关已关闭")
        return
    }
    if (!webReturnToLane) {
        resetOvertakeReturn("网页已关闭返回原车道")
        return
    }
    if (py_overtake_disable && py_overtake_disable_reason != OVERTAKE_TAKEOVER_REASON) {
        resetOvertakeReturn("领航正在控制变道(${py_overtake_disable_reason})")
        return
    }

    // 2) 超时放弃（Python 版是 60 秒）
    if (rs.timeoutStart == 0L) rs.timeoutStart = now
    if (now - rs.timeoutStart > OVERTAKE_RETURN_TIMEOUT_MS) {
        resetOvertakeReturn("等待返回超过${OVERTAKE_RETURN_TIMEOUT_MS / 1000}秒，放弃返回")
        return
    }

    // 2.5) 刚变完道先稳定行驶一段，不允许立刻往回变（连续两次变道后车无法预判）
    if (now - rs.timeoutStart < OVERTAKE_RETURN_MIN_HOLD_MS) {
        rs.returnReady = false
        rs.reason = "刚完成变道，稳定行驶${(OVERTAKE_RETURN_MIN_HOLD_MS - (now - rs.timeoutStart)) / 1000}秒后再返回"
        rs.progress = 5
        return
    }

    // 3) 被超车辆就在"返回方向"那一侧：往左超的，被超的车在右边
    val targetSide = if (overtakeNetLaneChanges > 0) LaneChangeAction.RIGHT else LaneChangeAction.LEFT
    rs.targetSide = targetSide
    val tracker = OvertakeTrackingCenter.sideOf(targetSide)?.let { OvertakeTrackingCenter.tracker(it) }
    val targetState = tracker

    // 4) 判断是否已具备返回条件
    if (targetState == null) {
        rs.reason = "跟踪数据不可用"
        rs.progress = 10
        return
    }

    if (!rs.trackingTarget) {
        // 还没锁定目标：15 秒内没看到车，认为被超的那条车道已经空了
        if (now - rs.timeoutStart > OVERTAKE_RETURN_TARGET_WAIT_MS) {
            rs.targetLost = true
            rs.returnReady = true
            rs.reason = "${if (targetSide == LaneChangeAction.RIGHT) "右" else "左"}侧" +
                    "${OVERTAKE_RETURN_TARGET_WAIT_MS / 1000}秒未检测到目标车辆，车道已空"
        } else if (targetState.hasVehicle) {
            rs.trackingTarget = true
            rs.targetDisappearStart = 0L
            rs.reason = "已锁定${if (targetSide == LaneChangeAction.RIGHT) "右" else "左"}侧目标车辆"
        } else {
            rs.reason = "检测${if (targetSide == LaneChangeAction.RIGHT) "右" else "左"}侧目标车辆(" +
                    "${(OVERTAKE_RETURN_TARGET_WAIT_MS - (now - rs.timeoutStart)) / 1000}秒)"
        }
    } else {
        when {
            targetState.hasOvertaken && targetState.overtakeConfidence >= OVERTAKE_RETURN_MIN_CONF -> {
                rs.overtakingComplete = true
                rs.returnReady = true
                rs.reason = "已超越${if (targetSide == LaneChangeAction.RIGHT) "右" else "左"}侧车辆"
            }
            targetState.isReliablyClear -> {
                rs.overtakingComplete = true
                rs.returnReady = true
                rs.reason = "${if (targetSide == LaneChangeAction.RIGHT) "右" else "左"}侧车道已确认畅通"
            }
            (targetState.rearDist ?: 0f) > 10f -> {
                // 目标已在身后 10m 以外（rearDist 为正数=后方距离）
                rs.overtakingComplete = true
                rs.returnReady = true
                rs.reason = "目标车辆已在后方${"%.0f".format(targetState.rearDist ?: 0f)}m"
            }
            targetState.hasVehicle -> {
                rs.targetDisappearStart = 0L
                rs.reason = "仍在超越过程中"
            }
            else -> {
                // 目标消失：需要连续消失一段时间 + 该侧盲区为空
                if (rs.targetDisappearStart == 0L) rs.targetDisappearStart = now
                val blindClear = LaneChangeSafetyCheck(targetSide) == 0
                if (now - rs.targetDisappearStart > OVERTAKE_RETURN_DISAPPEAR_MS && blindClear) {
                    rs.targetLost = true
                    rs.overtakingComplete = true
                    rs.returnReady = true
                    rs.reason = "目标消失${(now - rs.targetDisappearStart) / 1000}秒，确认已超越"
                } else {
                    rs.reason = "目标暂时消失，等待确认"
                }
            }
        }
    }

    // 5) 进度（仅显示用）
    var p = 0
    if (rs.trackingTarget) p += 20
    if (rs.overtakingComplete) p += 40 else if (rs.targetLost) p += 30
    if (rs.returnReady) p += 30
    p += (((now - rs.timeoutStart).toFloat() / 3000f).coerceAtMost(20f)).toInt()
    rs.progress = p.coerceIn(0, 100)
}

/**
 * 具备返回条件时执行返回变道。
 * 注意：返回方向的变道会被"反向变道冷却"(OVERTAKE_REVERSE_COOLDOWN)拦住，
 * 所以在返回期间用 overtakeReturnActive 放行（见 evaluateOvertakeSide 步骤0）。
 */
fun MainActivity.tryReturnToOriginLane(now: Long): Boolean {
    val rs = overtakeReturn
    if (!overtakeReturnEnabled()) return false
    val dir = if (overtakeNetLaneChanges > 0) LaneChangeAction.RIGHT else LaneChangeAction.LEFT
    // 修复返回死锁：首次调用 doOvertakeAction 时仅播报语音进入准备窗（overtakeCmdSent 仍为 false），
    // 若下一周期因 rs.returning == true 直接 return false，会永远卡死直到 60s 超时。
    // 这里在 rs.returning 且尚未真正发出命令时继续驱动 doOvertakeAction，并实时复检安全门。
    if (rs.returning) {
        if (!overtakeCmdSent && !overtakeActionPause) {
            if (!opStateManager.state.engaged || LaneChangeSafetyCheck(dir) < 0) {
                onReturnActionFinished(false, now)
                return false
            }
            doOvertakeAction(dir)
            return true
        }
        return false
    }
    if (!rs.returnReady) return false
    if (overtakeCmdSent || overtakeActionPause) return false

    val s = opStateManager.state

    // 基础条件与超车一致：OP 定速 + 不在领航接管中
    if (!s.engaged) return false

    // 硬门1：盲区/实线/激光时距，与超车完全相同
    val safe = LaneChangeSafetyCheck(dir)
    if (safe < 0) {
        rs.reason = "返回方向不安全(code=$safe)，继续等待"
        return false
    }

    // 硬门2：与超车同一套完整侧评估（车道是否存在/车道宽度/侧后方净空/侧前方距离）
    //   原来只查 LaneChangeSafetyCheck，会漏掉"侧后方净空不足"和"侧前方有近车"，
    //   返回本质上也是一次变道，安全强度不能低于超车。
    val sideEval = evaluateOvertakeSide(dir)
    if (!sideEval.safe) {
        rs.reason = "返回方向未通过完整侧评估(${sideEval.reason})，继续等待"
        return false
    }

    // 软判：跟踪中心确认该侧可以进（侧后方已超越 且 侧前方畅通）
    val side = OvertakeTrackingCenter.sideOf(dir)?.let { OvertakeTrackingCenter.tracker(it) }
    if (side != null && side.hasVehicle && !side.hasOvertaken && !side.isReliablyClear) {
        rs.reason = "返回方向仍有车辆且未超越，继续等待"
        return false
    }

    // 导航车道校验：目标车道若是禁行车道则不返回
    val navAction = decideOvertakeLane(vLaneResult, navLane, dir, bHighWay, road_median).second
    if (navAction != dir) {
        rs.reason = "导航车道不允许向${if (dir == LaneChangeAction.LEFT) "左" else "右"}返回"
        return false
    }

    val msg = "${nowTimeStr()} 返回原车道(${if (dir == LaneChangeAction.LEFT) "左" else "右"})：${rs.reason}"
    Log.d("OvertakeRet", msg)
    showLaneDebug(msg)
    logOvertakeStage("返回原车道", "返回原车道（${if (dir == LaneChangeAction.LEFT) "向左" else "向右"}）", rs.reason)

    rs.returning = true
    rs.returnStartTime = now
    // doOvertakeAction 内部会先播报语音再延时发命令（非阻塞）
    doOvertakeAction(dir)
    return true
}

/** 返回动作是否正在进行（用于放行反向变道冷却） */
fun MainActivity.overtakeReturnActive(): Boolean {
    val rs = overtakeReturn
    return rs.returning || (rs.returnReady && rs.needReturn)
}

/** 返回变道命令超时/被干预时的收尾 */
fun MainActivity.onReturnActionFinished(success: Boolean, now: Long = System.currentTimeMillis()) {
    val rs = overtakeReturn
    if (!rs.returning) return
    rs.returning = false
    rs.returnReady = false
    rs.trackingTarget = false
    rs.overtakingComplete = false
    rs.targetDisappearStart = 0L
    rs.timeoutStart = now   // 重新计时，等待下一次机会
    if (!success) {
        rs.reason = "返回变道未成功，重新等待条件"
    }
}
