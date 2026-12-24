package com.carrot.lane

import com.carrot.amapnavi.SrGpu
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import ai.onnxruntime.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.exp
import android.util.Log
import kotlin.math.max
import kotlin.math.min

//val inputSize = 640
//val protoSize = 160
val inputSize = 416
val protoSize = 104

// 调试：每帧打印输出张量形状（正式版关闭，避免日志 I/O 拖慢推理）
private const val DEBUG_SHAPE = false

// ----------------------------
// 数据结构
// ----------------------------
data class SegResult(
    val classId: Int,
    val score: Float,
    val box: RectF,
    //val mask: FloatArray // 160*160
    //val mask: Array<FloatArray> // mask[h][w], 二值化 0/1，尺寸与原图一致
    val mask: ByteArray   // 0 / 1
)

// ----------------------------
// YOLOv8-Seg Kotlin 推理类
// ----------------------------
class LaneDetect(context: Context) {
    private val app = context.applicationContext
    private val gpuOutput by lazy { FloatBuffer.allocate(42*3549+32*104*104) }
    private val cpuPredsFlat by lazy { FloatArray(42 * 3549) }
    private val cpuProtoFlat by lazy { FloatArray(32 * 104 * 104) }

    private val env = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null

    private fun openCpuSession(): OrtSession {
        val modelBytes = app.assets.open("lane.onnx").use { it.readBytes() }

        // 线程数限制为 2 且关闭 ONNX 忙等自旋(allow_spinning=0)，防止吃满全部 CPU 核心拖死 UI/WebView 引发 ANR
        val threadNum = Runtime.getRuntime().availableProcessors().coerceIn(1, 2)

        val opts = OrtSession.SessionOptions()
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.setIntraOpNumThreads(threadNum)
        opts.setInterOpNumThreads(1)
        runCatching {
            opts.addConfigEntry("session.intra_op.allow_spinning", "0")
            opts.addConfigEntry("session.inter_op.allow_spinning", "0")
        }

        // XNNPACK：ARM 上有手写汇编 kernel，对 fp32 Conv 明显加速（显式限制线程数，避免多开一套 4 线程自旋池）
        // 失败（个别 ABI / 版本不支持）时回退纯 CPU EP，不影响功能
        return try {
            opts.addXnnpack(mapOf("intra_op_num_threads" to threadNum.toString()))
            env.createSession(modelBytes, opts)
        } catch (e: Exception) {
            Log.w("LaneDetect", "addXnnpack failed, fallback to CPU EP", e)
            val cpuOpts = OrtSession.SessionOptions()
            cpuOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            cpuOpts.setIntraOpNumThreads(threadNum)
            cpuOpts.setInterOpNumThreads(1)
            runCatching {
                cpuOpts.addConfigEntry("session.intra_op.allow_spinning", "0")
                cpuOpts.addConfigEntry("session.inter_op.allow_spinning", "0")
            }
            env.createSession(modelBytes, cpuOpts)
        }
    }

    init {
        session = openCpuSession()
    }

    // 复用 Bitmap 和 Canvas，避免每次缩放分配
    private val resizeBitmap = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
    private val resizeCanvas = android.graphics.Canvas(resizeBitmap)
    private val resizeDstRect = android.graphics.Rect(0, 0, inputSize, inputSize)

