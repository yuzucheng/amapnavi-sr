package com.carrot.amapnavi

// -----------------------------
// 车道检测 / 显示开关
// -----------------------------
var lane_show = false
var video_show = false
var video_show_fast = false
var lane_detect = false
var lane_color = true
var lane_detect_enable = 1
var lane_show_enable = 1
var lane_detect_interval = 500

var show_param_log = true

var navi_lane_cnt = -1

// -----------------------------
// 车辆 / 导航运行态
// -----------------------------
var carState = CarState()
val opStateManager = OpStateManager()
var vLaneResult = LaneCalcResult()

// -----------------------------
// 车道决策排查用的快照/去重(只读诊断，不参与逻辑)
//   lastVisionDebug : OpState 每次算完视觉后写入"原始输入 + 输出"快照。
//     OpState 不是 Activity，拿不到写日志的入口，所以只记录，
//     由决策侧(decideLaneWithAction)一起落盘，一行就能看到全链路。
//   lastLaneDecKey  : 决策日志去重(结果没变化就不重复打，避免刷屏)
// -----------------------------
var lastVisionDebug = ""
var lastLaneDecKey = ""
var vLaneText = ""
var vNavLaneText = ""
var navLane = NavLane(
    laneStrArray = arrayOf(),  // 空数组
    validCount = 0             // 初始有效数量为0
)
var lastNavLane = NavLane(
    laneStrArray = arrayOf(),  // 空数组
    validCount = 0             // 初始有效数量为0
)
var navLaneChange = false
var resetSuggestLaneTimer = false
var disableSuggestLane = false
var enableLaneChange = true
var enableLaneChangeTimer = 0L
var disableLaneChangeTimer = 0L

var laneLineValid = false

// 车道线判据不可用(视觉线型 -1 且 CP 无实线判据)时是否拦截变道：
//   默认 true(fail-safe)；视觉长期识别不出导致变道功能整体不可用时，可车上热调关闭。
//   放在全局是因为判据函数 laneLineJudgement() 是顶层函数，需要直接访问。
var lane_unknown_block = true

// -----------------------------
// 实线检测结果是否发送给 CP/OP(通用设置页开关，默认开)
//   开：把 App 识别到的左右线型(经临匝道放宽后)照常发给 CP。
//       CP 侧 amap_navi.py 的 solid_line_blind() 把 left_lane/right_lane >= 1 视为实线并拦变道。
//   关：仍照常发 lane 报文(通道在线、心跳不断，不会让 CP 认为掉线)，
//       但两侧线型一律发 -1(未识别到实线) —— 等价于告诉 CP"没有实线"，
//       CP 就不再据 App 的实线结果去拦变道(改由它自己的判断)。
//       注意 lane_valid 仍按真实情况发(判据是否有效)，不随本开关变化：
//       这样 CP 拿到的是"判据有效、结论是没有实线"，而不是"判据不可用"。
//   用途：某段路上 App 的实线识别明显不可靠(该变道却被误判的实线挡住)时可临时关掉。
// -----------------------------
var lane_type_publish_en = true

// -----------------------------
// 决策循环单飞保护(重要)
//   startTimeoutChecker() 会被 UDP 初始化回调重复调用，导致多个协程同时跑 naviProcess：
//   表现为同一条变道命令被多个线程重复下发、状态机标志与冷却计时互相覆盖，
//   触发/超时时机不可控。这里用原子标志保证任一时刻只有一个决策在跑。
// -----------------------------
val naviProcessBusy = java.util.concurrent.atomic.AtomicBoolean(false)
val timeoutCheckerRunning = java.util.concurrent.atomic.AtomicBoolean(false)

// -----------------------------
// 匝道/分岔提前减速运行态
//   active 期间把下发到 OP 的道路限速压到 rampSlowdownSpeed；
//   rampSlowdownUntil 是维持期截止时间，避免刚进匝道就撤销减速。
// -----------------------------
var rampSlowdownActive = false
var rampSlowdownSpeed = -1
// 匝道减速当前应压到的限速(km/h)：减速区内=曲线当前值，进匝道维持期=目标速度，其余=-1。
//   下发限速时与高德计算值取较小值，保证"匝道期间不会被高德抬高，但采纳更低的限速"
var rampActiveLimit = -1
// 匝道减速过程日志限频：每跨过 50m 记一次曲线值(便于车上核对减速是否逐档进行)
var lastRampLogBucket = -1
var rampSlowdownUntil = 0L
// 本次减速的计划起点距离(m)：激活时锁定，避免过程中反复进出减速区
var rampSlowdownLockedDist = 0f
// 本次减速的规划起始速度(km/h)：激活时锁定，用于生成匀减速曲线
var rampSlowdownV0 = 0f

