package com.carrot.amapnavi

/* =========================================================================
 * 车道融合内核（V1.3.4.6 重构）
 *
 * 为什么抽出来：
 *   车道数(lc) 与本车道(cl) 的解算原来埋在 OvertakeWebServer 里，1000 多行、
 *   依赖 Android/JSON，根本没法脱离真机验证。用户实测反馈
 *     "4 车道硬是识别成 2 车道，很久才反应过来"
 *     "都变了道好久了还在那条道上"
 *   这类问题只有拿数据反复跑才能调准。所以这里把它抽成**纯 Kotlin**(不依赖
 *   Android/JSON，时间由入参注入)，从而可以在 JVM 上用单元测试逐帧验证
 *   (见 app/src/test/.../LaneFusionTest.kt)。OvertakeWebServer 只负责取数+下发。
 *
 * 设计前提（用户明确）：
 *   ① 高德给的车道"总数"是准的（地图事实），只是会**提前给**下一段路的车道数；
 *   ② 视觉/激光看到的是"此刻真实有几条道"，但会漏检（偏小）也会误检路沿绿化带（偏大）；
 *   ③ 决策侧(decideLaneWithAction)用"视觉车道ID + 视野饱和判据"算本车道，比纯计数投影更准。
 *
 * 由此得到三条铁律：
 *   A. 视觉**可以单方面把总数抬高**（它真的看到了更多条）→ 治"高德滞后/失效时被卡在 2"；
 *   B. 视觉**只有在画面完整且未饱和时**才能否决"变大"（否则漏检会把正确总数冻死）→ 治"提前给"；
 *   C. 压制必须有上限（5s），超时无条件释放 → 治"很久才反应过来"。
 * ========================================================================= */
object LaneFusion {

    const val MAX_LANE = 12

    // ---------------- 防抖 / 时限常量（ms）----------------
    /** 有高德数据时的车道数确认窗口 */
    const val LANE_CNT_STABLE_MS = 1500L
    /** 高德失效、只能靠视觉时的确认窗口（视觉更容易漏检，稍长） */
    const val LANE_CNT_STABLE_MS_NO_NAV = 2500L
    /** 高德失效期间，车道数冻结为最近一次有效值的最大保持时长。
     *  原 30s 太长：上一条路是 2 道、高德短暂不给数时会被冻在 2 整整半分钟。 */
    const val NAV_CNT_FREEZE_MS = 8000L
    /** "车道数变大但视觉不背书"的最长压制时长，超时释放。
     *  原 60s 就是用户说的"很久才反应过来"，压到 5s。 */
    const val NAV_GROW_HOLD_MAX_MS = 5000L
    /** 车道数刚采纳过新值后，这段时间内再变更需要更长的确认窗口（防来回跳） */
    const val LANE_CNT_FLAP_GUARD_MS = 4000L
    const val LANE_CNT_FLAP_WINDOW_MS = 2500L
    /** 车道总数变化后，允许本车道"重投影"发生跳变的宽限期 */
    const val LANE_CNT_CHANGED_GRACE_MS = 2500L
    /** 本车道防抖窗口（原 1.5s，变道后要跟得上，压到 0.7s） */
    const val EGO_LANE_STABLE_MS = 700L
    /** 本车道"跳 2 格以上"持续这么久还这样，就接受现实（真变了） */
    const val EGO_LANE_JUMP_ACCEPT_MS = 2000L
    /** 决策侧本车道索引的有效期：超过这个时间没刷新说明决策没在跑 */
    const val DECISION_EGO_IDX_MAX_AGE_MS = 3000L
    /**
     * 【V1.3.4.7 实测新增】视觉"全瞎"(只看到自己这一条、左右都没有相邻车道)时，
     * 车道数若要变化，需要连续这么久才采纳。
     * 实测(2026-09-30 第二程)：视觉瞎的时候高德会瞬时丢数(nav_cnt=0)或"提前给"下一段的
     * 车道数，0.75~1.5s 的常规窗口根本挡不住 —— lc 在 1/3/5 之间乱跳(真值一直是 2/4)。
     * 视觉瞎 = 没有第二证据源，那就只能靠"持续很久"来证明变化是真的。
     */
    const val LANE_CNT_STABLE_MS_BLIND = 10_000L
    /** 车道数"变小"的确认窗口放大系数：视觉漏检只会让总数变小，所以变小要更谨慎 */
    const val SHRINK_FACTOR = 1.5f