    // 输入张量只创建一次，并绑定 direct（堆外）内存：
    //  1) 省掉每帧「Java 堆数组 → native」的整块拷贝（3*416*416*4 ≈ 2MB）
    //  2) 省掉每帧 new / close OnnxTensor 的开销
    private val inputShape = longArrayOf(1, 3, inputSize.toLong(), inputSize.toLong())
    private val inputFloatBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(3 * inputSize * inputSize * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
    private val inputTensor: OnnxTensor = OnnxTensor.createTensor(env, inputFloatBuffer, inputShape)
    private val inputFeed: Map<String, OnnxTensor> = mapOf("images" to inputTensor)

    // 复用像素数组（原来每帧 new IntArray(416*416) ≈ 692KB，会造成 GC 抖动）
    private val pixels = IntArray(inputSize * inputSize)

    // ----------------------------
    // 复用 bitmap → direct 输入内存（零分配、零额外拷贝）
    // ----------------------------
    private fun fillInputBuffer(src: Bitmap) {
        // 缩放 bitmap 到 inputSize x inputSize
        resizeCanvas.drawBitmap(src, null, resizeDstRect, null)

        resizeBitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

        val inv255 = 1f / 255f
        val buf = inputFloatBuffer
        buf.clear()

        // 三段顺序写入，内存访问连续
        for (p in pixels) {
            buf.put(((p shr 16) and 0xFF) * inv255)   // R
        }
        for (p in pixels) {
            buf.put(((p shr 8) and 0xFF) * inv255)    // G
        }
        for (p in pixels) {
            buf.put((p and 0xFF) * inv255)            // B
        }

        // position 归零，保证 ORT 从头部读取整块数据
        buf.position(0)
    }

    // ----------------------------
    // 优化 infer()
    // ----------------------------
    fun infer(bitmap: Bitmap, fullMask: Boolean = true): List<SegResult> {
        // 复用同一块 direct 输入内存（tensor 已在 init 阶段建好，不再每帧创建）
        fillInputBuffer(bitmap)

        SrGpu.infer(app,SrGpu.Model.LANE,inputFloatBuffer) { gpuOutput }?.let { values ->
            if (SrGpu.isReady(SrGpu.Model.LANE)) {
                session?.let { runCatching { it.close() }; session = null }
            }
            return postProcessFlat(values.array(), 0, 42 * 3549, 3549, fullMask)
        }
        var outputs: OrtSession.Result? = null

        try {
            val activeSession = session ?: openCpuSession().also { session = it }
            val result = activeSession.run(inputFeed)
            outputs = result

            // 调试输出模型形状（默认关闭，避免每帧日志 I/O 拖慢推理）
            if (DEBUG_SHAPE) {
                for ((name, value) in result) {
                    val t = value as OnnxTensor
                    Log.d("ONNX", "name=$name, shape=${t.info.shape.contentToString()}")
                }
            }

            // 输出只有 2 个，按名字取即可（遍历开销可忽略）
            var predsTensor: OnnxTensor? = null
            var protoTensor: OnnxTensor? = null
            for (entry in result) {
                when (entry.key) {
                    "output0" -> predsTensor = entry.value as OnnxTensor
                    "output1" -> protoTensor = entry.value as OnnxTensor
                }
            }
            if (predsTensor == null || protoTensor == null) {
                throw RuntimeException("ONNX outputs missing output0 or output1")
            }

            SrGpu.check(app,SrGpu.Model.LANE,inputFloatBuffer,predsTensor,protoTensor)
            val pBuf = predsTensor.floatBuffer
            val mBuf = protoTensor.floatBuffer
            val numAnchors = pBuf.remaining() / 42
            val predsArr = if (pBuf.remaining() == cpuPredsFlat.size) cpuPredsFlat else FloatArray(pBuf.remaining())
            val protoArr = if (mBuf.remaining() == cpuProtoFlat.size) cpuProtoFlat else FloatArray(mBuf.remaining())
            pBuf.get(predsArr)
            mBuf.get(protoArr)

            return postProcessFlat(predsArr, 0, protoArr, 0, numAnchors, fullMask)

        } finally {
            try { outputs?.close() } catch (_: Exception) {}
        }
    }

    // ----------------------------
    // 释放 native 资源（只有「车道线推理测试页」的独立实例会调用；
    // 生产实例常驻不释放。调用前必须确保没有 infer() 正在跑）
    // ----------------------------
    fun close() {
        try { inputTensor.close() } catch (_: Throwable) {}
        try { session?.close(); session = null } catch (_: Throwable) {}
    }

    // ----------------------------
    // 自检：用「参考实现」(单次遍历、逐像素内联取 RGB) 重算一遍预处理张量，
    // 与当前「复用 direct buffer + 三段顺序写入」的结果逐元素比较。
    // 两者应完全相同(最大差异 0)，用于在真机上验证优化没有改变输入数据。
    // ----------------------------
    fun verifyInputPath(src: Bitmap): String {
        val plane = inputSize * inputSize
        val inv255 = 1f / 255f

        // 1) 当前(优化后)的写入路径
        fillInputBuffer(src)

        // 2) 参考实现
        resizeCanvas.drawBitmap(src, null, resizeDstRect, null)
        val refPixels = IntArray(plane)
        resizeBitmap.getPixels(refPixels, 0, inputSize, 0, 0, inputSize, inputSize)

        val refBuf = FloatArray(plane * 3)
        for (i in 0 until plane) {
            val p = refPixels[i]
            refBuf[i] = ((p shr 16) and 0xFF) * inv255
            refBuf[plane + i] = ((p shr 8) and 0xFF) * inv255
            refBuf[plane * 2 + i] = (p and 0xFF) * inv255
        }

        // 3) 逐元素比较，同时统计各通道均值（用于确认数据确实写入）
        var maxDiff = 0f
        var diffCnt = 0
        var firstDiffIdx = -1
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var minVal = Float.MAX_VALUE
        var maxVal = -Float.MAX_VALUE

        for (i in 0 until plane * 3) {
            val v = inputFloatBuffer.get(i)
            val d = kotlin.math.abs(v - refBuf[i])
            if (d > 0f) {
                diffCnt++
                if (firstDiffIdx < 0) firstDiffIdx = i
            }
            if (d > maxDiff) maxDiff = d
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
            when {
                i < plane -> sumR += v
                i < plane * 2 -> sumG += v
                else -> sumB += v
            }
        }

        val sb = StringBuilder()
        sb.append("=== 预处理自检（优化路径 vs 参考实现）===\n")
        sb.append("张量: 1x3x").append(inputSize).append('x').append(inputSize)
            .append("  元素数 ").append(plane * 3).append('\n')
        sb.append("逐元素最大差异: ").append(maxDiff).append('\n')
        sb.append("有差异的元素个数: ").append(diffCnt)
        if (firstDiffIdx >= 0) sb.append("  首个位置 ").append(firstDiffIdx)
        sb.append('\n')
        sb.append("buffer position/limit: ").append(inputFloatBuffer.position())
            .append('/').append(inputFloatBuffer.limit()).append('\n')
        sb.append(
            "均值 R=" + "%.4f".format(sumR / plane) +
                    " G=" + "%.4f".format(sumG / plane) +
                    " B=" + "%.4f".format(sumB / plane) + '\n'
        )
        sb.append("取值范围: ").append(minVal).append(" ~ ").append(maxVal).append('\n')
        sb.append('\n')
        if (diffCnt == 0) {
            sb.append("结论: 与参考实现逐元素完全一致，优化未改变输入数据 [OK]\n")
        } else {
            sb.append("结论: 存在差异，预处理实现有问题 [FAIL]\n")
        }
        return sb.toString()
    }

    private fun composeMaskFlat(
        coeff: FloatArray,
        proto: FloatArray,
        protoOffset: Int,
        bbox: RectF,
        mask: ByteArray,
        fullMask: Boolean
    ): ByteArray {

        val mw = protoSize
        val mh = protoSize
        val planeSize = mw * mh
        mask.fill(0)

        val x0 = ((bbox.left / inputSize) * mw).toInt().coerceIn(0, mw - 1)
        val rawY0 = ((bbox.top / inputSize) * mh).toInt().coerceIn(0, mh - 1)
        // 不显示调试叠图时，selectLanes(>=52) 与 SrVision(50..100) 均只用下半屏，跳过无用上半屏零精度损失
        val y0 = if (fullMask) rawY0 else max(rawY0, 50)
        val x1 = ((bbox.right / inputSize) * mw).toInt().coerceIn(0, mw - 1)
        val y1 = ((bbox.bottom / inputSize) * mh).toInt().coerceIn(0, mh - 1)
        if (y0 > y1) return mask

        for (y in y0..y1) {
            val rowBase = y * mw
            for (x in x0..x1) {
                var sum = 0f
                var idx = protoOffset + rowBase + x
                for (k in 0 until 32) {
                    sum += coeff[k] * proto[idx]
                    idx += planeSize
                }
                if (sum > 0f) {
                    mask[rowBase + x] = 1
                }
            }
        }

        return mask
    }

    private val maskPool = mutableListOf<ByteArray>()

    private fun postProcessFlat(
        combined: FloatArray,
        predsOffset: Int,
        protoOffset: Int,
        numAnchors: Int,
        fullMask: Boolean,
        confThreshold: Float = 0.25f,
        iouThreshold: Float = 0.5f
    ): List<SegResult> = postProcessFlat(combined, predsOffset, combined, protoOffset, numAnchors, fullMask, confThreshold, iouThreshold)

    private fun postProcessFlat(
        preds: FloatArray,
        predsOffset: Int,
        proto: FloatArray,
        protoOffset: Int,
        numAnchors: Int,
        fullMask: Boolean,
        confThreshold: Float = 0.25f,
        iouThreshold: Float = 0.5f
    ): List<SegResult> {

        val numClasses = 6
        val candidates = ArrayList<FastAnchor>(128)
        val row0 = predsOffset
        val row1 = predsOffset + numAnchors
        val row2 = predsOffset + 2 * numAnchors
        val row3 = predsOffset + 3 * numAnchors
        val clsBase = predsOffset + 4 * numAnchors
        val coeffBase = predsOffset + 10 * numAnchors

        for (i in 0 until numAnchors) {
            var bestCls = -1
            var bestScore = 0f
            var cIdx = clsBase + i
            for (c in 0 until numClasses) {
                val s = preds[cIdx]
                if (s > bestScore) {
                    bestScore = s
                    bestCls = c
                }
                cIdx += numAnchors
            }
            if (bestScore < confThreshold) continue

            val coeff = FloatArray(32)
            var kIdx = coeffBase + i
            for (k in 0 until 32) {
                coeff[k] = preds[kIdx]
                kIdx += numAnchors
            }

            candidates.add(
                FastAnchor(
                    cx = preds[row0 + i],
                    cy = preds[row1 + i],
                    w  = preds[row2 + i],
                    h  = preds[row3 + i],
                    cls = bestCls,
                    score = bestScore,
                    coeff = coeff
                )
            )
        }

        if (candidates.isEmpty()) return emptyList()

        candidates.sortByDescending { it.score }

        val keep = ArrayList<FastAnchor>(candidates.size)
        for (a in candidates) {
            var keepIt = true
            for (b in keep) {
                if (a.cls == b.cls && fastIou(a, b) > iouThreshold) {
                    keepIt = false
                    break
                }
            }
            if (keepIt) keep.add(a)
        }

        val results = ArrayList<SegResult>(keep.size)
        for (idx in keep.indices) {
            val a = keep[idx]
            val box = RectF(
                a.cx - a.w * 0.5f,
                a.cy - a.h * 0.5f,
                a.cx + a.w * 0.5f,
                a.cy + a.h * 0.5f
            )

            val mask = if (idx < maskPool.size) {
                maskPool[idx]
            } else {
                ByteArray(protoSize * protoSize).also { maskPool.add(it) }
            }

            composeMaskFlat(a.coeff, proto, protoOffset, box, mask, fullMask)

            results.add(
                SegResult(
                    classId = a.cls,
                    score = a.score,
                    box = box,
                    mask = mask
                )
            )
        }

        while (maskPool.size > results.size) {
            maskPool.removeAt(maskPool.size - 1)
        }

        return results
    }

    private inline fun fastIou(a: FastAnchor, b: FastAnchor): Float {
        val ax1 = a.cx - a.w * 0.5f
        val ay1 = a.cy - a.h * 0.5f
        val ax2 = a.cx + a.w * 0.5f
        val ay2 = a.cy + a.h * 0.5f

        val bx1 = b.cx - b.w * 0.5f
        val by1 = b.cy - b.h * 0.5f
        val bx2 = b.cx + b.w * 0.5f
        val by2 = b.cy + b.h * 0.5f

        val ix1 = if (ax1 > bx1) ax1 else bx1
        val iy1 = if (ay1 > by1) ay1 else by1
        val ix2 = if (ax2 < bx2) ax2 else bx2
        val iy2 = if (ay2 < by2) ay2 else by2

        val iw = ix2 - ix1
        val ih = iy2 - iy1
        if (iw <= 0f || ih <= 0f) return 0f

        val inter = iw * ih
        val union = a.w * a.h + b.w * b.h - inter
        return inter / union
    }
}

// 数据结构用于存储有效的 Anchor 信息
private class FastAnchor(
    var cx: Float,
    var cy: Float,
    var w: Float,
    var h: Float,
    var cls: Int,
    var score: Float,
    val coeff: FloatArray
)