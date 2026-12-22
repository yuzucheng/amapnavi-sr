package com.carrot.amapnavi

import android.util.Log
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import com.amap.api.navi.AMapNaviView
import com.amap.api.navi.enums.MapStyle
import com.amap.api.maps.AMap
import com.amap.api.navi.AMapNaviViewListener
import com.carrot.amapnavi.sdk.AmapSdkNavManager as Nav
import com.carrot.amapnavi.sdk.AmapSdkConfig
import com.carrot.amapnavi.sdk.applyNativeOptions

/** One navigation session. The SDK owns the entire map panel, SR owns the other panel. */
internal class SrNaviSplit(private val host: MainActivity) : AMapNaviViewListener {
    private var panel: AMapNaviView? = null
    private var root: FrameLayout? = null
    private var resumed = false
    private var panelResumed = false
    private var srPausedBySplit = false
    private var modal = false
    private var failed = false
    private var night=false
    private var feather:View?=null
    private var appliedNight:Boolean?=null
    private var gradientKey:Pair<Boolean,Boolean>?=null
    private fun applyMapPalette(view:AMapNaviView) {
        if(view!==panel)return
        val map=view.map ?: return
        val type=if(night) AMap.MAP_TYPE_NAVI_NIGHT else AMap.MAP_TYPE_NAVI
        if(map.mapType!=type)map.mapType=type
    }
    fun syncNight(dark:Boolean){
        night=dark
        val v=panel ?: return
        if(appliedNight==dark)return
        val opts=v.viewOptions ?: return
        opts.setMapStyle(if(dark)MapStyle.NIGHT else MapStyle.DAY,"")
        opts.isAutoNaviViewNightMode=false
        opts.isNaviNight=dark
        appliedNight=dark
        v.viewOptions=opts
        applyMapPalette(v)
        v.postDelayed({applyMapPalette(v)},550)
        layout()
    }
    private var lastWeb: View? = null
    private var lastSplit = false
    private var lastMapOnly = false
    private var voiceBubble = false
    fun showVoiceBubble(show:Boolean) {
        if(show!=voiceBubble){voiceBubble=show;layout()}
    }
    private val resize = View.OnLayoutChangeListener { _,l,t,r,b,ol,ot,or,ob ->
        if (r-l!=or-ol || b-t!=ob-ot) layout()
    }

    private fun setPanelActive(want: Boolean) {
        val v = panel ?: return
        val target = want && resumed
        if (target == panelResumed) return
        panelResumed = target
        runCatching { if (target) v.onResume() else v.onPause() }
    }

    fun resume() {
        resumed = true
        sync()
    }

    fun pause() {
        setPanelActive(false)
        resumed = false
    }

    fun adjustVoice(action:String) {
        fraction=when(action) {
            "moreMap" -> (fraction+.1f).coerceAtMost(.77f)
            "moreSr" -> (fraction-.1f).coerceAtLeast(.23f)
            "restore" -> .6f
            "mapOnly","srOnly","swap" -> fraction
            else -> return
        }
        if(action=="swap")mapFirst=!mapFirst
        hidden=when(action){"mapOnly"->Hidden.SR;"srOnly"->Hidden.MAP;else->Hidden.NONE}
        save()
        layout()
    }
    fun modal(open:Boolean) {
        modal=open
        layout()
    }

    fun sync() {
        if(host.isFinishing || host.isDestroyed) return
        if(!Nav.keepPanel) {
            failed=false
            release()
        } else if(host.srVisible && resumed && !failed && panel==null) {
            val web=host.srWebView ?: return
            val parent=web.parent as? FrameLayout ?: return
            try {
                val v=AMapNaviView(host)
                root=parent
                panel=v
                v.elevation=web.elevation
                parent.addView(v,parent.indexOfChild(web),FrameLayout.LayoutParams(-1,-1))
                attachGrip(parent)
                parent.addOnLayoutChangeListener(resize)
                applyNativeOptions(host,v,night)
                v.setAMapNaviViewListener(this)
                v.onCreate(null)
                panelResumed = false
                if (hidden != Hidden.MAP && !modal) {
                    v.onResume()
                    panelResumed = true
                }
                v.setTrafficLightsVisible(true)
                v.setShowTrafficLightView(AmapSdkConfig.readRoutePrefs(host).trafficSignalEnabled)
                syncNight(night)
            } catch(e:Exception) {
                failed=true
                Log.e("SrSplit","Map initialization failed",e)
                release()
                Toast.makeText(host,"高德地图加载失败，已恢复全屏 SR",Toast.LENGTH_LONG).show()
            }
        }
        layout()
    }

