package com.carrot.amapnavi.sdk

import android.os.SystemClock

/**
 * SDK 路段限速安全容器（不跨路线残留 + 导航启动静默稳定期 + 高速断崖误限速防误刹盾）。
 *
 * 解决痛点：高速 120 km/h 巡航时突然开启导航，高德 SDK 在 GPS 航向尚未稳定贴合高速主路前
 * 偶发瞬间吐出 40/50/60 km/h 的匝道/辅路误限速，直接发给 C3 会导致猛刹车。
 */
internal class SectionLimit {
    companion object {
        /** 导航启动后限速静默期：至少等待 4.0s 让高德 GPS 航向与路段贴合稳定后再向 C3 发限速 */
        const val STARTUP_GRACE_MS = 4_000L
        /** 导航启动前 12.0s 内，若当前车速 >= 75 km/h，严禁下发 <= 60 km/h 的断崖低限速（等拿到真实高速限速） */
        const val STARTUP_CLIFF_BLOCK_MS = 12_000L
        /** 启动后 2.0s 内收到的首帧限速若为高速断崖低限速，视为未贴合脏帧，绝不放行 */
        const val EARLY_PRELOCK_MS = 2_000L
        /** 正常高速巡航（>= 85 km/h）突发 <= 60 km/h 断崖限速，须持续稳定 >= 3.5s 才放行，过滤桥下/辅路瞬时串路 */
        const val MIDTRIP_CLIFF_CONFIRM_MS = 3_500L
    }

    private data class Sample(
        val generation: Long,
        val kph: Int?,
        val receivedAtMs: Long,
        val firstSeenAtMs: Long,
    )

    @Volatile private var sample: Sample? = null
    @Volatile private var navStartedGen: Long = Long.MIN_VALUE
    @Volatile private var navStartedAtMs: Long = 0L

    private fun clockNow(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

    fun markNavigationStarted(generation: Long, nowMs: Long = clockNow()) {
        navStartedGen = generation
        navStartedAtMs = nowMs
        sample = null
    }

    fun set(generation: Long, speed: Int, nowMs: Long = clockNow()) {
        val valid = speed.takeIf { it in 10..200 }
        val prev = sample
        val firstSeen = if (prev != null && prev.generation == generation && prev.kph == valid && valid != null) {
            prev.firstSeenAtMs
        } else {
            nowMs
        }
        sample = Sample(generation, valid, nowMs, firstSeen)
    }

    /** 原始值读取（兼容单测与诊断） */
    fun get(generation: Long): Int? = sample?.takeIf { it.generation == generation }?.kph

    /** 是否处于导航启动后的限速/电子眼静默稳定期内 */
    fun isInStartupHold(generation: Long, nowMs: Long = clockNow()): Boolean {
        if (navStartedGen != generation || navStartedAtMs <= 0L) return false
        return (nowMs - navStartedAtMs) in 0L until STARTUP_GRACE_MS
    }

    /**
     * 安全输出给 C3 的路段限速：
     * 1. 启动前 4.0s 一律返回 null（不干扰 C3 当前定速）；
     * 2. 启动前 12.0s 内若车速 >= 75 km/h 且高德报 <= 60 km/h 断崖低限速，返回 null 等待真实高速限速标签；
     * 3. 正常高速巡航（>= 85 km/h）突发 <= 60 km/h 限速需连续稳定 >= 3.5s 才采信，杜绝瞬时漂移误刹。
     */
    fun getSafe(
        generation: Long,
        vEgoKph: Float,
        nowMs: Long = clockNow(),
    ): Int? {
        val s = sample?.takeIf { it.generation == generation } ?: return null
        val kph = s.kph ?: return null
        val hasStart = (navStartedGen == generation && navStartedAtMs > 0L)
        if (hasStart) {
            val navElapsed = (nowMs - navStartedAtMs).coerceAtLeast(0L)
            if (navElapsed < STARTUP_GRACE_MS) return null
            if (vEgoKph >= 75f && kph <= 60) {
                if (navElapsed < STARTUP_CLIFF_BLOCK_MS) return null
                // 即便超过 12s，如果这个 <=60 仍是刚启动前 2s 未贴合时留下的陈旧回调，仍拒绝放行
                if (s.receivedAtMs - navStartedAtMs < EARLY_PRELOCK_MS) return null
            }
        }
        if (vEgoKph >= 85f && kph <= 60) {
            val stableMs = (nowMs - s.firstSeenAtMs).coerceAtLeast(0L)
            if (stableMs < MIDTRIP_CLIFF_CONFIRM_MS) return null
        }
        return kph
    }

    fun clear() {
        sample = null
        navStartedGen = Long.MIN_VALUE
        navStartedAtMs = 0L
    }
}
