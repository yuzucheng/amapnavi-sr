package com.carrot.amapnavi.launcher

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.carrot.amapnavi.MainActivity
import com.carrot.amapnavi.R
import com.carrot.amapnavi.carrotManValid
import com.carrot.amapnavi.isEmbeddedHomeDisplay
import com.carrot.amapnavi.sdk.AmapSdkNavManager
import com.carrot.amapnavi.srStageResizeNotify
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 通用零 Root 车机主桌面控制器（内嵌于 MainActivity 单实例中）：
 *  - 左侧窄栏：本应用全屏/桌面切换 + 3 个可长按自定义常用 App 图标 + 全部应用抽屉
 *  - 中左超大宽幅（约 70~74%）：原生主屏运行 AmapNavi SR（3D SR + 高德分屏，原生触摸与键盘，切换永不断导航）
 *  - 右侧单栏（约 25%）：上方大号时间/日期/星期卡片 + 下方实时音乐卡片（封面、歌名、上一首/暂停/下一首）
 *  - 手机端默认完全隐藏，零打扰；任意安卓车机均可一键启用或设为默认桌面，随时可切回原厂桌面。
 */
internal class CarDesktopController(private val host: MainActivity) {

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var shellRoot: LinearLayout? = null
    private var dockBar: LinearLayout? = null
    private var stageContainer: FrameLayout? = null
    private var rightSidebar: LinearLayout? = null
    private var drawerOverlay: FrameLayout? = null

    // 左侧快捷栏
    private var dockStatusDot: View? = null
    private var dockAppsWrap: LinearLayout? = null
    private var dockDrawerBtn: TextView? = null

    // 右上时钟卡片
    private var clockCard: LinearLayout? = null
    private var tvClockStatus: TextView? = null
    private var btnExpandFull: TextView? = null
    private var tvClockTime: TextView? = null
    private var tvClockDate: TextView? = null
    private var tvClockWeek: TextView? = null

    // 右下音乐卡片
    private var musicCard: LinearLayout? = null
    private var ivMusicArt: ImageView? = null
    private var tvMusicArtFallback: TextView? = null
    private var tvMusicTitle: TextView? = null
    private var tvMusicArtist: TextView? = null
    private var btnMusicPerm: TextView? = null
    private var btnMusicPrev: MediaGlyphView? = null
    private var btnMusicPlay: MediaGlyphView? = null
    private var btnMusicNext: MediaGlyphView? = null

    // 应用抽屉
    private var drawerPanel: LinearLayout? = null
    private var drawerTitle: TextView? = null
    private var drawerSub: TextView? = null
    private var drawerGrid: GridView? = null
    private var drawerSetHomeBtn: TextView? = null
    private var drawerStockBtn: TextView? = null
    private var drawerPermBtn: TextView? = null
    private var cachedApps: List<CarLauncherHelper.AppItem> = emptyList()

    private var musicController: CarMusicController? = null
    private var lastMusicSnapshot: CarMusicController.MusicSnapshot? = null

    private var isNight: Boolean = true
    private var desktopActive: Boolean = false
    private var userCollapsedToFullscreen: Boolean = false
    private var tickerRunning: Boolean = false

    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("yyyy/MM/dd", Locale.getDefault())
    private val weekNames = arrayOf("星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六")

    private val clockTicker = object : Runnable {
        override fun run() {
            if (!tickerRunning) return
            updateClockAndStatus()
            handler.postDelayed(this, 1000L)
        }
    }

    fun isDesktopActive(): Boolean = desktopActive

    fun isDrawerOpen(): Boolean = drawerOverlay?.visibility == View.VISIBLE

    fun attach() {
        shellRoot = host.findViewById(R.id.carDesktopShell)
        dockBar = host.findViewById(R.id.carDockBar)
        stageContainer = host.findViewById(R.id.srStageContainer)
        rightSidebar = host.findViewById(R.id.carRightSidebar)
        drawerOverlay = host.findViewById(R.id.carAppDrawerOverlay)

        buildDockBarUi()
        buildRightSidebarUi()
        buildAppDrawerUi()

        musicController = CarMusicController(host) { snap ->
            lastMusicSnapshot = snap
            renderMusicCard(snap)
        }

        evaluateActivation(host.intent, forceExpand = isHomeIntent(host.intent))
    }

    fun onNewIntent(intent: Intent?) {
        val home = isHomeIntent(intent)
        if (home) {
            closeDrawer()
            userCollapsedToFullscreen = false
            CarLauncherHelper.setDesktopPrefEnabled(host, true)
        }
        evaluateActivation(intent, forceExpand = home)
    }