var appSpeakFile = ""

var lastOvertakeNavLane = NavLane(
    laneStrArray = arrayOf(),  // 空数组
    validCount = 0             // 初始有效数量为0
)
var overtakeNavLaneChange = false
var resetOvertakeSuggestLaneTimer = false
var disableOvertakeSuggestLane = false

// -----------------------------
// 超车决策运行态
// -----------------------------
var overtakeCooldownUntil = 0L                         // 超车冷却截止时间(ms)
var overtakeCooldownDuration = 0L                      // 本次冷却时长(ms)
var overtakeLastDirection = LaneChangeAction.KEEP      // 上次超车方向
var overtakeLastDirectionTime = 0L                     // 上次超车方向的时间(ms)，用于反向变道冷却
var overtakeInProgress = false                         // 超车变道进行中
var overtakeTriggerStableTime = 0L                     // 触发条件连续满足起始时间(ms)
const val OVERTAKE_WATCHDOG_TIMEOUT = 35000L           // 超车卡死看门狗超时(ms)
var overtakeWatchdogSince = 0L                         // 看门狗起始时刻(ms)

// -----------------------------
// 前车 cut-in(插队)检测运行态
//   有车并入时 drel 会突降、vrel 瞬间很负；识别后进入抑制窗口，窗口内不触发超车，
//   避免把插队瞬态当成"前车慢"而立即变道。
// -----------------------------
var prevLeadDrel: Int? = null                          // 上一周期的前车距离(m)
var prevLeadPresent = false                            // 上一周期是否有前车
var cutInSuppressUntil = 0L                            // cut-in 抑制窗口截止时间(ms)
var lastCutInTime = 0L                                 // 最近一次判定 cut-in 的时间(ms)
var cutInReason = ""                                   // 最近一次 cut-in 判定说明(诊断用)
var overtakeLastReason = ""                            // 上次记录的决策原因(用于去重日志)
var overtakeLastLogTime = 0L                           // 上次记录决策原因的时间(ms)

// -----------------------------
// 导航(车道领航)接管粘滞窗口
//   导航一旦有靠边/变道意图(或已发命令、或变道状态机在动作)，就获得一段优先权，
//   期间超车变道不得下发命令。
//   原因(实车证据)：导航引导会在 KEEP/变道 之间反复抖动，原实现只看当前一帧的意图，
//   抖动回 KEEP 的那一帧超车就会"乘虚而入"发命令，出现导航变道与超车变道
//   各自下发命令、互相打架(同一方向连续两条变道命令)。
// -----------------------------
var naviTakeoverUntil = 0L
const val NAVI_TAKEOVER_HOLD_MS = 3000L

// -----------------------------
// 有"推荐车道/禁行车道"时禁止超车(超车设置页两个独立开关，默认都开)
//   导航车道数组里出现 "X"(禁行车道) 或 "*"(推荐车道) → 直接不允许超车。
//   实时判定，不走上面的导航接管粘滞窗口(车道引导消失即恢复超车)。
//   背景：原 isStopPyOvertake 只把这两种情况写进 py_overtake_disable(已无消费方)，
//         真正拦超车的只有 decideOvertakeLane 里的"目标车道禁行"一条，推荐车道不拦。
//         这里把两者一起接回超车禁令，并可随时用开关关掉。
//   2026-10-06：按需求把原来的一个总开关拆成两个，可分别设置 ——
//         禁行车道(X)是"去了就违规"的硬约束，推荐车道(*)只是导航建议，
//         两者严格程度不同，单独控制更灵活。
// -----------------------------
var overtake_block_on_blocked_lane = true   // 有禁行车道(X)时禁止超车
var overtake_block_on_suggest_lane = true   // 有推荐车道(*)时禁止超车

