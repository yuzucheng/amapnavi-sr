package com.carrot.amapnavi.sdk

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.amap.api.location.AMapLocation
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.maps.MapsInitializer
import com.amap.api.navi.AMapNavi
import com.amap.api.navi.AimlessModeListener
import com.amap.api.navi.SimpleNaviListener
import com.amap.api.navi.model.AMapNaviDriveComfort
import com.amap.api.navi.model.AMapNaviDriveEvent
import com.carrot.amapnavi.clearSdkRoadLimit
import com.amap.api.navi.NaviSetting
import com.amap.api.navi.enums.NaviType
import com.amap.api.navi.model.AMapCalcRouteResult
import com.amap.api.navi.model.AMapLaneInfo
import com.amap.api.navi.model.AMapModelCross
import com.amap.api.navi.model.AMapNaviCameraInfo
import com.amap.api.navi.model.AMapNaviCross
import com.amap.api.navi.model.AMapNaviLocation
import com.amap.api.navi.model.AMapNaviPath
import com.amap.api.navi.model.AMapNaviRouteNotifyData
import com.amap.api.navi.model.AMapNaviTrafficFacilityInfo
import com.amap.api.navi.model.AMapServiceAreaInfo
import com.amap.api.navi.model.AimLessModeCongestionInfo
import com.amap.api.navi.model.AimLessModeStat
import com.amap.api.navi.model.NaviInfo
import com.amap.api.navi.model.NaviLatLng
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.core.ServiceSettings
import com.amap.api.services.help.Inputtips
import com.amap.api.services.help.InputtipsQuery
import com.amap.api.services.poisearch.PoiResultV2
import com.amap.api.services.poisearch.PoiSearchV2
import com.carrot.amapnavi.MainActivity
import com.carrot.amapnavi.NavLane
import com.carrot.amapnavi.RouteCompareState
import com.carrot.amapnavi.cpv2.CoordinateConverter
import com.carrot.amapnavi.cpv2.NaviV2Bridge
import com.carrot.amapnavi.cpv2.PhoneLocationClient
import com.carrot.amapnavi.dispatchSdkGuideUpdate
import com.carrot.amapnavi.navLane
import com.carrot.amapnavi.navi_lane_cnt
import com.carrot.amapnavi.updateCameraInfoState
import com.carrot.amapnavi.updateMapState
import com.carrot.amapnavi.updateNaviState
import com.carrot.amapnavi.updateNavigationStatusState
import com.carrot.amapnavi.updatePositionState
import com.carrot.amapnavi.updateRouteInfoState
import com.carrot.amapnavi.updateSdiPlusState
import com.carrot.amapnavi.updateSpeedLimitInfo
import com.carrot.amapnavi.vNavLaneText
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * 内置高德 Android 导航引擎单例（方案 B 核心）：
 *  - 彻底摆脱外部高德车机版 App，支持内置 POI 搜索 + 联想、途经点（最多 3 个）、多方案算路、
 *    路线偏好（躲避拥堵/避免收费/不走高速/高速优先）、真实 GPS 导航 & 模拟导航（可调速）、
 *    内置语音播报开关、播报路况、一键重新算路、一键退出导航；
 *  - 所有 SDK 回调（TBT/路名/限速/车道线/电子眼/区间测速/实时定位/全段路线折线）
 *    100% 原生喂给 MainActivity.updateNaviState + NavLane + RouteCompareState + NaviV2Bridge(7714)，
 *    让 SR 3D 融合渲染、C3 领航、自动超车、临匝道实线放宽、限速偏移、隧道/收费站减速全部无缝生效！
 */
object AmapSdkNavManager {
    @Volatile var voiceUntil=0L
        private set
    private fun markSpeech(text:String){
        val prefs=appContext?.let{AmapSdkConfig.readRoutePrefs(it)} ?: return
        if(prefs.innerVoiceEnabled && prefs.broadcastMode!=3){
            val now=android.os.SystemClock.elapsedRealtime()
            val end=now+(text.length*260L+950L).coerceIn(1200L,12000L)
            if(end>voiceUntil)voiceUntil=end
        }
    }
    private const val TAG = "AmapSdkNav"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var appContext: Context? = null
    @Volatile private var hostRef: WeakReference<MainActivity>? = null
    @Volatile private var initializedKey: String = ""
    @Volatile private var privacyReady: Boolean = false
    @Volatile private var naviInstance: AMapNavi? = null
    @Volatile private var naviInited: Boolean = false
    @Volatile private var locationClient: AMapLocationClient? = null

    // 当前定位（GCJ-02）与城市信息
    @Volatile var currentLatGcj: Double? = null
        private set
    @Volatile var currentLonGcj: Double? = null
        private set
    @Volatile var currentCity: String = ""
        private set
    @Volatile var currentCityCode: String = ""
        private set
    @Volatile var currentBearing: Float = 0f
        private set
    @Volatile var currentSpeedKph: Float = 0f
        private set
    @Volatile var currentSpeedUpdatedAtMs: Long = 0L
        private set
    @Volatile private var lastBgLocLat: Double = Double.NaN
    @Volatile private var lastBgLocLon: Double = Double.NaN
    @Volatile private var lastBgLocMs: Long = 0L

    fun clearArrivedState() {
        if (arrived || arrivedInSimulation) {
            arrived = false
            arrivedInSimulation = false
        }
    }

    // 导航规划与运行状态
    @Volatile var isCalculating: Boolean = false
        private set
    @Volatile var arrived=false
        private set
    @Volatile var arrivedInSimulation=false
        private set
    val keepPanel get()=isNavigating || arrived
    @Volatile var isNavigating: Boolean = false
        private set
    @Volatile var isEmulatorMode: Boolean = false
        private set
    @Volatile var activeDest: AmapSdkPoi? = null
        private set
    @Volatile var waypoints: List<AmapSdkPoi> = emptyList()
        private set
    @Volatile var routeOptions: List<AmapSdkRouteOption> = emptyList()
        private set
    @Volatile var selectedRouteId: Int = -1
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var lastVoiceText: String = ""
        private set
    @Volatile var lastStatusMsg: String = ""
        private set

