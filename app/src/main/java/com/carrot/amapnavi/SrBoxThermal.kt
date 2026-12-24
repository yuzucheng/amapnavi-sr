package com.carrot.amapnavi

import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.File

/** The Bengal box firmware may still report THERMAL_STATUS_NONE above 80 C.
 * Only sample known CPU sensors from the background SR state builder.
 * Unknown hardware, labels and inaccessible sysfs keep the normal path. */
internal object SrBoxThermal {
    private val sensors by lazy {
        if (Build.VERSION.SDK_INT < 31 || Build.DEVICE != "bengal_515" ||
            Build.SOC_MODEL != "SM6225" || Build.BOARD != "bengal") return@lazy emptyList<File>()
        (7..13).mapNotNull { id ->
            val dir=File("/sys/class/thermal/thermal_zone$id")
            val type=runCatching { File(dir,"type").readText().trim() }.getOrNull()
            if(type?.startsWith("cpu")==true) File(dir,"temp") else null
        }
    }
    @Volatile var level=0
        private set
    private var next=0L
    private var cool=0
    @Synchronized fun sample():Int {
        val now=SystemClock.elapsedRealtime()
        if(now<next)return level
        next=now+1500
        if(sensors.isEmpty())return 0
        val peak=sensors.mapNotNull { file ->
            runCatching { file.readText().trim().toInt() }.getOrNull()?.takeIf { it in 10000..125000 }
        }.maxOrNull()
        if(peak==null){ next=now+30000;level=0;return 0 }
        val before=level
        // Hysteresis prevents visible oscillation while crossing a threshold.
        when {
            peak>=78500 -> { level=2;cool=0 }
            level==0 && peak>=73000 -> { level=1;cool=0 }
            level>0 && peak<(if(level==2) 73000 else 68000) -> {
                if(++cool>=4){ level--;cool=0 }
            }
            else -> cool=0
        }
        if(level!=before)Log.i("SrGpu","Box thermal level=$level cpu=$peak")
        return level
    }
}
