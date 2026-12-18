package com.carrot.amapnavi

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 日志管理页
 *
 * 为什么需要它：日志文件是 UTF-8 写的，用手机/电脑上按 GBK 解码的查看器打开会满屏乱码。
 * 这里用 App 自己按 UTF-8 读取并显示，编码与写入一致，**不会乱码**；同时提供分享/删除。
 *
 *  · 列表模式：分「主日志(app/) / 超车日志(overtake/)」两块，**各自独立滚动**；
 *             每行左侧勾选框用于挑选要分享的文件，点行本身进入内容查看
 *  · 内容模式：点击文件后显示内容（文件很大时只显示末尾若干行，避免卡顿）
 *  · 顶部按钮：刷新 / 分享(分享勾选的) / 全删(删掉全部日志) / 删除(当前文件) / 返回
 *
 * 入口：设置页「日志管理」按钮。
 */
class LogManagerActivity : AppCompatActivity() {

    private val fileTimeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    private lateinit var tvLogTitle: TextView
    private lateinit var tvLogDirTip: TextView
    private lateinit var layoutLogList: LinearLayout
    private lateinit var tvLogEmpty: TextView
    private lateinit var tvLogMainTitle: TextView
    private lateinit var logListViewMain: LinearLayout
    private lateinit var scrollLogMain: ScrollView
    private lateinit var tvLogOvtTitle: TextView
    private lateinit var logListViewOvertake: LinearLayout
    private lateinit var scrollLogOvertake: ScrollView
    private lateinit var layoutLogContent: ScrollView
    private lateinit var tvLogContent: TextView
    private lateinit var btnLogRefresh: Button
    private lateinit var btnLogShare: Button
    private lateinit var btnLogDeleteAll: Button
    private lateinit var btnLogDelete: Button
    private lateinit var btnLogBack: Button

    /** 当前正在查看的文件(null = 列表模式) */
    private var openedFile: File? = null

    /** 列表模式里被勾选的文件(用于"分享") */
    private val checked = LinkedHashSet<File>()

