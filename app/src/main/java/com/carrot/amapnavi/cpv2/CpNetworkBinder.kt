package com.carrot.amapnavi.cpv2

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * 让所有连 CP 的 TCP/WebSocket 强制走 CP 所在的 WiFi/以太网，而不是蜂窝。
 *
 * 手机同时连着 CP 局域网 WiFi（无外网）和移动数据（供高德联网）时，系统默认 Network
 * 是蜂窝；未绑定网络的 OkHttp Socket 会把去往 CP 局域网 IP 的 SYN 从蜂窝发出导致超时，
 * 而 UDP 7705 监听所有接口仍能收到心跳，出现「心跳正常但 TCP/WS 全断」现象。
 *
 * 做法：自定义 [SocketFactory]，每次 createSocket 时实时挑选一个「非蜂窝、且 IPv4 与 CP
 * host 同子网」的 [Network]，用 [Network.bindSocket] 绑定后再交给 OkHttp。
 * 动态查询而非缓存 Network 对象：WiFi 断开重连 / 切换热点后下一次重连会自动绑到新网络。
 *
 * 注意：仅用于连 CP 的内网客户端（7714/7000/8888/8088），不可用于高德/小智/OTA 等公网请求。
 */
object CpNetworkBinder {
    private const val TAG = "CpNetworkBinder"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cpHost: String = ""

    @Volatile
    private var lastTraceKey = ""
    private var lastTraceMs = 0L

    private val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .retryOnConnectionFailure(true)
            .connectTimeout(3, TimeUnit.SECONDS)
            .socketFactory(SOCKET_FACTORY)
            .build()
    }

    /** 在应用/Activity 启动早期初始化 ApplicationContext */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** 由 NaviV2Bridge / 车道线取帧在拿到 CP host 时更新，供子网匹配使用 */
    fun setCpHost(host: String) {
        val clean = host.trim().substringBefore(':').removePrefix("[").removeSuffix("]")
        if (clean.isNotEmpty()) cpHost = clean
    }

    /** 给需要自定义超时/心跳的 OkHttpClient 用：保留 Proxy.NO_PROXY 并装好 CP 绑定 SocketFactory */
    fun newBuilder(): OkHttpClient.Builder =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(SOCKET_FACTORY)

    /** 8088 Web 参数页用：走绑定网络的同步 GET（避免 WebView 走默认蜂窝路由） */
    fun httpGet(url: String): Response {
        val request = Request.Builder().url(url).get().build()
        return sharedClient.newCall(request).execute()
    }

    /**
     * 局域网快速 TCP 端口探测（严格走 CP 所在非蜂窝网络），用于 7714/7706 协议自动识别。
     */
    fun probeTcp(host: String, port: Int, timeoutMs: Int = 1000): Boolean {
        val clean = host.trim().substringBefore(':').removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return false
        setCpHost(clean)
        return runCatching {
            Socket().use { s ->
                bind(s)
                s.connect(InetSocketAddress(clean, port), timeoutMs.coerceIn(200, 3000))
                true
            }
        }.getOrDefault(false)
    }

    /** 仅用于独立 :web 进程（C3 :7000 / :8088 WebView），将该子进程全部流量绑定到 C3 所在局域网。 */
    fun bindCurrentProcessToCpNetwork(host: String): Boolean {
        setCpHost(host)
        val cm = cm() ?: return false
        val net = findNetwork(cm) ?: return false
        return runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                cm.bindProcessToNetwork(net)
            } else {
                @Suppress("DEPRECATION")
                ConnectivityManager.setProcessDefaultNetwork(net)
            }
        }.onSuccess { ok ->
            if (ok) traceBound(cm, net)
        }.getOrDefault(false)
    }

    private val SOCKET_FACTORY: SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket {
            val s = Socket()
            bind(s)
            return s
        }

        override fun createSocket(host: String?, port: Int): Socket =
            createAndConnect(InetSocketAddress(host, port), null)

        override fun createSocket(
            host: String?, port: Int, localHost: InetAddress?, localPort: Int
        ): Socket = createAndConnect(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            createAndConnect(InetSocketAddress(host, port), null)

        override fun createSocket(
            address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int
        ): Socket = createAndConnect(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

        private fun createAndConnect(remote: InetSocketAddress, local: InetSocketAddress?): Socket {
            val s = Socket()
            bind(s)
            if (local != null) s.bind(local)
            s.connect(remote)
            return s
        }
    }

    private fun bind(socket: Socket) {
        val cm = cm() ?: return
        val net = findNetwork(cm) ?: return
        runCatching { net.bindSocket(socket) }
            .onSuccess { traceBound(cm, net) }
            .onFailure { Log.w(TAG, "bindSocket failed: ${it.message}") }
    }

    private fun cm(): ConnectivityManager? = runCatching {
        appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()

    /**
     * 优先返回与 CP host 同 IPv4 子网的非蜂窝网络；找不到时退回任意非蜂窝 WiFi/以太网。
     * 返回 null 表示不绑定（保持系统默认行为，避免异常情况下把所有连接都弄断）。
     */
    private fun findNetwork(cm: ConnectivityManager): Network? {
        val cp = parseIpv4(cpHost) ?: return null
        val all = runCatching { cm.allNetworks }.getOrNull() ?: return null
        var fallback: Network? = null
        for (net in all) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue
            val lp = runCatching { cm.getLinkProperties(net) }.getOrNull() ?: continue
            if (lp.linkAddresses.none { it.address is Inet4Address }) continue
            if (fallback == null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
                fallback = net
            }
            if (sameSubnet(lp, cp)) return net
        }
        return fallback
    }

    private fun traceBound(cm: ConnectivityManager, net: Network) {
        val key = "$net|$cpHost"
        val now = System.currentTimeMillis()
        if (key == lastTraceKey && now - lastTraceMs < 10_000L) return
        lastTraceKey = key
        lastTraceMs = now
        val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull()
        val transport = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WIFI"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ETH"
            else -> "OTHER"
        }
        val localIp = runCatching { cm.getLinkProperties(net) }
            .getOrNull()?.linkAddresses?.mapNotNull { it.address as? Inet4Address }
            ?.firstOrNull()?.hostAddress ?: "-"
        Log.i(TAG, "CP socket bound: cp=$cpHost transport=$transport local=$localIp")
    }

    private fun sameSubnet(lp: LinkProperties, cp: Inet4Address): Boolean {
        val cpInt = ipv4Int(cp)
        for (la in lp.linkAddresses) {
            val addr = la.address as? Inet4Address ?: continue
            val prefix = la.prefixLength
            if (prefix !in 1..32) continue
            val mask = -1 shl (32 - prefix)
            if ((ipv4Int(addr) and mask) == (cpInt and mask)) return true
        }
        return false
    }

    private fun ipv4Int(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xff) shl 24) or
            ((b[1].toInt() and 0xff) shl 16) or
            ((b[2].toInt() and 0xff) shl 8) or
            (b[3].toInt() and 0xff)
    }

    private fun parseIpv4(host: String): Inet4Address? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return InetAddress.getByAddress(bytes) as? Inet4Address
    }
}