    // 供 SR 3D 融合底图 & 7714 C3 实时读取的路线折线（GCJ-02 & WGS-84）
    @Volatile var activeRouteGcj: List<Pair<Double, Double>> = emptyList()
        private set
    @Volatile var activeRouteWgs: List<Pair<Double, Double>> = emptyList()
        private set
    @Volatile var activeTrackGcj: List<Pair<Double, Double>> = emptyList()
        private set
    data class SrStep(val generation:Long, val step:Int, val meters:Int, val icon:Int, val time:Long, val angle:Double?, val nextTurn:Pair<Int,Int>?, val roadCode:Int?, val signalMeters:Int?,
        val maneuverStep:Int, val slip:Int, val junctionAngle:Double?)
    @Volatile private var crossGeneration=-1L
    @Volatile private var crossMask=0
    fun srCrossVisible()=isNavigating && crossGeneration==activeRouteGeneration && crossMask!=0
    private val crossSerial=java.util.concurrent.atomic.AtomicInteger()
    private fun showJunction(bitmap:android.graphics.Bitmap?){
        val version=crossSerial.incrementAndGet()
        val generation=activeRouteGeneration
        fun publish(encoded:String){
            mainHandler.post{
                if(version==crossSerial.get() && (encoded.isEmpty() || (generation==activeRouteGeneration && isNavigating)))
                    hostRef?.get()?.srWebView?.evaluateJavascript("window.srCrossImage && window.srCrossImage('$encoded')",null)
            }
        }
        if(bitmap==null || bitmap.isRecycled){ publish("");return }
        val ratio=minOf(1f,540f/maxOf(bitmap.width,bitmap.height))
        val copy=runCatching{
            val scaled=android.graphics.Bitmap.createScaledBitmap(bitmap,(bitmap.width*ratio).toInt().coerceAtLeast(1),(bitmap.height*ratio).toInt().coerceAtLeast(1),true)
            if(scaled===bitmap) bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888,false) else scaled
        }.getOrNull() ?: return publish("")
        kotlin.concurrent.thread(name="SR-Junction"){
            try {
                val buffer=java.io.ByteArrayOutputStream()
                if(copy.compress(android.graphics.Bitmap.CompressFormat.JPEG,85,buffer))
                    publish(android.util.Base64.encodeToString(buffer.toByteArray(),android.util.Base64.NO_WRAP))
            }finally{copy.recycle()}
        }
    }
    private fun crossEvent(bit:Int,visible:Boolean){
        if(crossGeneration!=activeRouteGeneration) crossMask=0
        crossGeneration=activeRouteGeneration
        crossMask=if(visible) crossMask or bit else crossMask and bit.inv()
        Log.d("SrRoad","junction layer=$bit visible=$visible")
    }
    private data class SrLanes(val generation:Long,val declared:Boolean,val lanes:NavLane,val highlights:List<String>)
    fun srHighlight(diagram:NavLane,i:Int)=srLanes?.takeIf { it.lanes===diagram }?.highlights?.getOrNull(i)
    @Volatile private var srLanes:SrLanes?=null
    fun srLaneDiagram()=srLanes?.takeIf { isNavigating && it.generation==activeRouteGeneration }?.lanes
    @Volatile private var latestStep:SrStep?=null
    fun srStep()=latestStep?.takeIf { isNavigating && it.generation==activeRouteGeneration &&
        android.os.SystemClock.elapsedRealtime()-it.time in 0L..6000L }

    @Volatile var activeRouteGeneration: Long = 0L
        private set
    @Volatile var tripTotalDistM: Int = 0
        private set
    @Volatile var latestRemainDistM: Int = -1
        private set
    @Volatile var trafficBarSegs: List<Pair<Int, Int>> = emptyList()
        private set
    data class AmapSdkServiceArea(
        val name: String,
        val remainDistM: Int,
        val remainTimeSec: Int,
        val type: Int,
        val detail: Int,
        val poiId: String,
        val lat: Double?,
        val lon: Double?,
    )
    @Volatile private var rawServiceAreas: List<AmapSdkServiceArea> = emptyList()
    @Volatile private var serviceAreaAnchorRouteRemainM: Int = -1
    fun liveServiceAreas(): List<AmapSdkServiceArea> {
        if (!isNavigating) return emptyList()
        val items = rawServiceAreas
        if (items.isEmpty()) return emptyList()
        val anchor = serviceAreaAnchorRouteRemainM
        val curRem = latestRemainDistM
        val traveled = if (anchor > 0 && curRem >= 0) (anchor - curRem).coerceAtLeast(0) else 0
        val out = ArrayList<AmapSdkServiceArea>(minOf(items.size, 3))
        for (item in items) {
            val liveDist = item.remainDistM - traveled
            if (liveDist <= 20) continue
            val liveTime = if (item.remainDistM > 0 && item.remainTimeSec > 0) {
                (item.remainTimeSec.toDouble() * liveDist / item.remainDistM).toInt().coerceAtLeast(10)
            } else {
                item.remainTimeSec.coerceAtLeast(0)
            }
            out.add(item.copy(remainDistM = liveDist, remainTimeSec = liveTime))
            if (out.size >= 3) break
        }
        return out
    }
    @Volatile private var lastTrafficBarFetchMs: Long = 0L
    @Volatile private var curCoordIndex: Int = 0
    @Volatile private var activeRoadClass: Int = 8
    @Volatile private var activeCameraType: Int = -1
    @Volatile private var activeCameraDistM: Int = -1
    @Volatile private var activeCameraSpeedKph: Int = 0
    @Volatile private var lastGuideStep: Int = -1
    @Volatile private var lastGuideRoadName: String = ""
    @Volatile private var lastGuideIconType: Int = -1
    private val poiSearchSeq = java.util.concurrent.atomic.AtomicLong(0L)
    // 智能巡航（电子狗 AimlessMode）状态：不开导航时自动接收高德实时电子眼拍照 & 拥堵路名
    @Volatile var isCruising: Boolean = false
        private set
    @Volatile var cruiseCameraType: Int = -1
        private set
    @Volatile var cruiseCameraDistM: Int = -1
        private set
    @Volatile var cruiseCameraSpeedKph: Int = 0
        private set
    @Volatile var cruiseCameraAtMs: Long = 0L
        private set
    @Volatile var cruiseRoadName: String = ""
        private set
    @Volatile var cruiseCongestionStatus: Int = 0
        private set
    @Volatile var cruiseCongestionLenM: Int = 0
        private set
    @Volatile var cruiseCongestionAtMs: Long = 0L
        private set

    fun startCruiseIfIdle() {
        if (isNavigating || isCruising) return
        val navi = naviInstance ?: return
        runCatching {
            // 3 = CAMERA_AND_SPECIALROAD_DETECTED (电子眼 + 特殊道路设施 + 拥堵播报)
            navi.startAimlessMode(3)
            isCruising = true
            Log.i(TAG, "Amap SDK AimlessMode cruise started (electronic camera + traffic)")
        }.onFailure {
            Log.w(TAG, "startAimlessMode failed: ${it.message}")
        }
    }

    private fun stopCruise() {
        if (!isCruising) return
        isCruising = false
        cruiseCameraType = -1
        cruiseCameraDistM = -1
        cruiseCameraSpeedKph = 0
        cruiseCameraAtMs = 0L
        runCatching { naviInstance?.stopAimlessMode() }
    }
    @Volatile private var lastPolyPushMs: Long = 0L
    @Volatile private var pendingStartMode: Int = 0 // 0=仅算路预览, 1=算完直接GPS导航, 2=算完直接模拟导航

    private val trackRing = ArrayList<Pair<Double, Double>>(256)

    /** 通知前端 WebView 或原生导航页状态变化 */
    @Volatile var onStateChanged: ((JSONObject) -> Unit)? = null
    @Volatile var onSearchResults: ((JSONObject) -> Unit)? = null
    @Volatile var onToast: ((String) -> Unit)? = null
    @Volatile var onViewOptionsChanged: (() -> Unit)? = null

    // ─────────────────────────── 初始化与隐私合规 ───────────────────────────

    @Synchronized
    fun attachHost(activity: MainActivity) {
        appContext = activity.applicationContext
        hostRef = WeakReference(activity)
        ensureInitialized(activity.applicationContext, silent = true)
        if (isNavigating) {
            notifyHostStart(naviInstance?.naviPath)
        }
    }

    fun hasValidKey(context: Context): Boolean = AmapSdkConfig.readApiKey(context).isNotBlank()

    /**
     * 动态注入用户/本地配置的 Android Key，并严格在首次创建任何高德对象前声明隐私合规。
     */
    @Synchronized
    fun ensureInitialized(context: Context, forceReload: Boolean = false, silent: Boolean = false): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        val key = AmapSdkConfig.readApiKey(ctx)
        if (key.isBlank()) {
            if (!silent) notifyToast("未配置高德 Android Key，请在「设置 → 设备与密钥」填入后使用内置导航")
            return false
        }

        if (!privacyReady) {
            runCatching {
                MapsInitializer.updatePrivacyShow(ctx, true, true)
                MapsInitializer.updatePrivacyAgree(ctx, true)
                NaviSetting.updatePrivacyShow(ctx, true, true)
                NaviSetting.updatePrivacyAgree(ctx, true)
                AMapLocationClient.updatePrivacyShow(ctx, true, true)
                AMapLocationClient.updatePrivacyAgree(ctx, true)
                ServiceSettings.updatePrivacyShow(ctx, true, true)
                ServiceSettings.updatePrivacyAgree(ctx, true)
                privacyReady = true
            }.onFailure {
                Log.w(TAG, "updatePrivacy failed: ${it.message}")
            }
        }

        if (forceReload || initializedKey != key) {
            runCatching {
                MapsInitializer.setApiKey(key)
                AMapLocationClient.setApiKey(key)
                AMapNavi.setApiKey(ctx, key)
                ServiceSettings.getInstance().setApiKey(key)
                initializedKey = key
                Log.i(TAG, "Amap Android SDK key configured (len=${key.length})")
            }.onFailure {
                Log.e(TAG, "setApiKey failed: ${it.message}")
                lastError = "设置高德 Key 失败: ${it.message}"
                return false
            }
        }

        startBackgroundLocationIfNeeded(ctx)

        if (naviInstance == null) {
            runCatching {
                val navi = AMapNavi.getInstance(ctx)
                navi.addAMapNaviListener(naviListener)
                runCatching { navi.addAimlessModeListener(aimlessListener) }
                naviInstance = navi
                applyEnginePrefs(navi, AmapSdkConfig.readRoutePrefs(ctx))
                runCatching { navi.startGPS() }
                naviInited = true
                startCruiseIfIdle()
                Log.i(TAG, "AMapNavi initialized (ver=${runCatching { AMapNavi.getVersion() }.getOrDefault("?")})")
            }.onFailure {
                // x86_64 模拟器缺少 arm64/armeabi-v7a 的 libAMapSDK_NAVI .so 时会抛 UnsatisfiedLinkError
                Log.e(TAG, "AMapNavi.getInstance failed: ${it.message}")
                lastError = "导航内核加载失败（模拟器 x86 架构不支持原生导航库，请在真机/车机使用）"
                if (!silent) notifyToast(lastError)
                return false
            }
        }
        return true
    }

    @Synchronized
    private fun startBackgroundLocationIfNeeded(ctx: Context) {
        if (locationClient != null) return
        runCatching {
            val client = AMapLocationClient(ctx)
            val opt = AMapLocationClientOption().apply {
                locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
                interval = 1000L
                isNeedAddress = true
                isOnceLocation = false
            }
            client.setLocationOption(opt)
            client.setLocationListener { loc -> onAmapLocation(loc) }
            client.startLocation()
            locationClient = client
        }.onFailure {
            Log.w(TAG, "AMapLocationClient start skipped: ${it.message}")
        }
    }

    private fun onAmapLocation(loc: AMapLocation?) {
        if (loc == null || loc.errorCode != 0) return
        if (loc.latitude in 0.8..55.9 && loc.longitude in 72.0..137.9) {
            val nowMs = System.currentTimeMillis()
            currentLatGcj = loc.latitude
            currentLonGcj = loc.longitude
            if (!loc.city.isNullOrBlank()) currentCity = loc.city
            if (!loc.cityCode.isNullOrBlank()) currentCityCode = loc.cityCode
            if (!isNavigating) {
                if (loc.bearing.isFinite() && loc.bearing > 0f) currentBearing = loc.bearing
                var spdKph = if (loc.speed.isFinite() && loc.speed >= 0f) loc.speed * 3.6f else 0f
                if (spdKph < 0.8f && lastBgLocMs > 0L && lastBgLocLat.isFinite() && loc.accuracy in 0.1f..25f) {
                    val dtSec = (nowMs - lastBgLocMs) / 1000.0
                    if (dtSec in 0.5..6.0) {
                        val dy = (loc.latitude - lastBgLocLat) * 111320.0
                        val dx = (loc.longitude - lastBgLocLon) * 111320.0 * kotlin.math.cos(Math.toRadians(loc.latitude))
                        val distM = kotlin.math.hypot(dx, dy)
                        if (distM >= 2.5) spdKph = ((distM / dtSec) * 3.6).toFloat().coerceIn(0f, 200f)
                    }
                }
                currentSpeedKph = if (spdKph < 0.8f) 0f else spdKph
                currentSpeedUpdatedAtMs = nowMs
                lastBgLocLat = loc.latitude
                lastBgLocLon = loc.longitude
                lastBgLocMs = nowMs
            }
        }
    }

    fun getNavi(): AMapNavi? {
        val ctx = appContext ?: return naviInstance
        if (naviInstance == null) ensureInitialized(ctx, silent = true)
        return naviInstance
    }

    // ─────────────────────────── POI 搜索与联想 ───────────────────────────

    /**
     * 内置高德 POI 搜索（三路并发：周边就近不锁城市 + 全国关键词兜底 + 全国 Inputtips，
     * 合并去重后按距离升序，解决跨市/交界处 POI 搜不到的问题）。
     */
    fun searchPoi(context: Context, keyword: String, category: String = "") {
        val q = keyword.trim()
        if (q.isEmpty()) return
        val ctx = context.applicationContext
        if (!ensureInitialized(ctx, silent = false)) {
            emitSearchResults(q, emptyList(), lastError.ifEmpty { "请先在设置中配置高德 Android Key" })
            return
        }
        val seq = poiSearchSeq.incrementAndGet()
        val city = currentCity.ifBlank { "" }
        val origin = resolveOriginGcj()
        val nearRef = java.util.concurrent.atomic.AtomicReference<List<AmapSdkPoi>>(emptyList())
        val nationalRef = java.util.concurrent.atomic.AtomicReference<List<AmapSdkPoi>>(emptyList())
        val tipsRef = java.util.concurrent.atomic.AtomicReference<List<AmapSdkPoi>>(emptyList())
        val nearDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val nationalDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val tipsDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val lastErrCode = java.util.concurrent.atomic.AtomicInteger(1000)

        fun mapPoiItems(result: PoiResultV2?): List<AmapSdkPoi> =
            result?.pois.orEmpty().mapNotNull { item ->
                val pt = item.latLonPoint ?: return@mapNotNull null
                val dist = origin?.let {
                    AmapSdkMapper.distanceM(it.first, it.second, pt.latitude, pt.longitude).toInt()
                } ?: -1
                AmapSdkPoi(
                    id = item.poiId.orEmpty(),
                    name = item.title.orEmpty(),
                    address = item.snippet.orEmpty().ifBlank { item.adName.orEmpty() },
                    district = listOfNotNull(item.cityName, item.adName)
                        .filter { it.isNotBlank() }.distinct().joinToString(" "),
                    latGcj = pt.latitude,
                    lonGcj = pt.longitude,
                    distanceM = dist,
                )
            }

        fun publishIfAllDone() {
            if (poiSearchSeq.get() != seq) return
            if (!nearDone.get() || !nationalDone.get() || !tipsDone.get()) return
            val merged = (nearRef.get() + nationalRef.get() + tipsRef.get())
                .distinctBy { "${it.name}|${"%.4f".format(it.latGcj)}|${"%.4f".format(it.lonGcj)}" }
                .sortedWith(compareBy<AmapSdkPoi> { if (it.distanceM >= 0) 0 else 1 }.thenBy { it.distanceM })
            if (merged.isNotEmpty()) {
                emitSearchResults(q, merged, "")
            } else {
                val errCode = lastErrCode.get()
                val hint = when (errCode) {
                    1008, 1009 -> "高德 Key 鉴权失败（SHA1/包名不匹配，错误码 $errCode）"
                    1003, 1004 -> "高德 Key 当日配额已用完（错误码 $errCode）"
                    else -> "未搜索到相关地点（错误码 $errCode）"
                }
                emitSearchResults(q, emptyList(), hint)
            }
        }

        // 1) 主检索：以当前定位点为中心做就近检索（不设 cityLimit，避免被城市行政边界切断隔壁市近距离 POI）
        runCatching {
            val nearQuery = PoiSearchV2.Query(q, category, city).apply {
                pageSize = 20
                pageNum = 1
                isDistanceSort = true
                if (origin != null) {
                    location = LatLonPoint(origin.first, origin.second)
                    cityLimit = false
                }
            }
            val nearSearch = PoiSearchV2(ctx, nearQuery)
            if (origin != null) {
                nearSearch.bound = PoiSearchV2.SearchBound(LatLonPoint(origin.first, origin.second), 50000, true)
            }
            nearSearch.setOnPoiSearchListener(object : PoiSearchV2.OnPoiSearchListener {
                override fun onPoiSearched(result: PoiResultV2?, rCode: Int) {
                    if (rCode == 1000) nearRef.set(mapPoiItems(result)) else lastErrCode.set(rCode)
                    nearDone.set(true)
                    publishIfAllDone()
                }
                override fun onPoiItemSearched(item: com.amap.api.services.core.PoiItemV2?, rCode: Int) = Unit
                override fun onVisualSearched(result: com.amap.api.services.poisearch.VisualSearchResult?, rCode: Int) = Unit
            })
            nearSearch.searchPOIAsyn()
        }.onFailure {
            Log.e(TAG, "PoiSearchV2 near error: ${it.message}")
            nearDone.set(true)
            publishIfAllDone()
        }

        // 2) 兜底：全国关键词检索（无城市与半径限制，覆盖 50km 外跨城目的地）
        runCatching {
            val natQuery = PoiSearchV2.Query(q, category, "").apply {
                pageSize = 20
                pageNum = 1
                cityLimit = false
            }
            val natSearch = PoiSearchV2(ctx, natQuery)
            natSearch.setOnPoiSearchListener(object : PoiSearchV2.OnPoiSearchListener {
                override fun onPoiSearched(result: PoiResultV2?, rCode: Int) {
                    if (rCode == 1000) nationalRef.set(mapPoiItems(result)) else lastErrCode.set(rCode)
                    nationalDone.set(true)
                    publishIfAllDone()
                }
                override fun onPoiItemSearched(item: com.amap.api.services.core.PoiItemV2?, rCode: Int) = Unit
                override fun onVisualSearched(result: com.amap.api.services.poisearch.VisualSearchResult?, rCode: Int) = Unit
            })
            natSearch.searchPOIAsyn()
        }.onFailure {
            Log.e(TAG, "PoiSearchV2 national error: ${it.message}")
            nationalDone.set(true)
            publishIfAllDone()
        }

        // 3) 补充：全国 Inputtips 联想（召回长尾店名与跨城地点）
        runCatching {
            val tips = Inputtips(ctx, InputtipsQuery(q, ""))
            tips.setInputtipsListener { tipList, rCode ->
                if (rCode == 1000 && !tipList.isNullOrEmpty()) {
                    val pois = tipList.mapNotNull { t ->
                        val pt = t.point ?: return@mapNotNull null
                        val dist = origin?.let {
                            AmapSdkMapper.distanceM(it.first, it.second, pt.latitude, pt.longitude).toInt()
                        } ?: -1
                        AmapSdkPoi(
                            id = t.poiID.orEmpty(),
                            name = t.name.orEmpty(),
                            address = t.address.orEmpty().ifBlank { t.district.orEmpty() },
                            district = t.district.orEmpty(),
                            latGcj = pt.latitude,
                            lonGcj = pt.longitude,
                            distanceM = dist,
                        )
                    }
                    tipsRef.set(pois)
                } else if (rCode != 1000) {
                    lastErrCode.set(rCode)
                }
                tipsDone.set(true)
                publishIfAllDone()
            }
            tips.requestInputtipsAsyn()
        }.onFailure {
            Log.e(TAG, "Inputtips error: ${it.message}")
            tipsDone.set(true)
            publishIfAllDone()
        }
    }

    // ─────────────────────────── 途经点 / 路线规划 / 启停导航 ───────────────────────────

    /** 规划到目标 POI 的多条备选路线（保留当前已添加的途经点）。 */
    fun planRouteTo(context: Context, dest: AmapSdkPoi, autoStartMode: Int = 0): Boolean {
        val ctx = context.applicationContext
        if (!ensureInitialized(ctx, silent = false)) return false
        val navi = naviInstance ?: return false

        if(isNavigating)stopNavigation(clearPlan=true)
        routeOptions=emptyList()
        selectedRouteId=-1
        arrived=false
        activeDest = dest
        AmapSdkConfig.pushHistory(ctx, dest)
        pendingStartMode = autoStartMode
        return calculateCurrentRoute(ctx, navi)
    }

    /** 添加途经点（最多 3 个）；若正在导航或已选目的地则立刻重新算路。 */
    fun addWaypoint(context: Context, poi: AmapSdkPoi): Boolean {
        val ctx = context.applicationContext
        val cur = waypoints.toMutableList()
        if (cur.size >= AmapSdkConfig.MAX_WAYPOINTS) {
            notifyToast("最多支持添加 ${AmapSdkConfig.MAX_WAYPOINTS} 个途经点")
            return false
        }
        if (cur.any { it.name == poi.name && AmapSdkMapper.distanceM(it.latGcj, it.lonGcj, poi.latGcj, poi.lonGcj) < 50.0 }) {
            notifyToast("该途经点已在列表中")
            return false
        }
        cur.add(poi)
        waypoints = cur
        notifyToast("已添加途经点：${poi.name}")
        if (activeDest != null) {
            val navi = getNavi()
            if (navi != null) {
                pendingStartMode = if (isNavigating) (if (isEmulatorMode) 2 else 1) else 0
                calculateCurrentRoute(ctx, navi)
            }
        } else {
            emitState()
        }
        return true
    }

    /** 删除指定下标的途经点并自动重算路线。 */
    fun removeWaypoint(context: Context, index: Int) {
        val cur = waypoints.toMutableList()
        if (index !in cur.indices) return
        val removed = cur.removeAt(index)
        waypoints = cur
        notifyToast("已移除途经点：${removed.name}")
        if (activeDest != null) {
            val navi = getNavi()
            if (navi != null) {
                pendingStartMode = if (isNavigating) (if (isEmulatorMode) 2 else 1) else 0
                calculateCurrentRoute(context.applicationContext, navi)
                return
            }
        }
        emitState()
    }

    private fun applyEnginePrefs(navi: AMapNavi, prefs: AmapSdkRoutePrefs) {
        val voiceOn = prefs.innerVoiceEnabled && prefs.broadcastMode != 3
        runCatching { navi.setUseInnerVoice(voiceOn, false) }
        runCatching { navi.setBroadcastMode(prefs.broadcastMode.coerceIn(1, 3)) }
        runCatching { navi.setMultipleRouteNaviMode(prefs.multiRouteNavi) }
        runCatching { navi.setCameraInfoUpdateEnabled(prefs.cameraBroadcast) }
        runCatching { navi.setTrafficInfoUpdateEnabled(prefs.trafficBroadcast) }
        runCatching { navi.setTrafficStatusUpdateEnabled(true) }
        runCatching { navi.setTrafficSignalEnable(prefs.trafficSignalEnabled) }
        runCatching { navi.setServiceAreaDetailsEnable(true) }
        runCatching { navi.setEmulatorNaviSpeed(prefs.emulatorSpeedKph) }
        runCatching {
            val setting = navi.naviSetting
            setting?.setScreenAlwaysBright(prefs.screenAlwaysBright)
            setting?.setMonitorCameraEnabled(prefs.cameraBroadcast)
            setting?.setTrafficInfoUpdateEnabled(prefs.trafficBroadcast)
            setting?.setTrafficStatusUpdateEnabled(true)
        }
    }

    /** 更新路线偏好与原生高德导航设置，策略变更且已有路线时立即重算。 */
    fun updateRoutePrefs(context: Context, prefs: AmapSdkRoutePrefs, recalcIfActive: Boolean = true) {
        val ctx = context.applicationContext
        AmapSdkConfig.saveRoutePrefs(ctx, prefs)
        val navi = naviInstance
        if (navi != null) {
            applyEnginePrefs(navi, prefs)
        }
        mainHandler.post { onViewOptionsChanged?.invoke() }
        if (recalcIfActive && activeDest != null && navi != null) {
            pendingStartMode = if (isNavigating) (if (isEmulatorMode) 2 else 1) else 0
            calculateCurrentRoute(ctx, navi)
        } else {
            emitState()
        }
    }

    /** 切换主辅路 / 高架上下 */
    fun switchParallelRoad() {
        val navi = naviInstance
        if (navi == null || !isNavigating) {
            notifyToast("当前未处于导航中")
            return
        }
        runCatching {
            navi.switchParallelRoad()
            notifyToast("已请求切换主辅路 / 高架上下")
        }.onFailure {
            notifyToast("当前路段不支持主辅路切换")
        }
    }

    /** 手动重新算路（保持当前目的地、途经点与导航模式）。 */
    fun recalculateRoute(context: Context): Boolean {
        val ctx = context.applicationContext
        if (activeDest == null) {
            notifyToast("当前没有目的地")
            return false
        }
        val navi = getNavi() ?: return false
        pendingStartMode = if (isNavigating) (if (isEmulatorMode) 2 else 1) else 0
        notifyToast("正在重新规划路线…")
        return calculateCurrentRoute(ctx, navi)
    }

    private fun calculateCurrentRoute(ctx: Context, navi: AMapNavi): Boolean {
        val dest = activeDest ?: return false
        val origin = resolveOriginGcj()
        val prefs = AmapSdkConfig.readRoutePrefs(ctx)
        val strategy = runCatching {
            navi.strategyConvert(
                prefs.avoidCongestion,
                prefs.avoidHighway,
                prefs.avoidCost,
                prefs.prioritiseHighway,
                true, // 多路线规划
            )
        }.getOrDefault(10)

        val endList = listOf(NaviLatLng(dest.latGcj, dest.lonGcj))
        val wayList = waypoints.map { NaviLatLng(it.latGcj, it.lonGcj) }

        isCalculating = true
        lastError = ""
        lastStatusMsg = "正在规划前往「${dest.name}」的路线…"
        emitState()

        val ok = runCatching {
            if (origin != null) {
                val startList = listOf(NaviLatLng(origin.first, origin.second))
                navi.calculateDriveRoute(startList, endList, wayList, strategy)
            } else {
                // 无实时 GPS 定位时，允许 SDK 自动使用上次定位算路
                navi.calculateDriveRoute(endList, wayList, strategy)
            }
        }.getOrElse {
            Log.e(TAG, "calculateDriveRoute threw: ${it.message}")
            false
        }
        if (!ok) {
            isCalculating = false
            lastError = if (origin == null) "尚未获取到当前定位，请开启定位权限或在室外重试" else "路线规划启动失败，请检查网络或高德 Key"
            notifyToast(lastError)
            emitState()
        }
        return ok
    }

    /** 切换选中的备选路线方案。 */
    fun selectRoute(routeId: Int): Boolean {
        val navi = naviInstance ?: return false
        val ok = runCatching { navi.selectRouteId(routeId) }.getOrDefault(false)
        if (ok) {
            selectedRouteId = routeId
            routeOptions = routeOptions.map { it.copy(selected = it.routeId == routeId) }
            syncSelectedPathGeometry(navi.naviPath)
            emitState()
        }
        return ok
    }

    /** 开始导航（`emulator = false` 为真实 GPS 导航，`emulator = true` 为模拟导航）。 */
    // Replay the complete GCJ-02 polyline. Distance advances on a monotonic
    // clock, while speed in a sample is the user's unscaled cruising speed.
    @Volatile var simRate=1
        private set
    @Volatile var simBase=75
        private set
    private var playback:RouteReplay?=null
    private class RouteReplay(val navi:AMapNavi, val line:List<Pair<Double,Double>>):Runnable {
        private var segment=0
        private var offset=0.0
        private var last=android.os.SystemClock.elapsedRealtime()
        private var endSamples=0
        override fun run(){
            if(playback!==this || !isNavigating || !isEmulatorMode)return
            val now=android.os.SystemClock.elapsedRealtime()
            offset+=(now-last).coerceIn(0L,1500L)*simBase*simRate/3600.0
            last=now
            while(segment<line.lastIndex){
                val (lat,lon)=line[segment]
                val (y,x)=line[segment+1]
                val length=AmapSdkMapper.distanceM(lat,lon,y,x)
                if(length<0.02 || (offset>=length && segment+1<line.lastIndex)){
                    offset=(offset-length).coerceAtLeast(0.0)
                    segment++
                    continue
                }
                val f=(offset/length).coerceIn(0.0,1.0)
                val point=android.location.Location("gps").apply {
                    latitude=lat+(y-lat)*f
                    longitude=lon+(x-lon)*f
                    accuracy=3f
                    bearing=((Math.toDegrees(Math.atan2((x-lon)*Math.cos(Math.toRadians(lat)),y-lat))+360)%360).toFloat()
                    speed=if(f>=1)0f else simBase*simRate/3.6f
                    time=System.currentTimeMillis()
                    elapsedRealtimeNanos=android.os.SystemClock.elapsedRealtimeNanos()
                }
                try{navi.setExtraGPSData(2,point)}catch(e:Exception){
                    stopNavigation();notifyToast("模拟定位失败，已结束模拟");return
                }
                if(f>=1)endSamples++
                if(endSamples<5){
                    if(playback===this)mainHandler.postDelayed(this,250)
                    return
                }
                break
            }
            if(playback===this)stopNavigation(clearPlan=false)
        }
    }
    private fun endReplay(){
        val old=playback ?: return
        playback=null
        mainHandler.removeCallbacks(old)
        old.navi.setIsUseExtraGPSData(false)
    }
    fun sessionRate(ctx:Context,r:Int){
        if(!isNavigating || !isEmulatorMode || r !in 1..5)return
        simBase=AmapSdkConfig.readRoutePrefs(ctx).emulatorSpeedKph
        simRate=r
    }
    fun startNavigation(context: Context, emulator: Boolean = false): Boolean {
        val ctx = context.applicationContext
        val navi = getNavi() ?: return false
        if (routeOptions.isEmpty() && activeDest != null) {
            return planRouteTo(ctx, activeDest!!, autoStartMode = if (emulator) 2 else 1)
        }
        if (selectedRouteId >= 0) {
            runCatching { navi.selectRouteId(selectedRouteId) }
        }
        val prefs = AmapSdkConfig.readRoutePrefs(ctx)
        val voiceOn = prefs.innerVoiceEnabled && prefs.broadcastMode != 3
        runCatching { navi.setUseInnerVoice(voiceOn, false) }
        runCatching { navi.setEmulatorNaviSpeed(prefs.emulatorSpeedKph) }
        syncSelectedPathGeometry(navi.naviPath)

        arrived=false
        stopCruise()
        endReplay()
        simRate=1
        simBase=prefs.emulatorSpeedKph
        if(emulator){
            if(activeRouteGcj.size<2){notifyToast("缺少路线坐标，请重新规划");return false}
            navi.setIsUseExtraGPSData(true)
            playback=RouteReplay(navi,activeRouteGcj)
        }
        rawServiceAreas=emptyList()
        serviceAreaAnchorRouteRemainM=-1
        val mode = NaviType.GPS
        if (!emulator) runCatching { navi.startGPS() }
        activeRouteGeneration += 1L
        resetSectionLimit()
        sectionLimit.markNavigationStarted(activeRouteGeneration)
        val started = runCatching { navi.startNavi(mode) }.getOrDefault(false)
        if (started) {
            isNavigating = true
            isEmulatorMode = emulator
            playback?.let{mainHandler.post(it)}
            trackRing.clear()
            activeTrackGcj = emptyList()
            val initTotal = navi.naviPath?.allLength?.takeIf { it > 0 }
                ?: routeOptions.firstOrNull { it.selected }?.lengthM?.takeIf { it > 0 }
                ?: 0
            tripTotalDistM = initTotal
            latestRemainDistM = if (initTotal > 0) initTotal else -1
            refreshTrafficBar(navi, initTotal, force = true)
            lastStatusMsg = if (emulator) "模拟导航进行中" else "实时导航进行中"
            notifyHostStart(navi.naviPath)
            emitState()
        } else {
            endReplay()
            lastError = "启动导航失败，请先规划路线"
            notifyToast(lastError)
            emitState()
        }
        return started
    }

    /** 退出导航并彻底撤流（同步清空 SR 导航态、车道引导、电子眼、C3 7714 导航流）。 */
    fun stopNavigation(clearPlan: Boolean = true) {
        showJunction(null)
        val wasNav = isNavigating
        val finished=wasNav && !clearPlan
        arrivedInSimulation=finished && isEmulatorMode
        arrived=finished
        isNavigating = false
        // SDK already ended the session on arrival. Keep its view mounted.
        // Mark explicit cancellation before stopNavi, which may call back synchronously.
        if(!finished || playback!=null)runCatching { naviInstance?.stopNavi() }
        endReplay()
        if(finished) { currentSpeedKph=0f; Log.d("SrRoad","arrived simulation=$arrivedInSimulation") }
        if(wasNav)resetSectionLimit()
        isEmulatorMode = false
        isCalculating = false
        pendingStartMode = 0
        activeCameraType = -1
        activeCameraDistM = -1
        activeCameraSpeedKph = 0
        lastGuideStep = -1
        lastGuideRoadName = ""
        lastGuideIconType = -1
        if (!finished) {
            tripTotalDistM = 0
            latestRemainDistM = -1
            trafficBarSegs = emptyList()
        } else {
            latestRemainDistM = 0
        }
        rawServiceAreas = emptyList()
        serviceAreaAnchorRouteRemainM = -1
        if (clearPlan) {
            activeDest = null
            waypoints = emptyList()
            routeOptions = emptyList()
            selectedRouteId = -1
            activeRouteGcj = emptyList()
            activeRouteWgs = emptyList()
            trackRing.clear()
            activeTrackGcj = emptyList()
        }
        lastStatusMsg = if(finished)"已到达目的地" else "已退出导航"
        NaviV2Bridge.setSdkRoutePolyline(null)
        startCruiseIfIdle()
        hostRef?.get()?.let { act ->
            mainHandler.post {
                runCatching {
                    act.updateNavigationStatusState(mapOf("NAVI_STATUS" to 0))
                    act.updateMapState(mapOf("EXTRA_STATE" to 9))
                    act.naviState.nGoPosDist = 0
                    act.naviState.nGoPosTime = 0
                    act.naviState.nTBTDist = -1
                    act.naviState.nTBTTurnType = -1
                    act.naviState.nTBTDistNext = 0
                    act.naviState.nTBTTurnTypeNext = -1
                    act.nTBTTurnTypeNextMain = -1
                    act.naviState.szTBTMainText = ""
                    act.naviState.szTBTMainTextNext = ""
                    act.naviState.szNearDirName = ""
                    act.naviState.szFarDirName = ""
                    act.naviState.szGoalName = ""
                    act.naviState.nSdiDist = -1
                    act.nSdiTypeMain = -1
                    act.naviState.nSdiPlusType = -1
                    act.naviState.nSdiPlusSpeedLimit = 0
                    act.naviState.nSdiPlusDist = 0
                    navLane = NavLane(emptyArray(), 0)
                    navi_lane_cnt = 0
                    vNavLaneText = ""
                    RouteCompareState.publishGuide(act.naviState, posValid = false, navigating = false)
                    NaviV2Bridge.onLane(null)
                }
            }
        }
        if (wasNav && !finished) notifyToast("已退出导航")
        emitState()
    }

    /** 切换高德内置导航语音播报开关。 */
    fun toggleInnerVoice(context: Context): Boolean {
        val prefs = AmapSdkConfig.readRoutePrefs(context)
        val next = !prefs.innerVoiceEnabled
        updateRoutePrefs(context, prefs.copy(innerVoiceEnabled = next), recalcIfActive = false)
        notifyToast(if (next) "导航语音播报已开启" else "导航语音播报已静音")
        return next
    }

    /** 主动播报前方路况（前方 1.5km）。 */
    fun readTrafficAhead() {
        val ok = runCatching { naviInstance?.readTrafficInfo(1500) ?: false }.getOrDefault(false)
        if (!ok) notifyToast("当前未处于导航中")
    }

    /** 调节模拟导航车速（30~120 km/h）。 */
    fun setEmulatorSpeed(context: Context, kph: Int) {
        val clamped = kph.coerceIn(30, 120)
        val prefs = AmapSdkConfig.readRoutePrefs(context)
        updateRoutePrefs(context, prefs.copy(emulatorSpeedKph = clamped), recalcIfActive = false)
        notifyToast("模拟车速：$clamped km/h")
    }

    /** 当前完整状态 JSON（供 SR WebView 弹窗/顶栏/设置页同步）。 */
    fun buildStatusJson(context: Context): JSONObject {
        val prefs = AmapSdkConfig.readRoutePrefs(context)
        val key = AmapSdkConfig.readApiKey(context)
        val origin = resolveOriginGcj()
        return JSONObject().apply {
            put("hasKey", key.isNotBlank())
            put("sdkReady", naviInited)
            put("packageName", context.packageName)
            put("sha1", AmapSdkConfig.signingSha1(context))
            put("calculating", isCalculating)
            put("navigating", isNavigating)
            put("arrived",arrived)
            put("emulator", isEmulatorMode)
            put("city", currentCity)
            put("hasLocation", origin != null)
            put("dest", activeDest?.toJson() ?: JSONObject.NULL)
            put("waypoints", JSONArray().apply { waypoints.forEach { put(it.toJson()) } })
            put("routes", JSONArray().apply { routeOptions.forEach { put(it.toJson()) } })
            put("selectedRouteId", selectedRouteId)
            put("lastError", lastError)
            put("lastStatus", lastStatusMsg)
            put("lastVoice", lastVoiceText)
            put("prefs", JSONObject().apply {
                put("avoidCongestion", prefs.avoidCongestion)
                put("avoidHighway", prefs.avoidHighway)
                put("avoidCost", prefs.avoidCost)
                put("prioritiseHighway", prefs.prioritiseHighway)
                put("innerVoice", prefs.innerVoiceEnabled)
                put("emulatorSpeed", prefs.emulatorSpeedKph)
            })
            put("history", JSONArray().apply {
                AmapSdkConfig.readHistory(context).forEach { put(it.toJson()) }
            })
        }
    }

    fun destroy() {
        endReplay()
        stopNavigation(clearPlan = true)
        stopCruise()
        runCatching { locationClient?.stopLocation() }
        runCatching { locationClient?.onDestroy() }
        locationClient = null
        runCatching { naviInstance?.removeAimlessModeListener(aimlessListener) }
        runCatching { naviInstance?.removeAMapNaviListener(naviListener) }
        runCatching { AMapNavi.destroy() }
        naviInstance = null
        naviInited = false
    }

    // ─────────────────────────── 内部工具 & SDK 回调桥接 ───────────────────────────

    private fun resolveOriginGcj(): Pair<Double, Double>? {
        val lat = currentLatGcj
        val lon = currentLonGcj
        if (lat != null && lon != null && lat in 0.8..55.9 && lon in 72.0..137.9) {
            return lat to lon
        }
        return PhoneLocationClient.latestGcj() ?: PhoneLocationClient.latestLooseGcj()
    }

    private fun syncSelectedPathGeometry(path: AMapNaviPath?) {
        if (path == null) return
        Log.d("SrRoad","signals=${path.trafficLightCount} pins=${path.lightList?.size} flagged=${path.steps?.sumOf { step -> step.links?.count { it.trafficLights } ?: 0 }}")
        val coords = path.coordList ?: return
        if (coords.size < 2) return
        val gcj = ArrayList<Pair<Double, Double>>(coords.size)
        val wgs = ArrayList<Pair<Double, Double>>(coords.size)
        for (c in coords) {
            val la = c.latitude
            val lo = c.longitude
            if (la in 0.8..55.9 && lo in 72.0..137.9) {
                gcj.add(la to lo)
                wgs.add(CoordinateConverter.gcj02ToWgs84(la, lo))
            }
        }
        activeRouteGcj = gcj
        activeRouteWgs = wgs
        curCoordIndex = 0
        pushAheadPolylineToC3(0)
    }

    private fun pushAheadPolylineToC3(startIdx: Int) {
        val wgs = activeRouteWgs
        if (wgs.size < 2) return
        val ahead = AmapSdkMapper.sliceAndResampleAhead(wgs, startIdx, aheadMeters = 3200.0, maxPoints = 240)
        NaviV2Bridge.setSdkRoutePolyline(ahead)
        lastPolyPushMs = System.currentTimeMillis()
    }

    private fun refreshTrafficBar(navi: AMapNavi?, totalLen: Int, force: Boolean = false) {
        if (navi == null || totalLen <= 0) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastTrafficBarFetchMs < 3500L) return
        lastTrafficBarFetchMs = now
        val raw = runCatching { navi.getTrafficStatuses(0, totalLen) }.getOrNull().orEmpty()
        if (raw.isEmpty()) return
        val merged = ArrayList<Pair<Int, Int>>(raw.size)
        for (st in raw) {
            val len = st.length
            if (len <= 0) continue
            val code = st.status.coerceIn(0, 6)
            val last = merged.lastOrNull()
            if (last != null && last.first == code) {
                merged[merged.lastIndex] = code to (last.second + len)
            } else {
                merged.add(code to len)
            }
        }
        if (merged.isNotEmpty()) trafficBarSegs = merged
    }

    private fun notifyHostStart(path: AMapNaviPath?) {
        val act = hostRef?.get() ?: return
        mainHandler.post {
            runCatching {
                act.updateNavigationStatusState(mapOf("NAVI_STATUS" to 1))
                act.updateMapState(mapOf("EXTRA_STATE" to 40))
                if (path != null) {
                    act.updateRouteInfoState(
                        mapOf(
                            "ROUTE_DISTANCE" to path.allLength,
                            "ROUTE_TIME" to path.allTime,
                        )
                    )
                }
            }
        }
    }

    fun emitCurrentState() {
        emitState()
    }

    private fun emitState() {
        val ctx = appContext ?: return
        val cb = onStateChanged ?: return
        val json = runCatching { buildStatusJson(ctx) }.getOrNull() ?: return
        mainHandler.post { cb(json) }
    }

    private fun emitSearchResults(query: String, items: List<AmapSdkPoi>, error: String) {
        val cb = onSearchResults ?: return
        val obj = JSONObject().apply {
            put("query", query)
            put("error", error)
            put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        }
        mainHandler.post { cb(obj) }
    }

    private fun notifyToast(msg: String) {
        if (msg.isBlank()) return
        val cb = onToast
        if (cb != null) mainHandler.post { cb(msg) }
    }

    /** 从当前导航路径推算当前路段道路等级（高速/快速路/国道/主干道），供现有高速判断逻辑复用。 */
    private fun nextLight(path:AMapNaviPath, info:NaviInfo):Int? {
        val steps=path.steps ?: return null
        val pins=path.lightList.orEmpty().map { it.latitude to it.longitude }
        var start=0
        for(i in info.curStep..minOf(steps.lastIndex,info.curStep+5)){
            val links=steps[i].links ?: return null
            val first=if(i==info.curStep)info.curLink else 0
            if(first !in links.indices)return null
            for(k in first..links.lastIndex){
                val link=links[k]
                val len=link.length.coerceAtLeast(0)
                if(i==info.curStep && k==first){
                    val byStep=info.curStepRetainDistance-links.drop(first+1).sumOf { it.length.coerceAtLeast(0) }
                    val byLink=info.curLinkRetainDistance
                    val remaining=when {
                        byLink in 1..len+10 -> byLink
                        byStep in 0..len+10 -> byStep
                        byLink==0 -> 0
                        else -> return null
                    }
                    start=remaining.coerceAtMost(len)-len
                }
                if(start>250)return null
                val offset=if(pins.isNotEmpty())SrRoadContext.lightOffset(
                    link.coords.orEmpty().map { it.latitude to it.longitude },pins,len,(-start).coerceAtLeast(0),link.trafficLights)
                    else null
                SrRoadContext.nextOnLink(start,len,offset,link.trafficLights)?.let { return it }
                start+=len
            }
        }
        return null
    }

    private fun resolveRoadClass(path: AMapNaviPath?, stepIdx: Int, linkIdx: Int): Int {
        val steps = path?.steps ?: return activeRoadClass
        val step = steps.getOrNull(stepIdx) ?: return activeRoadClass
        val link = step.links?.getOrNull(linkIdx) ?: step.links?.firstOrNull()
        val rc = link?.roadClass ?: return activeRoadClass
        activeRoadClass = AmapSdkMapper.mapSdkRoadClassToRoadType(rc)
        return activeRoadClass
    }

    private val sectionLimit = SectionLimit()
    private fun currentSafeEgoKph(): Float {
        val c3Kph = runCatching { com.carrot.amapnavi.carState.vEgo?.toFloat() ?: 0f }.getOrDefault(0f)
        return maxOf(currentSpeedKph, c3Kph).coerceAtLeast(0f)
    }
    val roadLimitKph: Int?
        get() = if (isNavigating) sectionLimit.getSafe(activeRouteGeneration, currentSafeEgoKph()) else null
    fun isInLimitStartupHold(): Boolean =
        isNavigating && sectionLimit.isInStartupHold(activeRouteGeneration)
    private fun resetSectionLimit() {
        sectionLimit.clear()
        hostRef?.get()?.clearSdkRoadLimit()
    }

    private val naviListener = object : SimpleNaviListener() {
        override fun onUpdateDriveComfort(info:AMapNaviDriveComfort?) = Unit
        override fun onUpdateDriveEvent(event:AMapNaviDriveEvent?) = Unit
        override fun onManeuverInfoUpdate(type:Int, image:android.graphics.Bitmap?) { Log.d("SrLimit","drive maneuver=$type") }
        override fun onNextManeuverInfoUpdate(type:Int, image:android.graphics.Bitmap?) = Unit
        override fun onUpdateNaviSpeedLimitSection(speed:Int){
            val gen=activeRouteGeneration
            if(!isNavigating){Log.d("SrLimit","inactive speed=$speed");return}
            sectionLimit.set(gen,speed)
            Log.d("SrLimit","route=$gen sdk=$speed camera=$activeCameraSpeedKph")
            if(sectionLimit.get(gen)==null)mainHandler.post {
                if(isNavigating && activeRouteGeneration==gen && roadLimitKph==null)
                    hostRef?.get()?.clearSdkRoadLimit()
            }
        }
        override fun onInitNaviFailure() {
            naviInited = false
            lastError = "高德导航引擎初始化失败"
            emitState()
        }

        override fun onInitNaviSuccess() {
            naviInited = true
            emitState()
        }

        override fun onStartNavi(type: Int) {
            // AimlessMode 巡航模式也会触发 onStartNavi(CRUISE)，绝不能误判成正在路径导航！
            if (type != NaviType.GPS && type != NaviType.EMULATOR) {
                isCruising = true
                return
            }
            isNavigating = true
            isEmulatorMode = playback!=null || type == NaviType.EMULATOR
            emitState()
        }

        override fun onTrafficStatusUpdate() {
            refreshTrafficBar(naviInstance, tripTotalDistM, force = true)
        }

        override fun onLocationChange(location: AMapNaviLocation?) {
            if(arrived)return
            val loc = location ?: return
            val coord = loc.coord ?: return
            val lat = coord.latitude
            val lon = coord.longitude
            if (lat !in 0.8..55.9 || lon !in 72.0..137.9) return

            currentLatGcj = lat
            currentLonGcj = lon
            currentBearing = loc.bearing
            currentSpeedKph = if(isEmulatorMode && loc.speed>0)simBase.toFloat() else loc.speed
            currentSpeedUpdatedAtMs = System.currentTimeMillis()
            curCoordIndex = loc.curPointIndex.coerceAtLeast(0)

            // 记录行驶轨迹（最多 240 点）
            if (trackRing.isEmpty() ||
                AmapSdkMapper.distanceM(trackRing.last().first, trackRing.last().second, lat, lon) >= 6.0
            ) {
                trackRing.add(lat to lon)
                if (trackRing.size > 240) trackRing.removeAt(0)
                activeTrackGcj = trackRing.toList()
            }

            // 每 1.5s 刷新一次车前方 3.2km 折线给 C3 7714
            val now = System.currentTimeMillis()
            if (isNavigating && now - lastPolyPushMs >= 1500L) {
                pushAheadPolylineToC3(curCoordIndex)
            }

            hostRef?.get()?.let { act ->
                mainHandler.post {
                    runCatching {
                        act.updatePositionState(
                            mapOf(
                                "LATITUDE" to lat,
                                "LONGITUDE" to lon,
                                "SPEED" to currentSpeedKph,
                                "BEARING" to loc.bearing,
                            )
                        )
                    }
                }
            }
        }

        override fun onGetNavigationText(type: Int, text: String?) {
            if (!text.isNullOrBlank()) {
                markSpeech(text)
                lastVoiceText = text
                Log.d(TAG, "TTS[$type]: $text")
            }
        }

        override fun onGetNavigationText(text: String?) {
            if (!text.isNullOrBlank()) {markSpeech(text);lastVoiceText = text}
        }

        override fun onEndEmulatorNavi() {
            if(isNavigating && isEmulatorMode)stopNavigation(clearPlan=false)
        }

        override fun onArriveDestination() {
            if(isNavigating)stopNavigation(clearPlan=false)
        }

        override fun onCalculateRouteFailure(errorInfo: Int) {
            isCalculating = false
            pendingStartMode = 0
            lastError = "算路失败（错误码 $errorInfo）"
            notifyToast(lastError)
            emitState()
        }

        override fun onCalculateRouteFailure(result: AMapCalcRouteResult?) {
            isCalculating = false
            pendingStartMode = 0
            val code = result?.errorCode ?: -1
            val desc = result?.errorDescription.orEmpty().ifBlank { result?.errorDetail.orEmpty() }
            lastError = if (desc.isNotBlank()) "算路失败($code): $desc" else "算路失败（错误码 $code）"
            notifyToast(lastError)
            emitState()
        }

        override fun onReCalculateRouteForYaw() {
            notifyToast("已偏航，正在为您重新规划路线")
            activeRouteGeneration += 1L
            resetSectionLimit()
        }

        override fun onReCalculateRouteForTrafficJam() {
            notifyToast("前方拥堵，已为您重新规划更优路线")
            activeRouteGeneration += 1L
            resetSectionLimit()
        }

        override fun onArrivedWayPoint(wayID: Int) {
            val name = waypoints.getOrNull(wayID)?.name ?: "第${wayID + 1}个途经点"
            notifyToast("已到达途经点：$name")
            if (wayID in waypoints.indices) {
                waypoints = waypoints.filterIndexed { i, _ -> i != wayID }
                emitState()
            }
        }

        override fun onGpsOpenStatus(enabled: Boolean) {
            if (!enabled) notifyToast("请打开系统 GPS 定位以获得最佳导航精度")
        }

        override fun onNaviInfoUpdate(naviInfo: NaviInfo?) {
            if (arrived || !isNavigating) return
            val info = naviInfo ?: return
            val navi = naviInstance
            val path = navi?.naviPath
            val broadcastIcon = AmapSdkMapper.mapSdkIconToBroadcastIcon(info.iconType)
            val prior=latestStep
            val generation=activeRouteGeneration
            if (isNavigating && path!=null && info.curStep>=0 && info.curStepRetainDistance>=0 &&
                (info.pathId<=0 || path.pathid<=0 || info.pathId==path.pathid) &&
                (prior==null || prior.generation!=generation || info.curStep>=prior.step)) {
                val angle=if(prior!=null && prior.generation==generation && prior.step==info.curStep) prior.angle
                    else runCatching {
                        val steps=path.steps
                        val before=steps.getOrNull(info.curStep)?.coords.orEmpty().takeLast(48)
                        val after=steps.getOrNull(info.curStep+1)?.coords.orEmpty().take(48)
                        SrManeuver.angle(before.map { it.latitude to it.longitude },after.map { it.latitude to it.longitude })
                    }.getOrNull()
                val nextTurn=if(prior!=null && prior.generation==generation && prior.step==info.curStep) prior.nextTurn
                    else runCatching {
                        val next=path.steps.getOrNull(info.curStep+1) ?: return@runCatching null
                        val icon=AmapSdkMapper.mapSdkIconToBroadcastIcon(next.iconType)
                        if(icon in 2..3 && next.length in 8..105) icon to next.length else null
                    }.getOrNull()
                val roadCode=path.steps?.getOrNull(info.curStep)?.links?.getOrNull(info.curLink)?.roadClass
                val light=runCatching { nextLight(path,info) }.getOrNull()
                if(prior?.signalMeters!=light || prior?.roadCode!=roadCode)
                    Log.d("SrRoad","step=${info.curStep} road=$roadCode light=$light")
                val index=info.curStep
                val same=prior?.takeIf { it.generation==generation && it.step==index }
                var owner=same?.maneuverStep ?: index
                var slip=same?.slip ?: 0
                var bend=if(same!=null) same.junctionAngle else angle
                if(same==null){
                    val steps=path.steps
                    for(start in listOf(index-1,index)){
                        val incoming=steps.getOrNull(start) ?: continue
                        val link=steps.getOrNull(start+1) ?: continue
                        val dedicated=link.links.orEmpty().filter {
                            it.roadType==com.amap.api.navi.enums.RoadType.TURN_RIGHT_LINE_A ||
                            it.roadType==com.amap.api.navi.enums.RoadType.TURN_RIGHT_LINE_B
                        }.sumOf { it.length }
                        if(dedicated==0) continue
                        val a=if(start==index) broadcastIcon else AmapSdkMapper.mapSdkIconToBroadcastIcon(incoming.iconType)
                        val b=AmapSdkMapper.mapSdkIconToBroadcastIcon(link.iconType)
                        val combined=SrManeuver.angle(incoming.coords.orEmpty().takeLast(48).map{it.latitude to it.longitude},
                            steps.getOrNull(start+2)?.coords.orEmpty().take(48).map{it.latitude to it.longitude})
                        val length=SrManeuver.slipLength(a,b,link.length,dedicated,link.trafficLightCount,
                            link.isArriveWayPoint || incoming.isArriveWayPoint,combined)
                        if(length>0){owner=start; slip=length; bend=combined; break}
                    }
                    Log.d("SrRoad","step=$index icon=$broadcastIcon owner=$owner slip=$slip bend=$bend")
                }
                latestStep=SrStep(generation,info.curStep,info.curStepRetainDistance,broadcastIcon,
                    android.os.SystemClock.elapsedRealtime(),angle,nextTurn,roadCode,light,owner,slip,bend)
            }
            val mainText = AmapSdkMapper.iconTypeToText(info.iconType)

            // 掉头/转向/路名/step 变化时立即作废旧导航车道图：
            // 掉头路口常是「同路名、同 step」，高德掉头后不会立刻推新图，旧的「仅最左可掉头」
            // 若残留到 7714 和本地 navLane，决策层会拿过期图误变道。
            val curRoad = info.currentRoadName.orEmpty().trim()
            val hasPrevGuide = lastGuideStep >= 0
            val stepChanged = hasPrevGuide && info.curStep != lastGuideStep
            val roadNameChanged = hasPrevGuide && curRoad.isNotEmpty() &&
                lastGuideRoadName.isNotEmpty() && curRoad != lastGuideRoadName
            val turnChanged = hasPrevGuide && lastGuideIconType >= 0 && info.iconType != lastGuideIconType
            lastGuideStep = info.curStep
            if (curRoad.isNotEmpty()) lastGuideRoadName = curRoad
            lastGuideIconType = info.iconType
            val laneClearReason = when {
                stepChanged -> "step"
                roadNameChanged -> "roadName"
                turnChanged -> "turn"
                else -> ""
            }
            if (laneClearReason.isNotEmpty() && (navi_lane_cnt > 0 || navLane.validCount > 0)) {
                Log.i(TAG, "车道图作废: reason=$laneClearReason step=${info.curStep} icon=${info.iconType} road='$curRoad'")
                mainHandler.post {
                    runCatching {
                        navLane = NavLane(emptyArray(), 0)
                        navi_lane_cnt = 0
                        vNavLaneText = ""
                        NaviV2Bridge.onLane(null)
                    }
                }
            }

            val roadType = resolveRoadClass(path, info.curStep, info.curLink)
            val dest = activeDest

            // 推进路线折线前瞻点
            curCoordIndex = info.curPoint.coerceAtLeast(curCoordIndex)

            val nextStep = path?.steps?.getOrNull(info.curStep + 1)
            val nextNextStep = path?.steps?.getOrNull(info.curStep + 2)
            val nextNextRoadName = nextNextStep?.links
                ?.firstOrNull { !it.roadName.isNullOrBlank() }?.roadName
                ?: nextStep?.links?.lastOrNull { !it.roadName.isNullOrBlank() }?.roadName
                ?: ""

            val extras = HashMap<String, Any?>(32).apply {
                put("TYPE", if (isEmulatorMode) 1 else 0)
                put("CUR_ROAD_NAME", info.currentRoadName.orEmpty())
                put("NEXT_ROAD_NAME", info.nextRoadName.orEmpty())
                put("ICON", broadcastIcon)
                put("SEG_REMAIN_DIS", info.curStepRetainDistance.coerceAtLeast(0))
                put("SEG_REMAIN_TIME", info.curStepRetainTime.coerceAtLeast(0))
                if (nextStep != null) {
                    put("NEXT_NEXT_TURN_ICON", AmapSdkMapper.mapSdkIconToBroadcastIcon(nextStep.iconType))
                    put("NEXT_SEG_REMAIN_DIS", nextStep.length.coerceAtLeast(0))
                    put("NEXT_NEXT_ROAD_NAME", nextNextRoadName)
                } else {
                    put("NEXT_NEXT_TURN_ICON", -1)
                    put("NEXT_SEG_REMAIN_DIS", 0)
                    put("NEXT_NEXT_ROAD_NAME", "")
                }
                val remainM = info.pathRetainDistance.coerceAtLeast(0)
                val pathAllM = path?.allLength?.takeIf { it > 0 } ?: 0
                val totalM = maxOf(tripTotalDistM, pathAllM, remainM)
                if (totalM > 0) tripTotalDistM = totalM
                if(serviceAreaAnchorRouteRemainM<=0 && rawServiceAreas.isNotEmpty())serviceAreaAnchorRouteRemainM=remainM
                latestRemainDistM = remainM
                refreshTrafficBar(navi, totalM)
                put("ROUTE_REMAIN_DIS", remainM)
                put("ROUTE_REMAIN_TIME", info.pathRetainTime.coerceAtLeast(0))
                put("ROUTE_ALL_DIS", if (totalM > 0) totalM else remainM)
                put("ROUTE_ALL_TIME", path?.allTime ?: info.pathRetainTime)
                put("ROAD_TYPE", roadType)
                put("CUR_SPEED", info.currentSpeed.toFloat().coerceAtLeast(0f))
                put("CAR_LATITUDE", currentLatGcj ?: 0.0)
                put("CAR_LONGITUDE", currentLonGcj ?: 0.0)
                put("CAR_DIRECTION", currentBearing)
                put("TRAFFIC_LIGHT_NUM", info.routeRemainLightCount)
                put("routeRemainTrafficLightNum", info.routeRemainLightCount)
                put("arrivePOIName", dest?.name.orEmpty())
                put("endPOIName", dest?.name.orEmpty())
                if (dest != null) {
                    put("arrivePOILatitude", dest.latGcj)
                    put("arrivePOILongitude", dest.lonGcj)
                }
                if (!isInLimitStartupHold() && activeCameraType >= 0 && activeCameraDistM > 20) {
                    put("CAMERA_TYPE", activeCameraType)
                    put("CAMERA_DIST", activeCameraDistM)
                    if (activeCameraSpeedKph > 0) {
                        put("CAMERA_SPEED", activeCameraSpeedKph)
                    }
                }
                // 把高德主转向文本同步写入
                put("TBT_MAIN_TEXT", mainText)
            }

            hostRef?.get()?.let { act ->
                mainHandler.post {
                    runCatching {
                        if(!isNavigating || generation!=activeRouteGeneration)return@post
                        extras["SDK_SECTION"]=true
                        extras["LIMITED_SPEED"]=roadLimitKph
                        act.dispatchSdkGuideUpdate(extras, mainText, dest?.name.orEmpty())
                    }
                }
            }
        }

        override fun updateCameraInfo(infoArray: Array<AMapNaviCameraInfo>?) {
            val list = infoArray?.filter { it.cameraDistance > 0 }?.sortedBy { it.cameraDistance }
            val first = list?.firstOrNull()
            if (first == null || first.cameraDistance <= 20) {
                activeCameraType = -1
                activeCameraDistM = -1
                activeCameraSpeedKph = 0
                hostRef?.get()?.let { act ->
                    mainHandler.post {
                        runCatching {
                            act.updateCameraInfoState(mapOf("CAMERA_TYPE" to 0, "CAMERA_DISTANCE" to 0))
                            act.updateSdiPlusState(mapOf("SDI_PLUS_TYPE" to 0, "SDI_PLUS_DISTANCE" to 0))
                        }
                    }
                }
                return
            }
            activeCameraType = AmapSdkMapper.mapSdkCameraType(first.cameraType)
            activeCameraDistM = first.cameraDistance
            activeCameraSpeedKph = first.cameraSpeed.coerceAtLeast(0)

            // 导航启动 4s 静默期内同样不推给 7714，与 onNaviInfoUpdate 保持一致，避免刚起导航误刹
            if (isInLimitStartupHold()) return

            val second = list.getOrNull(1)
            hostRef?.get()?.let { act ->
                mainHandler.post {
                    runCatching {
                        act.updateCameraInfoState(
                            mapOf(
                                "CAMERA_TYPE" to activeCameraType,
                                "CAMERA_DISTANCE" to activeCameraDistM,
                                "CAMERA_SPEED_LIMIT" to activeCameraSpeedKph,
                            )
                        )
                        if (second != null && second.cameraDistance > 20) {
                            act.updateSdiPlusState(
                                mapOf(
                                    "SDI_PLUS_TYPE" to AmapSdkMapper.mapSdkCameraType(second.cameraType),
                                    "SDI_PLUS_DISTANCE" to second.cameraDistance,
                                    "SDI_PLUS_SPEED_LIMIT" to second.cameraSpeed.coerceAtLeast(0),
                                )
                            )
                        } else {
                            act.updateSdiPlusState(mapOf("SDI_PLUS_TYPE" to 0, "SDI_PLUS_DISTANCE" to 0))
                        }
                    }
                }
            }
        }

        override fun updateIntervalCameraInfo(
            startCameraInfo: AMapNaviCameraInfo?,
            endCameraInfo: AMapNaviCameraInfo?,
            status: Int,
        ) {
            val end = endCameraInfo ?: return
            val limit = end.cameraSpeed.takeIf { it > 0 } ?: startCameraInfo?.cameraSpeed ?: 0
            val remain = end.intervalRemainDistance.takeIf { it > 0 } ?: end.cameraDistance
            val avg = end.averageSpeed.takeIf { it > 0 }
            hostRef?.get()?.let { act ->
                mainHandler.post {
                    runCatching {
                        act.updateSpeedLimitInfo(
                            mapOf(
                                "LIMITED_SPEED" to limit,
                                "END_DISTANCE" to remain,
                                "INTERVAL_DISTANCE" to (startCameraInfo?.distance ?: remain),
                                "AVERAGE_SPEED" to avg,
                            )
                        )
                    }
                }
            }
        }

        override fun onServiceAreaUpdate(infoArray: Array<AMapServiceAreaInfo>?) {
            if (infoArray == null) return
            val parsed = ArrayList<AmapSdkServiceArea>()
            val seen = HashSet<String>()
            for (info in infoArray) {
                val rawName = info.name?.trim().orEmpty()
                if (rawName.isEmpty()) continue
                val dist = info.remainDist
                if (dist <= 0) continue
                val isServiceArea = info.type == 0 || rawName.contains("服务区") || rawName.contains("停车区")
                if (!isServiceArea) continue
                val key = info.poiId?.takeIf { it.isNotBlank() } ?: rawName
                if (!seen.add(key)) continue
                val coord = info.coordinate
                val lat = coord?.latitude?.takeIf { it in 0.8..55.9 }
                val lon = coord?.longitude?.takeIf { it in 72.0..137.9 }
                parsed.add(
                    AmapSdkServiceArea(
                        name = rawName,
                        remainDistM = dist,
                        remainTimeSec = info.remainTime.coerceAtLeast(0),
                        type = info.type,
                        detail = info.detail,
                        poiId = info.poiId.orEmpty(),
                        lat = lat,
                        lon = lon,
                    )
                )
            }
            parsed.sortBy { it.remainDistM }
            rawServiceAreas = parsed
            serviceAreaAnchorRouteRemainM = latestRemainDistM
        }
        override fun showCross(cross: AMapNaviCross?) {crossEvent(1,cross!=null);showJunction(cross?.bitmap)}
        override fun hideCross() {crossEvent(1,false);showJunction(null)}
        override fun showModeCross(cross: AMapModelCross?) = crossEvent(2,cross!=null)
        override fun hideModeCross() = crossEvent(2,false)

        override fun showLaneInfo(laneInfos: Array<AMapLaneInfo>?, bg: ByteArray?, fg: ByteArray?) {
            val bgArr = bg?.map { it.toInt() and 0xFF }?.toIntArray() ?: return
            val fgArr = fg?.map { it.toInt() and 0xFF }?.toIntArray()
            if(recordSrLanes(bgArr,fgArr,null))publishSdkLanes(bgArr, fgArr, null)
        }

        override fun showLaneInfo(laneInfo: AMapLaneInfo?) {
            val info = laneInfo ?: return
            val bg=info.backgroundLane ?: intArrayOf()
            if(!recordSrLanes(bg,info.frontLane,info.laneCount))return
            publishSdkLanes(bg, info.frontLane, info.laneCount)
        }

        override fun hideLaneInfo() {
            srLanes=null
            hostRef?.get()?.let {
                mainHandler.post {
                    runCatching {
                        navLane = NavLane(emptyArray(), 0)
                        navi_lane_cnt = 0
                        vNavLaneText = ""
                        NaviV2Bridge.onLane(null)
                    }
                }
            }
        }

        override fun onCalculateRouteSuccess(ids: IntArray?) {
            handleRouteCalcSuccess(ids)
        }

        override fun onCalculateRouteSuccess(result: AMapCalcRouteResult?) {
            handleRouteCalcSuccess(result?.routeid)
        }

        override fun notifyParallelRoad(parallelRoadType: Int) = Unit
        override fun OnUpdateTrafficFacility(infos: Array<AMapNaviTrafficFacilityInfo>?) {
            handleCruiseCameras(infos)
        }
        override fun OnUpdateTrafficFacility(info: AMapNaviTrafficFacilityInfo?) {
            if (info != null) handleCruiseCameras(arrayOf(info))
        }
        override fun updateAimlessModeStatistics(stat: AimLessModeStat?) = Unit
        override fun updateAimlessModeCongestionInfo(info: AimLessModeCongestionInfo?) {
            handleCruiseCongestion(info)
        }
        override fun onPlayRing(type: Int) = Unit
        override fun onNaviRouteNotify(data: AMapNaviRouteNotifyData?) = Unit
        override fun onGpsSignalWeak(isWeak: Boolean) {
            if (isWeak && isNavigating && !isEmulatorMode && currentSpeedKph > 5f) notifyToast("GPS 信号较弱")
        }
    }

    private val aimlessListener = object : AimlessModeListener {
        override fun onUpdateTrafficFacility(infos: Array<AMapNaviTrafficFacilityInfo>?) {
            handleCruiseCameras(infos)
        }
        override fun onUpdateAimlessModeElecCameraInfo(infos: Array<AMapNaviTrafficFacilityInfo>?) {
            handleCruiseCameras(infos)
        }
        override fun updateAimlessModeStatistics(stat: AimLessModeStat?) = Unit
        override fun updateAimlessModeCongestionInfo(info: AimLessModeCongestionInfo?) {
            handleCruiseCongestion(info)
        }
    }

    private fun handleCruiseCameras(infos: Array<AMapNaviTrafficFacilityInfo>?) {
        if (isNavigating) return
        val now = System.currentTimeMillis()
        val best = infos?.filterNotNull()
            ?.filter { it.distance in 5..800 }
            ?.minByOrNull { it.distance }
        if (best != null) {
            cruiseCameraType = best.broadcastType
            cruiseCameraDistM = best.distance
            cruiseCameraSpeedKph = best.limitSpeed.coerceAtLeast(0)
            cruiseCameraAtMs = now
        }
    }

    private fun handleCruiseCongestion(info: AimLessModeCongestionInfo?) {
        if (isNavigating) return
        if (info == null) return
        val rn = info.roadName?.trim().orEmpty()
        if (rn.isNotEmpty()) cruiseRoadName = rn
        cruiseCongestionStatus = info.congestionStatus
        cruiseCongestionLenM = info.length
        cruiseCongestionAtMs = System.currentTimeMillis()
    }

    private fun recordSrLanes(bg:IntArray,fg:IntArray?,count:Int?):Boolean{
        val existing=srLanes
        val explicit=count!=null && count in 1..16
        val n=SrRoadContext.lanes(count,bg)
        if(n==0 || !SrRoadContext.acceptDiagram(existing?.generation==activeRouteGeneration && existing.declared,explicit))return false
        val arrows=if(bg.size>=n)AmapSdkMapper.convertSdkLanes(bg.copyOf(n),fg).laneStrings else emptyArray()
        srLanes=SrLanes(activeRouteGeneration,explicit,NavLane(arrows,n),List(n){ i ->
            fg?.getOrNull(i)?.let { AmapSdkMapper.laneActionToSemantics(it).joinToString("") }.orEmpty()
        })
        Log.d("SrRoad","lanes=$n declared=$count slots=${bg.size} bg=${bg.take(n)} fg=${fg?.take(n)}")
        return true
    }

    private fun publishSdkLanes(bg: IntArray, fg: IntArray?, declaredCount: Int? = null) {
        val n = SrRoadContext.lanes(declaredCount, bg)
        if (n <= 0 || bg.size < n) {
            hostRef?.get()?.let {
                mainHandler.post {
                    runCatching {
                        navLane = NavLane(emptyArray(), 0)
                        navi_lane_cnt = 0
                        vNavLaneText = ""
                        NaviV2Bridge.onLane(null)
                    }
                }
            }
            return
        }
        val trimmedBg = bg.copyOf(n)
        val trimmedFg = fg?.copyOf(minOf(fg.size, n))
        val conv = AmapSdkMapper.convertSdkLanes(trimmedBg, trimmedFg)
        val snapshot=srLanes ?: return
        hostRef?.get()?.let {
            mainHandler.post {
                runCatching {
                    if(srLanes!==snapshot || snapshot.generation!=activeRouteGeneration)return@post
                    navi_lane_cnt = conv.laneStrings.size
                    navLane = NavLane(conv.laneStrings, conv.laneStrings.size)
                    vNavLaneText = conv.displayIconBar
                    NaviV2Bridge.onLane(conv.laneInfos)
                }
            }
        }
    }

    private fun handleRouteCalcSuccess(ids: IntArray?) {
        val navi = naviInstance ?: return
        isCalculating = false
        val paths = navi.naviPaths
        val routeIds = (ids?.toList()?.takeIf { it.isNotEmpty() } ?: paths?.keys?.toList().orEmpty())
        if (routeIds.isEmpty()) {
            lastError = "未获取到有效路线"
            emitState()
            return
        }
        val chosen = routeIds.first()
        selectedRouteId = chosen
        runCatching { navi.selectRouteId(chosen) }

        val opts = ArrayList<AmapSdkRouteOption>(routeIds.size)
        for ((idx, rid) in routeIds.withIndex()) {
            val p = paths?.get(rid) ?: continue
            val lbl = p.labels?.takeIf { it.isNotBlank() } ?: when (idx) {
                0 -> "推荐方案"
                1 -> "备选方案二"
                else -> "备选方案${idx + 1}"
            }
            opts.add(
                AmapSdkRouteOption(
                    routeId = rid,
                    label = lbl,
                    lengthM = p.allLength,
                    timeSec = p.allTime,
                    trafficLightCount = p.trafficLightCount,
                    tollCostYuan = p.tollCost,
                    selected = (rid == chosen),
                )
            )
        }
        routeOptions = opts
        activeRouteGeneration += 1L
        if (isNavigating) {
            rawServiceAreas = emptyList()
            serviceAreaAnchorRouteRemainM = -1
            resetSectionLimit()
            navi.naviPath?.let { p ->
                if (p.allLength > 0) {
                    tripTotalDistM = p.allLength
                    latestRemainDistM = p.allLength
                    refreshTrafficBar(navi, p.allLength, force = true)
                }
                hostRef?.get()?.let { act ->
                    mainHandler.post {
                        runCatching {
                            act.updateRouteInfoState(
                                mapOf(
                                    "ROUTE_DISTANCE" to p.allLength,
                                    "ROUTE_TIME" to p.allTime,
                                )
                            )
                        }
                    }
                }
            }
        }
        syncSelectedPathGeometry(navi.naviPath)
        if(playback!=null && activeRouteGcj.size>=2){
            playback?.let{mainHandler.removeCallbacks(it)}
            playback=RouteReplay(navi,activeRouteGcj).also{mainHandler.post(it)}
        }
        lastError = ""
        lastStatusMsg = "已规划 ${opts.size} 条路线"

        val autoMode = pendingStartMode
        pendingStartMode = 0
        val ctx = appContext
        if (autoMode == 1 && ctx != null) {
            startNavigation(ctx, emulator = false)
        } else if (autoMode == 2 && ctx != null) {
            startNavigation(ctx, emulator = true)
        } else {
            emitState()
        }
    }
}
