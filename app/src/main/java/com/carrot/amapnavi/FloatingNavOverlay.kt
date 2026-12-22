package com.carrot.amapnavi

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.carrot.amapnavi.cpv2.NaviV2Bridge
import com.carrot.amapnavi.sdk.AmapSdkNavManager
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 退后台轻量原生悬浮窗（替代车机原厂桌面嵌入式导航框）。
 *
 * 特性：
 * - App 切后台时自动浮出（需已开启「退后台悬浮窗」且有悬浮窗权限），回前台立即隐藏；
 * - 纯原生 View 渲染（2Hz 刷新），后台挂起 WebView 零 GPU 功耗；
 * - 实时展示：转向箭头 + 距离 + 路名、当前车速/限速/C3巡航、前方电子眼测速；
 * - 支持自由拖动（自动记忆位置）、单击一键回到全屏 SR、点右上角 × 临时关闭。
 */
object FloatingNavOverlay {
    private const val TAG = "FloatingNavOverlay"
    private const val PREF_NAME = "amapnavi_float_overlay"
    private const val KEY_ENABLED = "float_enabled"
    private const val KEY_POS_X = "float_pos_x"
    private const val KEY_POS_Y = "float_pos_y"

    private val handler = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var wm: WindowManager? = null
    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing = false
    private var dismissedThisSession = false