    // ---------------- 输入 / 输出 ----------------
    /** 每帧输入。时间由外部注入(nowMs)，测试才能确定性地逐帧推进。 */
    data class In(
        val nowMs: Long,
        /** 高德有效车道数（laneStrArray 里必须有真实方向字符），0 = 无效 */
        val navCnt: Int,
        /** NavRuntimeState.navi_lane_cnt（含网页手动锁定），<=0 无效 */
        val naviLaneCnt: Int,
        val visCnt: Int,
        val visLeft: Int,
        val visRight: Int,
        /** 视觉车道ID：从左数第几条（1-based） */
        val visLeftId: Int,
        /** 视觉车道ID：从右数第几条（1-based） */
        val visRightId: Int,
        /**
         * 高德车道数组**开头**连续的禁行(X)车道数。
         * 【V1.3.4.7 实测关键】视觉不把应急车道/硬路肩算作车道，所以它的"车道ID"是
         * 站在"可通行车道"这个坐标系里的，跟高德的"全车道"坐标系差一个偏移。
         * 实测 15:20：高德 ['X','S','S','S','X'] 共 5 条、真值在第 2 条，
         * 视觉却报"左0 右1"(leftId=1) —— 因为左边那条是 X 应急车道，视觉不数。
         * 于是 高德索引 = 开头X条数 + (leftId - 1)。
         */
        val navLeadingX: Int = 0,
        /** 高德车道数组**结尾**连续的禁行(X)车道数（从右换算时对称使用） */
        val navTrailingX: Int = 0,
        /** 决策侧算出的本车道索引（0-based、从左），-1 = 本帧没有 */
        val decIdx: Int,
        val decIdxTs: Long,
        /** 网页手动锁定车道数，null = 不锁定 */
        val manualCnt: Int? = null
    )

    data class Out(
        /** 最终车道总数（已防抖） */
        val laneCount: Int,
        /** 未防抖的车道总数候选 */
        val rawLaneCount: Int,
        /** 最终本车道（1-based、从左），0 = 未知 */
        val egoLane: Int,
        /** 未防抖的本车道 */
        val rawEgoLane: Int,
        /** 视觉投影算法算出的本车道（对照用） */
        val projLane: Int,
        /** 决策侧算出的本车道（1-based），0 = 本帧没采用 */
        val decLane: Int,
        /** 本车道来源：决策侧 / 视觉投影 / 未知 */
        val egoSrc: String,
        /** 由视觉车道ID反推的"总共至少几条" */
        val visLower: Int,
        /** 本车道投影所用的参考总数 */
        val refTotal: Int,
        /** 诊断：本帧是否被"视觉不背书"压住 */
        val growHold: Boolean,
        /** 诊断：压制是否已超时释放 */
        val growHoldExpired: Boolean,
        /** 诊断：本帧"跳 2 格以上"是否被合理性验证压住 */
        val jumpBlocked: Boolean,
        /** 本帧车道总数是否发生了变化 */
        val laneCntChanged: Boolean
    )

    // ---------------- 内部状态 ----------------
    private var lastValidNavCnt: Int = 0
    private var lastValidNavCntTs: Long = 0L
    private var laneCntGrowHoldSince: Long = 0L
    private var laneCntLastChangeTs: Long = 0L
    private var laneCntStable: Int = 0
    private var laneCntPending: Int = 0
    private var laneCntPendingSince: Long = 0L
    private var egoLaneStable: Int = 0
    private var egoLanePending: Int = 0
    private var egoLanePendingSince: Long = 0L
    private var egoLaneJumpSince: Long = 0L
    private var egoLaneJumpBlocked: Boolean = false

    /** 仅供测试：清空所有内部状态 */
    @Synchronized
    fun reset() {
        lastValidNavCnt = 0
        lastValidNavCntTs = 0L
        laneCntGrowHoldSince = 0L
        laneCntLastChangeTs = 0L
        laneCntStable = 0
        laneCntPending = 0
        laneCntPendingSince = 0L
        egoLaneStable = 0
        egoLanePending = 0
        egoLanePendingSince = 0L
        egoLaneJumpSince = 0L
        egoLaneJumpBlocked = false
    }