// 本帧导航车道的特征标志(由 isStopPyOvertake 填充，供 autoOvertake 判定)
//   与 py_overtake_disable 分开：那个标志还混着靠边/岔路/雷达离线等原因
var navLaneHasBlocked = false    // 有禁行车道(X)
var navLaneHasSuggested = false  // 有推荐车道(*)

// 当前是否处于"导航接管"(含粘滞窗口)
fun naviTakeoverActive(): Boolean = System.currentTimeMillis() < naviTakeoverUntil

// -----------------------------
// 变道命令序号(导航与超车共用同一个递增源)
//   CP 侧按 carrotIndex 是否变化判断"这是新命令"，值相同会被当成重复命令丢弃。
//   导航(laneChangeCmdIndex)与超车(overtakeCmdIndex)原来各维护一套计数器，
//   且都用时间戳低位初始化(启动时间接近就撞号)，实车日志里出现过两条链路使用
//   同一个 index 的情况(导航 17:03:51 index=...155，超车 17:04:09 index=...155)。
//   这里统一到一个递增源，彻底避免撞号。
// -----------------------------
private var laneCmdIndexSeq = (System.currentTimeMillis() % 1_000_000_000L).toInt()
private val laneCmdIndexLock = Any()

fun nextLaneCmdIndex(): Int = synchronized(laneCmdIndexLock) { ++laneCmdIndexSeq }

// -----------------------------
// 变道安全门"手写版兼容"总开关(默认开，设置页"宽松变道条件"默认勾选)
//   打开后，变道安全门使用 9-13 手写版(提交 65982ce1)的判据集合，一条命令回到原来的手感：
//     原车前侧雷达(-2) / 原车 BSD 后盲区(-4) / 激光侧方(-8，不含前角·后角)
//     / 视觉明确实线(-1，按 left_lane_type==1 直接采信)
//   并且：
//     · 不做侧向去抖(判安全立即放行，旧版是零延时)
//     · 不含"车道线判据不可用(-128)"
//     · 不含"综合盲区(-16)"(blind_l/r 及摄像头/车身分解来源)
//     · 不含激光自算时距/TTC(-32/-64)
//   用途：与当前严格版做 A/B 对比，定位到底哪条新判据让变道变迟钝。
// -----------------------------
var safety_legacy_mode = true

// -----------------------------
// 高速是否把最右一条车道当"应急车道"预留(不作为靠边/变道目标)
//   默认 false = 恢复 9-13 手写版行为：靠边可一路靠到最右可通行车道。
//   置 true = f42fbe3 的行为：高速靠边最多只到倒数第二条。
//   背景(实车 2026-09-27)：高德下发的车道数组是"可通行的导航车道"，并不含
//   应急车道，所以"预留最后一条"会把最右的正常车道也排除，表现为
//   "高速该靠边、右侧明明还有一条车道却完全不动"。
// -----------------------------
var highway_reserve_rightmost_lane = false

// -----------------------------
// 行车日志落盘总开关(默认开；设置页"行车日志(调试用)"默认勾选)
//   控制三类行车日志是否**写文件**(主日志 AmapNavi/app/yyyy-MM-dd.log)：
//     · NavSnap     领航现场快照(引导/车道/决策/命令号)
//     · LaneDebug   关键事件(靠边意图/播报/阻止变道/命令下发)
//     · RadarCards  雷达卡片
//   关掉后不再写盘(仍打 logcat)，用于调试完成后长期使用，避免每天十几 MB。
//   注：与 app_log(UI 原始日志)相互独立；超车日志仍由超车页「记录」按钮单独控制。
// -----------------------------
var drive_log_en = true

