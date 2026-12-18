package com.carrot.amapnavi.cpv2

/**
 * 灯态合成。
 *
 * 原实现（navipilot）优先用 CAN 相位（7711 世界量），CAN 不可用时才回退高德 60073 灯态。
 * 本次移植范围不含 7711 世界量通道（A+B+C 纯 CP 链路），因此这里只保留高德一侧：
 * 有 60073 灯态就原样下发，没有就撤销整条 traffic_signal 流。
 *
 * 预留：以后接入车端灯态时，把世界量作为优先级更高的入参传进来即可，
 * 但**不能**借用高德的方向/倒计时去补车端灯态，也不能把停止线距离写成灯距。
 */
object TrafficSignalComposer {

    /**
     * @param amap 高德 60073 解析出的导航灯组（可能为 null）
     * @return 合成后的灯态；null = 没有可用相位，整条流应撤销
     */
    fun compose(amap: TrafficSignalData?): TrafficSignalData? = amap

    /** 诊断用：这一帧最终采用的是哪一侧 */
    fun chosenSource(amap: TrafficSignalData?): String = if (amap != null) "amap" else "none"
}
