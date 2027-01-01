package com.carrot.amapnavi

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet4Address
import java.net.NetworkInterface
import com.google.gson.Gson
import android.util.Log
import kotlinx.coroutines.*
import org.json.JSONObject
import android.view.WindowManager
//import android.os.PowerManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.ValueCallback
import android.view.View
import androidx.core.view.children
import android.view.ViewGroup
import java.security.MessageDigest
import android.provider.Settings
import java.util.Locale
import com.carrot.amapnavi.UdpDeviceActivity
import java.net.BindException
import androidx.appcompat.app.AlertDialog
import android.media.MediaPlayer
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.app.Activity
import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.net.Uri
import com.carrot.amapnavi.cpv2.NaviV2Bridge
import com.carrot.amapnavi.cpv2.PhoneLocationClient
import androidx.core.content.ContextCompat
import com.carrot.lane.LaneDetect
import com.carrot.lane.SegResult
import com.carrot.lane.inputSize
import com.carrot.lane.protoSize
import java.io.InputStream
import java.util.concurrent.Executors

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.os.*
import android.widget.*
import androidx.lifecycle.Lifecycle
import org.json.JSONArray
import java.nio.ByteBuffer

/* =========================================================
 * 主页面类（仅保留：控件/状态字段、生命周期、Service 绑定）
 *
 * 其它功能模块已按功能拆分到以下文件（均为 MainActivity 的扩展函数）：
 *   - MainActivitySettings.kt     参数设置 / 语音轮询
 *   - MainActivityUi.kt           UI 显示 / 控件交互 / 原始日志
 *   - MainActivityLaneDecision.kt 车道决策 / 超车决策
 *   - MainActivityLaneControl.kt  变道控制
 *   - MainActivityOvertake.kt     超车变道控制
 *   - MainActivityNaviProcess.kt  导航主处理 / 超时检测
 *   - MainActivityUdp.kt          UDP / 广播数据 / UI 更新
 *   - MainActivityAmap.kt         高德数据解析 / 车道级引导
 *   - NavConstants.kt             常量与枚举
 *   - AppGlobalState.kt           全局状态与 UDP 通讯变量
 *   - NavRuntimeState.kt          车道/车辆运行态全局变量
 *   - AmapUtils.kt                高德转换/描述工具函数
 *   - TimeUtils.kt                时间工具
 *
 * 注意：为了支持跨文件访问，原 private 成员已放宽为 internal。
 * ========================================================= */
//主页面类
class MainActivity : AppCompatActivity() {

    internal lateinit var layoutSystemButtons: androidx.constraintlayout.widget.ConstraintLayout
    internal lateinit var web_container: LinearLayout
    internal lateinit var tvSpeedLeft: TextView
    internal lateinit var tvNavInfo: TextView
    internal lateinit var tvDistance: TextView
    internal lateinit var tvSpeedRight: TextView

    internal lateinit var imageView: ImageView
    internal lateinit var tvDevicID: TextView
    internal lateinit var tvUdpStatus: TextView
    internal lateinit var tvNaviV2Status: TextView
    internal lateinit var tvVersion: TextView
    internal lateinit var tvServerData: TextView
    internal lateinit var tvNavData: TextView
    internal lateinit var tvCpData: TextView
    internal lateinit var rawLog: TextView
    internal lateinit var rawLogNav: TextView
    internal lateinit var webView: WebView
    internal lateinit var imageViewLayout: LinearLayout
    internal lateinit var driveWayTextView: TextView
    internal lateinit var vLaneTextViewLayout: LinearLayout
    internal lateinit var vLaneTextView: TextView
    internal lateinit var tvOvertakeDebug: TextView
    internal lateinit var tvOvertakeDebugHead: TextView
    // 超车诊断页顶部两行(照搬主界面前两行，各自独立控件不拼接)
    //   第1行：左速度(tvSpeedLeft) + 导航信息(tvNavInfo) + 距离(tvDistance) + 右速度(tvSpeedRight)
    //   第2行：导航车道(driveWayTextView) + 视觉车道(vLaneTextView)
    internal lateinit var tvOvertakeTopSpeedLeft: TextView
    internal lateinit var tvOvertakeTopNav: TextView
    internal lateinit var tvOvertakeTopDist: TextView
    internal lateinit var tvOvertakeTopSpeedRight: TextView
    internal lateinit var tvOvertakeTopNavLane: TextView
    internal lateinit var tvOvertakeTopVisLane: TextView
    // 自适应滚动用：卡片区容器 / 详情滚动区内层容器 / 页脚(日志按钮那行)
    internal lateinit var overtakeCardsWrap: LinearLayout
    internal lateinit var overtakeDetailInner: LinearLayout
    internal lateinit var overtakeLogFooter: LinearLayout
    // 日志真实落点显示(诊断页底部)
    internal lateinit var tvLogDirInfo: TextView
    internal lateinit var tvRadarFront: TextView
    internal lateinit var tvRadarMmwLeft: TextView
    internal lateinit var tvRadarMmwRight: TextView
    internal lateinit var tvRadarLidarLeftFront: TextView
    internal lateinit var tvRadarLidarRightFront: TextView
    internal lateinit var tvRadarLidarLeftRear: TextView
    internal lateinit var tvRadarLidarRightRear: TextView
    internal lateinit var tvRadarLeftBlock: TextView
    internal lateinit var tvRadarRightBlock: TextView
    internal lateinit var tvRadarEgo: TextView
    internal lateinit var layoutOvertakeDebug: LinearLayout
    internal lateinit var btnOvertakeDebug: Button
    internal lateinit var btnOvertakeDebugClose: Button
    internal var overtakeDebugRefreshJob: Job? = null
    // 雷达卡片文本的上一次输出(内容没变就不重复写日志，避免刷屏)
    internal var radarCardsLogLast: String = ""
    internal lateinit var btnAppOverTake: Button
    //private lateinit var btnLaneDetect: Button
    internal lateinit var btnNavSetting: Button
    //private lateinit var btnImportSetting: Button
    internal lateinit var btnNavState: Button
    internal lateinit var btnShowLog: Button
    internal lateinit var btnMoreButton: Button
    internal lateinit var btnIncRoadLimit: Button
    internal lateinit var btnDecRoadLimit: Button
    internal lateinit var btnResetRoadLimit: Button
    internal lateinit var btnTbtTest: Button

    // 全屏 SR + 高德车道级融合 WebView 宿主状态
    internal val boxLink by lazy { BoxLink(this) }
    internal val xz by lazy { XiaoZhi(this) }
    internal val srSplit by lazy { SrNaviSplit(this) }
    internal var srWebView: WebView? = null
    internal var btnBackToSr: Button? = null
    internal var srVisible: Boolean = true
    @Volatile internal var srWebReady: Boolean = false
    @Volatile internal var srLastNavSig: String = ""
    internal var srPushJob: Job? = null
    internal var srNavJob: Job? = null
    // 注：「安装Flask / CV2 / 车道线测试」三个按钮已移到设置页(通用设置底部按钮行)。
    //     它们依赖本页的 UDP 服务与日志视图，所以由设置页记下 AppGlobalState.pendingMainAction，
    //     回到本页后在 onResume 里消费执行，见 handlePendingMainAction()。

    //限速偏移按钮是否已完成绑定：refreshRoadLimitBtnUi() 可能在 onCreate 早期或被广播触发
    internal fun roadLimitBtnsBound(): Boolean =
        ::btnIncRoadLimit.isInitialized &&
                ::btnResetRoadLimit.isInitialized &&
                ::btnDecRoadLimit.isInitialized
    //private lateinit var rawLogCam: TextView
    internal lateinit var scrollRawLog: ScrollView
    internal lateinit var scrollRawLogNav: ScrollView
    //private lateinit var scrollRawLogCam: ScrollView
    internal lateinit var btnClearLog: Button
    internal lateinit var btnCopyLog: Button

    internal var webview_owner = 0
    internal var imageViewLayoutShowEnable = true
    internal var imageViewLayoutShow = false
    internal var imageViewLayoutHide = false

    internal var ipList: List<String> = emptyList()
    internal var currentIpIndex = 0

    internal var receiver: BroadcastReceiver? = null

    internal var isTbtTestEnabled = false
    internal var tbtTestTime = 0L

    var xState : Int =  -1
    var xTrafficState : Int =  -1
    //var xStateCnt =  0
    var xTrafficRedState = false
    var xTrafficRedStateTime = 0L
    var xTrafficRedStateTimeElapsed = 0L

    var lastUpdateTvDistanceTime = 0L

