package cn.xtu.netguard.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import cn.xtu.netguard.R
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.model.HandoverTrigger
import cn.xtu.netguard.net.LocalTrafficMonitor
import cn.xtu.netguard.ui.MainActivity
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Liquid-Glass DayNight 2x2 Home Screen Widget showing campus network status,
 * monthly campus traffic, and one-tap reconnect.
 */
class StatusWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val app = context.applicationContext as XtuNetGuardApp
        for (id in appWidgetIds) {
            updateSingleWidget(
                context = context,
                manager = appWidgetManager,
                widgetId = id,
                statusTitle = app.settings.lastStatusTitle,
                statusDetail = app.settings.lastStatusDetail,
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_CONNECT) {
            val pending = goAsync()
            val app = context.applicationContext as XtuNetGuardApp
            refreshAll(context, "正在连网...", "绑定 Wi-Fi 认证中...")
            // Run on process-wide scope so 30s gateway handover wait never triggers BroadcastReceiver ANR!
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
    }

    companion object {
        const val ACTION_WIDGET_CONNECT = "cn.xtu.netguard.ACTION_WIDGET_CONNECT"

        fun refreshAll(context: Context, statusTitle: String, statusDetail: String) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, StatusWidgetProvider::class.java))
            for (id in ids) {
                updateSingleWidget(context, manager, id, statusTitle, statusDetail)
            }
        }

        private fun updateSingleWidget(
            context: Context,
            manager: AppWidgetManager,
            widgetId: Int,
            statusTitle: String,
            statusDetail: String,
        ) {
            val app = context.applicationContext as? XtuNetGuardApp
            val monthBytes = app?.monthlyTraffic?.peekCurrent()?.monthTotalBytes ?: 0L
            val views = RemoteViews(context.packageName, R.layout.widget_status)

            val isOnline = statusTitle.contains("已连通")
            val isWarn = statusTitle.contains("待登录") || statusTitle.contains("登录") ||
                statusTitle.contains("冷却") || statusTitle.contains("连网") || statusTitle.contains("连接中")

            val compactTitle = when {
                isOnline -> "校园网已连通"
                statusTitle.contains("非湘大") -> "非湘大校园网"
                statusTitle.contains("未连接") -> "未连接 Wi-Fi"
                else -> statusTitle
            }
            views.setTextViewText(R.id.tvWidgetStatus, compactTitle)

            val subLine = if (isOnline && monthBytes > 0L) {
                "本月 ${LocalTrafficMonitor.formatBytes(monthBytes)} · 畅通"
            } else {
                statusDetail
            }
            views.setTextViewText(R.id.tvWidgetSub, subLine)

            val dotRes = when {
                isOnline -> R.drawable.bg_widget_dot_online
                isWarn -> R.drawable.bg_widget_dot_warn
                else -> R.drawable.bg_widget_dot_idle
            }
            views.setImageViewResource(R.id.ivWidgetDot, dotRes)
            views.setTextViewText(R.id.btnWidgetConnect, if (isOnline) "重新检测" else "一键连网")

            val openPi = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, openPi)

            val connectPi = PendingIntent.getBroadcast(
                context,
                1,
                Intent(context, StatusWidgetProvider::class.java).setAction(ACTION_WIDGET_CONNECT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.btnWidgetConnect, connectPi)

            manager.updateAppWidget(widgetId, views)
        }
    }
}
