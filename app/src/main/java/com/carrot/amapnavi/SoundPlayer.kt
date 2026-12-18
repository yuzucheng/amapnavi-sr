package com.carrot.amapnavi

import android.content.Context
import android.media.MediaPlayer
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

object SoundPlayer {
    private val playerMap = HashMap<String, MediaPlayer>()
    private val resIdCache = ConcurrentHashMap<String, Int>()

    /**
     * 播放 raw 下的音频文件（文件名不含后缀）
     * 例如 engage.wav  => 调用 play("engage")
     */
    fun play(context: Context, name: String) {
        try {
            val appCtx = context.applicationContext ?: context
            val resId = resIdCache[name] ?: appCtx.resources
                .getIdentifier(name, "raw", appCtx.packageName)
                .also { if (it != 0) resIdCache[name] = it }
            if (resId == 0) {
                Log.e("SoundPlayer", "Sound not found in raw: $name")
                return
            }

            // 创建播放器
            val mp = MediaPlayer.create(appCtx, resId)
            if (mp == null) {
                Log.e("SoundPlayer", "MediaPlayer.create failed for: $name")
                return
            }

            val prev = synchronized(playerMap) { playerMap.put(name, mp) }
            if (prev != null) {
                try {
                    prev.release()
                } catch (_: Exception) {}
            }

            val cleanup: (MediaPlayer) -> Unit = { finished ->
                synchronized(playerMap) {
                    if (playerMap[name] === finished) {
                        playerMap.remove(name)
                    }
                }
                try {
                    finished.release()
                } catch (_: Exception) {}
            }

            mp.setOnCompletionListener { cleanup(it) }
            mp.setOnErrorListener { failed, _, _ ->
                cleanup(failed)
                true
            }

            mp.start()

        } catch (e: Exception) {
            Log.e("SoundPlayer", "Play error for $name: ${e.message}")
        }
    }

    /** 在退出 App 时释放所有播放器 **/
    fun releaseAll() {
        val snapshot = synchronized(playerMap) {
            val list = ArrayList(playerMap.values)
            playerMap.clear()
            list
        }
        for (mp in snapshot) {
            try {
                mp.release()
            } catch (_: Exception) {}
        }
    }
}
