package com.carrot.amapnavi.launcher

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast

/**
 * 通用车机桌面辅助工具：
 *  - 检测默认桌面 / 查找原厂桌面 / 一键切回原厂桌面
 *  - 自动探测主流音乐、导航、设置应用作为默认快捷图标（适配各品牌安卓车机）
 *  - 扫描可启动应用供应用抽屉展示
 */
object CarLauncherHelper {
    private const val TAG = "CarLauncherHelper"
    private const val PREFS_NAME = "car_desktop_prefs"
    private const val KEY_DESKTOP_ENABLED = "desktop_mode_enabled"
    private const val KEY_DOCK_PREFIX = "dock_slot_"

    data class AppItem(
        val packageName: String,
        val activityName: String,
        val label: String,
        val icon: Drawable
    )

    private val PREFERRED_MUSIC_PKGS = listOf(
        "com.netease.cloudmusic.iot",
        "com.netease.cloudmusic",
        "com.tencent.qqmusiccar",
        "com.tencent.qqmusic",
        "com.kugou.android.auto",
        "com.kugou.android",
        "cn.kuwo.kwmusiccar",
        "cn.kuwo.player",
        "com.luna.music",
        "com.spotify.music",
        "com.apple.android.music",
        "com.android.music"
    )

    private val PREFERRED_SECONDARY_PKGS = listOf(
        "com.autonavi.amapauto85",
        "com.autonavi.amapauto",
        "com.autonavi.minimap",
        "cn.c3.mirror",
        "com.baidu.BaiduMap.auto",
        "com.quark.browser",
        "com.android.dialer"
    )

    private val PREFERRED_SETTINGS_PKGS = listOf(
        "com.android.settings",
        "com.android.car.settings"
    )

    fun isDesktopPrefEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_DESKTOP_ENABLED)) {
            return isDefaultHomeLauncher(context)
        }
        return prefs.getBoolean(KEY_DESKTOP_ENABLED, false)
    }

    fun setDesktopPrefEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DESKTOP_ENABLED, enabled)
            .apply()
    }

    fun hasNotificationAccess(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        return enabled.contains(context.packageName) || CarMediaListenerService.connected
    }

    fun openNotificationAccessSettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, "请在系统设置中开启通知使用权以同步歌名与封面", Toast.LENGTH_LONG).show()
        }
    }

    fun isDefaultHomeLauncher(context: Context): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            resolved?.activityInfo?.packageName == context.packageName
        }.getOrDefault(false)
    }

    fun findStockLauncher(context: Context): ComponentName? {
        return runCatching {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val list = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val candidate = list.firstOrNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@firstOrNull false
                val name = info.activityInfo?.name ?: ""
                pkg != context.packageName &&
                    pkg != "android" &&
                    !name.contains("FallbackHome", ignoreCase = true)
            } ?: list.firstOrNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@firstOrNull false
                pkg != context.packageName && pkg != "android"
            }
            candidate?.activityInfo?.let { ComponentName(it.packageName, it.name) }
        }.getOrNull()
    }

    fun getStockLauncherLabel(context: Context): String {
        val comp = findStockLauncher(context) ?: return "原厂桌面"
        return runCatching {
            val info = context.packageManager.getActivityInfo(comp, 0)
            info.loadLabel(context.packageManager).toString().takeIf { it.isNotBlank() } ?: "原厂桌面"
        }.getOrDefault("原厂桌面")
    }

    fun launchStockLauncher(context: Context): Boolean {
        val comp = findStockLauncher(context)
        if (comp == null) {
            openHomeSettings(context)
            return false
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                component = comp
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            context.startActivity(intent)
            true
        }.getOrElse { e ->
            Log.w(TAG, "launchStockLauncher failed: ${e.message}")
            openHomeSettings(context)
            false
        }
    }

    fun openHomeSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val rm = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                    val intent = rm.createRequestRoleIntent(RoleManager.ROLE_HOME).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    return
                }
            }
        }
        val intents = listOf(
            Intent(Settings.ACTION_HOME_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in intents) {
            val ok = runCatching {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                true
            }.getOrDefault(false)
            if (ok) return
        }
        Toast.makeText(context, "请在系统设置 -> 默认应用 -> 主屏幕应用中切换", Toast.LENGTH_LONG).show()
    }

    fun findBestMusicPackage(context: Context): String? {
        val pm = context.packageManager
        for (pkg in PREFERRED_MUSIC_PKGS) {
            if (pm.getLaunchIntentForPackage(pkg) != null) return pkg
        }
        return null
    }

    private fun canLaunchPkg(pm: PackageManager, pkg: String): Boolean {
        if (pm.getLaunchIntentForPackage(pkg) != null) return true
        if (pkg in PREFERRED_SETTINGS_PKGS) {
            val resolved = pm.resolveActivity(Intent(Settings.ACTION_SETTINGS), 0)
            return resolved?.activityInfo?.packageName == pkg
        }
        return false
    }

    fun getDockPackages(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pm = context.packageManager
        val settingsFallback = pm.resolveActivity(Intent(Settings.ACTION_SETTINGS), 0)
            ?.activityInfo?.packageName
        val defaults = listOf(
            PREFERRED_MUSIC_PKGS.firstOrNull { canLaunchPkg(pm, it) },
            PREFERRED_SECONDARY_PKGS.firstOrNull { canLaunchPkg(pm, it) },
            PREFERRED_SETTINGS_PKGS.firstOrNull { canLaunchPkg(pm, it) } ?: settingsFallback
        )
        val out = mutableListOf<String>()
        for (slot in 0 until 3) {
            val saved = prefs.getString("$KEY_DOCK_PREFIX$slot", null)?.takeIf {
                it.isNotBlank() && canLaunchPkg(pm, it)
            }
            val chosen = saved ?: defaults[slot]
            if (!chosen.isNullOrBlank()) {
                out.add(chosen)
            }
        }
        return out
    }

    fun setDockSlotPackage(context: Context, slotIndex: Int, packageName: String) {
        if (slotIndex !in 0..2) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("$KEY_DOCK_PREFIX$slotIndex", packageName)
            .apply()
    }

    fun launchPackage(context: Context, packageName: String): Boolean {
        return runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName)
                ?: if (packageName in PREFERRED_SETTINGS_PKGS) {
                    Intent(Settings.ACTION_SETTINGS)
                } else {
                    return false
                }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun launchActivity(context: Context, packageName: String, activityName: String): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(packageName, activityName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            context.startActivity(intent)
            true
        }.getOrElse {
            launchPackage(context, packageName)
        }
    }

    fun loadLaunchableApps(context: Context): List<AppItem> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching {
            pm.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList())

        val seen = HashSet<String>()
        val result = ArrayList<AppItem>(activities.size)
        for (ri in activities) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName ?: continue
            val cls = ai.name ?: continue
            val key = "$pkg/$cls"
            if (!seen.add(key)) continue
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: pkg
            val icon = runCatching { ri.loadIcon(pm) }.getOrNull()
                ?: context.applicationInfo.loadIcon(pm)
            result.add(AppItem(pkg, cls, label, icon))
        }
        // 把本应用与常用音乐/导航排在前面，其余按名称排序
        fun priority(pkg: String): Int = when {
            pkg == context.packageName -> 0
            pkg in PREFERRED_MUSIC_PKGS -> 1
            pkg in PREFERRED_SECONDARY_PKGS -> 2
            pkg in PREFERRED_SETTINGS_PKGS -> 3
            else -> 10
        }
        result.sortWith(compareBy<AppItem> { priority(it.packageName) }.thenBy { it.label.lowercase() })
        return result
    }
}
