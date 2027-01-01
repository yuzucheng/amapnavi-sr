package com.carrot.amapnavi

import android.util.Log
import org.json.JSONObject

/* =========================================================
 * 变道控制模块（导航变道 / 转向）
 * 说明：本文件中的函数均为 MainActivity 的扩展函数，
 *       变道相关的状态与定时常量定义在 MainActivity.kt 中。
 * ========================================================= */

// -----------------------------
// 侧向安全去抖(迟滞)
// -----------------------------
// 传感器存在抖动：毫米波盲区、激光雷达盲区、CP 车道实线信号、视觉线型，
// 都会在"有车/无车""实线/虚线"之间跳变。原来安全门每个控制周期独立判定，
// 抖动时约有一半的帧是"安全"的，只要二次确认恰好落在安全帧就下发变道命令，
// 表现为"实线有时也变道""雷达/激光雷达不稳定也会变道"。
// 这里改为：判"不安全"立即生效；判"安全"需连续 safeConfirmFrames 帧才恢复。
// 侧向安全去抖的确认帧数(约 = 帧数 × 100ms)。做成变量，便于车上实时调：
//   调大 = 更保守(更少误放行，但变道反应变慢)；调小 = 更灵敏(抖动时可能误放行)。
//   调试后门可热改：--es cmd set --es key safe_confirm_frames --es val 3
var safeConfirmFrames = 5          // 超车：默认约 0.5s(控制周期 100ms)
var safeConfirmFramesNavi = 2      // 导航：约 0.2s(要进匝道/切高速，不能等太久)
private const val SAFETY_TICK_MS = 100L

// 变道用途：决定安全门的严格度
//   OVERTAKE = 超车变道。错过只是少超一次，代价小 → 判据从严(fail-safe)
//   NAVI     = 导航变道(靠边/进匝道/切换高速)。错过路口要绕行甚至走错高速，代价大 → 判据从宽
// 两者共用一个安全门，但"判据不可用"这类保守拦截只对超车生效
enum class LaneChangePurpose { OVERTAKE, NAVI }

private val sideSafeStreak = HashMap<String, Int>()
private val sideBlockCode = HashMap<String, Int>()
private var lastSafetyTickTime = 0L

private fun debounceKey(purpose: LaneChangePurpose, dir: LaneChangeAction) =
    purpose.name + "_" + dir.name

// 复位侧向安全去抖状态(场景切换 / 调试复位时调用)
fun resetSideSafetyDebounce() {
    sideSafeStreak.clear()
    sideBlockCode.clear()
    lastSafetyTickTime = 0L
}

// 带去抖的安全门入口：同一控制周期内多次调用不会重复推进计数
fun MainActivity.LaneChangeSafetyCheck(
    action: LaneChangeAction,
    purpose: LaneChangePurpose = LaneChangePurpose.OVERTAKE
): Int {
    // 手写版兼容模式：不做侧向去抖，直接用原始判据(9-13 版是判安全立即放行)
    if (safety_legacy_mode) return LaneChangeSafetyCheckRaw(action, purpose)

    val now = System.currentTimeMillis()
    if (now - lastSafetyTickTime >= SAFETY_TICK_MS) {
        lastSafetyTickTime = now
        for (p in LaneChangePurpose.values()) {
            for (dir in arrayOf(LaneChangeAction.LEFT, LaneChangeAction.RIGHT)) {
                val k = debounceKey(p, dir)
                val raw = LaneChangeSafetyCheckRaw(dir, p)
                if (raw < 0) {                    // 不安全：立即生效
                    sideSafeStreak[k] = 0
                    sideBlockCode[k] = raw
                } else {                          // 安全：连续若干帧才恢复
                    val n = (sideSafeStreak[k] ?: 0) + 1
                    sideSafeStreak[k] = n
                    val need = if (p == LaneChangePurpose.NAVI) safeConfirmFramesNavi else safeConfirmFrames
                    if (n >= need) sideBlockCode[k] = 0
                }
            }
        }
    }
    // 转弯动作只查侧前盲区，不做去抖
    return sideBlockCode[debounceKey(purpose, action)] ?: LaneChangeSafetyCheckRaw(action, purpose)
}

// 车道线判据的三态结果
//   SOLID   = 确定实线(CP 判实线 或 App 视觉判实线)
//   CLEAR   = 确定非实线(至少一路明确给出"不是实线")
//   UNKNOWN = 两路都没有给出有效判断(视觉检测停摆 且 CP 未下发车道线判据)
enum class LaneLineJudgement { SOLID, CLEAR, UNKNOWN }

// 变道安全门返回码补充：
//   -128 车道线判据不可用(看不到线 ≠ 可以变道)，按 fail-safe 禁止变道
const val LANE_BLOCK_UNKNOWN = -128

// CP 车道实线信号的有效期：超过该时长没收到，视为 CP 没有在提供线型判据
private const val BLIND_LANE_FRESH_MS = 1500L

// Prepare 期间保持变道请求的重发间隔(ms)：CP 侧只有 atc 请求持续存在才会推进到 Starting，
//   请求一消失就立刻退回 Off(见 Overtake 模块同名常量说明)
private const val LANE_PRE_KEEPALIVE_MS = 250L

// 该侧车道线判据：CP 车道实线信号 与 App 视觉线型 取或(保守)，并识别"判据不可用"
//
//   许可权划分(重要)：CP 侧信号只能"否决"(判实线时阻止变道)，不能"许可"。
//   原因：无法区分"CP 确认该侧不是实线"和"CP 没有车道线判据、字段恰好为 false"。
//         若把 CP 的 false 当成许可，一旦本机视觉检测停摆(相机断流/推理掉帧)，
//         实线拦截会整体失效并静默放行 —— 这正是"实线有时也变道"的隐患之一。
fun laneLineJudgement(
    left: Boolean,
    purpose: LaneChangePurpose = LaneChangePurpose.OVERTAKE
): LaneLineJudgement {
    val s = opStateManager.state
    val cpSolid = if (left) s.blind_lane_l else s.blind_lane_r
    val cpFresh = (System.currentTimeMillis() - s.blindLaneTs) < BLIND_LANE_FRESH_MS
    val appType = if (left) left_lane_type else right_lane_type
    // 关键区分："视觉检测是否在跑" 与 "这一帧有没有得出线型结论" 是两件事。
    //   appRunning=true 且 appType<0 只表示这一帧没识别出线型(线不清晰/虚线/噪声)，
    //   在实车上是常态，绝不能当成"判据不可用"，否则会大范围拦掉变道
    //   (曾造成"以前好用的领航突然不好用")。
    val appRunning = laneTypeDetectValid()
    val appValid = appRunning && appType >= 0

    // 任一来源判实线 → 实线
    if ((cpFresh && cpSolid) || (appValid && appType == 1)) return LaneLineJudgement.SOLID
    // 本机视觉明确给出"非实线" → 许可
    if (appValid) return LaneLineJudgement.CLEAR
    // 检测在跑、只是没得出线型结论 → 按"未识别出实线"处理(不放行也不拦)
    if (appRunning) return LaneLineJudgement.CLEAR
    // 导航变道：不能因为"线型判据不可用"就错过路口/错过高速出口
    //   (代价: 走错路绕行；超车错过只是少超一次) → 导航一律不因判据不可用而拦
    if (purpose == LaneChangePurpose.NAVI) return LaneLineJudgement.CLEAR
    // 到这里才是真的"判据不可用"(检测关/掉帧/长时间无结果)，仅超车从严：
    //   lane_unknown_block=true(默认)：fail-safe 禁止变道
    //   lane_unknown_block=false：按"未知=不拦"处理，可车上热调
    if (!lane_unknown_block) return LaneLineJudgement.CLEAR
    return LaneLineJudgement.UNKNOWN
}

fun MainActivity.showLaneDebug(msg: String) {
    // 显示在 UI 上的日志
    setRawLogVisible(true)
    updateRawLog(msg, true)

    // 关键事件落盘(靠边意图/播报/阻止变道/命令下发等)，由行车日志开关统一控制
    //   原实现只在 app_log=true 时才写文件(见 updateRawLog)，而 app_log 默认关闭，
    //   导致"不开电脑跑车"回来没有任何决策记录(只剩 RadarCards)。
    //   这里改由 drive_log_en(设置页"行车日志(调试用)"，默认开)控制。
    if (drive_log_en) AppLogger.log(this, "LaneDebug", msg)
}

