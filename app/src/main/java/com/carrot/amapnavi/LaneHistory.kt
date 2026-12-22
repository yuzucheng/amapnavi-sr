package com.carrot.amapnavi

import android.content.Context
import kotlin.math.roundToInt

/** One vote per independent visit. Never persist the displayed lane count or raw GPS. */
internal object LaneHistory {
    private const val DAY = 86_400_000L
    data class Entry(val lanes: Int, val votes: Int, val at: Long) {
        fun result(now: Long) = if (votes >= 3 && now - at in 0..30*DAY) lanes else 0
        fun vote(n: Int, now: Long): Entry = when {
            n !in 1..7 -> this
            now - at !in 0..30*DAY -> Entry(n, 1, now)
            n != lanes -> Entry(n, 1, now)
            now - at < 30*60_000L -> this
            else -> Entry(n, minOf(5, votes + 1), now)
        }
    }

    private var lastCheck = 0L
    private var lastKey = ""
    private var cached = 0
    fun sample(ctx: Context, now: Long, way: Int, lat: Double, lon: Double, n: Int): Int {
        val key = java.lang.Long.toHexString((way.toLong() * 1_000_003L +
            (lat * 2000).roundToInt()) * 1_000_003L + (lon * 2000).roundToInt())
        if (key == lastKey && now - lastCheck in 0..499L) return cached
        lastKey = key
        lastCheck = now
        val db = ctx.getSharedPreferences("sr_lane_votes_v1", Context.MODE_PRIVATE)
        val v = db.getLong(key, 0L)
        val prev = Entry((v and 15).toInt(), ((v shr 4) and 15).toInt(), v ushr 8)
        val next = prev.vote(n, now)
        if (prev != next) {
            val edit = db.edit()
            if (v == 0L && db.all.size >= 2048) {
                db.all.entries.sortedBy { it.value as? Long ?: 0L }.take(128).forEach { edit.remove(it.key) }
            }
            edit.putLong(key, (next.at shl 8) + next.votes * 16 + next.lanes).apply()
        }
        cached = next.result(now)
        return cached
    }
}
