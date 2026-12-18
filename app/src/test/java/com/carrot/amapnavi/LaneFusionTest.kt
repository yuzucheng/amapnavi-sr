package com.carrot.amapnavi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 车道融合内核的逐帧数据验证（10Hz，dt=100ms）
 *
 * 这些用例全部来自用户 2026-09-30 装 V1.3.4.5 跑完一段路后的实测反馈：
 *   ① "我都变了道了好久了，还在那条道上"           → test_变道后位置要跟得上
 *   ② "路沿/激光探到的不一定是车道，不能据此判断"   → 已改为不参与定位(见 OvertakeWebServer)
 *   ③ "明明 4 车道硬是识别成 2 车道，很久才反应"    → test_4车道从2纠正_要快 + test_高德滞后由视觉顶上去
 *   ④ 以前的"车道数乱跳" 不能因为提速而复发         → test_单帧噪声不应改变车道数/本车道
 *   ⑤ 高德"提前给"下一段路的车道数，不能立刻多画一条 → test_提前给_应被视觉压住
 */
class LaneFusionTest {

    private var t = 0L
    private val DT = 100L   // 决策周期 10Hz

    @Before
    fun setUp() {
        LaneFusion.reset()
        t = 1_700_000_000_000L
    }

    /** 推进一帧，返回本帧输出 */
    private fun frame(
        navCnt: Int,
        visCnt: Int, visLeft: Int, visRight: Int, visLeftId: Int, visRightId: Int,
        decIdx: Int,
        naviLaneCnt: Int = -1,
        manualCnt: Int? = null,
        decStale: Boolean = false,
        navLeadingX: Int = 0,
        navTrailingX: Int = 0
    ): LaneFusion.Out {
        t += DT
        return LaneFusion.update(
            LaneFusion.In(
                nowMs = t,
                navCnt = navCnt,
                naviLaneCnt = naviLaneCnt,
                visCnt = visCnt,
                visLeft = visLeft,
                visRight = visRight,
                visLeftId = visLeftId,
                visRightId = visRightId,
                decIdx = if (decStale) -1 else decIdx,
                decIdxTs = t,
                navLeadingX = navLeadingX,
                navTrailingX = navTrailingX,
                manualCnt = manualCnt
            )
        )
    }

    /** 连续跑 n 帧（参数不变），返回最后一帧 */
    private fun hold(n: Int, block: () -> LaneFusion.Out): LaneFusion.Out {
        var o = block()
        for (i in 1 until n) o = block()
        return o
    }

    /** 一直跑到来回条件满足，最多 maxSec 秒，返回(耗时秒, 末帧输出) */
    private fun until(cond: (LaneFusion.Out) -> Boolean, maxSec: Double, block: () -> LaneFusion.Out): Pair<Double, LaneFusion.Out> {
        var o = block()
        var elapsed = DT
        while (!cond(o) && elapsed / 1000.0 < maxSec) {
            o = block()
            elapsed += DT
        }
        return Pair(elapsed / 1000.0, o)
    }