// -----------------------------
// 实线判据"临匝道放宽"判定(见 NavRuntimeState.solid_relax_en 说明)
//   仅对导航变道(NAVI)生效；超车(OVERTAKE)保持严格。
//   放宽只解除"实线"这一条，盲区/激光/雷达判据照常。
// -----------------------------
fun MainActivity.solidLineRelaxed(action: LaneChangeAction, purpose: LaneChangePurpose): Boolean {
    if (!solid_relax_en) return false
    if (purpose != LaneChangePurpose.NAVI) return false
    // 方向必须与导航当前要求一致(避免自由变道也借道)
    if (laneChangeEdge != action) return false

    val dist = opStateManager.state.xTurnDist
    // ① 已进入"放宽窗口"：进匝道距离(fork_dist_h/l) + 偏移量(solid_relax_offset_h/l)
    //    以进匝道距离为基准做偏移 —— 该距离随道路类型/用户设置变化，偏移量能自动跟随。
    //    窗口内同时解除：实线判据 / 激光盲区 / "车辆已靠边"抑制(三者同源)。
    val offset = if (bHighWay) solid_relax_offset_h else solid_relax_offset_l
    if (offset > 0) {
        val forkDist = if (bHighWay) fork_dist_h else fork_dist_l
        val relaxDist = (forkDist + offset).toFloat()
        if (dist <= relaxDist) return true
    }

    // ② 连续岔路：当前与下一步引导都是岔路(鱼骨线最易被误判成实线的路口)
    return isForkChain()
}

// -----------------------------
// 向 CP 发布的线型值(单一计算点)
//   App 自身的识别结果(left_lane_type/right_lane_type)保持不变——"实线就是实线"，
//   只在"发布给 CP"这个出口放宽：导航要求该侧靠边且放宽成立时，实线按虚线(0)发。
//   判据与安全门的实线豁免共用 solidLineRelaxed，保证两侧同源(不会一边放一边拦)。
// -----------------------------
fun MainActivity.calcPublishLaneType(): Pair<Int, Int> {
    // 实线结果发布开关(通用设置页，默认开)：关掉时一律对外报"未知"(-1)，
    //   CP 侧 solid_line_blind() 就不会把 App 的实线判断当作拦变道依据。
    //   放在这里做是为了让 sendLaneType() 与 publishLaneTypeIfChanged() 用的是同一份值，
    //   否则后者比较 lastPubLane* 会永远不相等，导致每帧重复补发。
    if (!lane_type_publish_en) return -1 to -1
    var l = left_lane_type
    var r = right_lane_type
    if (l >= 1 && solidLineRelaxed(LaneChangeAction.LEFT, LaneChangePurpose.NAVI)) l = 0
    if (r >= 1 && solidLineRelaxed(LaneChangeAction.RIGHT, LaneChangePurpose.NAVI)) r = 0
    return l to r
}

// -----------------------------
// 临匝道"临时屏蔽激光盲区"：该方向是否生效
//   条件与实线放宽 solidLineRelaxed 完全同源(临匝道窗口 / 连续岔路 + 方向与导航一致)。
//   目的(实车)：激光雷达极易把匝道护栏、匝道墙、导流设施当成侧方障碍，
//   在"导航明确要求变道、必须走"的匝道口把车拦住。
//   生效期间由 App 通过 lane 报文通知 CP，把归一化盲区里的**激光来源**
//   (侧方/前角/后角/车身)一并屏蔽，只保留"摄像头盲区"与"原车前雷达前侧"。
//   恢复：条件一旦不成立即发 0(≤100ms，见 publishLaneTypeIfChanged)；
//        App 停发 lane 报文时由 CP 侧 3s 超时兜底自动恢复。
// -----------------------------
fun MainActivity.lidarSuppressRelaxed(action: LaneChangeAction,
                                      purpose: LaneChangePurpose = LaneChangePurpose.NAVI): Boolean =
        solidLineRelaxed(action, purpose)

// 当前要发给 CP 的激光屏蔽标志(左/右)
fun MainActivity.calcLidarSuppress(): Pair<Boolean, Boolean> =
        lidarSuppressRelaxed(LaneChangeAction.LEFT) to lidarSuppressRelaxed(LaneChangeAction.RIGHT)

// -----------------------------
// 放宽状态变化时立即补发线型(不等视觉帧)
//   背景(实车 2026-09-28 18:37 高速出口)：安全门先放行并下发命令，而线型只在
//   视觉帧(sendLaneResultFlag，约 250ms 一次)才发布 → CP 手里仍是"实线"，
//   命令停在 Prepare 直至超时(当日连续 8 次)。
//   决策循环(100ms)里比对"将要发布的值"，一变就立刻补发一帧；
//   正常发布通道(视觉帧 / 停发递减)保持不变。
// -----------------------------
fun MainActivity.publishLaneTypeIfChanged() {
    val svc = keepAliveService ?: return
    val (l, r) = calcPublishLaneType()
    val (supL, supR) = calcLidarSuppress()
    if (l == lastPubLaneL && r == lastPubLaneR && supL == lastPubSupL && supR == lastPubSupR) return
    // 线型或激光屏蔽标志任一变化(典型：刚进入/刚离开匝道放宽窗口) → 立即发一帧
    svc.sendLaneType(left_lane_type, right_lane_type)
}

// -----------------------------
// 语音提示后等待多久才下发命令
//   导航要求的靠边/进匝道/转弯(edgeAction != KEEP)时时间紧 —— 必须在路口前来得及变道，
//   所以用更短的等待(navi_edge_speak_delay_ms)，普通变道沿用原值。
//   注：navi_speak_first=false 时本来就不等(见调用点)。
// -----------------------------
fun MainActivity.laneSpeakDelayFor(action: LaneChangeAction, edgeAction: LaneChangeAction): Long {
    val base = when {
        edgeAction != LaneChangeAction.KEEP -> navi_edge_speak_delay_ms
        action == LaneChangeAction.LEFT_TURN || action == LaneChangeAction.RIGHT_TURN -> LANE_TURN_DELAY
        else -> LANE_CHANGE_SPEAK_DELAY
    }
    return when (nav_mode) {
        3 -> base
        2 -> base * 3 / 2
        else -> base / 2
    }
}

// 连续岔路判定：当前引导是岔路，且下一步引导也是岔路、距离不超过 fork_chain_dist_m
fun MainActivity.isForkChain(): Boolean {
    val cur = opStateManager.state.xTurnInfo
    if (cur != TurnInfo_ForkLeft && cur != TurnInfo_ForkRight) return false
    val next = try {
        convert_x_tbt_type(naviState.nTBTTurnTypeNext ?: -1)
    } catch (e: Exception) {
        -1
    }
    if (next != TurnInfo_ForkLeft && next != TurnInfo_ForkRight) return false
    val d = naviState.nTBTDistNext ?: return false
    return d in 1..fork_chain_dist_m
}

/* =========================================================
 * CP 变道命令协议映射
 *
 * CP 侧真正生效的遥控变道接口是 carrot_man 的 UDP 7706：
 *   carrot_man_thread 收到报文 → CarrotServ.update()
 *     → carrotCmd / carrotArg → 发布 carrotMan 消息
 *       → desire_helper._update_atc_blinker() → LaneChangeState.preLaneChange
 * 其中只识别 carrotCmd == "LANECHANGE"，carrotArg = "LEFT"/"RIGHT"。
 *
 * 旧的 {"index","cmd","arg"} 是发到 amapnavi(4211) 的，amapnavi 只把它存进
 * shared_data.remote_cmd/remote_arg，CP 侧没有任何消费者（等于没接线），
 * 因此这里统一改发 7706，直接用 carrot_serv 的现成协议。
 * ========================================================= */
private fun laneCmdToCarrotCmd(cmd: String): String = when (cmd) {
    // 超车变道在 CP 侧同样是走变道控制
    "OVERTAKE" -> "LANECHANGE"
    // 路口转弯在 CP 侧也是走变道控制（转弯意图由 CP 自己按导航 TBT 推算 atcType）
    "TURN" -> "LANECHANGE"
    else -> cmd
}

//发送变道json命令（发往 carrot_serv / carrotMan，UDP 7706）
fun MainActivity.sendLaneCmd(index: Int, cmd: String, arg: String) {
    val json = JSONObject() //组JSON
    // CP 用 carrotIndex 与上一条命令比较判断是否为新命令，重发时会递增，值相同时会被去重
    json.put("carrotIndex", index)
    json.put("carrotCmd", laneCmdToCarrotCmd(cmd)) //LANECHANGE
    json.put("carrotArg", arg) //LEFT/RIGHT
    val jsonStr = json.toString()
    cmUdpServiceSend(jsonStr, port = carrotManOpPort)
    // 运行时自检：同一条命令被重复下发(并发/误重发)时告警
    srLaneRequest = nowTimeStr()+" "+cmd+" "+arg
    HealthMonitor.onCmdSent(index, cmd, arg)
}

