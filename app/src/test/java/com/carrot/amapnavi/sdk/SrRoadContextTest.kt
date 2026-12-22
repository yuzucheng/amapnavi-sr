package com.carrot.amapnavi.sdk
import com.carrot.amapnavi.SrLaneStabilizer
import org.junit.Assert.*
import org.junit.Test

class SrRoadContextTest {
    @Test fun classesAndLanes(){
        for(code in -1..12)assertEquals(when(code){0->"highway";6->"expressway";else->"urban"},SrRoadContext.category(code))
        assertEquals("urban",SrRoadContext.category(null))
        assertEquals(4,SrRoadContext.lanes(4,intArrayOf(1,1,1,1,255,255)))
        assertEquals(3,SrRoadContext.lanes(null,intArrayOf(1,0,2,255,-1)))
        assertEquals(0,SrRoadContext.lanes(null,intArrayOf(255,-1)))
    }
    @Test fun duplicateLegacySlotsCannotReplaceExplicitDiagram(){
        assertFalse(SrRoadContext.acceptDiagram(true,false))
        assertTrue(SrRoadContext.acceptDiagram(false,true))
        assertTrue(SrRoadContext.acceptDiagram(true,true))
    }
    @Test fun onlyConsiderAheadAndFallbackPerLink(){
        val road=listOf(23.0 to 113.0,23.001 to 113.0,23.002 to 113.0)
        assertEquals(220,SrRoadContext.lightOffset(road,road.drop(1),220,140))
        assertNull(SrRoadContext.lightOffset(road,listOf(road[1]),220,140))
        assertEquals(80,SrRoadContext.nextOnLink(-140,220,null,true))
        assertEquals(15,SrRoadContext.nextOnLink(-140,220,155,true))
        assertNull(SrRoadContext.nextOnLink(0,260,null,true))
        assertNull(SrRoadContext.nextOnLink(0,120,null,false))
    }
    @Test fun lightsFollowRoad(){
        val road=listOf(23.0 to 113.0,23.001 to 113.0,23.001 to 113.001)
        assertEquals(214,SrRoadContext.lightOffset(road,listOf(road.last()),214))
        assertEquals(111,SrRoadContext.lightOffset(road,listOf(road[1]),214))
        assertNull(SrRoadContext.lightOffset(road,listOf(23.0005 to 113.0003),214))
    }
    @Test fun stableLaneCountAndZeroBasedHint(){
        SrLaneStabilizer.reset()
        fun sample(t:Long,n:Int,idx:Int?)=SrLaneStabilizer.update(SrLaneStabilizer.Input(
            10000L+t,n,idx,false,30f,null,null,0f,0f,null,null,10f,10f,"off","none",emptyList()))
        assertEquals(3,sample(0,5,0).laneCount)
        sample(500,5,0)
        val first=sample(1400,5,0)
        assertEquals(0,first.egoLaneIdx)
        assertEquals(5,sample(1800,0,null).laneCount)
        assertEquals(5,sample(2000,2,1).laneCount)
        assertEquals(5,sample(2200,5,1).laneCount)
        assertEquals(1,sample(3200,5,1).egoLaneIdx)
        assertEquals(3,sample(7200,0,null).laneCount)
        SrLaneStabilizer.reset()
    }
}