    @Synchronized
    fun update(i: In): Out {
        val now = i.nowMs

        val visL = (i.visLeftId - 1).coerceAtLeast(0)      // 视觉看到的左侧车道数
        val visR = (i.visRightId - 1).coerceAtLeast(0)      // 视觉看到的右侧车道数
        val visLeftCnt = i.visLeft.coerceAtLeast(0)
        val visRightCnt = i.visRight.coerceAtLeast(0)
        val visMaxNow = maxOf(i.visCnt.coerceAtLeast(0), visLeftCnt + 1 + visRightCnt)

        // 视觉是否"看清了整条路"：两侧都看到相邻车道、且都没到视野上限(左右各最多 2 条)。
        // 只有此时它自报的总数才是完整的，才有资格去否决高德。
        val visSaturated = visL >= 2 || visR >= 2
        val visFullPicture = visL > 0 && visR > 0 && !visSaturated
        // 【V1.3.4.7 实测新增】视觉"全瞎"：只看到自己这一条(visCnt<=1)且左右都没有相邻车道。
        // 实测整趟路大量出现 vis=1/0/0 —— 这种帧里视觉既不能背书也不能否决，
        // 唯一能做的是冻结(或要求变化持续很久)。
        val visBlind = i.visCnt <= 1 && visL == 0 && visR == 0

        // 【铁律 A】由视觉车道ID反推的"总共至少有几条"硬下界。
        // 视觉报的是"从左数第 leftId 条 / 从右数第 rightId 条"，两者都真实存在 →
        // 总数必然 >= leftId + rightId - 1。它只会因"多检"偏大，绝不会因"漏检"偏小。
        val visLower = if (i.visLeftId > 0 && i.visRightId > 0)
            (i.visLeftId + i.visRightId - 1).coerceAtMost(MAX_LANE) else 0

        // ---------------- 1) 车道总数候选 ----------------
        val rawLaneCount: Int
        val laneCount: Int
        var growHold = false
        var growHoldExpired = false
        var changedNow = false

        if (i.manualCnt != null) {
            // 网页手动锁定：立即生效，不走防抖
            val v = i.manualCnt.coerceIn(1, MAX_LANE)
            laneCntStable = v
            laneCntPending = v
            laneCntPendingSince = now
            laneCntLastChangeTs = now
            resetEgoLaneDebounce(now, v)
            rawLaneCount = v
            laneCount = v
        } else {
            if (i.navCnt > 0) {
                lastValidNavCnt = i.navCnt
                lastValidNavCntTs = now
            }
            val navCntFresh = lastValidNavCnt > 0 && now - lastValidNavCntTs <= NAV_CNT_FREEZE_MS
            val visCnt = i.visCnt.coerceAtLeast(0)
            // 【V1.3.4.7 实测修复】高德丢数(nav_cnt=0)时不要再回退到视觉。
            // 实测 15:13:09 高德 nav_cnt=0 + 视觉报"共1条" → lc 直接塌到 1(真值 2)。
            // 视觉只有在"真的看到了相邻车道"时才算有证据；否则一律冻结为上一次稳定值。
            val visHasEvidence = !visBlind && (visL > 0 || visR > 0)
            val frozenCnt = when {
                navCntFresh && visHasEvidence -> maxOf(lastValidNavCnt, visCnt)
                navCntFresh -> lastValidNavCnt                 // 高德记忆有效 → 冻结
                visHasEvidence -> visCnt                       // 高德也失效，只能听视觉
                laneCntStable > 0 -> laneCntStable             // 两边都瞎 → 冻结
                else -> 3
            }
            val fallbackCnt = if (laneCntStable > 0) laneCntStable else 3
            var cand = (
                    i.navCnt.takeIf { it > 0 }                 // 高德车道数组（有效时最可靠）
                            ?: frozenCnt.takeIf { it > 0 }     // 失效期间：最近可信值与视觉取大
                            ?: i.naviLaneCnt.takeIf { it > 0 }
                            ?: fallbackCnt
                    ).coerceAtLeast(1).coerceAtMost(MAX_LANE)

            // 【铁律 A 落地】视觉看到的比候选多 → 高德滞后/失效，采纳视觉下界。
            // 这正是用户反馈的"明明 4 车道硬是识别成 2 车道"的解药。
            val visRaise = visLower > cand
            if (visRaise) cand = visLower

            // 【决策侧也能抬高】决策侧算出的本车道已经超出候选总数 → 总数一定偏小。
            val decFresh0 = i.decIdx >= 0 && now - i.decIdxTs <= DECISION_EGO_IDX_MAX_AGE_MS
            val decRaise = decFresh0 && i.decIdx + 1 > cand
            if (decRaise) cand = (i.decIdx + 1).coerceAtMost(MAX_LANE)

            // 【铁律 B+C】变大需要视觉背书，但只在视觉"画面完整"时才允许它否决，
            // 且压制最多 NAV_GROW_HOLD_MAX_MS(5s)，超时无条件释放。
            val rawGrowBlock = laneCntStable > 0 && cand > laneCntStable &&
                    !visRaise && !decRaise && visFullPicture && visMaxNow < cand
            growHoldExpired = laneCntGrowHoldSince > 0 &&
                    now - laneCntGrowHoldSince > NAV_GROW_HOLD_MAX_MS
            growHold = rawGrowBlock && !growHoldExpired
            if (rawGrowBlock) {
                if (laneCntGrowHoldSince == 0L) laneCntGrowHoldSince = now
            } else {
                laneCntGrowHoldSince = 0L
            }
            if (growHold) cand = laneCntStable

            rawLaneCount = cand
            val navAgree = i.navCnt > 0 && cand == i.navCnt &&
                    (!visFullPicture || visMaxNow >= cand)
            // 多源一致 → 快速通道：确认窗口减半，保证真实变化能立刻算出来。
            // 【V1.3.4.7】视觉瞎时不存在"多源一致"，禁止走快速通道。
            val agreed = !visBlind && (navAgree || visRaise || decRaise)
            val window = when {
                visBlind -> LANE_CNT_STABLE_MS_BLIND
                i.navCnt > 0 -> LANE_CNT_STABLE_MS
                else -> LANE_CNT_STABLE_MS_NO_NAV
            }
            val before = laneCntStable
            laneCount = stableLaneCount(cand, window, agreed, now)
            changedNow = laneCount != before
        }

        // ---------------- 2) 本车道 ----------------
        val decFresh = i.decIdx >= 0 && now - i.decIdxTs <= DECISION_EGO_IDX_MAX_AGE_MS
        val refTotal = when {
            i.navCnt > 0 -> laneCount
            lastValidNavCnt > 0 -> lastValidNavCnt
            else -> laneCount
        }
        val projLane = resolveEgoLane(refTotal, visLeftCnt, visRightCnt, visLeftCnt + 1 + visRightCnt)
            .let { if (it > 0) it.coerceAtMost(MAX_LANE) else it }
        // 上限：车道总数可能还没跟上(防抖中)，用"视觉下界 / 决策侧位置"兜底，
        // 否则变道到外侧车道时新位置会被 coerce 掉，表现为"变道了好久还在原车道"。
        val upper = maxOf(laneCount, visLower, if (decFresh) i.decIdx + 1 else 0)
            .coerceAtLeast(1)
        // 【V1.3.4.7 实测重大修复】决策侧那套"视觉车道ID + 视野饱和判据"其实只依赖
        // visLeftId / visRightId / 总数三个量，完全可以在这里直接算出来 ——
        // 不必依赖 decideLaneWithAction 有没有真的跑起来。
        // 实测(2026-09-30 第二程)：整整 105 次采样 cl_dec 全是 0、cl_src 从没出现"决策侧"，
        // 说明那套算法在函数里早退了(导航/开关等前置条件不满足)，HMI 一直在用次优的视觉投影。
        // 这里把同样的公式内置，保证任何时候都能用上更准的那套。
        val leadX = i.navLeadingX.coerceAtLeast(0)
        val trailX = i.navTrailingX.coerceAtLeast(0)
        val total = laneCount
        val idIdx = if (!visBlind && i.visLeftId >= 1 && i.visRightId >= 1 && total > 0) {
            // 视觉的 leftId/rightId 是"可通行车道"坐标 → 加上两端 X 条数换算到高德全车道坐标
            val byLeftId = leadX + (i.visLeftId - 1)              // 从左数：未饱和 → 左可信
            val byRightId = total - trailX - i.visRightId          // 从右数：左侧饱和 → 右可信
            when {
                visL < 2 -> byLeftId
                visR < 2 -> byRightId
                else -> byLeftId                                   // 两侧都饱和 → 固定用左
            }.coerceIn(0, total - 1)
        } else -1
        val curLaneRaw = when {
            decFresh -> (i.decIdx + 1).coerceIn(1, upper)
            idIdx >= 0 -> (idIdx + 1).coerceIn(1, upper)
            projLane > 0 -> projLane.coerceAtMost(upper)
            else -> 0
        }
        val curLane = stableEgoLane(
            sanityEgoLane(curLaneRaw, projLane, decFresh || idIdx >= 0, now), now
        )
        val egoOut = if (curLane > 0) curLane.coerceIn(1, laneCount) else 0

        return Out(
            laneCount = laneCount,
            rawLaneCount = rawLaneCount,
            egoLane = egoOut,
            rawEgoLane = curLaneRaw,
            projLane = projLane,
            decLane = if (decFresh) i.decIdx + 1 else 0,
            egoSrc = when {
                decFresh -> "决策侧"
                idIdx >= 0 -> "车道ID"
                projLane > 0 -> "视觉投影"
                else -> "未知"
            },
            visLower = visLower,
            refTotal = refTotal,
            growHold = growHold,
            growHoldExpired = growHoldExpired,
            jumpBlocked = egoLaneJumpBlocked,
            laneCntChanged = changedNow
        )
    }