    // 新增：导航状态结构体
    internal var naviState = NaviState()
    internal var nTBTTurnStationTime = 0L
    internal var nTBTTurnTypeStation = false
    internal var nTBTTurnTypeChange = false
    internal var nTBTTurnTypeMainChange = false
    internal var nTBTTurnTypePrev: Int = -1
    internal var nTBTTurnTypeMainPrev: Int = -1
    internal var nTBTTurnTypeMain: Int = -1
    internal var nTBTTurnTypeNextMain: Int = -1
    internal var nTBTTurnType: Int = -1
    internal var nSdiTypeMain: Int = -1
    internal var nRoadLimitSpeedLast: Int = -1
    internal var nRoadLimitSpeed: Int? = -1
    internal var nRoadLimitSpeedRamp: Int = -1
    internal var nRoadLimitSpeedRampCnt: Int = 0
    internal var nTrafficCnt = -1
    internal var nTotalTrafficCnt = -1
    @Volatile internal var srSignalTime = -10000L
    @Volatile internal var srSignalDir = -1
    internal var nTrafficLightStatus = -1
    internal var nTrafficLightSeconds = -1
    internal var nTrafficSpeedLimit = -1
    internal var nTrafficSpeedLimitChange = false
    internal var navi_traffic_assist = false
    internal var cp_traffic_assist = false
    internal var redlight_traffic_assist = false
    internal var tunnel_dec_speed = true
    internal var app_speak = false
    internal var app_log = true
    internal var app_navi = false
    internal var app_road_navi = false
    internal var navi_speak = true
    internal var navi_speak_first = true
    internal var navi_blind_dec_speed = false
    internal var enable_speed_limit_up = false
    internal var py_overtake_disable = false
    internal var py_overtake_disable_prev = false
    internal var py_overtake_disable_reason = ""

    internal var suggest_lane_en = false
    internal var dis_lane_en = false
    internal var keep_left_en = false
    internal var keep_right_en = false
    internal var navi_min_speed = 20

    internal var road_median = true
    internal var road_right_first = true
    internal var lane_prob_enable = false
    internal var vision_keep_right = true
    // 转弯打灯(设置页开关名为「领航转弯(打灯)」)：公路 TurnLeft/TurnRight 引导时把动作设成
    //   LEFT_TURN/RIGHT_TURN(见 MainActivityNaviProcess 的 fork_dist_l 判断)。
    //   CP 侧并没有"转弯"命令(TURN 会被当成变道执行)，所以勾选后**只打转向灯**，
    //   不下发转弯/变道命令(见 doLaneChangeAction 的 TURN 分支)。默认关闭。
    @Volatile internal var srLaneRequest = "未请求变道"
    @Volatile internal var srLightRequest = "未请求打灯"
    internal var nav_turn = false
    internal var nav_mode = 2
    internal var smooth_speed_limit = false
    internal var naviTrafficAssistLast = false
    internal var red_light_min_speed_limit = 1
    internal var cp_min_speed_limit = 20
    internal var road_speed_limit_percent = 0
    internal var road_speed_limit_kph = 0
    internal var offset_highway = 20
    internal var offset_road = 15
    internal var min_speed_limit = 30
    internal var max_speed_limit = 130
    internal var station_dist_offset = 50
    internal var station_speed = 10
    internal var station_keep_time = 10
    internal var navi_traffic_assist_time = 10
    internal var nCameraId: Int? = -1
    internal var bCameraIdChange = false
    internal var bRoadLimitTest = false
    internal var bRoadLimitIncDec = false
    internal var nRoadLimitOffset = 0
    //上一次收到的高德有效道路限速(>0)：用于判断「高德限速变化」并自动重置手动偏移
    internal var nAmapLimitSpeedLast: Int = -1
    internal var nRoadLimitvCruiseLast: Int = -1
    internal var nRoadCateLast: Int = -1
    internal var bHighWay = false
    internal var gRoadCate: Int = 8
    internal var atc_dist_h = 2000
    internal var atc_dist_l = 500

    // -----------------------------
    // 匝道/分岔提前减速(领航参数页可设置)
    //   进匝道时高德道路限速与 OP 视觉减速都太晚，车会高速冲进匝道；
    //   这里在进匝道前把下发到 OP 的道路限速压到 ramp_slowdown_speed，
    //   由 CP 按道路限速提前把车速降下来。
    //   减速按匀减速曲线规划：dist_* 是开始减速的距离，终点是分岔距离
    //   (fork_dist_*)，到达分岔距离时刚好降到目标速度；若 dist_* 太短
    //   不足以减速，会自动把起点往外扩，避免猛减速。
    // -----------------------------
    internal var ramp_slowdown_en = true          // 总开关
    // 左岔路(左分岔)是否也提前减速：默认关。
    // 高速左分岔多数是并入另一条高速/主线分流，不是出匝道；以前把它当匝道压限速，
    // 会导致本该直行通过时莫名减速(用户反馈)。
    internal var ramp_slowdown_left_fork_en = false
    internal var ramp_slowdown_dist_h = 400       // 高速：开始减速距离(m)
    internal var ramp_slowdown_dist_l = 200       // 公路：开始减速距离(m)
    internal var ramp_slowdown_speed_h = 60       // 高速：匝道目标限速(km/h)
    internal var ramp_slowdown_speed_l = 45       // 公路：匝道目标限速(km/h)
    internal var ramp_hold_time = 6               // 进入匝道后维持减速的时间(s)
    internal var fork_dist_h = 80
    internal var fork_dist_l = 30
    internal var top_pad_dp = 5

    internal var overtake_mode = 2
    internal var vision_lane_mode = 1
    internal var app_overtake = false
    internal var app_road_overtake = false
    // 侧向变道安全：App 自算判据(默认开) / 阈值跟随 CP(默认开, 关则用 App 内置默认值)
    internal var app_lidar_self_check = true
    internal var app_thresh_follow_cp = true
    // 侧向危险阈值(不跟随 CP 时使用)：mode 0=固定距离(m) 1=绝对速度时距(s)
    internal var lidar_front_dist_mode = 0
    internal var lidar_front_dist_m = 5f
    internal var lidar_front_time_s = 1.2f
    internal var lidar_rear_dist_mode = 0
    internal var lidar_rear_dist_m = 10f
    internal var lidar_rear_time_s = 1.5f
    // 相对速度时距(s)：外推用，危险距离 = |d| - 接近速度 × 该时距
    internal var lidar_front_vrel_time_s = 4f
    internal var lidar_rear_vrel_time_s = 4f
    // 超车反向变道冷却(ms)：刚往一侧超完车后，这段时间内不允许往反方向再超车变道
    internal var overtake_reverse_cooldown_ms = 20_000L

    var tunnelEnterTime: Long? = null  // 毫秒时间戳
    var tunnelKeepTime: Long? = null  // 毫秒时间戳
    var tunnelSpeed = -1 //隧道速度

    internal val sound_handler = Handler(Looper.getMainLooper())
    internal val pollIntervalMs = 100L   // 每 100ms 检查一次
    internal var pollRunnable: Runnable? = null

    @Volatile
    internal var lastJsonToSend: String? = null
    internal var sendJob: Job? = null
    internal var appSrvSendJob: Job? = null

    //Lane Detect
    //private lateinit var laneDetector: LaneDetector
    //private lateinit var imageView: ImageView
    //private val executor = Executors.newSingleThreadExecutor() // 使用单线程池处理推理

    // 保存上一次的车道类型文本
    internal var lastDriveWayText: String = ""

    internal val uiHandler = Handler(Looper.getMainLooper())
    internal val hideRawLogRunnable = Runnable {
        setRawLogVisible(false)
    }

    internal var inSuggestLaneTime = 0L
    internal var inOvertakeSuggestLaneTime = 0L

