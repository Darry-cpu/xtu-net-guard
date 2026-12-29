package cn.xtu.netguard.storage

import android.content.Context
import android.net.TrafficStats
import android.os.Build
import android.os.SystemClock
import cn.xtu.netguard.net.SystemWifiStatsReader
import cn.xtu.netguard.service.GuardUiState
import java.lang.reflect.Method
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MonthlyTrafficSnapshot(
    val monthKey: String,
    val monthRxBytes: Long,
    val monthTxBytes: Long,
    val rxBytesPerSec: Long,
    val txBytesPerSec: Long,
    val isSystemCalibrated: Boolean = false,
    val sourceLabel: String = "",
) {
    val monthTotalBytes: Long
        get() = monthRxBytes + monthTxBytes
}

/**
 * OS-accurate, lock-free-peek Monthly Campus Wi-Fi Traffic Ledger for Android (Schema v2):
 * 1. Precision System Mode (when Usage Access is granted, zero location permission):
 *    Reads Android's official `NetworkStatsManager` (`TYPE_WIFI`), completely excluding `TYPE_VPN` (`tun0`)
 *    double-counting and surviving app kill, Wi-Fi reconnects, and device reboots.
 *    Binder IPC runs OUTSIDE the lock and NEVER on the Main thread!
 * 2. Zero-Permission Local Mode:
 *    - Strictly non-negative monotonic deltas with boot-epoch verification + incremental VPN 2x correction
 *      (never retroactively distorts prior non-VPN traffic when VPN toggles, never adds full boot counter).
 *    - Flushes both campus AND external Wi-Fi deltas cleanly on disconnect.
 * 3. `peekCurrent()` returns the latest immutable `@Volatile` snapshot with ZERO locking or Binder IPC.
 */
class MonthlyTrafficStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val monthFmt = SimpleDateFormat("yyyy-MM", Locale.US)
    private val lock = Any()

    private var lastSpeedRx: Long = -1L
    private var lastSpeedTx: Long = -1L
    private var lastSpeedElapsedMs: Long = 0L
    private var lastSpeedFromIface: Boolean = false

    // System NetworkStatsManager baseline + incremental campus-only sub-minute pending accumulator
    private var hasSystemBaseline: Boolean = false
    private var sysMonthKey: String = ""
    private var sysRxBytes: Long = 0L
    private var sysTxBytes: Long = 0L
    private var sysPendingRx: Long = 0L
    private var sysPendingTx: Long = 0L
    private var lastSystemQueryElapsedMs: Long = 0L

    @Volatile
    private var latestSnapshot: MonthlyTrafficSnapshot

    private data class CounterSample(
        val rx: Long,
        val tx: Long,
        val fromDirectWlanIface: Boolean,
    )

    init {
        migrateSchemaIfNeeded()
        val m = monthFmt.format(Date())
        latestSnapshot = MonthlyTrafficSnapshot(
            monthKey = m,
            monthRxBytes = prefs.getLong(KEY_MONTH_RX, 0L),
            monthTxBytes = prefs.getLong(KEY_MONTH_TX, 0L),
            rxBytesPerSec = 0L,
            txBytesPerSec = 0L,
            isSystemCalibrated = false,
            sourceLabel = if (SystemWifiStatsReader.hasUsageStatsPermission(appContext)) "系统本月精准统计" else "点此开启系统精准统计 ›",
        )
    }

    private fun migrateSchemaIfNeeded() {
        val version = prefs.getInt(KEY_SCHEMA_VERSION, 1)
        if (version < CURRENT_SCHEMA_VERSION) {
            val currentMonth = monthFmt.format(Date())
            prefs.edit()
                .clear()
                .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
                .putString(KEY_MONTH_KEY, currentMonth)
                .putLong(KEY_BOOT_EPOCH_SEC, currentBootEpochSec())
                .apply()
        }
    }

    /**
     * Must be called on a background/IO thread (performs optional NetworkStatsManager Binder IPC outside the lock).
     */
    fun sampleForState(
        uiState: GuardUiState,
        isVpnActive: Boolean = false,
        forceSystemRefresh: Boolean = false,
    ): MonthlyTrafficSnapshot {
        val currentMonth = monthFmt.format(Date())
        val nowElapsed = SystemClock.elapsedRealtime()
        val counter = readWifiCounters()

        // Run potentially blocking NetworkStatsManager Binder IPC OUTSIDE the synchronized lock!
        val shouldQuerySys = synchronized(lock) {
            ensureCurrentMonthLocked(currentMonth, counter)
            SystemWifiStatsReader.hasUsageStatsPermission(appContext) &&
                (forceSystemRefresh || !hasSystemBaseline || sysMonthKey != currentMonth || nowElapsed - lastSystemQueryElapsedMs >= 20_000L)
        }
        val queriedSys = if (shouldQuerySys) SystemWifiStatsReader.queryCurrentMonthWifiUsage(appContext) else null
        val permGrantedNow = if (shouldQuerySys) true else SystemWifiStatsReader.hasUsageStatsPermission(appContext)

        return synchronized(lock) {
            val nowMonth = monthFmt.format(Date())
            ensureCurrentMonthLocked(nowMonth, counter)

            if (!permGrantedNow) {
                hasSystemBaseline = false
            } else if (shouldQuerySys && nowMonth == currentMonth) {
                lastSystemQueryElapsedMs = nowElapsed
                if (queriedSys != null) {
                    val advanced = !hasSystemBaseline || sysMonthKey != nowMonth ||
                        queriedSys.rxBytes != sysRxBytes || queriedSys.txBytes != sysTxBytes
                    hasSystemBaseline = true
                    sysMonthKey = nowMonth
                    sysRxBytes = queriedSys.rxBytes
                    sysTxBytes = queriedSys.txBytes
                    if (advanced) {
                        sysPendingRx = 0L
                        sysPendingTx = 0L
                    }
                }
            }

            // Never wipe lastWasCampus during IDLE/WORKING startup probes!
            if (uiState == GuardUiState.IDLE || uiState == GuardUiState.WORKING) {
                val snap = buildSnapshotLocked(nowMonth, isCampusOnline = false, rxRate = 0L, txRate = 0L)
                latestSnapshot = snap
                return@synchronized snap
            }

            val isCampusOnline = uiState == GuardUiState.ONLINE
            val isExternalWifi = uiState == GuardUiState.EXTERNAL_WIFI
            var rxRate = 0L
            var txRate = 0L

            if (counter != null) {
                val prevRx = prefs.getLong(KEY_LAST_RAW_RX, -1L)
                val prevTx = prefs.getLong(KEY_LAST_RAW_TX, -1L)
                val prevFromIface = prefs.getBoolean(KEY_LAST_FROM_IFACE, false)
                val prevWasCampus = prefs.getBoolean(KEY_LAST_WAS_CAMPUS, false)
                val prevWasExternal = prefs.getBoolean(KEY_LAST_WAS_EXTERNAL, false)
                val prevBoot = prefs.getLong(KEY_BOOT_EPOCH_SEC, 0L)
                val nowBoot = currentBootEpochSec()
                val sameBoot = prevBoot > 0L && kotlin.math.abs(nowBoot - prevBoot) <= 15L

                var monthRx = prefs.getLong(KEY_MONTH_RX, 0L)
                var monthTx = prefs.getLong(KEY_MONTH_TX, 0L)
                var extRx = prefs.getLong(KEY_EXT_WIFI_RX, 0L)
                var extTx = prefs.getLong(KEY_EXT_WIFI_TX, 0L)

                if (prevRx >= 0L && prevTx >= 0L && prevFromIface == counter.fromDirectWlanIface && sameBoot) {
                    val rawDeltaRx = (counter.rx - prevRx).coerceAtLeast(0L)
                    val rawDeltaTx = (counter.tx - prevTx).coerceAtLeast(0L)
                    val divisor = if (!counter.fromDirectWlanIface && isVpnActive) 2L else 1L
                    val deltaRx = rawDeltaRx / divisor
                    val deltaTx = rawDeltaTx / divisor

                    if (isCampusOnline && prevWasCampus) {
                        monthRx += deltaRx
                        monthTx += deltaTx
                        // Accumulate VPN-adjusted delta incrementally so VPN toggles never retroactively distort totals
                        if (hasSystemBaseline && sysMonthKey == nowMonth) {
                            sysPendingRx += deltaRx
                            sysPendingTx += deltaTx
                        }
                    } else if (isExternalWifi && prevWasExternal) {
                        extRx += deltaRx
                        extTx += deltaTx
                    }
                }

                // Live real-time speed strictly from physical wlan0 or VPN-corrected delta
                if (isCampusOnline && lastSpeedRx >= 0L && lastSpeedElapsedMs > 0L && lastSpeedFromIface == counter.fromDirectWlanIface) {
                    val dt = nowElapsed - lastSpeedElapsedMs
                    if (dt in 300L..10_000L) {
                        val divisor = if (!counter.fromDirectWlanIface && isVpnActive) 2L else 1L
                        val sRx = ((counter.rx - lastSpeedRx).coerceAtLeast(0L)) / divisor
                        val sTx = ((counter.tx - lastSpeedTx).coerceAtLeast(0L)) / divisor
                        rxRate = (sRx * 1000L) / dt
                        txRate = (sTx * 1000L) / dt
                    }
                }
                lastSpeedRx = counter.rx
                lastSpeedTx = counter.tx
                lastSpeedElapsedMs = nowElapsed
                lastSpeedFromIface = counter.fromDirectWlanIface

                prefs.edit()
                    .putLong(KEY_MONTH_RX, monthRx)
                    .putLong(KEY_MONTH_TX, monthTx)
                    .putLong(KEY_EXT_WIFI_RX, extRx)
                    .putLong(KEY_EXT_WIFI_TX, extTx)
                    .putLong(KEY_LAST_RAW_RX, counter.rx)
                    .putLong(KEY_LAST_RAW_TX, counter.tx)
                    .putBoolean(KEY_LAST_FROM_IFACE, counter.fromDirectWlanIface)
                    .putBoolean(KEY_LAST_WAS_CAMPUS, isCampusOnline)
                    .putBoolean(KEY_LAST_WAS_EXTERNAL, isExternalWifi)
                    .putLong(KEY_BOOT_EPOCH_SEC, nowBoot)
                    .apply()
            } else {
                prefs.edit()
                    .putBoolean(KEY_LAST_WAS_CAMPUS, isCampusOnline)
                    .putBoolean(KEY_LAST_WAS_EXTERNAL, isExternalWifi)
                    .apply()
            }

            val snap = buildSnapshotLocked(nowMonth, isCampusOnline, rxRate, txRate)
            latestSnapshot = snap
            snap
        }
    }

    fun flushAndMarkOffline(isVpnActive: Boolean = false): MonthlyTrafficSnapshot = synchronized(lock) {
        val currentMonth = monthFmt.format(Date())
        val counter = readWifiCounters()
        ensureCurrentMonthLocked(currentMonth, counter)

        val prevRx = prefs.getLong(KEY_LAST_RAW_RX, -1L)
        val prevTx = prefs.getLong(KEY_LAST_RAW_TX, -1L)
        val prevFromIface = prefs.getBoolean(KEY_LAST_FROM_IFACE, false)
        val prevWasCampus = prefs.getBoolean(KEY_LAST_WAS_CAMPUS, false)
        val prevWasExternal = prefs.getBoolean(KEY_LAST_WAS_EXTERNAL, false)
        val prevBoot = prefs.getLong(KEY_BOOT_EPOCH_SEC, 0L)
        val nowBoot = currentBootEpochSec()
        val sameBoot = prevBoot > 0L && kotlin.math.abs(nowBoot - prevBoot) <= 15L

        var monthRx = prefs.getLong(KEY_MONTH_RX, 0L)
        var monthTx = prefs.getLong(KEY_MONTH_TX, 0L)
        var extRx = prefs.getLong(KEY_EXT_WIFI_RX, 0L)
        var extTx = prefs.getLong(KEY_EXT_WIFI_TX, 0L)

        if (counter != null) {
            if (prevRx >= 0L && prevTx >= 0L && prevFromIface == counter.fromDirectWlanIface && sameBoot) {
                val divisor = if (!counter.fromDirectWlanIface && isVpnActive) 2L else 1L
                val dRx = ((counter.rx - prevRx).coerceAtLeast(0L)) / divisor
                val dTx = ((counter.tx - prevTx).coerceAtLeast(0L)) / divisor
                if (prevWasCampus) {
                    monthRx += dRx
                    monthTx += dTx
                    if (hasSystemBaseline && sysMonthKey == currentMonth) {
                        sysPendingRx += dRx
                        sysPendingTx += dTx
                    }
                } else if (prevWasExternal) {
                    extRx += dRx
                    extTx += dTx
                }
            }
            prefs.edit()
                .putLong(KEY_MONTH_RX, monthRx)
                .putLong(KEY_MONTH_TX, monthTx)
                .putLong(KEY_EXT_WIFI_RX, extRx)
                .putLong(KEY_EXT_WIFI_TX, extTx)
                .putLong(KEY_LAST_RAW_RX, counter.rx)
                .putLong(KEY_LAST_RAW_TX, counter.tx)
                .putBoolean(KEY_LAST_FROM_IFACE, counter.fromDirectWlanIface)
                .putBoolean(KEY_LAST_WAS_CAMPUS, false)
                .putBoolean(KEY_LAST_WAS_EXTERNAL, false)
                .putLong(KEY_BOOT_EPOCH_SEC, nowBoot)
                .apply()
        } else {
            prefs.edit()
                .putBoolean(KEY_LAST_WAS_CAMPUS, false)
                .putBoolean(KEY_LAST_WAS_EXTERNAL, false)
                .apply()
        }

        lastSpeedRx = -1L
        lastSpeedTx = -1L
        lastSpeedElapsedMs = 0L
        val snap = buildSnapshotLocked(currentMonth, isCampusOnline = false, rxRate = 0L, txRate = 0L)
        latestSnapshot = snap
        snap
    }

    /**
     * Lock-free, non-blocking read safe for the Main/UI thread and AppWidgetProvider.
     * Preserves the latest live speed & pending delta without causing backwards flicker.
     */
    fun peekCurrent(): MonthlyTrafficSnapshot = latestSnapshot

    private fun buildSnapshotLocked(
        currentMonth: String,
        isCampusOnline: Boolean,
        rxRate: Long,
        txRate: Long,
    ): MonthlyTrafficSnapshot {
        if (hasSystemBaseline && sysMonthKey == currentMonth) {
            val extRx = prefs.getLong(KEY_EXT_WIFI_RX, 0L)
            val extTx = prefs.getLong(KEY_EXT_WIFI_TX, 0L)
            val netRx = (sysRxBytes + sysPendingRx - extRx).coerceAtLeast(0L)
            val netTx = (sysTxBytes + sysPendingTx - extTx).coerceAtLeast(0L)
            return MonthlyTrafficSnapshot(
                monthKey = currentMonth,
                monthRxBytes = netRx,
                monthTxBytes = netTx,
                rxBytesPerSec = rxRate,
                txBytesPerSec = txRate,
                isSystemCalibrated = true,
                sourceLabel = "系统本月精准统计",
            )
        }

        return MonthlyTrafficSnapshot(
            monthKey = currentMonth,
            monthRxBytes = prefs.getLong(KEY_MONTH_RX, 0L),
            monthTxBytes = prefs.getLong(KEY_MONTH_TX, 0L),
            rxBytesPerSec = rxRate,
            txBytesPerSec = txRate,
            isSystemCalibrated = false,
            sourceLabel = if (isCampusOnline) "点此开启系统精准统计 ›" else "点此开启系统精准统计 ›",
        )
    }

    private fun ensureCurrentMonthLocked(currentMonth: String, counter: CounterSample?) {
        val storedMonth = prefs.getString(KEY_MONTH_KEY, null)
        if (storedMonth != currentMonth) {
            hasSystemBaseline = false
            sysMonthKey = ""
            sysRxBytes = 0L
            sysTxBytes = 0L
            sysPendingRx = 0L
            sysPendingTx = 0L
            lastSystemQueryElapsedMs = 0L
            lastSpeedRx = -1L
            lastSpeedTx = -1L
            lastSpeedElapsedMs = 0L
            prefs.edit()
                .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
                .putString(KEY_MONTH_KEY, currentMonth)
                .putLong(KEY_MONTH_RX, 0L)
                .putLong(KEY_MONTH_TX, 0L)
                .putLong(KEY_EXT_WIFI_RX, 0L)
                .putLong(KEY_EXT_WIFI_TX, 0L)
                .putLong(KEY_LAST_RAW_RX, counter?.rx ?: -1L)
                .putLong(KEY_LAST_RAW_TX, counter?.tx ?: -1L)
                .putBoolean(KEY_LAST_FROM_IFACE, counter?.fromDirectWlanIface ?: false)
                .putBoolean(KEY_LAST_WAS_CAMPUS, false)
                .putBoolean(KEY_LAST_WAS_EXTERNAL, false)
                .putLong(KEY_BOOT_EPOCH_SEC, currentBootEpochSec())
                .apply()
        }
    }

    private fun readWifiCounters(): CounterSample? {
        // Only try legacy hidden per-iface TrafficStats on API < 29 (Android 10+ restricts non-SDK APIs)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val ifaceRx = readIfaceBytes("wlan0", isRx = true)
            val ifaceTx = readIfaceBytes("wlan0", isRx = false)
            if (ifaceRx >= 0L && ifaceTx >= 0L) {
                return CounterSample(ifaceRx, ifaceTx, fromDirectWlanIface = true)
            }
        }

        val totalRx = TrafficStats.getTotalRxBytes()
        val totalTx = TrafficStats.getTotalTxBytes()
        if (totalRx == TrafficStats.UNSUPPORTED.toLong() || totalTx == TrafficStats.UNSUPPORTED.toLong()) {
            return null
        }
        val mobileRx = TrafficStats.getMobileRxBytes().coerceAtLeast(0L)
        val mobileTx = TrafficStats.getMobileTxBytes().coerceAtLeast(0L)
        return CounterSample(
            rx = (totalRx - mobileRx).coerceAtLeast(0L),
            tx = (totalTx - mobileTx).coerceAtLeast(0L),
            fromDirectWlanIface = false,
        )
    }

    private fun currentBootEpochSec(): Long =
        (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000L

    companion object {
        private const val PREFS_NAME = "xtu_monthly_traffic_ledger"
        private const val CURRENT_SCHEMA_VERSION = 2
        private const val KEY_SCHEMA_VERSION = "schema_version"
        private const val KEY_MONTH_KEY = "month_key"
        private const val KEY_MONTH_RX = "month_rx_bytes"
        private const val KEY_MONTH_TX = "month_tx_bytes"
        private const val KEY_EXT_WIFI_RX = "ext_wifi_rx_bytes"
        private const val KEY_EXT_WIFI_TX = "ext_wifi_tx_bytes"
        private const val KEY_LAST_RAW_RX = "last_raw_rx"
        private const val KEY_LAST_RAW_TX = "last_raw_tx"
        private const val KEY_LAST_FROM_IFACE = "last_from_iface"
        private const val KEY_LAST_WAS_CAMPUS = "last_was_campus"
        private const val KEY_LAST_WAS_EXTERNAL = "last_was_external"
        private const val KEY_BOOT_EPOCH_SEC = "boot_epoch_sec"

        private val ifaceMethods: Pair<Method?, Method?> by lazy {
            runCatching {
                TrafficStats::class.java.getMethod("getRxBytes", String::class.java) to
                    TrafficStats::class.java.getMethod("getTxBytes", String::class.java)
            }.getOrDefault(null to null)
        }

        private fun readIfaceBytes(iface: String, isRx: Boolean): Long {
            val method = (if (isRx) ifaceMethods.first else ifaceMethods.second) ?: return -1L
            return runCatching {
                val value = (method.invoke(null, iface) as? Long) ?: -1L
                if (value == TrafficStats.UNSUPPORTED.toLong()) -1L else value
            }.getOrDefault(-1L)
        }

        fun formatMonthLabel(monthKey: String): String {
            val parts = monthKey.split("-")
            return if (parts.size == 2) "${parts[0]}年${parts[1].toIntOrNull() ?: parts[1]}月" else monthKey
        }
    }
}