    // ---------------- 车道数防抖 ----------------
    @Synchronized
    private fun stableLaneCount(raw: Int, window: Long, agreed: Boolean, now: Long): Int {
        val baseWindow = if (agreed) maxOf(window / 2, 600L) else window
        val effWindow = when {
            // 变小要更谨慎：视觉漏检只会让总数变小
            laneCntStable > 0 && raw < laneCntStable -> (baseWindow * SHRINK_FACTOR).toLong()
            // 刚变过又要变 —— 一条路不会频繁增减车道，压住来回抖
            laneCntStable > 0 && now - laneCntLastChangeTs < LANE_CNT_FLAP_GUARD_MS ->
                maxOf(baseWindow, LANE_CNT_FLAP_WINDOW_MS)
            else -> baseWindow
        }
        if (laneCntStable <= 0) {
            laneCntStable = raw
            laneCntPending = raw
            laneCntPendingSince = now
            laneCntLastChangeTs = now
            return raw
        }
        if (raw == laneCntStable) {
            laneCntPending = raw
            laneCntPendingSince = now
            return raw
        }
        if (raw != laneCntPending) {
            laneCntPending = raw
            laneCntPendingSince = now
            return laneCntStable
        }
        if (now - laneCntPendingSince >= effWindow) {
            laneCntStable = raw
            laneCntPendingSince = now
            laneCntLastChangeTs = now
            resetEgoLaneDebounce(now, raw) // 总数变了，本车道的投影基准失效，重新收敛
            return raw
        }
        return laneCntStable
    }

