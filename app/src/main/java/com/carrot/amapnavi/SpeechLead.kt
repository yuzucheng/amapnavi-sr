package com.carrot.amapnavi

/** 60 ms frames. Retain at most 720 ms, in memory, only during an answer. */
internal class SpeechLead<T> {
    private val frames=ArrayDeque<T>()
    private var fired=false
    private var skip=2
    fun reset(){frames.clear();fired=false;skip=2}
    fun observe(frame:T, isVoice:()->Boolean):Boolean {
        if(frames.size==12)frames.removeFirst()
        frames.addLast(frame)
        if(skip>0){skip--;return false}
        if(fired || !isVoice())return false
        fired=true
        return true
    }
    fun resume(send:(T)->Unit){
        if(fired)frames.forEach(send)
        reset()
    }
}
