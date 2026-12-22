package com.carrot.amapnavi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater

class OfflineLaneDbTest {

    private data class TestWay(
        val roadClass: Int,
        val oneway: Boolean,
        val hasEmergency: Boolean,
        val fwdLanes: Int,
        val bwdLanes: Int,
        val maxSpeedKph: Int,
        val pts: List<Pair<Double, Double>>,
    )

    private fun buildSyntheticDb(waysByTile: Map<Pair<Int, Int>, List<TestWay>>): File {
        val gridScale = 4
        val sortedTiles = waysByTile.entries.sortedBy { (k, _) ->
            ((k.first and 0xFFFF) shl 16) or (k.second and 0xFFFF)
        }
        val tileBlobs = sortedTiles.map { (tile, ways) ->
            val key = ((tile.first and 0xFFFF) shl 16) or (tile.second and 0xFFFF)
            val raw = ByteArrayOutputStream()
            fun putU16(v: Int) {
                raw.write(v and 0xFF)
                raw.write((v shr 8) and 0xFF)
            }
            fun putI32(v: Int) {
                raw.write(v and 0xFF)
                raw.write((v shr 8) and 0xFF)
                raw.write((v shr 16) and 0xFF)
                raw.write((v shr 24) and 0xFF)
            }
            putU16(ways.size)
            for (w in ways) {
                val flags = (w.roadClass and 0x07) or
                    (if (w.oneway) 0x08 else 0) or
                    (if (w.hasEmergency) 0x10 else 0)
                val lanesByte = ((w.fwdLanes and 0x0F) shl 4) or (w.bwdLanes and 0x0F)
                raw.write(flags)
                raw.write(lanesByte)
                raw.write((w.maxSpeedKph / 5).coerceIn(0, 255))
                putU16(w.pts.size)
                var prevLat = kotlin.math.round(w.pts[0].first * 1e5).toInt()
                var prevLon = kotlin.math.round(w.pts[0].second * 1e5).toInt()
                putI32(prevLat)
                putI32(prevLon)
                for (i in 1 until w.pts.size) {
                    val lat = kotlin.math.round(w.pts[i].first * 1e5).toInt()
                    val lon = kotlin.math.round(w.pts[i].second * 1e5).toInt()
                    putU16((lat - prevLat) and 0xFFFF)
                    putU16((lon - prevLon) and 0xFFFF)
                    prevLat = lat
                    prevLon = lon
                }
            }
            val rawBytes = raw.toByteArray()
            val def = Deflater(9)
            def.setInput(rawBytes)
            def.finish()
            val compOut = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n > 0) compOut.write(buf, 0, n)
            }
            def.end()
            key to compOut.toByteArray()
        }

        val headerSize = 12 + tileBlobs.size * 12
        val totalSize = headerSize + tileBlobs.sumOf { it.second.size }
        val bb = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0x4E4C4E43) // "CNLN"
        bb.putShort(1)
        bb.putShort(gridScale.toShort())
        bb.putInt(tileBlobs.size)
        var offset = headerSize
        for ((key, comp) in tileBlobs) {
            bb.putInt(key)
            bb.putInt(offset)
            bb.putInt(comp.size)
            offset += comp.size
        }
        for ((_, comp) in tileBlobs) {
            bb.put(comp)
        }
        val tmp = File.createTempFile("offline_lane_test_", ".bin")
        tmp.deleteOnExit()
        tmp.writeBytes(bb.array())
        return tmp
    }

    @Test fun parallelRoadContinuityExpiresWhenVehicleMovesAway() {
        val x = kotlin.math.floor((27.03 + 90.0) * 4.0).toInt()
        val y = kotlin.math.floor((112.31 + 180.0) * 4.0).toInt()
        fun road(lon: Double, n: Int) = TestWay(5,true,false,n,0,50,
            listOf(27.025 to lon, 27.035 to lon))
        val db = buildSyntheticDb(mapOf((x to y) to listOf(road(112.310,3),road(112.3101,2))))
        assertTrue(OfflineLaneDb.initFromFileForTest(db))
        fun at(lon: Double, prev: Int = 0) =
            OfflineLaneDb.query(27.030,lon,0f,40f,previousWay=prev)!!
        val first = at(112.310)
        assertEquals(3, first.laneCount)
        assertTrue(at(112.31006).uncertainLanes)
        assertEquals(3, at(112.31006,first.wayKey).laneCount)
        assertEquals(2, at(112.3101,first.wayKey).laneCount)
    }

    @Test
    fun directionalHeadingMatchAndLearnedOverride() {
        // Two-way road running due North at (27.03, 112.31): 3 lanes northbound, 2 lanes southbound
        val latIdx = kotlin.math.floor((27.03 + 90.0) * 4.0).toInt()
        val lonIdx = kotlin.math.floor((112.31 + 180.0) * 4.0).toInt()
        val db = buildSyntheticDb(
            mapOf(
                (latIdx to lonIdx) to listOf(
                    TestWay(
                        roadClass = 1,
                        oneway = false,
                        hasEmergency = true,
                        fwdLanes = 3,
                        bwdLanes = 2,
                        maxSpeedKph = 120,
                        pts = listOf(27.025 to 112.310, 27.035 to 112.310),
                    ),
                ),
            ),
        )
        assertTrue(OfflineLaneDb.initFromFileForTest(db))

        // Northbound -> 3 lanes, highway, emergency lane, 120 kph
        val north = OfflineLaneDb.query(27.030, 112.31005, bearingDeg = 5f, speedKph = 100f, preferHighway = true)
        assertNotNull(north)
        assertEquals(3, north!!.laneCount)
        assertEquals(1, north.roadClass)
        assertTrue(north.hasEmergencyLane)
        assertEquals(120, north.maxSpeedKph)
        assertFalse(north.fromLearned)

        // Southbound -> 2 lanes
        val south = OfflineLaneDb.query(27.030, 112.31005, bearingDeg = 178f, speedKph = 100f, preferHighway = true)
        assertNotNull(south)
        assertEquals(2, south!!.laneCount)

        // Perpendicular heading (East) -> rejected (> 45 deg diff)
        val east = OfflineLaneDb.query(27.030, 112.31005, bearingDeg = 90f, speedKph = 80f, preferHighway = true)
        assertNull(east)

        // Self-learning cache overrides static DB for northbound only, without leaking to southbound
        OfflineLaneDb.recordLearned(27.030, 112.31005, bearingDeg = 5f, lanes = 4, roadClass = 1, hasEmergency = true)
        val northLearned = OfflineLaneDb.query(27.030, 112.31005, bearingDeg = 8f, speedKph = 100f, preferHighway = true)
        assertNotNull(northLearned)
        assertEquals(4, northLearned!!.laneCount)
        assertTrue(northLearned.fromLearned)

        val southStillStatic = OfflineLaneDb.query(27.030, 112.31005, bearingDeg = 178f, speedKph = 100f, preferHighway = true)
        assertNotNull(southStillStatic)
        assertEquals(2, southStillStatic!!.laneCount)
        assertFalse(southStillStatic.fromLearned)
    }

    @Test
    fun stabilizerOfflineCountPriorityAndDebounce() {
        SrLaneStabilizer.reset()
        fun feed(tMs: Long, navCnt: Int = 0, offlineCnt: Int = 0): SrLaneStabilizer.Output {
            return SrLaneStabilizer.update(
                SrLaneStabilizer.Input(
                    nowMs = tMs,
                    navCnt = navCnt,
                    navEgoIdxHint = null,
                    isHighway = true,
                    vEgoKph = 105f,
                    yL1 = -1.8f,
                    yR1 = 1.8f,
                    p0 = 0.05f,
                    p3 = 0.7f,
                    yEdgeL = -2.4f,
                    yEdgeR = 8.4f,
                    edgeStdL = 0.6f,
                    edgeStdR = 0.8f,
                    laneChangeState = "off",
                    laneChangeDir = "none",
                    neighbors = emptyList(),
                    hasEmergencyLane = true,
                    offlineCnt = offlineCnt,
                ),
            )
        }

        // Offline DB reports 4 lanes -> locks after 450ms debounce
        var t = 1000L
        var out = feed(t, offlineCnt = 4)
        for (i in 1..6) {
            t += 100L
            out = feed(t, offlineCnt = 4)
        }
        assertEquals("offlineCnt=4 should lock when navCnt==0", 4, out.laneCount)

        // Single-frame glitch to 2 lanes must NOT drop locked offline count
        t += 100L
        out = feed(t, offlineCnt = 2)
        assertEquals(4, out.laneCount)

        // Authoritative Amap navCnt=3 overrides offlineCnt=4 after nav debounce
        for (i in 1..7) {
            t += 100L
            out = feed(t, navCnt = 3, offlineCnt = 4)
        }
        assertEquals("Amap navCnt should outrank offlineCnt", 3, out.laneCount)
    }

    @Test
    fun realChinaLanesAssetLoadsAndQueriesFastWhenPresent() {
        val asset = File("src/main/assets/china_lanes.bin")
        if (!asset.exists()) return
        assertTrue("china_lanes.bin should load cleanly", OfflineLaneDb.initFromFileForTest(asset))
        val t0 = System.nanoTime()
        // Query near G0421 Xuguang Expressway (Hengyang, Hunan) & Beijing Jinggangao G4
        val hitBeijing = OfflineLaneDb.query(39.7980, 116.1780, bearingDeg = 225f, speedKph = 100f, preferHighway = true)
        val elapsedMs = (System.nanoTime() - t0) / 1e6
        assertTrue("Offline lookup should be fast (<50ms cold tile load), was ${elapsedMs}ms", elapsedMs < 50.0)
        // Warm query should be < 2ms
        val t1 = System.nanoTime()
        OfflineLaneDb.query(39.7980, 116.1780, bearingDeg = 225f, speedKph = 100f, preferHighway = true)
        val warmMs = (System.nanoTime() - t1) / 1e6
        assertTrue("Warm offline lookup should be < 5ms, was ${warmMs}ms", warmMs < 5.0)
        if (hitBeijing != null) {
            assertTrue(hitBeijing.laneCount in 0..8)
        }
    }

    @Test
    fun v2BinaryParsesRoadNameOppLanesTunnelTurnLanesAndPois() {
        val gridScale = 4
        val latIdx = kotlin.math.floor((27.03 + 90.0) * gridScale).toInt()
        val lonIdx = kotlin.math.floor((112.31 + 180.0) * gridScale).toInt()
        val key = ((latIdx and 0xFFFF) shl 16) or (lonIdx and 0xFFFF)

        val raw = ByteArrayOutputStream()
        fun putU16(v: Int) { raw.write(v and 0xFF); raw.write((v shr 8) and 0xFF) }
        fun putI32(v: Int) {
            raw.write(v and 0xFF); raw.write((v shr 8) and 0xFF)
            raw.write((v shr 16) and 0xFF); raw.write((v shr 24) and 0xFF)
        }
        // String table: [0]="G0421 许广高速", [1]="西渡服务区"
        val s0 = "G0421 许广高速".toByteArray(Charsets.UTF_8)
        val s1 = "西渡服务区".toByteArray(Charsets.UTF_8)
        putU16(2)
        raw.write(s0.size); raw.write(s0)
        raw.write(s1.size); raw.write(s1)

        // Ways: 1 two-way arterial with 3 fwd + 2 bwd lanes, tunnel=yes, turn:lanes=[L, S, R], nameIdx=0
        putU16(1)
        val flags = 1 or 0x20 or 0x80 // motorway + isTunnel + hasTurnLanes
        raw.write(flags)
        raw.write((3 shl 4) or 2) // 3 fwd, 2 bwd
        raw.write(20) // 100 kph
        putU16(0) // nameIdx=0
        raw.write(3); raw.write(OfflineLaneDb.TM_LEFT); raw.write(OfflineLaneDb.TM_STRAIGHT); raw.write(OfflineLaneDb.TM_RIGHT)
        raw.write(0) // bwdTurnCnt=0
        // 3 points heading North: (27.028, 112.310) -> (27.031, 112.310) -> (27.034, 112.310)
        putU16(3)
        putI32(2702800); putI32(11231000)
        putU16(300 and 0xFFFF); putU16(0)
        putU16(300 and 0xFFFF); putU16(0)

        // POIs: 1 service area 2km north at (27.048, 112.310)
        putU16(1)
        raw.write(OfflineLaneDb.POI_SERVICE_AREA)
        putI32(2704800); putI32(11231000)
        putU16(1) // nameIdx=1

        val def = Deflater(9)
        def.setInput(raw.toByteArray()); def.finish()
        val compOut = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!def.finished()) {
            val n = def.deflate(buf)
            if (n > 0) compOut.write(buf, 0, n)
        }
        def.end()
        val comp = compOut.toByteArray()

        val bb = ByteBuffer.allocate(24 + comp.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0x4E4C4E43); bb.putShort(2); bb.putShort(gridScale.toShort()); bb.putInt(1)
        bb.putInt(key); bb.putInt(24); bb.putInt(comp.size)
        bb.put(comp)
        val tmp = File.createTempFile("offline_v2_test_", ".bin")
        tmp.deleteOnExit()
        tmp.writeBytes(bb.array())

        assertTrue(OfflineLaneDb.initFromFileForTest(tmp))
        val hit = OfflineLaneDb.query(27.030, 112.310, bearingDeg = 0f, speedKph = 90f, preferHighway = true)
        assertNotNull(hit)
        assertEquals(3, hit!!.laneCount)
        assertEquals(2, hit.oppLaneCount)
        assertEquals("G0421 许广高速", hit.roadName)
        assertEquals(100, hit.maxSpeedKph)
        assertTrue(hit.isTunnel)
        assertEquals(0, hit.tunnelDistM)
        assertEquals(3, hit.turnLanes.size)
        assertEquals(OfflineLaneDb.TM_LEFT, hit.turnLanes[0])
        assertEquals("西渡服务区", hit.nextSapaName)
        assertTrue("Service area ~2km ahead, was ${hit.nextSapaDistM}", hit.nextSapaDistM in 1700..2300)
    }

    @Test
    fun v2DetectsSeparatedOppositeCarriagewayCurveAndRightFork() {
        val gridScale = 4
        val latIdx = kotlin.math.floor((27.03 + 90.0) * gridScale).toInt()
        val lonIdx = kotlin.math.floor((112.31 + 180.0) * gridScale).toInt()
        val key = ((latIdx and 0xFFFF) shl 16) or (lonIdx and 0xFFFF)

        val raw = ByteArrayOutputStream()
        fun putU16(v: Int) { raw.write(v and 0xFF); raw.write((v shr 8) and 0xFF) }
        fun putI32(v: Int) {
            raw.write(v and 0xFF); raw.write((v shr 8) and 0xFF)
            raw.write((v shr 16) and 0xFF); raw.write((v shr 24) and 0xFF)
        }
        fun writeWay(flags: Int, fwd: Int, bwd: Int, pts: List<Pair<Int, Int>>) {
            raw.write(flags); raw.write((fwd shl 4) or bwd); raw.write(24); putU16(0xFFFF)
            putU16(pts.size)
            var cl = pts[0].first; var clo = pts[0].second
            putI32(cl); putI32(clo)
            for (i in 1 until pts.size) {
                putU16((pts[i].first - cl) and 0xFFFF); putU16((pts[i].second - clo) and 0xFFFF)
                cl = pts[i].first; clo = pts[i].second
            }
        }
        putU16(0) // 0 strings
        putU16(4) // 4 ways:
        // Way 1: Northbound 3-lane oneway motorway (27.0295 -> 27.0310, lon 112.3100)
        writeWay(1 or 0x08 or 0x10, 3, 0, listOf(2702950 to 11231000, 2703100 to 11231000))
        // Way 2: Continuation curving sharply right (R ~ 120m) from (27.0310, 112.3100)
        writeWay(
            1 or 0x08 or 0x10, 3, 0,
            listOf(
                2703100 to 11231000,
                2703150 to 11231015,
                2703190 to 11231055,
                2703215 to 11231115,
                2703220 to 11231180,
            ),
        )
        // Way 3: Right exit ramp (motorway_link rc=2) diverging +28 deg right at (27.0310, 112.3100)
        writeWay(2 or 0x08, 1, 0, listOf(2703100 to 11231000, 2703160 to 11231040))
        // Way 4: Southbound separated opposite motorway (2 lanes) 16m to the LEFT (west, lon 112.30984)
        writeWay(1 or 0x08, 2, 0, listOf(2703150 to 11230984, 2702950 to 11230984))
        putU16(0) // 0 POIs

        val def = Deflater(9); def.setInput(raw.toByteArray()); def.finish()
        val compOut = ByteArrayOutputStream(); val buf = ByteArray(1024)
        while (!def.finished()) { val n = def.deflate(buf); if (n > 0) compOut.write(buf, 0, n) }
        def.end()
        val comp = compOut.toByteArray()
        val bb = ByteBuffer.allocate(24 + comp.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0x4E4C4E43); bb.putShort(2); bb.putShort(gridScale.toShort()); bb.putInt(1)
        bb.putInt(key); bb.putInt(24); bb.putInt(comp.size); bb.put(comp)
        val tmp = File.createTempFile("offline_v2_curve_test_", ".bin"); tmp.deleteOnExit(); tmp.writeBytes(bb.array())

        assertTrue(OfflineLaneDb.initFromFileForTest(tmp))
        val hit = OfflineLaneDb.query(27.0300, 112.3100, bearingDeg = 0f, speedKph = 100f, preferHighway = true)
        assertNotNull(hit)
        assertEquals(3, hit!!.laneCount)
        assertEquals("Separated left carriageway should report 2 opposite lanes", 2, hit.oppLaneCount)
        assertEquals("Right motorway_link should trigger forkSide=+1", 1, hit.forkSide)
        assertTrue("Fork ~111m ahead, was ${hit.forkDistM}", hit.forkDistM in 85..140)
        assertTrue("Sharp right curve should produce positive curvature & speed advisory", hit.curveSpeedKph in 30..95)
        assertTrue("Curve profile should be valid >= 150m", hit.aheadCurveValidM >= 150f)
    }
}