    // ------------------- 变道控制相关 -------------------
    internal val RESEND_INTERVAL = 1000L
    internal val LANE_CHANGE_END_DELAY = 2000L
    internal val USER_CALCEL_LANE_CHANGE_LONG_DELAY = 5000L
    internal val USER_CALCEL_LANE_CHANGE_NORMAL_DELAY = 2000L
    internal val USER_CALCEL_LANE_CHANGE_FAST_DELAY = 1000L
    internal val BLIND_SPEAK_INTERVAL = 3000L
    internal val BLIND_BLINKER_INTERVAL = 500L
    // 转弯打灯(公路)只打转向灯：CP 没有转弯命令 → 没有 ATC 状态可依据，
    //   解除打灯用**导航引导距离**(见 updateTurnBlinker)，超时仅作兜底。
    internal val TURN_BLINKER_INTERVAL = 1000L       // 保持打灯的重发间隔
    internal val TURN_BLINKER_TIMEOUT = 60000L       // 超时兜底：打灯最长持续时间
    internal val TURN_BLINKER_NEXT_JUMP_M = 50f      // 引导距离回增超过该值→视为已更新为下一个引导
    internal val LANE_CHANGE_SPEAK_DELAY = 1500L
    internal val LANE_TURN_DELAY = 800L
    //导航要求的靠边/进匝道/转弯：**默认不等待**(0ms)，播报后立即下发命令。
    //  路口/匝道对时间要求高，等待会直接把路口耗过去(实车：播报等了 2.28s，
    //  命令下发时距路口只剩 40m，CP 根本来不及变道)。
    //  语音仍照常播放，只是不再等它播完；普通变道沿用 LANE_CHANGE_SPEAK_DELAY。
    //  可车上热调(想留一点余量可设 300~500)。
    internal var navi_edge_speak_delay_ms = 0L

    //导航要求的靠边/进匝道/转弯：CP 若条件不成立会停在 Prepare 不动，
    //  等满 2 秒只是白等(实车：距路口 40m 时白等 2 秒，路口直接过掉)。
    //  这里给 Prepare 更短的超时，快速失败 → 下一周期立即重试。
    //  取值依据：实车成功案例 CP 在 106~320ms 内进入 Starting，故 700ms 有约 2 倍余量。
    //  (仅对 Prepare 生效；Starting 仍用 7 秒，因为真实变道本身要 5 秒)
    internal var navi_edge_atc_timeout_ms = 700L

    //本次变道命令是否由导航要求触发(靠边/进匝道/转弯) → 决定是否用更短的超时
    internal var laneCmdForNaviEdge = false

    //高德下发的原始道路类型(ROAD_TYPE)：用于诊断"高速被判成公路"
    //  (bHighWay 由 roadcate_conv/kisHighway 换算，只认 0=高速/6=快速，取不到默认按公路)
    internal var rawRoadType = -1

    //高德 10001 的全程口径：ROUTE_ALL_DIS(全程距离,m) / ROUTE_ALL_TIME(全程预估时间,s)
    //  只给 Navi v2 的 route 流派生 total_distance_m / moved_distance_m / moved_time_sec；
    //  刻意不放进 NaviState —— NaviState.toJson() 是 Gson 全量序列化，
    //  加字段会改变 legacy 7706 的报文结构。
    internal var nRouteAllDist = -1
    internal var nRouteAllTimeSec = -1
    internal val FINISH_TIMEOUT = 10000L   // 10秒超时保护，可调整

    internal val OVERTAKE_END_DELAY = 30000L
    internal val USER_CALCEL_OVERTAKE_DELAY = 5000L
    internal val OVERTAKE_FINISH_TIMEOUT = 10000L   // 10秒超时保护，可调整

    // 超车决策参数已按“超车模式(激进/常规/保守)”分级，见 OvertakeParams 与 currentOvertakeParams()

    var laneAction: LaneChangeAction = LaneChangeAction.KEEP
    var curLaneAction: LaneChangeAction = LaneChangeAction.KEEP
    //本帧导航期望的变道方向(靠边/转弯意图)。
    //  原为 AmapNavi() 内的局部变量，提到成员以便 logNavSnapshot 落盘；
    //  语义不变——AmapNavi() 每帧开头都会把它重置为 KEEP。
    internal var laneChangeEdge: LaneChangeAction = LaneChangeAction.KEEP
    var lastValidLaneAction: LaneChangeAction = LaneChangeAction.KEEP
    var prevLaneAction: LaneChangeAction = LaneChangeAction.KEEP
    var lastTargetIdx = -1 //最后一次导航车道编号
    var lastVisualIdx = -1
    var targetLaneIdx = -1 //车辆所在的导航车道编号(从0开始，从左往右)
    var visualLaneIdx = -1 //车辆所在视觉车道编号(从0开始，从右往左)
    // 变道命令序号：CP 侧按序号是否变化来判断"是否新命令"(carrotCmdIndex 去重)，
    //   若 App 重启后从 0 重新计数，会与重启前的序号重复而被 CP 丢弃。
    //   用时间戳低位初始化，保证重启后一开始就是"新序号"。
    var laneChangeCmdIndex = (System.currentTimeMillis() % 1_000_000_000L).toInt()
    internal var laneCmdSent = false //变道命令已发送标志
    internal var laneCmdExecOk = false //变道命令已执行标志
    internal var laneCmdSentRetryCnt = 0 //变道命令重发次数
    internal var laneChangeSpeak = false //准备变道命令已发送标志
    internal var inLaneChangeFinishing = false //变道正在完成中的标志
    internal var inLaneChangeStarting = false //变道正在进行中的标志

    internal var lastCmdSendTime = 0L //上次发送变道命令的时间
    internal var lastBlindSpeakTime = 0L //上次播报盲区有车语音的时间
    internal var lastRecheckLogTime = 0L //上次打印"发送前二次检查不通过"的时间(节流用)
    internal var lastBlindDecSpeedTime = 0L //上次减速时间
    // 转弯打灯状态(CP 无转弯命令，所以只能靠导航引导距离解除 + 超时兜底)
    internal var turnBlinkerOn = false                     // 正在打转向灯
    internal var turnBlinkerAction = LaneChangeAction.KEEP // 打灯方向(LEFT_TURN/RIGHT_TURN)
    internal var turnBlinkerRefDist = 0f                   // 开始打灯时的引导距离(判断"更新为下一个引导")
    internal var turnBlinkerStartTime = 0L                 // 打灯开始时间(超时兜底用)
    internal var lastTurnBlinkerTime = 0L                  // 上次发送打灯命令的时间(重发节流)
    internal var laneSpeakTime = 0L //播报准备变道的时间点s
    internal var laneChangeStartTime = 0L //变道进行中的时间
    internal var lastAtcStateChangeTime = 0L //最后一次ATC状态变化的时间
    internal var laneSpeakDelayTime = LANE_CHANGE_SPEAK_DELAY
    internal var validLaneActionDbTime = 0L
    internal var blindDecSpeedEnable = false
    internal var blindDecSpeedPause = false
    internal var blindDecSpeedOffset = 0
    internal var lastBlindDbTime = 0L
    internal var blindSafeTime = 0L
    internal var lastBlindBlinkerTime = 0L

    internal var app_navi_valid = -1 //APP导航条件成立
    internal var atc_state_start = 0 //首次发送变道命令时的atc状态
    internal var atc_state_curr = 0 //当前的atc状态
    internal var laneActionPause = false //暂停变道动作
    internal var atcInfoShow = 0
    internal var atcInfoChange = false
    internal var app_overtake_valid = -1

    var overtakeAction: LaneChangeAction = LaneChangeAction.KEEP
    var overtakeCmdIndex = (System.currentTimeMillis() % 1_000_000_000L).toInt() //超车命令id(同 laneChangeCmdIndex 说明)
    internal var overtake_atc_state_start = 0 //首次发送变道命令时的atc状态
    internal var overtake_atc_state_curr = 0 //当前的atc状态    var overtakeChangeCmdIndex = 0 //变道命令id
    internal var overtakeActionPause = false //暂停变道动作
    internal var overtakeActionPausePrev = false //暂停变道动作
    internal var overtakeCmdSent = false //变道命令已发送标志
    internal var overtakeCmdExecOk = false //变道命令已执行标志
    internal var overtakeCmdSentRetryCnt = 0 //变道命令重发次数
    internal var overtakeSpeak = false //准备变道命令已发送标志
    internal var inOvertakeFinishing = false //变道正在完成中的标志
    internal var inOvertakeStarting = false //变道正在进行中的标志

    internal var lastOvertakeCmdSendTime = 0L //上次发送变道命令的时间
    internal var lastOvertakeBlindSpeakTime = 0L //上次播报盲区有车语音的时间
    internal var lastOvertakeRecheckLogTime = 0L //上次打印"发送前二次检查不通过"的时间(节流用)
    internal var overtakeSpeakTime = 0L //播报准备变道的时间点s
    internal var overtakeStartTime = 0L //变道进行中的时间
    internal var lastOvertakeAtcStateChangeTime = 0L //最后一次ATC状态变化的时间
    internal var overtakeSpeakDelayTime = LANE_CHANGE_SPEAK_DELAY
    //private var validLaneActionDbTime = 0L

    internal var naviDataTimeout = true
    internal var lastNaviReceiveTime = 0L
    internal var lastUdpSendTime = 0L
    internal var lastTrafficRecvTime = 0L
    internal var timeoutJob: Job? = null
    internal var isTimeout = false