    fun onResume() {
        evaluateActivation(host.intent, forceExpand = false)
        if (desktopActive) {
            applyImmersiveSystemBars(true)
            startTicker()
            musicController?.start()
            refreshDockShortcuts()
            updateClockAndStatus()
        } else {
            applyImmersiveSystemBars(false)
            stopTicker()
            musicController?.stop()
        }
    }

    fun onPause() {
        stopTicker()
        musicController?.stop()
    }

    fun onDestroy() {
        stopTicker()
        musicController?.stop()
        musicController = null
    }

    fun onConfigurationChanged() {
        if (desktopActive) {
            applyResponsiveSizing()
            applyThemeStyles()
        } else {
            evaluateActivation(host.intent, forceExpand = false)
        }
    }

    fun setNightMode(dark: Boolean) {
        if (isNight == dark && clockCard != null) return
        isNight = dark
        applyThemeStyles()
        lastMusicSnapshot?.let { renderMusicCard(it) }
    }

    fun setShellVisible(visible: Boolean) {
        shellRoot?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (!visible) closeDrawer()
    }

    fun toggleFullscreenVsDesktop() {
        if (host.isEmbeddedHomeDisplay()) return
        if (desktopActive) {
            userCollapsedToFullscreen = true
            applyDesktopVisibility(false)
        } else {
            userCollapsedToFullscreen = false
            CarLauncherHelper.setDesktopPrefEnabled(host, true)
            applyDesktopVisibility(canUseCarDesktop())
        }
        notifyWebDesktopState()
    }

    fun setDesktopPreferenceFromMenu(enabled: Boolean) {
        CarLauncherHelper.setDesktopPrefEnabled(host, enabled)
        userCollapsedToFullscreen = !enabled
        applyDesktopVisibility(enabled && canUseCarDesktop())
        notifyWebDesktopState()
    }

    fun buildStatusJson(): JSONObject {
        val isDef = CarLauncherHelper.isDefaultHomeLauncher(host)
        val hasPerm = CarLauncherHelper.hasNotificationAccess(host)
        val stockLabel = CarLauncherHelper.getStockLauncherLabel(host)
        return JSONObject().apply {
            put("active", desktopActive)
            put("enabledPref", CarLauncherHelper.isDesktopPrefEnabled(host))
            put("isDefaultHome", isDef)
            put("hasMediaPermission", hasPerm)
            put("stockLauncherLabel", stockLabel)
            put("canUseDesktop", canUseCarDesktop())
        }
    }

    private fun notifyWebDesktopState() {
        val json = buildStatusJson().toString()
        host.srWebView?.evaluateJavascript(
            "window.onCarDesktopState && window.onCarDesktopState($json)",
            null
        )
    }

    private fun isHomeIntent(intent: Intent?): Boolean {
        return intent?.hasCategory(Intent.CATEGORY_HOME) == true
    }

    private fun canUseCarDesktop(): Boolean {
        if (host.isEmbeddedHomeDisplay()) return false
        val dm = host.resources.displayMetrics
        return dm.widthPixels > dm.heightPixels
    }

    private fun evaluateActivation(intent: Intent?, forceExpand: Boolean) {
        if (!canUseCarDesktop()) {
            applyDesktopVisibility(false)
            return
        }
        val home = isHomeIntent(intent)
        val isDefHome = CarLauncherHelper.isDefaultHomeLauncher(host)
        val prefOn = CarLauncherHelper.isDesktopPrefEnabled(host)
        val want = when {
            forceExpand || home -> true
            userCollapsedToFullscreen -> false
            isDefHome || prefOn -> true
            else -> false
        }
        applyDesktopVisibility(want)
    }

