package cn.xtu.netguard.net

import android.app.AppOpsManager
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import java.util.Calendar

data class SystemWifiMonthlyUsage(
    val rxBytes: Long,
    val txBytes: Long,
)

/**
 * Queries Android's authoritative `NetworkStatsManager` for current-month physical Wi-Fi (`TYPE_WIFI`)
 * usage when the user grants optional Usage Access (`PACKAGE_USAGE_STATS`, zero location permission).
 *
 * Advantages over `TrafficStats`:
 * - Exact match with Android System Settings -> Data Usage
 * - Strictly queries `TYPE_WIFI` (physical wlan0), completely excluding `TYPE_VPN` (`tun0`) double-counting
 * - Survives app kill, background restriction, Wi-Fi off/on resets, and device reboots
 */
object SystemWifiStatsReader {
    fun hasUsageStatsPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun openUsageAccessSettings(context: Context): Boolean {
        val targeted = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(targeted) }.isSuccess) return true

        val generic = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(generic) }.isSuccess
    }

    @Suppress("DEPRECATION")
    fun queryCurrentMonthWifiUsage(context: Context): SystemWifiMonthlyUsage? {
        if (!hasUsageStatsPermission(context)) return null
        return runCatching {
            val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
                ?: return null
            val cal = Calendar.getInstance().apply {
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val startMs = cal.timeInMillis
            val nowMs = System.currentTimeMillis().coerceAtLeast(startMs + 1_000L)
            val bucket = nsm.querySummaryForDevice(ConnectivityManager.TYPE_WIFI, null, startMs, nowMs)
                ?: return null
            SystemWifiMonthlyUsage(
                rxBytes = bucket.rxBytes.coerceAtLeast(0L),
                txBytes = bucket.txBytes.coerceAtLeast(0L),
            )
        }.getOrNull()
    }
}
