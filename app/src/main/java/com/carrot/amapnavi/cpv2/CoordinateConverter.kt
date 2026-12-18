package com.carrot.amapnavi.cpv2

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 坐标系转换（移植自 navipilot `CoordinateConverter.kt`）。
 *
 * 内部约定：**向 CP 下发的位置一律 WGS-84**。高德给的是 GCJ-02（火星坐标），
 * 直接当 WGS-84 发出去在国内会偏几百米，所以 vehicle 流必须先转。
 */
object CoordinateConverter {
    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323

    private const val LAT_MIN = 0.8293
    private const val LAT_MAX = 55.8271
    private const val LON_MIN = 72.004
    private const val LON_MAX = 137.8347

    fun isInChina(lat: Double, lon: Double): Boolean =
        lon in LON_MIN..LON_MAX && lat in LAT_MIN..LAT_MAX

    fun wgs84ToGcj02(wgsLat: Double, wgsLon: Double): Pair<Double, Double> {
        if (!isInChina(wgsLat, wgsLon)) return Pair(wgsLat, wgsLon)
        val delta = delta(wgsLat, wgsLon)
        return Pair(wgsLat + delta.first, wgsLon + delta.second)
    }

    /** 迭代法求逆变换，最多 10 次，收敛到 1e-9 度（约 0.1 毫米）。 */
    fun gcj02ToWgs84(gcjLat: Double, gcjLon: Double): Pair<Double, Double> {
        if (!isInChina(gcjLat, gcjLon)) return Pair(gcjLat, gcjLon)
        var wgsLat = gcjLat
        var wgsLon = gcjLon
        for (i in 0 until 10) {
            val back = wgs84ToGcj02(wgsLat, wgsLon)
            val dLat = gcjLat - back.first
            val dLon = gcjLon - back.second
            wgsLat += dLat
            wgsLon += dLon
            if (abs(dLat) < 1e-9 && abs(dLon) < 1e-9) break
        }
        return Pair(wgsLat, wgsLon)
    }

    private fun delta(lat: Double, lon: Double): Pair<Double, Double> {
        val dLat = transformLat(lon - 105.0, lat - 35.0)
        val dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        val deltaLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * PI)
        val deltaLon = (dLon * 180.0) / (A / sqrtMagic * cos(radLat) * PI)
        return Pair(deltaLat, deltaLon)
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLon(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }
}