    private fun applyDesktopVisibility(show: Boolean) {
        val changed = (desktopActive != show)
        desktopActive = show

        dockBar?.visibility = if (show) View.VISIBLE else View.GONE
        rightSidebar?.visibility = if (show) View.VISIBLE else View.GONE

        val shell = shellRoot
        val stage = stageContainer
        if (shell != null && stage != null) {
            val pad = if (show) dp(8) else 0
            shell.setPadding(pad, pad, pad, pad)
            val lp = stage.layoutParams as? LinearLayout.LayoutParams
            if (lp != null) {
                val gap = if (show) dp(8) else 0
                lp.setMargins(gap, 0, gap, 0)
                stage.layoutParams = lp
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                if (show) {
                    val radius = dp(18).toFloat()
                    stage.outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, radius)
                        }
                    }
                    stage.clipToOutline = true
                } else {
                    stage.outlineProvider = ViewOutlineProvider.BACKGROUND
                    stage.clipToOutline = false
                }
            }
        }

        if (show) {
            applyImmersiveSystemBars(true)
            applyResponsiveSizing()
            applyThemeStyles()
            refreshDockShortcuts()
            startTicker()
            musicController?.start()
            updateClockAndStatus()
        } else {
            applyImmersiveSystemBars(false)
            closeDrawer()
            stopTicker()
            musicController?.stop()
            shellRoot?.setBackgroundColor(Color.BLACK)
        }

        if (changed) {
            host.srStageResizeNotify()
            notifyWebDesktopState()
        }
    }

    private fun startTicker() {
        if (tickerRunning) return
        tickerRunning = true
        handler.removeCallbacks(clockTicker)
        handler.post(clockTicker)
    }

    private fun stopTicker() {
        tickerRunning = false
        handler.removeCallbacks(clockTicker)
    }

    private fun applyResponsiveSizing() {
        val dm = host.resources.displayMetrics
        val wDp = dm.widthPixels / dm.density
        val hDp = dm.heightPixels / dm.density

        val dockWidthDp = (wDp * 0.068f).coerceIn(58f, 76f)
        val rightWidthDp = (wDp * 0.255f).coerceIn(220f, 350f)

        dockBar?.layoutParams = (dockBar?.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(dp(dockWidthDp), ViewGroup.LayoutParams.MATCH_PARENT)).apply {
            width = dp(dockWidthDp)
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }

        rightSidebar?.layoutParams = (rightSidebar?.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(dp(rightWidthDp), ViewGroup.LayoutParams.MATCH_PARENT)).apply {
            width = dp(rightWidthDp)
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }

        // 时钟字号根据屏幕高度动态适配（支持 1024x600 / 1280x720 / 1920x720 / 2000x1200）
        val clockSp = (hDp * 0.105f).coerceIn(34f, 54f)
        tvClockTime?.setTextSize(TypedValue.COMPLEX_UNIT_SP, clockSp)
        val dateSp = (hDp * 0.031f).coerceIn(12.5f, 16.5f)
        tvClockDate?.setTextSize(TypedValue.COMPLEX_UNIT_SP, dateSp)
        tvClockWeek?.setTextSize(TypedValue.COMPLEX_UNIT_SP, dateSp)

        val artSizeDp = (rightWidthDp * 0.31f).coerceIn(60f, 88f)
        ivMusicArt?.parent?.let { wrap ->
            (wrap as? View)?.layoutParams?.let { lp ->
                lp.width = dp(artSizeDp)
                lp.height = dp(artSizeDp)
                wrap.layoutParams = lp
            }
        }
    }

    private fun buildDockBarUi() {
        val dock = dockBar ?: return
        dock.removeAllViews()
        dock.orientation = LinearLayout.VERTICAL
        dock.gravity = Gravity.CENTER_HORIZONTAL
        dock.setPadding(dp(6), dp(10), dp(6), dp(10))

        // 顶部状态圆点
        val dot = View(host).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                bottomMargin = dp(10)
            }
        }
        dockStatusDot = dot
        dock.addView(dot)

        // 中部快捷图标区
        val wrap = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        dockAppsWrap = wrap
        dock.addView(wrap)

        // 底部全部应用按钮
        val drawerBtn = TextView(host).apply {
            text = "⊞"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply {
                topMargin = dp(8)
            }
            contentDescription = "全部应用"
            setOnClickListener { openDrawer() }
        }
        dockDrawerBtn = drawerBtn
        dock.addView(drawerBtn)
    }

    private fun refreshDockShortcuts() {
        val wrap = dockAppsWrap ?: return
        wrap.removeAllViews()

        // 槽位 0：固定为 AmapNavi SR（点击切换全屏/桌面）
        val selfIcon = runCatching { host.applicationInfo.loadIcon(host.packageManager) }.getOrNull()
        wrap.addView(
            createDockIconTile(
                iconDrawable = selfIcon,
                label = "AmapNavi SR",
                highlighted = true,
                onClick = {
                    if (isDrawerOpen()) closeDrawer() else toggleFullscreenVsDesktop()
                },
                onLongClick = {
                    Toast.makeText(host, "点按可一键切换全屏导航 / 桌面分栏", Toast.LENGTH_SHORT).show()
                }
            )
        )

        // 槽位 1..3：常用 App（长按可自定义）
        val pkgs = CarLauncherHelper.getDockPackages(host)
        val pm = host.packageManager
        for (i in 0 until 3) {
            val pkg = pkgs.getOrNull(i)
            val icon = pkg?.let { runCatching { pm.getApplicationIcon(it) }.getOrNull() }
            val label = pkg?.let {
                runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString() }.getOrNull()
            } ?: "快捷应用"
            wrap.addView(
                createDockIconTile(
                    iconDrawable = icon,
                    label = label,
                    highlighted = false,
                    onClick = {
                        closeDrawer()
                        if (pkg != null) {
                            CarLauncherHelper.launchPackage(host, pkg)
                        } else {
                            openDrawer()
                        }
                    },
                    onLongClick = {
                        showPickDockSlotAppDialog(i)
                    }
                )
            )
        }
    }

    private fun createDockIconTile(
        iconDrawable: android.graphics.drawable.Drawable?,
        label: String,
        highlighted: Boolean,
        onClick: () -> Unit,
        onLongClick: () -> Unit
    ): View {
        val box = FrameLayout(host).apply {
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply {
                topMargin = dp(7)
                bottomMargin = dp(7)
            }
            contentDescription = label
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                if (highlighted) {
                    setColor(if (isNight) 0x333B82F6 else 0x262563EB)
                    setStroke(dp(1.5f), if (isNight) 0xCC60A5FA.toInt() else 0xCC2563EB.toInt())
                } else {
                    setColor(if (isNight) 0x1AFFFFFF else 0x140F172A)
                }
            }
            setOnClickListener { onClick() }
            setOnLongClickListener {
                onLongClick()
                true
            }
        }
        val iv = ImageView(host).apply {
            layoutParams = FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER)
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (iconDrawable != null) {
                setImageDrawable(iconDrawable)
            } else {
                setImageResource(R.mipmap.ic_launcher)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, dp(9).toFloat())
                    }
                }
                clipToOutline = true
            }
        }
        box.addView(iv)
        return box
    }

    private fun buildRightSidebarUi() {
        val right = rightSidebar ?: return
        right.removeAllViews()
        right.orientation = LinearLayout.VERTICAL

        // ===== 上半部分：时间 + 日期 + 星期卡片 =====
        val cCard = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                0.44f
            ).apply {
                bottomMargin = dp(8)
            }
        }
        clockCard = cCard

        val headerRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val stTv = TextView(host).apply {
            text = "● 车机桌面"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvClockStatus = stTv
        headerRow.addView(stTv)

        val fullBtn = TextView(host).apply {
            text = "⛶ 全屏"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { toggleFullscreenVsDesktop() }
        }
        btnExpandFull = fullBtn
        headerRow.addView(fullBtn)
        cCard.addView(headerRow)

        val clockBody = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val timeTv = TextView(host).apply {
            text = "12:00"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 46f)
            setTypeface(Typeface.DEFAULT_BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                fontFeatureSettings = "tnum"
            }
        }
        tvClockTime = timeTv
        clockBody.addView(timeTv)

        val dateRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }
        val dateTv = TextView(host).apply {
            text = "2026/12/20"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        tvClockDate = dateTv
        dateRow.addView(dateTv)

        val weekTv = TextView(host).apply {
            text = "  星期日"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        tvClockWeek = weekTv
        dateRow.addView(weekTv)
        clockBody.addView(dateRow)
        cCard.addView(clockBody)
        right.addView(cCard)

        // ===== 下半部分：实时音乐卡片 =====
        val mCard = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                0.56f
            )
        }
        musicCard = mCard

        val infoRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setOnClickListener { musicController?.openActiveMusicApp() }
        }

        val artFrame = FrameLayout(host).apply {
            layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                marginEnd = dp(12)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, dp(14).toFloat())
                    }
                }
                clipToOutline = true
            }
        }
        val artFallback = TextView(host).apply {
            text = "♪"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        tvMusicArtFallback = artFallback
        artFrame.addView(artFallback)

        val artImg = ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        ivMusicArt = artImg
        artFrame.addView(artImg)
        infoRow.addView(artFrame)

        val metaCol = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(host).apply {
            text = "未在播放音乐"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        tvMusicTitle = titleTv
        metaCol.addView(titleTv)

        val artistTv = TextView(host).apply {
            text = "点击打开音乐 App"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        tvMusicArtist = artistTv
        metaCol.addView(artistTv)

        val permBadge = TextView(host).apply {
            text = "授权同步歌名封面 ↗"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFDE68A.toInt())
            setPadding(dp(8), dp(3), dp(8), dp(3))
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0x33F59E0B)
                setStroke(dp(1), 0x80F59E0B.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            setOnClickListener { CarLauncherHelper.openNotificationAccessSettings(host) }
        }
        btnMusicPerm = permBadge
        metaCol.addView(permBadge)

        infoRow.addView(metaCol)
        mCard.addView(infoRow)

        // 底部播放控制按钮行
        val ctrlRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val prevBtn = MediaGlyphView(host, MediaGlyph.PREV).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                marginEnd = dp(18)
            }
            contentDescription = "上一首"
            setOnClickListener { musicController?.skipToPrevious() }
        }
        btnMusicPrev = prevBtn
        ctrlRow.addView(prevBtn)

        val playBtn = MediaGlyphView(host, MediaGlyph.PLAY).apply {
            glyphColor = Color.WHITE
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            contentDescription = "播放或暂停"
            setOnClickListener { musicController?.togglePlayPause() }
        }
        btnMusicPlay = playBtn
        ctrlRow.addView(playBtn)

        val nextBtn = MediaGlyphView(host, MediaGlyph.NEXT).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                marginStart = dp(18)
            }
            contentDescription = "下一首"
            setOnClickListener { musicController?.skipToNext() }
        }
        btnMusicNext = nextBtn
        ctrlRow.addView(nextBtn)

        mCard.addView(ctrlRow)
        right.addView(mCard)
    }

    private fun buildAppDrawerUi() {
        val overlay = drawerOverlay ?: return
        overlay.removeAllViews()
        overlay.visibility = View.GONE
        overlay.isClickable = true
        overlay.setBackgroundColor(0xD9070D18.toInt())
        overlay.setOnClickListener { closeDrawer() }

        val panel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(20), dp(16), dp(20), dp(16))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                setMargins(dp(48), dp(24), dp(48), dp(24))
            }
        }
        drawerPanel = panel

        // 抽屉顶部栏
        val topBar = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val titleCol = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tTv = TextView(host).apply {
            text = "全部应用"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        drawerTitle = tTv
        titleCol.addView(tTv)

        val subTv = TextView(host).apply {
            text = "长按图标可固定到左侧快捷栏"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        drawerSub = subTv
        titleCol.addView(subTv)
        topBar.addView(titleCol)

        fun makeActionChip(label: String, bgColor: Int, textColor: Int, onTap: () -> Unit): TextView {
            return TextView(host).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(textColor)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(bgColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
                setOnClickListener { onTap() }
            }
        }

        topBar.addView(
            makeActionChip("⛶ 全屏导航", 0x333B82F6, 0xFF93C5FD.toInt()) {
                closeDrawer()
                toggleFullscreenVsDesktop()
            }
        )

        val permChip = makeActionChip("🎵 音乐权限", 0x33F59E0B, 0xFFFDE68A.toInt()) {
            CarLauncherHelper.openNotificationAccessSettings(host)
        }
        drawerPermBtn = permChip
        topBar.addView(permChip)

        val homeChip = makeActionChip("🏠 设为默认桌面", 0x3310B981, 0xFF6EE7B7.toInt()) {
            CarLauncherHelper.openHomeSettings(host)
        }
        drawerSetHomeBtn = homeChip
        topBar.addView(homeChip)

        val stockChip = makeActionChip("↩ 原厂桌面", 0x26FFFFFF, 0xFFE2E8F0.toInt()) {
            closeDrawer()
            CarLauncherHelper.launchStockLauncher(host)
        }
        drawerStockBtn = stockChip
        topBar.addView(stockChip)

        val closeBtn = TextView(host).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(0xFFE2E8F0.toInt())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x26FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(10) }
            setOnClickListener { closeDrawer() }
        }
        topBar.addView(closeBtn)
        panel.addView(topBar)

        val grid = GridView(host).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(102)
            horizontalSpacing = dp(10)
            verticalSpacing = dp(14)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setOnItemClickListener { _, _, position, _ ->
                val item = cachedApps.getOrNull(position) ?: return@setOnItemClickListener
                closeDrawer()
                if (item.packageName == host.packageName) {
                    host.srWebView?.visibility = View.VISIBLE
                } else {
                    CarLauncherHelper.launchActivity(host, item.packageName, item.activityName)
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val item = cachedApps.getOrNull(position) ?: return@setOnItemLongClickListener true
                if (item.packageName != host.packageName) {
                    showPinAppToDockDialog(item)
                }
                true
            }
        }
        drawerGrid = grid
        panel.addView(grid)
        overlay.addView(panel)
    }

    fun openDrawer() {
        val overlay = drawerOverlay ?: return
        val isDef = CarLauncherHelper.isDefaultHomeLauncher(host)
        drawerSetHomeBtn?.text = if (isDef) "✓ 切换默认桌面" else "🏠 设为默认桌面"
        drawerStockBtn?.text = "↩ ${CarLauncherHelper.getStockLauncherLabel(host)}"
        drawerPermBtn?.visibility = if (CarLauncherHelper.hasNotificationAccess(host)) View.GONE else View.VISIBLE
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()

        if (cachedApps.isEmpty()) {
            ioExecutor.execute {
                val apps = CarLauncherHelper.loadLaunchableApps(host)
                handler.post {
                    cachedApps = apps
                    drawerGrid?.adapter = AppGridAdapter(apps)
                }
            }
        } else {
            drawerGrid?.adapter = AppGridAdapter(cachedApps)
            // 后台静默刷新一次，感知新装/卸载的 App
            ioExecutor.execute {
                val apps = CarLauncherHelper.loadLaunchableApps(host)
                handler.post {
                    cachedApps = apps
                    if (isDrawerOpen()) {
                        drawerGrid?.adapter = AppGridAdapter(apps)
                    }
                }
            }
        }
    }

    fun closeDrawer() {
        drawerOverlay?.visibility = View.GONE
    }

    private fun showPinAppToDockDialog(item: CarLauncherHelper.AppItem) {
        val slots = arrayOf("固定到左侧第 2 格", "固定到左侧第 3 格", "固定到左侧第 4 格")
        AlertDialog.Builder(host)
            .setTitle("固定「${item.label}」")
            .setItems(slots) { _, which ->
                CarLauncherHelper.setDockSlotPackage(host, which, item.packageName)
                refreshDockShortcuts()
                Toast.makeText(host, "已将「${item.label}」固定到左侧快捷栏", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPickDockSlotAppDialog(slotIndex: Int) {
        ioExecutor.execute {
            val apps = CarLauncherHelper.loadLaunchableApps(host)
                .filter { it.packageName != host.packageName }
            handler.post {
                if (apps.isEmpty()) return@post
                val labels = apps.map { it.label }.toTypedArray()
                AlertDialog.Builder(host)
                    .setTitle("选择左侧第 ${slotIndex + 2} 格快捷应用")
                    .setItems(labels) { _, which ->
                        val picked = apps[which]
                        CarLauncherHelper.setDockSlotPackage(host, slotIndex, picked.packageName)
                        refreshDockShortcuts()
                        Toast.makeText(host, "已替换为「${picked.label}」", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun updateClockAndStatus() {
        val now = Date()
        tvClockTime?.text = timeFmt.format(now)
        tvClockDate?.text = dateFmt.format(now)
        val cal = java.util.Calendar.getInstance().apply { time = now }
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK).coerceIn(1, 7)
        tvClockWeek?.text = "  ${weekNames[dow - 1]}"

        val navActive = AmapSdkNavManager.isNavigating
        val c3Online = carrotManValid
        val (dotColor, statusText) = when {
            navActive -> 0xFF38BDF8.toInt() to "● 导航中"
            c3Online -> 0xFF22C55E.toInt() to "● C3 已连"
            else -> 0xFF94A3B8.toInt() to "● 车机桌面"
        }
        dockStatusDot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        tvClockStatus?.text = statusText
        tvClockStatus?.setTextColor(dotColor)
    }

    private fun renderMusicCard(snap: CarMusicController.MusicSnapshot) {
        tvMusicTitle?.text = snap.title
        val sub = when {
            snap.artist.isNotBlank() && snap.appName.isNotBlank() && !snap.artist.contains(snap.appName) ->
                "${snap.artist} · ${snap.appName}"
            snap.artist.isNotBlank() -> snap.artist
            snap.appName.isNotBlank() -> snap.appName
            else -> "点击打开音乐 App"
        }
        tvMusicArtist?.text = sub
        btnMusicPlay?.setGlyph(if (snap.isPlaying) MediaGlyph.PAUSE else MediaGlyph.PLAY)
        btnMusicPerm?.visibility = if (snap.hasAccess) View.GONE else View.VISIBLE

        val bmp = snap.artwork
        if (bmp != null && !bmp.isRecycled) {
            ivMusicArt?.setImageBitmap(bmp)
            ivMusicArt?.visibility = View.VISIBLE
            tvMusicArtFallback?.visibility = View.GONE
            applyMusicCardTintFromArt(bmp)
        } else {
            ivMusicArt?.visibility = View.GONE
            tvMusicArtFallback?.visibility = View.VISIBLE
            applyMusicCardDefaultBg()
        }
    }

    private fun applyMusicCardTintFromArt(bmp: Bitmap) {
        val accent = runCatching {
            val scaled = Bitmap.createScaledBitmap(bmp, 4, 4, true)
            var r = 0; var g = 0; var b = 0; var n = 0
            for (x in 0 until 4) {
                for (y in 0 until 4) {
                    val p = scaled.getPixel(x, y)
                    r += Color.red(p); g += Color.green(p); b += Color.blue(p); n++
                }
            }
            scaled.recycle()
            if (isNight) {
                Color.rgb((r / n) / 4 + 14, (g / n) / 4 + 20, (b / n) / 4 + 34)
            } else {
                Color.rgb(230 + (r / n) / 10, 234 + (g / n) / 10, 242 + (b / n) / 10)
            }
        }.getOrElse { if (isNight) 0xFF152238.toInt() else 0xFFF8FAFC.toInt() }

        musicCard?.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(accent, if (isNight) 0xFF0D1626.toInt() else 0xFFEEF4FC.toInt())
        ).apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), if (isNight) 0xFF283C60.toInt() else 0xFFCFDCEC.toInt())
        }
    }

    private fun applyMusicCardDefaultBg() {
        musicCard?.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (isNight) intArrayOf(0xFF16243D.toInt(), 0xFF0D1626.toInt())
            else intArrayOf(0xFFFFFFFF.toInt(), 0xFFEEF4FC.toInt())
        ).apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), if (isNight) 0xFF243656.toInt() else 0xFFCFDCEC.toInt())
        }
    }

    private fun applyThemeStyles() {
        if (!desktopActive) return
        val bgCanvas = if (isNight) 0xFF080E19.toInt() else 0xFFE4ECF6.toInt()
        val cardBorder = if (isNight) 0xFF243656.toInt() else 0xFFCFDCEC.toInt()
        val primaryText = if (isNight) 0xFFF8FAFC.toInt() else 0xFF0F172A.toInt()
        val secondaryText = if (isNight) 0xFF94A3B8.toInt() else 0xFF475569.toInt()

        shellRoot?.setBackgroundColor(bgCanvas)

        dockBar?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            if (isNight) intArrayOf(0xFF121D31.toInt(), 0xFF0C1424.toInt())
            else intArrayOf(0xFFFBFCFE.toInt(), 0xFFEEF4FC.toInt())
        ).apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), cardBorder)
        }

        dockDrawerBtn?.apply {
            setTextColor(primaryText)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (isNight) 0x22FFFFFF else 0x160F172A)
            }
        }

        clockCard?.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (isNight) intArrayOf(0xFF16243D.toInt(), 0xFF0E182B.toInt())
            else intArrayOf(0xFFFFFFFF.toInt(), 0xFFF0F5FC.toInt())
        ).apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), cardBorder)
        }

        btnExpandFull?.apply {
            setTextColor(if (isNight) 0xFFCBD5E1.toInt() else 0xFF334155.toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(if (isNight) 0x1FFFFFFF else 0x140F172A)
            }
        }

        tvClockTime?.setTextColor(primaryText)
        tvClockDate?.setTextColor(secondaryText)
        tvClockWeek?.setTextColor(secondaryText)

        applyMusicCardDefaultBg()
        tvMusicArtFallback?.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF2563EB.toInt(), 0xFF7C3AED.toInt())
        )
        tvMusicTitle?.setTextColor(primaryText)
        tvMusicArtist?.setTextColor(secondaryText)

        val ctrlBgColor = if (isNight) 0x1FFFFFFF else 0x140F172A
        btnMusicPrev?.apply {
            glyphColor = primaryText
            invalidate()
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ctrlBgColor)
            }
        }
        btnMusicNext?.apply {
            glyphColor = primaryText
            invalidate()
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ctrlBgColor)
            }
        }
        btnMusicPlay?.apply {
            glyphColor = Color.WHITE
            invalidate()
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF3B82F6.toInt(), 0xFF2563EB.toInt())
            ).apply {
                shape = GradientDrawable.OVAL
            }
        }

        drawerPanel?.background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(if (isNight) 0xF5111B2E.toInt() else 0xF7F8FAFC.toInt())
            setStroke(dp(1), cardBorder)
        }
        drawerTitle?.setTextColor(primaryText)
        drawerSub?.setTextColor(secondaryText)

        refreshDockShortcuts()
    }

    private fun applyImmersiveSystemBars(immersive: Boolean) {
        val w = host.window ?: return
        runCatching {
            if (immersive) {
                w.statusBarColor = Color.TRANSPARENT
                w.navigationBarColor = Color.TRANSPARENT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    w.setDecorFitsSystemWindows(false)
                    w.insetsController?.let { ic ->
                        ic.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                        ic.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    }
                } else {
                    @Suppress("DEPRECATION")
                    w.decorView.systemUiVisibility = (
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        )
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    w.setDecorFitsSystemWindows(true)
                    w.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                } else {
                    @Suppress("DEPRECATION")
                    w.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
                }
            }
        }
    }

    private fun dp(v: Float): Int = (host.resources.displayMetrics.density * v + 0.5f).toInt()
    private fun dp(v: Int): Int = dp(v.toFloat())

    private enum class MediaGlyph { PREV, PLAY, PAUSE, NEXT }

    private class MediaGlyphView(
        context: Context,
        private var glyph: MediaGlyph
    ) : View(context) {
        var glyphColor: Int = Color.WHITE
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        private val rect = RectF()

        fun setGlyph(next: MediaGlyph) {
            if (glyph != next) {
                glyph = next
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            paint.color = glyphColor
            val cx = w * 0.5f
            val cy = h * 0.5f
            val s = minOf(w, h) * 0.36f
            when (glyph) {
                MediaGlyph.PLAY -> {
                    path.reset()
                    path.moveTo(cx - s * 0.42f, cy - s * 0.58f)
                    path.lineTo(cx + s * 0.62f, cy)
                    path.lineTo(cx - s * 0.42f, cy + s * 0.58f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
                MediaGlyph.PAUSE -> {
                    val bw = s * 0.30f
                    val bh = s * 1.06f
                    val gap = s * 0.22f
                    val r = bw * 0.38f
                    rect.set(cx - gap * 0.5f - bw, cy - bh * 0.5f, cx - gap * 0.5f, cy + bh * 0.5f)
                    canvas.drawRoundRect(rect, r, r, paint)
                    rect.set(cx + gap * 0.5f, cy - bh * 0.5f, cx + gap * 0.5f + bw, cy + bh * 0.5f)
                    canvas.drawRoundRect(rect, r, r, paint)
                }
                MediaGlyph.PREV -> {
                    val bw = s * 0.19f
                    val bh = s * 0.88f
                    val r = bw * 0.45f
                    rect.set(cx - s * 0.58f, cy - bh * 0.5f, cx - s * 0.58f + bw, cy + bh * 0.5f)
                    canvas.drawRoundRect(rect, r, r, paint)
                    path.reset()
                    path.moveTo(cx - s * 0.30f, cy)
                    path.lineTo(cx + s * 0.54f, cy - bh * 0.5f)
                    path.lineTo(cx + s * 0.54f, cy + bh * 0.5f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
                MediaGlyph.NEXT -> {
                    val bw = s * 0.19f
                    val bh = s * 0.88f
                    val r = bw * 0.45f
                    rect.set(cx + s * 0.58f - bw, cy - bh * 0.5f, cx + s * 0.58f, cy + bh * 0.5f)
                    canvas.drawRoundRect(rect, r, r, paint)
                    path.reset()
                    path.moveTo(cx + s * 0.30f, cy)
                    path.lineTo(cx - s * 0.54f, cy - bh * 0.5f)
                    path.lineTo(cx - s * 0.54f, cy + bh * 0.5f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
            }
        }
    }

    private inner class AppGridAdapter(private val items: List<CarLauncherHelper.AppItem>) : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val item = items[position]
            val cell = (convertView as? LinearLayout) ?: LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(8), dp(6), dp(8))
                val iv = ImageView(host).apply {
                    tag = "icon"
                    layoutParams = LinearLayout.LayoutParams(dp(50), dp(50))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(v: View, o: Outline) {
                                o.setRoundRect(0, 0, v.width, v.height, dp(12).toFloat())
                            }
                        }
                        clipToOutline = true
                    }
                }
                val tv = TextView(host).apply {
                    tag = "label"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                }
                addView(iv)
                addView(tv)
            }
            val iv = cell.findViewWithTag<ImageView>("icon")
            val tv = cell.findViewWithTag<TextView>("label")
            iv.setImageDrawable(item.icon)
            tv.text = item.label
            tv.setTextColor(if (isNight) 0xFFE2E8F0.toInt() else 0xFF1E293B.toInt())
            return cell
        }
    }
}