    private val prefs=host.getSharedPreferences("sr_split",android.content.Context.MODE_PRIVATE)
    private var wide=false
    private var mapFirst=true
    private enum class Hidden { NONE, MAP, SR }
    private var hidden=Hidden.NONE
    private var fraction=.6f
    private var loaded=false
    private var handle:android.widget.TextView?=null
    private fun dp(n:Int)=(host.resources.displayMetrics.density*n+.5f).toInt()
    private fun save() {
        prefs.edit().putFloat("map_fraction_$wide",fraction).putBoolean("map_first_$wide",mapFirst).apply()
    }

    private fun attachGrip(parent:FrameLayout) {
        feather=View(host).also {
            it.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            it.elevation=dp(5).toFloat()
            parent.addView(it,FrameLayout.LayoutParams(1,1))
        }
        val grip=androidx.appcompat.widget.AppCompatTextView(host)
        grip.contentDescription="拖动调整分屏，点按交换，长按恢复默认"
        grip.gravity=android.view.Gravity.CENTER
        grip.setTextColor(android.graphics.Color.WHITE)
        grip.textSize=17f
        grip.elevation=dp(10).toFloat()
        grip.background=android.graphics.drawable.GradientDrawable().apply {
            cornerRadius=dp(16).toFloat()
            setColor(0x80263750.toInt())
            setStroke(dp(1),0x66acc9e8.toInt())
        }
        grip.setOnClickListener {
            if(hidden!=Hidden.NONE) hidden=Hidden.NONE else mapFirst=!mapFirst
            save()
            layout()
        }
        grip.setOnLongClickListener {
            hidden=Hidden.NONE
            fraction=.6f
            mapFirst=true
            save()
            layout()
            true
        }
        val slop=android.view.ViewConfiguration.get(host).scaledTouchSlop
        var start=0f
        var initial=.6f
        var dragging=false
        var horizontal=false
        grip.setOnTouchListener { v,e ->
            if(hidden!=Hidden.NONE)return@setOnTouchListener false
            val pos=if(wide) e.rawX else e.rawY
            when(e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    horizontal=wide
                    start=pos
                    initial=fraction
                    dragging=false
                    parent.requestDisallowInterceptTouchEvent(true)
                    false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if(horizontal!=wide || e.pointerCount!=1) return@setOnTouchListener false
                    if(!dragging && kotlin.math.abs(pos-start)>slop){
                        dragging=true
                        v.cancelLongPress()
                        v.isPressed=false
                    }
                    if(dragging) {
                        val size=if(wide) parent.width else parent.height
                        fraction=(initial+(pos-start)*(if(mapFirst) 1 else -1)/size.coerceAtLeast(1)).coerceIn(.23f,.77f)
                        layout()
                    }
                    dragging
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    parent.requestDisallowInterceptTouchEvent(false)
                    if(dragging){
                        if(horizontal==wide && e.actionMasked==android.view.MotionEvent.ACTION_UP){
                            hidden=when {
                                fraction<=.23f -> Hidden.MAP
                                fraction>=.77f -> Hidden.SR
                                else -> Hidden.NONE
                            }
                            if(hidden!=Hidden.NONE){
                                fraction=initial
                                v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                            }
                            save()
                        }else if(horizontal==wide) fraction=initial
                        dragging=false
                        layout()
                        return@setOnTouchListener true
                    }
                    dragging
                }
                else -> false
            }
        }
        handle=grip
        parent.addView(grip,FrameLayout.LayoutParams(dp(30),dp(30)))
    }

    private fun layout() {
        val web=host.srWebView ?: return
        val parent=web.parent as? FrameLayout ?: return
        val w=parent.width
        val h=parent.height
        if(w<=0 || h<=0) return
        val active=panel!=null && host.srVisible && Nav.keepPanel && !modal
        val split=active && hidden==Hidden.NONE
        val mapOnly=active && hidden==Hidden.SR
        val wantMapRender = split || mapOnly
        setPanelActive(wantMapRender)
        if(host.srVisible) {
            web.visibility=if(mapOnly && !voiceBubble)View.INVISIBLE else View.VISIBLE
            if (mapOnly != srPausedBySplit) {
                srPausedBySplit = mapOnly
                if (mapOnly) {
                    web.evaluateJavascript("window.setSrPaused && window.setSrPaused(true)", null)
                    // Keep wake callbacks alive while only the canvas is paused.
                } else {
                    runCatching { web.onResume() }
                    web.evaluateJavascript("window.setSrPaused && window.setSrPaused(false)", null)
                }
            }
        }
        if(!loaded || wide!=(w>h)){
            wide=w>h
            loaded=true
            mapFirst=prefs.getBoolean("map_first_$wide",true)
            fraction=prefs.getFloat("map_fraction_$wide",.6f).coerceIn(.23f,.77f)
        }
        val size=if(wide) w else h
        val mapSize=(size*fraction+.5f).toInt()
        val cut=if(mapFirst) mapSize else size-mapSize
        fun place(view:View,x:Int,y:Int,width:Int,height:Int){
            val lp=view.layoutParams as FrameLayout.LayoutParams
            if(lp.leftMargin==x && lp.topMargin==y && lp.width==width && lp.height==height)return
            lp.width=width;lp.height=height
            lp.setMargins(x,y,0,0)
            view.layoutParams=lp
        }
        fun pane(view:View,first:Boolean) {
            val offset=if(first) 0 else cut
            val length=if(first) cut else size-cut
            if(wide) place(view,offset,0,length,h) else place(view,0,offset,w,length)
        }
        panel?.let {
            it.visibility=if(split || mapOnly) View.VISIBLE else View.INVISIBLE
            if(mapOnly)place(it,0,0,-1,-1)
            if(split) pane(it,mapFirst)
        }
        if(split) pane(web,!mapFirst) else if(!mapOnly) place(web,0,0,-1,-1)
        else if(voiceBubble){
            val bw=minOf(w,dp(406))
            val bh=minOf(h,dp(218))
            place(web,(w-bw)/2,(h-bh-dp(54)).coerceAtLeast(0),bw,bh)
        }
        if(lastWeb!==web || mapOnly!=lastMapOnly){
            lastMapOnly=mapOnly
            web.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            web.evaluateJavascript("document.documentElement.classList.toggle('xzMap',$mapOnly)",null)
        }
        feather?.let {
            it.visibility=if(split)View.VISIBLE else View.GONE
            if(split){
                val half=minOf(dp(if(wide)24 else 18),cut/4,(size-cut)/4)
                if(wide)place(it,cut-half,0,2*half,h) else place(it,0,cut-half,w,2*half)
                if(gradientKey!=(wide to night)){
                    gradientKey=wide to night
                    val rgb=if(night)0x111e31 else 0xe6eff8
                    val stops=intArrayOf(0,9,33,79,151,224,255,224,151,79,33,9,0)
                    val colors=IntArray(stops.size){i->(stops[i] shl 24) or rgb}
                    val direction=if(wide)android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT
                        else android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM
                    it.background=android.graphics.drawable.GradientDrawable(direction,colors)
                }
            }
        }
        handle?.let {
            it.visibility=if(active) View.VISIBLE else View.GONE
            if(active && !split){
                val name=if(mapOnly)"SR" else "地图"
                // Keep portrait header, ETA and bottom navigation controls clear.
                val atStart=!wide || mapFirst==(hidden==Hidden.MAP)
                val arrow=if(atStart)"›" else "‹"
                val text=if(atStart)"$arrow $name" else "$name $arrow"
                if(it.text.toString()!=text)it.text=text
                it.textSize=14f
                it.contentDescription="恢复分屏，显示$name"
                val gw=dp(64)
                val gh=dp(40)
                val x=if(atStart)dp(5) else w-gw-dp(5)
                val y=h/2-gh/2
                place(it,x,y,gw,gh)
            }else if(split) {
                it.textSize=17f
                it.contentDescription="拖到最小收起，点按交换，长按恢复默认"
                val gw=dp(if(wide) 31 else 52)
                val gh=dp(if(wide) 52 else 31)
                val label=if(wide) "⇄" else "⇅"
                if(it.text.toString()!=label) it.text=label
                place(it,(if(wide) cut else w/2)-gw/2,(if(wide) h/2 else cut)-gh/2,gw,gh)
            }
        }
        if(lastWeb!==web || lastSplit!=split) {
            lastWeb=web
            lastSplit=split
            web.evaluateJavascript("document.body && document.body.classList.toggle('sr-split',$split)",null)
        }
    }

    fun pageReady() { lastWeb=null; layout() }
    fun release() {
        val v=panel ?: return
        panel=null
        hidden=Hidden.NONE
        if (srPausedBySplit) {
            srPausedBySplit = false
            host.srWebView?.let { w ->
                runCatching { w.onResume() }
                lastMapOnly=false
                w.evaluateJavascript("document.documentElement.classList.remove('xzMap');window.setSrPaused && window.setSrPaused(false)", null)
            }
        }
        root?.removeOnLayoutChangeListener(resize)
        v.setAMapNaviViewListener(null)
        if(panelResumed) runCatching { v.onPause() }
        panelResumed=false
        v.onDestroy()
        handle?.let { root?.removeView(it) }
        handle=null
        feather?.let { root?.removeView(it) }
        feather=null
        gradientKey=null
        appliedNight=null
        root?.removeView(v)
        root=null
        layout()
    }

    override fun onNaviCancel() { host.runOnUiThread { if(panel!=null) Nav.stopNavigation(clearPlan=true) } }
    override fun onAMapNaviViewExit() {
        if(!Nav.arrived)onNaviCancel()
    }
    override fun onNaviBackClick():Boolean = false
    override fun onNaviSetting() = Unit
    override fun onNaviMapMode(naviMode:Int) {
        val cur=AmapSdkConfig.readRoutePrefs(host)
        if(naviMode in 0..1 && cur.naviViewMode!=naviMode)
            AmapSdkConfig.saveRoutePrefs(host,cur.copy(naviViewMode=naviMode))
    }
    override fun onNaviTurnClick() = Unit
    override fun onNextRoadClick() = Unit
    override fun onScanViewButtonClick() = Unit
    override fun onLockMap(isLock:Boolean) = Unit
    override fun onNaviViewLoaded() {
        panel?.post {
            val v=panel ?: return@post
            applyMapPalette(v)
            v.postDelayed({applyMapPalette(v)},1800)
            v.setTrafficLightsVisible(true)
            v.setShowTrafficLightView(AmapSdkConfig.readRoutePrefs(host).trafficSignalEnabled)
        }
    }
    override fun onMapTypeChanged(mapType:Int) = Unit
    override fun onNaviViewShowMode(showMode:Int) = Unit
    override fun onStopSpeaking() = Unit
    override fun onViewTypeChanged(pageType:com.amap.api.navi.AmapPageType?) = Unit
    override fun onStrategyChanged(strategy:Int) = Unit
    override fun onBroadcastModeChanged(mode:Int) {
        val cur=AmapSdkConfig.readRoutePrefs(host)
        if(mode in 1..3 && cur.broadcastMode!=mode)
            Nav.updateRoutePrefs(host,cur.copy(broadcastMode=mode,innerVoiceEnabled=mode!=3),false)
    }
    override fun onDayAndNightModeChanged(mode:Int) {
        val cur=AmapSdkConfig.readRoutePrefs(host)
        if(mode in 0..2 && cur.nightMode!=mode) AmapSdkConfig.saveRoutePrefs(host,cur.copy(nightMode=mode))
    }
    override fun onScaleAutoChanged(auto:Boolean) {
        val cur=AmapSdkConfig.readRoutePrefs(host)
        if(cur.autoChangeZoom!=auto) AmapSdkConfig.saveRoutePrefs(host,cur.copy(autoChangeZoom=auto))
    }
    override fun onListenToVoiceDuringCallChanged(enable:Boolean) = Unit
    override fun onControlMusicVolumeModeChanged(mode:Int) = Unit
    override fun onEagleChanged(enable:Boolean) = Unit
    override fun onNaviRouteHighlightChange(pathId:Long,routeType:Int) = Unit
}
