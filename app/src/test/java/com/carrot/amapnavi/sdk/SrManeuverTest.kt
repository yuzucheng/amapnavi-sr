package com.carrot.amapnavi.sdk
import org.junit.Assert.*
import org.junit.Test
class SrManeuverTest {
    private val north=listOf(23.0 to 113.0,23.001 to 113.0)
    @Test fun dedicatedSlipOnly(){
        fun length(marked:Int=37,lights:Int=0,via:Boolean=false,bend:Double=1.54)=
            SrManeuver.slipLength(5,3,42,marked,lights,via,bend)
        assertEquals(42,length())
        assertEquals(0,length(0))
        assertEquals(0,length(lights=1))
        assertEquals(0,length(via=true))
        assertEquals(0,length(bend=3.1))
    }
    @Test fun bearings() {
        for(side in listOf(-1,1)) {
            val exit=listOf(north.last(),north.last(),23.001 to 113.0+side*.002)
            assertEquals(side*Math.PI/2,SrManeuver.angle(north,exit)!!,1e-6)
        }
        assertEquals(0.0,SrManeuver.angle(north,listOf(north.last(),23.002 to 113.0))!!,1e-6)
        assertNull(SrManeuver.angle(north,north))
        assertNull(SrManeuver.angle(north,listOf(north.last(),north.last())))
    }
}
