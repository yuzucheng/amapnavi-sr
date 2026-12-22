package com.carrot.amapnavi.cpv2

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * CP `:7000/ws/compact_state` 的只读订阅端（链路 B）。
 *
 * 协议要点（实测 192.168.1.11 验证过）：
 *  - 必须带 `?services=a,b,c`，否则 400 `missing compact state services`
 *  - 连上先收到一条 TEXT hello：`{"mode":"carrot-state-v1","services":[...]}`，只回显被接受的子集
 *  - 之后是 `CVS1`（单帧）/ `CVB1`（批量）二进制，按 [CompactStateDecoder] 解码
 *
 * 这里**只做展示性遥测**：读到的 carState/modelV2 等不参与任何控制决策，
 * 也没有 active/engageable 这类字段（该传输里根本不存在）。
 * 每帧按服务各自独立 TTL 判活，过期即视为无效，避免拿旧值当实时。
 */
class CompactStateClient(
    private val scope: CoroutineScope? = null,
    private val client: OkHttpClient = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
        .retryOnConnectionFailure(true)
        .pingInterval(15, TimeUnit.SECONDS)
        .build(),
) {
    companion object {
        private const val TAG = "CompactState"

        /** 与 CP `realtime/compact_state.py` 的服务名保持一致 */
        val SERVICES = listOf(
            "carState", "controlsState", "deviceState", "carrotMan", "selfdriveState",
            "gpsLocationExternal", "longitudinalPlan", "modelV2", "lateralPlan",
            "radarState", "carControl", "carrotNavi",
        )

        const val DEFAULT_TTL_MS = 3000L
        private const val RECONNECT_BASE_MS = 1000L
        private const val RECONNECT_MAX_MS = 15000L
        private const val MAX_FRAME_BYTES = 1024 * 1024
    }

    data class Sample(val service: String, val frame: CompactFrame, val receivedAtMs: Long)

    private val ownerJob = SupervisorJob(scope?.coroutineContext?.get(Job))
    private val workScope = CoroutineScope(
        (scope?.coroutineContext ?: Dispatchers.Default) + Dispatchers.Default + ownerJob,
    )
    private val lock = Any()
    private val samples = mutableMapOf<String, Sample>()
    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var url: String = ""
    private var stopped = true
    private var attempts = 0
    private var negotiated = false
    @Volatile private var rxHzWindowStartMs = 0L
    @Volatile private var rxHzFrames = 0
    @Volatile private var rxLastFrameMs = 0L
    @Volatile private var rxMeasuredHz = 0f

    fun measuredHz(): Float {
        val now = System.currentTimeMillis()
        return if (rxLastFrameMs > 0L && (now - rxLastFrameMs) < 2500L) rxMeasuredHz else 0f
    }

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

    /** host 支持 `192.168.1.11` / `192.168.1.11:7000` / `[fe80::1]` */
    fun start(host: String) = synchronized(lock) {
        val cleaned = host.trim().removePrefix("ws://").removePrefix("wss://").substringBefore('/')
        require(cleaned.isNotEmpty()) { "empty device host" }
        val built = okhttp3.HttpUrl.Builder().scheme("http")
            .host(cleaned.removeSuffix(":7000").removeSurrounding("[", "]")).port(7000)
            .addPathSegments("ws/compact_state")
            .addQueryParameter("services", SERVICES.joinToString(","))
            .build().toString().replaceFirst("http://", "ws://")
        if (!stopped && url == built) return@synchronized
        closeLocked()
        url = built
        stopped = false
        attempts = 0
        _lastError.value = null
        connectLocked()
    }

    fun stop() = synchronized(lock) {
        stopped = true
        closeLocked()
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    /** 取某个服务最近一帧；超过 [maxAgeMs] 视为过期返回 null。 */
    fun latest(service: String, maxAgeMs: Long = DEFAULT_TTL_MS): CompactFrame? = synchronized(lock) {
        val sample = samples[service] ?: return@synchronized null
        val age = System.currentTimeMillis() - sample.receivedAtMs
        return@synchronized if (age in 0..maxAgeMs) sample.frame else null
    }

    fun latestAgeMs(service: String): Long = synchronized(lock) {
        val sample = samples[service] ?: return@synchronized -1L
        System.currentTimeMillis() - sample.receivedAtMs
    }

    fun isConnected(): Boolean = synchronized(lock) { negotiated && !stopped }

    fun debugSnapshot(): JSONObject = synchronized(lock) {
        val now = System.currentTimeMillis()
        JSONObject().apply {
            put("state", _connectionState.value.name)
            put("url", url.ifEmpty { "-" })
            put("negotiated", negotiated)
            put("attempts", attempts)
            put("error", _lastError.value ?: JSONObject.NULL)
            put("services", JSONObject().apply {
                SERVICES.forEach { service ->
                    val sample = samples[service]
                    put(service, if (sample == null) -1 else now - sample.receivedAtMs)
                }
            })
        }
    }

    private fun closeLocked() {
        reconnectJob?.cancel()
        reconnectJob = null
        socket?.cancel()
        socket = null
        negotiated = false
        samples.clear()
    }

    private fun connectLocked() {
        if (stopped || url.isEmpty()) return
        _connectionState.value = if (attempts == 0) ConnectionState.CONNECTING else ConnectionState.RECONNECTING
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                Log.d(TAG, "compact_state connected: $url")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                synchronized(lock) {
                    if (stopped) return@synchronized
                    try {
                        val json = JSONObject(text)
                        val offered = json.optJSONArray("services")
                        if (json.optString("mode") != "carrot-state-v1" || offered == null) {
                            failLocked("unexpected hello: ${text.take(120)}")
                            return@synchronized
                        }
                        val offeredNames = mutableSetOf<String>()
                        for (i in 0 until offered.length()) offeredNames.add(offered.optString(i))
                        val missing = SERVICES.filter { it !in offeredNames }
                        if (missing.isNotEmpty()) {
                            // 不算致命：只订阅交集，但要把缺的服务记下来
                            Log.w(TAG, "CP 未提供这些服务: $missing")
                        }
                        negotiated = true
                        attempts = 0
                        _lastError.value = null
                        _connectionState.value = ConnectionState.CONNECTED
                    } catch (error: Exception) {
                        failLocked("malformed hello: ${error.message}")
                    }
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                synchronized(lock) {
                    if (stopped || !negotiated) return@synchronized
                    if (data.size !in 4..MAX_FRAME_BYTES) {
                        failLocked("invalid frame length ${data.size}")
                        return@synchronized
                    }
                    try {
                        val now = System.currentTimeMillis()
                        var sawModelV2 = false
                        var sawCarState = false
                        CompactStateDecoder.decode(data).forEach { frame ->
                            samples[frame.service] = Sample(frame.service, frame, now)
                            if (frame.service == "modelV2") sawModelV2 = true
                            else if (frame.service == "carState") sawCarState = true
                        }
                        // 以 modelV2 视觉感知频率(20Hz)为基准；无 modelV2 时才退回 carState（封顶 20Hz）
                        val hasRecentModel = samples["modelV2"]?.let { (now - it.receivedAtMs) < 1500L } == true
                        if (sawModelV2 || (!hasRecentModel && sawCarState)) {
                            rxLastFrameMs = now
                            if (rxHzWindowStartMs == 0L) rxHzWindowStartMs = now
                            rxHzFrames++
                            val dt = now - rxHzWindowStartMs
                            if (dt >= 1000L) {
                                rxMeasuredHz = ((rxHzFrames * 1000f) / dt.toFloat()).coerceAtMost(20f)
                                rxHzWindowStartMs = now
                                rxHzFrames = 0
                            }
                        }
                    } catch (error: CompactDecodeException) {
                        // 单帧解码失败不该拆连接，但要留痕
                        _lastError.value = "decode: ${error.message}"
                        Log.w(TAG, "compact decode failed: ${error.message}")
                    }
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(code, reason)
                synchronized(lock) { if (!stopped) scheduleReconnectLocked("closing $code") }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                synchronized(lock) { if (!stopped) scheduleReconnectLocked("closed $code") }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                synchronized(lock) { if (!stopped) scheduleReconnectLocked("failure ${t.message}") }
            }
        })
    }

    private fun failLocked(message: String) {
        _lastError.value = message
        Log.w(TAG, message)
        socket?.cancel()
        socket = null
        negotiated = false
        scheduleReconnectLocked(message)
    }

    private fun scheduleReconnectLocked(reason: String) {
        if (stopped) return
        _lastError.value = reason
        negotiated = false
        socket?.cancel()
        socket = null
        if (reconnectJob != null) return
        attempts = (attempts + 1).coerceAtMost(10)
        _connectionState.value = ConnectionState.RECONNECTING
        val delayMs = (RECONNECT_BASE_MS * (1L shl (attempts - 1).coerceAtMost(4)))
            .coerceAtMost(RECONNECT_MAX_MS)
        reconnectJob = workScope.launch {
            delay(delayMs)
            synchronized(lock) {
                reconnectJob = null
                if (!stopped) connectLocked()
            }
        }
    }

    fun close() {
        stop()
        workScope.cancel()
    }
}
