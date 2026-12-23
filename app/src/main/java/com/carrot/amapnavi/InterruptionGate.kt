package com.carrot.amapnavi

import kotlin.math.sqrt

/** PCM frames are 16 kHz. Only the detector sees the normalized copy. */
internal class InterruptionGate {
    private var floor=0.002f
    private var voiced=0
    private var quiet=0
    fun reset(){voiced=0;quiet=0;floor=.002f}
    fun accept(frame:FloatArray,media:Boolean,navigation:Boolean,vad:(FloatArray)->Boolean):Boolean{
        if(frame.isEmpty())return false
        var energy=0.0
        for(x in frame)energy+=x*x
        val rms=sqrt(energy/frame.size).toFloat()
        val gain=(.024f/rms.coerceAtLeast(.001f)).coerceIn(1f,2f)
        val speech=vad(FloatArray(frame.size){(frame[it]*gain).coerceIn(-1f,1f)})
        val threshold=when{
            navigation->maxOf(.020f,floor*3f)
            media->maxOf(.009f,floor*2.25f)
            else->maxOf(.003f,floor*1.65f)
        }
        if(!speech || rms<threshold){
            floor+=(rms.coerceAtMost(.05f)-floor)*(if(rms<floor).22f else .075f)
            quiet+=frame.size
            if(quiet>=1920)voiced=0
            return false
        }
        quiet=0
        voiced+=frame.size
        return voiced>=when{navigation->5760;media->3840;else->1920}
    }
}
