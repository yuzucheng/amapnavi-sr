package com.carrot.amapnavi

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val NOW_TIME_FMT = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
}

fun nowTimeStr(): String = NOW_TIME_FMT.get()!!.format(Date())
