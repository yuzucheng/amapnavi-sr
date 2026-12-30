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
    @Volatile private var remoteStampMs = 0L
    @Volatile private var remoteSeqStamp = 0L
    @Volatile private var remoteDetUntil = 0L
    @Volatile private var remoteLaneUntil = 0L
    private var lastCones = JSONArray()
    private var lastConeMs = 0L
    private var lastCurves: JSONArray? = null
    private var lastCurvesMs = 0L
    private val coneGpuOutput by lazy { FloatBuffer.allocate(16 * 7) }
    // App 优先 + C3 按需兜底防震荡状态机（20s 启动评估 + 迟滞双阈值 + 120s 锁定驻留，绝不胡切）
    @Volatile private var offloadLaneWanted = false
    private var firstOfferMs = 0L
    private var offloadLockUntil = 0L
    private var offloadRecoverStreak = 0
    // 动态算力分级（4 档渐进平滑降级，默认让车机/手机直接试跑满 4 模型）：
    //   0 = 全速档 (高配车机/手机: VEHICLE < 260ms -> 全 4 模型高刷)
    //   1 = 均衡档 (中配如 6225: 260~750ms -> 全 4 模型稳态跑满: LANE+VEHICLE+LSTR隔帧缓存+CONE每3拍)
    //   2 = 省算力档 (连续 6 拍 >750ms 或温控2级 -> 先停 CONE/LSTR，同时向 C3 按需借 LANE 算力)
    //   3 = 极端保底档 (仅连续 6 拍 >1300ms 或严重过热/省电 -> 临时停 VEHICLE，保虚实线)
    @Volatile var localTier: Int = 1
        private set
    private var slowStreak = 0
    private var fastStreak = 0
    private var localTick = 0
    private var tierProbeAt = 0L

    fun wantC3Lane(nowMs: Long = System.currentTimeMillis()): Boolean = offloadLaneWanted

    /** 注入来自 C3 GPU (/vision.json) 的原生高清感知结果，对齐本地时钟，避免盒端重复推理。 */
    fun injectRemote(payload: JSONObject, nowMs: Long): Boolean {
        if (!payload.optBoolean("ready", false)) return false
        val c3Stamp = payload.optLong("stamp", 0L)
        if (c3Stamp <= 0L) return false
        val hasLane = payload.optBoolean("hasLane", false)
        // 同一帧不重复覆盖 stamp，防止 sr-vision.js 把相同检测误判为新一帧
        val isNewFrame = c3Stamp != remoteSeqStamp
        if (isNewFrame) {
            remoteSeqStamp = c3Stamp
            remoteStampMs = nowMs
        }
        val useStamp = if (remoteStampMs > 0L) remoteStampMs else nowMs
        val rgb = payload.optBoolean("rgb", true)
        val srcTag = payload.optString("src", "c3")
        if (hasLane) {
            val lines = payload.optJSONArray("lines") ?: JSONArray()
            frame = JSONObject()
                .put("stamp", useStamp)
                .put("rgb", rgb)
                .put("src", srcTag)
                .put("lines", lines)
            remoteLaneUntil = nowMs + 3500L
        }
        payload.optJSONObject("d")?.let { d ->
            val dCopy = JSONObject(d.toString())
            dCopy.put("stamp", useStamp)
            dCopy.put("rgb", rgb)
            detection = dCopy
            remoteDetUntil = nowMs + 3500L
        }
        return isNewFrame
    }

    fun isRemoteLaneActive(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs < remoteLaneUntil

    private fun inferCones(ctx: Context, rgb: Boolean): JSONArray? {
        val values = SrGpu.infer(ctx, SrGpu.Model.CONE, input) { coneGpuOutput } ?: return null
        val out = JSONArray()
        val buf = values.duplicate().apply { rewind(); limit(SrGpu.Model.CONE.n) }
        while (buf.remaining() >= 6) {
            val l = buf.get()
            val rawT = buf.get()
            val r = buf.get()
            val rawB = buf.get()
            val score = buf.get()
            val cid = kotlin.math.round(buf.get()).toInt()
            if (score < 0.36f) continue
            if (cid != 6 && cid != 8) continue
            val t = if (rgb) (rawT - 78f) * 1.6f else rawT
            val b = if (rgb) (rawB - 78f) * 1.6f else rawB
            if (b < 155f || (r - l) < 4f) continue
            out.put((l * 100).toInt() / 100.0)
            out.put((t * 100).toInt() / 100.0)
            out.put((r * 100).toInt() / 100.0)
            out.put((b * 100).toInt() / 100.0)
            out.put((score * 100).toInt() / 100.0)
            out.put(cid.toDouble())
        }
        return out
    }

    fun snapshot(): JSONObject? {
        val f = frame ?: return null
        val now = System.currentTimeMillis()
        if (!lane_detect || lane_detect_enable <= 0 || now-f.getLong("stamp") !in 0..5000L) return null
        val result = JSONObject().put("lines", f.getJSONArray("lines")).put("stamp", f.getLong("stamp")).put("rgb", f.getBoolean("rgb"))
        val src = when {
            now < remoteDetUntil -> f.optString("src", "egpu")
            now < remoteLaneUntil -> "hybrid"
            localTier == 3 -> "lane_only"
            localTier == 2 -> "local_eco"
            localTier == 0 -> "local_hi"
            else -> "local_mid"
        }
        result.put("src", src)
        detection?.let {
            if (it.getBoolean("rgb")==f.getBoolean("rgb") && now-it.getLong("stamp") in 0..6000L)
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
        // 三芯分工模式（C3 负责虚实线时）：不覆盖 C3 写入的 lines，只全速跑 VEHICLE + LSTR + CONE
        if (stamp >= remoteLaneUntil) {
            frame = JSONObject().put("stamp",stamp).put("rgb",rgb).put("lines",lines)
        }
        // 外置显卡/C3 正在推送全量检测时，App 彻底休眠不跑本地 VEHICLE/LSTR/CONE
        if (stamp < remoteDetUntil || stamp < next || busy.get()) return
        val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (power.isPowerSaveMode || (Build.VERSION.SDK_INT>=29 && power.currentThermalStatus>=PowerManager.THERMAL_STATUS_SEVERE)) {
            localTier = 3
            return
        }
        if (firstOfferMs == 0L) firstOfferMs = stamp
        // 极端保底档：每 20 秒探测 1 帧，降温/恢复后逐级升回省算力档
        if (localTier == 3) {
            if (SrBoxThermal.level >= 2 || stamp < tierProbeAt) return
            tierProbeAt = stamp + 20_000L
        }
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
                    val carMs = afterCars - start
                    result.put("ms",carMs).put("objects",boxes)
                    val gpuWarming = SrGpu.busy() || (!SrGpu.isReady(SrGpu.Model.VEHICLE) && afterCars - firstOfferMs < 45_000L)
                    if (gpuWarming) {
                        // OpenCL 首次编译预热期间走的是临时 CPU 兜底，绝不计入降级或误触发 C3 借算力
                        slowStreak = 0
                        fastStreak = 0
                    } else if (carMs > 1300L || SrBoxThermal.level >= 2) {
                        slowStreak++
                        fastStreak = 0
                        if (slowStreak >= 6 || SrBoxThermal.level >= 2) {
                            localTier = minOf(3, localTier + 1)
                            slowStreak = 0
                            if (localTier == 3) tierProbeAt = afterCars + 20_000L
                        }
                    } else if (carMs > 750L) {
                        slowStreak++
                        fastStreak = 0
                        if (slowStreak >= 6 && localTier < 2) {
                            localTier = 2
                            slowStreak = 0
                        } else if (localTier == 3) {
                            localTier = 2
                            slowStreak = 0
                        }
                    } else if (carMs < 260L && SrBoxThermal.level <= 1) {
                        fastStreak++
                        slowStreak = 0
                        if (fastStreak >= 4) {
                            localTier = maxOf(0, localTier - 1)
                            fastStreak = 0
                        }
                    } else {
                        slowStreak = 0
                        fastStreak = 0
                        if (localTier >= 2) localTier = 1
                    }
                    // 防胡切 3 道锁：GPU 就绪后 20s 评估期 + 迟滞双阈值 + 120s 锁定驻留
                    if (!gpuWarming && firstOfferMs > 0L && afterCars - firstOfferMs >= 20_000L && afterCars >= offloadLockUntil) {
                        if (!offloadLaneWanted && localTier >= 2) {
                            offloadLaneWanted = true
                            offloadLockUntil = afterCars + 120_000L
                            offloadRecoverStreak = 0
                            android.util.Log.i("SrVision", "Local tier=$localTier (${carMs}ms), requesting C3 LANE offload (locked 120s)")
                        } else if (offloadLaneWanted && carMs < 260L && SrBoxThermal.level == 0) {
                            offloadRecoverStreak++
                            if (offloadRecoverStreak >= 10) {
                                offloadLaneWanted = false
                                offloadLockUntil = afterCars + 120_000L
                                offloadRecoverStreak = 0
                                android.util.Log.i("SrVision", "Local headroom ample (${carMs}ms), releasing C3 offload (locked 120s)")
                            }
                        } else if (offloadLaneWanted) {
                            offloadRecoverStreak = 0
                        }
                    }
                    // LSTR 策略：三芯分工或 0 档每帧跑；1 档隔帧跑并复用 3.5s 内缓存（4 图标常亮不闪烁）
                    localTick++
                    val hybridMode = start < remoteLaneUntil
                    val wantLstr = hybridMode || localTier == 0 || (localTier == 1 && (localTick % 2 == 0))
                    if (wantLstr && rgb && start>=retryLane && afterCars-stamp<1400L) {
                        try {
                            val c = inferLanes(ctx,tensor)
                            lastCurves = c
                            lastCurvesMs = System.currentTimeMillis()
                            result.put("curves", c)
                            result.put("laneMs", lastCurvesMs - afterCars)
                        } catch (e:Exception) {
                            retryLane=start+30000
                            android.util.Log.w("SrVision","LSTR unavailable",e)
                        }
                    } else if ((hybridMode || localTier <= 1) && lastCurves != null && afterCars - lastCurvesMs <= 8000L) {
                        result.put("curves", lastCurves)
                        result.put("laneMs", 0)
                    }
                    // CONE 雪糕桶/施工机械策略：0/1 档及分工模式每 3 拍跑 1 次（温控<=1均允许），复用缓存保持图标常亮
                    val wantCone = rgb && SrBoxThermal.level <= 1 && (hybridMode || localTier <= 1) && (localTick % 3 == 1)
                    if (wantCone) {
                        inferCones(ctx, rgb)?.let {
                            lastCones = it
                            lastConeMs = System.currentTimeMillis()
                        }
                    }
                    if ((hybridMode || localTier <= 1) && (lastConeMs > 0L || SrGpu.isReady(SrGpu.Model.CONE))) {
                        result.put("cones", lastCones)
                    }
                }
                val ms = System.currentTimeMillis()-start
                detection=result
                val gpuFast = SrGpu.isReady(SrGpu.Model.VEHICLE)
                val hybridFast = start < remoteLaneUntil
                val base = when {
                    hybridFast -> maxOf(520L, ms + 180L) // 三芯分工：甩掉 LANE 后全速 ~1.8Hz！
                    localTier == 0 -> maxOf(480L, ms + 220L)
                    localTier == 1 -> if (gpuFast) maxOf(780L, ms + 320L) else maxOf(1000L, ms * 2)
                    localTier == 2 -> maxOf(1500L, ms + 600L)
                    else -> 3000L
                }
                val warm=Build.VERSION.SDK_INT>=29 && power.currentThermalStatus>=PowerManager.THERMAL_STATUS_MODERATE
                next=start+when {
                    SrBoxThermal.level==2 -> maxOf(base,1550L)
                    warm || SrGpu.busy() || SrBoxThermal.level==1 -> maxOf(base,1150L)
                    else -> base
                }
            } catch(e:Exception) {
                next=System.currentTimeMillis()+30000
                android.util.Log.w("SrVision","Vehicle model unavailable",e)
            } finally { busy.set(false) }
        }
    }
}