// -----------------------------
// 实线判据"临匝道放宽"(默认开)
//   背景(实车 2026-09-28 11:55 高速出口)：匝道分流的导流线(俗称"鱼骨线")常被识别成
//   实线，导航明确要求进匝道时若被实线拦住就会**直接错过匝道** —— 当日连续 8 次
//   "侧面(RIGHT)实线阻止变道"，从距路口 474m 拦到 0m。
//   放宽条件(仅对**导航变道**生效；超车仍严格)：
//     ① 已进入"进匝道距离 + solid_relax_margin_m"范围(用户设定：进匝道距离前 15m)
//     ② 或 连续岔路(当前与下一步引导都是岔路，且下一步距离 ≤ fork_chain_dist_m)
//        —— 这种路口最容易出现鱼骨线被误判为实线
//   放宽只解除**实线**这一条，盲区/激光/雷达判据照常生效。
//   默认关闭(false)，避免导航临近转弯/切高速时把实线伪装成虚线发给 C3 导致越实线变道。
// -----------------------------
var solid_relax_en = false
var solid_relax_margin_m = 15f   // (已废弃，仅保留兼容旧 prefs)
var fork_chain_dist_m = 500      // 连续岔路判定：下一步岔路距离的上限
// "临匝道放宽"窗口 = 进匝道距离(fork_dist_h / fork_dist_l) + **本偏移量**(m)。
//   以"进匝道距离"为基准做偏移：该距离本身会随道路类型/用户设置变化，
//   用偏移量可自动跟随，不必两头对参数。
//   窗口内**同时**解除三件事(三者同源，见 solidLineRelaxed)：
//     ① 实线判据(App 安全门 -1 + 发往 CP 的线型 0)
//     ② 激光盲区(通知 CP 屏蔽激光来源，见 calcLidarSuppress)
//     ③ "车辆已靠边"抑制(该侧≤1条车道+实线 → 压成 KEEP 的那条)
//   背景：导航给的"最右"是**可通行车道**，而视觉最右是应急车道，两者差一条 ——
//   导航会一路要求变到"最右可通行车道"，被实线/已靠边压制就会错过匝道。
//   设为 0 = 关闭该窗口(只保留连续岔路判定)。
var solid_relax_offset_h = 10    // 高速偏移量(等效窗口 = fork_dist_h + 本值，默认 10m)
var solid_relax_offset_l = 5     // 公路偏移量(等效窗口 = fork_dist_l + 本值，默认 5m)

// -----------------------------
// "车辆已靠边"抑制变道(设置页开关，默认开)
//   含义：该侧"实线 + (高速时)该侧车道数<=1"持续 5 秒 → 判定已到最边(应急车道/路沿) →
//        禁止继续往该方向变道，并播报"车辆已靠最左/最右边"。
//   设计意图：防止实线抖动成虚线后立即变道进应急车道(右侧)或冲上路边。
//   两个方向的路沿性质不同，判据也不同：
//     · 公路·左 / 高速·左：左侧是路沿(无车道) → 只看实线
//     · 高速·右：右侧可能是应急车道 → 实线 **且右侧车道数<=1**
//     · 公路·右：右侧是路沿(无应急车道) → 本就不做该判定
//   关闭后：不做该判定，始终允许继续变道(仅靠实线/盲区判据保护)。
//   解除：临匝道放宽窗口内自动解除(与实线放宽同源，见 solidLineRelaxed)。
// -----------------------------
var last_lane_suppress_en = true

// -----------------------------
// 靠边 / 新车道 的两个判定时间(通用设置页可调)
//   · last_lane_suppress_s：车辆已靠边判定时间(秒，默认 5)
//       该侧实线持续这么久才判定"已靠边"并禁止继续往该侧变道。
//       调大 = 更不容易被判靠边；调小 = 更快判定。
//   · new_lane_appear_s：出现新车道判定时间(秒，默认 0 = 按模式自动)
//       >0：该侧变成虚线/出现车道后持续这么久 → 允许继续往该侧变道；
//        0：沿用原逻辑按导航模式自动(激进 1s / 常规 2s / 保守 5s)。
// -----------------------------
var last_lane_suppress_s = 5
var new_lane_appear_s = 0

// 上面两个"秒"参数的毫秒形态(判定处直接使用)
fun lastLaneSuppressMs(): Long = (last_lane_suppress_s * 1000L).coerceAtLeast(500L)

fun MainActivity.newLaneAppearThresholdMs(): Long =
    if (new_lane_appear_s > 0) new_lane_appear_s * 1000L
    else when {
        nav_mode >= 3 -> 5000L
        nav_mode == 2 -> 2000L
        else -> 1000L
    }

