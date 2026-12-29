package cn.xtu.netguard.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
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
import cn.xtu.netguard.core.model.HandoverTrigger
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

    private fun startForegroundSafe(): Boolean {
        val notif = buildNotification(app.settings.lastStatusTitle, app.settings.lastStatusDetail)
        return runCatching {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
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
                val nm = getSystemService(android.app.NotificationManager::class.java)
                runCatching { nm?.notify(NOTIF_ID, buildNotification(snap.title, snap.detail)) }
            }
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
        // Satisfy Android 12–16 per-startForegroundService contract even when service is already alive
        startForegroundSafe()
        return START_STICKY
    }

    override fun onDestroy() {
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

    private fun buildNotification(title: String, detail: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val connectIntent = PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, ActionReceiver::class.java).setAction(ActionReceiver.ACTION_MANUAL_CONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, XtuNetGuardApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_tile_net)
            .setContentTitle("XTU Net Guard · $title")
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_tile_net, "立即救网", connectIntent)
            .build()
    }

    companion object {
        private const val NOTIF_ID = 1001
        private const val CHECK_INTERVAL_MS = 60_000L
        const val ACTION_STOP = "cn.xtu.netguard.ACTION_STOP_SERVICE"

        fun start(context: Context) {
            val intent = Intent(context, NetGuardService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NetGuardService::class.java))
        }
    }
}
