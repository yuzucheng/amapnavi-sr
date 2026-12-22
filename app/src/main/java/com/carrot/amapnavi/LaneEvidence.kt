package com.carrot.amapnavi

import kotlin.math.abs
import kotlin.math.roundToInt

/** Independent of map counts, neighbors and the displayed result. */
internal class LaneEvidence {
    private var count = 0
    private var samples = 0
    private var since = 0L
    private var last = 0L
    private var confirmed = 0
    private var confirmedAt = 0L
    private var confirmedSince = 0L

    fun clear() {
        count = 0
        samples = 0
        confirmed = 0
    }

    fun stableFor(now: Long) = now - confirmedSince

    fun observe(now: Long, fresh: Boolean, n: Int, speed: Float, eligible: Boolean): Int {
        if (fresh && eligible && speed >= 8f && n in 1..7) {
            if (n != count || now - last !in 0..450L) {
                count = n
                samples = 0
                since = now
            }
            last = now
            if (++samples >= 6 && now - since >= 650L) {
                confirmed = n
                confirmedAt = now
                confirmedSince = since
            }
        }
        if (now - confirmedAt !in 0..1400L) confirmed = 0
        return confirmed
    }

    companion object {
        // Without usable road edges keep the 1.5.19 distances. A verified wider
        // section can enter early. Conflicting geometry delays the change.
        fun junctionGate(highway: Boolean, diagram: Int, physical: Int): Int = when {
            physical <= 0 || diagram <= 0 -> if (highway) 150 else 85
            physical == diagram -> if (highway) 240 else 145
            else -> if (highway) 65 else 32
        }

        // Compare lines and edges at the same longitudinal position on curves.
        // Reject ambiguous shoulders instead of rounding every gap into a lane.
        fun section(l: Float, r: Float, edgeL: Float, edgeR: Float, shoulder: Boolean,
                    leftOuter: Boolean, rightOuter: Boolean): Int {
            val w = r - l
            if (w !in 3.0f..4.1f) return 0
            fun side(gap: Float, outer: Boolean): Int {
                if (gap !in -0.25f..16f) return -1
                val k = (gap / w).roundToInt()
                if (k !in 0..3 || (k > 0) != outer || abs(gap - k * w) > 1.05f) return -1
                return k
            }
            val a = side(l - edgeL, leftOuter)
            val raw = edgeR - r
            val b = side(if (shoulder && raw > 2.1f) raw - 2.95f else raw, rightOuter)
            return if (a < 0 || b < 0) 0 else 1 + a + b
        }
    }
}