    // ---------------- 本车道防抖 ----------------
    @Synchronized
    private fun stableEgoLane(raw: Int, now: Long): Int {
        if (raw <= 0) return egoLaneStable       // 视觉无效：保持上一次稳定值
        if (egoLaneStable <= 0) {
            egoLaneStable = raw
            egoLanePending = raw
            egoLanePendingSince = now
            return raw
        }
        if (raw == egoLaneStable) {
            egoLanePending = raw
            egoLanePendingSince = now
            return raw
        }
        if (raw != egoLanePending) {
            egoLanePending = raw
            egoLanePendingSince = now
            return egoLaneStable
        }
        if (now - egoLanePendingSince >= EGO_LANE_STABLE_MS) {
            egoLaneStable = raw
            egoLanePendingSince = now
            return raw
        }
        return egoLaneStable
    }

    /**
     * 车道总数变化时，本车道的投影基准失效，需要重新收敛。
     * 【V1.3.4.7 实测修复】原来这里把 egoLaneStable 直接清成 0，结果紧接着几帧视觉
     * 恰好全瞎给不出新值 → cl 就永久归 0，界面把车画丢
     * (实测 15:28:11 真值 0001，lc=4 而 cl=0)。
     * 改成：保留上一次位置(按新总数夹一下)，只清待确认计时 —— 新数据来了自然会覆盖它，
     * 没新数据时至少还有个合理位置，总比 0 强。
     */
    private fun resetEgoLaneDebounce(now: Long, newTotal: Int = 0) {
        if (egoLaneStable > 0 && newTotal > 0) {
            egoLaneStable = egoLaneStable.coerceAtMost(newTotal)
        } else if (egoLaneStable > 0) {
            // 新总数未知：保留原值
        } else {
            egoLaneStable = 0
        }
        egoLanePending = 0
        egoLanePendingSince = now
        egoLaneJumpSince = 0L
    }

