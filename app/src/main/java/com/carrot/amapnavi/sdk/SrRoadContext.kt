package com.carrot.amapnavi.sdk

import kotlin.math.*

internal object SrRoadContext {
    // The byte-array callback can follow the structured callback with
    // eight padded slots. Never replace an explicit diagram with that array.
    fun acceptDiagram(hasExplicit:Boolean,explicit:Boolean)=explicit || !hasExplicit
    fun lanes(count:Int?,bg:IntArray):Int {
        if(count!=null && count in 1..16)return count
        return (bg.indexOfLast { it>=0 && it!=255 }+1).takeIf { it in 1..16 } ?: 0
    }
    fun category(code:Int?)=when(code){
        0 -> "highway"
        6 -> "expressway"
        else -> "urban"
    }

    fun nextOnLink(start:Int,len:Int,pin:Int?,flag:Boolean):Int? {
        // A pin elsewhere on the route cannot veto the current link flag.
        val offset=pin ?: if(flag && len>0)len else return null
        return (start+offset).takeIf { it in 0..250 }
    }

    // GCJ-02 positions from the same selected path. Use distance along the
    // link, never straight-line distance from the phone across a bend.
    fun lightOffset(points:List<Pair<Double,Double>>,lights:List<Pair<Double,Double>>,length:Int,minOffset:Int=0,flagged:Boolean=false):Int? {
        if(points.size<2 || lights.isEmpty() || length<=0)return null
        val east=111320*cos(Math.toRadians(points.first().first))
        var travelled=0.0
        val matches=mutableListOf<Double>()
        for(i in 1..points.lastIndex){
            val a=points[i-1];val b=points[i]
            val x=(b.second-a.second)*east;val y=(b.first-a.first)*111320
            val span=hypot(x,y)
            if(span<.01)continue
            for(light in lights){
                val dx=(light.second-a.second)*east;val dy=(light.first-a.first)*111320
                val u=((dx*x+dy*y)/(span*span)).coerceIn(0.0,1.0)
                if(hypot(dx-x*u,dy-y*u)<=(if(flagged)5.5 else 3.5)){
                    val along=travelled+u*span
                    if(along>1)matches.add(along)
                }
            }
            travelled+=span
        }
        if(travelled<=0.0)return null
        return matches.asSequence().map { (it/travelled*length).roundToInt() }
            .filter { it>=minOffset }.minOrNull()
    }
}
