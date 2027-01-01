package com.carrot.amapnavi

/**
 * C3 手动 IP 输入防呆校验器（纯逻辑，零 Android 依赖，便于单测）。
 *
 * 拦截常见车友误输入：多打小数点（192.168..0.139）、首尾/中间空格、中文句号（。）、
 * 误贴 http:// 或 :端口、段数不对、单段超 0..255 或广播/全零地址。
 */
object IpInputValidator {

    data class Result(
        val valid: Boolean,
        val normalizedIp: String = "",
        val errorMessage: String = "",
    )

    fun validate(raw: String?): Result {
        if (raw == null) return Result(false, errorMessage = "请输入 C3 的 IP 地址（例如 192.168.1.11）")
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return Result(false, errorMessage = "请输入 C3 的 IP 地址（例如 192.168.1.11）")
        }
        if (trimmed.any { it.isWhitespace() }) {
            return Result(false, errorMessage = "IP 地址不能包含空格，请检查后重试")
        }
        if (trimmed.contains('。') || trimmed.contains('，') || trimmed.contains('．') || trimmed.contains(',')) {
            return Result(false, errorMessage = "检测到中文标点或逗号（。/，），请使用英文半角小数点 '.'")
        }
        if (trimmed.contains("://") || trimmed.contains('/') || trimmed.contains(':')) {
            return Result(false, errorMessage = "请只输入纯 IPv4 地址（例如 192.168.1.11），不要带 http:// 或端口号")
        }
        if (trimmed.startsWith('.') || trimmed.endsWith('.') || trimmed.contains("..")) {
            return Result(false, errorMessage = "IP 格式错误：存在连续小数点（..）或首尾多余小数点，请检查（例如 192.168.0.139）")
        }
        val parts = trimmed.split('.')
        if (parts.size != 4) {
            return Result(false, errorMessage = "IPv4 地址必须由 4 段数字组成（当前 ${parts.size} 段，例如 192.168.1.11）")
        }
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val seg = parts[i]
            if (seg.isEmpty() || !seg.all { it in '0'..'9' }) {
                return Result(false, errorMessage = "IP 第 ${i + 1} 段「$seg」包含非数字字符，请输入 0~255 的整数")
            }
            val v = seg.toIntOrNull()
            if (v == null || v !in 0..255) {
                return Result(false, errorMessage = "IP 第 ${i + 1} 段「$seg」超出范围（须为 0~255）")
            }
            octets[i] = v
        }
        if (octets.all { it == 0 } || octets.all { it == 255 }) {
            return Result(false, errorMessage = "无效的主机 IP 地址（不能为 0.0.0.0 或 255.255.255.255）")
        }
        val canonical = "${octets[0]}.${octets[1]}.${octets[2]}.${octets[3]}"
        return Result(true, normalizedIp = canonical)
    }
}
