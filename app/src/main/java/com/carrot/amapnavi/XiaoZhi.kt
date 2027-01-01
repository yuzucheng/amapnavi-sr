package com.carrot.amapnavi

import android.Manifest
import com.k2fsa.sherpa.onnx.*
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.os.*
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.github.jaredmdobson.concentus.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Only native code handles device identity, credentials and audio.
internal class XiaoZhi(private val host: MainActivity) {
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).followRedirects(false).pingInterval(20,TimeUnit.SECONDS).build()
    private val prefs = host.getSharedPreferences("xz_install",0)
    private val uuid = prefs.getString("uuid",null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("uuid",it).apply() }
    private val device = "02:" + uuid.replace("-","").take(10).chunked(2).joinToString(":")
    private var call: Call? = null
    private var epoch = 0
    private var socket: WebSocket? = null
    private var rate = 24000
    @Volatile private var capture = 0
    @Volatile private var playback = 0
    private val speaker = Executors.newSingleThreadExecutor()
    private var discardReply=false
    // Updated only on the speaker executor.
    private var writtenFrames=0L
    private var output: AudioTrack? = null
    private var decoder: OpusDecoder? = null
    private var pending = false
    private fun emit(msg: JSONObject) {
        host.srWebView?.evaluateJavascript("window.xzReceive && window.xzReceive("+msg.toString().replace("\u2028","\\u2028").replace("\u2029","\\u2029")+")",null)
    }
    private fun event(kind:String, text:String="") {
        if(kind=="localDone" || kind=="localError")releaseMedia.run()
        if(kind in listOf("wakeReady","bargeIn","awakened","connected","fault","activate","drained","localText"))android.util.Log.i("SR-XZ",kind)
        emit(JSONObject().put("type",kind).put("text",text))
    }
    private fun fail(text:String) { close(); event("fault",text) }
    private fun request(url:String) = Request.Builder().url(url)
        .header("Device-Id",device).header("Client-Id",uuid).header("User-Agent","AmapNaviSR/${BuildConfig.VERSION_NAME}")
    private val local=LocalVoice(host,::event)
    fun background(){close();local.release();host.srSplit.showVoiceBubble(false)}
    private fun connect() {
        close()
        val id = epoch
        val data = JSONObject().put("version",2).put("language","zh-CN").put("mac_address",device)
            .put("uuid",uuid).put("chip_model_name","android")
            .put("application",JSONObject().put("name","AmapNaviSR").put("version",BuildConfig.VERSION_NAME))
            .put("board",JSONObject().put("type","android").put("name","AmapNaviSR").put("mac",device))
        val req=request("https://api.tenclass.net/xiaozhi/ota/").header("Activation-Version","1")
            .post(data.toString().toRequestBody("application/json".toMediaType())).build()
        call = http.newCall(req).also { it.enqueue(object:Callback {
            override fun onFailure(call:Call,e:IOException) { main.post { if(id==epoch) fail("小智服务暂时不可达，请检查网络") } }
            override fun onResponse(call:Call,response:Response) {
                val data=runCatching { response.use { JSONObject(it.body!!.string()) } }.getOrNull()
                main.post {
                    if(id!=epoch) return@post
                    val code=data?.optJSONObject("activation")?.optString("code").orEmpty()
                    if(code.isNotBlank() && code!="null") { event("activate",code); poll(id,0); return@post }
                    val config=data?.optJSONObject("websocket")
                    val url=config?.optString("url").orEmpty()
                    if(!Regex("^wss://([a-zA-Z0-9-]+\\.)*(tenclass\\.net|xiaozhi\\.me)/.*$").matches(url)) {
                        fail("小智未返回有效的安全连接地址"); return@post
                    }
                    val builder=request(url).header("Protocol-Version","1")
                    val token=config?.optString("token").orEmpty().trim()
                    if(token.isNotBlank()) builder.header("Authorization",if(token.startsWith("Bearer ")) token else "Bearer $token")
                    socket=http.newWebSocket(builder.build(),listener(id))
                }
            }
        }) }
    }
    private fun poll(id:Int,n:Int){
        if(n>=30)return
        main.postDelayed({
            if(id!=epoch)return@postDelayed
            val req=request("https://api.tenclass.net/xiaozhi/ota/activate").header("Activation-Version","1")
                .post("{}".toRequestBody("application/json".toMediaType())).build()
            call=http.newCall(req).also{ it.enqueue(object:Callback {
                override fun onFailure(call:Call,e:IOException){main.post{if(id==epoch)poll(id,n+1)}}
                override fun onResponse(call:Call,response:Response){
                    val status=response.use{it.code}
                    main.post {if(id==epoch){if(status==200)connect() else if(status==202)poll(id,n+1)}}
                }
            }) }
        },5000L)
    }
    private fun listener(id:Int)=object:WebSocketListener(){
        override fun onOpen(ws:WebSocket,r:Response) { main.post { if(id==epoch) event("connected") } }
        override fun onMessage(ws:WebSocket,text:String) { main.post {
            if(id!=epoch || text.length>65536) return@post
            val obj=runCatching { JSONObject(text) }.getOrNull() ?: return@post
            if(obj.optString("type")=="stt") discardReply=false
            if(obj.optString("type") in listOf("stt","hello","tts"))android.util.Log.i("SR-XZ",obj.optString("type"))
            if(obj.optString("type")=="hello") rate=obj.optJSONObject("audio_params")?.optInt("sample_rate",24000)?.takeIf { it in listOf(8000,12000,16000,24000,48000) } ?: 24000
            if(obj.optString("type") in listOf("hello","mcp","stt","tts","llm","goodbye","alert"))emit(obj)
        } }
        override fun onMessage(ws:WebSocket,bytes:ByteString) {main.post {
            if(!discardReply && id==epoch && bytes.size in 1..4096) play(bytes.toByteArray(),rate,playback)
        }}
        override fun onClosing(ws:WebSocket,code:Int,reason:String){ main.post {if(id==epoch) fail("小智会话已结束")} }
        override fun onFailure(ws:WebSocket,t:Throwable,r:Response?){ main.post { if(id==epoch) fail("小智连接中断，请重试") } }
    }
    // Let Android duck media from the box only for the duration of the reply.
    private val focusListener=AudioManager.OnAudioFocusChangeListener { }
    private var replyStarted=false
    private var ducked=false
    private val releaseMedia=Runnable {
        replyStarted=false
        if(ducked)runCatching {audioManager.abandonAudioFocus(focusListener)}
        ducked=false
    }
    private fun duckMedia(){
        if(!ducked && audioManager.isMusicActive){
            ducked=runCatching {
                audioManager.requestAudioFocus(focusListener,AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }.getOrDefault(false)
        }
        if(ducked){main.removeCallbacks(releaseMedia);main.postDelayed(releaseMedia,5000)}
    }
    private fun play(bytes:ByteArray,hz:Int,seq:Int) {
        if(!replyStarted){replyStarted=true;duckMedia()}
        else if(ducked){main.removeCallbacks(releaseMedia);main.postDelayed(releaseMedia,5000)}

        speaker.execute {
            if(seq!=playback) return@execute
            try {
                val dec=decoder ?: OpusDecoder(hz,1).also {decoder=it}
                val pcm=ShortArray(hz*120/1000)
                val n=dec.decode(bytes,0,bytes.size,pcm,0,pcm.size,false)
                val out=output ?: AudioTrack(xzMediaAttributes,
                    AudioFormat.Builder().setSampleRate(hz).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
                    maxOf(hz*2/3,AudioTrack.getMinBufferSize(hz,AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT)),AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE).also { output=it }
                if(n>0 && seq==playback) {
                    var offset=0
                    while(offset<n && seq==playback){
                        val wrote=out.write(pcm,offset,n-offset)
                        check(wrote>0)
                        offset+=wrote
                        writtenFrames+=wrote
                        if(out.playState!=AudioTrack.PLAYSTATE_PLAYING && writtenFrames>=hz*16/100)out.play()
                    }
                }
            } catch(e:Exception){main.post {if(seq==playback) fail("语音播放失败")}}
        }
    }
    private fun drain() {
        val seq=playback
        speaker.execute {
            if(seq!=playback)return@execute
            val track=output
            if(track!=null && writtenFrames>0){
                try {
                    // A short answer may never fill a streaming track's start threshold.
                    // Pad to the track buffer before waiting for the last spoken frame.
                    if(track.playState!=AudioTrack.PLAYSTATE_PLAYING)track.play()
                    val capacity=if(Build.VERSION.SDK_INT>=23)track.bufferSizeInFrames else track.sampleRate/3
                    val padding=(capacity-writtenFrames).coerceAtLeast(0).toInt()
                    if(padding>0 && seq==playback)track.write(ShortArray(padding),0,padding)
                    val deadline=SystemClock.elapsedRealtime()+maxOf(1500L,1000L*capacity/track.sampleRate+700)
                    while(seq==playback && track.playbackHeadPosition.toLong()<writtenFrames && SystemClock.elapsedRealtime()<deadline)
                        Thread.sleep(15)
                    if(seq==playback && track.playbackHeadPosition.toLong()<writtenFrames){
                        main.post{if(seq==playback)fail("媒体播放未完成，请检查音频输出")}
                        return@execute
                    }
                }catch(e:Exception){
                    main.post{if(seq==playback)fail("媒体播放失败，请重试")}
                    return@execute
                }
            }
            if(seq==playback) {
                track?.release();output=null;decoder=null;writtenFrames=0
                main.post {if(seq==playback){releaseMedia.run();event("drained")}}
            }
        }
    }
    private fun silence(){
        main.removeCallbacks(releaseMedia)
        releaseMedia.run()
        playback++
        speaker.execute {output?.let { runCatching {it.pause();it.flush()};it.release() };output=null;decoder=null;writtenFrames=0}
    }
    private val audioManager=host.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
    private fun navSpeaking()=SystemClock.elapsedRealtime()<com.carrot.amapnavi.sdk.AmapSdkNavManager.voiceUntil
    private fun detectSpeech(gate:InterruptionGate,detector:Vad,frame:FloatArray):Boolean {
        if(navSpeaking())return false
        return gate.accept(frame,audioManager.isMusicActive,false){
            detector.acceptWaveform(it)
            detector.isSpeechDetected()
        }
    }
    private fun speechDetector()=Vad(host.assets,VadModelConfig(
        sileroVadModelConfig=SileroVadModelConfig("xzkws/silero_vad.onnx",
            threshold=.62f,minSpeechDuration=.16f,minSilenceDuration=.20f)))
    private fun echo(input:AudioRecord)=runCatching {
        if(AcousticEchoCanceler.isAvailable())
            AcousticEchoCanceler.create(input.audioSessionId)?.apply{enabled=true}
        else null
    }.getOrNull()
    private fun openDefaultMic():AudioRecord {
        val size=maxOf(16384,AudioRecord.getMinBufferSize(16000,16,2))
        return AudioRecord(MediaRecorder.AudioSource.MIC,16000,16,2,size)
    }
    @Volatile private var preferDefaultMic=runCatching {
        host.getSharedPreferences("nav_settings",android.content.Context.MODE_PRIVATE)
            .getBoolean("xz_prefer_default_mic",false)
    }.getOrDefault(false)
    private fun markPreferDefaultMic(){
        preferDefaultMic=true
        runCatching {
            host.getSharedPreferences("nav_settings",android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("xz_prefer_default_mic",true).apply()
        }
    }
    private fun voiceInput():AudioRecord {
        val size=maxOf(16384,AudioRecord.getMinBufferSize(16000,16,2))
        if(preferDefaultMic)return AudioRecord(MediaRecorder.AudioSource.MIC,16000,16,2,size)
        val mic=AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,16,2,size)
        if(mic.state==AudioRecord.STATE_INITIALIZED)return mic
        mic.release()
        return AudioRecord(MediaRecorder.AudioSource.MIC,16000,16,2,size)
    }
    @Volatile private var monitoring=false
    private var cloudCapture=-1
    private var localPrefix=FloatArray(0)
    private fun listen(){
        val ws=socket ?: return
        if(cloudCapture==capture){monitoring=false;return}
        if(ContextCompat.checkSelfPermission(host,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
            pending=true
            ActivityCompat.requestPermissions(host,arrayOf(Manifest.permission.RECORD_AUDIO),9521)
            return
        }
        val seq=++capture
        cloudCapture=seq
        monitoring=false
        thread(name="SR-XZ-Mic"){
            var mic:AudioRecord?=null
            var vad:Vad?=null
            var aec:AcousticEchoCanceler?=null
            try {
                val enc=OpusEncoder(16000,1,OpusApplication.OPUS_APPLICATION_VOIP)
                val pcm=ShortArray(960)
                val buf=ByteArray(1500)
                var input=voiceInput()
                var zeroFrames=0
                var retryMic=input.audioSource==MediaRecorder.AudioSource.VOICE_RECOGNITION
                mic=input
                aec=echo(input)
                val detector=speechDetector()
                val gate=InterruptionGate()
                vad=detector
                if(seq!=capture)return@thread
                input.startRecording()
                check(input.recordingState==AudioRecord.RECORDSTATE_RECORDING)
                var frames=0
                var wasMonitoring=false
                val lead=SpeechLead<ByteString>()
                fun send(packet:ByteString){
                    if(seq==capture)check(ws.queueSize()<64000 && ws.send(packet))
                }
                while(seq==capture) {
                    var offset=0
                    while(offset<960 && seq==capture) {
                        val read=input.read(pcm,offset,960-offset)
                        check(read>0);offset+=read
                    }
                    if(seq!=capture)break
                    // A muted box input may return valid reads filled entirely with zeroes.
                    // Retry only once at session start. Do not switch on quiet speech.
                    if(retryMic && !monitoring){
                        if(pcm.any{it.toInt()!=0})retryMic=false
                        else if(++zeroFrames>=15){
                            retryMic=false
                            markPreferDefaultMic()
                            aec?.release();aec=null
                            input.release()
                            if(seq!=capture)break
                            input=openDefaultMic()
                            mic=input
                            aec=echo(input)
                            input.startRecording()
                            check(input.recordingState==AudioRecord.RECORDSTATE_RECORDING)
                            android.util.Log.i("SR-XZ","silent input: MIC retry")
                            continue
                        }
                    }
                    val navMuted=navSpeaking()
                    if(navMuted)pcm.fill(0)
                    val n=enc.encode(pcm,0,960,buf,0,buf.size)
                    if(n<=0)continue
                    val packet=buf.toByteString(0,n)
                    if(monitoring){
                        if(!wasMonitoring){detector.reset();lead.reset();gate.reset();wasMonitoring=true}
                        if(lead.observe(packet){
                            detectSpeech(gate,detector,FloatArray(960){pcm[it]/32768f})
                        })main.post{if(seq==capture && monitoring){discardReply=true;silence();event("bargeIn")}}
                        continue
                    }
                    if(wasMonitoring){
                        wasMonitoring=false
                        lead.resume(::send)
                    }
                    send(packet)
                    if(++frames%5==0) {
                        val level=pcm.maxOf {kotlin.math.abs(it.toInt())}
                        main.post { if(seq==capture && !monitoring)event("level",level.toString()) }
                    }
                }
            } catch(e:Exception) { main.post { if(seq==capture) fail("麦克风或语音传输不可用") } }
            finally {aec?.release();mic?.release();vad?.release()}
        }
    }
    private fun localMonitor(){
        if(ContextCompat.checkSelfPermission(host,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)return
        val seq=++capture
        localPrefix=FloatArray(0)
        thread(name="SR-XZ-LocalMonitor"){
            var mic:AudioRecord?=null
            var vad:Vad?=null
            var aec:AcousticEchoCanceler?=null
            try{
                val detector=speechDetector()
                val gate=InterruptionGate()
                vad=detector
                if(seq!=capture)return@thread
                val input=voiceInput()
                mic=input
                aec=echo(input)
                input.startRecording()
                val lead=SpeechLead<FloatArray>()
                val pcm=ShortArray(960)
                while(seq==capture){
                    val n=input.read(pcm,0,pcm.size)
                    if(n<=0)break
                    val f=FloatArray(n){pcm[it]/32768f}
                    if(lead.observe(f){detectSpeech(gate,detector,f)}){
                        val chunks=mutableListOf<FloatArray>()
                        lead.resume{chunks.add(it)}
                        val prefix=FloatArray(chunks.sumOf{it.size})
                        var at=0
                        for(v in chunks){v.copyInto(prefix,at);at+=v.size}
                        main.post{if(seq==capture){localPrefix=prefix;local.cancel();event("bargeIn")}}
                        break
                    }
                }
            }catch(e:Exception){android.util.Log.w("SR-XZ","Local monitor unavailable",e)}
            finally{aec?.release();mic?.release();vad?.release()}
        }
    }
    private var wakePending=false
    fun wake(on:Boolean) {
        wakePending=false
        val seq=++capture
        if(!on)return
        if(!host.srVisible || !host.hasWindowFocus()){
            event("wakeBusy")
            return
        }
        if(ContextCompat.checkSelfPermission(host,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            wakePending=true
            ActivityCompat.requestPermissions(host,arrayOf(Manifest.permission.RECORD_AUDIO),9521)
            return
        }
        thread(name="SR-XZ-Wake"){
            var mic:AudioRecord?=null
            var spotter:KeywordSpotter?=null
            try {
                val model=OnlineModelConfig(transducer=OnlineTransducerModelConfig(
                    "xzkws/encoder.onnx","xzkws/decoder.onnx","xzkws/joiner.onnx"),
                    tokens="xzkws/tokens.txt",modelType="zipformer2",numThreads=2)
                if(seq!=capture)return@thread
                val detector=KeywordSpotter(host.assets,KeywordSpotterConfig(modelConfig=model,keywordsFile="xzkws/keywords.txt",keywordsScore=2.8f,keywordsThreshold=.08f,numTrailingBlanks=0))
                spotter=detector
                detector.createStream().use { stream ->
                    var input=voiceInput()
                    var retryMic=input.audioSource==MediaRecorder.AudioSource.VOICE_RECOGNITION
                    mic=input
                    if(seq!=capture)return@use
                    input.startRecording()
                    check(input.recordingState==AudioRecord.RECORDSTATE_RECORDING)
                    main.post {if(seq==capture)event("wakeReady")}
                    val block=ShortArray(800)
                    var zero=0
                    while(seq==capture){
                        val n=input.read(block,0,block.size)
                        check(n>0)
                        if(navSpeaking()){
                            zero=0
                            stream.acceptWaveform(FloatArray(n),16000)
                            continue
                        }
                        if((0 until n).all {block[it].toInt()==0})zero++ else zero=0
                        if(zero==12 && retryMic){
                            retryMic=false
                            markPreferDefaultMic()
                            input.release()
                            if(seq!=capture)return@use
                            input=openDefaultMic();mic=input
                            input.startRecording()
                            check(input.recordingState==AudioRecord.RECORDSTATE_RECORDING)
                            zero=0
                            continue
                        }
                        if(zero==30)main.post{if(seq==capture) event("noInput")}
                        stream.acceptWaveform(FloatArray(n){block[it]/32768f},16000)
                        while(detector.isReady(stream)){
                            detector.decode(stream)
                            if(detector.getResult(stream).keyword.isNotEmpty()){
                                input.release()
                                mic=null
                                main.post {if(seq==capture)event("awakened")}
                                return@use
                            }
                        }
                    }
                }
            } catch(e:Throwable){android.util.Log.e("XZ-Wake","Wake init",e);main.post {if(seq==capture) event("wakeBusy")}}
            finally{mic?.release();spotter?.release()}
        }
    }
    fun permission(ok:Boolean){
        if(local.permission(ok))return
        if(wakePending){wakePending=false;if(ok) wake(true) else event("wakeDenied","请在系统设置允许麦克风");return}
 if(pending) {pending=false;if(ok)listen() else fail("请在系统设置允许麦克风")} }
    fun close(){
        local.cancel()
        localPrefix=FloatArray(0);monitoring=false
        epoch++;discardReply=false;wakePending=false;pending=false;capture++;silence()
        call?.cancel();call=null;socket?.cancel();socket=null
    }
    fun destroy(){close();local.destroy();speaker.shutdown()}
    fun handle(action:String,arg:String) {
        if(host.isDestroyed||host.isFinishing) return
        when(action){
            "localListen" -> {capture++;local.listen(localPrefix);localPrefix=FloatArray(0)}
            "monitor" -> monitoring=true
            "localMonitor" -> localMonitor()
            "localSpeak" -> runCatching {duckMedia();local.speak(arg)}
            "localCancel" -> {releaseMedia.run();local.cancel()}
            "open" -> connect()
            "end" -> close()
            "mic" -> listen()
            "mute" -> {pending=false;capture++}
            "flush" -> {discardReply=true;silence()}
            "drain" -> drain()
            "send" -> if(arg.length<=65536) socket?.send(arg)
            "bubble" -> host.srSplit.showVoiceBubble(arg=="1")
            "split" -> host.srSplit.adjustVoice(arg)
        }
    }
}
