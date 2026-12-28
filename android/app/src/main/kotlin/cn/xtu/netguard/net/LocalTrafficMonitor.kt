package cn.xtu.netguard.net

import android.net.TrafficStats
import android.os.SystemClock
import java.util.Locale

data class LiveWifiTrafficSample(
    val rxBytesPerSec: Long,
    val txBytesPerSec: Long,
    val sessionTotalBytes: Long,
)

/**
 * Lightweight, zero-permission real-time Wi-Fi speed and session traffic meter
 * built on Android's `TrafficStats` (Total minus Mobile = pure Wi-Fi/LAN traffic).
 */
class LocalTrafficMonitor {
    private var baseTotalBytes: Long = -1L
    private var lastRxBytes: Long = -1L
    private var lastTxBytes: Long = -1L
    private var lastSampleMs: Long = 0L

    fun resetSession() {
        val (rx, tx) = readWifiCounters()
        baseTotalBytes = (rx + tx).coerceAtLeast(0L)
        lastRxBytes = rx
        lastTxBytes = tx
        lastSampleMs = SystemClock.elapsedRealtime()
    }

    fun sample(): LiveWifiTrafficSample {
        val nowMs = SystemClock.elapsedRealtime()
        val (rx, tx) = readWifiCounters()
        val currentTotal = (rx + tx).coerceAtLeast(0L)

        if (baseTotalBytes < 0L || lastSampleMs == 0L) {
            baseTotalBytes = currentTotal
            lastRxBytes = rx
            lastTxBytes = tx
            lastSampleMs = nowMs
            return LiveWifiTrafficSample(0L, 0L, 0L)
        }

        val elapsedMs = (nowMs - lastSampleMs).coerceAtLeast(250L)
        val deltaRx = (rx - lastRxBytes).coerceAtLeast(0L)
        val deltaTx = (tx - lastTxBytes).coerceAtLeast(0L)

        val rxRate = (deltaRx * 1000L) / elapsedMs
        val txRate = (deltaTx * 1000L) / elapsedMs

        lastRxBytes = rx
        lastTxBytes = tx
        lastSampleMs = nowMs

        val sessionBytes = (currentTotal - baseTotalBytes).coerceAtLeast(0L)
        return LiveWifiTrafficSample(
            rxBytesPerSec = rxRate,
            txBytesPerSec = txRate,
            sessionTotalBytes = sessionBytes,
        )
    }

    private fun readWifiCounters(): Pair<Long, Long> {
        val totalRx = TrafficStats.getTotalRxBytes()
        val totalTx = TrafficStats.getTotalTxBytes()
        if (totalRx == TrafficStats.UNSUPPORTED.toLong() || totalTx == TrafficStats.UNSUPPORTED.toLong()) {
            return 0L to 0L
        }
        val mobileRx = TrafficStats.getMobileRxBytes().coerceAtLeast(0L)
        val mobileTx = TrafficStats.getMobileTxBytes().coerceAtLeast(0L)
        return (totalRx - mobileRx).coerceAtLeast(0L) to (totalTx - mobileTx).coerceAtLeast(0L)
    }

    companion object {
        fun formatSpeed(bytesPerSec: Long): String {
            return when {
                bytesPerSec >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
                bytesPerSec >= 1024L -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
                else -> "${bytesPerSec.coerceAtLeast(0L)} B/s"
            }
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
                bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
                else -> "${bytes.coerceAtLeast(0L)} B"
            }
        }
    }
}
