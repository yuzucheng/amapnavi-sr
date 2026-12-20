package com.carrot.amapnavi.launcher

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 车机音乐卡片媒体控制器：
 *  1. 优先通过系统 MediaSessionManager 实时同步网易云音乐 / QQ音乐 / 酷狗 / 蓝牙音频的
 *     歌曲名、歌手、播放状态、高清专辑封面；
 *  2. 兼容部分车机音乐 App（如网易云音乐车机版）PlaybackState.actions == 0 的情况，
 *     自动通过 dispatchMediaButtonEvent / AudioManager 派发媒体按键确保上/下一首和暂停必响应；
 *  3. 未授通知权时仍监听常见音乐广播并支持按键控制与一键打开音乐 App。
 */
class CarMusicController(
    private val context: Context,
    private val onUpdate: (MusicSnapshot) -> Unit
) {
    data class MusicSnapshot(
        val title: String,
        val artist: String,
        val appName: String,
        val packageName: String?,
        val isPlaying: Boolean,
        val artwork: Bitmap?,
        val hasAccess: Boolean
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val artExecutor = Executors.newSingleThreadExecutor()
    private val mediaSessionManager =
        context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val listenerComponent = ComponentName(context, CarMediaListenerService::class.java)

    private var activeController: MediaController? = null
    private var started = false
    private var lastArtUri: String? = null
    private var cachedUriArt: Bitmap? = null
    private var broadcastTitle: String = ""
    private var broadcastArtist: String = ""
    private var broadcastPlaying: Boolean = false

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            mainHandler.post { bindBestController(controllers.orEmpty()) }
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            mainHandler.post { emitCurrentState() }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            mainHandler.post { emitCurrentState() }
        }

        override fun onSessionDestroyed() {
            mainHandler.post { refreshSessions() }
        }
    }

    private val legacyMusicReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            val track = intent.getStringExtra("track")?.trim().orEmpty()
            val artist = intent.getStringExtra("artist")?.trim().orEmpty()
            if (track.isNotEmpty()) broadcastTitle = track
            if (artist.isNotEmpty()) broadcastArtist = artist
            if (intent.hasExtra("playing")) {
                broadcastPlaying = intent.getBooleanExtra("playing", broadcastPlaying)
            }
            emitCurrentState()
        }
    }

    fun start() {
        if (started) {
            refreshSessions()
            return
        }
        started = true
        CarMediaListenerService.onConnectionChanged = {
            mainHandler.post { refreshSessions() }
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction("com.android.music.metachanged")
                addAction("com.android.music.playstatechanged")
                addAction("com.netease.cloudmusic.metachanged")
                addAction("com.netease.cloudmusic.playstatechanged")
            }
            context.registerReceiver(legacyMusicReceiver, filter)
        }
        refreshSessions()
    }

    fun stop() {
        if (!started) return
        started = false
        CarMediaListenerService.onConnectionChanged = null
        detachController()
        runCatching {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        }
        runCatching {
            context.unregisterReceiver(legacyMusicReceiver)
        }
    }

    fun refreshSessions() {
        val hasAccess = CarLauncherHelper.hasNotificationAccess(context)
        val msm = mediaSessionManager
        if (!hasAccess || msm == null) {
            detachController()
            emitCurrentState()
            return
        }
        runCatching {
            msm.removeOnActiveSessionsChangedListener(sessionsChangedListener)
            msm.addOnActiveSessionsChangedListener(
                sessionsChangedListener,
                listenerComponent,
                mainHandler
            )
            val list = msm.getActiveSessions(listenerComponent)
            bindBestController(list)
        }.onFailure { e ->
            Log.w(TAG, "refreshSessions failed: ${e.message}")
            detachController()
            emitCurrentState()
        }
    }

    private fun bindBestController(controllers: List<MediaController>) {
        val candidates = controllers.filter { ctrl ->
            val pkg = ctrl.packageName.orEmpty()
            pkg.isNotBlank() &&
                pkg != context.packageName &&
                pkg != "com.android.server.telecom"
        }
        val best = candidates.maxByOrNull { scoreController(it) }
        if (best?.sessionToken != activeController?.sessionToken) {
            detachController()
            activeController = best
            best?.registerCallback(controllerCallback, mainHandler)
        }
        emitCurrentState()
    }

    private fun scoreController(c: MediaController): Int {
        var score = 0
        val state = c.playbackState?.state ?: PlaybackState.STATE_NONE
        score += when (state) {
            PlaybackState.STATE_PLAYING -> 100
            PlaybackState.STATE_BUFFERING -> 80
            PlaybackState.STATE_PAUSED -> 50
            PlaybackState.STATE_STOPPED -> 20
            else -> 0
        }
        val md = c.metadata
        if (md != null) {
            val t = extractTitle(md)
            if (t.isNotBlank()) score += 30
            if (extractDirectBitmap(md) != null || extractArtUri(md) != null) score += 10
        }
        if (c.packageName?.contains("music", ignoreCase = true) == true) score += 15
        return score
    }

    private fun detachController() {
        runCatching { activeController?.unregisterCallback(controllerCallback) }
        activeController = null
    }

    fun togglePlayPause() {
        val ctrl = activeController
        val playing = isControllerPlaying(ctrl)
        if (ctrl != null) {
            val actions = ctrl.playbackState?.actions ?: 0L
            val handled = when {
                playing && (actions and PlaybackState.ACTION_PAUSE) != 0L -> {
                    ctrl.transportControls.pause(); true
                }
                !playing && (actions and PlaybackState.ACTION_PLAY) != 0L -> {
                    ctrl.transportControls.play(); true
                }
                (actions and PlaybackState.ACTION_PLAY_PAUSE) != 0L -> {
                    if (playing) ctrl.transportControls.pause() else ctrl.transportControls.play()
                    true
                }
                else -> dispatchKeyToController(ctrl, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
            if (handled) {
                mainHandler.postDelayed({ emitCurrentState() }, 250L)
                return
            }
        }
        dispatchGlobalMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        mainHandler.postDelayed({ refreshSessions() }, 300L)
    }

    fun skipToNext() {
        val ctrl = activeController
        if (ctrl != null) {
            val actions = ctrl.playbackState?.actions ?: 0L
            val handled = if ((actions and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L) {
                ctrl.transportControls.skipToNext(); true
            } else {
                dispatchKeyToController(ctrl, KeyEvent.KEYCODE_MEDIA_NEXT)
            }
            if (handled) {
                mainHandler.postDelayed({ emitCurrentState() }, 250L)
                return
            }
        }
        dispatchGlobalMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        mainHandler.postDelayed({ refreshSessions() }, 300L)
    }

    fun skipToPrevious() {
        val ctrl = activeController
        if (ctrl != null) {
            val actions = ctrl.playbackState?.actions ?: 0L
            val handled = if ((actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L) {
                ctrl.transportControls.skipToPrevious(); true
            } else {
                dispatchKeyToController(ctrl, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            }
            if (handled) {
                mainHandler.postDelayed({ emitCurrentState() }, 250L)
                return
            }
        }
        dispatchGlobalMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        mainHandler.postDelayed({ refreshSessions() }, 300L)
    }

    fun openActiveMusicApp() {
        val ctrl = activeController
        val pkg = ctrl?.packageName?.takeIf {
            it != "com.android.bluetooth" && context.packageManager.getLaunchIntentForPackage(it) != null
        } ?: CarLauncherHelper.findBestMusicPackage(context)
        if (!pkg.isNullOrBlank()) {
            CarLauncherHelper.launchPackage(context, pkg)
        } else {
            val sessionIntent = ctrl?.sessionActivity
            if (sessionIntent != null) {
                runCatching { sessionIntent.send() }
            }
        }
    }

    private fun dispatchKeyToController(ctrl: MediaController, keyCode: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, now + 10, KeyEvent.ACTION_UP, keyCode, 0)
        val okDown = runCatching { ctrl.dispatchMediaButtonEvent(down) }.getOrDefault(false)
        val okUp = runCatching { ctrl.dispatchMediaButtonEvent(up) }.getOrDefault(false)
        if (!okDown && !okUp) {
            // 兜底直接调用 transportControls
            runCatching {
                when (keyCode) {
                    KeyEvent.KEYCODE_MEDIA_NEXT -> ctrl.transportControls.skipToNext()
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> ctrl.transportControls.skipToPrevious()
                    else -> {
                        if (isControllerPlaying(ctrl)) ctrl.transportControls.pause()
                        else ctrl.transportControls.play()
                    }
                }
            }
            dispatchGlobalMediaKey(keyCode)
        }
        return true
    }

    private fun dispatchGlobalMediaKey(keyCode: Int) {
        val am = audioManager ?: return
        val now = SystemClock.uptimeMillis()
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now + 10, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    private fun isControllerPlaying(ctrl: MediaController?): Boolean {
        val st = ctrl?.playbackState?.state ?: return false
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
    }

    private fun emitCurrentState() {
        val hasAccess = CarLauncherHelper.hasNotificationAccess(context)
        val ctrl = activeController
        val md = ctrl?.metadata
        val pkg = ctrl?.packageName
        val appName = resolveAppLabel(pkg)

        val title = md?.let { extractTitle(it) }?.takeIf { it.isNotBlank() }
            ?: broadcastTitle.takeIf { it.isNotBlank() }
            ?: if (pkg == "com.android.bluetooth") "蓝牙音乐" else "未在播放音乐"

        val artist = md?.let { extractArtist(it) }?.takeIf { it.isNotBlank() }
            ?: broadcastArtist.takeIf { it.isNotBlank() }
            ?: if (appName.isNotBlank()) appName else "点击打开音乐 App"

        val playing = if (ctrl != null) {
            isControllerPlaying(ctrl)
        } else {
            broadcastPlaying || (audioManager?.isMusicActive == true)
        }

        val directArt = md?.let { extractDirectBitmap(it) }
        val artUri = if (directArt == null) md?.let { extractArtUri(it) } else null
        val effectiveArt = when {
            directArt != null -> directArt
            artUri != null && artUri == lastArtUri -> cachedUriArt
            else -> null
        }

        if (directArt == null && artUri != null && artUri != lastArtUri) {
            lastArtUri = artUri
            cachedUriArt = null
            loadArtworkAsync(artUri)
        } else if (directArt == null && artUri == null) {
            lastArtUri = null
            cachedUriArt = null
        }

        onUpdate(
            MusicSnapshot(
                title = title,
                artist = artist,
                appName = appName,
                packageName = pkg,
                isPlaying = playing,
                artwork = effectiveArt,
                hasAccess = hasAccess
            )
        )
    }

    private fun loadArtworkAsync(uriStr: String) {
        artExecutor.execute {
            val bmp = runCatching {
                if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
                    val conn = (URL(uriStr).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 4000
                        readTimeout = 4000
                    }
                    try {
                        conn.inputStream.use { decodeBounded(it.readBytes()) }
                    } finally {
                        conn.disconnect()
                    }
                } else {
                    context.contentResolver.openInputStream(Uri.parse(uriStr))?.use {
                        decodeBounded(it.readBytes())
                    }
                }
            }.getOrNull()
            mainHandler.post {
                if (uriStr == lastArtUri && bmp != null) {
                    cachedUriArt = bmp
                    emitCurrentState()
                }
            }
        }
    }

    private fun decodeBounded(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / sample > 360 || opts.outHeight / sample > 360) {
            sample *= 2
        }
        return BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )
    }

    private fun extractTitle(md: MediaMetadata): String {
        return md.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: md.description.title?.toString()?.trim().orEmpty()
    }

    private fun extractArtist(md: MediaMetadata): String {
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: md.description.subtitle?.toString()?.trim().orEmpty()
        val album = md.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim().orEmpty()
        return when {
            artist.isNotEmpty() && album.isNotEmpty() && artist != album -> "$artist · $album"
            artist.isNotEmpty() -> artist
            else -> album
        }
    }

    private fun extractDirectBitmap(md: MediaMetadata): Bitmap? {
        return md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
    }

    private fun extractArtUri(md: MediaMetadata): String? {
        return md.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)?.takeIf { it.isNotBlank() }
            ?: md.getString(MediaMetadata.METADATA_KEY_ART_URI)?.takeIf { it.isNotBlank() }
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)?.takeIf { it.isNotBlank() }
    }

    private fun resolveAppLabel(pkg: String?): String {
        if (pkg.isNullOrBlank()) return ""
        if (pkg == "com.android.bluetooth") return "蓝牙音乐"
        return runCatching {
            val ai = context.packageManager.getApplicationInfo(pkg, 0)
            context.packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault("")
    }

    companion object {
        private const val TAG = "CarMusicController"
    }
}
