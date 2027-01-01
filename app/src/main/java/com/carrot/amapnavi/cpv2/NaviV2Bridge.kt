package com.carrot.amapnavi.cpv2

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 「高德导航 → CP」的 Navi v2（7714）发布桥。
 *
 * 与旧格式（7706 发 `NaviState` 整包 JSON）互斥，由设置项 `navi_send_mode` 切换：
 *  - [MODE_LEGACY]（默认）：维持 amapnavi 原有行为，一行代码路径都不变
 *  - [MODE_NAVI_V2]：导航正文改走 7714 的 13 条 JSON 流，7706 只发心跳/命令/目的地
 *
 * 为什么放在一个 object 里而不是 Service：现有工程的状态（naviState / navLane）本来就是
 * 进程级全局变量，跟随 MainActivity 生命周期即可；这里只额外持有两条 socket。
 */
object NaviV2Bridge {
    private const val TAG = "NaviV2Bridge"

    const val PREF_MODE_KEY = "navi_send_mode"
    const val MODE_LEGACY = 0
    const val MODE_NAVI_V2 = 1
    /** 自动识别（默认）：探测 C3:7714，通则启用 Navi v2，不通则自动回退经典 7706 */
    const val MODE_AUTO = 2

    /** Route generation bump threshold: remaining distance jumping up means a re-route. */
    private const val REROUTE_JUMP_M = 800

    /** 电子眼/SDI 距离小于等于这个值认为已经驶过，要清空而不是继续下发 */
    private const val CAMERA_PASSED_DISTANCE_M = 20

    /** SDI 限速的合法范围（与 10001 的摄像头限速一致） */
    private const val MAX_SDI_LIMIT_KPH = 249

    /** 自动探测 7714 超时与同 IP 重探冷却 */
    private const val AUTO_PROBE_TIMEOUT_MS = 1000
    private const val AUTO_REPROBE_COOLDOWN_MS = 15_000L

    @Volatile
    private var mode = MODE_AUTO

    @Volatile
    private var autoDetectedV2 = false

    @Volatile
    private var probing = false

    @Volatile
    private var lastProbedHost = ""

    @Volatile
    private var lastProbeMs = 0L

    /** 用户配置的协议模式（0=强制经典7706 / 1=强制Navi v2 / 2=自动识别） */
    val configuredMode: Int get() = mode

    /** 当前实际生效的协议是否为 Navi v2 (7714) */
    val isNaviV2: Boolean get() = mode == MODE_NAVI_V2 || (mode == MODE_AUTO && autoDetectedV2)

    fun statusLabel(): String = when (mode) {
        MODE_NAVI_V2 -> "强制 Navi v2 (7714)"
        MODE_LEGACY -> "强制经典 (7706)"
        else -> if (autoDetectedV2) "自动识别 → Navi v2 (7714)" else "自动识别 → 经典 (7706)"
    }

    /** 一次高德 10001 广播解析出的导航快照（由 MainActivity 侧组装，避免这里依赖 Activity） */
    data class GuideInput(
        val navigating: Boolean,
        val dist: Int,
        val turnType: Int,
        val mainText: String,
        val nearDirName: String,
        val farDirName: String,
        val distNext: Int,
        val turnTypeNext: Int,
        val mainTextNext: String,
        val remainDistanceM: Int?,
        val remainTimeSec: Int?,
        /** 高德 ROUTE_ALL_DIS：全程距离，route.total_distance_m 的来源 */
        val totalDistanceM: Int?,
        /** 高德 ROUTE_ALL_TIME：全程预估时间，route.moved_time_sec 的来源 */
        val totalTimeSec: Int?,
        val roadType: Int?,
        val roadLimitKph: Int?,
        val policyLimitKph: Int?,
        val sdiType: Int?,
        val sdiDistanceM: Int?,
        val sdiSpeedLimitKph: Int?,
        val lat: Double?,
        val lon: Double?,
        val headingDeg: Float?,
        val speedKph: Float?,
        val roadName: String?,
        /** arrivePOILatitude / arrivePOILongitude：整条导航终点（GCJ-02） */
        val destLat: Double? = null,
        val destLon: Double? = null,
    )

