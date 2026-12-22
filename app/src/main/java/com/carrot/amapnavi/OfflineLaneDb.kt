package com.carrot.amapnavi

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.zip.Inflater
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 全国离线精简地图引擎 V2（CNLN v2，兼容 v1；100% 本地离线，零服务器依赖）：
 *  - 车道数 + 对向车道数（含双向路与分离式对向路检测）
 *  - 4m 精细道路线形向前追踪（450m）→ 36 段 10m 曲率剖面 + 急弯建议车速 + 真实岔路/匝道分岔探测
 *  - 隧道 / 高架桥精确起止与剩余长度
 *  - 离线道路名 & 高速编号、离线限速、地面转向箭头（turn:lanes）
 *  - 沿途离线设施：高速服务区（60km 内下一服务区）、收费站、高速出口、红绿灯路口
 *  - 本机自学习缓存（learned_lanes.bin）：高德导航遇到新路段自动记录车道数与限速
 */
object OfflineLaneDb {
    private const val TAG = "OfflineLaneDb"
    private const val ASSET_NAME = "china_lanes.bin"
    private const val LEARNED_FILE_NAME = "learned_lanes.bin"
    private const val MAGIC = 0x4E4C4E43 // "CNLN" little-endian
    private const val MAX_CACHED_TILES = 16
    private const val MAX_LEARNED_ENTRIES = 8000
    private const val NO_NAME = 0xFFFF

    const val POI_SERVICE_AREA = 1
    const val POI_TOLL_BOOTH = 2
    const val POI_HIGHWAY_EXIT = 3
    const val POI_TRAFFIC_SIGNAL = 4

    // Turn lane bitmask (matches build_offline_lane_db.py)
    const val TM_LEFT = 0x01
    const val TM_STRAIGHT = 0x02
    const val TM_RIGHT = 0x04
    const val TM_UTURN = 0x08
    const val TM_SLIGHT_LEFT = 0x10
    const val TM_SLIGHT_RIGHT = 0x20

    data class Hit(
        val laneCount: Int,
        val roadClass: Int,          // 1=高速, 2=高速匝道, 3=快速路/国道, 4=快速路匝道, 5=主干道, 6=次干道
        val hasEmergencyLane: Boolean,
        val maxSpeedKph: Int,
        val distM: Float,
        val fromLearned: Boolean = false,
        val oppLaneCount: Int = 0,
        val isTunnel: Boolean = false,
        val isBridge: Boolean = false,
        val roadName: String = "",
        val turnLanes: IntArray = IntArray(0),
        val aheadCurveK: FloatArray = FloatArray(0),
        val aheadCurveValidM: Float = 0f,
        val curveDistM: Int = 0,
        val curveRadiusM: Int = 0,
        val curveSpeedKph: Int = 0,
        val forkSide: Int = 0,       // -1=left, 0=none, +1=right
        val forkDistM: Int = 0,
        val tunnelDistM: Int = -1,   // -1=none, 0=inside, >0=approaching
        val tunnelLenM: Int = 0,
        val tollDistM: Int = 0,
        val tollName: String = "",
        val exitDistM: Int = 0,
        val exitName: String = "",
        val signalDistM: Int = 0,
        val nextSapaDistM: Int = 0,
        val nextSapaName: String = "",
        val wayKey: Int = 0,
        val uncertainLanes: Boolean = true,
    )

    private class WayRecord(
        val flags: Int,
        val fwdLanes: Int,
        val bwdLanes: Int,
        val maxSpeedKph: Int,
        val name: String,
        val fwdTurns: ByteArray,
        val bwdTurns: ByteArray,
        val lats1e5: IntArray,
        val lons1e5: IntArray,
    ) {
        val roadClass: Int get() = flags and 0x07
        val isOneway: Boolean get() = (flags and 0x08) != 0
        val hasEmergency: Boolean get() = (flags and 0x10) != 0
        val isTunnel: Boolean get() = (flags and 0x20) != 0
        val isBridge: Boolean get() = (flags and 0x40) != 0
    }

    private class PoiRecord(
        val type: Int,
        val lat1e5: Int,
        val lon1e5: Int,
        val name: String,
    )

    private class TileData(
        val ways: List<WayRecord>,
        val pois: List<PoiRecord>,
    )

    private class LearnedEntry(
        val lanes: Int,
        val roadClass: Int,
        val hasEmergency: Boolean,
        val updatedSec: Long,
    )

    private val lock = Any()
    @Volatile private var inited = false
    @Volatile private var dbAvailable = false
    private var appContext: Context? = null
    private var dbFile: File? = null
    private var dbVersion: Int = 1
    private var gridScale: Int = 4
    private var tileKeys: IntArray = IntArray(0)
    private var tileOffsets: IntArray = IntArray(0)
    private var tileCompLens: IntArray = IntArray(0)

