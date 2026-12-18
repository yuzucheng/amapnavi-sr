package com.carrot.amapnavi

import android.util.Log
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.*
import java.util.concurrent.ConcurrentHashMap

object UdpDeviceManager {

    private const val TAG = "UdpDevMgr"
    private const val LOCAL_PORT = 5510
    private const val REMOTE_PORT = 4210

    private val devices = ConcurrentHashMap<String, DeviceInfo>()

    private var socket: DatagramSocket? = null

    private var sendJob: Job? = null
    private var receiveJob: Job? = null
    private var refreshJob: Job? = null
    private var heartbeatJob: Job? = null

    /**
     * 会话标志：start()/ensureReceive() 置 true，stop() 置 false。
     * 所有 socket 创建、协程启动、接收循环都要看它，
     * 避免 stop() 之后被在途的 IO 块又建出一个没人关的 socket 把 5510 端口占死。
     */
    @Volatile
    private var active = false

    private var index = 0

    // ---------- 对外接口 ----------
    fun getDevices(): Map<String, DeviceInfo> = devices

    /**
     * 只准备"接收"通道(建 socket + 启动接收协程)，**不发广播**。
     * 供"遍历查设备"使用：广播被 AP 隔离/路由禁止时，改由 App 主动单播查询。
     */
    @Synchronized
    fun ensureReceive() {
        active = true
        startSocket()
        if (receiveJob?.isActive != true) startReceiveJob()
    }

    /** 清空已发现设备(开始新一轮遍历前调用) */
    fun clearDevices() {
        devices.clear()
    }

    /**
     * 对指定 IP 逐个单播 getinfo；设备的回复由现有 receiveJob 自动收进 devices 表，
     * 所以这里只负责发，不需要另开接收逻辑。
     * @return 实际发出的包数
     */
    fun queryByUnicast(ips: Collection<String>, localIp: String = getLocalIpAddress()): Int {
        val sock = socket ?: return 0
        if (sock.isClosed) return 0
        var sent = 0
        for (ip in ips) {
            try {
                index++
                val json = JSONObject().apply {
                    put("index", index)
                    put("cmd", "getinfo")
                    // 设备按这个 ip/port 回包，必须是本机在**局域网内**的地址
                    put("ip", localIp)
                    put("port", LOCAL_PORT)
                }
                val data = json.toString().toByteArray(Charsets.UTF_8)
                sock.send(DatagramPacket(data, data.size, InetAddress.getByName(ip), REMOTE_PORT))
                sent++
            } catch (e: Exception) {
                Log.w(TAG, "单播查询失败 $ip: ${e.message}")
            }
        }
        return sent
    }

    @Synchronized
    fun start() {
        // 不能因为"遍历查找"留下的接收协程还活着就直接 return：
        //   那样广播/心跳不会起来，界面上点"查找设备"就像没反应。
        //   这里改成按需补启动 + 复用已有 socket，不会重复 bind 5510。
        active = true
        startSocket()

        if (sendJob?.isActive != true) startSendJob()          // 广播查询
        if (receiveJob?.isActive != true) startReceiveJob()    // 接收
        if (refreshJob?.isActive != true) startRefreshJob()    // 清理
        if (heartbeatJob?.isActive != true) startHeartbeatJob() // 心跳包
    }

    @Synchronized
    fun stop() {
        active = false                 // 先置标志：在途的 IO 块/接收循环随即失效

        sendJob?.cancel()
        receiveJob?.cancel()
        refreshJob?.cancel()
        heartbeatJob?.cancel()

        try {
            socket?.close()
        } catch (_: Exception) {
        }

        sendJob = null
        receiveJob = null
        refreshJob = null
        heartbeatJob = null
        socket = null
        devices.clear()
    }

