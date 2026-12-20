package com.carrot.amapnavi.sdk

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.amap.api.navi.AMapNaviView
import com.amap.api.navi.AMapNaviViewListener
import com.amap.api.navi.AMapNaviViewOptions

/**
 * 原生高德 3D 导航视图页（AMapNaviView）：
 *  - 共享全局单例 [AmapSdkNavManager] 的 AMapNavi 内核；
 *  - 开启高德原生全部内置控件（原生设置面板、算路偏好面板、播报模式、全览/刷新/罗盘/光柱/实景路口放大图/电子眼气泡）；
 *  - 顶部悬浮快捷条：一键「返回 SR 3D」（后台持续导航不断流）、原生设置、重算、退出导航。
 */
class AmapSdkNaviActivity : AppCompatActivity(), AMapNaviViewListener {

    private var naviView: AMapNaviView? = null
    private var btnVoice: Button? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!AmapSdkNavManager.ensureInitialized(this, silent = false)) {
            finish()
            return
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }

        val view = try {
            AMapNaviView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
        } catch (e: Throwable) {
            Toast.makeText(this, "当前设备不支持高德原生 3D 导航视图（${e.javaClass.simpleName}）", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        naviView = view
        root.addView(view)

        // 顶部紧凑圆角快捷浮层：返回 SR / 原生设置 / 语音 / 退出导航
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D90F172A"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(10)
                marginEnd = dp(10)
            }
        }

        fun makeBtn(label: String, bgHex: String, first: Boolean = false, onClick: () -> Unit): Button =
            Button(this).apply {
                text = label
                textSize = 12f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = dp(8).toFloat()
                }
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { if (!first) marginStart = dp(6) }
                setOnClickListener { onClick() }
            }

        topBar.addView(makeBtn("返回SR", "#2563EB", first = true) {
            finish()
        })

        topBar.addView(makeBtn("原生设置", "#0F766E") {
            showNativeSettingsDialog()
        })

        val voiceOn = AmapSdkConfig.readRoutePrefs(this).innerVoiceEnabled
        val voiceBtn = makeBtn(if (voiceOn) "语音:开" else "语音:关", "#334155") {
            val nowOn = AmapSdkNavManager.toggleInnerVoice(this)
            btnVoice?.text = if (nowOn) "语音:开" else "语音:关"
        }
        btnVoice = voiceBtn
        topBar.addView(voiceBtn)

        topBar.addView(makeBtn("退出", "#DC2626") {
            AmapSdkNavManager.stopNavigation(clearPlan = true)
            finish()
        })

        root.addView(topBar)
        setContentView(root)

        applyViewOptions(view)
        AmapSdkNavManager.onViewOptionsChanged = {
            runOnUiThread {
                naviView?.let { applyViewOptions(it) }
                val on = AmapSdkConfig.readRoutePrefs(this).innerVoiceEnabled
                btnVoice?.text = if (on) "语音:开" else "语音:关"
            }
        }

        view.setAMapNaviViewListener(this)
        view.onCreate(savedInstanceState)
    }

    private fun applyViewOptions(view: AMapNaviView) = applyNativeOptions(this, view)

    private fun showNativeSettingsDialog() {
        val cur = AmapSdkConfig.readRoutePrefs(this)
        val labels = arrayOf(
            "躲避拥堵（算路策略）",
            "不走高速（算路策略）",
            "避免收费（算路策略）",
            "高速优先（算路策略）",
            "高德内置语音播报",
            "电子眼播报",
            "前方路况播报",
            "红绿灯倒计时",
            "多路线备选",
            "自动比例尺缩放",
            "实景路口放大图",
            "电子眼气泡提示",
            "实时路况图层",
            "2D 正北向上（关=3D 车头向上）",
            "强制夜间地图（关=自动日夜）",
            "导航屏幕常亮",
        )
        val checked = booleanArrayOf(
            cur.avoidCongestion,
            cur.avoidHighway,
            cur.avoidCost,
            cur.prioritiseHighway,
            cur.innerVoiceEnabled,
            cur.cameraBroadcast,
            cur.trafficBroadcast,
            cur.trafficSignalEnabled,
            cur.multiRouteNavi,
            cur.autoChangeZoom,
            cur.realCrossShow,
            cur.cameraBubbleShow,
            cur.trafficLayerEnabled,
            cur.naviViewMode == 1,
            cur.nightMode == 2,
            cur.screenAlwaysBright,
        )
        AlertDialog.Builder(this)
            .setTitle("高德导航原生设置")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
                if (which == 1 && isChecked) checked[3] = false
                if (which == 3 && isChecked) checked[1] = false
            }
            .setNeutralButton("主辅路切换") { _, _ ->
                AmapSdkNavManager.switchParallelRoad()
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("应用") { _, _ ->
                val strategyChanged = (checked[0] != cur.avoidCongestion) ||
                    (checked[1] != cur.avoidHighway) ||
                    (checked[2] != cur.avoidCost) ||
                    (checked[3] != cur.prioritiseHighway)
                val next = cur.copy(
                    avoidCongestion = checked[0],
                    avoidHighway = checked[1],
                    avoidCost = checked[2],
                    prioritiseHighway = checked[3],
                    innerVoiceEnabled = checked[4],
                    cameraBroadcast = checked[5],
                    trafficBroadcast = checked[6],
                    trafficSignalEnabled = checked[7],
                    multiRouteNavi = checked[8],
                    autoChangeZoom = checked[9],
                    realCrossShow = checked[10],
                    cameraBubbleShow = checked[11],
                    trafficLayerEnabled = checked[12],
                    naviViewMode = if (checked[13]) 1 else 0,
                    nightMode = if (checked[14]) 2 else 0,
                    screenAlwaysBright = checked[15],
                )
                AmapSdkNavManager.updateRoutePrefs(this, next, recalcIfActive = strategyChanged)
                Toast.makeText(this, if (strategyChanged) "高德设置已生效，正在重新算路…" else "高德原生设置已生效", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        naviView?.onResume()
    }

    override fun onPause() {
        super.onPause()
        naviView?.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        naviView?.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        AmapSdkNavManager.onViewOptionsChanged = null
        naviView?.setAMapNaviViewListener(null)
        naviView?.onDestroy()
        naviView = null
        super.onDestroy()
    }

    // ── AMapNaviViewListener ──
    override fun onNaviSetting() {
        showNativeSettingsDialog()
    }
    override fun onNaviCancel() {
        AmapSdkNavManager.stopNavigation(clearPlan = true)
        finish()
    }
    override fun onNaviBackClick(): Boolean {
        finish()
        return true
    }
    override fun onNaviMapMode(naviMode: Int) {
        val cur = AmapSdkConfig.readRoutePrefs(this)
        val m = if (naviMode == 1) 1 else 0
        if (cur.naviViewMode != m) AmapSdkConfig.saveRoutePrefs(this, cur.copy(naviViewMode = m))
    }
    override fun onNaviTurnClick() = Unit
    override fun onNextRoadClick() = Unit
    override fun onScanViewButtonClick() = Unit
    override fun onLockMap(isLock: Boolean) = Unit
    override fun onNaviViewLoaded() = Unit
    override fun onMapTypeChanged(mapType: Int) = Unit
    override fun onNaviViewShowMode(showMode: Int) = Unit
    override fun onStopSpeaking() = Unit
    override fun onViewTypeChanged(pageType: com.amap.api.navi.AmapPageType?) = Unit
    override fun onAMapNaviViewExit() { finish() }
    override fun onStrategyChanged(strategy: Int) = Unit
    override fun onBroadcastModeChanged(mode: Int) {
        val cur = AmapSdkConfig.readRoutePrefs(this)
        val m = mode.coerceIn(1, 3)
        if (cur.broadcastMode != m) {
            AmapSdkNavManager.updateRoutePrefs(this, cur.copy(broadcastMode = m, innerVoiceEnabled = m != 3), recalcIfActive = false)
        }
    }
    override fun onDayAndNightModeChanged(mode: Int) {
        val cur = AmapSdkConfig.readRoutePrefs(this)
        val m = mode.coerceIn(0, 2)
        if (cur.nightMode != m) AmapSdkConfig.saveRoutePrefs(this, cur.copy(nightMode = m))
    }
    override fun onScaleAutoChanged(auto: Boolean) {
        val cur = AmapSdkConfig.readRoutePrefs(this)
        if (cur.autoChangeZoom != auto) AmapSdkConfig.saveRoutePrefs(this, cur.copy(autoChangeZoom = auto))
    }
    override fun onListenToVoiceDuringCallChanged(enable: Boolean) = Unit
    override fun onControlMusicVolumeModeChanged(mode: Int) = Unit
    override fun onEagleChanged(enable: Boolean) = Unit
    override fun onNaviRouteHighlightChange(pathId: Long, routeType: Int) = Unit

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

internal fun applyNativeOptions(context: android.content.Context, view: AMapNaviView, splitNight:Boolean?=null) {
    val prefs = AmapSdkConfig.readRoutePrefs(context)
    val opts: AMapNaviViewOptions = view.viewOptions ?: AMapNaviViewOptions()
    opts.isLayoutVisible = true
    opts.isSettingMenuEnabled = true
    runCatching { opts.isShowSettingsPanel = true }
    runCatching { opts.isShowRouteStrategyPreferencePanel = true }
    runCatching { opts.isBroadcastModeEnabled = true }
    runCatching { opts.isRefreshButtonEnabled = true }
    opts.isTrafficLayerEnabled = prefs.trafficLayerEnabled
    opts.isTrafficBarEnabled = true
    opts.isCompassEnabled = true
    opts.isRouteListButtonShow = true
    opts.isAutoChangeZoom = prefs.autoChangeZoom
    opts.isLaneInfoShow = true
    opts.isCameraBubbleShow = prefs.cameraBubbleShow
    runCatching { opts.isShowCameraDistance = true }
    opts.isRealCrossDisplayShow = prefs.realCrossShow
    runCatching { opts.setModeCrossDisplayShow(prefs.realCrossShow) }
    opts.isSecondActionVisible = true
    opts.naviMode = prefs.naviViewMode
    when (prefs.nightMode) {
        1 -> {
            opts.isAutoNaviViewNightMode = false
            opts.isNaviNight = false
        }
        2 -> {
            opts.isAutoNaviViewNightMode = false
            opts.isNaviNight = true
        }
        else -> {
            opts.isAutoNaviViewNightMode = true
        }
    }
    if(splitNight!=null){
        opts.setMapStyle(if(splitNight)com.amap.api.navi.enums.MapStyle.NIGHT else com.amap.api.navi.enums.MapStyle.DAY,"")
        opts.isAutoNaviViewNightMode=false
        opts.isNaviNight=splitNight
    }
    view.viewOptions = opts
}