fun MainActivity.sendLaneCancelCmd() {
    val idx = nextLaneCmdIndex()
    sendLaneCmd(idx, "LANECHANGE", "CANCEL")
    SendBlinkerControl(LaneChangeAction.KEEP)
}

/**
 * 判断 C3 原生 atcType 是否正在执行与 App 请求方向相反的转向/分叉动作，避免双脑反向抢控。
 */
fun MainActivity.c3AtcConflictsWith(action: LaneChangeAction): Boolean {
    val t = opStateManager.state.atc_type.lowercase()
    if (t.isBlank() || t == "none" || t.contains("prepare") || t.contains("canceled") || t.contains("straight")) {
        return false
    }
    val c3WantsLeft = t.contains("left")
    val c3WantsRight = t.contains("right")
    return (action == LaneChangeAction.RIGHT && c3WantsLeft) ||
        (action == LaneChangeAction.LEFT && c3WantsRight)
}

fun MainActivity.sendBlinkerCtrlComm(index: Int, ctrl: String, state: String) {
    val json = JSONObject() //组JSON
    json.put("ctrlid", index)
    json.put("ctrl", ctrl) //blinker
    json.put("state", state) //LEFT/RIGHT
    val jsonStr = json.toString()
    cmUdpServiceSend(jsonStr, port = naviOpPort)
    srLightRequest = nowTimeStr()+" 打灯 "+state
}

fun MainActivity.sendLaneActionCmd(action: LaneChangeAction) {
    val dir = if (action == LaneChangeAction.LEFT || action == LaneChangeAction.LEFT_TURN) "LEFT" else "RIGHT"

    // 序号统一从全局递增源取，避免与超车链路撞号(见 nextLaneCmdIndex 注释)
    laneChangeCmdIndex = nextLaneCmdIndex()

    val nowTime = nowTimeStr()
    var msg = ""
    if (action == LaneChangeAction.LEFT || action == LaneChangeAction.RIGHT) {
        //if(nav_mode >= 2) {
        //    sendLaneCmd(laneChangeCmdIndex, "OVERTAKE", dir)
        //}else{
            sendLaneCmd(laneChangeCmdIndex, "LANECHANGE", dir)
        //}
        msg = "${nowTime} 发送变道命令: index=$laneChangeCmdIndex, 方向=$dir"
    }else{
        // 转弯打灯：CP 侧没有"转弯"命令(见 laneCmdToCarrotCmd，TURN 会被当成变道执行)，
        //   这里只打转向灯，不下发任何变道/转弯命令。
        SendBlinkerControl(action)
        msg = "${nowTime} 转弯打灯: 方向=$dir"
    }

    Log.d("LaneCmd", msg)
    showLaneDebug(msg)
}

/* =========================================================
 * 激光雷达侧向安全判定（App 侧自算，与 CP 侧同一口径）
 *
 * CP 下发的四角距离/相对速度之外，App 自己也做一遍判定：
 *
 *   危险 = 外推距离 < 危险距离  或  当前距离 < 危险距离  或  TTC < 阈值
 *   外推距离 = |d| - 接近速度 × 安全时距（相对速度时距）
 *   危险距离 = 绝对速度时距：正值 = 基准速度 × 时距；负值 = 绝对值(m)
 *   基准速度 = 前方 本车速度 / 后方 对方速度(vEgo + vrel)
 *
 * 只在对应侧激光雷达在线时启用（离线时无法确认侧后方，仍只依赖原车标志）。
 * ========================================================= */
object LidarSideSafety {
    const val TTC_LIMIT_S = 2.5f        // 碰撞时间下限
    const val MIN_CLEARANCE_M = 4.0f    // 最小净空兜底
    const val FRONT_DIST_TIME_S = -5f   // 前方：负值=绝对 5m（兜底）
    const val REAR_DIST_TIME_S = -10f   // 后方：负值=绝对 10m（兜底）
    const val FRONT_VREL_TIME_S = 4.0f  // 前方安全时距（相对速度 × 4s）
    const val REAR_VREL_TIME_S = 4.0f   // 后方安全时距
    const val RELEASE_MARGIN = 1.4f     // 迟滞：已判危险时要退到 危险距离×该值 才清除
    const val LATERAL_MAX_M = 5.5f      // 横向口径：超过该值的目标视为路外，不参与判定
}

// 迟滞锁存：key = "L-front"/"L-rear"/"R-front"/"R-rear"（与 CP 侧的 latch 同口径，
// 避免距离在阈值附近抖动时卡片来回闪）
private val lidarHazardLatch = mutableMapOf<String, Boolean>()

// 横向超出判定区域(路外)的目标不参与判定（CP 侧按侧面车道宽屏蔽，App 侧用固定上限兜底）
private fun lateralOutOfRange(xrelMm: Int?): Boolean {
    if (xrelMm == null) return false
    return kotlin.math.abs(xrelMm) / 1000f > LidarSideSafety.LATERAL_MAX_M
}

// 该侧激光盲区是否成立：只看侧方(lidar_lblind / lidar_rblind)
//   注：2026-09-27 曾尝试"前角/后角也参与 + 横向/纵向过滤"，已废弃：
//   该过滤依据"drel==0 表示无效/路侧结构"不成立 —— 纵向≈0 且横向≈相邻车道中心
//   更可能是**并排行驶的车**(最危险的变道场景)，过滤掉会造成漏拦。
//   而且 9-13 手写版的激光判据本来就只有侧方 lidar_lblind，不含前后角。
//   若以后还要区分"路沿 vs 并排车"，须先用实车数据验证(路沿的可靠特征是
//   横向长期恒定 且 与视觉路沿距离 edge_dist 重合)，不要用 drel==0 近似。
fun MainActivity.lidarSideBlind(action: LaneChangeAction): Boolean {
    val s = opStateManager.state
    val left = action == LaneChangeAction.LEFT
    return if (left) s.lidar_lblind else s.lidar_rblind
}

// 单个侧向目标是否危险：dM>0 前方 / dM<0 后方；vRelKmh = 目标速度 - 本车速度
fun lidarTargetRisky(dM: Float, vRelKmh: Int?, vEgoMs: Float,
                     distTimeS: Float, vRelTimeS: Float,
                     latch: Boolean = false): Boolean {
    if (dM == 0f) return false
    val vRel = (vRelKmh ?: 0).toFloat() / 3.6f
    val basis = if (dM > 0f) vEgoMs else maxOf(0f, vEgoMs + vRel)
    val dangerRaw = if (distTimeS > 0f) {
        maxOf(basis * distTimeS, LidarSideSafety.MIN_CLEARANCE_M)
    } else {
        maxOf(kotlin.math.abs(distTimeS), LidarSideSafety.MIN_CLEARANCE_M)
    }
    // 迟滞：已判危险时放宽清除条件（与 CP 侧一致）
    val dangerDist = if (latch) dangerRaw * LidarSideSafety.RELEASE_MARGIN else dangerRaw
    val closing = if (dM > 0f) maxOf(-vRel, 0f) else maxOf(vRel, 0f)
    val dAbs = kotlin.math.abs(dM)
    val future = maxOf(0f, dAbs - closing * vRelTimeS)
    val ttcRisky = closing > 0.05f && dAbs / closing < LidarSideSafety.TTC_LIMIT_S
    return future < dangerDist || dAbs < dangerDist || ttcRisky
}