    @Volatile
    private var appContext: Context? = null

    private val sources = NaviSourceTracker()
    private val ws = NaviV2WsClient()
    private val manager = NaviV2StreamManager(
        ws,
        sources,
        suppressHighwayLeftGuidance = {
            appContext?.getSharedPreferences("user_settings", Context.MODE_PRIVATE)
                ?.getBoolean(LeftGuidancePolicy.PREFERENCE_KEY, false) == true
        },
    )
    private val compact = CompactStateClient()

    /**
     * 统一高德原始电子眼类型 → CarrotPilot/TMap SDI 类型码，消除 10001/13005/10007 与 12110 码域混用：
     *  - 高德 0(固定测速) -> CP 0(固定测速)
     *  - 高德 4(流动测速) -> CP 7(流动测速，受 AutoNaviSpeedCtrlMode>=3 控制)
     *  - 高德 5/6(区间测速起/终) -> CP 4(区间测速)
     *  - 其余违章/监控/红绿灯摄像头不作为限速减速源，映射为 -1 或保留非减速码
     */
    internal fun mapAmapCameraTypeToCpSdi(rawType: Int): Int = when (rawType) {
        0 -> 0   // 固定测速
        4 -> 7   // 流动测速
        5, 6 -> 4 // 区间测速
        else -> rawType
    }

    private var scope: CoroutineScope? = null
    private var tickJob: Job? = null

    @Volatile
    private var fields = NaviFields()

    @Volatile
    private var routeGeneration = 0L

    @Volatile
    private var lastRemainDistanceM: Int? = null

    /** 内置高德 Android 导航 SDK 提供的真实全段 WGS-84 折线（优先于 Web 补线，零延迟且与 TBT 完全同源）。 */
    @Volatile
    private var sdkRoutePolylineWgs: List<Pair<Double, Double>>? = null

    /** 高德 10003 的路线指纹（全程距离:全程时间）：变了就是换了一条路线。 */
    @Volatile
    private var routeFingerprint = ""

    @Volatile
    private var started = false

    @Volatile
    private var currentHost: String = ""

    @Volatile
    private var compactHost: String = ""

    /**
     * 只读遥测链路（:7000/ws/compact_state）：在旧协议(7706)和 Navi v2(7714) 下都可安全启用，
     * 供 SR 3D 融合渲染读取 modelV2 / radarState / carState / lateralPlan，不发任何控制命令。
     */
    @Synchronized
    fun ensureCompact(host: String) {
        val h = host.trim()
        if (h.isEmpty() || h == compactHost) return
        compactHost = h
        CpNetworkBinder.setCpHost(h)
        runCatching { compact.start(h) }
            .onFailure { Log.w(TAG, "ensureCompact($h) failed: ${it.message}") }
    }

    fun compactLatest(service: String, maxAgeMs: Long = CompactStateClient.DEFAULT_TTL_MS): CompactFrame? =
        compact.latest(service, maxAgeMs)

    fun isCompactConnected(): Boolean = compact.isConnected()

    fun compactMeasuredHz(): Float = compact.measuredHz()

    /** 连续失败多少次后换下一个已知地址 */
    private const val ROTATE_AFTER_FAILURES = 2

    /** UDP 里见过的 CP 地址（可能有多台设备/多个网口） */
    private val knownHosts = LinkedHashSet<String>()
    private var hostFailures = 0

    @Volatile
    private var laneCount = 0

    // ─────────────────────────── 模式开关 ───────────────────────────

