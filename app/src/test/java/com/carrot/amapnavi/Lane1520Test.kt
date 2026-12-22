package com.carrot.amapnavi

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import com.google.gson.Gson
import java.io.File

class Lane1520Test {
    private val engine = SrLaneStabilizer
    @Before fun reset() = engine.reset()
    private fun frame(t: Long, center: Float = 0f, state: String = "off") =
        SrLaneStabilizer.Input(t, 0, isHighway = false, vEgoKph = 55f,
            yL1 = center - 1.75f, yR1 = center + 1.75f, p0 = .8f, p3 = .8f,
            yEdgeL = null, yEdgeR = null, edgeStdL = 9f, edgeStdR = 9f,
            laneChangeState = state, laneChangeDir = if (state == "off") "none" else "right",
            neighbors = emptyList(), modelSeq = t.toInt())
    @Test fun cancelledAndCompletedWithoutCrossingAreNotMoves() {
        engine.update(frame(1000))
        engine.update(frame(2000, -.7f, "laneChangeStarting"))
        assertEquals(1, engine.update(frame(3200)).egoLaneIdx)
        engine.update(frame(4000, -.6f, "laneChangeStarting"))
        assertEquals(1, engine.update(frame(6000, 0f, "laneChangeFinishing")).egoLaneIdx)
    }
    @Test fun crossingOnceThenLateFinishAndManualReturn() {
        engine.update(frame(1000))
        engine.update(frame(2000, -1.4f, "laneChangeStarting"))
        val crossed = engine.update(frame(2200, 1.4f, "laneChangeStarting"))
        assertEquals("cross", crossed.event)
        assertEquals(2, crossed.egoLaneIdx)
        engine.update(frame(4000, 0f, "laneChangeFinishing"))
        engine.update(frame(4300, 1.4f))
        assertEquals(1, engine.update(frame(4500, -1.4f)).egoLaneIdx)
    }
    @Test fun staleOrParkedFramesCannotCross() {
        engine.update(frame(1000))
        engine.update(frame(2000, -1.4f))
        assertEquals(1, engine.update(frame(3010, 1.4f)).egoLaneIdx)
        assertEquals(1, engine.update(frame(3160, -1.4f).copy(vEgoKph=0f)).egoLaneIdx)
    }
    @Test fun lateFinishDoesNotMoveTwoLanesOnFourLaneRoad() {
        fun feed(t: Long, dc: Float, s: String) =
            engine.update(frame(t, dc, s).copy(manual=true, navCnt=4))
        feed(1000, 0f, "off")
        feed(2000, -1.4f, "laneChangeStarting")
        assertEquals(2, feed(2200, 1.4f, "laneChangeStarting").egoLaneIdx)
        assertEquals(2, feed(4200, 0f, "laneChangeFinishing").egoLaneIdx)
        feed(4500, 0f, "off")
        feed(4900, -1.4f, "laneChangeStarting")
        assertEquals(3, feed(5100, 1.4f, "laneChangeStarting").egoLaneIdx)
    }
    @Test fun transientNeighborCannotDisplaceEgo() {
        engine.update(frame(1000))
        val car = SrLaneStabilizer.NeighborCar(-7f, 15f, 52f)
        val result = engine.update(frame(3000).copy(neighbors = listOf(car)))
        assertEquals(1, result.egoLaneIdx)
        assertEquals(3, result.laneCount)
    }
    @Test fun countCorrectionRequiresIndependentFramesAndRespectsManual() {
        fun sample(t: Long) = frame(t).copy(offlineCnt = 4, profileCount = 3)
        for (t in 2000L..7200L step 100) engine.update(sample(t).copy(modelSeq=2))
        assertEquals(4, engine.update(sample(7300)).laneCount)
        for (t in 7400L..12000L step 100) engine.update(sample(t))
        assertEquals(3, engine.update(sample(12100)).laneCount)
        assertEquals(5, engine.update(sample(12200).copy(manual=true,navCnt=5)).laneCount)
        assertEquals(4, engine.update(sample(12300)).laneCount)
    }
    @Test fun junctionDistanceUsesActualWidth() {
        assertEquals(85, LaneEvidence.junctionGate(false, 5, 0))
        assertEquals(32, LaneEvidence.junctionGate(false, 5, 3))
        assertEquals(145, LaneEvidence.junctionGate(false, 5, 5))
        assertEquals(150, LaneEvidence.junctionGate(true, 4, 0))
        assertEquals(65, LaneEvidence.junctionGate(true, 4, 2))
        assertEquals(240, LaneEvidence.junctionGate(true, 4, 4))
    }
    @Test fun shoulderAndCurveOffsets() {
        for (offset in listOf(0f, 1.5f, -4f)) {
            assertEquals(3, LaneEvidence.section(offset-1.75f, offset+1.75f,
                offset-5.25f, offset+8.2f,true,true,true))
        }
        assertEquals(0, LaneEvidence.section(-1.75f,1.75f,-5.25f,7f,false,true,true))
    }
    @Test fun repeatedSamplesDoNotCountAsRepeatedTrips() {
        val t = 1800000000000L
        val once = LaneHistory.Entry(3,1,t)
        assertEquals(once, once.vote(3,t+4000))
        val final = once.vote(3,t+2000000).vote(3,t+4000000)
        assertEquals(3, final.result(t+4000100))
        assertEquals(0, final.vote(2,t+5000000).result(t+5000000))
        assertEquals(0, final.result(t+40L*86400000))
    }
    @Test fun traceRoundTrip() {
        val dir = java.nio.file.Files.createTempDirectory("laneReplay").toFile()
        try {
            val i = frame(1234).copy(roadName="PRIVATE_NAME",mapKey=123456)
            LaneTrace.capture(i, engine.update(i))
            val json = LaneTrace.save(dir).readLines().last()
            assertFalse(json.contains("PRIVATE_NAME"))
            assertFalse(json.contains("123456"))
            val frame = Gson().fromJson(json, LaneTrace.Frame::class.java)
            engine.reset()
            assertEquals(frame.output,engine.update(frame.input))
        } finally { dir.deleteRecursively() }
    }
    @Test fun replaySavedDrive() {
        val path = System.getenv("SR_LANE_REPLAY")
        if (path == null) {
            val frames = listOf(frame(1800), frame(2000, -1.4f), frame(2200, 1.4f), frame(2500))
            val gson = Gson()
            val saved = frames.map { gson.toJson(LaneTrace.Frame(it, engine.update(it))) }
            engine.reset()
            for (line in saved) {
                val f = gson.fromJson(line, LaneTrace.Frame::class.java)
                assertEquals(f.output, engine.update(f.input))
            }
            return
        }
        val gson = Gson()
        var count = 0
        var changed = 0
        File(path).forEachLine { line ->
            val f = gson.fromJson(line, LaneTrace.Frame::class.java)
            val result = engine.update(f.input)
            assertTrue(result.egoLaneIdx in 0 until result.laneCount)
            if (result.egoLaneIdx != f.output.egoLaneIdx || result.laneCount != f.output.laneCount) {
                if (changed++ < 30) println("t=${f.input.nowMs} ${f.output} -> $result")
            }
            count++
        }
        assertTrue(count > 0)
        println("frames=$count changed=$changed")
    }
}
