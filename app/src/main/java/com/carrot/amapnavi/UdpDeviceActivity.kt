package com.carrot.amapnavi

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*

class UdpDeviceActivity : AppCompatActivity() {

    private lateinit var recyclerView: RecyclerView
    private lateinit var tvJsonLog: TextView
    private lateinit var scrollJson: ScrollView
    private lateinit var adapter: DeviceAdapter
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnScanIp: Button
    private lateinit var btnScanDevice: Button
    private lateinit var tvStatus: TextView

    private var scanJob: Job? = null
    // IP 扫描进行中标志：扫描结束后 IO 线程仍可能有排队的进度回调，
    // 不加这个标志它们会把按钮文字从"查找IP"又改回"扫描中 100%"
    private var ipScanActive = false

    private var uiUpdateJob: Job? = null
    private var top_pad_dp = 5

    fun setTopPaddingDp(view: View, dp: Int) {
        val px = (dp * view.resources.displayMetrics.density).toInt()
        view.setPadding(
            view.paddingLeft,
            px,
            view.paddingRight,
            view.paddingBottom
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_udp_client)

        recyclerView = findViewById(R.id.rvDevices)
        tvJsonLog = findViewById(R.id.tvJsonLog)
        scrollJson = tvJsonLog.parent as ScrollView

        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnScanIp = findViewById(R.id.btnScanIp)
        btnScanDevice = findViewById(R.id.btnScanDevice)
        tvStatus = findViewById(R.id.tvStatus)

        // ===== 初始状态 =====
        btnStart.isEnabled = true       // 查找按钮可用
        btnStop.isEnabled = false       // 停止按钮不可用

        tvJsonLog.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
        scrollJson.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE

        val prefs = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
        top_pad_dp = if (prefs.contains("top_pad_dp")) {
            prefs.getInt("top_pad_dp", 5)
        } else {
            5
        }
        val container = findViewById<LinearLayout>(R.id.containerLinearLayout)
        setTopPaddingDp(container, top_pad_dp)

        adapter = DeviceAdapter { device ->
            val port = 80  // lidar 固定端口 80
            val intent = Intent(this, WebViewActivity::class.java)
            intent.putExtra("url", "http://${device.ip}:$port")
            startActivity(intent)
        }

        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        // 点击“查找”：切回设备列表模式(会中断正在进行的 IP 扫描/遍历查找)
        btnStart.setOnClickListener {
            cancelAllScans()
            tvStatus.text = "设备列表："

            UdpDeviceManager.start()
            startUiUpdateJob()

            // ===== 状态控制 =====
            btnStart.isEnabled = false   // 查找按钮禁用
            btnStop.isEnabled = true     // 停止按钮启用
        }

        // 点击“停止”
        btnStop.setOnClickListener {
            cancelAllScans()
            adapter.updateData(emptyList())
            tvStatus.text = "设备列表："

            // ===== 状态控制 =====
            btnStart.isEnabled = true    // 查找按钮启用
            btnStop.isEnabled = false    // 停止按钮禁用
        }

        // 点击“查找IP”：扫描本机所在 /24 网段的全部 IP，结果直接列在下方列表里
        btnScanIp.setOnClickListener {
            // 先停掉其它查找：UDP 查找每 500ms 刷新列表，会把 IP 结果覆盖掉
            cancelAllScans()
            btnStart.isEnabled = true
            btnStop.isEnabled = false
            scanLanIps()
        }

        // 点击“遍历查设备”：广播被禁时的兜底 —— TCP 扫出在线 IP，再逐个单播 getinfo 识别设备
        btnScanDevice.setOnClickListener {
            cancelAllScans()
            btnStart.isEnabled = true
            btnStop.isEnabled = false
            scanDevicesByUnicast()
        }
    }

    /** 停掉所有查找任务(广播查找 / IP 扫描 / 遍历查找)，按钮恢复空闲态 */
    private fun cancelAllScans() {
        ipScanActive = false      // 让 IP 扫描残留的进度回调失效
        scanJob?.cancel()
        scanJob = null
        uiUpdateJob?.cancel()
        UdpDeviceManager.stop()

        btnScanIp.isEnabled = true
        btnScanIp.text = "查找IP"
        btnScanDevice.isEnabled = true
        btnScanDevice.text = "遍历查设备"
    }

