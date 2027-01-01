package com.carrot.amapnavi

import com.carrot.amapnavi.cpv2.AmapRoadCategorySource
import com.carrot.amapnavi.cpv2.NaviV2Bridge
import org.junit.Assert.*
import org.junit.Test

/**
 * 端到端导航控制链路逐条模拟测试（Android 侧）：
 * 覆盖 P0/P1/P2 修复项 + 动态靠边/动态禁超通行效率对比仿真。
 */
class NavControlChainSimulationTest {

    @Test
    fun sim01_rearVrelSignConsistency_fastApproachingBlocked_recedingAllowed() {
        // C3 blindspot.py 约定：后方来车 vrel = v_target - v_ego，正值 = 后车更快正在逼近
        val distM = 25f
        val fastApproachVrelKph = 54 // 后车比本车快 54 km/h (15 m/s) -> TTC = 25 / 15 = 1.67s
        val ttcApproach = ttcSeconds(distM, fastApproachVrelKph)
        assertNotNull("后车快速逼近(+54km/h)必须算出有限 TTC", ttcApproach)
        assertEquals(25f / 15f, ttcApproach!!, 0.05f)
        assertTrue("TTC=${ttcApproach}s 必须小于门限 ${OVERTAKE_REAR_TTC_MIN_S}s 并拦截超车",
            ttcApproach < OVERTAKE_REAR_TTC_MIN_S)

        // 同步核对 lidarTargetRisky 口径完全一致（dM < 0 表示后方）
        val lidarRiskyApproach = lidarTargetRisky(
            dM = -distM, vRelKmh = fastApproachVrelKph, vEgoMs = 25f,
            distTimeS = -10f, vRelTimeS = 3f
        )
        assertTrue("lidarTargetRisky 对后方 +54km/h 来车同样判定危险", lidarRiskyApproach)

        // 后车比本车慢（正在远离，vrel = -36 km/h）-> 无 TTC 威胁
        val recedingVrelKph = -36
        val ttcReceding = ttcSeconds(distM, recedingVrelKph)
        assertNull("后车远离(-36km/h)不应触发 TTC 拦截", ttcReceding)

        println("[SIM-A1] Rear vRel sign PASS: d=25m, +54km/h -> TTC=${"%.2f".format(ttcApproach)}s(BLOCK), -36km/h -> TTC=null(ALLOW), lidarRisky=$lidarRiskyApproach")
    }

    @Test
    fun sim02_dynamicMergeDistance_efficiencyComparisonAcrossRoadScenarios() {
        data class Scenario(
            val name: String,
            val isHighway: Boolean,
            val vKph: Float,
            val lanes: Int,
            val busy: Boolean,
            val fixedOldM: Int,
            val forkM: Int,
            val segMaxM: Int,
        )

        val scenarios = listOf(
            Scenario("高速4车道畅通·差1道下匝道@110km/h", true, 110f, 1, false, 2000, 80, 5000),
            Scenario("高速4车道繁忙·差3道下匝道@110km/h", true, 110f, 3, true, 2000, 80, 5000),
            Scenario("高速拥堵·差2道下匝道@40km/h", true, 40f, 2, true, 2000, 80, 5000),
            Scenario("高速已在目标车道@110km/h", true, 110f, 0, false, 2000, 80, 5000),
            Scenario("城市主干道繁忙·差2道左转@50km/h", false, 50f, 2, true, 500, 30, 1200),
            Scenario("城市慢速畅通·差1道右转@25km/h", false, 25f, 1, false, 500, 30, 1200),
            Scenario("短引导段80%上限保护(总长600m)", true, 100f, 3, true, 2000, 80, 600),
        )

        val results = scenarios.map { sc ->
            val dyn = NavDynamicPolicy.computeDynamicMergeDistM(
                isHighway = sc.isHighway,
                vEgoKph = sc.vKph,
                lanesToCross = sc.lanes,
                sideTrafficBusy = sc.busy,
                userMaxDistM = sc.fixedOldM,
                forkDistM = sc.forkM,
                nTurnDistMaxM = sc.segMaxM,
            )
            val savedM = sc.fixedOldM - dyn
            val savedSec = savedM / (sc.vKph / 3.6f)
            println("[SIM-A2] ${sc.name}: old=${sc.fixedOldM}m -> dyn=${dyn}m (少占慢道 ${savedM}m / ${"%.1f".format(savedSec)}s)")
            sc to dyn
        }

        // 校验物理合理性与单调性：
        val hw1Clear = results[0].second
        val hw3Busy = results[1].second
        val hwJam = results[2].second
        val hwInLane = results[3].second
        val urban2Busy = results[4].second
        val urban1Clear = results[5].second
        val shortSeg = results[6].second

        assertTrue("高速差1道畅通应显著短于固定2000m($hw1Clear)", hw1Clear in 400..650)
        assertTrue("高速差3道繁忙($hw3Busy)必须远大于差1道畅通($hw1Clear)", hw3Busy > hw1Clear + 600)
        assertTrue("高速40km/h拥堵($hwJam)不应2000m提前挤道", hwJam in 380..650)
        assertTrue("已在目标车道($hwInLane)不应提前过早锁死边缘模式", hwInLane < hw1Clear)
        assertTrue("城市50km/h差2道繁忙($urban2Busy)应留足实线前变道余量", urban2Busy in 300..480)
        assertTrue("城市25km/h差1道畅通($urban1Clear)应比固定500m更高效且大于路口实线预留", urban1Clear in 120..220)
        assertEquals("短引导段600m受80%上限保护=480m", 480, shortSeg)
    }

