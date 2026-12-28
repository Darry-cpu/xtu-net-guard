package cn.xtu.netguard.storage

import android.content.Context
import android.net.TrafficStats
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MonthlyTrafficSnapshot(
    val monthKey: String,
    val monthRxBytes: Long,
    val monthTxBytes: Long,
    val rxBytesPerSec: Long,
    val txBytesPerSec: Long,
) {
    val monthTotalBytes: Long
        get() = monthRxBytes + monthTxBytes
}

/**
 * Persistent Monthly Campus Wi-Fi Traffic Ledger.
 * Guarantees continuous, uninterrupted monthly accounting across:
 * - Campus Wi-Fi disconnects and reconnects
 * - App background kill / restart
 * - Device reboots (gracefully detects TrafficStats counter reset without losing bytes)
 * - Automatic monthly rollover (`yyyy-MM`)
 *
 * Only accumulates bytes when `isCampusWifiOnline == true` so mobile hotspot / home Wi-Fi
 * traffic does not pollute the monthly campus usage counter.
 */
class MonthlyTrafficStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val monthFmt = SimpleDateFormat("yyyy-MM", Locale.US)

    private var lastSampleElapsedMs: Long = 0L

    @Synchronized
    fun sampleAndAccumulate(isCampusWifiOnline: Boolean): MonthlyTrafficSnapshot {
        val currentMonth = monthFmt.format(Date())
        ensureCurrentMonth(currentMonth)

        val (curRx, curTx) = readWifiCounters()
        val nowElapsed = SystemClock.elapsedRealtime()

        val prevRx = prefs.getLong(KEY_LAST_RAW_RX, -1L)
        val prevTx = prefs.getLong(KEY_LAST_RAW_TX, -1L)
        val prevWasCampus = prefs.getBoolean(KEY_LAST_WAS_CAMPUS, false)

        var monthRx = prefs.getLong(KEY_MONTH_RX, 0L)
        var monthTx = prefs.getLong(KEY_MONTH_TX, 0L)
        var rxRate = 0L
        var txRate = 0L

        if (curRx >= 0L && curTx >= 0L) {
            if (prevRx >= 0L && prevTx >= 0L) {
                // Counter >= prev -> normal delta; Counter < prev -> device rebooted, count from 0!
                val deltaRx = if (curRx >= prevRx) curRx - prevRx else curRx
                val deltaTx = if (curTx >= prevTx) curTx - prevTx else curTx

                if (isCampusWifiOnline && prevWasCampus) {
                    monthRx += deltaRx
                    monthTx += deltaTx
                    if (lastSampleElapsedMs > 0L) {
                        val elapsedMs = nowElapsed - lastSampleElapsedMs
                        if (elapsedMs in 300L..10_000L) {
                            rxRate = (deltaRx * 1000L) / elapsedMs
                            txRate = (deltaTx * 1000L) / elapsedMs
                        }
                    }
                } else if (isCampusWifiOnline && !prevWasCampus) {
                    // Just transitioned into campus online (e.g. after reconnect or app reopen):
                    // preserve accumulated month bytes and anchor cleanly for continuous tracking!
                    rxRate = 0L
                    txRate = 0L
                }
            }

            prefs.edit()
                .putLong(KEY_MONTH_RX, monthRx)
                .putLong(KEY_MONTH_TX, monthTx)
                .putLong(KEY_LAST_RAW_RX, curRx)
                .putLong(KEY_LAST_RAW_TX, curTx)
                .putBoolean(KEY_LAST_WAS_CAMPUS, isCampusWifiOnline)
                .apply()
        }

        lastSampleElapsedMs = nowElapsed
        return MonthlyTrafficSnapshot(
            monthKey = currentMonth,
            monthRxBytes = monthRx,
            monthTxBytes = monthTx,
            rxBytesPerSec = rxRate,
            txBytesPerSec = txRate,
        )
    }

    /**
     * Flush any final bytes transferred on campus Wi-Fi right as we disconnect or self-kick,
     * then mark campus state offline so non-campus Wi-Fi / hotspot bytes are excluded while
     * keeping the monthly counter intact for seamless resumption on reconnect.
     */
    @Synchronized
    fun flushAndMarkOffline(): MonthlyTrafficSnapshot {
        val currentMonth = monthFmt.format(Date())
        ensureCurrentMonth(currentMonth)

        val (curRx, curTx) = readWifiCounters()
        val prevRx = prefs.getLong(KEY_LAST_RAW_RX, -1L)
        val prevTx = prefs.getLong(KEY_LAST_RAW_TX, -1L)
        val prevWasCampus = prefs.getBoolean(KEY_LAST_WAS_CAMPUS, false)

        var monthRx = prefs.getLong(KEY_MONTH_RX, 0L)
        var monthTx = prefs.getLong(KEY_MONTH_TX, 0L)

        if (curRx >= 0L && curTx >= 0L) {
            if (prevWasCampus && prevRx >= 0L && prevTx >= 0L) {
                val deltaRx = if (curRx >= prevRx) curRx - prevRx else curRx
                val deltaTx = if (curTx >= prevTx) curTx - prevTx else curTx
                monthRx += deltaRx
                monthTx += deltaTx
            }
            prefs.edit()
                .putLong(KEY_MONTH_RX, monthRx)
                .putLong(KEY_MONTH_TX, monthTx)
                .putLong(KEY_LAST_RAW_RX, curRx)
                .putLong(KEY_LAST_RAW_TX, curTx)
                .putBoolean(KEY_LAST_WAS_CAMPUS, false)
                .apply()
        } else {
            prefs.edit().putBoolean(KEY_LAST_WAS_CAMPUS, false).apply()
        }

        lastSampleElapsedMs = SystemClock.elapsedRealtime()
        return MonthlyTrafficSnapshot(
            monthKey = currentMonth,
            monthRxBytes = monthRx,
            monthTxBytes = monthTx,
            rxBytesPerSec = 0L,
            txBytesPerSec = 0L,
        )
    }

    @Synchronized
    fun peekCurrent(): MonthlyTrafficSnapshot {
        val currentMonth = monthFmt.format(Date())
        ensureCurrentMonth(currentMonth)
        return MonthlyTrafficSnapshot(
            monthKey = currentMonth,
            monthRxBytes = prefs.getLong(KEY_MONTH_RX, 0L),
            monthTxBytes = prefs.getLong(KEY_MONTH_TX, 0L),
            rxBytesPerSec = 0L,
            txBytesPerSec = 0L,
        )
    }

    private fun ensureCurrentMonth(currentMonth: String) {
        val storedMonth = prefs.getString(KEY_MONTH_KEY, null)
        if (storedMonth != currentMonth) {
            val (curRx, curTx) = readWifiCounters()
            prefs.edit()
                .putString(KEY_MONTH_KEY, currentMonth)
                .putLong(KEY_MONTH_RX, 0L)
                .putLong(KEY_MONTH_TX, 0L)
                .putLong(KEY_LAST_RAW_RX, curRx)
                .putLong(KEY_LAST_RAW_TX, curTx)
                .apply()
        }
    }

    private fun readWifiCounters(): Pair<Long, Long> {
        val totalRx = TrafficStats.getTotalRxBytes()
        val totalTx = TrafficStats.getTotalTxBytes()
        if (totalRx == TrafficStats.UNSUPPORTED.toLong() || totalTx == TrafficStats.UNSUPPORTED.toLong()) {
            return -1L to -1L
        }
        val mobileRx = TrafficStats.getMobileRxBytes().coerceAtLeast(0L)
        val mobileTx = TrafficStats.getMobileTxBytes().coerceAtLeast(0L)
        return (totalRx - mobileRx).coerceAtLeast(0L) to (totalTx - mobileTx).coerceAtLeast(0L)
    }

    companion object {
        private const val PREFS_NAME = "xtu_monthly_traffic_ledger"
        private const val KEY_MONTH_KEY = "month_key"
        private const val KEY_MONTH_RX = "month_rx_bytes"
        private const val KEY_MONTH_TX = "month_tx_bytes"
        private const val KEY_LAST_RAW_RX = "last_raw_rx"
        private const val KEY_LAST_RAW_TX = "last_raw_tx"
        private const val KEY_LAST_WAS_CAMPUS = "last_was_campus"

        fun formatMonthLabel(monthKey: String): String {
            val parts = monthKey.split("-")
            return if (parts.size == 2) "${parts[0]}年${parts[1].toIntOrNull() ?: parts[1]}月" else monthKey
        }
    }
}
