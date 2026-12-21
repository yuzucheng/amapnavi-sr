package com.carrot.amapnavi

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class SrLaneStabilizerTest {

    @Before
    fun setUp() {
        SrLaneStabilizer.reset()
    }

    private fun baseInput(
        t: Long,
        navCnt: Int = 0,
        yL1: Float? = -1.78f,
        yR1: Float? = 1.78f,
        p0: Float = 0.7f,
        p3: Float = 0.7f,
        yEdgeL: Float? = -5.3f,
        yEdgeR: Float? = 5.3f,
        edgeStdL: Float = 0.7f,
        edgeStdR: Float = 0.7f,
        lcState: String = "off",
        lcDir: String = "none",
        neighbors: List<SrLaneStabilizer.NeighborCar> = emptyList(),
    ) = SrLaneStabilizer.Input(
        nowMs = t,
        navCnt = navCnt,
        navEgoIdxHint = null,
        isHighway = true,
        vEgoKph = 90f,
        yL1 = yL1,
        yR1 = yR1,
        p0 = p0,
        p3 = p3,
        yEdgeL = yEdgeL,
        yEdgeR = yEdgeR,
        edgeStdL = edgeStdL,
        edgeStdR = edgeStdR,
        laneChangeState = lcState,
        laneChangeDir = lcDir,
        neighbors = neighbors,
    )

    @Test
    fun ignoresBriefVisionGlitchesAndKeepsLaneLocked() {
        // 稳定 3 车道居中
        SrLaneStabilizer.update(baseInput(0))
        var out = SrLaneStabilizer.update(baseInput(2000))
        assertEquals(3, out.laneCount)
        assertEquals(1, out.egoLaneIdx)

        // 突然 2.5 秒阴影导致右侧车道线与路沿消失 -> 不应跳变
        for (dt in 2200L..4500L step 200L) {
            out = SrLaneStabilizer.update(baseInput(dt, p3 = 0.05f, yEdgeR = 2.0f, edgeStdR = 0.9f))
        }
        assertEquals(3, out.laneCount)
        assertEquals(1, out.egoLaneIdx)
    }

    @Test
    fun truckOcclusionPreventsFalseLaneDrop() {
        SrLaneStabilizer.update(baseInput(0))
        SrLaneStabilizer.update(baseInput(2000))

        // 右侧大货车并行 8 秒遮挡右路沿 -> 即使超过 5 秒，仍受邻车遮挡免疫保护，绝不减道
        var out = SrLaneStabilizer.update(baseInput(2000))
        val rightTruck = listOf(SrLaneStabilizer.NeighborCar(xRight = 3.4f, zM = 6f, vKph = 82f))
        for (dt in 2500L..10500L step 500L) {
            out = SrLaneStabilizer.update(
                baseInput(dt, p3 = 0.05f, yEdgeR = 2.1f, edgeStdR = 0.6f, neighbors = rightTruck)
            )
        }
        assertEquals(3, out.laneCount)
        assertEquals(1, out.egoLaneIdx)
    }

    @Test
    fun neighborCarProvesHiddenAdjacentLane() {
        // 起步时视觉只看到 2 车道（右侧贴边）
        SrLaneStabilizer.update(baseInput(0, p3 = 0.1f, yEdgeR = 1.9f, edgeStdR = 0.6f))
        var out = SrLaneStabilizer.update(baseInput(600, p3 = 0.1f, yEdgeR = 1.9f, edgeStdR = 0.6f))
        assertEquals(2, out.laneCount)

        // 右侧 3.5m 出现同向车持续 1.2s -> 邻车实证右侧必有车道，迅速扩成 3 车道
        val rightCar = listOf(SrLaneStabilizer.NeighborCar(xRight = 3.5f, zM = 14f, vKph = 85f))
        SrLaneStabilizer.update(baseInput(2500, p3 = 0.1f, yEdgeR = 2.0f, neighbors = rightCar))
        out = SrLaneStabilizer.update(baseInput(3700, p3 = 0.1f, yEdgeR = 2.0f, neighbors = rightCar))
        assertEquals(3, out.laneCount)
    }

    @Test
    fun detectsTrueZeroCrossingLaneChangeAndLocksBetweenChanges() {
        SrLaneStabilizer.update(baseInput(0))
        var out = SrLaneStabilizer.update(baseInput(2000))
        assertEquals(1, out.egoLaneIdx)

        // 向左变道：本车道中心从 0 移向右侧 +1.4m，随后跨过左线突变到新车道 -1.4m
        SrLaneStabilizer.update(baseInput(2500, yL1 = -0.35f, yR1 = 3.15f)) // dCenter = +1.40
        out = SrLaneStabilizer.update(baseInput(2800, yL1 = -3.15f, yR1 = 0.35f)) // dCenter = -1.40 -> jump = -2.80
        assertEquals(0, out.egoLaneIdx)
        assertEquals(3, out.laneCount)

        // 向右变道回中间车道：dCenter 从 -1.40 移回 +1.40
        SrLaneStabilizer.update(baseInput(5000, yL1 = -3.15f, yR1 = 0.35f))
        out = SrLaneStabilizer.update(baseInput(5300, yL1 = -0.35f, yR1 = 3.15f)) // jump = +2.80
        assertEquals(1, out.egoLaneIdx)
    }

    @Test
    fun amapNavLaneCountOverridesNoisyVision() {
        SrLaneStabilizer.update(baseInput(0, navCnt = 4))
        val out = SrLaneStabilizer.update(baseInput(2000, navCnt = 4, p0 = 0.1f, p3 = 0.1f))
        assertEquals(4, out.laneCount)
    }

    @Test
    fun detectsMultiFrameSmoothLaneChange() {
        SrLaneStabilizer.update(baseInput(0))
        SrLaneStabilizer.update(baseInput(2000))
        // modelV2 多帧平滑过零（每帧跳变 < 0.8m，旧版单帧阈值会漏检）
        val centers = listOf(0.5f, 1.0f, 1.3f, 0.7f, 0.0f, -0.7f, -1.2f)
        var t = 2200L
        var out = SrLaneStabilizer.update(baseInput(2100))
        for (dc in centers) {
            out = SrLaneStabilizer.update(baseInput(t, yL1 = dc - 1.78f, yR1 = dc + 1.78f))
            t += 60L
        }
        assertEquals(0, out.egoLaneIdx)
        assertEquals(3, out.laneCount)
    }

    @Test
    fun detectsSymmetricRoadEdgeShiftQuickly() {
        SrLaneStabilizer.update(baseInput(0))
        SrLaneStabilizer.update(baseInput(2000))
        // 向左变道后左路沿缩为 0 道、右路沿扩为 2 道（总车道数守恒=3）-> 0.65s 快速切换
        SrLaneStabilizer.update(baseInput(2200, p0 = 0.1f, yEdgeL = -1.9f, yEdgeR = 8.9f))
        val out = SrLaneStabilizer.update(baseInput(2900, p0 = 0.1f, yEdgeL = -1.9f, yEdgeR = 8.9f))
        assertEquals(0, out.egoLaneIdx)
        assertEquals(3, out.laneCount)
    }

    @Test
    fun tracksEgoLaneDuringActiveNavigationViaEdgesAndNeighborBounds() {
        // 导航激活(4车道)：初始在第2道(idx=1)
        SrLaneStabilizer.update(baseInput(0, navCnt = 4))
        var out = SrLaneStabilizer.update(baseInput(1200, navCnt = 4))
        assertEquals(4, out.laneCount)
        assertEquals(1, out.egoLaneIdx)

        // 双侧路沿明确指示自车位于第3道(左2右1, idx=2) -> 持续1.0s应精准跟踪到idx=2
        for (t in 2000L..3200L step 200L) {
            out = SrLaneStabilizer.update(baseInput(t, navCnt = 4, p0 = 0.8f, p3 = 0.8f, yEdgeL = -8.88f, yEdgeR = 5.33f, edgeStdL = 0.6f, edgeStdR = 0.6f))
        }
        assertEquals(4, out.laneCount)
        assertEquals(2, out.egoLaneIdx)

        // 右侧贴边(右0道, p3<0.2) -> 持续1.5s应校准到最右道(idx=3)
        for (t in 5400L..7200L step 200L) {
            out = SrLaneStabilizer.update(baseInput(t, navCnt = 4, p0 = 0.8f, p3 = 0.05f, yEdgeL = -12.4f, yEdgeR = 1.85f, edgeStdL = 0.8f, edgeStdR = 0.6f))
        }
        assertEquals(3, out.egoLaneIdx)

        // 左侧强贴边(左0道) + 右侧邻车约束 -> 应回到最左道(idx=0)
        val rightCar = listOf(SrLaneStabilizer.NeighborCar(xRight = 3.5f, zM = 10f, vKph = 85f))
        for (t in 9400L..11200L step 200L) {
            out = SrLaneStabilizer.update(baseInput(t, navCnt = 4, p0 = 0.05f, p3 = 0.8f, yEdgeL = -1.85f, yEdgeR = 12.4f, edgeStdL = 0.6f, edgeStdR = 0.8f, neighbors = rightCar))
        }
        assertEquals(0, out.egoLaneIdx)
    }

    @Test
    fun leftmostLaneIgnoresMedianShoulderAndNeverFlips() {
        // 真实高速最左侧车道：左侧中央隔离带/路肩导致 yEdgeL 在 -3.5m ~ -4.1m 抖动，但 p0=0.08 且左侧实线无车
        var out = SrLaneStabilizer.update(
            baseInput(0, p0 = 0.08f, p3 = 0.75f, yEdgeL = -3.8f, yEdgeR = 8.9f).copy(leftSolid = true)
        )
        for (t in 200L..6000L step 200L) {
            val wobbleEdgeL = if ((t / 200L) % 2L == 0L) -3.5f else -4.1f
            out = SrLaneStabilizer.update(
                baseInput(t, p0 = 0.08f, p3 = 0.75f, yEdgeL = wobbleEdgeL, yEdgeR = 8.9f).copy(leftSolid = true)
            )
            if (t >= 2200L) {
                assertEquals("At t=$t must stay at leftmost lane", 0, out.egoLaneIdx)
                assertEquals("At t=$t left shoulder must NOT invent phantom lane", 0, out.leftLanes)
            }
        }
        assertEquals(3, out.laneCount)
        assertEquals(0, out.egoLaneIdx)
    }

    @Test
    fun keepsAmapLaneCountMemoryOnSameRoadAfterDiagramHides() {
        // 高德在京港澳高速给出 4 车道图，随后隐藏车道图(navCnt=0)
        SrLaneStabilizer.update(baseInput(0, navCnt = 4).copy(roadName = "京港澳高速"))
        var out = SrLaneStabilizer.update(baseInput(600, navCnt = 4).copy(roadName = "京港澳高速"))
        assertEquals(4, out.laneCount)

        // 仍在京港澳高速行驶 30 秒，即使高德隐藏车道图，也应记住 4 车道不回落视觉抖动
        out = SrLaneStabilizer.update(baseInput(30_600, navCnt = 0).copy(roadName = "京港澳高速"))
        assertEquals(4, out.laneCount)

        // 转入另一条道路后，超过 3.2 秒释放旧道路记忆
        out = SrLaneStabilizer.update(baseInput(35_000, navCnt = 0).copy(roadName = "南海大道"))
        assertEquals(3, out.laneCount)
    }

    @Test
    fun leftmostLaneNeverOscillatesFromGuardrailLidarOrNoisyHint() {
        // 复现真实高速最左侧车道痛点：
        // solid=-1(leftSolid=false)，左路沿距左车道线仅 0.8~1.5m (yEdgeL = -2.6..-3.3)，
        // 但左侧盲区激光雷达反复误打护栏(isLidar=true)、对向车道线 p0 偶发误检、且 navEgoIdxHint 反复抖动 0/1
        val guardrailLidar = listOf(
            SrLaneStabilizer.NeighborCar(xRight = -3.55f, zM = 0.4f, vKph = 100f, isLidar = true)
        )
        var out = SrLaneStabilizer.update(
            baseInput(0, p0 = 0.12f, p3 = 0.78f, yEdgeL = -2.8f, yEdgeR = 8.9f, edgeStdL = 0.65f, edgeStdR = 0.8f)
        )
        for (t in 200L..15_000L step 200L) {
            val lidarOn = ((t / 400L) % 2L) == 0L
            val p0Noise = if (((t / 600L) % 3L) == 0L) 0.62f else 0.10f
            val hintNoise: Int? = if (((t / 600L) % 2L) == 0L) 1 else 0
            val edgeL = if (((t / 400L) % 2L) == 0L) -2.6f else -3.3f
            out = SrLaneStabilizer.update(
                baseInput(
                    t,
                    p0 = p0Noise,
                    p3 = 0.78f,
                    yEdgeL = edgeL,
                    yEdgeR = 8.9f,
                    edgeStdL = 0.75f,
                    edgeStdR = 0.85f,
                    neighbors = if (lidarOn) guardrailLidar else emptyList(),
                ).copy(
                    navEgoIdxHint = hintNoise,
                    yL0 = -5.2f, // 路沿外的对向车道线
                    leftSolid = false,
                )
            )
            if (t >= 1800L) {
                assertEquals("At t=$t ego must stay rock-solid in leftmost lane 0", 0, out.egoLaneIdx)
                assertEquals("At t=$t guardrail lidar must NOT invent a left lane", 0, out.leftLanes)
            }
        }
        assertEquals(3, out.laneCount)
        assertEquals(0, out.egoLaneIdx)
    }

    @Test
    fun hardEdgeWidthAnchorsLeftmostAndRightmostWithoutSolidFlag() {
        // 无实线标志(leftSolid=false)，纯靠左侧边缘宽度 (<2.25m) 即可快速锚定最左道(idx=0)
        SrLaneStabilizer.update(baseInput(0, navCnt = 4, yEdgeL = -5.3f, yEdgeR = 8.9f))
        var out = SrLaneStabilizer.update(baseInput(800, navCnt = 4, yEdgeL = -5.3f, yEdgeR = 8.9f))
        assertEquals(4, out.laneCount)

        for (t in 2200L..3400L step 200L) {
            out = SrLaneStabilizer.update(
                baseInput(t, navCnt = 4, p0 = 0.35f, p3 = 0.75f, yEdgeL = -2.9f, yEdgeR = 9.0f, edgeStdL = 0.7f, edgeStdR = 0.9f)
                    .copy(leftSolid = false)
            )
        }
        assertEquals(0, out.egoLaneIdx)

        // 右侧边缘宽度 < 2.25m 同样无需实线标志即可快速锚定最右道(idx=3)
        for (t in 5800L..7000L step 200L) {
            out = SrLaneStabilizer.update(
                baseInput(t, navCnt = 4, p0 = 0.75f, p3 = 0.35f, yEdgeL = -9.0f, yEdgeR = 2.9f, edgeStdL = 0.9f, edgeStdR = 0.7f)
                    .copy(rightSolid = false)
            )
        }
        assertEquals(3, out.egoLaneIdx)
    }

    @Test
    fun highwayCarvesOutEmergencyLaneInsteadOfAddingExtraLane() {
        // 真实双向四车道高速（单向 2 行车道 + 1 应急车道 = 3 条柏油宽）：
        // 自车在最左道(idx=0)，左护栏 yEdgeL=-2.6m，右护栏在应急车道外侧 yEdgeR=+8.5m (outerGapR=6.72m)
        // 应从中划出 1 条应急车道，算得 2 条行车道（绝不能算成 3 条行车道再外加 1 条应急车道 = 4 条！）
        var out = SrLaneStabilizer.update(
            baseInput(0, p0 = 0.1f, p3 = 0.7f, yEdgeL = -2.6f, yEdgeR = 8.5f, edgeStdL = 0.6f, edgeStdR = 0.8f)
                .copy(hasEmergencyLane = true, yR3 = 5.3f)
        )
        for (t in 200L..2000L step 200L) {
            out = SrLaneStabilizer.update(
                baseInput(t, p0 = 0.1f, p3 = 0.7f, yEdgeL = -2.6f, yEdgeR = 8.5f, edgeStdL = 0.6f, edgeStdR = 0.8f)
                    .copy(hasEmergencyLane = true, yR3 = 5.3f)
            )
        }
        assertEquals(2, out.laneCount)
        assertEquals(0, out.egoLaneIdx)

        // 切到 3 行车道 + 1 应急车道（yEdgeR=+12.1m，outerGapR=10.3m）-> 应算出 3 条行车道（而非 4 条！）
        for (t in 2200L..5600L step 200L) {
            out = SrLaneStabilizer.update(
                baseInput(t, p0 = 0.1f, p3 = 0.7f, yEdgeL = -2.6f, yEdgeR = 12.1f, edgeStdL = 0.6f, edgeStdR = 0.8f)
                    .copy(hasEmergencyLane = true, yR3 = 5.3f)
            )
        }
        assertEquals(3, out.laneCount)
        assertEquals(0, out.egoLaneIdx)
    }
}
