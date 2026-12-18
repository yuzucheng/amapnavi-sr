package com.carrot.amapnavi

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * 局域网 IP 扫描：把本机所在 /24 网段的 1~254 全部探一遍，列出在线主机。
 *
 * 为什么用 TCP 探端口而不是 ping：
 *   Android 普通应用没有 CAP_NET_RAW 权限，ICMP(ping) 基本发不出去，
 *   InetAddress.isReachable() 在同网段也经常不可靠。
 *   所以这里用 TCP 连接探测：同网段"不存在"的主机 SYN 得不到应答(必然等满超时)，
 *   在线主机只要任一常见端口可连，就判定为在线。
 *
 * 代价：单个 IP 最坏耗时 = 端口数 × 超时；靠 Semaphore 限制并发，整体约几秒。
 */
object LanIpScanner {

    data class Result(val ip: String, val ms: Long, val port: Int)

    // 探测端口：任一可连即认为该 IP 在线
    //   80/443/8080/8443 网页类(路由器/摄像头/NAS)、5555 adb、22/23 telnet、
    //   62078 iPhone 同步、4211/7706/8888 本项目与 CP 侧常用
    private val PROBE_PORTS = intArrayOf(80, 443, 8080, 8443, 5555, 22, 23, 62078, 4211, 7706, 8888)

    private const val CONNECT_TIMEOUT_MS = 200
    private const val MAX_PARALLEL = 64

    /**
     * 本机 IPv4 地址(优先 wlan/eth)，取不到返回 null。
     * 用 NetworkInterface 而不是 WifiManager：有线(eth0)、热点、USB 网卡都能覆盖。
     */
    fun localIpv4(): String? {
        val candidates = mutableListOf<Pair<Int, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: ""
                val prio = when {
                    name.startsWith("wlan") -> 0
                    name.startsWith("eth") -> 1
                    name.startsWith("ap") || name.contains("swlan") -> 2
                    else -> 3
                }
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress
                        if (host != null) candidates.add(prio to host)
                    }
                }
            }
        } catch (e: Exception) {
            return null
        }
        return candidates.minByOrNull { it.first }?.second
    }

    /**
     * 扫描 prefix("192.168.1") 网段的 1~254。
     * @param onProgress 已扫完数量/总数
     * @param onFound    每发现一台在线主机回调一次(可边扫边显示)
     * 两个回调都在 IO 线程，UI 需自行切主线程。
     */
    suspend fun scan(
        prefix: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onFound: (Result) -> Unit = {}
    ): List<Result> = coroutineScope {
        val total = 254
        val sem = Semaphore(MAX_PARALLEL)
        val done = AtomicInteger(0)

        val jobs = (1..total).map { host ->
            async(Dispatchers.IO) {
                val result = sem.withPermit { probe("$prefix.$host") }
                if (result != null) onFound(result)
                val d = done.incrementAndGet()
                if (d % 8 == 0 || d == total) onProgress(d, total)
                result
            }
        }

        jobs.awaitAll()
            .filterNotNull()
            .sortedBy { it.ip.substringAfterLast('.').toIntOrNull() ?: 0 }
    }

    /** 依次尝试各端口，任一连接成功即认为在线 */
    private fun probe(ip: String): Result? {
        val t0 = SystemClock.elapsedRealtime()
        for (port in PROBE_PORTS) {
            val ok = try {
                Socket().use { s -> s.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS) }
                true
            } catch (e: Exception) {
                false
            }
            if (ok) return Result(ip, SystemClock.elapsedRealtime() - t0, port)
        }
        return null
    }
}