    fun loadMode(context: Context) {
        appContext = context.applicationContext
        CpNetworkBinder.init(context)
        val prefs = context.getSharedPreferences("user_settings", Context.MODE_PRIVATE)
        mode = prefs.getInt(PREF_MODE_KEY, MODE_AUTO)
        // Web 补线客户端只需要一个 applicationContext 读 Key/开关
        AmapWebRouteClient.attach(context)
    }

    fun setMode(context: Context, value: Int) {
        val clean = when (value) {
            MODE_LEGACY, MODE_NAVI_V2, MODE_AUTO -> value
            else -> MODE_AUTO
        }
        val wasV2 = isNaviV2
        mode = clean
        lastProbedHost = ""
        lastProbeMs = 0L
        if (clean == MODE_LEGACY) autoDetectedV2 = false
        context.getSharedPreferences("user_settings", Context.MODE_PRIVATE)
            .edit().putInt(PREF_MODE_KEY, clean).apply()
        // 从 v2 落回旧格式：必须主动收掉 7714，否则 CP 侧还留着旧会话
        if (wasV2 && !isNaviV2) stop()
        Log.i(TAG, "navi send mode -> $clean (0=强制7706, 1=强制7714, 2=自动识别; activeV2=$isNaviV2)")
    }

    /** 自动模式后台快速探测 C3:7714（1s 超时），通则自动切 7714，不通则平滑保持 7706。 */
    private fun triggerAutoProbe(host: String) {
        val now = System.currentTimeMillis()
        if (probing) return
        if (host == lastProbedHost && (now - lastProbeMs) < AUTO_REPROBE_COOLDOWN_MS) return
        probing = true
        lastProbedHost = host
        lastProbeMs = now
        Thread({
            try {
                val reachable = CpNetworkBinder.probeTcp(host, NaviV2Constants.DEFAULT_PORT, AUTO_PROBE_TIMEOUT_MS)
                if (mode != MODE_AUTO) return@Thread
                if (reachable) {
                    if (!autoDetectedV2) {
                        Log.i(TAG, "auto-detect: $host:7714 reachable -> switching to Navi v2 (7714)")
                    }
                    autoDetectedV2 = true
                    startV2Internal(host)
                } else {
                    if (autoDetectedV2) {
                        Log.i(TAG, "auto-detect: $host:7714 unreachable -> falling back to classic UDP 7706")
                        autoDetectedV2 = false
                        stop()
                    } else {
                        Log.i(TAG, "auto-detect: $host:7714 unreachable -> staying on classic UDP 7706")
                    }
                }
            } finally {
                probing = false
            }
        }, "NaviV2AutoProbe").apply { isDaemon = true }.start()
    }

    // ─────────────────────────── 生命周期 ───────────────────────────

    @Synchronized
    fun start(host: String) {
        val clean = host.trim()
        if (clean.isBlank()) return
        if (mode == MODE_LEGACY) return
        if (mode == MODE_AUTO) {
            if (autoDetectedV2 && started && currentHost == clean) return
            if (autoDetectedV2 && !started) {
                startV2Internal(clean)
            } else {
                triggerAutoProbe(clean)
            }
            return
        }
        startV2Internal(clean)
    }

