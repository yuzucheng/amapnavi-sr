package com.carrot.amapnavi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * LaneProbWindow 单元测试。
 *
 * 数据不是凭空编的，取自 2026-09-30 第三程路测 38 分钟 / 4562 帧实车采样
 * （SSH 直连 OP 订阅 modelV2 得到的 laneLineProbs 分布）：
 *   最外侧左线 中位 0.263   最外侧右线 中位 0.189
 *   本车道左线 中位 0.901   本车道右线 中位 0.854
 */
class LaneProbWindowTest {

    @Before
    fun setUp() {
        LaneProbWindow.reset()
    }

    /** 喂一帧：p0=最外侧左 p1=本道左 p2=本道右 p3=最外侧右 */
    private fun feed(t: Long, p0: Float, p1: Float = 0.9f, p2: Float = 0.85f, p3: Float = 0.19f) {
        LaneProbWindow.push(t, p0, p1, p2, p3)
    }

    // ---------------------------------------------------------------- 基本行为

    @Test
    fun test_空窗口应该判没看见() {
        assertFalse("空窗口不应判看见外侧线", LaneProbWindow.outerSeen(-1))
        assertFalse(LaneProbWindow.outerSeen(1))
        assertEquals(0f, LaneProbWindow.maxOf(LaneProbWindow.IDX_L_OUTER), 0f)
        assertEquals(0, LaneProbWindow.size())
    }

    @Test
    fun test_索引越界返回0不崩() {
        feed(1000L, 0.6f)
        assertEquals(0f, LaneProbWindow.maxOf(-1), 0f)
        assertEquals(0f, LaneProbWindow.maxOf(4), 0f)
    }

    @Test
    fun test_窗口内取最大值() {
        feed(1000L, 0.12f)
        feed(2000L, 0.55f)   // 偶尔看清一次
        feed(3000L, 0.15f)
        assertEquals(0.55f, LaneProbWindow.maxOf(LaneProbWindow.IDX_L_OUTER), 0.001f)
    }

    // ---------------------------------------------------------------- 核心收益

    @Test
    fun test_瞬时普遍偏低但窗口内曾看清_应判看见() {
        // 真实形态：右外侧线中位 0.189，绝大多数帧在 0.10~0.24 之间，
        // 只偶尔（被遮挡少时）冲到 0.4 以上。旧逻辑（瞬时 >=0.5）会全部判没。
        val vals = floatArrayOf(0.14f, 0.19f, 0.22f, 0.11f, 0.47f, 0.16f, 0.20f, 0.13f)
        vals.forEachIndexed { i, v -> feed(1000L + i * 500L, 0.26f, p3 = v) }

        // 瞬时值：最后一帧 0.13 < 0.25，本该判"没看见"
        assertTrue("最后一帧瞬时只有 0.13", 0.13f < LaneProbWindow.OUTER_SEEN_MIN)
        // 但窗口内曾到 0.47，所以整体应判"看见"
        assertTrue("窗口内曾看清(0.47)，应判右侧有外侧线", LaneProbWindow.outerSeen(1))
        assertEquals(0.47f, LaneProbWindow.maxOf(LaneProbWindow.IDX_R_OUTER), 0.001f)
    }

    @Test
    fun test_真的没有外侧线_持续低超窗口_应判没看见() {
        // 一直在最左道：左侧确实没有道了，连续 40 秒外侧左线都很低
        var t = 0L
        while (t <= 40_000L) {
            feed(t, 0.08f)
            t += 500L
        }
        // 窗口只有 30s，40s 前的那条早该被清掉；这里全都是 0.08，本就不达标
        assertFalse("持续 40s 都没看见外侧左线，应判没有", LaneProbWindow.outerSeen(-1))
    }

    @Test
    fun test_窗口会过期_看清过也会忘() {
        feed(1_000L, 0.60f)              // 看清一次
        assertTrue(LaneProbWindow.outerSeen(-1))

        // 时间推到 31 秒后，只喂低值 —— 那次 0.60 已滑出窗口
        var t = 32_000L
        while (t <= 40_000L) {
            feed(t, 0.09f)
            t += 500L
        }
        assertFalse("30s 前看清的，不该一直赖着", LaneProbWindow.outerSeen(-1))
        assertEquals(0.09f, LaneProbWindow.maxOf(LaneProbWindow.IDX_L_OUTER), 0.001f)
    }

    @Test
    fun test_窗口内样本会被清理_不会无限增长() {
        var t = 0L
        while (t <= 120_000L) { feed(t, 0.30f); t += 100L }   // 1201 帧 @100Hz
        // 30s 窗口 @100Hz 上限约 300 条（含留余量），不应把 1201 条都留住
        assertTrue("窗口应滚动清理，实际 size=${LaneProbWindow.size()}",
            LaneProbWindow.size() <= 400)
    }

    @Test
    fun test_本道线阈值仍严格_与外侧线区分() {
        assertTrue("本车道线阈值应仍为 0.5（实测中位 0.90，可以严格）",
            LaneProbWindow.EGO_LINE_MIN >= 0.5f)
        assertTrue("外侧线阈值应明显低于本车道线（实测中位仅 0.26/0.19）",
            LaneProbWindow.OUTER_SEEN_MIN < LaneProbWindow.EGO_LINE_MIN)
    }
}
