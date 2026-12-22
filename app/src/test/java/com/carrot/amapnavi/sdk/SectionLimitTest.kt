package com.carrot.amapnavi.sdk

import com.carrot.amapnavi.cpv2.*
import org.junit.Assert.*
import org.junit.Test

class SectionLimitTest {
    @Test fun eventPersistsOnlyInCurrentRoute(){
        val section=SectionLimit()
        assertNull(section.get(1))
        section.set(1,55)
        repeat(80){assertEquals(55,section.get(1))}
        assertNull(section.get(2))
        section.clear()
        assertNull(section.get(1))
    }
    @Test fun invalidAndZeroWithdraw(){
        val section=SectionLimit()
        for(k in listOf(0,-1,9,201,820)){
            section.set(1,80)
            section.set(1,k)
            assertNull(section.get(1))
            assertNull(wireRoadLimit(k))
        }
    }
    @Test fun separatePolicyAndWithdraw(){
        val tracker=NaviSourceTracker()
        for(k in listOf(10,45,55,65,94,120,200)){
            tracker.updateRoadSpeedLimit(80,2,300,k,300)
            val raw=tracker.snapshot().roadSpeedLimit!!
            assertEquals(80,raw.limitKph)
            assertEquals(k,wireRoadLimit(raw.policyLimitKph))
        }
        tracker.updateRoadSpeedLimit(null,2,301,60,301)
        assertNull(tracker.snapshot().roadSpeedLimit)
        assertNull(wireRoadLimit(null))
    }

    @Test fun startupGraceAndHighSpeedCliffBlockPreventPhantomBraking() {
        val section = SectionLimit()
        // 120 km/h 高速巡航中 t=1000ms 突然开启导航
        section.markNavigationStarted(generation = 5L, nowMs = 1_000L)
        // t=1500ms 高德 GPS 未贴合瞬间吐出 40 km/h 误限速
        section.set(5L, 40, nowMs = 1_500L)
        assertTrue(section.isInStartupHold(5L, nowMs = 2_000L))
        assertNull("启动 4s 内绝不下发任何限速", section.getSafe(5L, vEgoKph = 120f, nowMs = 2_000L))
        // 即便过了 4s（t=6000ms），120 km/h 巡航下这个 40 km/h 断崖限速依然必须被拦住
        assertFalse(section.isInStartupHold(5L, nowMs = 6_000L))
        assertNull("启动前 12s 高速 120km/h 下绝不下发 40km/h 误限速", section.getSafe(5L, vEgoKph = 120f, nowMs = 6_000L))
        // 哪怕到 t=15000ms，只要这个 40 还是刚启动前 2s 留下的脏帧，照样拦截
        assertNull("启动前 2s 的陈旧断崖限速永不放行", section.getSafe(5L, vEgoKph = 120f, nowMs = 15_000L))

        // t=4200ms 拿到真实高速限速 120 -> 过了 4s 稳定期立刻正常放行
        section.set(5L, 120, nowMs = 4_200L)
        assertEquals(120, section.getSafe(5L, vEgoKph = 120f, nowMs = 5_100L))

        // 正常巡航 t=30000ms 经过桥下/辅路瞬时闪出 40 km/h 持续 2 秒 -> 拦截防误刹
        section.set(5L, 40, nowMs = 30_000L)
        assertNull("高速巡航 2s 瞬时 40km/h 误漂移拦截", section.getSafe(5L, vEgoKph = 110f, nowMs = 32_000L))
        // 连续稳定 3.6 秒后才采信（或车速已降到 60 以下）
        assertEquals(40, section.getSafe(5L, vEgoKph = 110f, nowMs = 33_600L))

        // 城区 35 km/h 开导航，4s 稳定期后真实 40 km/h 限速正常放行
        val urban = SectionLimit()
        urban.markNavigationStarted(generation = 6L, nowMs = 10_000L)
        urban.set(6L, 40, nowMs = 11_000L)
        assertNull(urban.getSafe(6L, vEgoKph = 35f, nowMs = 13_500L))
        assertEquals(40, urban.getSafe(6L, vEgoKph = 35f, nowMs = 14_100L))
    }
}
