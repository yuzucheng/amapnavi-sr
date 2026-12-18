package com.carrot.amapnavi.cpv2

/**
 * 高德车道图标 → Carrot（`carrot_serv._update_tbt`）转向码。
 *
 * 与 navipilot 版本的差别：那边拿到的是高德 `drive_way_lane_Back_icon` 原始 ID，
 * 由 `amapLaneDirection()` 译成中文标签；amapnavi 已经在 `parseDriveWay()` 里把图标
 * 译成了语义串（`S` / `L` / `R` / `U` / `X` / `V`，多项用 `/` 连接，推荐车道带 `*`），
 * 所以这里直接解析语义串。
 *
 * 映射规则：一条车道可能允许多个方向，而 CP 的 `turn_info[]` 每条车道只有一个 int16，
 * 因此按「越具体越优先」取一个：掉头 > 左转 > 右转 > 直行。
 *
 * CP 当前只把 `turn_info` 当车道条数下限用（`max(count, len(turn_info))`），
 * 不按码值画箭头；但码值必须是 CP 自己的转向码，不能透传高德原始图标 ID。
 */
internal object LaneTurnCode {
    /** CP `("notification", "straight", 0)` */
    const val STRAIGHT = 51
    /** CP `("turn", "left", 1)` */
    const val LEFT = 12
    /** CP `("turn", "right", 2)` */
    const val RIGHT = 13
    /** CP `("turn", "uturn", 7)` */
    const val UTURN = 14

    /**
     * 单条车道。无法识别的车道返回 null。
     *
     * - `X`（灰显/不可通行/未画线）→ null
     * - `V`（可变车道）→ null：方向由可变标志决定，猜错比不发更糟
     * - 形如 `12(X)`、`89(X)` 的未知图标串 → null
     */
    fun of(rawIcon: String): Int? {
        val cleaned = rawIcon.trim().removeSuffix("*").trim()
        if (cleaned.isEmpty()) return null
        // 未知图标的原样串：'<icon>' 或 '<icon>(X)'
        if (cleaned.endsWith("(X)") || cleaned.all { it.isDigit() }) return null
        if (containsToken(cleaned, "X") || containsToken(cleaned, "V")) return null
        return when {
            containsToken(cleaned, "U") -> UTURN
            containsToken(cleaned, "L") -> LEFT
            containsToken(cleaned, "R") -> RIGHT
            containsToken(cleaned, "S") -> STRAIGHT
            else -> null
        }
    }

    /**
     * 整组翻译：**任一条车道不可识别就整组作废**。
     * 长度错位或部分未知时宁可不发，也不要让 CP 把第 2 条的方向画到第 3 条上。
     */
    fun all(rawIcons: List<String>): List<Int>? {
        if (rawIcons.isEmpty()) return null
        val codes = ArrayList<Int>(rawIcons.size)
        for (icon in rawIcons) codes.add(of(icon) ?: return null)
        return codes
    }

    /** 按 `/` 拆分后精确匹配单字母，避免 `(X)` 之类误判 */
    private fun containsToken(value: String, token: String): Boolean =
        value.split('/').any { it.trim() == token }
}
