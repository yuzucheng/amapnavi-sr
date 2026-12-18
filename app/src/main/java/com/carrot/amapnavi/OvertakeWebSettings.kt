package com.carrot.amapnavi

import android.content.Context
import android.util.Log
import org.json.JSONObject

/* ============================================================================
 * 原版超车界面（web_interface.html）里那一整套设置的落地
 *
 * 界面上一共 4 组会真正影响决策的开关/参数，这里全部接管：
 *   1) /params     10 个超车参数      → 覆盖 OvertakeParams 里对应的那几项
 *   2) /overtake   auto / autol       → 高速自动超车 / 普通道路自动超车总开关
 *   3) /overtake   return             → 返回原车道开关
 *   4) /config     road_type / lane_count_mode / lanes → 道路类型与车道总数
 *
 * 【关键设计 1：自定义是显式状态，不是"存了值就等于生效"】
 *   界面一打开就带着原版默认值（而且有「恢复默认」按钮）。如果只要 /params
 *   被调用过就一律覆盖，那么用户什么都没改、甚至点了「恢复默认」，App 的三档
 *   模式（激进/常规/保守）也会被悄悄架空 —— 这就是典型的"两套配置打架"。
 *   所以这里规定：**只有当用户改出来的值 ≠ 原版默认值时才算自定义**；
 *   点「恢复默认」= 把控制权交还给「超车模式」档位，语义干净。
 *
 * 【关键设计 2：道路类型只有一个出口】
 *   bHighWay 是全局唯一的道路类型真源，网页的手动锁定只在
 *   updateRoadCateField 这一个出口叠加，避免"界面显示高速、决策按普通道路跑"。
 *
 * 【关键设计 3：车道总数只认一个值】
 *   navi_lane_cnt < 0 表示由高德+视觉自动算，>= 1 表示网页锁定。
 *   界面上「自动/手动/OP」三档里，只有 manual 锁定，auto 与 op 都交还自动。
 * ==========================================================================*/

/** 车道数模式：与网页滑块一致（0=手动 1=自动 2=OP） */
const val LANE_MODE_MANUAL = "manual"
const val LANE_MODE_AUTO = "auto"
const val LANE_MODE_OP = "op"

/**
 * 手动车道数上限。
 * 早期版本按"一般道路最多 5 条"截断，结果导航给出 9 车道时界面只能显示 5 条，
 * 自车道位置也跟着算错。这里放宽到 12（再宽的道路实际不存在），只做数据合法性兜底。
 */
const val MAX_LANE_COUNT = 12

/**
 * 边缘(路沿)判定阈值：某一侧的车道宽度小于这个值，就认为"那边已经没有可通行的车道了"。
 * 用于：① 不再往该方向发变道指令 ② 界面把该侧边界画成黄色实线。
 * 与 OpState.visionLaneCalc 里的计数口径(2.0m)保持一致，避免两边结论打架。
 */
const val EDGE_MIN_LANE_WIDTH = 2.0f

/** 车道线类型：黄色实线(道路最外侧路沿)。HMI 按它画黄线，区别于车道之间的白实线/虚线 */
const val LANE_LINE_YELLOW_SOLID = "yellow_solid"

/** 界面上报的超车参数快照（不可变，整体替换，避免读到"改了一半"的状态） */
data class WebParams(
        val enabled: Boolean = false,              // true = 处于自定义状态，参与决策
        val highwayMinSpeed: Int = 60,
        val normalMinSpeed: Int = 30,
        val speedRatio: Int = 90,                  // 百分比整数
        val followTimeGap: Float = 4.0f,
        val maxFollowTimeMin: Int = 10,
        val minLaneWidth: Float = 2.3f,
        val safeLaneWidth: Float = 2.8f,           // 仅显示/参考，不参与 App 决策
        val sideLeadDist: Float = 20f,
        val sideRelSpeed: Int = 15,
        val leadRelSpeed: Int = -3,
        // 提前(远距离)超车：界面上没给入口，但原版 /params 的 param_map 支持这几个键，
        // 默认值与 config.py 一致，便于脚本/后续界面直接下发
        val earlySpeedRatioPct: Int = 60,
        val earlyMinLeadSpeed: Int = 50,
        val earlyMinDist: Float = 30f,
        val earlyMaxDist: Float = 150f,
        val earlyMinSpeedDiff: Int = 20
)

