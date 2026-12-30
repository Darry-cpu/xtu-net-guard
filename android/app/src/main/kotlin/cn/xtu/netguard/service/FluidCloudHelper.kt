package cn.xtu.netguard.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.ContextCompat
import cn.xtu.netguard.R

/**
 * Adapts XTU Net Guard notifications to OPPO Fluid Cloud (流体云) / ColorOS 16–17 Live Alerts
 * and standard Android 16+ Live Updates (API 36+).
 *
 * Uses safe API-gated reflection so the app compiles cleanly against compileSdk 35 while
 * natively triggering promoted ongoing capsules on Android 16 / 17+ devices, and gracefully
 * degrades to normal ongoing notifications on Android 8–15.
 */
object FluidCloudHelper {
    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"
    private const val ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS =
        "android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS"
    private const val FLAG_PROMOTED_ONGOING = 0x00040000

    private val setRequestPromotedMethod by lazy {
        runCatching {
            Notification.Builder::class.java.getMethod(
                "setRequestPromotedOngoing",
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    private val setShortCriticalTextMethod by lazy {
        runCatching {
            Notification.Builder::class.java.getMethod(
                "setShortCriticalText",
                CharSequence::class.java,
            )
        }.getOrNull()
    }

    private val canPostPromotedMethod by lazy {
        runCatching {
            NotificationManager::class.java.getMethod("canPostPromotedNotifications")
        }.getOrNull()
    }

    private val hasPromotableCharacteristicsMethod by lazy {
        runCatching {
            Notification::class.java.getMethod("hasPromotableCharacteristics")
        }.getOrNull()
    }

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 36

    fun getBrandFeatureName(): String {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        return when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> "小米超级岛"
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") -> "OPPO 流体云"
            else -> "实时活动胶囊"
        }
    }

    fun canPostPromotedNotifications(context: Context): Boolean {
        if (!isSupported()) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        val method = canPostPromotedMethod ?: return false
        return runCatching { (method.invoke(nm) as? Boolean) == true }.getOrDefault(false)
    }

    fun hasPromotableCharacteristics(notification: Notification): Boolean {
        if (!isSupported()) return false
        val method = hasPromotableCharacteristicsMethod ?: return false
        return runCatching { (method.invoke(notification) as? Boolean) == true }.getOrDefault(false)
    }

    fun isPromoted(notification: Notification): Boolean =
        (notification.flags and FLAG_PROMOTED_ONGOING) != 0

    fun openPromotionSettings(context: Context): Boolean {
        val candidates = buildList {
            if (isSupported()) {
                add(
                    Intent(ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
            add(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
        for (intent in candidates) {
            if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    @Volatile
    private var cachedBrandLargeIcon: Icon? = null

    fun getBrandLargeIcon(context: Context): Icon? {
        cachedBrandLargeIcon?.let { return it }
        return runCatching {
            val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher_round)
                ?: return@runCatching null
            val size = (context.resources.displayMetrics.density * 48f).toInt().coerceIn(96, 192)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            Icon.createWithBitmap(bmp).also { cachedBrandLargeIcon = it }
        }.getOrNull()
    }

    fun accentColorFor(state: GuardUiState): Int = when (state) {
        GuardUiState.ONLINE -> Color.parseColor("#10B981")
        GuardUiState.WORKING -> Color.parseColor("#2563EB")
        GuardUiState.PORTAL_REQUIRED, GuardUiState.COOLDOWN -> Color.parseColor("#F59E0B")
        GuardUiState.HARD_FUSE -> Color.parseColor("#EF4444")
        GuardUiState.OFFLINE, GuardUiState.EXTERNAL_WIFI, GuardUiState.IDLE -> Color.parseColor("#64748B")
    }

    /**
     * Compact status-bar capsule text (recommended <= 7 chars for Fluid Cloud / Live Updates).
     */
    fun buildChipText(state: GuardUiState, title: String): String {
        val waitMatch = WAIT_SECONDS_REGEX.find(title)
        if (state == GuardUiState.WORKING && waitMatch != null) {
            return "等待${waitMatch.groupValues[1]}s"
        }
        return when (state) {
            GuardUiState.ONLINE -> "已连通"
            GuardUiState.WORKING -> "连网中"
            GuardUiState.PORTAL_REQUIRED -> "待登录"
            GuardUiState.COOLDOWN -> "冷却中"
            GuardUiState.HARD_FUSE -> "需检查"
            GuardUiState.OFFLINE -> "未连网"
            GuardUiState.EXTERNAL_WIFI -> "非校网"
            GuardUiState.IDLE -> "待检测"
        }
    }

    /**
     * Decorates a native [Notification.Builder] for Android 16+ / ColorOS 16–17 Fluid Cloud.
     * Ensures strict compliance: NO RemoteViews, NO setColorized(true), NO group summary.
     */
    fun applyLiveUpdate(
        builder: Notification.Builder,
        chipText: String,
        expandedText: String,
    ) {
        val shortText = chipText.trim().take(7)
        val extras = Bundle().apply {
            putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            if (shortText.isNotEmpty()) {
                putCharSequence(EXTRA_SHORT_CRITICAL_TEXT, shortText)
            }
        }
        builder.addExtras(extras)
        builder.setStyle(Notification.BigTextStyle().bigText(expandedText))

        if (isSupported()) {
            runCatching { setRequestPromotedMethod?.invoke(builder, true) }
            if (shortText.isNotEmpty()) {
                runCatching { setShortCriticalTextMethod?.invoke(builder, shortText) }
            }
        }
    }

    /**
     * Attempts to extract a 0..100 progress value from the gateway handover countdown title.
     */
    fun parseHandoverProgress(state: GuardUiState, title: String): Int? {
        if (state != GuardUiState.WORKING) return null
        val match = WAIT_SECONDS_REGEX.find(title) ?: return null
        val sec = match.groupValues[1].toIntOrNull() ?: return null
        return ((sec * 100) / 32).coerceIn(5, 98)
    }

    private val WAIT_SECONDS_REGEX = Regex("\\((\\d+)s\\)")
}