    private val tileLru = object : LinkedHashMap<Int, TileData>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, TileData>?): Boolean {
            return size > MAX_CACHED_TILES
        }
    }

    private val learnedMap = object : LinkedHashMap<Long, LearnedEntry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, LearnedEntry>?): Boolean {
            return size > MAX_LEARNED_ENTRIES
        }
    }
    private var learnedDirty = false
    private var lastLearnedSaveMs = 0L

    fun init(context: Context) {
        if (inited) return
        synchronized(lock) {
            if (inited) return
            inited = true
            appContext = context.applicationContext
            loadLearnedCache(context.applicationContext)
            prepareAssetDbFile(context.applicationContext)?.let { file ->
                if (loadIndex(file)) {
                    dbFile = file
                    dbAvailable = true
                    Log.i(TAG, "Offline map V$dbVersion ready: ${tileKeys.size} tiles (${file.length() / 1024} KB)")
                }
            }
        }
    }

    internal fun initFromFileForTest(file: File): Boolean {
        synchronized(lock) {
            tileLru.clear()
            learnedMap.clear()
            inited = true
            dbAvailable = false
            dbFile = null
            val ok = loadIndex(file)
            if (ok) {
                dbFile = file
                dbAvailable = true
            }
            return ok
        }
    }

    fun isReady(): Boolean = dbAvailable

    fun query(
        latWgs: Double,
        lonWgs: Double,
        bearingDeg: Float,
        speedKph: Float,
        preferHighway: Boolean = false,
        routeName: String = "",
        previousWay: Int = 0,
    ): Hit? {
        if (!latWgs.isFinite() || !lonWgs.isFinite() || abs(latWgs) < 1.0 || abs(lonWgs) < 1.0) return null
        val hasBearing = bearingDeg.isFinite() && speedKph >= 5f
        val learnedHit = queryLearned(latWgs, lonWgs, bearingDeg, hasBearing)

        if (!dbAvailable) return learnedHit

        val latIdx = floor((latWgs + 90.0) * gridScale).toInt()
        val lonIdx = floor((lonWgs + 180.0) * gridScale).toInt()
        val latFrac = (latWgs + 90.0) * gridScale - latIdx
        val lonFrac = (lonWgs + 180.0) * gridScale - lonIdx
        val latOffsets = when {
            latFrac < 0.02 -> intArrayOf(0, -1)
            latFrac > 0.98 -> intArrayOf(0, 1)
            else -> intArrayOf(0)
        }
        val lonOffsets = when {
            lonFrac < 0.02 -> intArrayOf(0, -1)
            lonFrac > 0.98 -> intArrayOf(0, 1)
            else -> intArrayOf(0)
        }

        val cosLat = cos(latWgs * PI / 180.0)
        val maxDistM = if (preferHighway) 38f else 30f

        var bestWay: WayRecord? = null
        var bestSegIdx = 0
        var bestT = 0.0
        var bestForward = true
        var bestLanes = 0
        var bestOppLanes = 0
        var bestDistM = maxDistM
        var bestSegBearing = if (hasBearing) bearingDeg else 0f
        var bestScore = Float.MAX_VALUE
        var secondScore = Float.MAX_VALUE
        var wayKey = 0

        val localTiles = ArrayList<TileData>(4)
        for (dLat in latOffsets) {
            for (dLon in lonOffsets) {
                val td = getTileData(latIdx + dLat, lonIdx + dLon) ?: continue
                localTiles.add(td)
                for (w in td.ways) {
                    val pts = w.lats1e5.size
                    if (pts < 2) continue
                    val identity = (((w.name.hashCode() * 31 + w.flags) * 31 +
                        w.lats1e5.first()) * 31 + w.lons1e5.first()) * 31 +
                        w.lats1e5.last() * 37 + w.lons1e5.last()
                    for (i in 0 until pts - 1) {
                        val aLat = w.lats1e5[i] / 1e5
                        val aLon = w.lons1e5[i] / 1e5
                        val bLat = w.lats1e5[i + 1] / 1e5
                        val bLon = w.lons1e5[i + 1] / 1e5

                        val minLat = if (aLat < bLat) aLat else bLat
                        val maxLat = if (aLat > bLat) aLat else bLat
                        if (latWgs < minLat - 0.0005 || latWgs > maxLat + 0.0005) continue
                        val minLon = if (aLon < bLon) aLon else bLon
                        val maxLon = if (aLon > bLon) aLon else bLon
                        if (lonWgs < minLon - 0.0006 || lonWgs > maxLon + 0.0006) continue

                        val dx = (bLon - aLon) * cosLat * 111320.0
                        val dy = (bLat - aLat) * 111320.0
                        val px = (lonWgs - aLon) * cosLat * 111320.0
                        val py = (latWgs - aLat) * 111320.0
                        val len2 = dx * dx + dy * dy
                        if (len2 < 1.0) continue

                        val t = ((px * dx + py * dy) / len2).coerceIn(0.0, 1.0)
                        val distM = hypot(px - t * dx, py - t * dy).toFloat()
                        if (distM > maxDistM) continue

                        val segBearing = (((atan2(dx, dy) * 180.0 / PI) + 360.0) % 360.0).toFloat()
                        val matchedLanes: Int
                        val oppLanes: Int
                        val isForward: Boolean
                        var angleErr = 0f

                        if (hasBearing) {
                            val fwdDiff = angleDiffDeg(bearingDeg, segBearing)
                            val bwdDiff = angleDiffDeg(bearingDeg, (segBearing + 180f) % 360f)
                            val canFwd = !w.isOneway || w.fwdLanes > 0 || (w.fwdLanes == 0 && w.bwdLanes == 0)
                            val canBwd = !w.isOneway || w.bwdLanes > 0
                            if (canFwd && fwdDiff <= 45f && (!canBwd || fwdDiff <= bwdDiff)) {
                                matchedLanes = w.fwdLanes
                                oppLanes = w.bwdLanes
                                isForward = true
                                angleErr = fwdDiff
                            } else if (canBwd && bwdDiff <= 45f) {
                                matchedLanes = w.bwdLanes
                                oppLanes = w.fwdLanes
                                isForward = false
                                angleErr = bwdDiff
                            } else {
                                continue
                            }
                        } else {
                            if (w.fwdLanes > 0 || w.bwdLanes == 0) {
                                matchedLanes = w.fwdLanes
                                oppLanes = w.bwdLanes
                                isForward = true
                            } else {
                                matchedLanes = w.bwdLanes
                                oppLanes = w.fwdLanes
                                isForward = false
                            }
                        }

                        var score = distM + angleErr * 0.30f
                        if (matchedLanes == 0) score += 2.5f
                        if (preferHighway) {
                            val fastHw = speedKph >= 65f
                            score += when (w.roadClass) {
                                1 -> -7f
                                3 -> -3f
                                2 -> if (fastHw) 9f else 3f
                                4 -> if (fastHw) 12f else 4f
                                else -> if (fastHw) 18f else 8f
                            }
                        }
                        val id = if (isForward) identity else identity.inv()
                        val onRoute = w.name.isNotBlank() && routeName == w.name
                        if (onRoute) score -= 9f
                        if (id == previousWay && distM < 12f && angleErr < 20f) score -= 3f
                        if (score < bestScore) {
                            if (bestWay !== w) secondScore = bestScore
                            wayKey = id
                            bestScore = score
                            bestWay = w
                            bestSegIdx = i
                            bestT = t
                            bestForward = isForward
                            bestLanes = matchedLanes
                            bestOppLanes = oppLanes
                            bestDistM = distM
                            bestSegBearing = if (isForward) segBearing else ((segBearing + 180f) % 360f)
                        } else if (bestWay !== w && score < secondScore) secondScore = score
                    }
                }
            }
        }

        val mw = bestWay ?: return learnedHit
        val travelBearing = if (hasBearing) bearingDeg else bestSegBearing
        val travelRad = travelBearing * PI / 180.0
        val fwdEx = sin(travelRad)
        val fwdNy = cos(travelRad)

        // 1. 若匹配的是单向分离式道路（oppLanes == 0），扫描左侧 48m 内的反向平行车道获取精确对向车道数
        var resolvedOppLanes = bestOppLanes
        if (resolvedOppLanes == 0 && localTiles.isNotEmpty()) {
            var bestOppDist = 48.0
            for (td in localTiles) {
                for (w in td.ways) {
                    if (w === mw) continue
                    if (abs(w.roadClass - mw.roadClass) > 2) continue
                    val nPts = w.lats1e5.size
                    if (nPts < 2) continue
                    for (i in 0 until nPts - 1) {
                        val aLat = w.lats1e5[i] / 1e5
                        val aLon = w.lons1e5[i] / 1e5
                        val bLat = w.lats1e5[i + 1] / 1e5
                        val bLon = w.lons1e5[i + 1] / 1e5
                        if (abs(aLat - latWgs) > 0.0012 && abs(bLat - latWgs) > 0.0012) continue
                        if (abs(aLon - lonWgs) > 0.0014 && abs(bLon - lonWgs) > 0.0014) continue
                        val dx = (bLon - aLon) * cosLat * 111320.0
                        val dy = (bLat - aLat) * 111320.0
                        val l2 = dx * dx + dy * dy
                        if (l2 < 1.0) continue
                        val px = (lonWgs - aLon) * cosLat * 111320.0
                        val py = (latWgs - aLat) * 111320.0
                        val tt = ((px * dx + py * dy) / l2).coerceIn(0.0, 1.0)
                        val cx = aLon + (bLon - aLon) * tt
                        val cy = aLat + (bLat - aLat) * tt
                        val ox = (cx - lonWgs) * cosLat * 111320.0
                        val oy = (cy - latWgs) * 111320.0
                        val d = hypot(ox, oy)
                        if (d < 3.0 || d > bestOppDist) continue
                        // Right-hand driving: opposite carriageway sits on our LEFT (rightLat < -2.5m)
                        val rightLat = ox * fwdNy - oy * fwdEx
                        if (rightLat > -2.5) continue
                        val sb = (((atan2(dx, dy) * 180.0 / PI) + 360.0) % 360.0).toFloat()
                        val oppHeadingDiff = angleDiffDeg((travelBearing + 180f) % 360f, sb)
                        val oppRevDiff = angleDiffDeg((travelBearing + 180f) % 360f, (sb + 180f) % 360f)
                        val candLanes = when {
                            oppHeadingDiff <= 38f && w.fwdLanes > 0 -> w.fwdLanes
                            oppRevDiff <= 38f && w.bwdLanes > 0 -> w.bwdLanes
                            oppHeadingDiff <= 38f && w.isOneway -> if (bestLanes > 0) bestLanes else 2
                            else -> 0
                        }
                        if (candLanes > 0) {
                            bestOppDist = d
                            resolvedOppLanes = candLanes
                        }
                    }
                }
            }
        }

        // 2. 沿道路线形向前追踪 450m：生成 36 段 10m 曲率剖面、急弯建议车速、隧道起止/长度、分岔口探测
        val traced = traceAhead(
            startLat = latWgs,
            startLon = lonWgs,
            startWay = mw,
            startSegIdx = bestSegIdx,
            startT = bestT,
            startForward = bestForward,
            travelBearing = travelBearing,
            cosLat = cosLat,
            localTiles = localTiles,
        )

        // 3. 前方设施 POI 查询（收费站 / 高速出口 / 红绿灯 / 60km 内下一高速服务区）
        var tollDist = 0
        var tollName = ""
        var exitDist = 0
        var exitName = ""
        var signalDist = 0
        var nextSapaDist = 0
        var nextSapaName = ""

        val isHighwayLike = mw.roadClass == 1 || mw.roadClass == 2
        val maxPoiTiles = if (isHighwayLike) 2 else 0
        val searchedTileKeys = HashSet<Int>(16)

        fun scanPoisInTile(td: TileData) {
            for (p in td.pois) {
                val pLat = p.lat1e5 / 1e5
                val pLon = p.lon1e5 / 1e5
                val ox = (pLon - lonWgs) * cosLat * 111320.0
                val oy = (pLat - latWgs) * 111320.0
                val along = ox * fwdEx + oy * fwdNy
                if (along < 12.0) continue
                val lateral = abs(ox * fwdNy - oy * fwdEx)

                when (p.type) {
                    POI_TRAFFIC_SIGNAL -> {
                        if (!isHighwayLike && along <= 220.0 && lateral <= 26.0) {
                            val d = along.roundToInt()
                            if (signalDist == 0 || d < signalDist) signalDist = d
                        }
                    }
                    POI_TOLL_BOOTH -> {
                        if (along <= 1200.0 && lateral <= maxOf(45.0, along * 0.14)) {
                            val d = along.roundToInt()
                            if (tollDist == 0 || d < tollDist) {
                                tollDist = d
                                tollName = p.name
                            }
                        }
                    }
                    POI_HIGHWAY_EXIT -> {
                        if (isHighwayLike && along <= 1200.0 && lateral <= maxOf(55.0, along * 0.15)) {
                            val d = along.roundToInt()
                            if (exitDist == 0 || d < exitDist) {
                                exitDist = d
                                exitName = p.name
                            }
                        }
                    }
                    POI_SERVICE_AREA -> {
                        if (isHighwayLike && along <= 60_000.0 && lateral <= maxOf(280.0, along * 0.16)) {
                            val d = along.roundToInt()
                            if (nextSapaDist == 0 || d < nextSapaDist) {
                                nextSapaDist = d
                                nextSapaName = p.name
                            }
                        }
                    }
                }
            }
        }

        for (td in localTiles) scanPoisInTile(td)
        if (isHighwayLike) {
            // Search forward tiles along heading vector up to ~55km (2 tile steps) for next service area
            for (step in 1..maxPoiTiles) {
                val probeLat = latWgs + fwdNy * (step * 24_000.0) / 111320.0
                val probeLon = lonWgs + fwdEx * (step * 24_000.0) / (cosLat * 111320.0)
                val pLi = floor((probeLat + 90.0) * gridScale).toInt()
                val pLj = floor((probeLon + 180.0) * gridScale).toInt()
                for (d1 in -1..1) {
                    for (d2 in -1..1) {
                        val li = pLi + d1
                        val lj = pLj + d2
                        if (li == latIdx && lj == lonIdx) continue
                        val tk = ((li and 0xFFFF) shl 16) or (lj and 0xFFFF)
                        if (!searchedTileKeys.add(tk)) continue
                        getTileData(li, lj)?.let { scanPoisInTile(it) }
                    }
                }
            }
        }

        // 转向车道箭头（按行驶方向选 fwdTurns / bwdTurns）
        val rawTurns = if (bestForward) mw.fwdTurns else mw.bwdTurns
        val turnLanes = if (rawTurns.isNotEmpty()) IntArray(rawTurns.size) { rawTurns[it].toInt() and 0xFF } else IntArray(0)

        // 自学习缓存（真实高德历史） > OSM 显式 lanes > OSM 显式 turn:lanes 槽数 > 前方同路追踪显式 lanes
        val finalLanes = when {
            learnedHit != null && learnedHit.laneCount in 1..8 -> learnedHit.laneCount
            bestLanes in 1..8 -> bestLanes
            turnLanes.size in 1..8 -> turnLanes.size
            traced.fallbackLanes in 1..8 -> traced.fallbackLanes
            else -> 0
        }
        val finalMaxSpeed = if (mw.maxSpeedKph > 0) mw.maxSpeedKph else traced.fallbackMaxSpeed
        val finalName = if (mw.name.isNotEmpty()) mw.name else traced.fallbackName

        return Hit(
            laneCount = finalLanes,
            roadClass = mw.roadClass,
            hasEmergencyLane = mw.hasEmergency,
            maxSpeedKph = finalMaxSpeed,
            distM = bestDistM,
            wayKey = wayKey,
            uncertainLanes = !hasBearing || bestDistM > 11f || bestLanes == 0 ||
                secondScore - bestScore < 4f || angleDiffDeg(bestSegBearing, bearingDeg) > 22f ||
                (routeName.isNotEmpty() && mw.name.isNotEmpty() && routeName != mw.name),
            fromLearned = learnedHit != null,
            oppLaneCount = resolvedOppLanes,
            isTunnel = mw.isTunnel,
            isBridge = mw.isBridge,
            roadName = finalName,
            turnLanes = turnLanes,
            aheadCurveK = traced.curveK,
            aheadCurveValidM = traced.curveValidM,
            curveDistM = traced.curveDistM,
            curveRadiusM = traced.curveRadiusM,
            curveSpeedKph = traced.curveSpeedKph,
            forkSide = traced.forkSide,
            forkDistM = traced.forkDistM,
            tunnelDistM = traced.tunnelDistM,
            tunnelLenM = traced.tunnelLenM,
            tollDistM = tollDist,
            tollName = tollName,
            exitDistM = exitDist,
            exitName = exitName,
            signalDistM = signalDist,
            nextSapaDistM = nextSapaDist,
            nextSapaName = nextSapaName,
        )
    }

    private class TraceResult(
        val curveK: FloatArray,
        val curveValidM: Float,
        val curveDistM: Int,
        val curveRadiusM: Int,
        val curveSpeedKph: Int,
        val forkSide: Int,
        val forkDistM: Int,
        val tunnelDistM: Int,
        val tunnelLenM: Int,
        val fallbackLanes: Int,
        val fallbackMaxSpeed: Int,
        val fallbackName: String,
    )

    private fun traceAhead(
        startLat: Double,
        startLon: Double,
        startWay: WayRecord,
        startSegIdx: Int,
        startT: Double,
        startForward: Boolean,
        travelBearing: Float,
        cosLat: Double,
        localTiles: List<TileData>,
    ): TraceResult {
        val maxTraceM = 460.0
        val polyX = ArrayList<Double>(48)
        val polyY = ArrayList<Double>(48)
        val polyS = ArrayList<Double>(48)

        fun toLocalXY(lat: Double, lon: Double): Pair<Double, Double> {
            return ((lon - startLon) * cosLat * 111320.0) to ((lat - startLat) * 111320.0)
        }

        // Start at projected point on segment
        val aLat0 = startWay.lats1e5[startSegIdx] / 1e5
        val aLon0 = startWay.lons1e5[startSegIdx] / 1e5
        val bLat0 = startWay.lats1e5[startSegIdx + 1] / 1e5
        val bLon0 = startWay.lons1e5[startSegIdx + 1] / 1e5
        val p0Lat = aLat0 + (bLat0 - aLat0) * startT
        val p0Lon = aLon0 + (bLon0 - aLon0) * startT
        val p0xy = toLocalXY(p0Lat, p0Lon)
        polyX.add(p0xy.first); polyY.add(p0xy.second); polyS.add(0.0)

        var totalS = 0.0
        var curWay = startWay
        var curFwd = startForward
        var curHeading = travelBearing
        var fallbackLanes = if (startForward) startWay.fwdLanes else startWay.bwdLanes
        var fallbackSpeed = startWay.maxSpeedKph
        var fallbackName = startWay.name

        var tunnelDistM = if (startWay.isTunnel) 0 else -1
        var tunnelStartS = if (startWay.isTunnel) 0.0 else -1.0
        var tunnelEndS = if (startWay.isTunnel) 0.0 else -1.0
        var tunnelClosed = false
        var forkSide = 0
        var forkDistM = 0

        val visitedWays = HashSet<WayRecord>(8)
        visitedWays.add(startWay)

        fun appendPoint(lat: Double, lon: Double, inTun: Boolean) {
            val xy = toLocalXY(lat, lon)
            val ds = hypot(xy.first - polyX.last(), xy.second - polyY.last())
            if (ds < 1.5) return
            val dx = xy.first - polyX.last()
            val dy = xy.second - polyY.last()
            curHeading = (((atan2(dx, dy) * 180.0 / PI) + 360.0) % 360.0).toFloat()
            totalS += ds
            polyX.add(xy.first); polyY.add(xy.second); polyS.add(totalS)
            if (inTun && !tunnelClosed) {
                if (tunnelDistM < 0) {
                    tunnelDistM = (totalS - ds).roundToInt().coerceAtLeast(1)
                    tunnelStartS = totalS - ds
                }
                tunnelEndS = totalS
            } else if (!inTun && tunnelDistM >= 0 && !tunnelClosed) {
                tunnelClosed = true
            }
        }

        // Consume remainder of startWay
        if (curFwd) {
            for (i in (startSegIdx + 1) until curWay.lats1e5.size) {
                appendPoint(curWay.lats1e5[i] / 1e5, curWay.lons1e5[i] / 1e5, curWay.isTunnel)
                if (totalS >= maxTraceM) break
            }
        } else {
            for (i in startSegIdx downTo 0) {
                appendPoint(curWay.lats1e5[i] / 1e5, curWay.lons1e5[i] / 1e5, curWay.isTunnel)
                if (totalS >= maxTraceM) break
            }
        }

        // Chain up to 8 connected continuation ways (also checking for diverging motorway_link/trunk_link forks!)
        var hops = 0
        while (totalS < maxTraceM && hops < 8) {
            hops++
            val endLat1e5 = if (curFwd) curWay.lats1e5.last() else curWay.lats1e5.first()
            val endLon1e5 = if (curFwd) curWay.lons1e5.last() else curWay.lons1e5.first()

            var nextWay: WayRecord? = null
            var nextFwd = true
            var bestScore = Float.MAX_VALUE

            for (td in localTiles) {
                for (w in td.ways) {
                    if (w in visitedWays) continue
                    val nPts = w.lats1e5.size
                    if (nPts < 2) continue

                    // Check start endpoint -> forward
                    val dStart = hypot(
                        (w.lons1e5[0] - endLon1e5) / 1e5 * cosLat * 111320.0,
                        (w.lats1e5[0] - endLat1e5) / 1e5 * 111320.0,
                    )
                    if (dStart <= 18.0 && (!w.isOneway || w.fwdLanes > 0 || (w.fwdLanes == 0 && w.bwdLanes == 0))) {
                        val dx = (w.lons1e5[1] - w.lons1e5[0]) / 1e5 * cosLat * 111320.0
                        val dy = (w.lats1e5[1] - w.lats1e5[0]) / 1e5 * 111320.0
                        val brg = (((atan2(dx, dy) * 180.0 / PI) + 360.0) % 360.0).toFloat()
                        val diff = angleDiffDeg(curHeading, brg)
                        val signedDiff = signedAngleDiffDeg(curHeading, brg)
                        // Detect diverging exit ramp (link branching off mainline by 8°..55°)
                        if (forkSide == 0 && totalS in 22.0..280.0 && (curWay.roadClass == 1 || curWay.roadClass == 3) &&
                            (w.roadClass == 2 || w.roadClass == 4) && abs(signedDiff) in 6f..60f
                        ) {
                            forkSide = if (signedDiff > 0f) 1 else -1
                            forkDistM = totalS.roundToInt()
                        }
                        if (diff <= 42f) {
                            val classPen = if (w.roadClass == curWay.roadClass) 0f else if (w.roadClass == 2 || w.roadClass == 4) 18f else 8f
                            val sc = dStart.toFloat() + diff * 0.6f + classPen
                            if (sc < bestScore) {
                                bestScore = sc
                                nextWay = w
                                nextFwd = true
                            }
                        }
                    }

                    // Check end endpoint -> backward (for two-way ways)
                    if (!w.isOneway || w.bwdLanes > 0) {
                        val last = nPts - 1
                        val dEnd = hypot(
                            (w.lons1e5[last] - endLon1e5) / 1e5 * cosLat * 111320.0,
                            (w.lats1e5[last] - endLat1e5) / 1e5 * 111320.0,
                        )
                        if (dEnd <= 18.0) {
                            val dx = (w.lons1e5[last - 1] - w.lons1e5[last]) / 1e5 * cosLat * 111320.0
                            val dy = (w.lats1e5[last - 1] - w.lats1e5[last]) / 1e5 * 111320.0
                            val brg = (((atan2(dx, dy) * 180.0 / PI) + 360.0) % 360.0).toFloat()
                            val diff = angleDiffDeg(curHeading, brg)
                            if (diff <= 42f) {
                                val classPen = if (w.roadClass == curWay.roadClass) 0f else 10f
                                val sc = dEnd.toFloat() + diff * 0.6f + classPen
                                if (sc < bestScore) {
                                    bestScore = sc
                                    nextWay = w
                                    nextFwd = false
                                }
                            }
                        }
                    }
                }
            }

            val nw = nextWay ?: break
            visitedWays.add(nw)
            curWay = nw
            curFwd = nextFwd
            if (fallbackLanes == 0) fallbackLanes = if (curFwd) nw.fwdLanes else nw.bwdLanes
            if (fallbackSpeed == 0) fallbackSpeed = nw.maxSpeedKph
            if (fallbackName.isEmpty()) fallbackName = nw.name
            if (curFwd) {
                for (i in 1 until nw.lats1e5.size) {
                    appendPoint(nw.lats1e5[i] / 1e5, nw.lons1e5[i] / 1e5, nw.isTunnel)
                    if (totalS >= maxTraceM) break
                }
            } else {
                for (i in (nw.lats1e5.size - 2) downTo 0) {
                    appendPoint(nw.lats1e5[i] / 1e5, nw.lons1e5[i] / 1e5, nw.isTunnel)
                    if (totalS >= maxTraceM) break
                }
            }
        }

        // Compute 36-bin (10m step) curvature profile + sharpest curve advisory speed
        val bins = 36
        val stepM = 10.0
        val curveK = FloatArray(bins)
        val validM = totalS.toFloat().coerceAtMost(360f)
        var sharpestK = 0f
        var sharpestDistM = 0

        if (polyS.size >= 3 && totalS >= 30.0) {
            fun sampleXY(sReq: Double): Pair<Double, Double> {
                if (sReq <= 0.0) return polyX[0] to polyY[0]
                if (sReq >= polyS.last()) return polyX.last() to polyY.last()
                var lo = 0
                var hi = polyS.size - 1
                while (lo + 1 < hi) {
                    val mid = (lo + hi) ushr 1
                    if (polyS[mid] <= sReq) lo = mid else hi = mid
                }
                val span = (polyS[hi] - polyS[lo]).coerceAtLeast(1e-6)
                val u = ((sReq - polyS[lo]) / span).coerceIn(0.0, 1.0)
                return (polyX[lo] + (polyX[hi] - polyX[lo]) * u) to (polyY[lo] + (polyY[hi] - polyY[lo]) * u)
            }

            val rawK = FloatArray(bins)
            for (b in 0 until bins) {
                val sMid = (b + 0.5) * stepM
                if (sMid + 12.0 > totalS) break
                val sA = (sMid - 12.0).coerceAtLeast(0.0)
                val sB = sMid
                val sC = (sMid + 12.0).coerceAtMost(totalS)
                val ds1 = sB - sA
                val ds2 = sC - sB
                if (ds1 < 4.0 || ds2 < 4.0) continue
                val pA = sampleXY(sA)
                val pB = sampleXY(sB)
                val pC = sampleXY(sC)
                val h1 = atan2(pB.first - pA.first, pB.second - pA.second)
                val h2 = atan2(pC.first - pB.first, pC.second - pB.second)
                var dTheta = h2 - h1
                while (dTheta > PI) dTheta -= 2.0 * PI
                while (dTheta < -PI) dTheta += 2.0 * PI
                // +k = right turn, -k = left turn (matches SR Frenet convention!)
                val k = (dTheta / (0.5 * (ds1 + ds2))).toFloat().coerceIn(-0.014f, 0.014f)
                rawK[b] = k
            }
            // 3-tap box smoothing for ultra-silky 3D road clothoid
            for (b in 0 until bins) {
                val kPrev = if (b > 0) rawK[b - 1] else rawK[b]
                val kNext = if (b + 1 < bins) rawK[b + 1] else rawK[b]
                val ks = (kPrev * 0.25f + rawK[b] * 0.5f + kNext * 0.25f)
                curveK[b] = ks
                val distM = ((b + 1) * stepM).toInt()
                if (distM in 30..330 && abs(ks) > abs(sharpestK)) {
                    sharpestK = ks
                    sharpestDistM = distM
                }
            }
        }

        var curveDistM = 0
        var curveRadiusM = 0
        var curveSpeedKph = 0
        val absK = abs(sharpestK)
        if (absK >= 0.0034f) { // R <= ~294m
            val r = (1.0f / absK).roundToInt().coerceIn(20, 400)
            // Comfortable lateral accel 2.1 m/s^2 -> v = sqrt(2.1 * R) * 3.6
            val vAdv = (sqrt(2.1 * r) * 3.6 / 5.0).roundToInt() * 5
            if (vAdv in 25..100) {
                curveDistM = sharpestDistM
                curveRadiusM = r
                curveSpeedKph = vAdv
            }
        }

        val tunnelLenM = if (tunnelDistM >= 0 && tunnelEndS > tunnelStartS) {
            (tunnelEndS - tunnelStartS).roundToInt().coerceAtLeast(60)
        } else 0

        return TraceResult(
            curveK = curveK,
            curveValidM = validM,
            curveDistM = curveDistM,
            curveRadiusM = curveRadiusM,
            curveSpeedKph = curveSpeedKph,
            forkSide = forkSide,
            forkDistM = forkDistM,
            tunnelDistM = tunnelDistM,
            tunnelLenM = tunnelLenM,
            fallbackLanes = fallbackLanes,
            fallbackMaxSpeed = fallbackSpeed,
            fallbackName = fallbackName,
        )
    }

    fun recordLearned(
        latWgs: Double,
        lonWgs: Double,
        bearingDeg: Float,
        lanes: Int,
        roadClass: Int,
        hasEmergency: Boolean,
    ) {
        if (lanes !in 1..8 || !latWgs.isFinite() || !lonWgs.isFinite() || !bearingDeg.isFinite()) return
        if (abs(latWgs) < 1.0 || abs(lonWgs) < 1.0) return
        val key = learnedKey(latWgs, lonWgs, bearingDeg)
        val nowMs = System.currentTimeMillis()
        synchronized(lock) {
            val prev = learnedMap[key]
            if (prev != null && prev.lanes == lanes && prev.roadClass == roadClass) return
            learnedMap[key] = LearnedEntry(lanes, roadClass, hasEmergency, nowMs / 1000L)
            learnedDirty = true
            if (nowMs - lastLearnedSaveMs >= 30_000L) {
                lastLearnedSaveMs = nowMs
                saveLearnedCacheLocked()
            }
        }
    }

    fun flushLearned() {
        synchronized(lock) {
            if (learnedDirty) saveLearnedCacheLocked()
        }
    }

    private fun queryLearned(latWgs: Double, lonWgs: Double, bearingDeg: Float, hasBearing: Boolean): Hit? {
        if (!hasBearing || learnedMap.isEmpty()) return null
        val key = learnedKey(latWgs, lonWgs, bearingDeg)
        synchronized(lock) {
            val entry = learnedMap[key] ?: return null
            return Hit(
                laneCount = entry.lanes,
                roadClass = entry.roadClass,
                hasEmergencyLane = entry.hasEmergency,
                maxSpeedKph = 0,
                distM = 0f,
                fromLearned = true,
            )
        }
    }

    private fun learnedKey(latWgs: Double, lonWgs: Double, bearingDeg: Float): Long {
        val latCell = ((latWgs + 90.0) * 1000.0).roundToInt().toLong() and 0xFFFFFFL
        val lonCell = ((lonWgs + 180.0) * 1000.0).roundToInt().toLong() and 0xFFFFFFL
        val hBucket = ((((bearingDeg % 360f) + 360f) % 360f) / 30f).toInt().coerceIn(0, 11).toLong()
        return (latCell shl 28) or (lonCell shl 4) or hBucket
    }

    private fun prepareAssetDbFile(ctx: Context): File? {
        val outFile = File(ctx.filesDir, ASSET_NAME)
        try {
            val assetLen = try {
                ctx.assets.openFd(ASSET_NAME).use { it.length }
            } catch (_: Throwable) {
                -1L
            }
            if (outFile.exists() && assetLen > 0 && outFile.length() == assetLen) {
                return outFile
            }
            ctx.assets.open(ASSET_NAME).use { ins ->
                val tmp = File(ctx.filesDir, "$ASSET_NAME.tmp")
                BufferedOutputStream(FileOutputStream(tmp), 65536).use { outs ->
                    ins.copyTo(outs, 65536)
                }
                if (outFile.exists()) outFile.delete()
                tmp.renameTo(outFile)
            }
            return outFile
        } catch (t: Throwable) {
            Log.w(TAG, "Offline map asset unavailable: ${t.message}")
            return if (outFile.exists()) outFile else null
        }
    }

    private fun loadIndex(file: File): Boolean {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 12L) return false
                val hdr = ByteArray(12)
                raf.readFully(hdr)
                val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val magic = hb.int
                val ver = hb.short.toInt() and 0xFFFF
                val scale = hb.short.toInt() and 0xFFFF
                val count = hb.int
                if (magic != MAGIC || (ver != 1 && ver != 2) || count < 0 || count > 2_000_000) return false
                dbVersion = ver
                gridScale = scale.coerceAtLeast(1)
                val idxBytes = ByteArray(count * 12)
                raf.readFully(idxBytes)
                val ib = ByteBuffer.wrap(idxBytes).order(ByteOrder.LITTLE_ENDIAN)
                val keys = IntArray(count)
                val offs = IntArray(count)
                val lens = IntArray(count)
                for (i in 0 until count) {
                    keys[i] = ib.int
                    offs[i] = ib.int
                    lens[i] = ib.int
                }
                tileKeys = keys
                tileOffsets = offs
                tileCompLens = lens
                true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load offline map index: ${t.message}")
            false
        }
    }

    private fun getTileData(latIdx: Int, lonIdx: Int): TileData? {
        val key = ((latIdx and 0xFFFF) shl 16) or (lonIdx and 0xFFFF)
        synchronized(lock) {
            tileLru[key]?.let { return it }
            val pos = binarySearchUnsigned(tileKeys, key)
            if (pos < 0) return null
            val file = dbFile ?: return null
            val offset = tileOffsets[pos].toLong() and 0xFFFFFFFFL
            val compLen = tileCompLens[pos]
            if (compLen <= 2 || compLen > 8 * 1024 * 1024) return null
            val td = try {
                val comp = ByteArray(compLen)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(offset)
                    raf.readFully(comp)
                }
                val raw = inflateBytes(comp)
                if (dbVersion >= 2) parseTileV2(raw) else parseTileV1(raw)
            } catch (t: Throwable) {
                Log.w(TAG, "Tile decode error ($latIdx,$lonIdx): ${t.message}")
                null
            } ?: return null
            tileLru[key] = td
            return td
        }
    }

    private fun inflateBytes(comp: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(comp)
            val buf = ByteArray(16384)
            val out = java.io.ByteArrayOutputStream(comp.size * 4)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun parseTileV1(raw: ByteArray): TileData {
        if (raw.size < 2) return TileData(emptyList(), emptyList())
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val wayCount = bb.short.toInt() and 0xFFFF
        val out = ArrayList<WayRecord>(wayCount)
        val emptyB = ByteArray(0)
        for (i in 0 until wayCount) {
            if (bb.remaining() < 13) break
            val flags = bb.get().toInt() and 0xFF
            val lanesByte = bb.get().toInt() and 0xFF
            val maxSpeed5 = bb.get().toInt() and 0xFF
            val ptCount = bb.short.toInt() and 0xFFFF
            if (ptCount < 2 || bb.remaining() < 8 + (ptCount - 1) * 4) break
            val lats = IntArray(ptCount)
            val lons = IntArray(ptCount)
            var curLat = bb.int
            var curLon = bb.int
            lats[0] = curLat; lons[0] = curLon
            for (p in 1 until ptCount) {
                curLat += bb.short.toInt()
                curLon += bb.short.toInt()
                lats[p] = curLat; lons[p] = curLon
            }
            out.add(
                WayRecord(
                    flags = flags,
                    fwdLanes = (lanesByte ushr 4) and 0x0F,
                    bwdLanes = lanesByte and 0x0F,
                    maxSpeedKph = maxSpeed5 * 5,
                    name = "",
                    fwdTurns = emptyB,
                    bwdTurns = emptyB,
                    lats1e5 = lats,
                    lons1e5 = lons,
                ),
            )
        }
        return TileData(out, emptyList())
    }

    private fun parseTileV2(raw: ByteArray): TileData {
        if (raw.size < 6) return TileData(emptyList(), emptyList())
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)

        // 1. String Table
        val strCount = bb.short.toInt() and 0xFFFF
        val strings = Array(strCount) { "" }
        for (i in 0 until strCount) {
            if (bb.remaining() < 1) break
            val len = bb.get().toInt() and 0xFF
            if (bb.remaining() < len) break
            val bytes = ByteArray(len)
            bb.get(bytes)
            strings[i] = String(bytes, StandardCharsets.UTF_8)
        }
        fun strAt(idx: Int): String = if (idx in strings.indices) strings[idx] else ""

        // 2. Ways
        if (bb.remaining() < 2) return TileData(emptyList(), emptyList())
        val wayCount = bb.short.toInt() and 0xFFFF
        val ways = ArrayList<WayRecord>(wayCount)
        val emptyB = ByteArray(0)
        for (i in 0 until wayCount) {
            if (bb.remaining() < 7) break
            val flags = bb.get().toInt() and 0xFF
            val lanesByte = bb.get().toInt() and 0xFF
            val maxSpeed5 = bb.get().toInt() and 0xFF
            val nameIdx = bb.short.toInt() and 0xFFFF
            var fwdTurns = emptyB
            var bwdTurns = emptyB
            if ((flags and 0x80) != 0) {
                if (bb.remaining() < 2) break
                val fc = bb.get().toInt() and 0xFF
                if (bb.remaining() < fc + 1) break
                if (fc > 0) {
                    fwdTurns = ByteArray(fc)
                    bb.get(fwdTurns)
                }
                val bc = bb.get().toInt() and 0xFF
                if (bb.remaining() < bc) break
                if (bc > 0) {
                    bwdTurns = ByteArray(bc)
                    bb.get(bwdTurns)
                }
            }
            if (bb.remaining() < 10) break
            val ptCount = bb.short.toInt() and 0xFFFF
            if (ptCount < 2 || bb.remaining() < 8 + (ptCount - 1) * 4) break
            val lats = IntArray(ptCount)
            val lons = IntArray(ptCount)
            var curLat = bb.int
            var curLon = bb.int
            lats[0] = curLat; lons[0] = curLon
            for (p in 1 until ptCount) {
                curLat += bb.short.toInt()
                curLon += bb.short.toInt()
                lats[p] = curLat; lons[p] = curLon
            }
            ways.add(
                WayRecord(
                    flags = flags,
                    fwdLanes = (lanesByte ushr 4) and 0x0F,
                    bwdLanes = lanesByte and 0x0F,
                    maxSpeedKph = maxSpeed5 * 5,
                    name = if (nameIdx == NO_NAME) "" else strAt(nameIdx),
                    fwdTurns = fwdTurns,
                    bwdTurns = bwdTurns,
                    lats1e5 = lats,
                    lons1e5 = lons,
                ),
            )
        }

        // 3. POIs
        val pois = ArrayList<PoiRecord>()
        if (bb.remaining() >= 2) {
            val poiCount = bb.short.toInt() and 0xFFFF
            pois.ensureCapacity(poiCount)
            for (i in 0 until poiCount) {
                if (bb.remaining() < 11) break
                val pType = bb.get().toInt() and 0xFF
                val pLat = bb.int
                val pLon = bb.int
                val nIdx = bb.short.toInt() and 0xFFFF
                pois.add(PoiRecord(pType, pLat, pLon, if (nIdx == NO_NAME) "" else strAt(nIdx)))
            }
        }
        return TileData(ways, pois)
    }

    private fun binarySearchUnsigned(arr: IntArray, target: Int): Int {
        val t = target.toLong() and 0xFFFFFFFFL
        var lo = 0
        var hi = arr.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = arr[mid].toLong() and 0xFFFFFFFFL
            when {
                v < t -> lo = mid + 1
                v > t -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun angleDiffDeg(a: Float, b: Float): Float {
        val diff = ((a - b) % 360f + 540f) % 360f - 180f
        return abs(diff)
    }

    private fun signedAngleDiffDeg(fromDeg: Float, toDeg: Float): Float {
        return ((toDeg - fromDeg) % 360f + 540f) % 360f - 180f
    }

    private fun loadLearnedCache(ctx: Context) {
        val f = File(ctx.filesDir, LEARNED_FILE_NAME)
        if (!f.exists()) return
        try {
            DataInputStream(BufferedInputStream(FileInputStream(f), 8192)).use { dis ->
                val count = dis.readInt()
                if (count !in 0..MAX_LEARNED_ENTRIES) return
                for (i in 0 until count) {
                    val key = dis.readLong()
                    val lanes = dis.readUnsignedByte()
                    val rc = dis.readUnsignedByte()
                    val emg = dis.readBoolean()
                    val ts = dis.readLong()
                    if (lanes in 1..8) {
                        learnedMap[key] = LearnedEntry(lanes, rc, emg, ts)
                    }
                }
            }
        } catch (_: Throwable) {
            // ignore corrupted cache
        }
    }

    private fun saveLearnedCacheLocked() {
        val ctx = appContext ?: return
        learnedDirty = false
        try {
            val f = File(ctx.filesDir, LEARNED_FILE_NAME)
            val tmp = File(ctx.filesDir, "$LEARNED_FILE_NAME.tmp")
            java.io.DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 8192)).use { dos ->
                dos.writeInt(learnedMap.size)
                for ((k, e) in learnedMap) {
                    dos.writeLong(k)
                    dos.writeByte(e.lanes)
                    dos.writeByte(e.roadClass)
                    dos.writeBoolean(e.hasEmergency)
                    dos.writeLong(e.updatedSec)
                }
            }
            if (f.exists()) f.delete()
            tmp.renameTo(f)
        } catch (_: Throwable) {
            // non-fatal
        }
    }
}