// 激光雷达自算的该侧危险（激光不在线 / 无目标 / 安全 → null）
fun MainActivity.lidarSideHazard(action: LaneChangeAction): BlockCause? {
    val s = opStateManager.state
    val left = action == LaneChangeAction.LEFT
    if (!app_lidar_self_check) return null                   // 设置里关掉了自算判据
    if (!(if (left) s.lidar_l else s.lidar_r)) return null   // 激光离线：交给原车标志
    val vEgoMs = (s.vEgo ?: 0).toFloat() / 3.6f

    val key = if (left) "L" else "R"

    // 前方：激光前角（横向超出路外范围的目标不参与判定）
    val fd = (if (left) s.lf_drel else s.rf_drel)?.takeIf { it > 0 }?.let { it / 1000f }
    val fWide = lateralOutOfRange(if (left) s.lf_xrel else s.rf_xrel)
    if (fd != null && !fWide) {
        val risky = lidarTargetRisky(fd, if (left) s.lf_vrel else s.rf_vrel, vEgoMs,
            frontDistTime(), frontVrelTime(), lidarHazardLatch[key + "-front"] == true)
        lidarHazardLatch[key + "-front"] = risky
        if (risky) return BlockCause(-32, "侧前危险·激光${"%.1f".format(fd)}m")
    } else {
        lidarHazardLatch[key + "-front"] = false
    }

    // 后方：激光后角（drel<0 表示在后方）
    val rd = (if (left) s.lb_drel else s.rb_drel)?.takeIf { it < 0 }?.let { -it / 1000f }
    val rWide = lateralOutOfRange(if (left) s.lb_xrel else s.rb_xrel)
    if (rd != null && !rWide) {
        val risky = lidarTargetRisky(-rd, if (left) s.lb_vrel else s.rb_vrel, vEgoMs,
            rearDistTime(), rearVrelTime(), lidarHazardLatch[key + "-rear"] == true)
        lidarHazardLatch[key + "-rear"] = risky
        if (risky) return BlockCause(-64, "侧后逼近·激光${"%.1f".format(rd)}m")
    } else {
        lidarHazardLatch[key + "-rear"] = false
    }
    return null
}

// 阈值：优先用 CP 下发的(与 CP 同源，只在一处调参)，关掉"阈值跟随CP"则用超车参数页里
// 用户自己选的口径：固定距离(m，用负值表示绝对距离) 或 绝对速度时距(s，正值)
private fun MainActivity.frontDistTime(): Float =
    if (!app_thresh_follow_cp) localFrontDistTime()
    else opStateManager.state.lidar_front_vdist_time?.let { it / 10f } ?: localFrontDistTime()

private fun MainActivity.rearDistTime(): Float =
    if (!app_thresh_follow_cp) localRearDistTime()
    else opStateManager.state.lidar_behind_vdist_time?.let { it / 10f } ?: localRearDistTime()

// 本地口径：时距模式返回正秒数(速度×秒)，固定距离模式返回负米数(绝对值=距离)
private fun MainActivity.localFrontDistTime(): Float =
    if (lidar_front_dist_mode == 1) lidar_front_time_s else -lidar_front_dist_m

private fun MainActivity.localRearDistTime(): Float =
    if (lidar_rear_dist_mode == 1) lidar_rear_time_s else -lidar_rear_dist_m

// 相对速度时距(s)：外推用(危险距离 = |d| - 接近速度 × 时距)；关掉"阈值跟随CP"用自己设的值
private fun MainActivity.frontVrelTime(): Float =
    if (!app_thresh_follow_cp) lidar_front_vrel_time_s
    else opStateManager.state.lidar_front_vrel_time?.let { it / 10f } ?: lidar_front_vrel_time_s

private fun MainActivity.rearVrelTime(): Float =
    if (!app_thresh_follow_cp) lidar_rear_vrel_time_s
    else opStateManager.state.lidar_behind_vrel_time?.let { it / 10f } ?: lidar_rear_vrel_time_s

// 某一个激光角是否危险（仅供卡片着色查询，不改迟滞状态：
//  迟滞锁存由 lidarSideHazard() 在算"该侧禁止原因"时统一更新）
fun MainActivity.lidarCornerRisky(left: Boolean, front: Boolean): Boolean {
    val s = opStateManager.state
    if (!app_lidar_self_check) return false                     // 设置里关掉了自算判据
    if (!(if (left) s.lidar_l else s.lidar_r)) return false     // 激光离线：不自算
    val vEgoMs = (s.vEgo ?: 0).toFloat() / 3.6f
    val drel = if (left) (if (front) s.lf_drel else s.lb_drel)
               else (if (front) s.rf_drel else s.rb_drel)
    val xrel = if (left) (if (front) s.lf_xrel else s.lb_xrel)
               else (if (front) s.rf_xrel else s.rb_xrel)
    val vrel = if (left) (if (front) s.lf_vrel else s.lb_vrel)
               else (if (front) s.rf_vrel else s.rb_vrel)
    if (drel == null || lateralOutOfRange(xrel)) return false
    val key = (if (left) "L" else "R") + (if (front) "-front" else "-rear")
    return if (front) {
        val d = drel.takeIf { it > 0 }?.let { it / 1000f } ?: return false
        lidarTargetRisky(d, vrel, vEgoMs, frontDistTime(), frontVrelTime(),
            lidarHazardLatch[key] == true)
    } else {
        val d = drel.takeIf { it < 0 }?.let { -it / 1000f } ?: return false
        lidarTargetRisky(-d, vrel, vEgoMs, rearDistTime(), rearVrelTime(),
            lidarHazardLatch[key] == true)
    }
}

//检查盲区是否安全
//  返回码(0=允许变道；<0=禁止，供卡片显示原因)：
//    0    允许
//   -1    本侧车道线为实线(CP 判据 或 App 视觉判据，取或)
//   -2    原车前雷达的侧前盲区(l_front_blind/r_front_blind)
//   -4    原车后盲区(BSD, left_blindspot/right_blindspot)
//   -8    外挂激光雷达盲区(纯激光: 侧方/前角/后角)
//  -16    综合盲区里的其它来源(摄像头等, blind_l/blind_r)
//  -32    激光自算：侧前方不安全(时距/TTC)
//  -64    激光自算：侧后方不安全(时距/TTC)
// -128    车道线判据不可用(视觉检测停摆 且 CP 未下发车道线判据) → fail-safe 禁止
private fun MainActivity.LaneChangeSafetyCheckRaw(
    action: LaneChangeAction,
    purpose: LaneChangePurpose = LaneChangePurpose.OVERTAKE
): Int {
    val s = opStateManager.state

    // ===== 手写版兼容模式：9-13 版(65982ce1)的判据集合，零延时 =====
    //   原车前侧雷达 / 原车 BSD / 激光侧方 / 视觉明确实线，仅此四条。
    if (safety_legacy_mode) {
        if (action == LaneChangeAction.LEFT) {
            if (s.l_front_blind) return -2
            else if (s.left_blindspot) return -4
            else if (s.lidar_lblind && !lidarSuppressRelaxed(action, purpose)) return -8
            else if (left_lane_type == 1 && !solidLineRelaxed(action, purpose)) return -1
        } else if (action == LaneChangeAction.RIGHT) {
            if (s.r_front_blind) return -2
            else if (s.right_blindspot) return -4
            // 临匝道临时屏蔽激光：激光极易把匝道护栏/匝道墙当成侧方障碍
            //   仅导航变道生效(传 purpose)，超车仍严格
            else if (s.lidar_rblind && !lidarSuppressRelaxed(action, purpose)) return -8
            else if (right_lane_type == 1 && !solidLineRelaxed(action, purpose)) return -1
        }
        if (action == LaneChangeAction.LEFT_TURN) {
            if (s.l_front_blind) return -2
        } else if (action == LaneChangeAction.RIGHT_TURN) {
            if (s.r_front_blind) return -2
        }
        return 0
    }

    if (action == LaneChangeAction.LEFT) {
        val lidarRelaxed = lidarSuppressRelaxed(action, purpose)
        //左侧盲区有车
        if (s.l_front_blind) { //原车左侧前方
            return -2
        } else if (s.left_blindspot) { //原车左侧后方
            return -4
        } else if (lidarSideBlind(action) && !lidarRelaxed) { //激光雷达(纯激光，只看侧方；临匝道按开关同口径放宽)
            return -8
        } else if (laneLineJudgement(true, purpose) == LaneLineJudgement.SOLID
                   && !solidLineRelaxed(action, purpose)) { //左侧实线(取或；临匝道路口放宽默认关闭)
            return -1
        } else if (laneLineJudgement(true, purpose) == LaneLineJudgement.UNKNOWN) { //左侧线型判据不可用
            return LANE_BLOCK_UNKNOWN
        } else if (s.blind_l) { //综合盲区里的其它来源(摄像头等)
            return -16
        }
        // 激光在线时，App 自算的时距/TTC 判据（侧前/侧后逼近）
        if (!lidarRelaxed) lidarSideHazard(LaneChangeAction.LEFT)?.let { return it.code }
    } else if (action == LaneChangeAction.RIGHT) {
        val lidarRelaxed = lidarSuppressRelaxed(action, purpose)
        //右侧盲区有车
        if (s.r_front_blind) {
            return -2
        } else if (s.right_blindspot) {
            return -4
        } else if (lidarSideBlind(action) && !lidarRelaxed) { //激光雷达(纯激光，只看侧方；临匝道按开关同口径放宽)
            return -8
        } else if (laneLineJudgement(false, purpose) == LaneLineJudgement.SOLID
                   && !solidLineRelaxed(action, purpose)) { //右侧实线(取或；临匝道路口放宽默认关闭)
            return -1
        } else if (laneLineJudgement(false, purpose) == LaneLineJudgement.UNKNOWN) { //线型判据不可用
            return LANE_BLOCK_UNKNOWN
        } else if (s.blind_r) {
            return -16
        }
        if (!lidarRelaxed) lidarSideHazard(LaneChangeAction.RIGHT)?.let { return it.code }
    }

    if (action == LaneChangeAction.LEFT_TURN) {
        //左侧盲区有车
        if (s.l_front_blind) { //原车左侧前方
            return -2
        }
    } else if (action == LaneChangeAction.RIGHT_TURN) {
        //右侧盲区有车
        if (s.r_front_blind) {
            return -2
        }
    }

    return 0
}