object OvertakeWebSettings {

    private const val TAG = "WebSettings"
    private const val PREFS = "user_settings"

    // ---- 参数（/params）----
    private const val K_CUSTOM = "web_params_custom"
    private const val K_HIGHWAY_MIN = "web_highwayMinSpeed"
    private const val K_NORMAL_MIN = "web_normalMinSpeed"
    private const val K_SPEED_RATIO = "web_speedRatio"
    private const val K_FOLLOW_TIME_GAP = "web_followTimeGap"
    private const val K_MAX_FOLLOW_TIME = "web_maxFollowTime"
    private const val K_MIN_LANE_WIDTH = "web_minLaneWidth"
    private const val K_SAFE_LANE_WIDTH = "web_safeLaneWidth"
    private const val K_SIDE_LEAD_DIST = "web_sideLeadDist"
    private const val K_SIDE_REL_SPEED = "web_sideRelSpeed"
    private const val K_LEAD_REL_SPEED = "web_leadRelSpeed"
    private const val K_EARLY_SPEED_RATIO = "web_earlySpeedRatio"
    private const val K_EARLY_MIN_LEAD_SPEED = "web_earlyMinLeadSpeed"
    private const val K_EARLY_MIN_DIST = "web_earlyMinDist"
    private const val K_EARLY_MAX_DIST = "web_earlyMaxDist"
    private const val K_EARLY_MIN_SPEED_DIFF = "web_earlyMinSpeedDiff"

    // ---- 返回原车道（/overtake return）----
    private const val K_RETURN_LANE = "web_return_to_lane"

    // ---- 道路类型（/config road_type）----
    private const val K_ROAD_TYPE = "web_road_type"          // "" = 自动
    private const val K_ROAD_TYPE_AUTO = "web_road_type_auto"

    // ---- 车道总数（/config lane_count_mode / lanes）----
    private const val K_LANE_COUNT = "web_lane_count"        // <=0 = 自动
    private const val K_LANE_MODE = "web_lane_count_mode"

    // 原版界面的出厂默认值：saveParams 里用它判断"用户到底改没改"。
    // 【注意】HTML 里 followTimeGap 有两个"默认值"：初始值是 4，
    // 但「恢复默认」按钮写死成 3.5 —— 两个都算默认，否则点恢复默认会误判成自定义。
    private val DEFAULT = WebParams()
    // 用 List 而不是 FloatArray：数组上的 `x in arr` 在新版 Kotlin 里解析不稳定，
    // 换成集合语义明确、各版本都一致
    private val DEFAULT_GAPS = listOf(4.0f, 3.5f)

    @Volatile
    var params: WebParams = WebParams()
        private set

    private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** App 启动时调用：恢复网页界面上保存过的全部设置 */
    fun load(context: Context) {
        loadParams(context)
        loadWebConfig(context)
    }

    private fun loadParams(context: Context) {
        val p = prefs(context)
        params = WebParams(
                enabled = p.getBoolean(K_CUSTOM, false),
                highwayMinSpeed = p.getInt(K_HIGHWAY_MIN, DEFAULT.highwayMinSpeed),
                normalMinSpeed = p.getInt(K_NORMAL_MIN, DEFAULT.normalMinSpeed),
                speedRatio = p.getInt(K_SPEED_RATIO, DEFAULT.speedRatio),
                followTimeGap = p.getFloat(K_FOLLOW_TIME_GAP, DEFAULT.followTimeGap),
                maxFollowTimeMin = p.getInt(K_MAX_FOLLOW_TIME, DEFAULT.maxFollowTimeMin),
                minLaneWidth = p.getFloat(K_MIN_LANE_WIDTH, DEFAULT.minLaneWidth),
                safeLaneWidth = p.getFloat(K_SAFE_LANE_WIDTH, DEFAULT.safeLaneWidth),
                sideLeadDist = p.getFloat(K_SIDE_LEAD_DIST, DEFAULT.sideLeadDist),
                sideRelSpeed = p.getInt(K_SIDE_REL_SPEED, DEFAULT.sideRelSpeed),
                leadRelSpeed = p.getInt(K_LEAD_REL_SPEED, DEFAULT.leadRelSpeed),
                earlySpeedRatioPct = p.getInt(K_EARLY_SPEED_RATIO, DEFAULT.earlySpeedRatioPct),
                earlyMinLeadSpeed = p.getInt(K_EARLY_MIN_LEAD_SPEED, DEFAULT.earlyMinLeadSpeed),
                earlyMinDist = p.getFloat(K_EARLY_MIN_DIST, DEFAULT.earlyMinDist),
                earlyMaxDist = p.getFloat(K_EARLY_MAX_DIST, DEFAULT.earlyMaxDist),
                earlyMinSpeedDiff = p.getInt(K_EARLY_MIN_SPEED_DIFF, DEFAULT.earlyMinSpeedDiff)
        )
    }