    @Synchronized
    private fun startV2Internal(host: String) {
        if (!isNaviV2 || host.isBlank()) return
        if (knownHosts.add(host)) Log.i(TAG, "CP host learned: $host (known=${knownHosts.size})")
        // 会话建立后不再因为 UDP 里出现的其它地址（同一台 CP 可能报出多个 IP）而重建
        if (started) return
        currentHost = host
        started = true
        hostFailures = 0
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = workScope
        ws.onStateChanged = { state ->
            Log.i(TAG, "v2 state: $state (host=$currentHost)")
            when (state) {
                NaviV2ConnectionState.CONNECTED -> {
                    hostFailures = 0
                    manager.sendAppStatus(true)
                }
                NaviV2ConnectionState.RECONNECTING -> {
                    hostFailures += 1
                    if (hostFailures >= ROTATE_AFTER_FAILURES) {
                        if (mode == MODE_AUTO && knownHosts.size <= 1 && hostFailures >= 4) {
                            Log.w(TAG, "auto-detect: $currentHost:7714 repeated failures -> fallback to 7706")
                            autoDetectedV2 = false
                            stop()
                        } else {
                            rotateHost()
                        }
                    }
                }
                else -> Unit
            }
        }
        ws.onError = { message -> Log.w(TAG, "v2 error: $message") }
        ws.onSessionReady = { session ->
            Log.i(TAG, "v2 ready: session=${session.sessionId} revision=${session.revision} " +
                "streams=${session.streams.size}")
            manager.start()
            manager.sendAppStatus(true)
            publish()
        }
        CpNetworkBinder.setCpHost(host)
        ws.setTarget(host)
        ws.start()
        compact.start(host)
        tickJob = workScope.launch {
            while (isActive) {
                runCatching { publish() }
                    .onFailure { Log.w(TAG, "publish failed: ${it.message}") }
                delay(NaviV2StreamManager.CHECK_INTERVAL_MS)
            }
        }
    }

    /**
     * 连续失败后换一个已知地址再试。
     * 现场可能是两台设备同时在发 CM 包，只有其中一台跑着 carrot_navi；
     * 与其猜，不如失败就轮换，成功后就不再动。
     */
    @Synchronized
    private fun rotateHost() {
        val candidates = knownHosts.toList()
        if (candidates.size < 2) return
        val index = candidates.indexOf(currentHost)
        val next = candidates[(index + 1) % candidates.size]
        if (next == currentHost) return
        hostFailures = 0
        currentHost = next
        Log.i(TAG, "rotate CP host -> $next")
        CpNetworkBinder.setCpHost(next)
        runCatching { ws.stop() }
        runCatching { manager.stop() }
        ws.setTarget(next)
        ws.start()
        compact.start(next)
    }

    @Synchronized
    fun stop(stopCompact: Boolean = false) {
        if (stopCompact) {
            runCatching { compact.stop() }
            compactHost = ""
        }
        if (!started) return
        started = false
        tickJob?.cancel()
        tickJob = null
        runCatching { manager.stop() }
        runCatching { ws.stop() }
        scope?.let { workScope ->
            runCatching { workScope.coroutineContext[Job]?.cancel() }
        }
        scope = null
        knownHosts.clear()
        hostFailures = 0
        currentHost = ""
        AmapWebRouteClient.reset()
        sdkRoutePolylineWgs = null
        Log.i(TAG, "navi v2 stopped")
    }

    /** 由内置高德 Android SDK 写入实时算出的 WGS-84 路径折线（传 null 清空）。 */
    fun setSdkRoutePolyline(pointsWgs: List<Pair<Double, Double>>?) {
        sdkRoutePolylineWgs = pointsWgs?.takeIf { it.size >= 2 }
    }

    fun withdrawRoadLimit(){
        if(!isNaviV2)return
        sources.updateRoadSpeedLimit(null,routeGeneration,System.currentTimeMillis())
        publish()
    }
    fun sentLimitKph()=if(isNaviV2 && started)manager.sentLimitKph() else null

    private fun publish() {
        if (!started || !ws.isReady()) return
        val poly = sdkRoutePolylineWgs ?: AmapWebRouteClient.polylineFor(routeGeneration)
        manager.update(
            fields,
            amapSelected = true,
            routePolyline = poly,
        )
    }

    // ─────────────────────────── 数据入口 ───────────────────────────

