package com.carrot.amapnavi

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class DeviceAdapter(private val onItemClick: (DeviceInfo) -> Unit) :
    RecyclerView.Adapter<DeviceAdapter.ViewHolder>() {

    private var data: List<DeviceInfo> = emptyList()

    // IP 扫描模式：与"查找设备"(UDP 广播发现)共用同一个列表，两种模式互斥切换
    private var ipMode = false
    private val ips = mutableListOf<LanIpScanner.Result>()

    /** 设备模式：显示"查找设备"发现的设备 */
    fun updateData(newData: List<DeviceInfo>) {
        ipMode = false
        data = newData
        notifyDataSetChanged()
    }

    /** 切到 IP 模式并清空列表(开始新一轮 IP 扫描时调用) */
    fun beginIpMode() {
        ipMode = true
        ips.clear()
        notifyDataSetChanged()
    }

    /** IP 模式：扫到一台就追加一台，按 IP 末位排序 */
    fun addIp(result: LanIpScanner.Result) {
        if (!ipMode) return
        if (ips.any { it.ip == result.ip }) return
        ips.add(result)
        ips.sortBy { it.ip.substringAfterLast('.').toIntOrNull() ?: 0 }
        notifyDataSetChanged()
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvInfo: TextView = view.findViewById(R.id.tvDeviceInfo)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_device, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        if (ipMode) {
            val r = ips[position]
            val tail = if (r.port > 0) "tcp:${r.port}" else "本机"
            holder.tvInfo.text = "${r.ip}    ${r.ms}ms    $tail"
            holder.tvInfo.setOnClickListener {
                // 复用设备项点击逻辑(打开 http://ip)，本机/无端口时按 80 兜底
                onItemClick(
                    DeviceInfo(
                        device_id = "", device = "ip", version = "",
                        ip = r.ip, port = if (r.port > 0) r.port else 80,
                        board = -1, registered = -1, detect_side = 0
                    )
                )
            }
            return
        }

        val d = data[position]

        // ---- 设备类型转中文 ----
        val deviceCn = when (d.device) {
            "lidar" -> "激光雷达"
            "blinker" -> "控灯模块"
            "camera" -> "摄像头"
            else -> d.device
        }
        val detectText =
            if (d.device == "lidar" || d.device == "camera") {
                when (d.detect_side) {
                    1 -> "左侧"
                    2 -> "右侧"
                    3 -> "左右两侧"
                    else -> ""
                }
            } else {
                ""
            }

        holder.tvInfo.text =
            "${d.ip}:${d.port} | ${d.device_id} | v${d.version} | board=${d.board}" +
                    (if (d.registered >= 0) " | ${if (d.registered == 1) "已注册" else "未注册"}" else "") +
                    (if (deviceCn.isNotEmpty()) " | $deviceCn" else "") +
                    (if (detectText.isNotEmpty()) " | $detectText" else "")

        holder.tvInfo.setOnClickListener {
            onItemClick(d)
        }
    }

    override fun getItemCount(): Int = if (ipMode) ips.size else data.size
}
