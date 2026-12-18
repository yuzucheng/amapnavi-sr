package com.carrot.amapnavi

/**
 * 车道线置信度滑动窗口记忆 —— 纯 Kotlin，时间由入参注入，可在 JVM 上单元测试。
 *
 * ============================ 为什么要这个东西 ============================
 * 2026-09-30 第三程路测，用 SSH 直连 OP 订阅 modelV2，做了 38 分钟 / 4562 帧实车采样，
 * 得到四条车道线（顺序与 modelV2.laneLineProbs 一致）的置信度分布：
 *
 *   索引 0  最外侧左线   中位数 0.263   >=0.5 的帧仅 20.3%
 *   索引 1  本车道左线   中位数 0.901   >=0.5 的帧 88.6%
 *   索引 2  本车道右线   中位数 0.854   >=0.5 的帧 82.7%
 *   索引 3  最外侧右线   中位数 0.189   >=0.5 的帧仅 19.7%
 *
 * 同期 modelV2.frameDropPerc 平均 0.00% —— 模型没有任何问题。
 *
 * 问题出在：OP 把索引 0 / 3 这两个"天然就低"的值当成 l_lane_prob / r_lane_prob 下发给
 * App，而 App 侧原先拿它跟 0.5 做硬比较（低于 0.5 就把车道宽度记成 0，等于判定
 * "旁边没有车道"）。结果旁边明明有道，只要这一帧外侧线置信度掉下去就被判没了 ——
 * 实测 OP 侧 47.6%、App 侧 53.1% 的时间处于"两边都没有车道"的状态。
 *
 * 那两条线位于画面最边缘、距离最远、常被前车和护栏遮挡，置信度低是视觉任务的固有
 * 特性，不是故障。所以正确做法不是继续调阈值，而是**别用瞬时值做判定**改成问
 * "最近一段时间里，到底有没有看见过它"。
 *
 * 实测收益（同源数据换算）：
 *   瞬时判定   全瞎 47.6%
 *   窗口 10s   全瞎 33.3%
 *   窗口 20s   全瞎 25.1%
 *   窗口 30s   全瞎 19.2%   <-- 取这个值
 *   窗口 60s   全瞎  8.9%
 * 30s 是权衡：再长会"赖着不走"（车道已经变少了还以为有），30s 在城市道路约一个路口尺度。
 */
object LaneProbWindow {

    // 与 modelV2.laneLineProbs 的下标一一对应
    const val IDX_L_OUTER = 0   // 最外侧左线
    const val IDX_L_EGO = 1     // 本车道左线
    const val IDX_R_EGO = 2     // 本车道右线
    const val IDX_R_OUTER = 3   // 最外侧右线

    /** 窗口长度：30 秒，理由见类注释 */
    const val WINDOW_MS = 30_000L

    /** 判定"外侧线确实存在"的阈值。实测中位数 0.26 / 0.19，故取 0.25 而非 0.5 */
    const val OUTER_SEEN_MIN = 0.25f

    /** 本车道线仍要求 0.5：实测中位数 0.90 / 0.85，这条本来就该严格 */
    const val EGO_LINE_MIN = 0.5f

    /** 缓冲上限，防止极端帧率下无限增长（30s @ 100Hz = 3000 条，留余量） */
    private const val MAX_SAMPLES = 4096

    private class Sample(val t: Long, val p: FloatArray)

    private val buf = ArrayDeque<Sample>()

    /**
     * 记录一帧。四个概率顺序必须是 [最外侧左, 本道左, 本道右, 最外侧右]。
     * 时间由调用方注入（便于单测）；调用方若没有现成时间戳，传 System.currentTimeMillis()。
     */
    fun push(nowMs: Long, p0: Float, p1: Float, p2: Float, p3: Float) {
        buf.addLast(Sample(nowMs, floatArrayOf(p0, p1, p2, p3)))
        val cutoff = nowMs - WINDOW_MS
        while (buf.isNotEmpty() && buf.first().t < cutoff) buf.removeFirst()
        while (buf.size > MAX_SAMPLES) buf.removeFirst()
    }

    /** 窗口内某个索引的最大置信度；窗口为空时返回 0（等价于"没看见"） */
    fun maxOf(idx: Int): Float {
        if (idx !in 0..3) return 0f
        var m = 0f
        for (s in buf) if (s.p[idx] > m) m = s.p[idx]
        return m
    }

    /** 窗口内是否"曾经看见"外侧线（左边 idx=0 / 右边 idx=3） */
    fun outerSeen(side: Int): Boolean = maxOf(if (side < 0) IDX_L_OUTER else IDX_R_OUTER) >= OUTER_SEEN_MIN

    /** 当前样本数，单测/诊断用 */
    fun size(): Int = buf.size

    fun reset() = buf.clear()
}
