package cn.xtu.netguard.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import cn.xtu.netguard.R
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.model.HandoverMode
import cn.xtu.netguard.core.model.HandoverTrigger
import cn.xtu.netguard.net.LocalTrafficMonitor
import cn.xtu.netguard.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Lightweight event-driven guard service:
 * - Listens to Wi-Fi availability changes & Screen ON/OFF.
 * - Runs lightweight 240s heartbeat ONLY while the screen is ON.
 * - Stops heartbeat immediately when the screen turns OFF (zero Doze battery drain).
 */
class NetGuardService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var heartbeatJob: Job? = null
    private var screenReceiverRegistered = false
    private var wifiCallbackRegistered = false
    private var foregroundStarted = false
    private var lastNotifRenderKey: String = ""

    private val app get() = application as XtuNetGuardApp

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    startScreenOnHeartbeatIfNeeded()
                    scope.launch {
                        app.coordinator.connect(HandoverTrigger.FOREGROUND_SCREEN_ON)
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    // Screen off -> stop heartbeat immediately (no background polling / no Doze drain)
                    stopHeartbeat()
                }
            }
        }
    }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val trigger = if (isScreenOn()) {
                HandoverTrigger.FOREGROUND_SCREEN_ON
            } else {
                HandoverTrigger.BACKGROUND_SCREEN_OFF
            }
            scope.launch {
                app.coordinator.connect(trigger)
                if (isScreenOn()) startScreenOnHeartbeatIfNeeded()
            }
        }

        override fun onLost(network: Network) {
            // Only flush & stop heartbeat if NO active Wi-Fi remains (avoids roaming/dual-STA drops)
            if (app.networkBinder.findActiveWifi() == null) {
                app.applicationScope.launch {
                    app.monthlyTraffic.flushAndMarkOffline(isVpnActive = false)
                }
                stopHeartbeat()
            }
        }
    }

    private fun buildNotificationRenderKey(
        uiState: GuardUiState,
        title: String,
        detail: String,
    ): String {
        val t = app.monthlyTraffic.peekCurrent()
        val totalLabel = if (t.monthTotalBytes > 0L) LocalTrafficMonitor.formatBytes(t.monthTotalBytes) else ""
        val rxLabel = if (t.monthTotalBytes > 0L) LocalTrafficMonitor.formatBytes(t.monthRxBytes) else ""
        val txLabel = if (t.monthTotalBytes > 0L) LocalTrafficMonitor.formatBytes(t.monthTxBytes) else ""
        return "$uiState|$title|$detail|${app.settings.handoverMode}|${app.settings.fluidCloudEnabled}|$totalLabel|$rxLabel|$txLabel"
    }

    private fun postNotificationIfChanged(
        uiState: GuardUiState,
        title: String,
        detail: String,
        force: Boolean = false,
    ) {
        val key = buildNotificationRenderKey(uiState, title, detail)
        if (!force && key == lastNotifRenderKey) return
        lastNotifRenderKey = key
        val nm = getSystemService(NotificationManager::class.java)
        runCatching { nm?.notify(NOTIF_ID, buildNotification(uiState, title, detail)) }
    }

    private fun startForegroundSafe(): Boolean {
        val snap = app.coordinator.snapshot.value
        val notif = buildNotification(snap.uiState, snap.title, snap.detail)
        return runCatching {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
            foregroundStarted = true
            isRunning = true
            lastNotifRenderKey = buildNotificationRenderKey(snap.uiState, snap.title, snap.detail)
            true
        }.getOrDefault(false)
    }

    override fun onCreate() {
        super.onCreate()
        if (!startForegroundSafe()) {
            stopSelf()
            return
        }
        registerMonitors()
        scope.launch {
            app.coordinator.snapshot.collect { snap ->
                postNotificationIfChanged(snap.uiState, snap.title, snap.detail)
            }
        }
        if (app.coordinator.snapshot.value.uiState == GuardUiState.IDLE) {
            scope.launch { runCatching { app.coordinator.probeOnly() } }
        }
        if (isScreenOn()) {
            startScreenOnHeartbeatIfNeeded()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH_NOTIF) {
            if (!foregroundStarted && !startForegroundSafe()) {
                stopSelf()
                return START_NOT_STICKY
            }
            val snap = app.coordinator.snapshot.value
            postNotificationIfChanged(snap.uiState, snap.title, snap.detail, force = true)
            return START_STICKY
        }
        // Satisfy Android 12–17 per-startForegroundService contract even when service is already alive
        startForegroundSafe()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (app.settings.persistentNotificationEnabled) {
            val snap = app.coordinator.snapshot.value
            postNotificationIfChanged(snap.uiState, snap.title, snap.detail, force = true)
        }
    }

    override fun onDestroy() {
        isRunning = false
        foregroundStarted = false
        val vpn = app.networkBinder.findActiveWifi()?.vpnActive == true
        app.applicationScope.launch {
            app.monthlyTraffic.flushAndMarkOffline(isVpnActive = vpn)
        }
        stopHeartbeat()
        unregisterMonitors()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerMonitors() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true

        val cm = getSystemService(ConnectivityManager::class.java)
        // Remove NET_CAPABILITY_INTERNET so unauthenticated captive-portal Wi-Fi (XTU-STUDENT) still fires onAvailable!
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm?.registerNetworkCallback(req, wifiCallback)
            wifiCallbackRegistered = true
        }
    }

    private fun unregisterMonitors() {
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        if (wifiCallbackRegistered) {
            val cm = getSystemService(ConnectivityManager::class.java)
            runCatching { cm?.unregisterNetworkCallback(wifiCallback) }
            wifiCallbackRegistered = false
        }
    }

    private fun startScreenOnHeartbeatIfNeeded() {
        if (!app.settings.screenOnHeartbeatEnabled) return
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = scope.launch {
            var tick = 0
            while (isActive && isScreenOn() && app.settings.screenOnHeartbeatEnabled) {
                delay(CHECK_INTERVAL_MS)
                if (!isScreenOn()) break
                tick++
                // probeOnly() already samples monthlyTraffic on Dispatchers.IO inside publish()
                val probeSnap = app.coordinator.probeOnly()
                postNotificationIfChanged(probeSnap.uiState, probeSnap.title, probeSnap.detail)
                if (probeSnap.uiState == GuardUiState.PORTAL_REQUIRED) {
                    app.coordinator.connect(HandoverTrigger.FOREGROUND_SCREEN_ON)
                } else if (probeSnap.uiState == GuardUiState.ONLINE) {
                    app.coordinator.ensureMobileMabDisabledIfOnline()
                    if (tick % 4 == 0) {
                        // Every 240s (4 * 60s) send lightweight portal heartbeat while screen is ON
                        app.coordinator.sendScreenOnHeartbeat()
                    }
                }
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun isScreenOn(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return true
        return pm.isInteractive
    }

    private fun buildNotification(
        uiState: GuardUiState,
        title: String,
        detail: String,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val devicesIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_DEVICES)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val connectIntent = PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, ActionReceiver::class.java).setAction(ActionReceiver.ACTION_MANUAL_CONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val trafficSnap = app.monthlyTraffic.peekCurrent()
        val monthBytes = trafficSnap.monthTotalBytes
        val trafficLine = if (monthBytes > 0L) {
            "本月 ${LocalTrafficMonitor.formatBytes(monthBytes)}"
        } else {
            ""
        }
        val trafficDetailLine = if (monthBytes > 0L) {
            "本月已用 ${LocalTrafficMonitor.formatBytes(monthBytes)}\n下载 ${LocalTrafficMonitor.formatBytes(trafficSnap.monthRxBytes)} · 上传 ${LocalTrafficMonitor.formatBytes(trafficSnap.monthTxBytes)}"
        } else {
            ""
        }
        val modeTag = when (app.settings.handoverMode) {
            HandoverMode.PERSONAL_SEAMLESS -> "智能无感守护"
            HandoverMode.STRICT -> "安全确认守护"
        }

        val actionLabel = if (uiState == GuardUiState.ONLINE) "重新检测" else "一键连网"
        val actionIconRes = if (uiState == GuardUiState.ONLINE) R.drawable.ic_fc_refresh else R.drawable.ic_fc_connect

        val useFluidCloud = app.settings.fluidCloudEnabled && FluidCloudHelper.isSupported()
        if (useFluidCloud) {
            val chipText = FluidCloudHelper.buildChipText(uiState, title)
            val cardTitle = when (uiState) {
                GuardUiState.ONLINE -> "湘大校园网 · 已连通"
                GuardUiState.PORTAL_REQUIRED -> "湘大校园网 · 待登录"
                GuardUiState.EXTERNAL_WIFI -> "当前非湘大校园网"
                GuardUiState.OFFLINE -> "未连接校园 Wi-Fi"
                else -> title
            }
            val cardBody = when {
                uiState == GuardUiState.ONLINE && trafficDetailLine.isNotEmpty() -> trafficDetailLine
                uiState == GuardUiState.PORTAL_REQUIRED -> "点下方「一键连网」立即认证上网"
                trafficLine.isNotEmpty() && detail.isNotBlank() -> "$detail · $trafficLine"
                detail.isNotBlank() -> detail
                else -> "校园网状态守护中"
            }

            val builder = Notification.Builder(this, XtuNetGuardApp.CHANNEL_LIVE_CLOUD)
                .setSmallIcon(R.drawable.ic_fluid_shield_wifi)
                .setColor(FluidCloudHelper.accentColorFor(uiState))
                .setSubText(modeTag)
                .setContentTitle(cardTitle)
                .setContentText(cardBody)
                .setShowWhen(false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openIntent)
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, actionIconRes),
                        actionLabel,
                        connectIntent,
                    ).build()
                )
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_fc_devices),
                        "在线设备",
                        devicesIntent,
                    ).build()
                )

            FluidCloudHelper.getBrandLargeIcon(this)?.let { builder.setLargeIcon(it) }

            val handoverProgress = FluidCloudHelper.parseHandoverProgress(uiState, title)
            if (handoverProgress != null) {
                builder.setProgress(100, handoverProgress, false)
            }
            FluidCloudHelper.applyLiveUpdate(builder, chipText, cardBody)
            return builder.build()
        }

        val compactContent = when {
            uiState == GuardUiState.ONLINE && trafficLine.isNotEmpty() -> "$detail · $trafficLine"
            trafficLine.isNotEmpty() && detail.isNotBlank() -> "$detail · $trafficLine"
            detail.isNotBlank() -> detail
            else -> trafficLine.ifBlank { "校园网状态守护中" }
        }
        return NotificationCompat.Builder(this, XtuNetGuardApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_fluid_shield_wifi)
            .setContentTitle("XTU Net Guard · $title")
            .setContentText(compactContent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(actionIconRes, actionLabel, connectIntent)
            .build()
    }

    companion object {
        private const val NOTIF_ID = 1001
        private const val CHECK_INTERVAL_MS = 60_000L
        const val ACTION_STOP = "cn.xtu.netguard.ACTION_STOP_SERVICE"
        const val ACTION_REFRESH_NOTIF = "cn.xtu.netguard.ACTION_REFRESH_NOTIF"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, NetGuardService::class.java)
            context.startForegroundService(intent)
        }

        fun ensureRunningIfEnabled(context: Context, enabled: Boolean) {
            if (enabled && !isRunning) {
                runCatching { start(context) }
            }
        }

        fun refreshNotification(context: Context) {
            if (!isRunning) {
                runCatching { start(context) }
                return
            }
            val intent = Intent(context, NetGuardService::class.java).setAction(ACTION_REFRESH_NOTIF)
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NetGuardService::class.java))
        }
    }
}
