package com.carrot.amapnavi

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity

class WebViewActivity : AppCompatActivity() {

    private var webView: WebView? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val FILE_CHOOSER_REQUEST_CODE = 1001
    private var tornDown = false

    companion object {
        @Volatile
        private var suffixSet = false
        private val activeCount = java.util.concurrent.atomic.AtomicInteger(0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        activeCount.incrementAndGet()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !suffixSet) {
            suffixSet = true
            runCatching { WebView.setDataDirectorySuffix("web") }
        }
        super.onCreate(savedInstanceState)

        val url = intent.getStringExtra("url")
        com.carrot.amapnavi.cpv2.CpNetworkBinder.init(this)
        val targetHost = url?.let { runCatching { Uri.parse(it).host }.getOrNull() }.orEmpty()
        if (targetHost.isNotBlank()) {
            com.carrot.amapnavi.cpv2.CpNetworkBinder.bindCurrentProcessToCpNetwork(targetHost)
        }

        webView = WebView(this).apply {
            setBackgroundColor(0xFF0B1120.toInt())
        }
        setContentView(webView)

        webView?.settings?.javaScriptEnabled = true
        webView?.settings?.domStorageEnabled = true
        webView?.settings?.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        // 使用自定义 WebChromeClient
        webView?.webChromeClient = object : WebChromeClient() {

            // 支持 alert / confirm / prompt
            // 已经 WebChromeClient 默认支持 alert/confirm/prompt，如果需要自定义弹窗可重写

            // 文件选择
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@WebViewActivity.filePathCallback?.onReceiveValue(null) // 清掉上次回调
                this@WebViewActivity.filePathCallback = filePathCallback

                val intent = Intent(Intent.ACTION_GET_CONTENT)
                intent.addCategory(Intent.CATEGORY_OPENABLE)
                intent.type = "*/*"  // 可改成 "image/*" 只选图片
                startActivityForResult(Intent.createChooser(intent, "选择文件"), FILE_CHOOSER_REQUEST_CODE)
                return true
            }
        }

        webView?.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?, request: android.webkit.WebResourceRequest?
            ): android.webkit.WebResourceResponse? {
                val r = request ?: return null
                if ((r.url.port != 8088 && r.url.port != 7000) || !r.method.equals("GET", ignoreCase = true)) return null
                return try {
                    com.carrot.amapnavi.cpv2.CpNetworkBinder.httpGet(r.url.toString()).use { resp ->
                        val ct = resp.header("Content-Type") ?: "text/html"
                        val mime = ct.substringBefore(';').trim().ifEmpty { "text/html" }
                        val charset = ct.substringAfter(';', "").trim()
                            .takeIf { it.regionMatches(0, "charset=", 0, 8, ignoreCase = true) }
                            ?.substringAfter('=')?.trim('"') ?: "UTF-8"
                        val bytes = resp.body?.bytes() ?: ByteArray(0)
                        android.webkit.WebResourceResponse(mime, charset, java.io.ByteArrayInputStream(bytes))
                    }
                } catch (_: Exception) {
                    null
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                runOnUiThread { if (!isFinishing && !isDestroyed) finish() }
                return true
            }
        } // 内部打开页面

        if (!url.isNullOrEmpty()) {
            webView?.loadUrl(url)
        } else {
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == FILE_CHOOSER_REQUEST_CODE) {
            val results: Array<Uri>? = if (data == null || resultCode != Activity.RESULT_OK) null else arrayOf(data.data!!)
            filePathCallback?.onReceiveValue(results)
            filePathCallback = null
        }
    }

    override fun onResume() {
        super.onResume()
        if (!tornDown) runCatching { webView?.onResume() }
    }

    override fun onPause() {
        val wv = webView
        if (wv != null && !tornDown) {
            runCatching {
                wv.onPause()
                if (isFinishing) {
                    // 立即切断 :7000 的 WebSocket / 视频流 / 定时器，避免返回主界面时抢占 GPU/CPU
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                }
            }
        }
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val wv = webView
        if (wv != null && !tornDown && wv.canGoBack()) {
            wv.goBack()
            return
        }
        if (wv != null && !tornDown) {
            runCatching {
                wv.stopLoading()
                wv.onPause()
                wv.loadUrl("about:blank")
            }
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        tornDown = true
        val wv = webView
        webView = null
        if (wv != null) {
            runCatching {
                wv.stopLoading()
                wv.onPause()
                wv.webChromeClient = null
                wv.webViewClient = WebViewClient()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.destroy()
            }
        }
        val remaining = activeCount.decrementAndGet()
        super.onDestroy()
        if (remaining <= 0 && isFinishing) {
            // 独立 :web 进程在退出后 400ms 自动回收，立即释放 :7000 占用的内存与 EGL/GPU 句柄
            Handler(Looper.getMainLooper()).postDelayed({
                if (activeCount.get() <= 0) Process.killProcess(Process.myPid())
            }, 400L)
        }
    }
}
