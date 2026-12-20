package com.carrot.amapnavi.sdk

import com.carrot.amapnavi.cpv2.*
import org.junit.Assert.*
import org.junit.Test

class SectionLimitTest {
    @Test fun eventPersistsOnlyInCurrentRoute(){
        val section=SectionLimit()
        assertNull(section.get(1))
        section.set(1,55)
        repeat(80){assertEquals(55,section.get(1))}
        assertNull(section.get(2))
        section.clear()
        assertNull(section.get(1))
    }
    @Test fun invalidAndZeroWithdraw(){
        val section=SectionLimit()
        for(k in listOf(0,-1,9,201,820)){
            section.set(1,80)
            section.set(1,k)
            assertNull(section.get(1))
            assertNull(wireRoadLimit(k))
        }
    }
    @Test fun separatePolicyAndWithdraw(){
        val tracker=NaviSourceTracker()
        for(k in listOf(10,45,55,65,94,120,200)){
            tracker.updateRoadSpeedLimit(80,2,300,k,300)
            val raw=tracker.snapshot().roadSpeedLimit!!
            assertEquals(80,raw.limitKph)
            assertEquals(k,wireRoadLimit(raw.policyLimitKph))
        }
        tracker.updateRoadSpeedLimit(null,2,301,60,301)
        assertNull(tracker.snapshot().roadSpeedLimit)
        assertNull(wireRoadLimit(null))
    }
}