    internal var lastTravelTime = System.currentTimeMillis()
    internal var travelDistTimeValid = false

    internal var lastLaneValidTime = System.currentTimeMillis()
    internal var prevlaneDetectCnt = -1
    internal var lastXTurnInfo = -1
    internal var lastNTurnDistMax = -1

    internal val HIGHWAY_LANE_LINE_TRIG_DIST_OFFSET = 20 //高速虚实线触发进匝道提前距离

    internal var lastTimeoutSendTime = 0L
    internal var recvTimeoutCnt = 0

    internal val RAW_LOG_MAX_LINES = 500

    // ICON → 方向集合映射（单字母表示）
    internal val driveWayIconMap: Map<Int, Set<String>> = mapOf(
            0 to setOf("X"),                 // 直行灰色(不直行) OK
            15 to setOf("S"),             // 直行 OK

            1 to setOf("X"),                 // 左转灰色(不左转) OK
            16 to setOf("L"),             // 左转 OK

            2 to setOf("X"),                 // 直行和左转灰色(不直行和左转) OK
            17 to setOf("S","L"),       // 直行 + 左转

            3 to setOf("X"),                 // 右转灰色(不右转) OK
            18 to setOf("R"),             // 右转 OK

            4 to setOf("X"),                 // 直行和右转灰色(不直行和不右转)
            19 to setOf("S", "R"),      // 直行 + 右转 OK

            5 to setOf("X"),                 // 掉头灰色(不掉头) OK
            20 to setOf("U"),             // 掉头 OK

            9 to setOf("X"),                 // 不直行 + 不掉头
            24 to setOf("S", "U"),      // 直行 + 掉头 OK

            11 to setOf("X"),                // 不左转 + 不掉头 OK
            26 to setOf("L", "U"),      // 左转 + 掉头 OK

            43 to setOf("L"),             // 左转 + 不掉头 OK
            44 to setOf("U"),             // 不左转 + 掉头 OK
            49 to setOf("X"),                // 不直行+ 不左转 + 不掉头 OK
            71 to setOf("S"),             // 直行+ 不左转 + 不掉头 OK
            72 to setOf("L"),             // 不直行+ 左转 + 不掉头 OK

            30 to setOf("S"),             // 直行 + 不左转 OK
            31 to setOf("L"),             // 不直行 + 左转 OK
            32 to setOf("S"),             // 直行 + 不右转 OK
            33 to setOf("R"),             // 不直行 + 右转 OK
            34 to setOf("L"),             // 左转 + 不右转 OK
            35 to setOf("R"),             // 不左转 + 右转 OK
            36 to setOf("S"),             // 直行 + 不左转不右转 OK
            37 to setOf("L"),             // 左转 + 不直行不右转 OK
            38 to setOf("R"),             // 右转 + 不直行不左转 OK
            39 to setOf("S"),             // 直行 + 不掉头 OK
            40 to setOf("U"),             // 不直行 + 掉头 OK
            54 to setOf("X"),                // 公交车道不可通行 OK
            62 to setOf("V"),              // 可变车道 OK
            89 to setOf("X"),               // 未画线，不可通行 OK
    )

    // ICON → 中文方向集合
    internal val driveWayIconMapCn: Map<Int, Set<String>> = mapOf(
            0 to setOf("XX"),                 // 直行灰色(不直行) OK
            15 to setOf("直行"),             // 直行 OK

            1 to setOf("XX"),                 // 左转灰色(不左转) OK
            16 to setOf("左转"),             // 左转 OK

            2 to setOf("XX"),                 // 直行和左转灰色(不直行和左转) OK
            17 to setOf("直行","左转"),       // 直行 + 左转

            3 to setOf("XX"),                 // 右转灰色(不右转) OK
            18 to setOf("右转"),             // 右转 OK

            4 to setOf("XX"),                 // 直行和右转灰色(不直行和不右转)
            19 to setOf("直行", "右转"),      // 直行 + 右转 OK

            5 to setOf("XX"),                 // 掉头灰色(不掉头) OK
            20 to setOf("掉头"),             // 掉头 OK

            9 to setOf("XX"),                 // 不直行 + 不掉头
            24 to setOf("直行", "掉头"),      // 直行 + 掉头 OK

            11 to setOf("XX"),                // 不左转 + 不掉头 OK
            26 to setOf("左转", "掉头"),      // 左转 + 掉头 OK

            43 to setOf("左转"),             // 左转 + 不掉头 OK
            44 to setOf("掉头"),             // 不左转 + 掉头 OK
            49 to setOf("XX"),                // 不直行+ 不左转 + 不掉头 OK
            71 to setOf("直行"),             // 直行+ 不左转 + 不掉头 OK

            30 to setOf("直行"),             // 直行 + 不左转 OK
            31 to setOf("左转"),             // 不直行 + 左转 OK
            32 to setOf("直行"),             // 直行 + 不右转 OK
            33 to setOf("右转"),             // 不直行 + 右转 OK
            34 to setOf("左转"),             // 左转 + 不右转 OK
            35 to setOf("右转"),             // 不左转 + 右转 OK
            36 to setOf("直行"),             // 直行 + 不左转不右转 OK
            37 to setOf("左转"),             // 左转 + 不直行不右转 OK
            38 to setOf("右转"),             // 右转 + 不直行不左转 OK
            39 to setOf("直行"),             // 直行 + 不掉头 OK
            40 to setOf("直行"),             // 不直行 + 掉头 OK
            54 to setOf("XX"),               // 公交车道不可通行 OK
            62 to setOf("可变"),             // 可变车道 OK
            89 to setOf("XX"),               // 未画线，不可通行 OK
    )

    internal val naviLog = StringBuilder()
    internal val trafficLog = StringBuilder()

    // ========================== 统一 UI 更新函数 ==========================
    internal var lastUiUpdateTime = 0L
    internal val UI_UPDATE_INTERVAL_MS = 100L // 100ms
    internal var pendingUiUpdateJob: Job? = null