//该侧"禁止变道"的原因(供第4行的变道卡片显示)：原因文字 + 判据来源
data class BlockCause(val code: Int, val text: String)

//  判据集合与 LaneChangeSafetyCheck 完全一致（任何一条成立就一定返回 <0），
//  显示顺序按方位：前(前雷达/激光前角) -> 后(BSD/激光后角) -> 侧方激光 -> 实线 -> 摄像头
fun MainActivity.sideBlockCause(action: LaneChangeAction): BlockCause? {
    val s = opStateManager.state
    val left = action == LaneChangeAction.LEFT

    // 手写版兼容模式：卡片原因显示与安全门保持一致(见 safety_legacy_mode 说明)
    val legacy = safety_legacy_mode

    val causes = mutableListOf(
        (if (left) s.l_front_blind else s.r_front_blind) to BlockCause(-2, "前侧盲区·前雷达"),
        (if (left) s.left_blindspot else s.right_blindspot) to BlockCause(-4, "后方盲区·BSD"),
        (if (left) s.lidar_lblind else s.lidar_rblind) to BlockCause(-8, "激光盲区·侧方"),
        // 车道实线：兼容模式只看视觉线型，严格模式为 CP/视觉取或(见 laneLineJudgement)
        (if (legacy) (if (left) left_lane_type == 1 else right_lane_type == 1)
         else laneLineJudgement(left) == LaneLineJudgement.SOLID) to BlockCause(-1, "车道实线"),
        // 车道线判据不可用：视觉检测停摆 且 CP 也没给线型判据(与安全门一致，禁止变道)
        (!legacy && laneLineJudgement(left) == LaneLineJudgement.UNKNOWN) to BlockCause(LANE_BLOCK_UNKNOWN, "车道线未知"),
        // 综合盲区按分解来源分别显示，避免一律标成"摄像头盲区"
        (!legacy && (if (left) s.blind_camera_l else s.blind_camera_r)) to BlockCause(-16, "摄像头盲区"),
        (!legacy && (if (left) s.blind_car_l else s.blind_car_r)) to BlockCause(-16, "车身盲区"),
        (!legacy && (if (left) s.blind_l else s.blind_r)) to BlockCause(-16, "综合盲区"),
        // 侧向信号抖动：原始判据当前是"安全"，但去抖窗口未走完，仍按不安全处理
        (!legacy && LaneChangeSafetyCheck(action) < 0) to BlockCause(-256, "侧向信号抖动确认中"),
    )
    // 激光自算的时距/TTC 判据（激光在线时才有，与 LaneChangeSafetyCheck 的判据集合一致）
    if (!legacy) lidarSideHazard(action)?.let { causes += (true to it) }
    return causes.firstOrNull { it.first }?.second
}

fun MainActivity.SendBlinkerControl(action: LaneChangeAction) {
    // 转弯打灯(LEFT_TURN/RIGHT_TURN)同样只打对应方向的转向灯
    if (action == LaneChangeAction.LEFT || action == LaneChangeAction.LEFT_TURN) {
        sendBlinkerCtrlComm(0, "blinker", "left")
    } else if (action == LaneChangeAction.RIGHT || action == LaneChangeAction.RIGHT_TURN) {
        sendBlinkerCtrlComm(0, "blinker", "right")
    } else if (action == LaneChangeAction.KEEP) {
        sendBlinkerCtrlComm(0, "blinker", "none")
    }
}

/* =========================================================
 * 转弯打灯控制(每帧由 AmapNavi 调用)
 *
 * 背景：CP 侧没有"转弯"命令(laneCmdToCarrotCmd 会把 TURN 当成变道执行)，
 *   所以转弯打灯只打转向灯。也正因为没有真实命令，CP 不会回报 ATC 状态，
 *   没法像变道那样用 atc_state 判断"做完了"。
 *
 * 所以解除(停止)打灯的判据用**导航引导距离**：
 *   ① 引导距离为负                —— 引导已失效 / 已过路口；
 *   ② 引导距离被更新为下一个引导   —— 相对开始打灯时的距离回增超过
 *      TURN_BLINKER_NEXT_JUMP_M(过路口后导航会推送下一条引导，距离突然变大)；
 * 另有三条保障：
 *   ③ 超时兜底                    —— 持续打灯超过 TURN_BLINKER_TIMEOUT，
 *      防止引导数据异常(距离一直不更新)时转向灯长亮；
 *   ④ 引导方向左右切换           —— 先关再按新方向开；
 *   ⑤ 关掉"转弯打灯"或领航失效    —— 立即关灯。
 *
 * 保持期间按 TURN_BLINKER_INTERVAL 重发打灯命令(与变道的重发机制同思路)。
 * ========================================================= */
fun MainActivity.updateTurnBlinker(action: LaneChangeAction) {
    val now = System.currentTimeMillis()
    val nowTime = nowTimeStr()
    val xTurnDist = opStateManager.state.xTurnDist
    val wantTurn = action == LaneChangeAction.LEFT_TURN || action == LaneChangeAction.RIGHT_TURN

    if (turnBlinkerOn) {
        val distInvalid = xTurnDist < 0f                                              // ① 引导距离为负
        val nextGuide = xTurnDist > turnBlinkerRefDist + TURN_BLINKER_NEXT_JUMP_M     // ② 更新为下一个引导
        val timeout = now - turnBlinkerStartTime >= TURN_BLINKER_TIMEOUT              // ③ 超时兜底
        val dirSwitched = wantTurn && action != turnBlinkerAction                     // ④ 左右切换
        val navOff = !nav_turn || app_navi_valid <= 0                                 // ⑤ 开关关闭/领航失效

        if (distInvalid || nextGuide || timeout || dirSwitched || navOff) {
            val why = when {
                distInvalid -> "引导距离为负(${xTurnDist.toInt()}m)"
                nextGuide -> "已更新为下一个引导(${xTurnDist.toInt()}m)"
                timeout -> "超时兜底(${TURN_BLINKER_TIMEOUT}ms)"
                dirSwitched -> "引导方向切换"
                else -> if (!nav_turn) "已关闭转弯打灯" else "领航未生效"
            }
            stopTurnBlinker(nowTime, why)

            // 不再需要打灯(方向切换的除外：下面会按新方向重新开始)
            if (navOff || !wantTurn) return
        } else {
            // 保持打灯：按间隔重发，避免 CP 侧转向灯自动熄灭
            if (now - lastTurnBlinkerTime >= TURN_BLINKER_INTERVAL) {
                lastTurnBlinkerTime = now
                SendBlinkerControl(turnBlinkerAction)
            }
            return
        }
    }

    if (!wantTurn) return

    // ---- 开始打灯 ----
    turnBlinkerOn = true
    turnBlinkerAction = action
    turnBlinkerRefDist = xTurnDist
    turnBlinkerStartTime = now
    lastTurnBlinkerTime = now
    SendBlinkerControl(action)

    val msg = "${nowTime} 转弯打灯：开始打转向灯" +
            "(${if (action == LaneChangeAction.LEFT_TURN) "左" else "右"})，引导距离=${xTurnDist.toInt()}m"
    Log.d("LaneCmd", msg)
    showLaneDebug(msg)
}

// 停止打灯(发 none 关灯)，reason 仅用于日志
fun MainActivity.stopTurnBlinker(nowTime: String, reason: String) {
    if (!turnBlinkerOn) return
    turnBlinkerOn = false
    turnBlinkerAction = LaneChangeAction.KEEP
    SendBlinkerControl(LaneChangeAction.KEEP)

    val msg = "${nowTime} 转弯打灯：结束($reason)"
    Log.d("LaneCmd", msg)
    showLaneDebug(msg)
}

