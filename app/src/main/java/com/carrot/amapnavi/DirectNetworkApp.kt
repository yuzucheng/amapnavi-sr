package com.carrot.amapnavi

import android.app.Application
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

// Process-only policy. Do not change device Wi-Fi, VPN or remote gateway settings.
internal object DirectSelector : ProxySelector() {
    override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
    override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
}

class DirectNetworkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val proc = Application.getProcessName()
            if (proc.endsWith(":sr_gpu")) return
            if (proc.endsWith(":web")) {
                runCatching { android.webkit.WebView.setDataDirectorySuffix("web") }
            }
        }
        ProxySelector.setDefault(DirectSelector)
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                val config = ProxyConfig.Builder().addDirect().build()
                ProxyController.getInstance().setProxyOverride(config, { it.run() }) {
                    android.util.Log.i("SR-Net", "WebView DIRECT")
                }
            }
        }.onFailure { android.util.Log.w("SR-Net", "WebView override unavailable", it) }
    }
}
