package com.carrot.amapnavi

import android.Manifest
import android.content.pm.PackageManager
import android.media.*
import android.os.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.*
import java.util.Locale
import java.util.concurrent.Executors

internal val xzMediaAttributes:AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()

// One recognizer per foreground activity, never upload PCM. All UI events use the main thread.
internal class LocalVoice(private val host:MainActivity,private val emit:(String,String)->Unit) {
    private val jobs=Executors.newSingleThreadExecutor()
    private val main=Handler(Looper.getMainLooper())
    @Volatile private var generation=0
    private var pending=false
    private var recognizer:OnlineRecognizer?=null
    private var tts:TextToSpeech?=null
    private var ttsReady=false
    private var pendingPrompt=""
    private var player:MediaPlayer?=null
    private fun dispatch(id:Int,type:String,text:String=""){
        main.post { if(id==generation)emit(type,text) }
    }
    fun cancel(){
        generation++
        pending=false
        tts?.stop()
        player?.release();player=null
    }
    fun release(){
        cancel()
        jobs.execute {recognizer?.release();recognizer=null}
        tts?.shutdown();tts=null;ttsReady=false
    }
    fun destroy(){release();jobs.shutdown()}
    fun permission(ok:Boolean):Boolean{
        if(!pending)return false
        pending=false
        if(ok)listen() else emit("localError","请在系统设置中允许使用麦克风")
        return true
    }
    private fun prepareTts(){
        if(tts!=null)return
        tts=TextToSpeech(host.applicationContext){ status->main.post{
            val t=tts ?: return@post
            if(status!=TextToSpeech.SUCCESS || t.setLanguage(Locale.SIMPLIFIED_CHINESE)<0)return@post
            if(t.setAudioAttributes(xzMediaAttributes)!=TextToSpeech.SUCCESS)return@post
            t.setOnUtteranceProgressListener(object:UtteranceProgressListener(){
                override fun onStart(id:String){}
                override fun onDone(id:String){dispatch(id.toInt(),"localDone")}
                override fun onError(id:String){
                    main.post { if(generation==id.toInt() && player==null)playPrompt(generation,pendingPrompt) }
                }
            })
            ttsReady=true
        }}
    }
    fun speak(json:String){
        cancel()
        val id=generation
        val o=org.json.JSONObject(json)
        val text=o.optString("text").take(160)
        pendingPrompt=o.optString("prompt")
        if(ttsReady && tts?.speak(text,TextToSpeech.QUEUE_FLUSH,null,id.toString())==TextToSpeech.SUCCESS)return
        playPrompt(id,pendingPrompt)
    }
    private fun playPrompt(id:Int,prompt:String){
        if(prompt in listOf("choose","confirm","retry","selected","again","arrived")){
            try{
                val mp=MediaPlayer()
                player=mp
                mp.setAudioAttributes(xzMediaAttributes)
                host.assets.openFd("srvoice/$prompt.wav").use{mp.setDataSource(it.fileDescriptor,it.startOffset,it.length)}
                mp.setOnCompletionListener{dispatch(id,"localDone")}
                mp.setOnErrorListener{_,_,_->dispatch(id,"localError","提示音播放失败，请重试");true}
                mp.setOnPreparedListener{if(generation==id)it.start()}
                mp.prepareAsync()
                return
            }catch(_:Exception){player?.release();player=null}
        }
        dispatch(id,"localError","提示音不可用，请重试")
    }
    fun listen(prefix:FloatArray=FloatArray(0)){
        cancel()
        if(ContextCompat.checkSelfPermission(host,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            pending=true
            ActivityCompat.requestPermissions(host,arrayOf(Manifest.permission.RECORD_AUDIO),9521)
            return
        }
        prepareTts()
        val id=generation
        jobs.execute {
            if(id!=generation)return@execute
            var mic:AudioRecord?=null
            try {
                val model=OnlineModelConfig(transducer=OnlineTransducerModelConfig(
                    "srvoice/encoder.onnx","srvoice/decoder.onnx","srvoice/joiner.onnx"),
                    tokens="srvoice/tokens.txt",modelType="zipformer",numThreads=2)
                val rec=recognizer ?: OnlineRecognizer(host.assets,OnlineRecognizerConfig(modelConfig=model)).also {recognizer=it}
                if(id!=generation)return@execute
                rec.createStream().use { stream ->
                    if(prefix.isNotEmpty())stream.acceptWaveform(prefix,16000)
                    val input=AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,16,2,maxOf(16384,AudioRecord.getMinBufferSize(16000,16,2)))
                    mic=input
                    input.startRecording()
                    check(input.recordingState==AudioRecord.RECORDSTATE_RECORDING)
                    val pcm=ShortArray(1600)
                    val start=SystemClock.elapsedRealtime()
                    var heard=false
                    var last=""
                    var count=0
                    while(id==generation && SystemClock.elapsedRealtime()-start<11500){
                        val n=input.read(pcm,0,pcm.size)
                        check(n>0)
                        val navMuted=SystemClock.elapsedRealtime()<com.carrot.amapnavi.sdk.AmapSdkNavManager.voiceUntil
                        var peak=0
                        val samples=if(navMuted) FloatArray(n) else FloatArray(n){val v=pcm[it].toInt();peak=maxOf(peak,kotlin.math.abs(v));v/32768f}
                        if(peak>0 || navMuted)heard=true
                        if(++count%3==0)dispatch(id,"localLevel",peak.toString())
                        if(!heard && count>=35){dispatch(id,"localError","没有麦克风输入，请检查车机连接");return@use}
                        stream.acceptWaveform(samples,16000)
                        while(rec.isReady(stream))rec.decode(stream)
                        val text=rec.getResult(stream).text.trim()
                        if(text.isNotBlank() && text!=last){last=text;dispatch(id,"partial",last)}
                        if(rec.isEndpoint(stream)){
                            if(last.isNotEmpty())break
                            rec.reset(stream)
                        }
                    }
                    if(id!=generation)return@use
                    stream.acceptWaveform(FloatArray(9600),16000)
                    stream.inputFinished()
                    while(rec.isReady(stream))rec.decode(stream)
                    dispatch(id,"localText",rec.getResult(stream).text.trim().ifBlank {last})
                }
            }catch(e:Exception){
                dispatch(id,"localError","本地识别失败，请检查麦克风或改用文字")
            } catch(e:LinkageError){dispatch(id,"localError","此设备不支持内置语音模型")}
            finally{mic?.release()}
        }
    }
}