fun MainActivity.isAtEdgeForLaneChange(action: LaneChangeAction): Boolean {
    if (!laneLineValid) return false
    return when (action) {
        LaneChangeAction.LEFT -> vLaneResult.leftLaneCnt <= 0
        LaneChangeAction.RIGHT -> vLaneResult.rightLaneCnt <= 0 ||
            (bHighWay && vLaneResult.rightLaneCnt == 1)
        else -> false
    }
}

fun MainActivity.ShowPrepareLaneChangeAction(action: LaneChangeAction, edgeAction: LaneChangeAction, targetIdx: Int, visualIdx: Int) {
    val now = System.currentTimeMillis()
    val nowTime = nowTimeStr()

    // 打灯已移到 doLaneChangeAction() 安全门通过后的准备阶段：
    // 本函数只负责日志/UI 显示，避免盲区被挡时误打灯。转弯灯仍由 updateTurnBlinker() 独立驱动。

    var msg = "----------------------------------------"
    Log.d("LaneDecision", msg)
    showLaneDebug(msg)

    //车道信息显示
    val navPart = if (!vNavLaneText.isNullOrBlank()) {
        "导航$vNavLaneText, "
    } else {
        ""
    }
    msg = "${nowTime} ${navPart}视觉$vLaneText, 动作=$action"
    Log.d("LaneDecision", msg)
    showLaneDebug(msg)

    val laneArray = navLane.laneStrArray
    val targetLaneStr =
            if (targetIdx in navLane.laneStrArray.indices) {
                "${laneLetterToIcon(laneArray[targetIdx])}"
            } else {
                ""
            }
    val targetIdxStr = if (targetIdx > -1) { "${targetIdx + 1}" } else { "${targetIdx}" }
    val visualIdxStr = if (visualIdx > -1) { "${visualIdx + 1}" } else { "${visualIdx}" }
    if (edgeAction == LaneChangeAction.KEEP) {
        msg = "${nowTime} 导航(左->${targetIdxStr}$targetLaneStr), 视觉(${visualIdxStr}<-右), 动作=$action"
    } else {
        msg = "${nowTime} 导航(左->${targetIdxStr}$targetLaneStr), 视觉(${visualIdxStr}<-右), 动作=$action，靠边=$edgeAction"
    }
    Log.d("LaneDecision", msg)
    showLaneDebug(msg)

    if (action == LaneChangeAction.LEFT || action == LaneChangeAction.RIGHT) {
        msg = "${nowTime} 准备发送变道命令: $action"
    } else if (action == LaneChangeAction.LEFT_TURN || action == LaneChangeAction.RIGHT_TURN) {
        msg = "${nowTime} 准备打转向灯(转弯打灯): $action"
    }
    Log.d("LaneCmd", msg)
    showLaneDebug(msg)
}

