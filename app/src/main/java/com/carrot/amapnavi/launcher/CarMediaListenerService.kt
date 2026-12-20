package com.carrot.amapnavi.launcher

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * 轻量通知监听服务：仅用于通过系统 MediaSessionManager 读取当前音乐播放器
 * （网易云音乐 / QQ音乐 / 酷狗 / 蓝牙音频等）的歌名、歌手、专辑封面与播放状态。
 * 不上传、不记录任何通知内容。
 */
class CarMediaListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        onConnectionChanged?.invoke(true)
    }

    override fun onListenerDisconnected() {
        connected = false
        onConnectionChanged?.invoke(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // 不处理普通通知，仅保持 MediaSessionManager 授权生效
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // no-op
    }

    companion object {
        @Volatile
        var connected: Boolean = false

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null
    }
}