    /**
     * 本车道"合理性验证"：车不会无缘无故一次跳 2 条道。
     *   · ±0/±1 → 正常(变一次道就是挪一格)，放行
     *   · ≥2    → 压住；但四种"正当理由"仍然放行，保证不误伤真实变化：
     *       1) 车道总数刚变过(宽限 2.5s)：总数变了位置本来就该重投影
     *       2) 两套独立算法(决策侧 与 视觉投影)算出同一个值
     *       3) 决策侧正在正常输出 —— 它是权威源，变道就要跟得上(用户实测反馈)
     *       4) 这个新位置已持续 2s：接受现实
     */
    @Synchronized
    private fun sanityEgoLane(raw: Int, proj: Int, decFresh: Boolean, now: Long): Int {
        if (raw <= 0) {
            egoLaneJumpBlocked = false
            return raw
        }
        val prev = egoLaneStable
        if (prev <= 0) {
            egoLaneJumpBlocked = false
            return raw
        }
        if (kotlin.math.abs(raw - prev) <= 1) {
            egoLaneJumpSince = 0L
            egoLaneJumpBlocked = false
            return raw
        }
        val lcJustChanged = laneCntLastChangeTs > 0 &&
                now - laneCntLastChangeTs <= LANE_CNT_CHANGED_GRACE_MS
        val twoSourcesAgree = proj > 0 && proj == raw
        val persistedLong = egoLaneJumpSince > 0 &&
                now - egoLaneJumpSince >= EGO_LANE_JUMP_ACCEPT_MS
        if (lcJustChanged || twoSourcesAgree || persistedLong || decFresh) {
            egoLaneJumpSince = 0L
            egoLaneJumpBlocked = false
            return raw
        }
        if (egoLaneJumpSince == 0L) egoLaneJumpSince = now
        egoLaneJumpBlocked = true
        return prev
    }

    /**
     * 本车道（从左数第几条，1-based）视觉投影解算：用高德车道总数校准视觉的左右计数。
     *
     * 视觉只报"左边几条 / 右边几条"，但它经常数错：
     *   · 多检：把中央分隔带或对向车道当成一条道 → 本车道整体右偏
     *   · 漏检：远端车道没看到 → 总数偏少
     * 而高德给的是地图事实，总数可信度更高。
     *
     * 策略（以 navTotal 为基准做投影）：
     *   1) 自洽 left+1+right == navTotal → 直接用 left+1
     *   2) 多检 > navTotal → 优先保留右侧（右侧含应急车道与路沿，视觉对右侧更稳），
     *      左侧按总数反推；若左侧被推成负数，改为保留左侧、裁右侧
     *   3) 漏检 < navTotal → 缺的补到左侧（视觉最容易漏左侧远端），本车道仍是 left+1+miss
     *   4) 视觉完全无效 → 返回 0
     *
     * 代入真值验算：navTotal=4, left=2, right=2(共5) → 多检 → 新left=4-2-1=1 → cl=2 ✓
     */
    private fun resolveEgoLane(navTotal: Int, visLeft: Int, visRight: Int, visTotal: Int): Int {
        if (navTotal <= 0) return 0
        if (visLeft <= 0 && visRight <= 0) return 0
        if (visTotal == navTotal) return (visLeft + 1).coerceIn(1, navTotal)
        if (visTotal > navTotal) {
            val left = navTotal - visRight - 1
            if (left >= 0) return (left + 1).coerceIn(1, navTotal)
            return (visLeft + 1).coerceIn(1, navTotal)
        }
        // 漏检：左侧一条都没检到却总数不够 → 漏掉的几乎必然在左侧
        val miss = navTotal - visTotal
        if (visLeft == 0 && miss > 0) return (visLeft + 1 + miss).coerceIn(1, navTotal)
        return (visLeft + 1).coerceIn(1, navTotal)
    }
}