//变道执行
fun MainActivity.doLaneChangeAction(action: LaneChangeAction, edgeAction: LaneChangeAction, targetIdx: Int, visualIdx: Int) {
    //暂停变道动作
    if (laneActionPause) return

    val now = System.currentTimeMillis()
    val nowTime = nowTimeStr()
    val atc_state = opStateManager.state.atc_state ?: LaneChangeOff

    // 检查是否要发送变道命令
    if (!laneCmdSent || !laneChangeSpeak) {
        //无变道请求，退出函数
        if (action == LaneChangeAction.KEEP) {
            laneChangeSpeak = false
            blindDecSpeedEnable = false
            blindDecSpeedPause = false
            blindDecSpeedOffset = 0
            blindSafeTime = 0
            return
        }

        //正在变道中或者变道完成中，或与 C3 原生 ATC 方向冲突，退出函数
        if (atc_state >= LaneChangeStarting || c3AtcConflictsWith(action)) {
            laneChangeSpeak = false
            blindDecSpeedEnable = false
            blindDecSpeedPause = false
            blindDecSpeedOffset = 0
            blindSafeTime = 0
            return
        }

        //盲区不安全，播报盲区有车
        // 导航变道(靠边/进匝道)：判据不可用不拦、去抖更快放行，避免错过路口
        val lane_change_safe = LaneChangeSafetyCheck(action, LaneChangePurpose.NAVI)
        if (lane_change_safe < 0) {
            blindSafeTime = now
            lastBlindDbTime = now

            // 已在最侧车道/边界（视觉该侧无真实可通行车道，或高速最右应急车道）：
            // 盲区看到的多是护栏/路沿，播报"侧后方有车"和打灯均为骚扰，直接静默并补一次关灯。
            if (action == LaneChangeAction.LEFT || action == LaneChangeAction.RIGHT) {
                if (isAtEdgeForLaneChange(action)) {
                    laneChangeSpeak = false
                    SendBlinkerControl(LaneChangeAction.KEEP)
                    return
                }
            }

            //定时播报盲区有车
            if (now - lastBlindSpeakTime >= BLIND_SPEAK_INTERVAL) {
                lastBlindSpeakTime = now

                var msg = ""
                if (lane_change_safe == -1 || lane_change_safe == LANE_BLOCK_UNKNOWN) {
                    appSpeakFile = "audio_solid_blocked" //实线/线型未知阻止变道
                    val why = if (lane_change_safe == LANE_BLOCK_UNKNOWN) "车道线判据不可用" else "实线"
                    msg = "${nowTime} 侧面(${action})${why}阻止变道"
                } else {
                    appSpeakFile = "audio_car_watchout" //盲区有车
                    msg = "${nowTime} 侧面(${action})有车阻止变道"
                }
                Log.d("LaneCmd", msg)
                showLaneDebug(msg)
            }

            //盲区有车时减速（被挡时不再循环打灯，变道灯只在安全门通过后准备阶段打一次）
            if (navi_blind_dec_speed) {

                val blindDecSpeedInterval = when (nav_mode) {
                    1 -> 200L
                    2 -> 400L
                    3 -> 600L
                    else -> 400L
                }

                if (now - lastBlindDecSpeedTime >= blindDecSpeedInterval) { //每0.5秒降低1km/h的速度
                    lastBlindDecSpeedTime = now
                    blindDecSpeedEnable = true

                    //前雷达盲区和后雷达盲区
                    if ((lane_change_safe == -2) || (lane_change_safe == -4)) {
                        if (!blindDecSpeedPause) {
                            if (blindDecSpeedOffset > -100) {
                                blindDecSpeedOffset-- //速度减1
                            }

                            var msg = when (action) {
                                LaneChangeAction.LEFT -> "${nowTime} 原车左盲区有车减速${blindDecSpeedOffset}km/h"
                                LaneChangeAction.RIGHT -> "${nowTime} 原车右盲区有车减速${blindDecSpeedOffset}km/h"
                                else -> "${nowTime} 原车盲区有车减速${blindDecSpeedOffset}km/h"
                            }
                            Log.d("LaneCmd", msg)
                            showLaneDebug(msg)
                        }
                    }
                    //激光雷达盲区
                    else if (lane_change_safe == -8) {
                        if (action == LaneChangeAction.LEFT) {
                            if (laneLineValid && enableLaneChange && vLaneResult.leftLaneCnt >= 1) {
                                if (!blindDecSpeedPause) {
                                    if (blindDecSpeedOffset > -100) {
                                        blindDecSpeedOffset-- //速度减1
                                    }

                                    var msg = ""
                                    msg = "${nowTime} 激光左盲区有车减速${blindDecSpeedOffset}km/h"
                                    Log.d("LaneCmd", msg)
                                    showLaneDebug(msg)
                                }
                            }
                        } else if (action == LaneChangeAction.RIGHT) {
                            if (laneLineValid && enableLaneChange && ((vLaneResult.rightLaneCnt >= 1 && !bHighWay) || (vLaneResult.rightLaneCnt >= 2 && bHighWay))) {
                                if (!blindDecSpeedPause) {
                                    if (blindDecSpeedOffset > -100) {
                                        blindDecSpeedOffset-- //速度减1
                                    }

                                    var msg = ""
                                    msg = "${nowTime} 激光右盲区有车减速${blindDecSpeedOffset}km/h"
                                    Log.d("LaneCmd", msg)
                                    showLaneDebug(msg)
                                }
                            }
                        }
                    }
                }
            }

            laneChangeSpeak = false //清除已经发送准备变道语音的标志
            return
        } else {
            //盲区减速取消消抖1秒
            if (now - lastBlindDbTime >= 1000) {
                blindDecSpeedEnable = false
                blindDecSpeedPause = false
            }

            if (0L == blindSafeTime) {
                blindSafeTime = now
                return
            }

            if (nav_mode == 2) {
                if (now - lastBlindDbTime < 300) {
                    return
                }
            } else if (nav_mode == 3) {
                if (now - lastBlindDbTime < 600) {
                    return
                }
            }
        }

        //准备变道语音提示（变道灯只在安全门通过、真正进入准备阶段时打一次）
        if (!laneChangeSpeak && (action == LaneChangeAction.LEFT || action == LaneChangeAction.RIGHT)) {
            SendBlinkerControl(action)
        }
        if (action == LaneChangeAction.LEFT) {
            if (!laneChangeSpeak) {
                ShowPrepareLaneChangeAction(action, edgeAction, targetIdx, visualIdx)

                appSpeakFile = "audio_pre_lane_left"
                laneChangeSpeak = true
                laneSpeakTime = now
                laneSpeakDelayTime = laneSpeakDelayFor(action, edgeAction)
            }
        } else if (action == LaneChangeAction.RIGHT) {
            if (!laneChangeSpeak) {
                ShowPrepareLaneChangeAction(action, edgeAction, targetIdx, visualIdx)

                appSpeakFile = "audio_pre_lane_right"
                laneChangeSpeak = true
                laneSpeakTime = now
                laneSpeakDelayTime = laneSpeakDelayFor(action, edgeAction)
            }
        } else if (action == LaneChangeAction.LEFT_TURN) {
            if (!laneChangeSpeak) {
                ShowPrepareLaneChangeAction(action, edgeAction, targetIdx, visualIdx)

                appSpeakFile = "audio_turn"
                laneChangeSpeak = true
                laneSpeakTime = now
                laneSpeakDelayTime = laneSpeakDelayFor(action, edgeAction)
            }
        } else if (action == LaneChangeAction.RIGHT_TURN) {
            if (!laneChangeSpeak) {
                ShowPrepareLaneChangeAction(action, edgeAction, targetIdx, visualIdx)

                appSpeakFile = "audio_turn"
                laneChangeSpeak = true
                laneSpeakTime = now
                laneSpeakDelayTime = laneSpeakDelayFor(action, edgeAction)
            }
        }

        // ===== 语音等待 与 "下发前二次安全确认" 并行 =====
        //  原实现是串行：等满 laneSpeakDelayTime 才做一次确认；不通过就把计时重置、
        //  再等一整轮(默认 2.25s)。靠近路口/匝道时最坏多耗 2 秒以上，直接把路口耗过去。
        //  现改为每个决策周期都确认一次：
        //    · 确认通过 且 已到语音延时 → 立即下发
        //    · 确认不通过 → **不重置计时**(继续等它恢复)，恢复后立刻下发
        //  注：仍需至少等满 laneSpeakDelayTime(或 navi_speak_first=false)才下发。
        if (laneChangeSpeak) {
            // ---- 命令下发前二次确认 ----
            // 播报后车辆已行进数十米，实线/盲区状态可能已变化(典型：播报时是虚线、
            // 执行时已进实线区)，必须重新过一次安全门。
            val recheck = LaneChangeSafetyCheck(action, LaneChangePurpose.NAVI)
            if (recheck < 0) {
                if (now - lastRecheckLogTime >= BLIND_SPEAK_INTERVAL) {
                    lastRecheckLogTime = now
                    val why = when {
                        recheck == -1 -> "实线"
                        recheck == LANE_BLOCK_UNKNOWN -> "车道线判据不可用"
                        else -> "盲区有车"
                    }
                    val msg = "${nowTime} 发送前二次检查不通过($why,$recheck)，暂不下发变道命令 $action"
                    Log.w("LaneCmd", msg)
                    showLaneDebug(msg)
                }
                return
            }

            //确认通过：语音延时未到则继续等(到点即发)
            if (!(now - laneSpeakTime >= laneSpeakDelayTime || !navi_speak_first)) return

            // 转弯打灯(公路)：只打转向灯，不下发转弯/变道命令，也不进入变道状态机。
            //   打灯本身由 updateTurnBlinker() 每帧统一驱动(见 AmapNavi)：
            //   开始/保持/解除都依据导航引导距离，超时兜底。
            if (action == LaneChangeAction.LEFT_TURN || action == LaneChangeAction.RIGHT_TURN) {
                return
            }

            //保存当前变道状态
            atc_state_start = opStateManager.state.atc_state ?: LaneChangeOff
            atc_state_curr = atc_state_start

            var msg = "----------------------------------------"
            Log.d("LaneDecision", msg)
            showLaneDebug(msg)

            //记录本次变道是否由导航要求触发(靠边/进匝道/转弯)→ 决定是否用更短的超时
            laneCmdForNaviEdge = (edgeAction != LaneChangeAction.KEEP)

            //首次发送命令
            sendLaneActionCmd(action)

            if (action == LaneChangeAction.LEFT || action == LaneChangeAction.RIGHT) {
                msg = "${nowTime} 变道命令${action}已发出"
            } else if (action == LaneChangeAction.LEFT_TURN || action == LaneChangeAction.RIGHT_TURN) {
                msg = "${nowTime} 转弯命令:${action}已发出"
            }
            Log.d("LaneCmd", msg)
            showLaneDebug(msg)

            lastCmdSendTime = now
            laneCmdSent = true
            laneAction = action
            targetLaneIdx = targetIdx
            visualLaneIdx = visualIdx
            laneCmdSentRetryCnt = 0
            lastAtcStateChangeTime = now
        }

        return
    } else {
        blindDecSpeedEnable = false
        blindDecSpeedPause = false
        blindDecSpeedOffset = 0
        blindSafeTime = 0
    }

    // 命令重发机制（每次重发前必须复检安全门与 C3 冲突，出现盲区/实线立刻撤单关灯）
    if (!laneActionPause && (laneCmdSent && now - lastCmdSendTime >= RESEND_INTERVAL) && !laneCmdExecOk) {
        val safeNow = LaneChangeSafetyCheck(laneAction, LaneChangePurpose.NAVI)
        if (safeNow < 0 || c3AtcConflictsWith(laneAction)) {
            val msg = "${nowTime} 重发前安全复检未通过(code=$safeNow, atc=${opStateManager.state.atc_type})，立即撤回变道指令"
            Log.w("LaneCmd", msg)
            showLaneDebug(msg)
            sendLaneCancelCmd()
            completeLaneChange(0)
            return
        }
        val msg = "${nowTime} 第{$laneCmdSentRetryCnt}次重发命令: $laneAction"
        Log.d("LaneCmd", msg)
        showLaneDebug(msg)

        // CP 侧用 carrotIndex 是否变化来判断"这是新命令"，重发必须递增序号，
        // 否则会被 CP 当成重复命令丢弃（旧协议发到 amapnavi 时序号没人消费，所以原来只在 nav_mode<=1 递增）
        laneChangeCmdIndex++
        sendLaneActionCmd(laneAction)
        lastCmdSendTime = now
        laneCmdSentRetryCnt++

        //控制转向灯
        SendBlinkerControl(laneAction)
    }
}

fun MainActivity.atcStateName(atc_state: Int): String {
    val stateStr = when (atc_state) {
        LaneChangeOff -> "Off"
        PreLaneChange -> "Prepare"
        LaneChangeStarting -> "Starting"
        LaneChangeFinishing -> "Finishing"
        else -> "UNKNOWN($atc_state)"
    }

    return stateStr
}