    /** 上次刷新出来的全部日志文件(用于"全删"判断/提示) */
    private var allFiles: List<File> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_log_manager)

        tvLogTitle = findViewById(R.id.tvLogTitle)
        tvLogDirTip = findViewById(R.id.tvLogDirTip)
        layoutLogList = findViewById(R.id.layoutLogList)
        tvLogEmpty = findViewById(R.id.tvLogEmpty)
        tvLogMainTitle = findViewById(R.id.tvLogMainTitle)
        logListViewMain = findViewById(R.id.logListViewMain)
        scrollLogMain = findViewById(R.id.scrollLogMain)
        tvLogOvtTitle = findViewById(R.id.tvLogOvtTitle)
        logListViewOvertake = findViewById(R.id.logListViewOvertake)
        scrollLogOvertake = findViewById(R.id.scrollLogOvertake)
        layoutLogContent = findViewById(R.id.layoutLogContent)
        tvLogContent = findViewById(R.id.tvLogContent)
        btnLogRefresh = findViewById(R.id.btnLogRefresh)
        btnLogShare = findViewById(R.id.btnLogShare)
        btnLogDeleteAll = findViewById(R.id.btnLogDeleteAll)
        btnLogDelete = findViewById(R.id.btnLogDelete)
        btnLogBack = findViewById(R.id.btnLogBack)

        btnLogRefresh.setOnClickListener {
            val f = openedFile
            if (f == null) refreshList() else openFile(f)   // 内容模式=重新读这个文件
        }
        btnLogShare.setOnClickListener {
            val f = openedFile
            if (f == null) shareChecked() else LogStorage.shareLogs(this, "分享日志", listOf(f))
        }
        btnLogDeleteAll.setOnClickListener { confirmDeleteAll() }
        btnLogDelete.setOnClickListener { confirmDeleteCurrent() }
        btnLogBack.setOnClickListener {
            if (openedFile != null) showList() else finish()
        }

        refreshList()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 内容模式先退回列表，列表模式才真正退出
        if (openedFile != null) {
            showList()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ------------------------------ 列表模式 ------------------------------

    private fun showList() {
        openedFile = null
        layoutLogList.visibility = View.VISIBLE
        layoutLogContent.visibility = View.GONE
        tvLogTitle.text = "日志管理"
        btnLogRefresh.visibility = View.VISIBLE
        btnLogShare.visibility = View.VISIBLE
        btnLogDeleteAll.visibility = View.VISIBLE
        btnLogDelete.visibility = View.GONE
    }

    private fun refreshList() {
        showList()

        val mainDir = LogStorage.dir(this, AppLogger.SUB_DIR)
        val ovtDir = LogStorage.dir(this, OvertakeLogger.SUB_DIR)
        tvLogDirTip.text = if (LogStorage.isPublic(this)) {
            "主日志：${mainDir.absolutePath}\n超车日志：${ovtDir.absolutePath}"
        } else {
            "⚠ 未授予存储权限，日志在应用私有目录(文件管理器看不到)：\n${mainDir.absolutePath}"
        }

        val mainFiles = LogStorage.listLogs(mainDir, "")
        val ovtFiles = LogStorage.listLogs(ovtDir, "")
        allFiles = mainFiles + ovtFiles
        checked.clear()

        // 两块各自独立滚动：某一块为空时，把它的标题与滚动区一并隐藏
        val hasMain = mainFiles.isNotEmpty()
        val hasOvt = ovtFiles.isNotEmpty()
        tvLogEmpty.visibility = if (allFiles.isEmpty()) View.VISIBLE else View.GONE
        tvLogMainTitle.visibility = if (hasMain) View.VISIBLE else View.GONE
        scrollLogMain.visibility = if (hasMain) View.VISIBLE else View.GONE
        tvLogOvtTitle.visibility = if (hasOvt) View.VISIBLE else View.GONE
        scrollLogOvertake.visibility = if (hasOvt) View.VISIBLE else View.GONE

        logListViewMain.removeAllViews()
        mainFiles.forEach { logListViewMain.addView(fileRow(it)) }
        logListViewOvertake.removeAllViews()
        ovtFiles.forEach { logListViewOvertake.addView(fileRow(it)) }

        applyPaneHeights()
    }

    /**
     * 按内容实际高度决定两块日志的排布：
     *   两类合计放得下(未超一页) → 各自 wrap_content，紧凑相接，不留大片空白；
     *   放不下(超一页)           → 各占一半高度，各自独立滚动。
     * 必须先完成布局才能量到高度，所以放在 post 里。
     */
    private fun applyPaneHeights() {
        layoutLogList.post {
            val total = layoutLogList.height
            if (total <= 0) return@post

            // 固定占位：两块各自的标题
            var fixed = 0
            if (tvLogMainTitle.visibility == View.VISIBLE) fixed += tvLogMainTitle.height
            if (tvLogOvtTitle.visibility == View.VISIBLE) fixed += tvLogOvtTitle.height

            val avail = total - fixed
            if (avail <= 0) return@post

            val mainVisible = scrollLogMain.visibility == View.VISIBLE
            val ovtVisible = scrollLogOvertake.visibility == View.VISIBLE
            val mainH = if (mainVisible) contentHeight(logListViewMain) else 0
            val ovtH = if (ovtVisible) contentHeight(logListViewOvertake) else 0

            // 以「半页」为界：
            //   两块都不超半页 → 都按实际内容高度(紧凑相接，不留空白)；
            //   只有一块超半页 → 它吃掉剩余空间；关键：若它自己的内容其实放得下这块剩余空间，
            //                    就仍旧按内容高度 —— 否则 ScrollView 会被撑到固定高度、
            //                    内容下面空出一大截(两类日志中间那条大空隙就是这么来的)；
            //   两块都超半页   → 各占一半，各自滚动。
            val half = avail / 2
            val mainOver = mainH > half
            val ovtOver = ovtH > half

            when {
                // 两块都在半页内：各自按实际内容高度，紧凑相接
                !mainOver && !ovtOver -> {
                    if (mainVisible) setPaneHeight(scrollLogMain, 0)
                    if (ovtVisible) setPaneHeight(scrollLogOvertake, 0)
                }
                // 只有主日志超半页：主日志拿剩余空间，内容放得下就不拉伸
                mainOver && !ovtOver -> {
                    if (ovtVisible) setPaneHeight(scrollLogOvertake, 0)
                    val space = (avail - ovtH).coerceAtLeast(1)
                    setPaneHeight(scrollLogMain, if (mainH <= space) 0 else space)
                }
                // 只有超车日志超半页：对称处理
                ovtOver && !mainOver -> {
                    if (mainVisible) setPaneHeight(scrollLogMain, 0)
                    val space = (avail - mainH).coerceAtLeast(1)
                    setPaneHeight(scrollLogOvertake, if (ovtH <= space) 0 else space)
                }
                // 两块都超半页：各占一半，各自滚动
                else -> {
                    val m = half.coerceAtLeast(1)
                    setPaneHeight(scrollLogMain, m)
                    setPaneHeight(scrollLogOvertake, (avail - m).coerceAtLeast(1))
                }
            }
        }
    }

    /** 量出内容的自然高度(不限高) */
    private fun contentHeight(v: View): Int {
        if (v.width <= 0) return 0
        v.measure(
            View.MeasureSpec.makeMeasureSpec(v.width, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        return v.measuredHeight
    }

    /**
     * 设置某块滚动区的高度：
     *   px = 0 → 高度自适应(wrap_content)，按内容自然高度显示；
     *   px > 0 → 固定像素高度，超出部分在该块内滚动。
     */
    private fun setPaneHeight(sv: ScrollView, px: Int) {
        if (sv.visibility != View.VISIBLE) return
        val lp = sv.layoutParams as? LinearLayout.LayoutParams ?: return
        lp.weight = 0f
        lp.height = if (px <= 0) LinearLayout.LayoutParams.WRAP_CONTENT else px
        sv.layoutParams = lp
    }

    /** 一行 = [勾选框][文件名/大小/时间]；点文字打开查看，点勾选框挑选分享 */
    private fun fileRow(f: File): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFFF2F2F2.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(2)) }
        }

        val cb = CheckBox(this).apply {
            isChecked = checked.contains(f)
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) checked.add(f) else checked.remove(f)
            }
        }
        row.addView(cb)

        val time = fileTimeFmt.format(Date(f.lastModified()))
        val tv = TextView(this).apply {
            text = "${f.name}    ${sizeStr(f.length())}    $time"
            textSize = 13f
            setTextColor(0xFF000000.toInt())
            setPadding(dp(2), dp(12), dp(8), dp(12))
            isClickable = true
            setOnClickListener { openFile(f) }
        }
        row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        return row
    }

    private fun sizeStr(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1fMB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "%.0fKB".format(bytes / 1024.0)
        else -> "${bytes}B"
    }

    // ------------------------------ 分享 / 删除 ------------------------------

    /**
     * 分享：已勾选的文件直接分享；
     *   一个都没勾选时，弹多选框让用户挑(即"点分享后勾选要分享的日志")。
     */
    private fun shareChecked() {
        if (checked.isNotEmpty()) {
            LogStorage.shareFiles(this, checked.toList())
            return
        }
        if (allFiles.isEmpty()) {
            Toast.makeText(this, "还没有日志文件", Toast.LENGTH_SHORT).show()
            return
        }
        LogStorage.shareLogs(this, "分享日志", allFiles, "AmapNavi")
    }

    /** 删除全部日志(主日志 + 超车日志) */
    private fun confirmDeleteAll() {
        if (allFiles.isEmpty()) {
            Toast.makeText(this, "没有日志可删除", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除全部日志")
            .setMessage("将删除全部 ${allFiles.size} 个日志文件(主日志 + 超车日志)，不可恢复。确定吗？")
            .setPositiveButton("全部删除") { _, _ ->
                var ok = 0
                var fail = 0
                allFiles.forEach {
                    try {
                        if (it.delete()) ok++ else fail++
                    } catch (e: Exception) {
                        fail++
                    }
                }
                Toast.makeText(
                    this,
                    if (fail == 0) "已删除 $ok 个日志" else "删除完成：成功 $ok 个，失败 $fail 个",
                    Toast.LENGTH_SHORT
                ).show()
                refreshList()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 删除当前正在查看的文件 */
    private fun confirmDeleteCurrent() {
        val f = openedFile ?: return
        AlertDialog.Builder(this)
            .setTitle("删除日志")
            .setMessage("确定删除 ${f.name} ？")
            .setPositiveButton("删除") { _, _ ->
                val ok = try {
                    f.delete()
                } catch (e: Exception) {
                    false
                }
                Toast.makeText(this, if (ok) "已删除" else "删除失败", Toast.LENGTH_SHORT).show()
                if (ok) refreshList()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------ 内容模式 ------------------------------

    private fun openFile(f: File) {
        openedFile = f
        layoutLogList.visibility = View.GONE
        layoutLogContent.visibility = View.VISIBLE
        tvLogTitle.text = f.name
        btnLogRefresh.visibility = View.GONE
        btnLogShare.visibility = View.VISIBLE
        btnLogDeleteAll.visibility = View.GONE
        btnLogDelete.visibility = View.VISIBLE
        tvLogContent.text = "读取中…"

        // 后台读，避免大文件卡住界面；固定按 UTF-8 读(与写入一致，不会乱码)
        Thread {
            val text = try {
                val tail = ArrayDeque<String>(MAX_VIEW_LINES + 1)
                var totalLines = 0
                f.bufferedReader(Charsets.UTF_8).useLines { seq ->
                    seq.forEach { line ->
                        totalLines++
                        if (tail.size >= MAX_VIEW_LINES) tail.removeFirst()
                        tail.addLast(line)
                    }
                }
                if (totalLines > MAX_VIEW_LINES) {
                    "（文件较大，只显示最后 $MAX_VIEW_LINES 行，共 $totalLines 行）\n" +
                            tail.joinToString("\n")
                } else {
                    tail.joinToString("\n")
                }
            } catch (e: Exception) {
                "读取失败：${e.message}"
            }
            runOnUiThread {
                // 期间可能已退出内容模式，避免误刷新
                if (!isFinishing && !isDestroyed && openedFile === f) tvLogContent.text = text
            }
        }.start()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        /** 单次最多显示的行数(大日志只显示末尾，避免一次性塞给 TextView 卡住) */
        private const val MAX_VIEW_LINES = 3000
    }
}
