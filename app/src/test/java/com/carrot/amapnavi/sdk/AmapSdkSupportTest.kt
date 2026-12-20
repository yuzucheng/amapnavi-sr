package com.carrot.amapnavi.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AmapSdkSupportTest {

    @Test
    fun sdkIconMapsToBroadcastIconAccurately() {
        // SDK STRAIGHT = 9 -> broadcast 1 (NOT broadcast 9 which is right_uturn!)
        assertEquals(1, AmapSdkMapper.mapSdkIconToBroadcastIcon(9))
        assertEquals(1, AmapSdkMapper.mapSdkIconToBroadcastIcon(1))
        assertEquals(2, AmapSdkMapper.mapSdkIconToBroadcastIcon(2))
        assertEquals(3, AmapSdkMapper.mapSdkIconToBroadcastIcon(3))
        assertEquals(8, AmapSdkMapper.mapSdkIconToBroadcastIcon(8))
        assertEquals(9, AmapSdkMapper.mapSdkIconToBroadcastIcon(19))
        assertEquals(12, AmapSdkMapper.mapSdkIconToBroadcastIcon(11))
        assertEquals(13, AmapSdkMapper.mapSdkIconToBroadcastIcon(12))
        assertEquals(14, AmapSdkMapper.mapSdkIconToBroadcastIcon(14))
        assertEquals(15, AmapSdkMapper.mapSdkIconToBroadcastIcon(15))
        assertEquals(16, AmapSdkMapper.mapSdkIconToBroadcastIcon(16))
        assertEquals(65, AmapSdkMapper.mapSdkIconToBroadcastIcon(65))
        assertEquals(66, AmapSdkMapper.mapSdkIconToBroadcastIcon(66))
    }

    @Test
    fun sdkCameraMapsToBroadcastCameraTypes() {
        assertEquals(0, AmapSdkMapper.mapSdkCameraType(0))
        assertEquals(1, AmapSdkMapper.mapSdkCameraType(1))
        assertEquals(2, AmapSdkMapper.mapSdkCameraType(2))
        assertEquals(5, AmapSdkMapper.mapSdkCameraType(8))
        assertEquals(6, AmapSdkMapper.mapSdkCameraType(9))
        assertEquals(4, AmapSdkMapper.mapSdkCameraType(10))
    }

    @Test
    fun convertSdkLanesProducesRecommendedAndPassableFlags() {
        // 4 lanes: [Left(1), Straight+Left(2, recommended), Straight(0, recommended), Bus/Blocked(21)]
        val bg = intArrayOf(1, 2, 0, 21)
        val fg = intArrayOf(255, 0, 0, 255)
        val res = AmapSdkMapper.convertSdkLanes(bg, fg)
        assertEquals(4, res.laneStrings.size)
        assertEquals("L", res.laneStrings[0])
        assertTrue(res.laneStrings[1].endsWith("*"))
        assertTrue(res.laneStrings[1].contains("S") && res.laneStrings[1].contains("L"))
        assertEquals("S*", res.laneStrings[2])
        assertEquals("X", res.laneStrings[3])

        assertFalse(res.laneInfos[0].isRecommended)
        assertTrue(res.laneInfos[0].isAvailable)
        assertTrue(res.laneInfos[1].isRecommended)
        assertTrue(res.laneInfos[2].isRecommended)
        assertFalse(res.laneInfos[3].isAvailable)
        assertTrue(res.displayIconBar.contains("↑*"))
    }

    @Test
    fun sliceAndResampleAheadRespectsMaxPointsAndStartIndex() {
        val pts = (0 until 600).map { i -> 34.7466 + i * 0.0001 to 113.6253 }
        val res = AmapSdkMapper.sliceAndResampleAhead(pts, startIndex = 10, aheadMeters = 3200.0, maxPoints = 120)
        assertTrue(res.size in 2..120)
        assertEquals(pts[10].first, res.first().first, 1e-6)
        assertTrue(res.last().first > res.first().first)
    }

    @Test
    fun distanceAndRoadClassMappingWork() {
        assertEquals(0, AmapSdkMapper.mapSdkRoadClassToRoadType(0))
        assertEquals(6, AmapSdkMapper.mapSdkRoadClassToRoadType(6))
        assertEquals(8, AmapSdkMapper.mapSdkRoadClassToRoadType(99))
        val d = AmapSdkMapper.distanceM(34.7466, 113.6253, 34.7566, 113.6253)
        assertTrue(d in 1050.0..1180.0)
    }

    @Test
    fun paddedSdkLanesTrimToDeclaredLaneCount() {
        val rawBg = intArrayOf(1, 0, 3, 255, 255, 255, 255, 255)
        val rawFg = intArrayOf(255, 0, 255, 255, 255, 255, 255, 255)
        val n = SrRoadContext.lanes(3, rawBg)
        assertEquals(3, n)
        val conv = AmapSdkMapper.convertSdkLanes(rawBg.copyOf(n), rawFg.copyOf(n))
        assertEquals(3, conv.laneStrings.size)
        assertEquals(3, conv.laneInfos.size)
        assertEquals("L", conv.laneStrings[0])
        assertEquals("S*", conv.laneStrings[1])
        assertEquals("R", conv.laneStrings[2])
    }
}