fun MainActivity.processLaneChangeState(atcState: Int?) {
    //变道状态为空或变道动作暂停或者未发送变道命令
    if (atcState == null || laneActionPause || !laneCmdSent) return

    val now = System.currentTimeMillis()
    val nowTime = nowTimeStr()

    //控制转向灯
    SendBlinkerControl(laneAction)

    //变道状态转文字
    val stateStr = atcStateName(atcState)

    //正在变道中...
    if (atcState == LaneChangeStarting && !inLaneChangeStarting) {
        inLaneChangeStarting = true

        val msg = "${nowTime} 变道进行中..., 状态：$stateStr"
        Log.d("LaneState", msg)
        showLaneDebug(msg)
    } else if (atcState != LaneChangeStarting) {
        inLaneChangeStarting = false
    }

    // 变道完成中
    if (atcState == LaneChangeFinishing && !inLaneChangeFinishing) {
        inLaneChangeFinishing = true
        laneChangeStartTime = now

        val msg = "${nowTime} 变道完成中..., 状态：$stateStr"
        Log.d("LaneState", msg)
        showLaneDebug(msg)
    }

    // finishing → off / pre / starting → 完成
    if (inLaneChangeFinishing && (atcState == LaneChangeOff || atcState == PreLaneChange || atcState == LaneChangeStarting)) {
        appSpeakFile = "audio_lane_change_ok"
        val msg = "${nowTime} 变道已完成, 状态：$stateStr"
        Log.d("LaneState", msg)
        showLaneDebug(msg)

        /*
        val lane_change_end_delay = when (nav_mode) {
            1 -> 0
            3 -> LANE_CHANGE_END_DELAY
            else -> LANE_CHANGE_END_DELAY / 2   // nav_mode == 2
        }
         */
        val lane_change_end_delay = when (vision_lane_mode) {
            1 -> 500L
            3 -> 5000L
            else -> 2500L   // nav_mode == 2
        }
        completeLaneChange(lane_change_end_delay)
    }

    // 如果状态有变化，则重置计时
    if (atc_state_curr != atcState) {
        val time_state_change = now - lastAtcStateChangeTime
        val msg = "${nowTime} 变道状态变化: ${atcStateName(atc_state_curr)} -> $stateStr, time=$time_state_change ms"
        Log.w("LaneState", msg)
        showLaneDebug(msg)

        //是否用户干预了变道
        if ((atc_state_curr == PreLaneChange || atc_state_curr == LaneChangeStarting) && atcState == LaneChangeOff) {
            var user_cancel_delay = USER_CALCEL_LANE_CHANGE_NORMAL_DELAY
            if (nav_mode <= 1) {
                user_cancel_delay = USER_CALCEL_LANE_CHANGE_FAST_DELAY
            } else if (nav_mode >= 3) {
                user_cancel_delay = USER_CALCEL_LANE_CHANGE_LONG_DELAY
            }
            val msg = "${nowTime} 驾驶员干预变道，变道停止，冷却时间${user_cancel_delay} ms"
            Log.d("LaneState", msg)
            showLaneDebug(msg)

            appSpeakFile = "audio_lane_change_cancel"
            atc_state_curr = atcState
            lastAtcStateChangeTime = now
            sendLaneCancelCmd()
            completeLaneChange(user_cancel_delay)
            return
        } else {
            //如果状态有变化，说明命令执行了
            if (!laneCmdExecOk) {
                laneCmdExecOk = true

                val msg = "${nowTime} 变道命令已执行，等待变道完成..."
                Log.d("LaneState", msg)
                showLaneDebug(msg)
            }
        }

        atc_state_curr = atcState
        lastAtcStateChangeTime = now
    }

    if (atcState == LaneChangeStarting || atc_state_curr == LaneChangeStarting) {
        //如果在变道进行中或者完成中，说明命令执行了
        if (!laneCmdExecOk) {
            laneCmdExecOk = true

            val msg = "${nowTime} 变道命令已执行，等待变道完成..."
            Log.d("LaneState", msg)
            showLaneDebug(msg)
        }
    }

    // Prepare / Off 期间持续保持变道请求(CP 侧 atc 请求消失会立刻退回 Off)
    //   · Prepare：原逻辑，保持请求不让 CP 退回 Off；
    //   · Off：**新增**——CP 不受理(或已退回 Off)时原实现什么都不做，只能干等超时
    //     (实车 2026-09-28 有 5 次"变道超时，重置变道请求! 状态：Off"正是这种情况，白等 2 秒)。
    //   要求 laneCmdSent 仍为真：变道完成/驾驶员干预时 completeLaneChange() 会经
    //   resetLaneAction() 清掉 laneCmdSent，所以"收尾阶段的 Off"不会被误补发。
    if (laneCmdSent && !laneActionPause && (atcState == PreLaneChange || atcState == LaneChangeOff)
        && !inLaneChangeStarting && !inLaneChangeFinishing) {
        if (now - lastCmdSendTime >= LANE_PRE_KEEPALIVE_MS) {
            val safeNow = LaneChangeSafetyCheck(laneAction, LaneChangePurpose.NAVI)
            if (safeNow < 0 || c3AtcConflictsWith(laneAction)) {
                val msg = "${nowTime} 保活阶段安全复检拦截(code=$safeNow, atc=${opStateManager.state.atc_type})，立即取消变道"
                Log.w("LaneCmd", msg)
                showLaneDebug(msg)
                sendLaneCancelCmd()
                completeLaneChange(0)
                return
            }
            // 序号由 sendLaneActionCmd 内部统一取全局递增号(见 nextLaneCmdIndex)，
            //   每次重发都是新序号 → 不会被 CP 去重
            sendLaneActionCmd(laneAction)               // 方向保持不变
            lastCmdSendTime = now
            laneCmdSentRetryCnt++

            if (laneCmdSentRetryCnt % 4 == 1) {
                val stTag = if (atcState == PreLaneChange) "Prepare 保持中" else "CP未受理(Off)，补发"
                val msg = "${nowTime} ${stTag}，持续重发变道命令" +
                        "(已发${laneCmdSentRetryCnt}次) index=$laneChangeCmdIndex 方向=$laneAction"
                Log.d("LaneCmd", msg)
                showLaneDebug(msg)
            }
        }
    }

    // 变道状态未发生改变的时间超过指定时间后重置变道请求
    //   导航要求的靠边/进匝道/转弯：CP 停在 Prepare 就说明它没戏了(实车成功案例
    //   106~320ms 就进 Starting)，等满 2 秒只会把路口白等过去 → 用更短超时快速失败，
    //   下一周期立刻重试。Starting 仍用 7 秒(真实变道本身约 5 秒)。
    val atc_timeout = if (laneCmdForNaviEdge && atcState == PreLaneChange) {
        navi_edge_atc_timeout_ms
    } else when (atcState) {
        LaneChangeOff -> 2000L
        PreLaneChange -> 2000L
        LaneChangeStarting -> 7000L
        LaneChangeFinishing -> 2000L
        else -> FINISH_TIMEOUT
    }

    val finsh_timeout = when (nav_mode) {
        1 -> atc_timeout
        3 -> atc_timeout + 1000L
        else -> atc_timeout   // nav_mode == 2
    }

    if (now - lastAtcStateChangeTime >= finsh_timeout) {
        val msg = "${nowTime} 变道超时，重置变道请求! 状态：$stateStr"
        Log.w("LaneState", msg)
        showLaneDebug(msg)

        appSpeakFile = "audio_lane_change_cancel"

        val lane_change_end_delay = when (nav_mode) {
            1 -> 0
            3 -> LANE_CHANGE_END_DELAY
            else -> LANE_CHANGE_END_DELAY / 2   // nav_mode == 2
        }
        completeLaneChange(lane_change_end_delay)
    }
}

//重置变道动作
fun MainActivity.resetLaneAction() {
    if (laneCmdSent) {
        laneChangeCmdIndex++
    }

    laneCmdSent = false
    laneCmdExecOk = false
    laneCmdForNaviEdge = false   //"本次命令是否导航要求"标记一并复位
    laneCmdSentRetryCnt = 0
    laneChangeSpeak = false
    laneAction = LaneChangeAction.KEEP
    visualLaneIdx = -1
    targetLaneIdx = -1
    lastTargetIdx = -1
    laneActionPause = false
    inLaneChangeStarting = false
    inLaneChangeFinishing = false

    val now = System.currentTimeMillis()
    lastCmdSendTime = now //上次发送变道命令的时间
    lastBlindSpeakTime = now //上次播报盲区有车语音的时间
    lastBlindDecSpeedTime = now
    laneSpeakTime = now //播报准备变道的时间点s
    laneChangeStartTime = now //变道进行中的时间
    lastAtcStateChangeTime = now //最后一次ATC状态变化的时间
    laneSpeakDelayTime = if (nav_mode == 3) { LANE_CHANGE_SPEAK_DELAY } else { LANE_CHANGE_SPEAK_DELAY / 2 }

    //validLaneActionDbTime = now
    //Log.d("LaneDecision", "resetLaneAction, ${validLaneActionDbTime}")
}

//完成状态处理
fun MainActivity.completeLaneChange(delay_time: Long) {
    //控制转向灯
    SendBlinkerControl(LaneChangeAction.KEEP)

    if (delay_time > 0) {
        laneActionPause = true

        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            //清除状态和标志
            resetLaneAction()

            val nowTime = nowTimeStr()
            val msg = "${nowTime} 清除所有变道标志, index++, laneAction=$laneAction"
            Log.d("LaneState", msg)
            showLaneDebug(msg)
        }, delay_time)
    } else {
        //清除状态和标志
        resetLaneAction()

        val nowTime = nowTimeStr()
        val msg = "${nowTime} 清除所有变道标志, index++, laneAction=$laneAction"
        Log.d("LaneState", msg)
        showLaneDebug(msg)
    }
}