    private var tvTurnArrow: TextView? = null
    private var tvDist: TextView? = null
    private var tvRoad: TextView? = null
    private var tvLimit: TextView? = null
    private var tvSpeed: TextView? = null
    private var tvCruise: TextView? = null
    private var tvCam: TextView? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isShowing) return
            refreshContent()
            handler.postDelayed(this, 500L)
        }
    }

    fun isEnabled(ctx: Context): Boolean {
        return ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) hide()
    }

    fun canDrawOverlays(ctx: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)
    }

    fun openOverlayPermissionSettings(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${ctx.packageName}")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                ctx.startActivity(intent)
            }
        }
    }

    fun onForeground() {
        dismissedThisSession = false
        hide()
    }

    fun showIfEligible(ctx: Context) {
        val app = ctx.applicationContext
        if (dismissedThisSession) return
        if (!isEnabled(app)) return
        if (!canDrawOverlays(app)) return
        handler.post { showInternal(app) }
    }

    fun hide() {
        handler.removeCallbacks(tickRunnable)
        val view = rootView
        val manager = wm
        rootView = null
        layoutParams = null
        isShowing = false
        tvTurnArrow = null; tvDist = null; tvRoad = null
        tvLimit = null; tvSpeed = null; tvCruise = null; tvCam = null
        if (view != null && manager != null) {
            runCatching { manager.removeViewImmediate(view) }
                .onFailure { runCatching { manager.removeView(view) } }
        }
    }

    private fun dp(ctx: Context, v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).roundToInt()

    private fun showInternal(ctx: Context) {
        if (isShowing && rootView != null) {
            refreshContent()
            return
        }
        appCtx = ctx
        val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        wm = manager

        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val savedX = prefs.getInt(KEY_POS_X, dp(ctx, 18f))
        val savedY = prefs.getInt(KEY_POS_Y, dp(ctx, 64f))

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            dp(ctx, 232f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
        }
        layoutParams = lp

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 11f), dp(ctx, 9f), dp(ctx, 11f), dp(ctx, 9f))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(242, 16, 28, 50), Color.argb(236, 11, 20, 38))
            ).apply {
                cornerRadius = dp(ctx, 16f).toFloat()
                setStroke(dp(ctx, 1f), Color.argb(46, 255, 255, 255))
            }
            elevation = dp(ctx, 8f).toFloat()
        }

        // Row 1: Turn Arrow + Distance/Road + Close Button
        val row1 = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val arrowTv = TextView(ctx).apply {
            text = "↑"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 32f), dp(ctx, 32f))
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(ctx, 6f)
            }
        }
        val distTv = TextView(ctx).apply {
            text = "智能巡航"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val roadTv = TextView(ctx).apply {
            text = "点击返回全屏"
            setTextColor(Color.argb(215, 203, 213, 225))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(distTv)
        titleCol.addView(roadTv)

        val closeTv = TextView(ctx).apply {
            text = "✕"
            setTextColor(Color.argb(190, 226, 232, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(32, 255, 255, 255))
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 24f), dp(ctx, 24f)).apply {
                marginStart = dp(ctx, 6f)
            }
            setOnClickListener {
                dismissedThisSession = true
                hide()
            }
        }
        row1.addView(arrowTv)
        row1.addView(titleCol)
        row1.addView(closeTv)
        card.addView(row1)

        // Row 2: Limit Ring + Live Speed + C3 Cruise
        val row2 = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 7f) }
        }
        val limitTv = TextView(ctx).apply {
            text = "--"
            setTextColor(Color.rgb(15, 23, 42))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(ctx, 2.2f), Color.rgb(220, 38, 38))
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 26f), dp(ctx, 26f))
        }
        val speedTv = TextView(ctx).apply {
            text = "0 km/h"
            setTextColor(Color.rgb(96, 165, 250))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(ctx, 8f)
            }
        }
        val cruiseTv = TextView(ctx).apply {
            text = "待机"
            setTextColor(Color.rgb(148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(ctx, 7f), dp(ctx, 3f), dp(ctx, 7f), dp(ctx, 3f))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 8f).toFloat()
                setColor(Color.argb(38, 148, 163, 184))
            }
        }
        row2.addView(limitTv)
        row2.addView(speedTv)
        row2.addView(cruiseTv)
        card.addView(row2)

        // Row 3: Camera Alert (hidden unless active)
        val camTv = TextView(ctx).apply {
            visibility = View.GONE
            setTextColor(Color.rgb(254, 202, 202))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(ctx, 8f), dp(ctx, 3f), dp(ctx, 8f), dp(ctx, 3f))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 8f).toFloat()
                setColor(Color.argb(56, 239, 68, 68))
                setStroke(dp(ctx, 1f), Color.argb(120, 248, 113, 113))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 6f) }
        }
        card.addView(camTv)

        // Drag + Tap to return to fullscreen
        var startX = 0; var startY = 0
        var touchX = 0f; var touchY = 0f
        var moved = false
        card.setOnTouchListener { _, ev ->
            val curLp = layoutParams ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = curLp.x; startY = curLp.y
                    touchX = ev.rawX; touchY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).roundToInt()
                    val dy = (ev.rawY - touchY).roundToInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    if (moved) {
                        curLp.x = startX + dx
                        curLp.y = startY + dy
                        runCatching { manager.updateViewLayout(card, curLp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.edit().putInt(KEY_POS_X, curLp.x).putInt(KEY_POS_Y, curLp.y).apply()
                    } else {
                        bringMainToFront(ctx)
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            manager.addView(card, lp)
            rootView = card
            tvTurnArrow = arrowTv; tvDist = distTv; tvRoad = roadTv
            tvLimit = limitTv; tvSpeed = speedTv; tvCruise = cruiseTv; tvCam = camTv
            isShowing = true
            refreshContent()
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed(tickRunnable, 500L)
        }.onFailure {
            Log.w(TAG, "addView failed: ${it.message}")
            hide()
        }
    }

    private fun bringMainToFront(ctx: Context) {
        runCatching {
            val intent = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            ctx.startActivity(intent)
        }
    }

    private fun iconGlyph(iconType: Int): String = when (iconType) {
        2 -> "↰"
        3 -> "↱"
        4 -> "↖"
        5 -> "↗"
        6 -> "↙"
        7 -> "↘"
        8 -> "↶"
        9 -> "↑"
        11, 12 -> "⟳"
        15 -> "🏁"
        16 -> "🚇"
        19 -> "↷"
        else -> "↑"
    }

    private fun refreshContent() {
        val act = MainActivity.instance
        val now = System.currentTimeMillis()
        val navActive = AmapSdkNavManager.isNavigating
        val step = if (navActive) AmapSdkNavManager.srStep() else null

        if (navActive && act != null) {
            val distM = (step?.meters ?: act.naviState.nTBTDist).coerceAtLeast(0)
            val distStr = if (distM >= 1000) String.format(Locale.US, "%.1f 公里", distM / 1000.0) else "${distM} 米"
            val road = act.naviState.szTBTMainText?.takeIf { it.isNotBlank() }
                ?: act.naviState.szPosRoadName?.takeIf { it.isNotBlank() } ?: "沿当前道路行驶"
            tvTurnArrow?.text = iconGlyph(act.nTBTTurnTypeMain)
            tvDist?.text = distStr
            tvRoad?.text = road
        } else {
            val curRoad = act?.naviState?.szPosRoadName?.takeIf { it.isNotBlank() && it != "当前道路" }
                ?: AmapSdkNavManager.cruiseRoadName.takeIf { it.isNotBlank() && (now - AmapSdkNavManager.cruiseCongestionAtMs) in 0L..15_000L }
                ?: "点击返回 AmapNavi SR"
            tvTurnArrow?.text = "▲"
            tvDist?.text = "智能巡航中"
            tvRoad?.text = curRoad
        }

        // Speed / Limit / C3 Cruise
        val carStateMap = NaviV2Bridge.compactLatest("carState")?.values
        val controlsMap = NaviV2Bridge.compactLatest("controlsState")?.values
        fun Map<String, Any?>?.fNum(k: String): Float? = (this?.get(k) as? Number)?.toFloat()
        fun Map<String, Any?>?.fBool(k: String): Boolean = (this?.get(k) as? Boolean) == true
        val vKph = carStateMap.fNum("vEgoCluster")?.let { it * 3.6f }
            ?: carStateMap.fNum("vEgo")?.let { it * 3.6f }
            ?: (if (com.carrot.amapnavi.carState.vEgo > 0) com.carrot.amapnavi.carState.vEgo.toFloat() else 0f)
        tvSpeed?.text = "${vKph.roundToInt()} km/h"

        val cruiseKph = controlsMap.fNum("vCruiseCluster")?.takeIf { it in 1f..249f }
            ?: carStateMap.fNum("vCruiseCluster")?.takeIf { it in 1f..249f }
            ?: controlsMap.fNum("vCruise")?.takeIf { it in 1f..249f }
            ?: 0f
        val engaged = controlsMap.fBool("enabled") ||
            ((carStateMap?.get("cruiseState") as? Map<*, *>)?.get("enabled") as? Boolean == true)
        tvCruise?.let { ct ->
            if (engaged && cruiseKph > 0f) {
                ct.text = "巡航 ${cruiseKph.roundToInt()}"
                ct.setTextColor(Color.rgb(52, 211, 153))
                (ct.background as? GradientDrawable)?.setColor(Color.argb(46, 16, 185, 129))
            } else {
                ct.text = if (cruiseKph > 0f) "待机 ${cruiseKph.roundToInt()}" else "待机"
                ct.setTextColor(Color.rgb(148, 163, 184))
                (ct.background as? GradientDrawable)?.setColor(Color.argb(38, 148, 163, 184))
            }
        }

        val limitKph = act?.naviState?.nRoadLimitSpeed?.takeIf { it in 10..150 }
            ?: (if ((now - AmapSdkNavManager.cruiseCameraAtMs) in 0L..10_000L) AmapSdkNavManager.cruiseCameraSpeedKph.takeIf { it in 20..150 } else null)
            ?: 0
        tvLimit?.text = if (limitKph > 0) "$limitKph" else "--"

        // Camera alert
        val sdiDist = act?.naviState?.nSdiDist ?: -1
        val sdiSpd = act?.naviState?.nSdiSpeedLimit ?: 0
        val camDist = when {
            navActive && sdiDist in 1..600 -> sdiDist
            !navActive && (now - AmapSdkNavManager.cruiseCameraAtMs) in 0L..10_000L && AmapSdkNavManager.cruiseCameraDistM in 1..600 ->
                AmapSdkNavManager.cruiseCameraDistM
            else -> 0
        }
        val camSpd = when {
            navActive && sdiSpd in 20..150 -> sdiSpd
            !navActive && (now - AmapSdkNavManager.cruiseCameraAtMs) in 0L..10_000L && AmapSdkNavManager.cruiseCameraSpeedKph in 20..150 ->
                AmapSdkNavManager.cruiseCameraSpeedKph
            else -> 0
        }
        tvCam?.let { ct ->
            if (camDist > 0) {
                ct.visibility = View.VISIBLE
                ct.text = if (camSpd > 0) "📷 限速${camSpd} · 前方测速 ${camDist}m" else "📷 前方测速 ${camDist}m"
            } else {
                ct.visibility = View.GONE
            }
        }
    }
}