    /** 高德 10001（导航信息）到达时调用。 */
    fun onGuide(input: GuideInput) {
        if (!isNaviV2) return
        val now = System.currentTimeMillis()
        if (!input.navigating) {
            onNavigationStopped()
            return
        }
        bumpGenerationIfNeeded(input.remainDistanceM, now)
        val gen = routeGeneration

        fields = NaviFields(
            isNavigating = true,
            noaRouteGeneration = gen,
            nTBTTurnType = input.turnType,
            nTBTDist = input.dist,
            szTBTMainText = input.mainText,
            szNearDirName = input.nearDirName,
            szFarDirName = input.farDirName,
            nTBTTurnTypeNext = input.turnTypeNext,
            nTBTDistNext = input.distNext,
            szTBTMainTextNext = input.mainTextNext,
            laneInfoFromCache = false,
        )

        // 各源独立时间戳：只有本次真的带了该字段才更新，避免用"整体刷新"救活旧源
        if (input.turnType >= 0 && input.dist >= 0) sources.update("guidance_current", nowMs = now)
        if (input.turnTypeNext >= 0 && input.distNext >= 0) sources.update("guidance_next", nowMs = now)
        sources.update("navigation_status", nowMs = now)
        sources.updateGuideExtras(AmapGuideExtras(gen, now, totalTimeSec = input.totalTimeSec))

        // 车速与位置解耦：高德(0,0)坐标时位置无效，但车速仍然有效
        sources.updateMapSpeed(input.speedKph?.toDouble(), now)

        input.remainDistanceM?.let { remain ->
            sources.updateRoute(
                AmapRouteSource(
                    remainingDistanceM = remain.takeIf { it > 0 },
                    remainingTimeSec = input.remainTimeSec?.takeIf { it > 0 },
                    totalDistanceM = input.totalDistanceM?.takeIf { it > 0 },
                    routeGeneration = gen,
                    receivedAtMs = now,
                )
            )
        }
        input.roadType?.let { sources.updateRoadCategory(it, gen, now) }
        sources.updateRoadSpeedLimit(input.roadLimitKph,gen,now,input.policyLimitKph,now)

        // SDI：只发可判定的三段（类型/距离/限速），block 细节留空
        val sdiType = input.sdiType
        val sdiDist = input.sdiDistanceM
        if (sdiType != null && sdiType >= 0 && sdiDist != null && sdiDist >= 0) {
            sources.updateSdi(
                AmapSdiSource(
                    type = mapAmapCameraTypeToCpSdi(sdiType),
                    distanceM = sdiDist,
                    speedLimitKph = input.sdiSpeedLimitKph?.takeIf { it > 0 },
                    routeGeneration = gen,
                    receivedAtMs = now,
                ),
                routeGeneration = gen,
                receivedAtMs = now,
            )
        }

        // 位置：高德是 GCJ-02，下发前必须转 WGS-84
        val lat = input.lat
        val lon = input.lon
        if (lat != null && lon != null) {
            val wgs = CoordinateConverter.gcj02ToWgs84(lat, lon)
            sources.updatePosition(
                NaviPositionSample(
                    latitude = wgs.first,
                    longitude = wgs.second,
                    headingDeg = input.headingDeg?.toDouble(),
                    speedKph = input.speedKph?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 },
                    roadName = input.roadName.orEmpty(),
                    receivedAtMs = now,
                ),
                mapMatched = true,
            )
        }