    @Test
    fun sim03_directionAwareJunctionOvertake_highEfficiencyAndZeroConflict() {
        // 场景 A：高速 120km/h，前方 700m 右出高速（动态靠边约 500m）
        //   - 向左超车（背离右出口）：必须拦截，避免刚向左超车又被迫右切 + 防止与 C3 ATC 抢控
        val awayBlock = NavDynamicPolicy.computeJunctionOvertakeBlock(
            nTurnDistM = 700, xTurnInfo = TurnInfo_ForkRight, isHighway = true,
            vEgoKph = 120f, candidateSide = LaneChangeAction.LEFT,
            dynamicMergeDistM = 500, forkDistM = 80
        )
        assertNotNull("右出高速700m处禁止向左超车（背离出口）", awayBlock)

        //   - 向右超车（顺着右出口方向，在硬近区 250m 外）：应放行，顺路切道提升效率
        val towardBlock = NavDynamicPolicy.computeJunctionOvertakeBlock(
            nTurnDistM = 700, xTurnInfo = TurnInfo_ForkRight, isHighway = true,
            vEgoKph = 120f, candidateSide = LaneChangeAction.RIGHT,
            dynamicMergeDistM = 500, forkDistM = 80
        )
        assertNull("右出高速700m处顺着右侧出口方向应放行", towardBlock)

        //   - 距右出口仅 200m（进入硬近区）：左右全部禁超
        val nearRight = NavDynamicPolicy.computeJunctionOvertakeBlock(
            nTurnDistM = 200, xTurnInfo = TurnInfo_ForkRight, isHighway = true,
            vEgoKph = 100f, candidateSide = LaneChangeAction.RIGHT,
            dynamicMergeDistM = 450, forkDistM = 80
        )
        assertNotNull("距右出口200m硬近区必须全面禁超", nearRight)

        // 场景 B：城市 30km/h，前方 350m 左转，旧代码写死 500m 全禁超；新策略顺向向左应放行
        val urbanToward = NavDynamicPolicy.computeJunctionOvertakeBlock(
            nTurnDistM = 350, xTurnInfo = TurnInfo_TurnLeft, isHighway = false,
            vEgoKph = 30f, candidateSide = LaneChangeAction.LEFT,
            dynamicMergeDistM = 180, forkDistM = 30
        )
        assertNull("城市30km/h距左转350m顺向向左应放行（不再被500m写死拦死）", urbanToward)

        println("[SIM-A3] Direction-aware junction overtake PASS: hw700m-away='$awayBlock', hw700m-toward=ALLOW, hw200m='$nearRight', urban350m-toward=ALLOW")
    }

