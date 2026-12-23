package com.carrot.amapnavi

import org.junit.Test
import org.junit.Assert.*

class InterruptionGateTest {
    @Test fun rejectNoiseAndRequireSustainedSpeech(){
        for ((media,nav,frames) in listOf(Triple(false,false,2),Triple(true,false,4),Triple(true,true,6))){
            val gate=InterruptionGate()
            repeat(60){assertFalse(gate.accept(FloatArray(960){.004f},media,nav){false})}
            if(media)repeat(10){assertFalse(gate.accept(FloatArray(960){.007f},media,nav){true})}
            val voice=FloatArray(960){.04f}
            repeat(frames-1){assertFalse(gate.accept(voice,media,nav){true})}
            repeat(2){assertFalse(gate.accept(FloatArray(960),media,nav){false})}
            repeat(frames-1){assertFalse(gate.accept(voice,media,nav){true})}
            assertTrue(gate.accept(voice,media,nav){true})
            gate.reset()
            assertFalse(gate.accept(voice,media,nav){true})
        }
    }
}
