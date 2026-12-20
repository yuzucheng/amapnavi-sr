package com.carrot.amapnavi.sdk

/** SDK publishes changes, not a sample for every GPS fix. Never carry across routes. */
internal class SectionLimit {
    private data class Sample(val generation:Long, val kph:Int?)
    @Volatile private var sample:Sample?=null
    fun set(generation:Long, speed:Int) {
        sample=Sample(generation,speed.takeIf { it in 10..200 })
    }
    fun get(generation:Long)=sample?.takeIf { it.generation==generation }?.kph
    fun clear(){sample=null}
}
