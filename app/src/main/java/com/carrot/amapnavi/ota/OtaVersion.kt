package com.carrot.amapnavi.ota

/**
 * 版本号解析、比较与十进一递增工具。
 *
 * 约定格式：`major.minor.patch`（末尾两位补零十进制递增）：
 *   1.5.07 -> 1.5.08 -> 1.5.09 -> 1.5.10 -> ... -> 1.5.99 -> 1.6.00
 * 同时兼容带前缀 `v`/`V`、后缀 `-xxx` 或四段写法（如 `1.5.0.7` 视为 `1.5.07`）。
 */
object OtaVersion {

    private val NON_NUMERIC_SUFFIX = Regex("[^0-9.].*$")

    /**
     * 解析版本号为 `[major, minor, patch]`（或更长段）。
     * 若输入为四段且第 3 段为 0（如 `1.5.0.7`），规范化为 `[1, 5, 7]`，与 `1.5.07` 等价。
     */
    fun parse(raw: String?): List<Int> {
        val cleaned = raw
            ?.trim()
            ?.removePrefix("v")
            ?.removePrefix("V")
            ?.replace(NON_NUMERIC_SUFFIX, "")
            .orEmpty()
        if (cleaned.isEmpty()) return emptyList()
        val parts = cleaned.split('.').mapNotNull { seg ->
            if (seg.isEmpty()) null else seg.toIntOrNull()
        }
        if (parts.isEmpty()) return emptyList()
        // 兼容 1.5.0.7 与 1.5.07 等价（末两位按十进一）
        if (parts.size == 4 && parts[2] == 0 && parts[3] in 0..9) {
            return listOf(parts[0], parts[1], parts[3])
        }
        return parts
    }

    /**
     * 数值逐段比较：返回 >0 表示 a > b，<0 表示 a < b，0 表示相等。
     */
    fun compare(a: String?, b: String?): Int {
        val pa = parse(a)
        val pb = parse(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    /**
     * 判断远端版本是否比本地更新。
     * 先按十进制分段比较 versionName（确保 1.5.10 > 1.5.09），
     * 若 versionName 相等且提供了 versionCode，再比较 versionCode。
     */
    fun isNewer(
        remoteVersionName: String?,
        localVersionName: String?,
        remoteVersionCode: Int? = null,
        localVersionCode: Int? = null,
    ): Boolean {
        val cmp = compare(remoteVersionName, localVersionName)
        if (cmp != 0) return cmp > 0
        if (remoteVersionCode != null && localVersionCode != null) {
            return remoteVersionCode > localVersionCode
        }
        return false
    }

    /**
     * 按末尾十进一规则计算下一个版本号：
     *   1.5.07 -> 1.5.08
     *   1.5.09 -> 1.5.10
     *   1.5.99 -> 1.6.00
     */
    fun nextVersion(current: String): String {
        val parts = parse(current)
        val major = parts.getOrElse(0) { 1 }
        var minor = parts.getOrElse(1) { 0 }
        var patch = parts.getOrElse(2) { 0 } + 1
        if (patch >= 100) {
            patch = 0
            minor += 1
        }
        return "%d.%d.%02d".format(major, minor, patch)
    }

    /**
     * 规范展示版本号（保留 1.5.07 形式，无重复 V 前缀）。
     */
    fun display(raw: String?): String {
        val trimmed = raw?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        return if (trimmed.isEmpty()) "0.0.00" else trimmed
    }
}