    /** 恢复「返回原车道 / 道路类型 / 车道总数」三项，并同步到运行态 */
    fun loadWebConfig(context: Context) {
        val p = prefs(context)
        // 出厂默认与原版 config.py 一致：返回原车道默认关闭
        webReturnToLane = p.getBoolean(K_RETURN_LANE, false)
        webRoadTypeManual = p.getString(K_ROAD_TYPE, null).let {
            if (it.isNullOrEmpty()) null else it
        }
        webManualRoadType = webRoadTypeManual ?: ""
        val lanes = p.getInt(K_LANE_COUNT, -1)
        // 上限跟着 MAX_LANE_COUNT：原来这里写 1..5，9 车道的道路读回来会被判成非法、
        // 直接退回自动，界面就显示不出真实车道数
        webManualLaneCount = if (lanes in 1..MAX_LANE_COUNT) lanes else null
        webLaneCountMode = p.getString(K_LANE_MODE, LANE_MODE_AUTO) ?: LANE_MODE_AUTO
        if (webLaneCountMode != LANE_MODE_MANUAL) webManualLaneCount = null

        // 网页上锁定了道路类型/车道数时，不能干等高德下次推送才生效 ——
        // 车停在原地不动时高德可能很久不回调。这里就地刷一次运行态。
        currentMainActivity()?.let { act ->
            act.runOnUiThread {
                act.bHighWay = applyWebRoadTypeOverride(isHighway(act.naviState.roadcate ?: -1))
                if (webManualLaneCount != null) navi_lane_cnt = webManualLaneCount ?: -1
            }
        }

        Log.i(TAG, "恢复网页设置: 道路类型=${webRoadTypeManual ?: "自动"} " +
                "车道=${webManualLaneCount ?: "自动"}(${webLaneCountMode}) " +
                "返回原车道=$webReturnToLane 参数自定义=${params.enabled}")
    }

    // ------------------------------------------------------------------
    // 1) /params —— 10 个超车参数
    // ------------------------------------------------------------------

    /**
     * 判断这一组参数是否"等于某个基准"（用于决定要不要标记为自定义）。
     * 只比较网页界面上**可编辑**的那 9 个决策字段：
     *   highwayMinSpeed / normalMinSpeed / speedRatio / followTimeGap / maxFollowTimeMin /
     *   minLaneWidth / sideLeadDist / sideRelSpeed / leadRelSpeed
     * 排除：
     *   - safeLaneWidth：界面派生量(=minLaneWidth+0.5)、不参与决策；
     *   - early* 五个字段：网页没有入口编辑（原版 /params 才支持），UI 保存时不会发回，
     *     它们永远停留在上一次持久化的值(默认=DEFAULT)，拿来跟档位预设比只会误判成"已自定义"。
     * followTimeGap 额外允许落在 DEFAULT_GAPS(4.0/3.5) 里 —— 这是「恢复默认」按钮发回的值，
     * 应视为与出厂默认等价，避免把"恢复默认"误判成自定义。
     */
    private fun WebParams.matchesBaseline(base: WebParams): Boolean {
        return highwayMinSpeed == base.highwayMinSpeed &&
                normalMinSpeed == base.normalMinSpeed &&
                speedRatio == base.speedRatio &&
                (followTimeGap in DEFAULT_GAPS || kotlin.math.abs(followTimeGap - base.followTimeGap) < 0.01f) &&
                maxFollowTimeMin == base.maxFollowTimeMin &&
                minLaneWidth == base.minLaneWidth &&
                sideLeadDist == base.sideLeadDist &&
                sideRelSpeed == base.sideRelSpeed &&
                leadRelSpeed == base.leadRelSpeed
    }

