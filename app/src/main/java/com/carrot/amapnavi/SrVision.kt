package com.carrot.amapnavi

import ai.onnxruntime.*
import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.PowerManager
import com.carrot.lane.SegResult
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// Only immutable copies leave the lane thread. Never retain a pooled segmentation mask.
internal object SrVision {
    private external fun preferEfficiencyCores(): Boolean
    private val isBox = Build.VERSION.SDK_INT >= 31 && Build.DEVICE == "bengal_515" &&
        Build.SOC_MODEL == "SM6225" && Build.BOARD == "bengal"
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            if (isBox) {
                val efficient = runCatching {
                    System.loadLibrary("sr_worker")
                    preferEfficiencyCores()
                }.getOrDefault(false)
                android.util.Log.i("SrVision","Efficiency cores: $efficient")
            }
            task.run()
        }, "SR-Perception")
    }
    private val busy = AtomicBoolean()
    private val canvasBitmap by lazy { Bitmap.createBitmap(416,416,Bitmap.Config.ARGB_8888) }
    private val canvas by lazy { Canvas(canvasBitmap) }
    private val paint by lazy { Paint(Paint.FILTER_BITMAP_FLAG) }
    private val pixels by lazy { IntArray(416*416) }
    private val input by lazy { ByteBuffer.allocateDirect(416*416*3*4).order(ByteOrder.nativeOrder()).asFloatBuffer() }
    private var session: OrtSession? = null
    private var laneSession: OrtSession? = null
    private var retryLane = 0L
    private fun open(ctx: Context, name: String) = OrtSession.SessionOptions().use { opts ->
        opts.setIntraOpNumThreads(1)
        opts.addConfigEntry("session.intra_op.allow_spinning","0")
        OrtEnvironment.getEnvironment().createSession(ctx.assets.open("vision/$name.onnx").use { it.readBytes() },opts)
    }

    // Vehicle and LSTR run sequentially on the same worker.
    private val gpuOutput by lazy { FloatBuffer.allocate(48*7) }
    private fun outputs(ctx: Context, kind: SrGpu.Model, tensor: OnnxTensor): Pair<FloatBuffer,FloatBuffer> {
        SrGpu.infer(ctx,kind,input) { gpuOutput }?.let { values ->
            // OpenCL 稳定接管后释放闲置 CPU ONNX Session，节省 Native 内存
            if (SrGpu.isReady(kind)) {
                if (kind==SrGpu.Model.LSTR) {
                    laneSession?.let { runCatching { it.close() }; laneSession = null }
                } else {
                    session?.let { runCatching { it.close() }; session = null }
                }
            }
            val a=values.duplicate().apply { limit(kind.n) }
            values.limit(kind.n+kind.m)
            values.position(kind.n)
            return a to values.slice()
        }
        val model=if(kind==SrGpu.Model.LSTR) {
            laneSession ?: open(ctx,"lstr").also { laneSession=it }
        } else {
            session ?: open(ctx,"vehicle").also { session=it }
        }
        return model.run(mapOf("images" to tensor)).use { out ->
            val first=out[0] as OnnxTensor
            val second=out[1] as OnnxTensor
            SrGpu.check(ctx,kind,input,first,second)
            first.floatBuffer to second.floatBuffer
        }
    }

    private fun inferLanes(ctx: Context, tensor: OnnxTensor): JSONArray {
        val (logits,curves)=outputs(ctx,SrGpu.Model.LSTR,tensor)
        val rows=JSONArray()
        repeat(7) { i ->
            val margin=logits.get(2*i+1)-logits.get(2*i)
            if (margin>=1.4f) {
                val row=JSONArray()
                repeat(8) { col -> row.put(curves.get(8*i+col).toDouble()) }
                rows.put(row)
            }
        }
        return rows
    }
    @Volatile private var next = 0L
    @Volatile private var frame: JSONObject? = null
    @Volatile private var detection: JSONObject? = null

    fun snapshot(): JSONObject? {
        val f = frame ?: return null
        val now = System.currentTimeMillis()
        if (!lane_detect || lane_detect_enable <= 0 || now-f.getLong("stamp") !in 0..3000L) return null
        val result = JSONObject().put("lines", f.getJSONArray("lines")).put("stamp", f.getLong("stamp")).put("rgb", f.getBoolean("rgb"))
        detection?.let {
            if (it.getBoolean("rgb")==f.getBoolean("rgb") && now-it.getLong("stamp") in 0..3000L)
                result.put("d",it)
        }
        return result
    }

    fun cameraReady(image: Bitmap): Boolean {
        // The C3 server returns an all-black (or flat gray placeholder) JPEG while camera is offline.
        var minL = 255
        var maxL = 0
        for (y in 1..12) for (x in 1..12) {
            val p = image.getPixel(x*image.width/13,y*image.height/13)
            val l = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3
            if (l < minL) minL = l
            if (l > maxL) maxL = l
        }
        val visible = maxL > 8 && (maxL - minL) >= 12
        if (!visible) { frame=null; detection=null }
        return visible
    }

    fun offer(ctx: Context, image: Bitmap, masks: List<SegResult>, stamp: Long, rgb: Boolean) {
        val lines = JSONArray()
        for (r in masks) {
            if (r.classId !in listOf(0,1,2,5) || r.score < .35f) continue
            val line = JSONArray().put(r.classId).put((100*r.score).toInt())
            for (y in 50..100 step 2) {
                var count = 0
                var sum = 0
                for (x in 0..103) if (r.mask[y*104+x].toInt()>0) { count++; sum+=x }
                line.put(if(count in 1..12) sum/count else -1)
            }
            lines.put(line)
        }
        frame = JSONObject().put("stamp",stamp).put("rgb",rgb).put("lines",lines)
        if (stamp < next || busy.get()) return
        val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (power.isPowerSaveMode || (Build.VERSION.SDK_INT>=29 && power.currentThermalStatus>=PowerManager.THERMAL_STATUS_SEVERE)) return
        if (!busy.compareAndSet(false,true)) return
        try {
            // RGB is a full 1928x1208 feed squeezed into 416². Gray is a square crop.
            val pad = if(rgb) 78 else 0
            if(rgb) canvas.drawColor(Color.rgb(128,128,128))
            canvas.drawBitmap(image,null,Rect(0,pad,416,416-pad),paint)
            canvasBitmap.getPixels(pixels,0,416,0,0,416,416)
        } catch(e:Exception) {
            busy.set(false)
            throw e
        }
        worker.execute {
            try {
                val start = System.currentTimeMillis()
                val env = OrtEnvironment.getEnvironment()
                val result=JSONObject().put("stamp",stamp).put("rgb",rgb)
                val buffer = input
                buffer.clear()
                for (shift in intArrayOf(16,8,0))
                    for (p in pixels) buffer.put(((p shr shift) and 255)/255f)
                buffer.rewind()
                val boxes = JSONArray()
                OnnxTensor.createTensor(env,buffer,longArrayOf(1,3,416,416)).use { tensor ->
                    run {
                        val buf = outputs(ctx,SrGpu.Model.VEHICLE,tensor).first
                        while (buf.remaining()>=6) {
                            val i=buf.position()
                            if (buf.get(i+4)<.30f) break
                            repeat(6) { j ->
                                val raw=buf.get()
                                val value=if(rgb && (j==1 || j==3)) (raw-78)*1.6f else raw
                                boxes.put((value*100).toInt()/100.0)
                            }
                        }
                    }
                    val afterCars=System.currentTimeMillis()
                    result.put("ms",afterCars-start).put("objects",boxes)
                    // Lane count & ego-lane (LSTR) is highest priority: run every frame
                    if (rgb && start>=retryLane && afterCars-stamp<1250L) {
                        try {
                            result.put("curves",inferLanes(ctx,tensor))
                            result.put("laneMs",System.currentTimeMillis()-afterCars)
                        } catch (e:Exception) {
                            retryLane=start+30000
                            android.util.Log.w("SrVision","LSTR unavailable",e)
                        }
                    }
                }
                val ms = System.currentTimeMillis()-start
                detection=result
                // Keep generous GPU headroom for LANE (dashed/solid) so LANE never times out
                val gpuFast = SrGpu.isReady(SrGpu.Model.VEHICLE)
                val base=if (gpuFast) maxOf(950L,ms+450L) else if (isBox) maxOf(1000L,ms*2) else maxOf(850L,ms*3)
                val warm=Build.VERSION.SDK_INT>=29 && power.currentThermalStatus>=PowerManager.THERMAL_STATUS_MODERATE
                next=start+when {
                    SrBoxThermal.level==2 -> maxOf(base,1550L)
                    warm || SrGpu.busy() || SrBoxThermal.level==1 -> maxOf(base,1200L)
                    else -> base
                }
            } catch(e:Exception) {
                next=System.currentTimeMillis()+30000
                android.util.Log.w("SrVision","Vehicle model unavailable",e)
            } finally { busy.set(false) }
        }
    }
}
