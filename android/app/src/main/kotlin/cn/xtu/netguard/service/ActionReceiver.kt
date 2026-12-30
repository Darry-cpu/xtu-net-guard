package cn.xtu.netguard.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.model.HandoverTrigger
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as XtuNetGuardApp
        when (intent.action) {
            ACTION_MANUAL_CONNECT -> {
                val pending = goAsync()
                // Run on process-wide scope so 30s gateway kick-wait never triggers BroadcastReceiver ANR!
                val workJob = app.applicationScope.launch {
                    runCatching { app.coordinator.connect(HandoverTrigger.USER_MANUAL) }
                }
                app.applicationScope.launch {
                    try {
                        withTimeoutOrNull(7_000L) { workJob.join() }
                    } finally {
                        runCatching { pending.finish() }
                    }
                }
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (app.settings.persistentNotificationEnabled) {
                    runCatching { NetGuardService.start(context) }
                }
            }
        }
    }

    companion object {
        const val ACTION_MANUAL_CONNECT = "cn.xtu.netguard.ACTION_MANUAL_CONNECT"
    }
}