    fun saveParams(context: Context, body: JSONObject) {
        val cur = params

        fun intOf(key: String, def: Int): Int =
                if (body.has(key)) body.optInt(key, def) else def

        fun floatOf(key: String, def: Float): Float =
                if (body.has(key)) body.optDouble(key, def.toDouble()).toFloat() else def

        val next = WebParams(
                enabled = false, // 下面按"是否与默认值一致"重算
                highwayMinSpeed = intOf("highwayMinSpeed", cur.highwayMinSpeed),
                normalMinSpeed = intOf("normalMinSpeed", cur.normalMinSpeed),
                speedRatio = intOf("speedRatio", cur.speedRatio),
                followTimeGap = floatOf("followTimeGap", cur.followTimeGap),
                maxFollowTimeMin = intOf("maxFollowTime", cur.maxFollowTimeMin),
                minLaneWidth = floatOf("minLaneWidth", cur.minLaneWidth),
                safeLaneWidth = floatOf("safeLaneWidth", cur.safeLaneWidth),
                sideLeadDist = floatOf("sideLeadDist", cur.sideLeadDist),
                sideRelSpeed = intOf("sideRelSpeed", cur.sideRelSpeed),
                leadRelSpeed = intOf("leadRelSpeed", cur.leadRelSpeed),
                earlySpeedRatioPct = intOf("earlyOvertakeSpeedRatio", cur.earlySpeedRatioPct),
                earlyMinLeadSpeed = intOf("earlyOvertakeMinLeadSpeed", cur.earlyMinLeadSpeed),
                earlyMinDist = floatOf("earlyOvertakeMinDistance", cur.earlyMinDist),
                earlyMaxDist = floatOf("earlyOvertakeMaxDistance", cur.earlyMaxDist),
                earlyMinSpeedDiff = intOf("earlyOvertakeMinSpeedDiff", cur.earlyMinSpeedDiff)
        )

        // 只有真正偏离"当前档位预设"或"出厂默认"才算自定义：
        //  - 点「保存参数设置」时如果啥也没改（界面显示的就是当前档位预设/默认），不应被标记成自定义，
        //    否则一切模式切换都会被冻结（之前激进/保守档一点保存就废掉切模式，就是这个原因）。
        //  - 点「恢复默认」发回的是出厂默认值，等于 DEFAULT，同样不算自定义，模式切换恢复正常。
        val modeBaseline = modePresetAsWebParams(loadOvertakeMode(context))
        val custom = !(next.matchesBaseline(DEFAULT) || next.matchesBaseline(modeBaseline))

        val saved = next.copy(enabled = custom)
        prefs(context).edit().apply {
            putBoolean(K_CUSTOM, custom)
            putInt(K_HIGHWAY_MIN, saved.highwayMinSpeed)
            putInt(K_NORMAL_MIN, saved.normalMinSpeed)
            putInt(K_SPEED_RATIO, saved.speedRatio)
            putFloat(K_FOLLOW_TIME_GAP, saved.followTimeGap)
            putInt(K_MAX_FOLLOW_TIME, saved.maxFollowTimeMin)
            putFloat(K_MIN_LANE_WIDTH, saved.minLaneWidth)
            putFloat(K_SAFE_LANE_WIDTH, saved.safeLaneWidth)
            putFloat(K_SIDE_LEAD_DIST, saved.sideLeadDist)
            putInt(K_SIDE_REL_SPEED, saved.sideRelSpeed)
            putInt(K_LEAD_REL_SPEED, saved.leadRelSpeed)
            putInt(K_EARLY_SPEED_RATIO, saved.earlySpeedRatioPct)
            putInt(K_EARLY_MIN_LEAD_SPEED, saved.earlyMinLeadSpeed)
            putFloat(K_EARLY_MIN_DIST, saved.earlyMinDist)
            putFloat(K_EARLY_MAX_DIST, saved.earlyMaxDist)
            putInt(K_EARLY_MIN_SPEED_DIFF, saved.earlyMinSpeedDiff)
            apply()
        }
        params = saved
        Log.i(TAG, "超车参数已保存(自定义=$custom): 高速最低=${saved.highwayMinSpeed} " +
                "普通最低=${saved.normalMinSpeed} 巡航比=${saved.speedRatio}% " +
                "跟车时距=${saved.followTimeGap}s 跟车超时=${saved.maxFollowTimeMin}min")
    }