    // ---------- 内部实现 ----------
    /** 必须在持有本对象锁时调用(start()/ensureReceive() 内)，内部再加锁是重入安全的 */
    private fun startSocket() {
        synchronized(this) {
            if (socket != null && !socket!!.isClosed) return

            // 端口 5510 可能被上一次未释放的 socket 占着(遍历查找刚被中断时最容易出现)，
            //   绑定失败不能把整个 App 带崩：这里兜住异常，并允许端口复用。
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(LOCAL_PORT))
                    broadcast = true
                    soTimeout = 500
                }
            } catch (e: Exception) {
                Log.w(TAG, "绑定 UDP $LOCAL_PORT 失败: ${e.message}")
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                socket = null
            }
        }
    }

    // 1) 每秒广播一次 getinfo
    private fun startSendJob() {
        sendJob = CoroutineScope(Dispatchers.IO).launch {
            val broadcastAddr = InetAddress.getByName("255.255.255.255")

            while (isActive && active) {
                try {
                    val localIp = getLocalIpAddress()

                    index++
                    val json = JSONObject().apply {
                        put("index", index)
                        put("cmd", "getinfo")
                        put("ip", localIp)
                        put("port", LOCAL_PORT)
                    }
                    val data = json.toString().toByteArray(Charsets.UTF_8)
                    val packet = DatagramPacket(data, data.size, broadcastAddr, REMOTE_PORT)
                    socket?.send(packet)
                } catch (_: Exception) {
                }
                delay(2000)
            }
        }
    }

    // 2) 新增：每 2 秒给所有设备发送心跳包
    private fun startHeartbeatJob() {
        heartbeatJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && active) {
                try {
                    val localIp = getLocalIpAddress()

                    val json = JSONObject().apply {
                        put("index", index)
                        put("cmd", "getinfo")   // 和广播一样
                        put("ip", localIp)
                        put("port", LOCAL_PORT)
                    }

                    val data = json.toString().toByteArray(Charsets.UTF_8)

                    devices.values.forEach { dev ->
                        try {
                            val addr = InetAddress.getByName(dev.ip)
                            val packet = DatagramPacket(data, data.size, addr, REMOTE_PORT)
                            socket?.send(packet)
                        } catch (_: Exception) {
                        }
                    }

                } catch (_: Exception) {}

                delay(2000)
            }
        }
    }

    // 3) 接收响应
    private fun startReceiveJob() {
        receiveJob = CoroutineScope(Dispatchers.IO).launch {
            val buf = ByteArray(4096)
            while (isActive && active) {
                val sock = socket
                if (sock == null || sock.isClosed) {
                    // socket 还没建起来(比如刚才端口被占) —— 重试，别空转烧 CPU
                    startSocket()
                    delay(500)
                    continue
                }
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val msg = String(packet.data, 0, packet.length)
                    val senderIp = packet.address.hostAddress
                    handleResponse(msg, senderIp, packet.port)
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    // socket 被 stop() 关掉时 receive 会抛异常：会话已结束就直接退出
                    if (!active) break
                    delay(50)
                }
            }
        }
    }

    // 解析设备信息
    private fun handleResponse(msg: String, senderIp: String, senderPort: Int) {
        try {
            val obj = JSONObject(msg)

            val registeredValue = if (obj.has("registered")) {
                if (obj.optBoolean("registered", false)) 1 else 0
            } else {
                -1
            }

            val info = DeviceInfo(
                device_id = obj.optString("device_id", ""),
                device = obj.optString("device", ""),
                version = obj.optString("version", ""),
                ip = senderIp,
                port = senderPort,
                board = obj.optInt("board", 0),
                registered = registeredValue,
                detect_side = obj.optInt("detect_side", 0),
                lastSeen = System.currentTimeMillis()
            )

            devices[senderIp] = info

        } catch (_: Exception) { }
    }

    // 4) 定时清理失效设备（5 秒未响应）
    private fun startRefreshJob() {
        refreshJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && active) {
                val now = System.currentTimeMillis()
                val iterator = devices.entries.iterator()

                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (now - entry.value.lastSeen > 5000) {
                        iterator.remove()
                    }
                }

                delay(1000)
            }
        }
    }

    // 获取本机 IP
    private fun getLocalIpAddress(): String {
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            for (intf in en) {
                val addrs = intf.inetAddresses
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: "0.0.0.0"
                    }
                }
            }
        } catch (_: Exception) { }
        return "0.0.0.0"
    }
}
