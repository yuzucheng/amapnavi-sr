package com.carrot.amapnavi

import android.app.Service
import android.content.*
import android.content.res.AssetManager
import android.os.*
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.*
import kotlin.math.abs

// Never load a vendor OpenCL driver inside the navigation process.
@android.annotation.TargetApi(28)
class SrGpuService : Service() {
    private external fun compute(assets: AssetManager, id: Int, region: ByteBuffer, cache: String): Boolean
    // Driver binaries are local to the APK version and Android build. No frames are persisted.
    private val cachePrefix by lazy {
        val key=Build.FINGERPRINT.hashCode().toUInt().toString(16)
        java.io.File(codeCacheDir,"opencl-${BuildConfig.VERSION_CODE}-$key-").absolutePath
    }
    private val loaded by lazy {
        runCatching { System.loadLibrary("sr_gpu") }
            .onFailure { Log.w("SrGpu","OpenCL library unavailable",it) }.isSuccess
    }
    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code !in 1..4 || getCallingUid()!=android.os.Process.myUid())
                return super.onTransact(code,data,reply,flags)
            val region = SharedMemory.CREATOR.createFromParcel(data)
            val ok = try {
                val bytes = region.mapReadWrite()
                try { loaded && compute(assets,code-1,bytes,cachePrefix+code) } finally { SharedMemory.unmap(bytes) }
            } finally { region.close() }
            reply?.writeInt(if(ok) 1 else 0)
            return true
        }
    }
    override fun onBind(intent: Intent): IBinder = endpoint
}