    // ------------------------------------------------------------------
    // 2) /overtake auto / autol —— 两个自动超车总开关
    // ------------------------------------------------------------------

    /**
     * 自动超车总开关。
     * 写 SharedPreferences（与「超车设置」页同一份文件，APP 重启后依然生效）
     * + 同步到当前 Activity 的运行态（立刻生效，不用重启 APP）。
     */
    fun saveAutoSwitch(context: Context, highway: Boolean, value: Boolean) {
        val key = if (highway) "app_overtake" else "app_road_overtake"
        prefs(context).edit().putBoolean(key, value).apply()
        // 运行态同步到主线程改：这两个字段会被 UI 线程（设置页）与决策线程同时读
        currentMainActivity()?.let { act ->
            act.runOnUiThread {
                if (highway) act.app_overtake = value else act.app_road_overtake = value
            }
        }
        Log.i(TAG, "${if (highway) "高速" else "普通道路"}自动超车=$value")
    }

    // ------------------------------------------------------------------
    // 2.4) 冷启动复位（取代原来的「超车总开关/总闸」）
    //
    //   「总开关」已按用户要求整块移除：高速开/公路开本身就是最终开关，
    //   再多一层总闸反而让"要不要点两次"变得含糊。
    //   现在改用这里做安全兜底——每次冷启动把三个"会主动发变道指令"的开关
    //   一律复位成关，必须人工确认后才允许自动超车。
    // ------------------------------------------------------------------

    /**
     * APP 冷启动时调用：把「高速超车 / 普通道路超车 / 返回原车道」复位为关闭。
     *
     * 只动这三个安全开关；超车模式、道路类型、车道数、自定义参数等一律不动，
     * 仍然按原来的持久化行为保留。
     */
    fun resetSwitchesOnBoot(context: Context) {
        prefs(context).edit()
                .putBoolean("app_overtake", false)
                .putBoolean("app_road_overtake", false)
                .putBoolean(K_RETURN_LANE, false)
                .apply()
        webReturnToLane = false
        // 同步清掉 MainActivity 的运行态字段：这两个字段不在 loadUserSettings 里从
        // prefs 恢复（本来就是"每次冷启动强制关"），所以这里一并刷成 false，
        // 否则盘上显示"关"而内存还是上次的值，判定会不一致。
        currentMainActivity()?.let { act ->
            act.runOnUiThread {
                act.app_overtake = false
                act.app_road_overtake = false
            }
        }
        Log.i(TAG, "冷启动复位：高速超车/普通道路超车/返回原车道 = 关（需手动开启）")
    }

    // ------------------------------------------------------------------
    // 2.5) /overtake mode —— 超车模式(1=激进 2=常规 3=保守)
    //   用户要求能在超车界面里直接切，不用回到 App 设置页。
    //   存的 key 与设置页(OvertakeSettingActivity)完全一致，两边共享同一个值。
    // ------------------------------------------------------------------
    fun saveOvertakeMode(context: Context, act: MainActivity?, value: Int) {
        val v = value.coerceIn(1, 3)
        prefs(context).edit().putInt("overtake_mode", v).apply()
        act?.overtake_mode = v      // 立即生效，不用重启
        Log.i(TAG, "超车模式=$v")
    }

    fun loadOvertakeMode(context: Context): Int =
        prefs(context).getInt("overtake_mode", 2).coerceIn(1, 3)

    // ------------------------------------------------------------------
    // 3) /overtake return —— 返回原车道开关
    // ------------------------------------------------------------------

    /**
     * 「返回原车道」开关：只有一个真源 webReturnToLane，
     * OvertakeReturn.overtakeReturnEnabled() 直接读它，不会出现
     * "设置里关了、App 还在往回变道"。
     */
    fun saveReturnSwitch(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(K_RETURN_LANE, value).apply()
        val old = webReturnToLane
        webReturnToLane = value
        // 关掉时清账：不再惦记往回变
        if (old && !value) {
            currentMainActivity()?.resetOvertakeReturn("网页关闭返回原车道")
        }
        Log.i(TAG, "返回原车道=$value")
    }