    // =====================================================================
    // ③ 用户反馈：明明 4 车道硬是识别成 2 车道，很久才反应过来
    //    场景：上一条路 2 道(车在右道) → 驶入 4 车道高速，高德给 4、车在第 2 道
    // =====================================================================
    @Test
    fun test_4车道从2纠正_要快() {
        // --- 阶段A：2 车道，车在右道 ---
        val a = hold(30) { frame(navCnt = 2, visCnt = 2, visLeft = 1, visRight = 0, visLeftId = 2, visRightId = 1, decIdx = 1) }
        assertEquals("阶段A 车道数应为 2", 2, a.laneCount)
        assertEquals("阶段A 本车道应为 2", 2, a.egoLane)

        // --- 阶段B：驶入 4 车道，高德给 4，车在第 2 道（视觉右侧饱和=看得见但数不全） ---
        val (sec, b) = until({ it.laneCount == 4 }, 20.0) {
            frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1)
        }
        assertEquals("驶入4车道后车道数应纠正为 4", 4, b.laneCount)
        assertEquals("驶入4车道后本车道应为 2", 2, b.egoLane)
        assertTrue("V1.3.4.5 要 60s 才反应；现在应 <=2s，实测 ${sec}s", sec <= 2.0)
    }

    // =====================================================================
    // ③ 变体：高德滞后/失效只给 2，但视觉明确看到 3 条（leftId=1,rightId=3）
    //    旧逻辑：cand 恒等于 navCnt=2 → 永远卡在 2
    // =====================================================================
    @Test
    fun test_高德滞后由视觉顶上去() {
        hold(30) { frame(navCnt = 2, visCnt = 2, visLeft = 1, visRight = 0, visLeftId = 2, visRightId = 1, decIdx = 1) }
        val (sec, o) = until({ it.laneCount == 3 }, 20.0) {
            frame(navCnt = 2, visCnt = 3, visLeft = 0, visRight = 2, visLeftId = 1, visRightId = 3, decIdx = 0)
        }
        assertEquals("视觉看到 3 条时车道数应被顶到 3", 3, o.laneCount)
        assertTrue("应 <=2s 跟上，实测 ${sec}s", sec <= 2.0)
    }

    // =====================================================================
    // ① 用户反馈：我都变了道了好久了，还在那条道上
    //    4 车道，车 2 → 3 → 4 依次变道，每次都要在 1.5s 内跟上
    // =====================================================================
    @Test
    fun test_变道后位置要跟得上() {
        // 稳定在第 2 道
        hold(30) { frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1) }
            .also { assertEquals(2, it.egoLane); assertEquals(4, it.laneCount) }

        // 变到第 3 道
        val (s1, o1) = until({ it.egoLane == 3 }, 10.0) {
            frame(navCnt = 4, visCnt = 4, visLeft = 2, visRight = 1, visLeftId = 3, visRightId = 2, decIdx = 2)
        }
        assertEquals("变到第3道后 cl 应为 3", 3, o1.egoLane)
        assertTrue("变道后应 <=1.5s 跟上，实测 ${s1}s", s1 <= 1.5)

        // 再变到第 4 道（视觉左侧已饱和，只能靠右侧ID定位）
        val (s2, o2) = until({ it.egoLane == 4 }, 10.0) {
            frame(navCnt = 4, visCnt = 3, visLeft = 2, visRight = 0, visLeftId = 3, visRightId = 1, decIdx = 3)
        }
        assertEquals("变到第4道后 cl 应为 4", 4, o2.egoLane)
        assertTrue("变道后应 <=1.5s 跟上，实测 ${s2}s", s2 <= 1.5)

        // 再变回第 1 道（跨 3 格，合理性验证必须放行，不能卡住）
        val (s3, o3) = until({ it.egoLane == 1 }, 10.0) {
            frame(navCnt = 4, visCnt = 3, visLeft = 0, visRight = 2, visLeftId = 1, visRightId = 4, decIdx = 0)
        }
        assertEquals("变到第1道后 cl 应为 1", 1, o3.egoLane)
        assertTrue("连续变道应 <=1.5s 跟上，实测 ${s3}s", s3 <= 1.5)
    }

    // =====================================================================
    // ⑤ 高德"提前给"：实际 3 车道(车在中间，视觉画面完整且未饱和)，高德却报 4
    //    期望：不能立刻多画一条道（至少压住 4s），但 6s 后必须释放(不能无限期卡死)
    // =====================================================================
    @Test
    fun test_提前给_应被视觉压住但不能卡死() {
        // 先稳定在 3 车道
        hold(30) { frame(navCnt = 3, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1) }
            .also { assertEquals(3, it.laneCount) }

        // 高德提前报 4
        var blockedFrames = 0
        var o = frame(navCnt = 4, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1)
        for (i in 0 until 40) {   // 4s
            o = frame(navCnt = 4, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1)
            if (o.growHold) blockedFrames++
        }
        assertEquals("提前给的 4 车道应被压住，不应立刻多画一条", 3, o.laneCount)
        assertTrue("压制期应持续到 4s 以上", blockedFrames >= 35)

        // 6s 后必须释放（旧版是 60s，就是用户说的"很久"）
        val (sec, o2) = until({ it.laneCount == 4 }, 10.0) {
            frame(navCnt = 4, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1)
        }
        assertEquals("压制超时后应释放为 4", 4, o2.laneCount)
        assertTrue("压制应在 <=8s 内释放，实测 ${sec}s", sec <= 8.0)
    }

    // =====================================================================
    // ④ 单帧噪声：车道数与本车道都不能被一帧带跑
    // =====================================================================
    @Test
    fun test_单帧噪声不应改变车道数和本车道() {
        val base = { frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1) }
        val a = hold(30) { base() }
        assertEquals(4, a.laneCount); assertEquals(2, a.egoLane)

        // 视觉漏检一帧（报 3 条）
        val n1 = frame(navCnt = 4, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1)
        assertEquals("单帧漏检不应改车道数", 4, n1.laneCount)
        assertEquals("单帧漏检不应改本车道", 2, n1.egoLane)

        // 决策侧跳飞一帧（跳到第4道）
        val n2 = frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 3)
        assertEquals("单帧跳飞不应改本车道", 2, n2.egoLane)

        // 恢复
        val n3 = hold(5) { base() }
        assertEquals(4, n3.laneCount); assertEquals(2, n3.egoLane)
    }

    // =====================================================================
    // 车道数真的变少（4→3）：不能被"变小加倍窗口"拖太久
    // =====================================================================
    @Test
    fun test_车道数真的变少_要跟得上() {
        hold(30) { frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1) }
            .also { assertEquals(4, it.laneCount) }
        val (sec, o) = until({ it.laneCount == 3 }, 15.0) {
            frame(navCnt = 3, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1)
        }
        assertEquals("车道数减少到 3 应能跟上", 3, o.laneCount)
        assertTrue("减少应 <=3s 跟上，实测 ${sec}s", sec <= 3.0)
    }

    // =====================================================================
    // 决策侧停摆(超过 3s 没刷新) → 回退到视觉投影，且不能输出越界值
    // =====================================================================
    @Test
    fun test_决策侧停摆时回退视觉投影() {
        hold(30) { frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1) }
            .also { assertEquals("决策侧", it.egoSrc) }
        val o = frame(
            navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3,
            decIdx = 1, decStale = true
        )
        assertEquals("决策侧停摆应改用内置的车道ID算法", "车道ID", o.egoSrc)
        assertEquals(2, o.egoLane)
        assertTrue("本车道必须在 [1,lc]", o.egoLane in 1..o.laneCount)
    }

    // =====================================================================
    // 【真值回放 2026-09-30 第二程 15:12:27~15:13:32】真值 = `10`（2 车道 / 第 1 道）
    //   高德在线时给了 2(['L','L'])，随后高德丢数 nav_cnt=0、视觉也瞎(1/0/0)，
    //   最后高德"提前给"下一段的 3(['S','S','S'])。
    //   旧表现：lc 2→1→3 乱跳、cl 长时间 0。
    //   期望：lc 全程冻结在 2，cl 保持 1。
    // =====================================================================
    @Test
    fun test_真值回放_2车道第1道_高德丢数与提前给() {
        // 高德在线：2 条(['L','L'])，视觉看到 左0 右1
        val ok = hold(30) {
            frame(navCnt = 2, visCnt = 2, visLeft = 0, visRight = 1, visLeftId = 1, visRightId = 2, decIdx = 0)
        }
        assertEquals("车道数应为 2", 2, ok.laneCount)
        assertEquals("本车道应为 1（最左）", 1, ok.egoLane)

        // 高德丢数 + 视觉全瞎：必须冻结，不能塌到 1
        val blind = hold(30) {
            frame(navCnt = 0, visCnt = 1, visLeft = 0, visRight = 0, visLeftId = 1, visRightId = 1, decIdx = -1)
        }
        assertEquals("高德丢数+视觉瞎时车道数应冻结在 2", 2, blind.laneCount)
        assertEquals("本车道应保持 1", 1, blind.egoLane)

        // 高德"提前给"下一段的 3 条：视觉瞎、无从背书 → 至少要压住 5s 不能立刻变 3
        var o = frame(navCnt = 3, visCnt = 1, visLeft = 0, visRight = 0, visLeftId = 1, visRightId = 1, decIdx = -1)
        for (i in 0 until 50) {
            o = frame(navCnt = 3, visCnt = 1, visLeft = 0, visRight = 0, visLeftId = 1, visRightId = 1, decIdx = -1)
        }
        assertEquals("视觉瞎时高德提前给的 3 不能立刻采纳（真值仍是 2）", 2, o.laneCount)
        assertEquals("本车道应保持 1", 1, o.egoLane)
    }

    // =====================================================================
    // 【真值回放 2026-09-30 第二程 15:14】真值 = `100`（3 车道 / 第 1 道）
    //   视觉报 共2/左0/右1（漏检了右侧远端那条），高德给 3(['S','S','S'])。
    //   旧表现：resolveEgoLane 把"漏检的那条"默认补到左侧 → cl 被算成 2（真值 1）。
    //   期望：改用"车道ID + 视野饱和"判据后 cl=1。
    // =====================================================================
    @Test
    fun test_真值回放_3车道第1道_视觉漏检右侧() {
        // decStale=true 复现实测情况：决策侧 decideLaneWithAction 整趟一次都没输出
        val o = hold(30) {
            frame(navCnt = 3, visCnt = 2, visLeft = 0, visRight = 1, visLeftId = 1, visRightId = 2,
                  decIdx = 0, decStale = true)
        }
        assertEquals("车道数应为 3", 3, o.laneCount)
        assertEquals("本车道应为 1（真值 100 —— 漏检在右侧，不能补到左侧）", 1, o.egoLane)
        assertEquals("应走内置车道ID算法", "车道ID", o.egoSrc)
    }

    // =====================================================================
    // 网页手动锁定车道数：必须立即生效（不走防抖）
    // =====================================================================
    @Test
    fun test_手动锁定立即生效() {
        hold(30) { frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1) }
        val o = frame(
            navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3,
            decIdx = 1, manualCnt = 5
        )
        assertEquals("手动锁定应立即生效", 5, o.laneCount)
    }

    // =====================================================================
    // 【真值回放 2026-09-30 第二程 15:20】真值 = `01000`（5 车道 / 第 2 道）
    //   高德 ['X','S','S','S','X']：两端各 1 条禁行(应急车道)，可通行的只有中间 3 条。
    //   视觉报 共2/左0/右1 —— 它不把应急车道算作车道，坐标站在"可通行车道"里。
    //   旧表现：resolveEgoLane 把漏掉的 3 条全补到左侧 → cl 被推到 4（真值 2）。
    //   期望：lc=5，cl=2（= 开头X条数1 + (leftId-1)0，再 +1 变 1-based）。
    // =====================================================================
    @Test
    fun test_真值回放_5车道第2道_两端有应急车道() {
        val o = hold(30) {
            frame(navCnt = 5, visCnt = 2, visLeft = 0, visRight = 1, visLeftId = 1, visRightId = 2,
                  decIdx = 1, decStale = true, navLeadingX = 1, navTrailingX = 1)
        }
        assertEquals("车道数应为 5（含两条应急车道，与真值 01000 一致）", 5, o.laneCount)
        assertEquals("本车道应为 2（旧逻辑会算成 4）", 2, o.egoLane)
    }

    // =====================================================================
    // 【真值回放 2026-09-30 第二程 15:28:11】真值 = `0001`（4 车道 / 第 4 道）
    //   车道数从 3 变成 4 的瞬间视觉恰好全瞎(1/0/0)，旧逻辑把 egoLaneStable 清成 0
    //   之后再也填不回来 → cl 永久归 0，界面把车画丢。
    //   期望：cl 绝不为 0，至少保持变化前的合理位置。
    // =====================================================================
    @Test
    fun test_车道数变化时本车道不能归零() {
        // 先在 3 车道、第 2 道稳定下来
        hold(30) {
            frame(navCnt = 3, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2,
                  decIdx = 1, decStale = true)
        }.also { assertEquals("先稳定在 3 车道第 2 道", 2, it.egoLane) }

        // 车道数变 4 + 视觉全瞎：cl 必须保持有值，不能归 0
        // （视觉瞎时车道数要持续 10s 才采纳，所以这里跑 120 帧 = 12s）
        val o = hold(120) {
            frame(navCnt = 4, visCnt = 1, visLeft = 0, visRight = 0, visLeftId = 1, visRightId = 1,
                  decIdx = -1, decStale = true)
        }
        assertEquals("车道数应更新为 4", 4, o.laneCount)
        assertTrue("本车道绝不能归 0（旧逻辑会永久卡在 0），实际 cl=${o.egoLane}", o.egoLane > 0)
        assertTrue("本车道必须在 [1,lc]", o.egoLane in 1..o.laneCount)
    }

    // =====================================================================
    // 输出一份"实测延迟表"，用来直观对比 V1.3.4.5(旧) 与现在(新) 的响应速度
    // =====================================================================
    @Test
    fun test_打印实测延迟对照表() {
        println("\n================ 车道融合 实测延迟对照（10Hz 逐帧）================")
        println(String.format("%-34s %-12s %-12s", "场景", "V1.3.4.5(旧)", "V1.3.4.6(新)"))

        // ① 4车道被识别成2：旧的要等 grow-hold 60s，新的 ~1s
        LaneFusion.reset()
        hold(30) { frame(navCnt = 2, visCnt = 2, visLeft = 1, visRight = 0, visLeftId = 2, visRightId = 1, decIdx = 1) }
        val (sA) = until({ it.laneCount == 4 }, 90.0) {
            frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1)
        }
        println(String.format("%-34s %-12s %-12s", "4车道从2纠正(lc)", "60s(卡死)", "${"%.1f".format(sA)}s"))

        // ② 变道跟手：旧的本车道防抖 1.5s + 跳变压制 4s，新的 0.7s
        LaneFusion.reset()
        hold(30) { frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1) }
        val (sB) = until({ it.egoLane == 3 }, 20.0) {
            frame(navCnt = 4, visCnt = 4, visLeft = 2, visRight = 1, visLeftId = 3, visRightId = 2, decIdx = 2)
        }
        println(String.format("%-34s %-12s %-12s", "变道后位置更新(cl)", "1.5~4s", "${"%.1f".format(sB)}s"))

        // ③ 车道数真的变少
        LaneFusion.reset()
        hold(30) { frame(navCnt = 4, visCnt = 4, visLeft = 1, visRight = 2, visLeftId = 2, visRightId = 3, decIdx = 1) }
        val (sC) = until({ it.laneCount == 3 }, 20.0) {
            frame(navCnt = 3, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1)
        }
        println(String.format("%-34s %-12s %-12s", "车道数真的变少 4→3", "~5s", "${"%.1f".format(sC)}s"))

        // ④ 高德"提前给"：被压住多久才放行
        LaneFusion.reset()
        hold(30) { frame(navCnt = 3, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1) }
        val (sD) = until({ it.laneCount == 4 }, 90.0) {
            frame(navCnt = 4, visCnt = 3, visLeft = 1, visRight = 1, visLeftId = 2, visRightId = 2, decIdx = 1)
        }
        println(String.format("%-34s %-12s %-12s", "高德提前给(需压住再放行)", "60s", "${"%.1f".format(sD)}s"))
        println("==================================================================\n")

        assertTrue("4车道纠正应 <=2s，实测 ${sA}s", sA <= 2.0)
        assertTrue("变道跟手应 <=1.5s，实测 ${sB}s", sB <= 1.5)
        assertTrue("车道数变少应 <=3s，实测 ${sC}s", sC <= 3.0)
        assertTrue("提前给应在 4~8s 之间放行，实测 ${sD}s", sD in 4.0..8.0)
    }

    // =====================================================================
    // 全程不变量：任何输入组合下，输出的 lc / cl 都必须是合法正数且不越界
    // =====================================================================
    @Test
    fun test_随机模糊测试_输出始终合法() {
        var seed = 12345L
        fun rnd(n: Int): Int {
            seed = (seed * 1103515245L + 12345L) and 0x7fffffffL
            return (seed % n).toInt()
        }
        LaneFusion.reset()
        for (i in 0 until 3000) {
            val o = frame(
                navCnt = rnd(7),                 // 0..6 含 0(高德失效)
                visCnt = rnd(7),
                visLeft = rnd(4), visRight = rnd(4),
                visLeftId = rnd(6), visRightId = rnd(6),
                decIdx = rnd(8) - 1,
                naviLaneCnt = rnd(7) - 1
            )
            assertTrue("lc 必须 >=1，实际 ${o.laneCount}", o.laneCount >= 1)
            assertTrue("lc 必须 <=12，实际 ${o.laneCount}", o.laneCount <= LaneFusion.MAX_LANE)
            assertTrue("cl 必须 >=0，实际 ${o.egoLane}", o.egoLane >= 0)
            assertTrue("cl 必须 <= lc，实际 cl=${o.egoLane} lc=${o.laneCount}", o.egoLane <= o.laneCount)
        }
    }
}