        // 短期补线：origin 优先手机 GPS（WGS-84→GCJ-02），终点用广播的 arrivePOI。
        // 每条 10001 只做条件判断，真正的 HTTP 在客户端内部节流/事件驱动。
        // 严格 fix（≤30m）优先；室内只有 40~100m 的 WiFi 定位时退到宽松档，
        // 否则 origin 为空会导致路径规划连 HTTP 都不发（skip: no_origin_lat）。
        val phoneGcj = PhoneLocationClient.latestGcj(nowMs = now)
            ?: PhoneLocationClient.latestLooseGcj(nowMs = now)
        if (sdkRoutePolylineWgs == null) {
            AmapWebRouteClient.onGuide(
                generation = gen,
                navigating = true,
                latGcj = phoneGcj?.first ?: input.lat,
                lonGcj = phoneGcj?.second ?: input.lon,
                destLatGcj = input.destLat,
                destLonGcj = input.destLon,
                curRoadName = input.roadName,
                nextRoadName = input.nearDirName,
            )
        }
    }

    /** 手机自身 GPS：写入 v2 的 vehicle 位置源（CP 侧落到 external_navi）。 */
    fun onPhoneFix(fix: PhoneFix) {
        if (!isNaviV2) return
        sources.updatePhoneGpsPosition(
            NaviPositionSample(
                latitude = fix.latitude,
                longitude = fix.longitude,
                headingDeg = fix.headingDeg,
                speedKph = fix.speedKph,
                receivedAtMs = fix.receivedAtMs,
            )
        )
        sources.update("vehicle", nowMs = fix.receivedAtMs)
    }

    /** 高德 60073 红绿灯倒计时：接入 Navi v2 traffic_signal 流。 */
    fun onTrafficSignal(status: Int?, direction: Int?, countdownSec: Int?) {
        if (!isNaviV2) return
        val now = System.currentTimeMillis()
        sources.updateNavigationSignal(status, direction, countdownSec, routeGeneration, now)
    }

    /** 高德 13012（车道图）到达时调用。 */
    fun onLane(lanes: List<AmapLaneInfo>?) {
        if (!isNaviV2) return
        val now = System.currentTimeMillis()
        laneCount = lanes?.size ?: 0
        // 高德车道图数组顺序未与 CP 的 index 语义核对过，这里只保证"自洽顺序"：
        // CP 当前只用 turn_info 的长度，不按码位画箭头，所以顺序错位不会画出错方向。
        sources.updateLaneDisplay(lanes, routeGeneration, now)
        if (lanes != null) sources.update("lane_current", nowMs = now)
    }

    /**
     * 高德 10065 定位广播：写入高德位置源。
     *
     * 位置与车速解耦：定位包缺 SPEED 时只更新位置，
     * 不能把上一次的车速一起清掉。
     */
    fun onPosition(lat: Double, lon: Double, speedKph: Double?, headingDeg: Double?) {
        if (!isNaviV2) return
        val now = System.currentTimeMillis()
        // 高德是 GCJ-02，下发给 CP 之前必须转 WGS-84
        val wgs = CoordinateConverter.gcj02ToWgs84(lat, lon)
        sources.updatePosition(
            NaviPositionSample(
                latitude = wgs.first,
                longitude = wgs.second,
                headingDeg = headingDeg,
                speedKph = speedKph,
                receivedAtMs = now,
            ),
            mapMatched = true,
        )
        sources.updateMapSpeed(speedKph, now)
    }

    /**
     * 高德 10042 导航状态：结束要立刻撤流，不能等 10001 超时。
     * 开始时只刷新状态源，代次由下一条 10001 的 freshStart 分支递增。
     */
    fun onNavigationState(isNavigating: Boolean) {
        if (!isNaviV2) return
        if (!isNavigating) {
            onNavigationStopped()
            return
        }
        sources.update("navigation_status", nowMs = System.currentTimeMillis())
    }

    /**
     * 高德 10003 路线信息：指纹变化 = 换路线 → 代次 +1。
     * 全程距离也在这里拿（10001 的 ROUTE_ALL_DIS 是备用来源）。
     */
    fun onRouteInfo(distanceM: Int, totalTimeSec: Int?) {
        if (!isNaviV2) return
        val fingerprint = "$distanceM:${totalTimeSec ?: -1}"
        if (fingerprint != routeFingerprint) {
            routeFingerprint = fingerprint
            routeGeneration += 1L
            // 上一条路线的剩余里程不能再拿来判"是否重规划"
            lastRemainDistanceM = null
            sources.resetGuideDisplay(System.currentTimeMillis())
            AmapWebRouteClient.onRouteGenerationChanged(routeGeneration)
            Log.i(TAG, "route generation -> $routeGeneration (route_info_changed)")
        }
        sources.updateRouteTotal(distanceM)
    }

    /**
     * 高德 10019 地图状态：导航结束/到达目的地的独立事件源。
     * EXTRA_STATE: 9=导航结束，25=巡航结束，39=到达目的地，
     * 40=导航中（实测本机模拟导航时最常见，22/40 次）。
     */
    fun onMapState(state: Int) {
        if (!isNaviV2) return
        when (state) {
            9, 39 -> onNavigationStopped()
            //25=巡航结束：巡航态还没接，暂时只记录
            25 -> Log.i(TAG, "amap cruise ended (state=25)")
            //导航中：刷新一下状态源，别让 navigation_status 靠 10001 续期
            40 -> sources.update("navigation_status", nowMs = System.currentTimeMillis())
        }
    }

    /**
     * 高德 12110 限速/区间测速。
     *
     * 「键存在」不等于「数值有效」：空/0/负值也会带键进来，
     * 只看 hasExtra 会把一次空广播当成"区间进行中"。
     * 判定口径与 navipilot 一致：必须至少有一个正的剩余/总长度。
     */
    fun onSpeedLimitInfo(
        limitKph: Int?,
        endDistanceM: Int?,
        intervalDistanceM: Int?,
        startDistanceM: Int?,
        averageKph: Int?,
    ) {
        if (!isNaviV2) return
        val now = System.currentTimeMillis()
        val gen = routeGeneration
        val inSection = (endDistanceM != null && endDistanceM > 0) ||
            (intervalDistanceM != null && intervalDistanceM > 0)
        if (!inSection) return

        //SDI：type=4（区间测速进行中），distance=到区间终点的剩余距离
        sources.updateSdi(
            AmapSdiSource(
                type = 4,
                distanceM = endDistanceM ?: 0,
                speedLimitKph = limitKph?.takeIf { it > 0 },
                routeGeneration = gen,
                receivedAtMs = now,
                blockType = 2,
                sectionType = 2,
                blockDistanceM = intervalDistanceM,
            ),
            routeGeneration = gen,
            receivedAtMs = now,
        )
        //区间流：CP 靠它决定区间限速是否生效
        val progress = if (intervalDistanceM != null && intervalDistanceM > 0 && startDistanceM != null) {
            (startDistanceM.toDouble() / intervalDistanceM).coerceIn(0.0, 1.0)
        } else {
            null
        }
        sources.updateSection(
            remainingM = endDistanceM?.toDouble(),
            averageKph = averageKph?.toDouble(),
            progress = progress,
            speedLimitKph = limitKph,
            routeGeneration = gen,
            nowMs = now,
        )
    }

    /**
     * 高德 13005 电子眼：主 SDI 的独立来源（10001 之外）。
     *
     * 距离 ≤20m 表示已经驶过该电子眼，要清空而不是继续下发，
     * 否则 CP 会一直对着一个已经过去的摄像头减速。
     */
    fun onCameraInfo(type: Int?, distanceM: Int?, speedLimitKph: Int?) {
        if (!isNaviV2) return
        val now = System.currentTimeMillis()
        val gen = routeGeneration
        if (type == null || type < 0) return
        if (distanceM == null || distanceM <= CAMERA_PASSED_DISTANCE_M) {
            sources.updateSdi(null, gen, now)
            sources.updateSection(null, null, null, null, gen, now)
            return
        }
        sources.updateSdi(
            AmapSdiSource(
                type = mapAmapCameraTypeToCpSdi(type),
                distanceM = distanceM,
                speedLimitKph = speedLimitKph?.takeIf { it in 1..MAX_SDI_LIMIT_KPH },
                routeGeneration = gen,
                receivedAtMs = now,
            ),
            routeGeneration = gen,
            receivedAtMs = now,
        )
    }

    /**
     * 高德 10007 SDI Plus：次级 SDI（第二个摄像头/电子眼）。
     * 距离过近同样按"已驶过"清空。
     */
    fun onSdiPlusInfo(type: Int?, distanceM: Int?, speedLimitKph: Int?) {
        if (!isNaviV2) return
        val now = System.currentTimeMillis()
        val gen = routeGeneration
        if (type == null || type < 0 || distanceM == null || distanceM <= CAMERA_PASSED_DISTANCE_M) {
            sources.updateSdi(null, gen, now, secondary = true)
            return
        }
        sources.updateSdi(
            AmapSdiSource(
                type = mapAmapCameraTypeToCpSdi(type),
                distanceM = distanceM,
                speedLimitKph = speedLimitKph?.takeIf { it in 1..MAX_SDI_LIMIT_KPH },
                routeGeneration = gen,
                receivedAtMs = now,
            ),
            routeGeneration = gen,
            receivedAtMs = now,
            secondary = true,
        )
    }

    /** 导航结束 / 超时：把所有导航类源一起作废。 */
    fun onNavigationStopped() {
        if (!isNaviV2) return
        sdkRoutePolylineWgs = null
        if (!fields.isNavigating) return
        fields = NaviFields(noaRouteGeneration = routeGeneration)
        laneCount = 0
        lastRemainDistanceM = null
        sources.stopNavigation()
        AmapWebRouteClient.reset()
    }

    /**
     * 路线代次：新建导航或剩余里程突然变大（重新规划）时 +1，并清空旧引导。
     * CP 靠这个值丢弃"上一条路线的迟到包"，所以必须跳变而不能沿用。
     */
    private fun bumpGenerationIfNeeded(remainDistanceM: Int?, now: Long) {
        val previous = lastRemainDistanceM
        val freshStart = !fields.isNavigating
        val rerouted = previous != null && remainDistanceM != null &&
            remainDistanceM - previous > REROUTE_JUMP_M
        if (freshStart || rerouted) {
            routeGeneration += 1L
            sources.resetGuideDisplay(now)
            Log.i(TAG, "route generation -> $routeGeneration (fresh=$freshStart rerouted=$rerouted)")
        }
        // 客户端内部按代次判断是否需要撤销；首次导航也要同步一次，避免沿用上一程几何
        AmapWebRouteClient.onRouteGenerationChanged(routeGeneration)
        lastRemainDistanceM = remainDistanceM
    }

    // ─────────────────────────── 诊断 ───────────────────────────

    /**
     * 状态栏用的短文本（控件是固定宽度单行，别放太长的内容）。
     * 完整信息看 [debugSnapshot]。
     */
    fun statusText(): String {
        val v2 = ws.debugSnapshot()
        val state = when (v2.optString("state", "-")) {
            "CONNECTED" -> "已连"
            "NEGOTIATING" -> "协商"
            "CONTROL_CONNECTING" -> "连接中"
            "RECONNECTING" -> "重连"
            "DISCONNECTED" -> "断开"
            else -> "-"
        }
        val present = manager.debugSnapshot().optInt("presentCount", 0)
        return "V2:$state 流:$present"
    }

    fun debugSnapshot(): JSONObject = JSONObject().apply {
        put("mode", mode)
        put("started", started)
        put("host", currentHost)
        put("routeGeneration", routeGeneration)
        put("laneCount", laneCount)
        put("ws", ws.debugSnapshot())
        put("streams", manager.debugSnapshot())
        put("compact", compact.debugSnapshot())
        put("webRoute", AmapWebRouteClient.debugSnapshot())
        put("phoneGps", PhoneLocationClient.debugSnapshot())
    }

    /** 7000 只读遥测（不参与任何决策，仅供现场诊断/后续扩展） */
    fun carStateSample(): CompactFrame? = compact.latest("carState")

    /** 供 SR 融合界面读取高德多源新鲜快照（电子眼 / 区间测速 / 多相位红绿灯）。 */
    fun sourceSnapshot(): NaviSourceTracker.Snapshot = sources.snapshot()
}