    // ------------------------------------------------------------------
    // 4) /config road_type —— 道路类型（高速/普通公路）
    // ------------------------------------------------------------------

    /**
     * @param type "highway"/"normal"，null 表示回到自动
     * @param auto true=跟随高德自动判定
     */
    fun saveRoadType(context: Context, type: String?, auto: Boolean) {
        val oldIsHighway = webRoadTypeManual == "highway"
        val newIsHighway = if (auto) null else (type == "highway")
        val oldManual = webRoadTypeManual

        webRoadTypeManual = if (auto) null else type
        webManualRoadType = webRoadTypeManual ?: ""
        prefs(context).edit().apply {
            putString(K_ROAD_TYPE, webRoadTypeManual ?: "")
            putBoolean(K_ROAD_TYPE_AUTO, auto)
            apply()
        }

        // 立即刷新运行态：让 bHighWay 当下就跟着变，不用等高德下次推送
        currentMainActivity()?.let { act ->
            act.runOnUiThread {
                val base = isHighway(act.naviState.roadcate ?: -1)
                act.bHighWay = applyWebRoadTypeOverride(base)
            }
        }

        // 与 Python 版一致：从高速切到普通道路时清掉"返回原车道"记账
        val newHighway = webRoadTypeManual?.let { it == "highway" }
        if (oldManual == "highway" && newHighway == false) {
            currentMainActivity()?.resetOvertakeReturn("网页切换为普通道路")
        }
        Log.i(TAG, "道路类型=${webRoadTypeManual ?: "自动"}(${if (auto) "自动" else "手动"})" +
                " 原highway=$oldIsHighway")
    }

    // ------------------------------------------------------------------
    // 4) /config lane_count_mode / lanes —— 车道总数
    // ------------------------------------------------------------------

    /** 车道数模式：只有 manual 会锁定车道数，auto 与 op 都交还给自动计算 */
    fun saveLaneCountMode(context: Context, mode: String) {
        val m = when (mode) {
            LANE_MODE_MANUAL -> LANE_MODE_MANUAL
            LANE_MODE_OP -> LANE_MODE_OP
            else -> LANE_MODE_AUTO
        }
        webLaneCountMode = m
        val editor = prefs(context).edit()
        if (m != LANE_MODE_MANUAL) {
            webManualLaneCount = null
            navi_lane_cnt = -1                       // 交还给高德/视觉自动算
            editor.putInt(K_LANE_COUNT, -1)
        } else {
            // 回到手动模式：优先用上次手填的缓存；
            // 首次（无缓存）则沿用当前自动检测到的车道数（navi_lane_cnt 在自动模式下
            // 由高德/视觉持续刷新为真实值），避免毫无征兆地跳到上限 12 条。
            // 实在拿不到真实值（如未定位）再退化为 3 这个稳妥中间值，让用户用 +/- 微调。
            val saved = prefs(context).getInt(K_LANE_COUNT_MANUAL_CACHE, -1)
            if (saved in 1..MAX_LANE_COUNT) {
                webManualLaneCount = saved
                navi_lane_cnt = saved
            } else {
                val live = navi_lane_cnt
                val start = if (live in 1..MAX_LANE_COUNT) live else 3
                webManualLaneCount = start
                navi_lane_cnt = start
                editor.putInt(K_LANE_COUNT, start)
                editor.putInt(K_LANE_COUNT_MANUAL_CACHE, start)
            }
        }
        editor.putString(K_LANE_MODE, m).apply()
        Log.i(TAG, "车道数模式=$m 车道数=${webManualLaneCount ?: "自动"}")
    }

    /**
     * 手动车道数：真实道路多车道(城市 8~9 车道、匝道分流等)必须能如实显示，
     * 所以不设"上限截断到 5"这种拍脑袋的限制，只兜一个数据合法范围 1~12。
     * null 表示交还自动(高德 + 视觉)。
     */
    fun saveLaneCount(context: Context, lanes: Int?) {
        val v = lanes?.coerceIn(1, MAX_LANE_COUNT)
        webManualLaneCount = v
        navi_lane_cnt = v ?: -1
        prefs(context).edit().apply {
            putInt(K_LANE_COUNT, v ?: -1)
            if (v != null) putInt(K_LANE_COUNT_MANUAL_CACHE, v)
            apply()
        }
        Log.i(TAG, "车道数=${v ?: "自动"}（手动）")
    }

