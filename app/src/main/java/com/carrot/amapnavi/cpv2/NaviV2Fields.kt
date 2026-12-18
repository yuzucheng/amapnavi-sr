package com.carrot.amapnavi.cpv2

/**
 * Navi v2 发布所需的导航字段（裁剪自 navipilot 的 `CarrotManFields`）。
 *
 * 这里只保留 `NaviStreamManager` 真正读取的字段，避免把 Compose 的 MutableState 体系带进来。
 * 高德广播解析仍由 amapnavi 现有代码（`MainActivityAmap.parseNavInfo` 等）负责，
 * 由 `NaviV2Adapter` 组装成本对象。
 *
 * 注意：`noaRouteGeneration` 是"这一轮路线"的代次，路线切换/重新规划时必须跳变，
 * 否则 CP 侧会把新路线的引导当成旧路线的迟到包。
 */
data class NaviFields(
    val isNavigating: Boolean = false,
    val noaRouteGeneration: Long = 0L,
    val nTBTTurnType: Int = -1,
    val nTBTDist: Int = -1,
    val szTBTMainText: String = "",
    val szNearDirName: String = "",
    val szFarDirName: String = "",
    val nTBTTurnTypeNext: Int = -1,
    val nTBTDistNext: Int = -1,
    val szTBTMainTextNext: String = "",
    val laneInfoFromCache: Boolean = false,
)
