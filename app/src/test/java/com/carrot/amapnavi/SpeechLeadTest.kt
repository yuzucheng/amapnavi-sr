package com.carrot.amapnavi
import org.junit.Assert.*
import org.junit.Test

class SpeechLeadTest {
    @Test fun noAudioSentOnOrdinaryTurn(){
        val lead=SpeechLead<Int>()
        repeat(99){assertFalse(lead.observe(it){false})}
        lead.resume { fail("Leaked playback audio") }
    }
    @Test fun onlyOneInterruptionWithOrderedPrefix(){
        val lead=SpeechLead<Int>()
        val hits=(0..29).filter{i->lead.observe(i){i>=25}}
        assertEquals(listOf(25),hits)
        val sent=mutableListOf<Int>()
        lead.resume{sent.add(it)}
        assertEquals((18..29).toList(),sent)
        lead.resume{fail("Duplicated audio")}
    }
}
