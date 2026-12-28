package cn.xtu.netguard.net

import android.app.Activity
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings

enum class WifiDisableOutcome {
    /** Wi-Fi radio was disabled directly (Android 8/9 or OEM allowing setWifiEnabled). */
    DISABLED_DIRECTLY,

    /** Android 10+ blocks silent toggle; opened native floating Wi-Fi / Internet panel for 1-tap off. */
    OPENED_SYSTEM_PANEL,

    /** Could not disable or open panel. */
    FAILED,
}

/**
 * Turns off phone Wi-Fi after kicking the current device offline.
 * Respects Android 10+ (API 29+) platform security boundaries cleanly without hacks:
 * - Tries direct `WifiManager.setWifiEnabled(false)` when permitted (API < 29 or permissive OEMs).
 * - On Android 10–15 where OS rejects silent toggle, launches Android's official floating
 *   Wi-Fi / Internet Settings Panel right over the app for instant 1-tap turn-off.
 */
object WifiControlHelper {
    @Suppress("DEPRECATION")
    fun disableWifiOrOpenPanel(activity: Activity): WifiDisableOutcome {
        val wm = activity.applicationContext.getSystemService(WifiManager::class.java)
        if (wm != null) {
            if (!wm.isWifiEnabled) return WifiDisableOutcome.DISABLED_DIRECTLY
            val directOk = runCatching { wm.setWifiEnabled(false) }.getOrDefault(false)
            if (directOk) return WifiDisableOutcome.DISABLED_DIRECTLY
        }

        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Intent(Settings.Panel.ACTION_WIFI))
                add(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
            }
            add(Intent(Settings.ACTION_WIFI_SETTINGS))
        }

        for (intent in intents) {
            if (intent.resolveActivity(activity.packageManager) != null) {
                val launched = runCatching {
                    activity.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (launched) return WifiDisableOutcome.OPENED_SYSTEM_PANEL
            }
        }
        return WifiDisableOutcome.FAILED
    }
}
