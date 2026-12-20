package com.carrot.amapnavi.cpv2

/* =========================================================
 * Navi v2 取值清洗
 *
 * 背景：App 从高德广播拿到的原始值，和 CP 期望的单位/语义并不总是一致，
 * 这里集中做一次换算与合法性判断，避免把"看起来像数、但含义不对"的值发给 CP。
 *
 * 口径参考 navipilot（CarrotManFields 的生产端）+ CP 侧 carrot_navi_api.md：
 *   - 车速：CUR_SPEED 常规就是 km/h；超过 300 的按"0.1 km/h 放大编码"折算
 *     （实测高德模拟导航发 480，对应 48km/h；同时 6660m/738s 的平均速度约
 *      32.5km/h，480km/h 显然不成立）。
 *   - 坐标：(0,0) 是"没有定位"，必须当成无效，不能当 WGS-84 原点发出去。
 *   - 道路限速：CP 的 legacy 通道对 >200 的原始值做 (raw-20)/10，
 *     而 v2 通道要求 App 自己换算成 kph（CP 直接把 road_limit_kph 当 km/h 用）。
 * ========================================================= */

/** 高德坐标是否有效（与 navipilot 的 NaviPositionSample.validCoordinates 一致）。 */
internal fun isValidAmapCoordinate(lat: Double, lon: Double): Boolean =
    lat.isFinite() && lon.isFinite() &&
            lat in -90.0..90.0 && lon in -180.0..180.0 &&
            (lat != 0.0 || lon != 0.0)

/**
 * 高德车速(CUR_SPEED) → km/h。
 *
 * @return 合法车速；无法判定时返回 null（不下发，而不是发一个明显错误的值）。
 */
internal fun normalizeAmapSpeedKph(raw: Float?): Float? {
    val value = raw?.toDouble() ?: return null
    if (!value.isFinite() || value < 0.0) return null
    if (value <= 300.0) return value.toFloat()
    // 超出 km/h 合理上限：按 0.1 km/h 放大编码折算（480 → 48）
    val scaled = value / 10.0
    return if (scaled % 1.0 == 0.0 && scaled in 5.0..250.0) scaled.toFloat() else null
}

/**
 * 道路限速 → CP 期望的 kph。
 *
 * 1..200：已经是 kph，直接用（可能带用户偏移/爬坡结果，例如 85）。
 * >200：高德的放大编码（如 820 → 80km/h、1220 → 120km/h），按 (raw-20)/10 折算，
 *       折算结果必须是 10 的倍数且落在 10..200，否则判定为无法识别，不下发。
 * <=0：高德没给限速（实测 LIMITED_SPEED=-1），不下发。
 */
internal fun normalizeRoadLimitKph(raw: Int?): Int? {
    val value = raw ?: return null
    if (value <= 0) return null
    if (value <= 200) return value
    val shifted = value - 20
    if (shifted % 10 != 0) return null
    val kph = shifted / 10
    return if (kph in 10..200 && kph % 10 == 0) kph else null
}

/** SDI（摄像头）限速：只接受 1..249 km/h，负值/0 视为没有。 */
internal fun normalizeSdiSpeedLimitKph(raw: Int?): Int? =
    raw?.takeIf { it in 1..249 }


// Already decoded km/h. Do not apply the legacy packed format to these values.
internal fun wireRoadLimit(kph:Int?)=kph?.takeIf { it in 10..200 }