    // 参数页「恢复」：WebView 的 <input type="file"> 选完文件后由这里把 Uri 回传
    internal var webFileChooserCallback: ValueCallback<Array<Uri>>? = null

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_WEB_FILE_CHOOSER) {
            val results = if (resultCode == Activity.RESULT_OK)
                WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            else null
            webFileChooserCallback?.onReceiveValue(results)
            webFileChooserCallback = null
        } else if (requestCode == REQUEST_SR_VOICE_SEARCH) {
            val spoken = if (resultCode == Activity.RESULT_OK) {
                data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()?.trim().orEmpty()
            } else ""
            deliverSrVoiceResult(spoken)
        }
    }

    //程序创建函数
    private var pendingPlace: String? = null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        instance = this
        overtakeUiActivityRef = java.lang.ref.WeakReference(this)
        bindSrSdkCallbacks()
        srSplit.sync()
        receivePlace(intent)
    }

    private fun receivePlace(source: Intent?) {
        if (source?.action != Intent.ACTION_SEND || source.type != "text/plain") return
        pendingPlace = source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.take(2048)?.toString()?.trim()
        deliverPlace()
    }

    internal fun deliverPlace() {
        val place = pendingPlace?.takeIf { it.isNotEmpty() } ?: return
        if (!srWebReady) return
        val web = srWebView ?: return
        pendingPlace = null
        web.evaluateJavascript("window.receivePlace(" + JSONObject.quote(place) + ")", null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receivePlace(intent)
        supportActionBar?.hide()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applySavedScreenOrientation()
        setContentView(R.layout.activity_main)
        applyImmersiveFullscreen()

        Global.deviceId = getDeviceId(this)
        instance = this
        overtakeUiActivityRef = java.lang.ref.WeakReference(this)
        if (savedInstanceState == null) {
            OvertakeWebSettings.resetSwitchesOnBoot(this)
            maybeAutoPlayBootMusic()
        }
        OvertakeWebSettings.load(this)

        //导航下发模式：0=旧格式(7706 整包 NaviState，默认) / 1=Navi v2(7714)
        NaviV2Bridge.loadMode(this)
        startPhoneLocation()
        lifecycleScope.launch(Dispatchers.IO) { OfflineLaneDb.init(applicationContext) }

        webView = findViewById(R.id.webViewSection)
        btnAppOverTake = findViewById(R.id.btnAppOverTake)
        //btnLaneDetect = findViewById(R.id.btnLaneDetect)
        btnNavSetting = findViewById(R.id.btnNavSetting)
        //btnImportSetting = findViewById(R.id.btnImportSetting)

        layoutSystemButtons = findViewById(R.id.layoutSystemButtons)
        imageViewLayout = findViewById(R.id.imageViewLinear)
        tvSpeedLeft = findViewById(R.id.tvSpeedLeft)
        tvNavInfo = findViewById(R.id.tvNavInfo)
        tvDistance = findViewById(R.id.tvDistance)
        tvSpeedRight = findViewById(R.id.tvSpeedRight)

        driveWayTextView = findViewById(R.id.driveWayTextView)
        vLaneTextViewLayout = findViewById(R.id.vLaneTextViewLayout)
        vLaneTextView = findViewById(R.id.vLaneTextView)

        layoutOvertakeDebug = findViewById(R.id.layoutOvertakeDebug)
        tvOvertakeDebug = findViewById(R.id.tvOvertakeDebug)
        tvOvertakeDebugHead = findViewById(R.id.tvOvertakeDebugHead)
        tvOvertakeTopSpeedLeft = findViewById(R.id.tvOvertakeTopSpeedLeft)
        tvOvertakeTopNav = findViewById(R.id.tvOvertakeTopNav)
        tvOvertakeTopDist = findViewById(R.id.tvOvertakeTopDist)
        tvOvertakeTopSpeedRight = findViewById(R.id.tvOvertakeTopSpeedRight)
        tvOvertakeTopNavLane = findViewById(R.id.tvOvertakeTopNavLane)
        tvOvertakeTopVisLane = findViewById(R.id.tvOvertakeTopVisLane)
        overtakeCardsWrap = findViewById(R.id.overtakeCardsWrap)
        overtakeDetailInner = findViewById(R.id.overtakeDetailInner)
        overtakeLogFooter = findViewById(R.id.overtakeLogFooter)
        tvLogDirInfo = findViewById(R.id.tvLogDirInfo)
        tvRadarFront = findViewById(R.id.tvRadarFront)
        tvRadarMmwLeft = findViewById(R.id.tvRadarMmwLeft)
        tvRadarMmwRight = findViewById(R.id.tvRadarMmwRight)
        tvRadarLidarLeftFront = findViewById(R.id.tvRadarLidarLeftFront)
        tvRadarLidarRightFront = findViewById(R.id.tvRadarLidarRightFront)
        tvRadarLidarLeftRear = findViewById(R.id.tvRadarLidarLeftRear)
        tvRadarLidarRightRear = findViewById(R.id.tvRadarLidarRightRear)
        tvRadarLeftBlock = findViewById(R.id.tvRadarLeftBlock)
        tvRadarRightBlock = findViewById(R.id.tvRadarRightBlock)
        tvRadarEgo = findViewById(R.id.tvRadarEgo)
        btnOvertakeDebug = findViewById(R.id.btnOvertakeDebug)
        btnOvertakeDebugClose = findViewById(R.id.btnOvertakeDebugClose)

        imageView = findViewById(R.id.imageView)
        tvDevicID = findViewById(R.id.tvDevicID)
        tvUdpStatus = findViewById(R.id.tvUdpStatus)
        tvNaviV2Status = findViewById(R.id.tvNaviV2Status)
        tvVersion = findViewById(R.id.tvVersion)
        tvServerData = findViewById(R.id.tvServerData)
        tvNavData = findViewById(R.id.tvNavData)
        tvCpData = findViewById(R.id.tvCpData)
        rawLog = findViewById(R.id.rawLog)
        rawLogNav = findViewById(R.id.rawLogNav)
        //rawLogCam = findViewById(R.id.rawLogCam)
        scrollRawLog = findViewById(R.id.scrollRawLog)
        scrollRawLogNav = findViewById(R.id.scrollRawLogNav)
        //scrollRawLogCam = findViewById(R.id.scrollRawLogCam)
        btnClearLog = findViewById(R.id.btnClearLog)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        btnNavState = findViewById(R.id.btnNavState)
        btnShowLog = findViewById(R.id.btnShowLog)
        btnMoreButton = findViewById(R.id.btnMoreButton)
        btnIncRoadLimit = findViewById(R.id.btnIncRoadLimit)
        btnDecRoadLimit = findViewById(R.id.btnDecRoadLimit)
        btnResetRoadLimit = findViewById(R.id.btnResetRoadLimit)
        btnTbtTest = findViewById(R.id.btnTbtTest)

        //限速偏移按钮：初始化「重置」按钮上显示的当前偏移量
        refreshRoadLimitBtnUi()

        val container = findViewById<LinearLayout>(R.id.containerLinearLayout)
        web_container = findViewById<LinearLayout>(R.id.webLinearLayout)

        //显示版本号
        val versionName = this.packageManager
            .getPackageInfo(this.packageName, 0)
            .versionName
        tvVersion.text = "V" + versionName

        startSoundPolling() // 启动声音轮询

        // 保存第1行之外控件的原始可见性
        val viewVisibilityMap = mutableMapOf<View, Int>()
        for ((index, view) in container.children.withIndex()) {
            if (index > 4) {  // 第0个子控件是顶部速度栏，保持可见
                viewVisibilityMap[view] = view.visibility
                if (view.visibility == View.VISIBLE) {
                    view.visibility = View.GONE
                }
            }
        }
        vLaneTextViewLayout.visibility = View.GONE
        //控制车道线界面是否显示
        if ((video_show && lane_show_enable > 0) || (lane_detect && lane_detect_enable > 0)) {
            if (imageViewLayout.visibility == View.GONE) {
                imageViewLayout.visibility = View.VISIBLE
            }
        } else {
            if (imageViewLayout.visibility == View.VISIBLE) {
                imageViewLayout.visibility = View.GONE
            }
        }

        var viewsAreVisible = false
        var tvNavInfoContinueClickCnt = 0
        var tvNavInfoClickCnt = 0
        var tvNavInfoClink = false
        var tvDistanceClick = true
        tvNavInfo.setOnClickListener {
            if(tvNavInfoClink == false || viewsAreVisible == true){
                tvNavInfoClickCnt += 1
            }
            tvNavInfoClink = true
            tvDistanceClick = false

            if(tvNavInfoClickCnt == 3) {
                viewsAreVisible = true
            }else if(tvNavInfoClickCnt > 3){
                viewsAreVisible = false
                tvNavInfoClickCnt = 0
                tvNavInfoClink = false
            }
            for ((view, originalVisibility) in viewVisibilityMap) {
                view.visibility = if (viewsAreVisible && originalVisibility == View.VISIBLE) View.VISIBLE else View.GONE
            }

            Log.d("UI","tvNavInfo Clicked, Cnt=$tvNavInfoClickCnt, Visible=$viewsAreVisible")
        }

        // 「安装Flask / CV2 / 车道线测试」的按钮已移到设置页(通用设置底部按钮行)，
        //   这里不再绑定点击；真正执行逻辑见下方 handlePendingMainAction() / doInstallPip()。

        tvDistance.setOnClickListener {
            if(tvDistanceClick == false && tvNavInfoClink == true){
                tvNavInfoClickCnt += 1
            }
            tvDistanceClick = true
            tvNavInfoClink = false

            Log.d("UI","tvDistance Clicked, Cnt=$tvNavInfoClickCnt, Visible=$viewsAreVisible")
        }

        val btnExportLog = findViewById<Button>(R.id.btnExportLog)

        btnExportLog.setOnClickListener {
            requestStorageThen { AppLogger.shareLogs(this) }
        }

        val btnSetting = findViewById<Button>(R.id.btnSetting)
        btnSetting.setOnClickListener {
            val intent = Intent(this, SettingActivity::class.java)
            startActivity(intent)
        }

        val btnPay = findViewById<Button>(R.id.btnPay)
        btnPay.setOnClickListener {
            val intent = Intent(this, WxPayActivity::class.java)
            startActivity(intent)
        }

        val btnScanDevice = findViewById<Button>(R.id.btnScanDevice)
        btnScanDevice.setOnClickListener {
            val intent = Intent(this, UdpDeviceActivity::class.java)
            startActivity(intent)
        }

        // 导航显示页：真实底图 + API 规划路线 + 当前车位置 + GPS 行驶轨迹
        findViewById<Button>(R.id.btnRouteCompare).setOnClickListener {
            startActivity(Intent(this, RouteCompareActivity::class.java))
        }

        btnClearLog.setOnClickListener {
            rawLog.text = ""
        }

        btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("RawLog", rawLog.text)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "主日志已复制到剪贴板", Toast.LENGTH_SHORT).show()
        }

        btnNavState.setOnClickListener {
            if (scrollRawLogNav.visibility == View.GONE) {
                scrollRawLogNav.visibility = View.VISIBLE
                btnNavState.text = "隐藏"
            } else {
                scrollRawLogNav.visibility = View.GONE
                btnNavState.text = "概览"
            }
        }

        btnShowLog.setOnClickListener {
            if (bShowRawLog == false) {
                bShowRawLog = true
                scrollRawLog.visibility = View.VISIBLE
                btnShowLog.text = "隐藏"
                web_container.visibility = View.VISIBLE
            } else {
                bShowRawLog = false
                scrollRawLog.visibility = View.GONE
                btnShowLog.text = "日志"
                web_container.visibility = View.GONE
            }
        }

        btnIncRoadLimit.setOnClickListener {
            bRoadLimitIncDec = true
            var speed = naviState.nRoadLimitSpeed
            clearRawLogUI()
            setRawLogUIVisible(true)
            if(speed != null && speed > 0) { //有限速数据
                speed -= nRoadLimitOffset
                if((speed + nRoadLimitOffset) < 140) {
                    nRoadLimitOffset += 5
                    updateRawLogUI("限速加5成功，当前限速为${speed + nRoadLimitOffset} km/h", true)
                }else{
                    updateRawLogUI("限速已加至最大${nRoadLimitOffset} km/h", true)
                }
            }else{
                if(nRoadLimitOffset < 60){
                    nRoadLimitOffset += 5
                    updateRawLogUI("限速加5成功，当前偏移${nRoadLimitOffset} km/h", true)
                }else{
                    updateRawLogUI("限速已加至最大${nRoadLimitOffset} km/h", true)
                }
            }
            refreshRoadLimitBtnUi()
            if(!bShowRawLog) {
                // 取消上一次再重新计时
                uiHandler.removeCallbacks(hideRawLogRunnable)
                uiHandler.postDelayed(hideRawLogRunnable, 5000)
            }
        }

        btnResetRoadLimit.setOnClickListener {
            nRoadLimitOffset = 0
            bRoadLimitIncDec = false
            clearRawLogUI()
            setRawLogUIVisible(true)
            updateRawLogUI("重置限速偏移成功", true)
            refreshRoadLimitBtnUi()
            if(!bShowRawLog) {
                // 取消上一次再重新计时
                uiHandler.removeCallbacks(hideRawLogRunnable)
                uiHandler.postDelayed(hideRawLogRunnable, 5000)
            }

            //测试车道数据解析
            testDriveWaySimulation()
        }

        btnDecRoadLimit.setOnClickListener {
            bRoadLimitIncDec = true
            var speed = naviState.nRoadLimitSpeed
            clearRawLogUI()
            setRawLogUIVisible(true)
            if(speed != null && speed > 0) { //有限速数据
                speed -= nRoadLimitOffset
                if((speed + nRoadLimitOffset) > 35) {
                    nRoadLimitOffset -= 5
                    updateRawLogUI("限速减5成功，当前限速为${speed - nRoadLimitOffset} km/h", true)
                }else{
                    updateRawLogUI("限速已减至最小${nRoadLimitOffset} km/h", true)
                }
            }else {
                if(nRoadLimitOffset > -60) {
                    nRoadLimitOffset -= 5
                    updateRawLogUI("限速减5成功，当前偏移${nRoadLimitOffset} km/h", true)
                }else{
                    updateRawLogUI("限速已减至最小${nRoadLimitOffset} km/h", true)
                }
            }
            refreshRoadLimitBtnUi()
            if(!bShowRawLog) {
                // 取消上一次再重新计时
                uiHandler.removeCallbacks(hideRawLogRunnable)
                uiHandler.postDelayed(hideRawLogRunnable, 5000)
            }
        }

        btnOvertakeDebug.setOnClickListener {
            val show = !overtakeDebugEnable
            setOvertakeDebugPanelVisible(show)
            btnOvertakeDebug.text = if (show) "隐藏" else "超车"
        }

        //诊断页内的关闭按钮
        btnOvertakeDebugClose.setOnClickListener {
            setOvertakeDebugPanelVisible(false)
            btnOvertakeDebug.text = "超车"
        }

        //诊断页内的"超车设置"入口：跳到超车专用设置页
        findViewById<Button>(R.id.btnOvertakeSetting).setOnClickListener {
            startActivity(android.content.Intent(this, OvertakeSettingActivity::class.java))
        }

        // 自动化测试入口：直接打开雷达诊断页
        //   adb shell am start -n com.carrot.amapnavi/.MainActivity --ez radar true
        // 原因：uiautomator 在本界面永远拿不到 idle(数据 200ms 刷新)，靠 dump 找按钮点击不可靠
        // 只在"本次显式启动"时生效：系统重建 Activity 会保留 intent，
        // 否则每次开机/恢复都会自动跳到超车诊断页
        if (savedInstanceState == null && intent?.getBooleanExtra("radar", false) == true) {
            setOvertakeDebugPanelVisible(true)
            btnOvertakeDebug.text = "隐藏"
        }
        intent?.removeExtra("radar")

        //超车专用日志：独立文件夹(AmapNavi/overtake/日期_0001.log)，与主日志(AmapNavi/app/)无关
        OvertakeLogger.init(this)
        val btnOvertakeLogToggle = findViewById<Button>(R.id.btnOvertakeLogToggle)
        val btnOvertakeLogShare = findViewById<Button>(R.id.btnOvertakeLogShare)
        val tvOvertakeLogState = findViewById<TextView>(R.id.tvOvertakeLogState)

        fun refreshOvertakeLogUi() {
            if (OvertakeLogger.enabled) {
                btnOvertakeLogToggle.text = "停止记录"
                tvOvertakeLogState.text = "超车日志:记录中 " + OvertakeLogger.todayFileName(this)
            } else {
                btnOvertakeLogToggle.text = "记录"
                tvOvertakeLogState.text = "超车日志:未记录"
            }
        }
        refreshOvertakeLogUi()

        fun doToggleOvertakeLog() {
            val on = OvertakeLogger.toggle(this)
            refreshOvertakeLogUi()
            Toast.makeText(
                this,
                if (on) "开始记录 → ${OvertakeLogger.logDirPath(this)}" +
                    "\n日志存这里，文件管理器可直接查看/发送"
                else "已停止记录，可点「发日志」导出",
                Toast.LENGTH_LONG
            ).show()
        }

        btnOvertakeLogToggle.setOnClickListener {
            //开始记录前先确保有存储权限（日志要写手机存储公共目录）；停止不需要
            if (OvertakeLogger.enabled) doToggleOvertakeLog()
            else requestStorageThen { doToggleOvertakeLog() }
        }

        btnOvertakeLogShare.setOnClickListener {
            requestStorageThen { OvertakeLogger.shareLogs(this) }
        }

        //点击模型可复制全部诊断内容，便于测试后反馈
        tvOvertakeDebug.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("OvertakeDebug", tvOvertakeDebug.text)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "超车诊断已复制", Toast.LENGTH_SHORT).show()
        }

        //点击顶栏结论同样可复制
        tvOvertakeDebugHead.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("OvertakeDebug", tvOvertakeDebug.text)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "超车诊断已复制", Toast.LENGTH_SHORT).show()
        }

        btnMoreButton.setOnClickListener {
            if(layoutSystemButtons.visibility == View.VISIBLE){
                layoutSystemButtons.visibility = View.GONE
            }else{
                layoutSystemButtons.visibility = View.VISIBLE
                refreshRoadLimitBtnUi()     //展开前先同步一次「重置」按钮上的当前偏移
                applyRoadLimitPanelHeight() //三个限速大按钮铺满剩余空间，底部留约20%
            }
        }

        btnTbtTest.setOnClickListener {
            isTbtTestEnabled = !isTbtTestEnabled  // 每次点击切换 true/false

            if (isTbtTestEnabled) {
                clearRawLog()
                btnTbtTest.text = "关闭引导测试"

                tbtTestTime = System.currentTimeMillis()
                nTBTTurnTypeMain = 14
                naviState.nTBTTurnType = convert_tbt_type(nTBTTurnTypeMain)
                naviState.nTBTDist = 500

            } else {
                btnTbtTest.text = "导航引导测试"

            }
        }

        tvDevicID.text = "软件ID: ${Global.deviceId}"

        //启动高德广播监听
        //startListening()

        //初始化WEB控件
        setupWebView()
        // 启动直接进入全屏 SR + 高德车道级融合界面
        setupSrWebView()

        // ---------- 新增启动保活服务 ----------
        val intent = Intent(this, KeepAliveService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        Log.i("MainActivity", "UdpService started")
    }

    //------------------------ 日志存储权限 ----------------------------
    // 日志优先写到手机存储 AmapNavi/ 下（主日志 app/、超车日志 overtake/，文件管理器可见、
    // 可自己挑文件发送），这需要 WRITE_EXTERNAL_STORAGE；没授权时先申请，授权/拒绝后都继续原动作
    // （拒绝也照样能用，只是回退到 app 私有目录 Android/data/<包名>/files/logs/）
    private var pendingAfterStoragePermission: (() -> Unit)? = null
    private val REQ_STORAGE_PERMISSION = 1001
    private val REQ_LOCATION_PERMISSION = 1002

    // ---------------------- 手机自身 GPS 下发 ----------------------------
    // 用手机定位替代 C3 内置 GPS（慢、易丢）。每个 fix 同时走两条通道：
    //  - 7714 的 vehicle 流（v2 主链路，CP 侧 external_navi 源，优先级最高）
    //  - 7706 纯定位包（CP 侧 phone 源；v2 断流或旧格式模式时接管）
    // 7706 纯定位包只含 latitude/longitude/heading/accuracy/gps_speed，
    // CP 的 carrot_serv.update() 里导航正文只在 nRoadLimitSpeed 存在时才更新，不会冲字段。
    private fun startPhoneLocation() {
        PhoneLocationClient.onFix = { fix ->
            runOnUiThread {
                NaviV2Bridge.onPhoneFix(fix)
                cmUdpServiceSend(
                    PhoneLocationClient.toLegacyJson(fix).toString(),
                    port = carrotManOpPort,
                )
            }
        }
        val fineGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (fineGranted) {
            PhoneLocationClient.start(this)
        } else {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
                REQ_LOCATION_PERMISSION,
            )
        }
    }

    private fun requestStorageThen(action: () -> Unit) {
        if (LogStorage.hasWritePermission(this) || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            LogStorage.reset()   // 可能刚在系统设置里授权，重新探测一次用哪个目录
            action()
            return
        }
        pendingAfterStoragePermission = action
        requestPermissions(LogStorage.STORAGE_PERMISSIONS, REQ_STORAGE_PERMISSION)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if(requestCode==9521) { xz.permission(grantResults.firstOrNull()==PackageManager.PERMISSION_GRANTED); return }
        if (requestCode == REQ_LOCATION_PERMISSION) {
            val idx = permissions.indexOf(Manifest.permission.ACCESS_FINE_LOCATION)
            val coarse = permissions.indexOf(Manifest.permission.ACCESS_COARSE_LOCATION)
            val granted = (idx >= 0 && idx < grantResults.size &&
                grantResults[idx] == PackageManager.PERMISSION_GRANTED) ||
                (coarse >= 0 && coarse < grantResults.size &&
                    grantResults[coarse] == PackageManager.PERMISSION_GRANTED)
            if (granted) PhoneLocationClient.start(this)
            else Log.w("MainActivity", "phone GPS permission denied, CP keeps its own GPS")
            return
        }
        if (requestCode != REQ_STORAGE_PERMISSION) return

        val idx = permissions.indexOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val granted = idx >= 0 && idx < grantResults.size &&
            grantResults[idx] == PackageManager.PERMISSION_GRANTED
        LogStorage.reset()   // 授权结果决定用公共目录还是私有目录，重新探测

        if (!granted) {
            Toast.makeText(
                this,
                "未授予存储权限：日志改存应用私有目录，文件管理器里可能看不到",
                Toast.LENGTH_LONG
            ).show()
        }

        val action = pendingAfterStoragePermission
        pendingAfterStoragePermission = null
        action?.invoke()
    }

    override fun onDestroy() {
        val isOwner = (instance === this)
        val keepRunning = isChangingConfigurations || !isOwner ||
            com.carrot.amapnavi.sdk.AmapSdkNavManager.isNavigating ||
            com.carrot.amapnavi.sdk.AmapSdkNavManager.keepPanel
        xz.destroy()
        srSplit.release()
        super.onDestroy()
        stopSrPushLoops()
        pendingSrResume?.let { srWebView?.removeCallbacks(it) }
        pendingSrResume = null
        srWebView?.let {
            runCatching {
                (it.parent as? ViewGroup)?.removeView(it)
                it.destroy()
            }
        }
        srWebView = null
        receiver?.let { runCatching { unregisterReceiver(it) } }
        receiver = null // FIX
        if (isOwner) {
            if (!keepRunning) {
                FloatingNavOverlay.hide()
            }
            com.carrot.amapnavi.sdk.AmapSdkNavManager.onStateChanged = null
            com.carrot.amapnavi.sdk.AmapSdkNavManager.onSearchResults = null
            com.carrot.amapnavi.sdk.AmapSdkNavManager.onToast = null
            com.carrot.amapnavi.ota.OtaUpdateManager.onStateChanged = null
            if (!keepRunning) {
                com.carrot.amapnavi.sdk.AmapSdkNavManager.destroy()
                NaviV2Bridge.stop(stopCompact = true)
                PhoneLocationClient.onFix = null
                PhoneLocationClient.stop()
            }
        }
        sendJob?.cancel()
        //cmUdpService.stop()

        pollRunnable?.let { sound_handler.removeCallbacks(it) }
        pollRunnable = null
        if (isOwner && !keepRunning) SoundPlayer.releaseAll()

        //executor.shutdown()
        if (isOwner) instance = null
    }

    // 调试后门用的当前实例引用(仅 DebugReceiver 使用，onDestroy 会清空)
    companion object {
        @Volatile
        var instance: MainActivity? = null
    }

    private var pendingSrResume: Runnable? = null

    override fun onResume() {
        super.onResume()
        instance = this
        FloatingNavOverlay.onForeground()
        overtakeUiActivityRef = java.lang.ref.WeakReference(this)
        applyImmersiveFullscreen()
        bindSrSdkCallbacks()
        srSplit.resume()
        loadUserSettings()
        OvertakeWebSettings.load(this)
        pendingSrResume?.let { srWebView?.removeCallbacks(it) }
        pendingSrResume = null
        val srWv = srWebView
        if (srWv != null && srVisible) {
            runCatching { if (::webView.isInitialized && webView.visibility == View.VISIBLE) webView.onPause() }
            runCatching {
                srWv.onResume()
                srWv.resumeTimers()
                srWv.evaluateJavascript("window.xzReceive && window.xzReceive({type:'foreground'})",null)
            }
            val task = Runnable {
                pendingSrResume = null
                if (!srVisible || isFinishing || isDestroyed) return@Runnable
                SrStateAssembler.resetHzStats()
                srWv.evaluateJavascript("window.setSrPaused && window.setSrPaused(false)", null)
                syncSrThemeAndPrefs()
                startSrPushLoops()
            }
            pendingSrResume = task
            srWv.postDelayed(task, 140L)
        } else {
            srWebView?.evaluateJavascript("window.setSrPaused && window.setSrPaused(true)", null)
            runCatching { if (::webView.isInitialized && webView.visibility == View.VISIBLE) webView.onResume() }
        }
        // 存储权限：没授权时自动申请一次(拒绝过就不再自动弹，避免每次进界面都弹框)；
        //   已授权则重置目录缓存 —— 可能刚在系统设置里开了权限，需要重新探测公共目录，
        //   否则日志会一直写在应用私有目录里(文件管理器看不到)。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (LogStorage.hasWritePermission(this)) {
                LogStorage.reset()
            } else if (!shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                requestPermissions(LogStorage.STORAGE_PERMISSIONS, REQ_STORAGE_PERMISSION)
            }
        }
        // 设置页里点了「安装Flask / CV2 / 车道线测试」后回到本页，在这里执行对应动作
        handlePendingMainAction()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    internal fun applyImmersiveFullscreen() {
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            }
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                window.insetsController?.let { ic ->
                    ic.hide(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.navigationBars())
                    ic.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    )
            }
        }
    }

    private fun applySavedScreenOrientation() {
        val mode = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
            .getString("sr_screen_orient", "auto") ?: "auto"
        val target = when (mode) {
            "land" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "port" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (requestedOrientation != target) {
            requestedOrientation = target
        }
    }

    internal fun getSrScreenOrientation(): String {
        val dm = resources.displayMetrics
        return if (dm.widthPixels >= dm.heightPixels) "land" else "port"
    }

    internal fun toggleSrScreenOrientation(): String {
        val isCurrentlyLand = getSrScreenOrientation() == "land"
        val next = if (isCurrentlyLand) "port" else "land"
        getSharedPreferences("user_settings", Context.MODE_PRIVATE)
            .edit()
            .putString("sr_screen_orient", next)
            .apply()
        requestedOrientation = if (next == "land") {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        applyImmersiveFullscreen()
        srSplit.sync()
        return next
    }

    override fun onPause() {
        OfflineLaneDb.flushLearned()
        srSplit.pause()
        pendingSrResume?.let { srWebView?.removeCallbacks(it) }
        pendingSrResume = null
        stopSrPushLoops()
        srWebView?.evaluateJavascript("window.setSrPaused && window.setSrPaused(true)", null)
        runCatching { srWebView?.onPause() }
        runCatching { if (::webView.isInitialized) webView.onPause() }
        super.onPause()
    }

    // 返回键：超车诊断页显示时先关掉诊断页；经典主界面时一键返回 SR；导航中退后台并弹悬浮窗
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (overtakeDebugEnable) {
            setOvertakeDebugPanelVisible(false)
            btnOvertakeDebug.text = "超车"
            return
        }
        if (srWebView != null && !srVisible) {
            showSrFullscreen(true)
            return
        }
        if (com.carrot.amapnavi.sdk.AmapSdkNavManager.isNavigating) {
            moveTaskToBack(true)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // -----------------------------
    // 执行设置页传来的"待执行动作"
    //   「安装Flask / CV2 / 车道线测试」三个按钮已移到设置页(通用设置底部按钮行)，
    //   但它们的实现依赖本页：UDP 服务(laneUdpServiceSend)与日志视图(rawLog)。
    //   所以设置页只记下 AppGlobalState.pendingMainAction，回到本页后在这里执行。
    //   消费后立即清空，避免切后台回来重复触发。
    // -----------------------------
    private fun handlePendingMainAction() {
        val action = pendingMainAction ?: return
        pendingMainAction = null
        when (action) {
            "install_flask" -> doInstallPip("pip install flask", "安装Flask库命令已发出，等待执行结果")
            "install_opencv" -> doInstallPip("pip install opencv-python", "安装OpenCV库命令已发出，等待执行结果")
            "lane_test" -> showLaneTestPage()
        }
    }

    // 通过 lane 通道给 openpilot 发一条 shell 命令(用于安装 python 库)
    private fun doInstallPip(cmd: String, tip: String) {
        if (laneSrvIp.isNullOrEmpty()) {
            Toast.makeText(this, "未连接openpilot，请保持在同一个局域网内!", Toast.LENGTH_SHORT).show()
            return
        }
        val strJson = JSONObject().apply {
            put("echo_cmd", cmd)
            put("port", laneAppPort)
        }.toString()
        laneUdpServiceSend(strJson, port = laneOpPort)
        clearRawLogUI()
        setRawLogUIVisible(true)
        updateRawLogUI(tip, true)
    }

    //------------------------绑定Service-------------------------------
    var keepAliveService: KeepAliveService? = null
    private var bound = false

    private val serviceConnection = object : ServiceConnection {

        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as KeepAliveService.LocalBinder
            keepAliveService = binder.getService()
            bound = true

            // ===== 注册 UDP 回调 =====
            keepAliveService?.setOnCmReceive { json, packet -> this@MainActivity.onCmUdpReceive(json, packet) }
            //keepAliveService?.setOnLaneReceive(::onLaneUdpReceive)
            //keepAliveService?.setOnNaviReceive(::onNaviUdpReceive)
            keepAliveService?.setOnStatusUpdate { this@MainActivity.onUdpStatusUpdate() }

            //keepAliveService?.laneUdpService?.sendEnable = true
            //keepAliveService?.naviUdpService?.sendEnable = true

            // ---------- 新增Lane Detect ----------
            setlaneDetectActivity(imageView, tvDevicID)

            //laneDetectFunc(this, this)
            keepAliveService?.startLaneDetect(this@MainActivity, this@MainActivity)

            //启动高德广播监听
            startListening()

            cmUdpServiceSendEnable = false
            naviUdpServiceSendEnable = true
            laneUdpServiceSendEnable = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            keepAliveService = null
        }
    }

    override fun onStart() {
        super.onStart()
        boxLink.start()
        val intent = Intent(this, KeepAliveService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        boxLink.stop()
        xz.background()
        srWebView?.evaluateJavascript("window.xzReceive && window.xzReceive({type:'background'})",null)
        if (!isFinishing && !isChangingConfigurations) {
            FloatingNavOverlay.showIfEligible(this)
        }
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
    }

    fun cmUdpServiceSend(json: String, host: String? = null, port: Int? = null) {
        keepAliveService?.sendCm(json, host, port)
    }

    fun laneUdpServiceSend(json: String, host: String? = null, port: Int? = null) {
        keepAliveService?.sendLane(json, host, port)
    }

    fun naviUdpServiceSend(json: String, host: String? = null, port: Int? = null) {
        keepAliveService?.sendNavi(json, host, port)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT,
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE,
            android.view.KeyEvent.KEYCODE_MEDIA_STOP,
            android.view.KeyEvent.KEYCODE_HEADSETHOOK -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                if (am != null) {
                    am.dispatchMediaKeyEvent(event)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun readSystemProp(key: String): String {
        return try {
            val sp = Class.forName("android.os.SystemProperties")
            val get = sp.getMethod("get", String::class.java, String::class.java)
            (get.invoke(null, key, "") as? String)?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun maybeAutoPlayBootMusic() {
        try {
            val prefs = getSharedPreferences("nav_settings", Context.MODE_PRIVATE)
            val pkg = prefs.getString("boot_auto_music_pkg", "").orEmpty().trim()
                .ifEmpty { readSystemProp("persist.amapnavi.boot_music_pkg") }
            if (pkg.isEmpty()) return

            val bootCount = try {
                android.provider.Settings.Global.getInt(contentResolver, "boot_count", -1)
            } catch (_: Throwable) { -1 }
            val lastBoot = prefs.getInt("boot_auto_music_last_boot", -2)
            if (bootCount >= 0 && lastBoot == bootCount) return
            if (bootCount < 0 && android.os.SystemClock.elapsedRealtime() > 240_000L) return
            if (bootCount >= 0) prefs.edit().putInt("boot_auto_music_last_boot", bootCount).apply()

            val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (am?.isMusicActive == true) {
                Log.i("BootMusic", "Music already active, skip launch for $pkg")
                return
            }

            val launchIntent = packageManager.getLaunchIntentForPackage(pkg) ?: run {
                Log.w("BootMusic", "Package not found: $pkg")
                return
            }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.postDelayed({
                try {
                    Log.i("BootMusic", "Force-launching $pkg on boot #$bootCount")
                    startActivity(launchIntent)
                } catch (e: Throwable) {
                    Log.w("BootMusic", "Launch failed for $pkg", e)
                    return@postDelayed
                }
                val startWaitMs = android.os.SystemClock.elapsedRealtime()
                var playKeySent = false
                fun finishToSr() {
                    try {
                        // 此时音乐已起播 (musicActive=true)，切一次桌面让原车 CarPlay 锁定「媒体」声道并绑定 SdLauncher3 媒体会话
                        val home = Intent(Intent.ACTION_MAIN).apply {
                            addCategory(Intent.CATEGORY_HOME)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(home)
                    } catch (_: Throwable) {}
                    handler.postDelayed({
                        try {
                            val back = Intent(applicationContext, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            }
                            startActivity(back)
                            Log.i("BootMusic", "Returned AmapNavi SR to foreground (musicActive=${am?.isMusicActive})")
                        } catch (e: Throwable) {
                            Log.w("BootMusic", "Return to foreground failed", e)
                        }
                    }, 900L)
                }
                val poll = object : Runnable {
                    override fun run() {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - startWaitMs
                        val active = am?.isMusicActive == true
                        if (active) {
                            Log.i("BootMusic", "Music active after ${elapsed}ms, locking Media channel via Home")
                            handler.postDelayed({ finishToSr() }, 600L)
                            return
                        }
                        if (!playKeySent && elapsed >= 3500L) {
                            playKeySent = true
                            try {
                                val now = android.os.SystemClock.uptimeMillis()
                                am?.dispatchMediaKeyEvent(
                                    android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0)
                                )
                                am?.dispatchMediaKeyEvent(
                                    android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0)
                                )
                            } catch (_: Throwable) {}
                        }
                        if (elapsed >= 10_000L) {
                            Log.w("BootMusic", "Wait music timeout (${elapsed}ms), returning to SR")
                            finishToSr()
                            return
                        }
                        handler.postDelayed(this, 500L)
                    }
                }
                handler.postDelayed(poll, 1500L)
            }, 800L)
        } catch (e: Throwable) {
            Log.w("BootMusic", "maybeAutoPlayBootMusic error", e)
        }
    }
}