// -----------------------------
// 最近一次实际"发给 CP"的线型值(由 KeepAliveService.sendLaneType 写入)
//   只用于 publishLaneTypeIfChanged()：放宽状态(实线→虚线发布)一变就立即补发一帧，
//   不必等视觉帧。避免"安全门已放行、命令已下发，CP 手里却还是实线 → 停在 Prepare"。
//   Int.MIN_VALUE = 尚未发布过。
// -----------------------------
var lastPubLaneL = Int.MIN_VALUE
var lastPubLaneR = Int.MIN_VALUE

// 最近一次实际发给 CP 的"临时屏蔽激光盲区"标志(左/右)
//   与 lastPubLane* 同一用途：任一变化都立即补发一帧(见 publishLaneTypeIfChanged)，
//   保证屏蔽与**恢复**都及时(恢复同样走这条通道，不依赖视觉帧)。
var lastPubSupL = false
var lastPubSupR = false

// 全量逐帧记录(调试用，默认关)：开启后每个决策周期把一帧现场写到 logcat(OvtFrame) 和超车日志文件
//   由调试后门 adb broadcast 控制：--es cmd frame --es val on/200ms
var overtakeFullFrameLog = false
var overtakeFullFrameIntervalMs = 200L
var overtakeFullFrameLastTime = 0L

// -----------------------------
// 端到端模拟注入(仅调试用，由 DebugReceiver cmd=sim 启动)
//   simScene 非空时，naviProcess 每个周期把该场景的一帧状态灌进 opStateManager，
//   用于在无车环境下验证变道/超车决策(见 SimScenes.kt)。
// -----------------------------
var simScene: String? = null                           // 当前模拟场景名
var simHoldUntil = 0L                                  // 模拟结束时间(ms)
var simTick = 0L                                       // 已注入帧数
// 模拟会临时改动导航车道与相关开关，启动时保存、结束时恢复
var simSavedNavLane: NavLane? = null
var simSavedSuggestLaneEn = false
var simSavedDisLaneEn = false
// 模拟前的领航开关(超车场景会关领航、领航场景会开)：模拟结束后恢复
var simSavedAppNavi = false
var simSavedAppRoadNavi = false
var simAtcStartTick = -1L

// -----------------------------
// 决策侧本车道索引 + 返回原车道 / 动态冷却 / 变道校验 / 网页超车设置（自用户定制版融合）
// -----------------------------
var decisionEgoIdx = -1
var decisionEgoIdxTs = 0L

var overtakeNetLaneChanges = 0
var overtakeOriginalLane = 0
var overtakeReturn = OvertakeReturnState()
var overtakeFollowStartTime = 0L
var overtakeConsecutiveFailures = 0
var overtakeSuccessCount = 0
var overtakeLastResult = ""

var lcSnapLane = 0
var lcSnapSteer = 0f
var lcSnapDir = 0
var lcMaxSteerDelta = 0f
var lcVerifyNote = ""

var overtakeUiActivityRef: java.lang.ref.WeakReference<MainActivity>? = null
fun currentMainActivity(): MainActivity? = overtakeUiActivityRef?.get()

var webReturnToLane = false
var webManualLaneCount: Int? = null
var webRoadTypeManual: String? = null
var webManualRoadType = ""
var webLaneCountMode = LANE_MODE_AUTO
var autoDetectedHighway = false

var systemAutoControl = 0
var lastOpControlTime = 0L

// -----------------------------
// 超车诊断面板运行态(测试用，可随时开关)
//   面板把每次决策的输入/阶段/两侧评估/结论汇总显示在界面上，
//   便于测试时直接截图或复制反馈。
// -----------------------------
var overtakeDebugEnable = false                        // 面板显示开关
var overtakeDebugNaviFlag = false                      // 最近一次导航是否在控制中(领航)
var overtakeDebugStage = ""                            // 最近一次决策所处阶段
var overtakeDebugDecision = ""                         // 最近一次决策结论
var overtakeDebugReason = ""                           // 最近一次决策原因
var overtakeDebugLastText = ""                         // 上次刷新到UI的完整文本
var overtakeDebugLastHead = ""                         // 上次刷新到UI的顶栏文本(相同则不重复setText)
var overtakeDebugLastTextTime = 0L                     // 上次刷新详情文本的时间(ms，用于限速)
var overtakeDebugLastTime = 0L                         // 上次刷新UI的时间(ms)