    /**
     * 遍历查设备(广播被 AP 隔离/路由禁止时的兜底)：
     *   ① 对该网段 1~254 全部单播 getinfo(UDP 小包，几十毫秒发完)
     *   ② 设备回复由 UdpDeviceManager 的接收协程收进设备表
     *   ③ 轮询 3 秒刷新列表
     *
     * 注意：**不能先用 TCP 扫描筛候选** —— 激光雷达等设备只监听 UDP 4210、
     *   不开任何 TCP 端口，用 TCP 结果当候选会把它们全漏掉(实机验证过)。
     */
    private fun scanDevicesByUnicast() {
        if (scanJob?.isActive == true) return

        val localIp = LanIpScanner.localIpv4()
        if (localIp == null) {
            Toast.makeText(this, "无法获取本机 IP（未连接局域网？）", Toast.LENGTH_SHORT).show()
            return
        }
        val prefix = localIp.substringBeforeLast('.')

        adapter.updateData(emptyList())   // 切回设备模式并清空
        tvStatus.text = "遍历查找：正在向 $prefix.1~254 发送查询..."
        btnScanDevice.isEnabled = false
        btnScanDevice.text = "查询中..."

        scanJob = CoroutineScope(Dispatchers.Main).launch {
            // ① 全量单播。必须放 IO 线程：主线程做 UDP send 会抛 NetworkOnMainThreadException
            //    (之前就是这里被异常静默吞掉，导致一个包都没发出去)
            val sent = withContext(Dispatchers.IO) {
                UdpDeviceManager.ensureReceive()
                UdpDeviceManager.clearDevices()
                UdpDeviceManager.queryByUnicast((1..254).map { "$prefix.$it" }, localIp)
            }
            tvStatus.text = "遍历查找：已向 $sent 个地址发送查询，等待设备回复..."

            // ② 轮询接收(回复由 UdpDeviceManager 接收协程自动入库)
            repeat(6) {
                delay(500)
                val list = UdpDeviceManager.getDevices().values.toList()
                adapter.updateData(list)
                tvStatus.text = "遍历查找：已查 $sent 个地址，已发现 ${list.size} 台设备..."
            }

            val count = UdpDeviceManager.getDevices().size
            btnScanDevice.isEnabled = true
            btnScanDevice.text = "遍历查设备"
            tvStatus.text = "遍历查找：已查 $sent 个地址，识别到 $count 台设备"
            Toast.makeText(
                this@UdpDeviceActivity,
                "遍历查找完成：$count 台设备（已查 $sent 个地址）",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** 扫描本机所在网段(1~254)，结果实时追加到下方列表 */
    private fun scanLanIps() {
        if (scanJob?.isActive == true) return

        val localIp = LanIpScanner.localIpv4()
        if (localIp == null) {
            Toast.makeText(this, "无法获取本机 IP（未连接局域网？）", Toast.LENGTH_SHORT).show()
            return
        }
        val prefix = localIp.substringBeforeLast('.')

        // 切到 IP 列表模式(清空原来的设备项)
        adapter.beginIpMode()
        tvStatus.text = "IP 扫描：$prefix.0/24    扫描中 0%"

        ipScanActive = true
        btnScanIp.isEnabled = false
        btnScanIp.text = "扫描中 0%"

        scanJob = CoroutineScope(Dispatchers.Main).launch {
            val found = LanIpScanner.scan(
                prefix,
                onProgress = { done, total ->
                    // 回调在 IO 线程，切回主线程更新
                    val pct = done * 100 / total
                    runOnUiThread {
                        // 扫描结束/被取消后到达的回调直接丢弃，别把按钮文字改回去
                        if (!ipScanActive) return@runOnUiThread
                        btnScanIp.text = "扫描中 $pct%"
                        tvStatus.text = "IP 扫描：$prefix.0/24    扫描中 $pct%"
                    }
                },
                onFound = { r ->
                    // 扫到一台就往列表里加一台
                    runOnUiThread { if (ipScanActive) adapter.addIp(r) }
                }
            )

            // 运行到这里说明没被取消：先置回空闲态，再收尾
            ipScanActive = false

            // 本机通常没监听这些探测端口，单独补一条，保证"在线数"包含自己
            val localInList = found.any { it.ip == localIp }
            if (!localInList) adapter.addIp(LanIpScanner.Result(localIp, 0, 0))

            btnScanIp.isEnabled = true
            btnScanIp.text = "查找IP"

            val count = if (localInList) found.size else found.size + 1
            tvStatus.text = "IP 扫描：$prefix.0/24    在线 $count 台"
            Toast.makeText(this@UdpDeviceActivity, "扫描完成，在线 $count 台", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startUiUpdateJob() {
        uiUpdateJob?.cancel()

        uiUpdateJob = CoroutineScope(Dispatchers.Main).launch {
            while (isActive) {
                val list = UdpDeviceManager.getDevices().values.toList()
                adapter.updateData(list)

                if (BuildConfig.DEBUG) {
                    tvJsonLog.text = ""
                    for (dev in list) {

                        // ---- 新增：设备类型转中文 ----
                        val deviceCn = when (dev.device) {
                            "lidar" -> "激光雷达"
                            "blinker" -> "控灯模块"
                            "camera" -> "摄像头"
                            else -> dev.device
                        }

                        tvJsonLog.append(
                            "[${dev.ip}:${dev.port}] id=${dev.device_id} | v${dev.version} | board=${dev.board}" +
                                    (if (dev.registered >= 0) " | ${if (dev.registered == 1) "已注册" else "未注册"}" else "") +
                                    (if (deviceCn.isNotEmpty()) " | $deviceCn" else "") +
                                    "\n\n"
                        )
                    }
                    scrollJson.post { scrollJson.fullScroll(ScrollView.FOCUS_DOWN) }
                }

                delay(500)
            }
        }
    }

    override fun onDestroy() {
        ipScanActive = false
        uiUpdateJob?.cancel()
        scanJob?.cancel()
        // 必须停掉 UDP 会话：否则 5510 端口和接收协程会一直挂在后台，
        // 下次进页面点"查找设备"重新 bind 就会撞上自己上次没关的 socket
        UdpDeviceManager.stop()
        super.onDestroy()
    }
}
