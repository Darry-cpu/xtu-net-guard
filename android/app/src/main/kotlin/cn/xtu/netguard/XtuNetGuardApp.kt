package cn.xtu.netguard

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import cn.xtu.netguard.net.NetworkBinder
import cn.xtu.netguard.service.GuardCoordinator
import cn.xtu.netguard.storage.MonthlyTrafficStore
import cn.xtu.netguard.storage.SecureStore
import cn.xtu.netguard.storage.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class XtuNetGuardApp : Application() {
    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var secureStore: SecureStore
        private set
    lateinit var settings: SettingsRepository
        private set
    lateinit var monthlyTraffic: MonthlyTrafficStore
        private set
    lateinit var networkBinder: NetworkBinder
        private set
    lateinit var coordinator: GuardCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        secureStore = SecureStore(this)
        settings = SettingsRepository(this)
        cn.xtu.netguard.ui.HapticHelper.enabled = settings.hapticFeedbackEnabled
        monthlyTraffic = MonthlyTrafficStore(this)
        networkBinder = NetworkBinder(this)
        coordinator = GuardCoordinator(this, secureStore, settings, monthlyTraffic, networkBinder)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            "校园网常驻状态",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示校园网状态与一键重连快捷操作"
            setShowBadge(false)
        }
        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS,
            "校园网异常与切换提醒",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "密码错误熔断、多设备冷却或需手动选择设备时提醒"
        }
        nm.createNotificationChannel(statusChannel)
        nm.createNotificationChannel(alertChannel)
    }

    companion object {
        const val CHANNEL_STATUS = "xtu_status"
        const val CHANNEL_ALERTS = "xtu_alerts"
    }
}
