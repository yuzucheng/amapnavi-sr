package com.carrot.amapnavi.sdk

import kotlin.math.*

/** Signed clockwise deflection from the SDK step polyline. No lane geometry is inferred. */
internal object SrManeuver {
    // A split instruction can describe entry and exit of ONE channelized right.
    // Ordinary consecutive right turns must retain independent step IDs.
    fun slipLength(entry:Int, exit:Int, length:Int, dedicated:Int, lights:Int,
                   waypoint:Boolean, bend:Double?):Int {
        if(entry !in listOf(3,5) || exit !in listOf(3,5) || waypoint || lights>0 ||
            length !in 5..125 || dedicated<=0 || dedicated*2<length) return 0
        if(bend!=null && bend !in 0.42..2.42)return 0
        return length
    }
    fun angle(before: List<Pair<Double,Double>>, after: List<Pair<Double,Double>>): Double? {
        val a=before.lastOrNull() ?: return null
        val b=after.firstOrNull() ?: return null
        val scale=111320*cos(Math.toRadians(a.first))
        fun vector(p: Pair<Double,Double>,q: Pair<Double,Double>)=
            (q.second-p.second)*scale to (q.first-p.first)*111320
        val gap=vector(a,b)
        if(hypot(gap.first,gap.second)>15) return null
        fun heading(points:List<Pair<Double,Double>>,distance:Double): Double? {
            val start=points.first()
            var len=0.0
            var prev=start
            for (p in points.drop(1)) {
                val (dx,dy)=vector(prev,p)
                val d=hypot(dx,dy)
                if(d<.05) continue
                val (x,y)=vector(start,prev)
                if(len+d>=distance) {
                    val f=(distance-len)/d
                    return atan2(x+dx*f,y+dy*f)
                }
                len+=d
                prev=p
            }
            val (x,y)=vector(start,prev)
            return if(hypot(x,y)>=6) atan2(x,y) else null
        }
        val incoming=heading(before.asReversed(),26.0) ?: return null
        val outgoing=heading(after,45.0) ?: return null
        val delta=outgoing-incoming-PI
        return atan2(sin(delta),cos(delta)).takeIf { it.isFinite() }
    }
}
