package com.carrot.amapnavi

import android.app.AlertDialog
import android.net.nsd.*
import android.widget.Toast
import com.carrot.amapnavi.sdk.AmapSdkPoi
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.*
import java.security.spec.*
import javax.crypto.*
import javax.crypto.spec.*
import kotlin.concurrent.thread

// One ephemeral P-256 exchange per location. No identity or location in Bonjour.
internal class BoxLink(private val host:MainActivity) {
    private val nsd=host.getSystemService(android.content.Context.NSD_SERVICE) as NsdManager
    private val type="_amapsr2._tcp."
    private val name="SR-Android-"+java.util.UUID.randomUUID().toString().take(6)
    private val peers=java.util.concurrent.ConcurrentHashMap<String,NsdServiceInfo>()
    @Volatile private var server:ServerSocket?=null
    private var pending=false
    private val registration=object:NsdManager.RegistrationListener {
        override fun onServiceRegistered(s:NsdServiceInfo){}
        override fun onRegistrationFailed(s:NsdServiceInfo,e:Int){}
        override fun onServiceUnregistered(s:NsdServiceInfo){}
        override fun onUnregistrationFailed(s:NsdServiceInfo,e:Int){}
    }
    private val discovery=object:NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(t:String){}
        override fun onDiscoveryStopped(t:String){}
        override fun onStartDiscoveryFailed(t:String,e:Int){}
        override fun onStopDiscoveryFailed(t:String,e:Int){}
        override fun onServiceFound(s:NsdServiceInfo){
            if(server!=null && !s.serviceName.startsWith(name) && s.serviceName.matches(Regex("SR-[a-zA-Z0-9-]{1,40}"))) peers[s.serviceName]=s
        }
        override fun onServiceLost(s:NsdServiceInfo){peers.remove(s.serviceName)}
    }
    fun start(){
        if(server!=null)return
        val listener=runCatching{ServerSocket(0)}.getOrNull() ?: return
        server=listener
        runCatching{nsd.registerService(NsdServiceInfo().apply{serviceName=name;serviceType=type;port=listener.localPort},1,registration)}
        runCatching{nsd.discoverServices(type,1,discovery)}
        thread(isDaemon=true){
            while(server===listener){
                val s=runCatching{listener.accept()}.getOrNull() ?: break
                runCatching{s.use{exchange(it,null,listener)}}
            }
        }
    }
    fun stop(){
        val old=server ?: return
        server=null
        old.close()
        runCatching{nsd.unregisterService(registration)}
        runCatching{nsd.stopServiceDiscovery(discovery)}
        peers.clear()
    }
    private fun toast(msg:String)=host.runOnUiThread{Toast.makeText(host,msg,Toast.LENGTH_SHORT).show()}
    fun panel(json:String){
        val active=server ?: return
        val names=peers.keys.toList().sorted().toTypedArray()
        if(names.isEmpty())return toast("请在同一 Wi-Fi 打开对方的 AmapNavi SR，稍后再试")
        AlertDialog.Builder(host).setTitle("发送地址 · 本机 $name").setItems(names){_,i->
            val peer=peers[names[i]] ?: return@setItems toast("设备已离线")
            runCatching{nsd.resolveService(peer,object:NsdManager.ResolveListener{
                override fun onResolveFailed(s:NsdServiceInfo,e:Int)=toast("设备已离线，请重试")
                override fun onServiceResolved(s:NsdServiceInfo){
                    thread{
                        val ok=runCatching{
                            require(s.host.isSiteLocalAddress && server===active)
                            Socket(Proxy.NO_PROXY).use{it.connect(InetSocketAddress(s.host,s.port),3000);exchange(it,json,active)}
                        }.isSuccess
                        toast(if(ok)"地址已送达" else "未确认送达，请检查对方设备")
                    }
                }
            })}.onFailure{toast("请稍后重试")}
        }.setNegativeButton("取消",null).show()
    }
    private fun exchange(s:Socket,json:String?,active:ServerSocket){
        require(s.inetAddress.isSiteLocalAddress && NetworkInterface.getByInetAddress(s.localAddress)?.name?.startsWith("wlan")==true)
        s.soTimeout=3500
        val input=DataInputStream(s.getInputStream())
        val output=DataOutputStream(s.getOutputStream())
        val pair=KeyPairGenerator.getInstance("EC").apply{initialize(ECGenParameterSpec("secp256r1"))}.generateKeyPair()
        output.write(pair.public.encoded)
        val peer=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(ByteArray(91).also{input.readFully(it)}))
        val secret=KeyAgreement.getInstance("ECDH").run{init(pair.private);doPhase(peer,true);generateSecret()}
        val key=SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(secret),"AES")
        fun send(data:ByteArray){
            val c=Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE,key)
            val frame=c.iv+c.doFinal(data)
            require(frame.size<=4096)
            output.writeShort(frame.size);output.write(frame)
        }
        fun read():String{
            val len=input.readUnsignedShort()
            require(len in 29..4096)
            val data=ByteArray(len).also{input.readFully(it)}
            val c=Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,data,0,12))
            return String(c.doFinal(data,12,len-12),Charsets.UTF_8)
        }
        require(server===active)
        if(json!=null){send(json.toByteArray());require(read()=="OK");return}
        val p=AmapSdkPoi.fromJson(JSONObject(read())) ?: return
        require(p.latGcj in 0.8..56.0 && p.lonGcj in 72.0..138.0 && p.name.length in 1..120)
        val point=p.copy(id="",district="",address=p.address.take(200),distanceM=-1)
        val task=java.util.concurrent.FutureTask<Boolean>{
            if(server!==active || pending || host.isDestroyed || host.isFinishing)return@FutureTask false
            AlertDialog.Builder(host).setTitle("收到同一 Wi-Fi 的地址").setMessage(point.name+"\n"+point.address)
                .setNegativeButton("忽略",null).setPositiveButton(if(com.carrot.amapnavi.sdk.AmapSdkNavManager.isNavigating)"切换新路线" else "规划路线"){_,_->
                    host.srWebView?.evaluateJavascript("window.srFromPhone("+point.toJson()+")",null)
                }.setOnDismissListener{pending=false}.show()
            pending=true
            true
        }
        host.runOnUiThread(task)
        if(task.get(3,java.util.concurrent.TimeUnit.SECONDS))send("OK".toByteArray())
    }
}