    @Test
    fun sim04_turnTypeAndNaviV2MappingFixes() {
        // AmapUtils 转向码修复：掉头 -> 14，收费站 -> 153，隧道 -> 51，环岛 -> 131/132
        assertEquals(14, convert_tbt_type(8))
        assertEquals(14, convert_tbt_type(9))
        assertEquals(153, convert_tbt_type(14))
        assertEquals(51, convert_tbt_type(16))
        assertEquals(131, convert_tbt_type(12))
        assertEquals(132, convert_tbt_type(13))
        assertEquals(7, convert_tbt_type(4))
        assertEquals(6, convert_tbt_type(5))

        // NaviV2 电子眼码域统一：高德 0->0(固定), 4->7(流动), 5/6->4(区间)
        assertEquals(0, NaviV2Bridge.mapAmapCameraTypeToCpSdi(0))
        assertEquals(7, NaviV2Bridge.mapAmapCameraTypeToCpSdi(4))
        assertEquals(4, NaviV2Bridge.mapAmapCameraTypeToCpSdi(5))
        assertEquals(4, NaviV2Bridge.mapAmapCameraTypeToCpSdi(6))

        // roadType == 10 不再返回 null 导致 lane_current 撤销
        val cat10 = AmapRoadCategorySource(roadType = 10, routeGeneration = 1L, receivedAtMs = 1000L).carrotCategory()
        assertEquals(6, cat10)

        println("[SIM-A4] Turn/Camera/RoadType mapping PASS: uturn=14, toll=153, tunnel=51, cam4->7, roadType10->$cat10")
    }

    @Test
    fun sim05_estimateLanesToCross_usesAmapSuggestedLanesFirst() {
        // 4车道 [直行, 直行, 右转*, 右转*]，自车在最左道(idx=0)，右出匝道 -> 只需跨 2 道进推荐车道 idx=2（不必硬挤到 idx=3）
        val lanes = arrayOf("S", "S", "R*", "R*")
        val neededFrom0 = NavDynamicPolicy.estimateLanesToCross(
            edgeDir = LaneChangeAction.RIGHT,
            leftLaneCnt = 0,
            rightLaneCnt = 3,
            navLaneStrs = lanes,
            navLaneValidCount = 4,
            egoIdxFromLeft = 0,
        )
        assertEquals(2, neededFrom0)

        // 自车已在 idx=2（推荐车道内）-> 需跨 0 道
        val neededFrom2 = NavDynamicPolicy.estimateLanesToCross(
            edgeDir = LaneChangeAction.RIGHT,
            leftLaneCnt = 2,
            rightLaneCnt = 1,
            navLaneStrs = lanes,
            navLaneValidCount = 4,
            egoIdxFromLeft = 2,
        )
        assertEquals(0, neededFrom2)

        println("[SIM-A5] Suggested-lane cross count PASS: ego=0 -> $neededFrom0 lanes, ego=2 -> $neededFrom2 lanes")
    }

    @Test
    fun sim06_ipInputValidator_rejectsTyposAndAcceptsValidIpv4() {
        // 合法地址（含首尾空白自动清理）
        val ok1 = IpInputValidator.validate("192.168.0.139")
        assertTrue(ok1.valid)
        assertEquals("192.168.0.139", ok1.normalizedIp)

        val ok2 = IpInputValidator.validate("  192.168.11.221  ")
        assertTrue(ok2.valid)
        assertEquals("192.168.11.221", ok2.normalizedIp)

        // 车友典型误输入：连续点、中间空格、中文句号、带端口/协议、段数不对、超 255、广播地址
        val badCases = listOf(
            "192.168..0.139" to "连续小数点",
            "192.168. 0.139" to "空格",
            "192。168.0.139" to "中文标点",
            "http://192.168.1.11" to "纯 IPv4",
            "192.168.1.11:7000" to "纯 IPv4",
            "192.168.1" to "4 段",
            "192.168.1.256" to "超出范围",
            "0.0.0.0" to "无效的主机",
            "255.255.255.255" to "无效的主机",
            "" to "请输入",
        )
        for ((input, expectedKey) in badCases) {
            val res = IpInputValidator.validate(input)
            assertFalse("应拦截非法 IP: '$input'", res.valid)
            assertTrue("错误提示应包含 '$expectedKey'，实际 '${res.errorMessage}'",
                res.errorMessage.contains(expectedKey))
        }
        println("[SIM-A6] IpInputValidator PASS: 2 valid normalized, ${badCases.size} typo cases rejected with clear popup reasons")
    }

    @Test
    fun sim07_naviV2Bridge_defaultModeIsAuto() {
        assertEquals(NaviV2Bridge.MODE_AUTO, NaviV2Bridge.configuredMode)
        assertTrue(NaviV2Bridge.statusLabel().contains("自动识别"))
        println("[SIM-A7] NaviV2Bridge default mode PASS: configuredMode=${NaviV2Bridge.configuredMode}, label='${NaviV2Bridge.statusLabel()}'")
    }
}