    /** 手动模式下的车道数缓存：切到自动再切回手动时自动恢复，不用重填 */
    private const val K_LANE_COUNT_MANUAL_CACHE = "web_lane_count_manual_cache"
}

// ----------------------------------------------------------------------
// 决策侧取值（顶层扩展，同包其它文件可直接调用）
// ----------------------------------------------------------------------

/**
 * 把界面上的自定义参数叠加到当前档位参数集上。
 * 未进入自定义状态时原样返回 —— 界面上什么都没改，就一点不影响 App。
 *
 * 映射关系（网页名 → App 参数）：
 *   高速/普通最低速度 → leadMinSpeedHighWay / leadMinSpeedRoad
 *   巡航速度比例       → cruiseRatio（同时带动提前超车的 earlySpeedRatio）
 *   跟车时距           → timeGapMax
 *   最大跟车时间(分钟) → followTimeoutMs
 *   最小车道宽度       → minLaneWidth
 *   侧前方车辆距离     → sideFrontMinDist
 *   侧方车辆速度差     → sideVrelThreshold
 *   前方车辆速度差     → vrelThreshold（同时带动提前超车的 earlyMinSpeedDiff）
 *   安全车道宽度       → 原版仅用于显示，App 侧不参与决策（保留原值）
 */
fun OvertakeParams.withWebOverrides(): OvertakeParams {
    val w = OvertakeWebSettings.params
    if (!w.enabled) return this
    val ratio = (w.speedRatio / 100f).coerceIn(0.5f, 1.0f)
    val leadRel = w.leadRelSpeed.coerceIn(-60, 0)
    return this.copy(
            leadMinSpeedHighWay = w.highwayMinSpeed.coerceIn(0, 140),
            leadMinSpeedRoad = w.normalMinSpeed.coerceIn(0, 140),
            cruiseRatio = ratio,
            timeGapMax = w.followTimeGap.coerceIn(0.5f, 10f),
            followTimeoutMs = w.maxFollowTimeMin.coerceIn(1, 120) * 60_000L,
            minLaneWidth = w.minLaneWidth.coerceIn(1.5f, 5f),
            sideFrontMinDist = w.sideLeadDist.coerceIn(5f, 80f),
            sideVrelThreshold = w.sideRelSpeed.coerceIn(0, 60),
            vrelThreshold = leadRel,
            // 提前超车在原版是**独立的一组参数**（EARLY_OVERTAKE_*），
            // 不能从巡航比推导 —— 原版 CRUISE_SPEED_RATIO=0.9 而
            // EARLY_OVERTAKE_SPEED_RATIO=0.6 就是两个完全不同的量。
            // 这里按原版 param_map 的键名各自覆盖，界面没改就保持档位值。
            earlySpeedRatio = (w.earlySpeedRatioPct / 100f).coerceIn(0.3f, 1.0f),
            earlyMinLeadSpeed = w.earlyMinLeadSpeed.coerceIn(0, 140),
            earlyMinDist = w.earlyMinDist.coerceIn(10f, 200f),
            earlyMaxDist = w.earlyMaxDist.coerceIn(30f, 250f),
            earlyMinSpeedDiff = w.earlyMinSpeedDiff.coerceIn(0, 60)
    )
}

/**
 * 本车最低超车车速(km/h)。
 * 原版界面上「高速/普通道路最低速度」就是它；App 原本是写死的 60/30 常量。
 */
fun MainActivity.overtakeMinSpeed(): Int {
    val w = OvertakeWebSettings.params
    if (!w.enabled) return if (bHighWay) 60 else 30     // 沿用 App 原有常量
    return (if (bHighWay) w.highwayMinSpeed else w.normalMinSpeed).coerceIn(0, 140)
}

/**
 * 道路类型的唯一出口：把网页上手动锁定的道路类型叠加到高德自动判定之上。
 * 与 Python 版语义一致 —— 手动只在"与自动不一致"时生效，一致就等于自动。
 */
fun applyWebRoadTypeOverride(base: Boolean): Boolean {
    autoDetectedHighway = base                       // 记下自动判定值，供 /config 比较用
    val manual = webRoadTypeManual
    if (manual.isNullOrEmpty()) return base
    return manual == "highway"
}
