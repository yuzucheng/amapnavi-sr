package com.carrot.amapnavi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.carrot.amapnavi.cpv2.CoordinateConverter
import com.carrot.amapnavi.cpv2.PhoneFix
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Web API 规划折线 vs 实际行驶轨迹的实时对比画布。
 *
 * 不接地图 SDK、不需要额外 Key：纯 Canvas 等距投影自绘，离线也能看。
 * 蓝色 = API 折线，橙红 = 手机 GPS 实际轨迹，绿色三角 = 当前位置，
 * 黄色圆环 = 车机版 TBT 说的下一个转向点，红色虚线 = 车到折线的实时偏离。
 */
class RouteCompareView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    @Volatile private var route: RouteDisplay? = null
    @Volatile private var track: List<TrackPoint> = emptyList()
    @Volatile private var fix: PhoneFix? = null
    @Volatile private var guide: GuideSnapshot? = null

    /** true=北向上；false=车头向上 */
    var northUp: Boolean = true
        set(value) { field = value; invalidate() }

    /** null=自动缩放；否则为屏幕短边代表的米数 */
    var spanMeters: Double? = null
        set(value) { field = value; invalidate() }

    /** 顶部/底部文字条占用的像素，由 Activity 传入，避免图例和比例尺被盖住 */
    var topInsetPx: Float = 0f
        set(value) { field = value; invalidate() }
    var bottomInsetPx: Float = 0f
        set(value) { field = value; invalidate() }

    /** 最近一次算出的「车 → API 折线」偏离（米），无折线/无定位时为 null */
    @Volatile var offsetM: Double? = null
        private set

    /** 本次绘制实际采用的跨度，缩放按钮基于它做增减 */
    @Volatile private var currentSpanM: Double = 1000.0

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val bgColor = Color.parseColor("#101820")
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Color.parseColor("#243444")
    }
    private val routeOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(11f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#0A3A66")
    }
    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(6f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#42A5F5")
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FF7043")
    }
    private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#B3E5FC")
    }
    private val carPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#00E676")
    }
    private val carStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = Color.WHITE
    }
    private val amapCarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CE93D8")
    }
    private val tbtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4f)
        color = Color.parseColor("#FFD54F")
    }
    private val destPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#EF5350")
    }
    private val originPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#90A4AE")
    }
    private val offsetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(6f)), 0f)
        color = Color.parseColor("#FF5252")
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#ECEFF1")
        textSize = dp(12f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        textSize = dp(11f)
    }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CC0B1822")
    }

    private var cx = 0f
    private var cy = 0f
    private var centerLat = 0.0
    private var centerLon = 0.0
    private var rotRad = 0.0
    private var scale = 1.0   // px / meter
    private val pA = FloatArray(2)
    private val pB = FloatArray(2)

    fun render(
        route: RouteDisplay?,
        track: List<TrackPoint>,
        fix: PhoneFix?,
        guide: GuideSnapshot?,
    ) {
        this.route = route
        this.track = track
        this.fix = fix
        this.guide = guide
        invalidate()
    }

    fun zoomIn() {
        spanMeters = (currentSpanM * 0.65).coerceAtLeast(150.0)
    }

    fun zoomOut() {
        spanMeters = (currentSpanM * 1.55).coerceAtMost(20000.0)
    }

    fun fitAll() {
        spanMeters = null
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)
        if (width <= 0 || height <= 0) return

        val curRoute = route
        val curTrack = track
        val curFix = fix
        val curGuide = guide

        if (curRoute == null && curTrack.isEmpty() && curFix == null) {
            drawEmptyHint(canvas)
            offsetM = null
            return
        }

        setupProjection(curRoute, curTrack, curFix, curGuide)
        drawGrid(canvas)
        drawRoute(canvas, curRoute)
        drawTrack(canvas, curTrack)
        drawEndpoints(canvas, curRoute)
        drawAmapCar(canvas, curGuide)
        drawTbt(canvas, curRoute, curFix, curGuide)
        drawCar(canvas, curRoute, curFix, curGuide)
        drawScaleBar(canvas)
        drawCompass(canvas)
        drawLegend(canvas, curRoute, curTrack)
    }

    // ─────────────────────────── 投影 ───────────────────────────

    private fun setupProjection(
        route: RouteDisplay?,
        track: List<TrackPoint>,
        fix: PhoneFix?,
        guide: GuideSnapshot?,
    ) {
        var lat: Double? = fix?.latitude
        var lon: Double? = fix?.longitude
        if (lat == null || lon == null) {
            track.lastOrNull()?.let { lat = it.lat; lon = it.lon }
        }
        if (lat == null || lon == null) {
            guide?.let { g ->
                if (g.carLatGcj != null && g.carLonGcj != null) {
                    val wgs = CoordinateConverter.gcj02ToWgs84(g.carLatGcj, g.carLonGcj)
                    lat = wgs.first; lon = wgs.second
                }
            }
        }
        if (lat == null || lon == null) {
            route?.polyline?.firstOrNull()?.let { lat = it.first; lon = it.second }
        }
        centerLat = lat ?: 0.0
        centerLon = lon ?: 0.0

        val heading = fix?.headingDeg ?: guide?.carHeadingDeg?.toDouble() ?: 0.0
        rotRad = if (northUp) 0.0 else Math.toRadians(heading)

        val points = ArrayList<Pair<Double, Double>>()
        route?.polyline?.let { points.addAll(it) }
        track.forEach { points.add(it.lat to it.lon) }
        route?.destWgs?.let {
            if (distM(centerLat, centerLon, it.first, it.second) < 8000.0) points.add(it)
        }
        fix?.let { points.add(it.latitude to it.longitude) }
        var maxD = 0.0
        points.forEach { maxD = max(maxD, distM(centerLat, centerLon, it.first, it.second)) }

        currentSpanM = spanMeters ?: (maxD * 2.3).coerceIn(400.0, 12000.0)
        scale = min(width, height).toDouble() / currentSpanM
        cx = width / 2f
        cy = height / 2f
    }

    /** 局部米坐标 → 屏幕像素。北向上时 y 轴朝北；车头向上时整体旋转 heading。 */
    private fun project(lat: Double, lon: Double, out: FloatArray) {
        val cosLat = cos(Math.toRadians(centerLat))
        val mx = (lon - centerLon) * 111320.0 * cosLat
        val my = (lat - centerLat) * 111320.0
        val c = cos(rotRad)
        val s = sin(rotRad)
        val rx = c * mx - s * my
        val ry = s * mx + c * my
        out[0] = (cx + rx * scale).toFloat()
        out[1] = (cy - ry * scale).toFloat()
    }

    private fun drawGrid(canvas: Canvas) {
        val stepM = gridStep(currentSpanM)
        val cosLat = cos(Math.toRadians(centerLat)).coerceAtLeast(0.01)
        val latStep = stepM / 111320.0
        val lonStep = stepM / (111320.0 * cosLat)
        val halfLat = currentSpanM / 111320.0 * 1.6
        val halfLon = currentSpanM / (111320.0 * cosLat) * 1.6
        val baseLat = Math.round(centerLat / latStep) * latStep
        val baseLon = Math.round(centerLon / lonStep) * lonStep
        for (k in -14..14) {
            val la = baseLat + k * latStep
            project(la, centerLon - halfLon, pA)
            project(la, centerLon + halfLon, pB)
            canvas.drawLine(pA[0], pA[1], pB[0], pB[1], gridPaint)
            val lo = baseLon + k * lonStep
            project(centerLat - halfLat, lo, pA)
            project(centerLat + halfLat, lo, pB)
            canvas.drawLine(pA[0], pA[1], pB[0], pB[1], gridPaint)
        }
    }

    private fun gridStep(spanM: Double): Double {
        val candidates = doubleArrayOf(25.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0)
        val want = spanM / 8.0
        return candidates.firstOrNull { it >= want } ?: candidates.last()
    }

    // ─────────────────────────── 线 ───────────────────────────

    private fun drawRoute(canvas: Canvas, route: RouteDisplay?) {
        val poly = route?.polyline ?: return
        if (poly.size < 2) return
        val path = Path()
        for (i in poly.indices) {
            project(poly[i].first, poly[i].second, pA)
            if (i == 0) path.moveTo(pA[0], pA[1]) else path.lineTo(pA[0], pA[1])
        }
        canvas.drawPath(path, routeOuter)
        canvas.drawPath(path, routePaint)
        // 每隔若干点画一个节点，方便看出 256 点抽稀后的折线形状
        for (i in poly.indices step 8) {
            project(poly[i].first, poly[i].second, pA)
            canvas.drawCircle(pA[0], pA[1], dp(1.6f), nodePaint)
        }
    }

    private fun drawTrack(canvas: Canvas, track: List<TrackPoint>) {
        if (track.size < 2) return
        val path = Path()
        for (i in track.indices) {
            project(track[i].lat, track[i].lon, pA)
            if (i == 0) path.moveTo(pA[0], pA[1]) else path.lineTo(pA[0], pA[1])
        }
        canvas.drawPath(path, trackPaint)
    }

    private fun drawEndpoints(canvas: Canvas, route: RouteDisplay?) {
        route?.originWgs?.let {
            project(it.first, it.second, pA)
            canvas.drawCircle(pA[0], pA[1], dp(4f), originPaint)
            canvas.drawText("算路起点", pA[0] + dp(8f), pA[1] - dp(6f), labelPaint)
        }
        route?.destWgs?.let {
            project(it.first, it.second, pA)
            canvas.drawCircle(pA[0], pA[1], dp(6f), destPaint)
            canvas.drawText("终点", pA[0] + dp(9f), pA[1] - dp(6f), labelPaint)
        }
    }

    /** 广播里的车辆位置（GCJ-02 → WGS-84），用来和手机 GPS 点对照坐标系是否对齐。 */
    private fun drawAmapCar(canvas: Canvas, guide: GuideSnapshot?) {
        val g = guide ?: return
        if (g.carLatGcj == null || g.carLonGcj == null) return
        if (!CoordinateConverter.isInChina(g.carLatGcj, g.carLonGcj)) return
        val wgs = CoordinateConverter.gcj02ToWgs84(g.carLatGcj, g.carLonGcj)
        project(wgs.first, wgs.second, pA)
        canvas.drawCircle(pA[0], pA[1], dp(4f), amapCarPaint)
    }

    /** 车机版 TBT 说的下一个转向点：按广播距离沿 API 折线定位。 */
    private fun drawTbt(
        canvas: Canvas,
        route: RouteDisplay?,
        fix: PhoneFix?,
        guide: GuideSnapshot?,
    ) {
        val poly = route?.polyline ?: return
        val f = fix ?: return
        val g = guide ?: return
        if (g.tbtDistM <= 0 || poly.size < 2) return
        val nearest = nearestOnPolyline(f.latitude, f.longitude, poly) ?: return
        val target = pointAlong(poly, nearest.alongM + g.tbtDistM) ?: return
        project(target.first, target.second, pA)
        canvas.drawCircle(pA[0], pA[1], dp(10f), tbtPaint)
        val label = if (g.tbtText.isNotBlank()) g.tbtText else "TBT ${g.tbtDistM}m"
        canvas.drawText("${g.tbtDistM}m $label", pA[0] + dp(13f), pA[1] - dp(8f), labelPaint)
    }

    private fun drawCar(
        canvas: Canvas,
        route: RouteDisplay?,
        fix: PhoneFix?,
        guide: GuideSnapshot?,
    ) {
        val f = fix ?: run { offsetM = null; return }
        project(f.latitude, f.longitude, pA)

        val poly = route?.polyline
        if (poly != null && poly.size >= 2) {
            val nearest = nearestOnPolyline(f.latitude, f.longitude, poly)
            if (nearest != null) {
                offsetM = nearest.distanceM
                project(nearest.lat, nearest.lon, pB)
                offsetPaint.color = when {
                    nearest.distanceM < 20.0 -> Color.parseColor("#69F0AE")
                    nearest.distanceM < 50.0 -> Color.parseColor("#FFD54F")
                    else -> Color.parseColor("#FF5252")
                }
                canvas.drawLine(pA[0], pA[1], pB[0], pB[1], offsetPaint)
                canvas.drawCircle(pB[0], pB[1], dp(3f), offsetPaint)
                val midX = (pA[0] + pB[0]) / 2f
                val midY = (pA[1] + pB[1]) / 2f
                canvas.drawText("偏离 ${nearest.distanceM.toInt()}m", midX + dp(5f), midY - dp(5f), labelPaint)
            }
        } else {
            offsetM = null
        }

        val heading = f.headingDeg ?: guide?.carHeadingDeg?.toDouble() ?: 0.0
        val angle = if (northUp) heading else 0.0
        val a = Math.toRadians(angle)
        val c = cos(a).toFloat()
        val s = sin(a).toFloat()
        fun rot(x: Float, y: Float): Pair<Float, Float> = (x * c - y * s) to (x * s + y * c)
        val size = dp(13f)
        val v1 = rot(0f, -size)
        val v2 = rot(size * 0.7f, size * 0.8f)
        val v3 = rot(-size * 0.7f, size * 0.8f)
        val tri = Path().apply {
            moveTo(pA[0] + v1.first, pA[1] + v1.second)
            lineTo(pA[0] + v2.first, pA[1] + v2.second)
            lineTo(pA[0] + v3.first, pA[1] + v3.second)
            close()
        }
        canvas.drawPath(tri, carPaint)
        canvas.drawPath(tri, carStroke)
    }

    // ─────────────────────────── 装饰 ───────────────────────────

    private fun drawScaleBar(canvas: Canvas) {
        val meters = gridStep(currentSpanM)
        val px = (meters * scale).toFloat()
        val x0 = dp(16f)
        val y0 = height - bottomInsetPx - dp(22f)
        canvas.drawLine(x0, y0, x0 + px, y0, labelPaint)
        canvas.drawLine(x0, y0 - dp(4f), x0, y0 + dp(4f), labelPaint)
        canvas.drawLine(x0 + px, y0 - dp(4f), x0 + px, y0 + dp(4f), labelPaint)
        canvas.drawText(formatMeters(meters), x0, y0 - dp(8f), labelPaint)
    }

    private fun drawCompass(canvas: Canvas) {
        val x = width - dp(34f)
        val y = topInsetPx + dp(40f)
        canvas.drawCircle(x, y, dp(17f), panelPaint)
        // 北方向在旋转后的屏幕向量：(-sin(rot), -cos(rot))
        val nx = -sin(rotRad).toFloat()
        val ny = -cos(rotRad).toFloat()
        val len = dp(12f)
        canvas.drawLine(x, y, x + nx * len, y + ny * len, tbtPaint)
        canvas.drawText("N", x - dp(4f), y + dp(4f), labelPaint)
    }

    private fun drawLegend(canvas: Canvas, route: RouteDisplay?, track: List<TrackPoint>) {
        val x = dp(12f)
        var y = topInsetPx + dp(30f)
        val lines = listOf(
            Pair(Color.parseColor("#42A5F5"), "蓝：Web API 规划折线 (${route?.polyline?.size ?: 0} 点)"),
            Pair(Color.parseColor("#FF7043"), "橙：实际行驶轨迹 (${track.size} 点)"),
            Pair(Color.parseColor("#CE93D8"), "紫：广播车辆位置"),
            Pair(Color.parseColor("#FFD54F"), "黄：车机版 TBT 转向点"),
        )
        val panelH = dp(20f) * lines.size + dp(10f)
        canvas.drawRect(x - dp(6f), y - dp(18f), width - dp(90f), y + panelH, panelPaint)
        for ((color, text) in lines) {
            val swatch = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                this.color = color
            }
            canvas.drawRect(x, y - dp(9f), x + dp(14f), y - dp(5f), swatch)
            canvas.drawText(text, x + dp(20f), y, textPaint)
            y += dp(20f)
        }
    }

    private fun drawEmptyHint(canvas: Canvas) {
        val lines = listOf(
            "等待定位 / 等待 Web API 折线…",
            "",
            "蓝线 = Web API 规划折线",
            "橙线 = 手机 GPS 实际行驶轨迹（车机版实际带你走的路）",
            "黄色圆环 = 车机版 TBT 的下一个转向点",
            "红色虚线 = 车到 API 折线的实时偏离",
            "",
            "请先在设置页填写高德 Web 服务 Key，并授予定位权限",
        )
        var y = height / 2f - dp(60f)
        for (line in lines) {
            canvas.drawText(line, dp(20f), y, textPaint)
            y += dp(22f)
        }
    }

    // ─────────────────────────── 几何 ───────────────────────────

    private data class Nearest(
        val index: Int,
        val distanceM: Double,
        val lat: Double,
        val lon: Double,
        val alongM: Double,
    )

    private fun nearestOnPolyline(
        lat: Double,
        lon: Double,
        poly: List<Pair<Double, Double>>,
    ): Nearest? {
        if (poly.isEmpty()) return null
        if (poly.size == 1) {
            val p = poly[0]
            return Nearest(0, distM(lat, lon, p.first, p.second), p.first, p.second, 0.0)
        }
        var bestD = Double.MAX_VALUE
        var bestIdx = 0
        var bestLat = poly[0].first
        var bestLon = poly[0].second
        var bestAlong = 0.0
        var along = 0.0
        for (i in 0 until poly.size - 1) {
            val a = poly[i]
            val b = poly[i + 1]
            val mxPerDegLon = 111320.0 * cos(Math.toRadians(a.first)).coerceAtLeast(1e-6)
            val bx = (b.second - a.second) * mxPerDegLon
            val by = (b.first - a.first) * 111320.0
            val px = (lon - a.second) * mxPerDegLon
            val py = (lat - a.first) * 111320.0
            val len2 = bx * bx + by * by
            val seg = sqrt(len2)
            val t = if (len2 > 0.0) ((px * bx + py * by) / len2).coerceIn(0.0, 1.0) else 0.0
            val d = hypot(px - t * bx, py - t * by)
            if (d < bestD) {
                bestD = d
                bestIdx = i
                bestLat = a.first + (t * by) / 111320.0
                bestLon = a.second + (t * bx) / mxPerDegLon
                bestAlong = along + t * seg
            }
            along += seg
        }
        return Nearest(bestIdx, bestD, bestLat, bestLon, bestAlong)
    }

    private fun pointAlong(poly: List<Pair<Double, Double>>, targetM: Double): Pair<Double, Double>? {
        if (poly.size < 2) return null
        var along = 0.0
        for (i in 0 until poly.size - 1) {
            val a = poly[i]
            val b = poly[i + 1]
            val seg = distM(a.first, a.second, b.first, b.second)
            if (along + seg >= targetM) {
                val t = if (seg > 0.0) ((targetM - along) / seg).coerceIn(0.0, 1.0) else 0.0
                return Pair(a.first + (b.first - a.first) * t, a.second + (b.second - a.second) * t)
            }
            along += seg
        }
        return poly.last()
    }

    private fun distM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dy = (lat2 - lat1) * 111320.0
        val dx = (lon2 - lon1) * 111320.0 * cos(Math.toRadians((lat1 + lat2) / 2.0))
        return hypot(dx, dy)
    }

    private fun formatMeters(m: Double): String =
        if (m >= 1000.0) "${(m / 1000.0).toInt()}km" else "${m.toInt()}m"
}