internal object SrGpu {
    enum class Model(val n:Int,val m:Int) {
        LANE(42*3549,32*104*104), VEHICLE(48*6,48), LSTR(14,56), CONE(16*6,16)
    }
    private const val TAG="SrGpu"
    // Kernel compilation is CPU-heavy. Queue only the three one-time probes, never live frames.
    private val warmup=Executors.newSingleThreadExecutor { job ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            job.run()
        },"CL-warmup")
    }
    @Volatile private var busyUntil=0L
    @Volatile private var warming=0
    fun busy()=warming>0 || SystemClock.elapsedRealtime()<busyUntil
    fun isReady(model:Model)=supported && Client.isReady(model)
    private val supported = Build.VERSION.SDK_INT>=28 && Build.SUPPORTED_ABIS.any {it.startsWith("arm")}
    fun infer(ctx:Context, model:Model, input:FloatBuffer, output:()->FloatBuffer): FloatBuffer? =
        if(supported) Client.request(ctx.applicationContext,model,input,output,null) else null

    fun check(ctx:Context, model:Model, input:FloatBuffer, first:ai.onnxruntime.OnnxTensor, second:ai.onnxruntime.OnnxTensor) {
        if(supported) Client.request(ctx.applicationContext,model,input,null) {
            val ref=FloatArray(model.n+model.m)
            first.floatBuffer.get(ref,0,model.n)
            second.floatBuffer.get(ref,model.n,model.m)
            ref
        }
    }

    @android.annotation.TargetApi(28)
    private object Client : ServiceConnection {
        @Volatile private var service:IBinder?=null
        @Volatile private var failed=false
        private var bound=false
        private val slots=Model.values().map { Slot(it) }
        override fun onServiceConnected(name:ComponentName,binder:IBinder) { service=binder }
        override fun onServiceDisconnected(name:ComponentName) {
            failed=true
            service=null
            Log.w(TAG,"GPU service lost. CPU for this process")
        }
        override fun onBindingDied(name:ComponentName)=onServiceDisconnected(name)
        @Synchronized private fun connect(ctx:Context) {
            if(bound || failed)return
            bound=ctx.bindService(Intent(ctx,SrGpuService::class.java),this,Context.BIND_AUTO_CREATE)
            failed=!bound
        }
        fun isReady(model:Model)=!failed && service!=null && slots[model.ordinal].readyStable()
        fun request(ctx:Context,model:Model,input:FloatBuffer,output:(()->FloatBuffer)?,reference:(()->FloatArray)?):FloatBuffer? {
            if(failed)return null
            val slot=slots[model.ordinal]
            try {
                if(service==null)connect(ctx)
                val remote=service ?: return null
                return slot.call(remote,input,output,reference)
            } catch(e:Exception) {
                slot.disable(e)
            }
            return null
        }
    }

    @android.annotation.TargetApi(28)
    private class Slot(val model:Model) {
        // Each network has one mailbox. A timed-out call never gets to write into a later frame.
        private val executor=Executors.newSingleThreadExecutor { Thread(it,"CL-$model") }
        private val region by lazy { SharedMemory.create("sr-$model",3*416*416*4) }
        private val buffer by lazy { region.mapReadWrite().order(ByteOrder.nativeOrder()).asFloatBuffer() }
        @Volatile private var state=0 // 0 needs CPU reference, 1 probing, 2 ready, -1 disabled
        private var count=0
        private var slow=0
        private var retryAt=0L

        fun readyStable()=state==2 && count>=3 && SystemClock.elapsedRealtime()>=retryAt

        fun disable(e:Throwable) {
            state=-1
            Log.w(TAG,"$model CPU fallback",e)
        }
        private fun transact(remote:IBinder) {
            val data=Parcel.obtain()
            val reply=Parcel.obtain()
            try {
                region.writeToParcel(data,0)
                check(remote.transact(model.ordinal+1,data,reply,0) && reply.readInt()==1) { "OpenCL rejected $model" }
            } finally { data.recycle();reply.recycle() }
        }
        // Compare the first frame with the corresponding ONNX CPU run before using any GPU results.
        private fun agrees(ref:FloatArray):Boolean {
            var diff=0.0
            var norm=0.0
            for(i in ref.indices) {
                val a=ref[i].toDouble()
                val b=buffer.get(i).toDouble()
                if(!a.isFinite() || !b.isFinite())return false
                if(model==Model.VEHICLE && i<model.n) {
                    // NMS can reorder equally scored boxes. Compare the ordered confidence scores.
                    if(i%6==4 && abs(a-b)>.08)return false
                    continue
                }
                if(model==Model.LANE && i in 4*3549 until 10*3549 && abs(a-b)>.12)return false
                diff+=(a-b)*(a-b)
                norm+=a*a
            }
            return diff <= (norm+1e-6)*.01
        }
        @Synchronized fun call(remote:IBinder,input:FloatBuffer,output:(()->FloatBuffer)?,reference:(()->FloatArray)?):FloatBuffer? {
            if(state<0 || state==1)return null
            if(state==0 && (reference!=null || model==Model.CONE)) {
                val ref=reference?.invoke()
                buffer.clear()
                buffer.put(input.duplicate().apply { rewind() })
                state=1
                warming++
                warmup.execute {
                    try {
                        transact(remote)
                        if (ref != null) check(agrees(ref)) { "Output mismatch" }
                        state=2
                        Log.i(TAG,"$model OpenCL ready 416")
                    } catch(e:Exception) { disable(e) }
                    finally { warming=(warming-1).coerceAtLeast(0) }
                }
                return null
            }
            if(state!=2 || reference!=null || warming>0 || SystemClock.elapsedRealtime()<retryAt)return null
            val start=SystemClock.elapsedRealtime()
            buffer.clear()
            buffer.put(input.duplicate().apply { rewind() })
            try {
                executor.submit { transact(remote) }.get(1200,TimeUnit.MILLISECONDS)
            } catch(e:java.util.concurrent.TimeoutException) {
                retryAt=SystemClock.elapsedRealtime()+3000
                Log.w(TAG,"$model GPU busy, skip 3s")
                return null
            }
            val ms=SystemClock.elapsedRealtime()-start
            // A costly frame can still be correct. Avoid doing the same work twice.
            // Back off the auxiliary networks first. Persistent stalls use CPU for 30 s.
            val busyThr = if (model == Model.CONE) 950L else 500L
            val slowThr = if (model == Model.CONE) 1100L else 650L
            if(ms>busyThr)busyUntil=SystemClock.elapsedRealtime()+8000
            slow=if(ms>slowThr)slow+1 else 0
            if(slow>=5) {
                retryAt=SystemClock.elapsedRealtime()+30000
                slow=0
                Log.w(TAG,"$model slow, CPU for 30s")
            }
            if(++count%20==1)Log.i(TAG,"$model OpenCL frame=$count ms=$ms")
            val result=requireNotNull(output).invoke()
            result.clear()
            buffer.rewind()
            buffer.get(result.array(),0,model.n+model.m)
            return result
        }
    }
}
