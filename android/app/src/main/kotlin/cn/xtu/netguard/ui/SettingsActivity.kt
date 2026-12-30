package cn.xtu.netguard.ui

import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import cn.xtu.netguard.R
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.model.HandoverMode
import cn.xtu.netguard.core.protocol.PortalAllowList
import cn.xtu.netguard.core.update.UpdateCheckResult
import cn.xtu.netguard.core.util.ConfigSyncCodec
import cn.xtu.netguard.core.util.SyncPayload
import cn.xtu.netguard.service.AppUpdateChecker
import cn.xtu.netguard.service.FluidCloudHelper
import cn.xtu.netguard.service.NetGuardService
import cn.xtu.netguard.service.StatusWidgetProvider
import kotlinx.coroutines.launch
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText

class SettingsActivity : AppCompatActivity() {
    private val app get() = application as XtuNetGuardApp

    private lateinit var etStudentId: TextInputEditText
    private lateinit var etPassword: TextInputEditText
    private lateinit var swScreenOnHeartbeat: MaterialSwitch
    private lateinit var swPersistentNotif: MaterialSwitch
    private lateinit var swFluidCloud: MaterialSwitch
    private lateinit var rowFluidCloudPermission: View
    private lateinit var tvFluidCloudStatus: TextView
    private lateinit var swHapticFeedback: MaterialSwitch
    private lateinit var swProtectLongestOnline: MaterialSwitch
    private lateinit var swAutoDisableMobileMab: MaterialSwitch
    private lateinit var swAutoCloseWifiOnSelfKick: MaterialSwitch

    private lateinit var panelAdvanced: View
    private lateinit var tvAdvancedArrow: TextView
    private lateinit var etServiceOverride: TextInputEditText
    private lateinit var tvAdvancedLogs: TextView
    private var isCheckingUpdate: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        etStudentId = findViewById(R.id.etStudentId)
        etPassword = findViewById(R.id.etPassword)
        swScreenOnHeartbeat = findViewById(R.id.swScreenOnHeartbeat)
        swPersistentNotif = findViewById(R.id.swPersistentNotif)
        swFluidCloud = findViewById(R.id.swFluidCloud)
        rowFluidCloudPermission = findViewById(R.id.rowFluidCloudPermission)
        tvFluidCloudStatus = findViewById(R.id.tvFluidCloudStatus)
        swHapticFeedback = findViewById(R.id.swHapticFeedback)
        swProtectLongestOnline = findViewById(R.id.swProtectLongestOnline)
        swAutoDisableMobileMab = findViewById(R.id.swAutoDisableMobileMab)
        swAutoCloseWifiOnSelfKick = findViewById(R.id.swAutoCloseWifiOnSelfKick)

        panelAdvanced = findViewById(R.id.panelAdvanced)
        tvAdvancedArrow = findViewById(R.id.tvAdvancedArrow)
        etServiceOverride = findViewById(R.id.etServiceOverride)
        tvAdvancedLogs = findViewById(R.id.tvAdvancedLogs)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            HapticHelper.tick(it)
            finish()
        }

        loadValues()
        bindActions()
    }

    override fun onResume() {
        super.onResume()
        refreshFluidCloudStatus()
        if (app.settings.persistentNotificationEnabled &&
            app.settings.fluidCloudEnabled &&
            FluidCloudHelper.canPostPromotedNotifications(this)
        ) {
            NetGuardService.refreshNotification(this)
        }
    }

    private fun refreshFluidCloudStatus() {
        val brandFeature = FluidCloudHelper.getBrandFeatureName()
        swFluidCloud.text = if (brandFeature == "实时活动胶囊") {
            "实时活动胶囊（流体云 / 超级岛）"
        } else {
            "$brandFeature · 实时活动胶囊"
        }
        if (!FluidCloudHelper.isSupported()) {
            rowFluidCloudPermission.visibility = View.GONE
            return
        }
        rowFluidCloudPermission.visibility = View.VISIBLE
        val granted = FluidCloudHelper.canPostPromotedNotifications(this)
        tvFluidCloudStatus.text = if (granted) {
            "系统$brandFeature / 实时活动已授权（点此管理）"
        } else {
            "未开启系统$brandFeature / 实时活动权限 · 点此去开启"
        }
    }

    private fun loadValues() {
        val creds = app.secureStore.loadCredentials()
        if (creds != null) {
            etStudentId.setText(creds.studentId)
            etPassword.setText(creds.password)
        }
        swScreenOnHeartbeat.isChecked = app.settings.screenOnHeartbeatEnabled
        swPersistentNotif.isChecked = app.settings.persistentNotificationEnabled
        swFluidCloud.isChecked = app.settings.fluidCloudEnabled
        swHapticFeedback.isChecked = app.settings.hapticFeedbackEnabled
        swProtectLongestOnline.isChecked = app.settings.protectLongestOnlineEnabled
        swAutoDisableMobileMab.isChecked = app.settings.autoDisableMobileMab
        swAutoCloseWifiOnSelfKick.isChecked = app.settings.autoCloseWifiAfterSelfKick
        etServiceOverride.setText(app.settings.serviceOverride)
        refreshFluidCloudStatus()
        refreshLogs()
    }

    private fun bindActions() {
        findViewById<MaterialButton>(R.id.btnSaveAccount).setOnClickListener {
            val user = etStudentId.text?.toString()?.trim().orEmpty()
            val pwd = etPassword.text?.toString().orEmpty()
            if (user.isBlank() || pwd.isEmpty()) {
                HapticHelper.reject(it)
                Toast.makeText(this, "请填写学号和密码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            HapticHelper.confirm(it)
            app.secureStore.saveCredentials(user, pwd)
            app.secureStore.clearSelfSessionCookies()
            app.settings.appendMaskedLog("已在设置页加密保存校园网账号", user, pwd)
            Toast.makeText(this, "账号已加密保存", Toast.LENGTH_SHORT).show()
            refreshLogs()
        }

        swScreenOnHeartbeat.setOnCheckedChangeListener { v, isChecked ->
            HapticHelper.toggle(v, isChecked)
            app.settings.screenOnHeartbeatEnabled = isChecked
        }

        swPersistentNotif.setOnCheckedChangeListener { v, isChecked ->
            HapticHelper.toggle(v, isChecked)
            if (isChecked) {
                val started = runCatching { NetGuardService.start(this); true }.getOrDefault(false)
                if (started) {
                    app.settings.persistentNotificationEnabled = true
                    Toast.makeText(this, "已开启通知栏常驻一键救网", Toast.LENGTH_SHORT).show()
                } else {
                    app.settings.persistentNotificationEnabled = false
                    swPersistentNotif.isChecked = false
                    HapticHelper.reject(v)
                    Toast.makeText(this, "系统暂不允许启动常驻前台服务，请先在应用详情开启自启动与通知权限", Toast.LENGTH_LONG).show()
                }
            } else {
                app.settings.persistentNotificationEnabled = false
                runCatching { NetGuardService.stop(this) }
            }
        }

        swFluidCloud.setOnCheckedChangeListener { v, isChecked ->
            HapticHelper.toggle(v, isChecked)
            app.settings.fluidCloudEnabled = isChecked
            val brandFeature = FluidCloudHelper.getBrandFeatureName()
            if (isChecked && FluidCloudHelper.isSupported() && !FluidCloudHelper.canPostPromotedNotifications(this)) {
                Toast.makeText(this, "请在系统通知设置中允许「$brandFeature / 实时活动」", Toast.LENGTH_LONG).show()
            }
            if (app.settings.persistentNotificationEnabled) {
                NetGuardService.refreshNotification(this)
            }
            refreshFluidCloudStatus()
        }

        rowFluidCloudPermission.setOnClickListener {
            HapticHelper.click(it)
            val brandFeature = FluidCloudHelper.getBrandFeatureName()
            if (!FluidCloudHelper.openPromotionSettings(this)) {
                Toast.makeText(this, "请在系统设置 -> 通知与状态栏 -> $brandFeature 中开启本应用", Toast.LENGTH_LONG).show()
            }
        }

        swHapticFeedback.setOnCheckedChangeListener { v, isChecked ->
            app.settings.hapticFeedbackEnabled = isChecked
            HapticHelper.enabled = isChecked
            if (isChecked) {
                HapticHelper.toggle(v, true)
            }
        }

        swProtectLongestOnline.setOnCheckedChangeListener { v, isChecked ->
            HapticHelper.toggle(v, isChecked)
            app.settings.protectLongestOnlineEnabled = isChecked
        }

        swAutoDisableMobileMab.setOnCheckedChangeListener { v, isChecked ->
            HapticHelper.toggle(v, isChecked)
            app.settings.autoDisableMobileMab = isChecked
        }

        swAutoCloseWifiOnSelfKick.setOnCheckedChangeListener { v, isChecked ->
            HapticHelper.toggle(v, isChecked)
            app.settings.autoCloseWifiAfterSelfKick = isChecked
        }

        findViewById<MaterialButton>(R.id.btnCopySyncCode).setOnClickListener {
            HapticHelper.confirm(it)
            val code = ConfigSyncCodec.encode(
                SyncPayload(
                    mode = app.settings.handoverMode,
                    protectedMacs = app.settings.getProtectedMacs(),
                    preemptibleRules = app.settings.getPreemptibleRules(),
                )
            )
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("XTU Net Guard Sync", code))
            Toast.makeText(this, "已复制同步口令（不含密码）", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btnImportSyncCode).setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            val payload = ConfigSyncCodec.decode(clipText)
            if (payload == null) {
                HapticHelper.reject(it)
                Toast.makeText(this, "剪贴板里没找到有效同步口令", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            HapticHelper.click(it)
            val modeLabel = if (payload.mode == HandoverMode.PERSONAL_SEAMLESS) "智能无感切换" else "安全确认模式"
            GlassDialogHelper.showConfirm(
                context = this,
                title = "导入多端配置？",
                message = "将同步切换模式为：$modeLabel",
                confirmText = "立即同步",
                cancelText = "取消",
                onConfirm = {
                    app.settings.handoverMode = payload.mode
                    app.settings.clearProtectedMacs()
                    payload.protectedMacs.forEach { mac -> app.settings.addProtectedMac(mac) }
                    app.settings.clearPreemptibleRules()
                    payload.preemptibleRules.forEach { rule ->
                        app.settings.addPreemptibleRule(rule.mac, rule.priority, rule.alias)
                    }
                    Toast.makeText(this, "多端配置同步成功", Toast.LENGTH_SHORT).show()
                },
            )
        }

        findViewById<View>(R.id.rowOpenSelfServiceWeb).setOnClickListener {
            HapticHelper.click(it)
            startActivity(
                Intent(this, PortalWebFallbackActivity::class.java)
                    .putExtra(PortalWebFallbackActivity.EXTRA_URL, PortalAllowList.SELF_SERVICE_URL)
            )
        }

        findViewById<View>(R.id.rowKeepAliveGuide).setOnClickListener {
            HapticHelper.click(it)
            startActivity(Intent(this, KeepAliveGuideActivity::class.java))
        }

        findViewById<View>(R.id.rowOnboardingGuide).setOnClickListener {
            HapticHelper.click(it)
            GlassDialogHelper.showOnboardingGuide(this) {
                app.settings.onboardingCompleted = true
            }
        }

        val tvVersionSub = findViewById<TextView>(R.id.tvAppVersionSub)
        val installedVer = AppUpdateChecker.getInstalledVersionName(this)
        tvVersionSub.text = "当前版本 v$installedVer · 点击检查新版本"
        findViewById<View>(R.id.rowCheckUpdate).setOnClickListener { rowView ->
            if (isCheckingUpdate) return@setOnClickListener
            isCheckingUpdate = true
            HapticHelper.click(rowView)
            tvVersionSub.text = "正在检查最新版本..."
            lifecycleScope.launch {
                try {
                    when (val res = AppUpdateChecker.checkLatestRelease(this@SettingsActivity)) {
                        is UpdateCheckResult.UpdateAvailable -> {
                            HapticHelper.confirm(rowView)
                            app.settings.lastUpdateCheckMs = System.currentTimeMillis()
                            tvVersionSub.text = "发现新版本 ${res.release.tagName}（当前 v$installedVer）"
                            GlassDialogHelper.showUpdateAvailable(
                                context = this@SettingsActivity,
                                scope = lifecycleScope,
                                currentVersion = installedVer,
                                release = res.release,
                                onIgnoreVersion = { app.settings.ignoredUpdateTag = res.release.tagName },
                            )
                        }
                        is UpdateCheckResult.UpToDate -> {
                            HapticHelper.tick(rowView)
                            app.settings.lastUpdateCheckMs = System.currentTimeMillis()
                            tvVersionSub.text = "当前已是最新版本 (v$installedVer)"
                            Toast.makeText(this@SettingsActivity, "当前已是最新版本 (v$installedVer)", Toast.LENGTH_SHORT).show()
                        }
                        is UpdateCheckResult.Error -> {
                            HapticHelper.reject(rowView)
                            tvVersionSub.text = "当前版本 v$installedVer · 点击重试检查更新"
                            Toast.makeText(this@SettingsActivity, res.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                } finally {
                    isCheckingUpdate = false
                }
            }
        }

        findViewById<MaterialButton>(R.id.btnPinWidget).setOnClickListener {
            HapticHelper.primaryAction(it)
            val awm = AppWidgetManager.getInstance(this)
            val provider = ComponentName(this, StatusWidgetProvider::class.java)
            if (awm.isRequestPinAppWidgetSupported) {
                val ok = runCatching { awm.requestPinAppWidget(provider, null, null) }.getOrDefault(false)
                if (ok) {
                    Toast.makeText(this, "已呼出桌面小部件添加确认弹窗", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "请长按桌面空白处 -> 添加小部件 -> 找到 XTU Net Guard", Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(this, "当前桌面请长按空白处 -> 添加小部件 -> 找到 XTU Net Guard", Toast.LENGTH_LONG).show()
            }
        }

        findViewById<View>(R.id.rowToggleAdvanced).setOnClickListener {
            HapticHelper.tick(it)
            val expand = panelAdvanced.visibility != View.VISIBLE
            panelAdvanced.visibility = if (expand) View.VISIBLE else View.GONE
            tvAdvancedArrow.text = if (expand) "收起 ▴" else "展开 ▾"
            if (expand) refreshLogs()
        }

        findViewById<MaterialButton>(R.id.btnSaveAdvanced).setOnClickListener {
            HapticHelper.confirm(it)
            app.settings.serviceOverride = etServiceOverride.text?.toString().orEmpty()
            Toast.makeText(this, "高级选项已保存", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btnCopyDiag).setOnClickListener {
            HapticHelper.confirm(it)
            val creds = app.secureStore.loadCredentials()
            val bundle = app.settings.buildDiagnosticBundle(creds?.studentId)
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("XTU Net Guard Diagnostics", bundle))
            Toast.makeText(this, "已复制脱敏诊断报告", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshLogs() {
        val logs = app.settings.getLogs()
        tvAdvancedLogs.text = if (logs.isEmpty()) "暂无运行日志" else logs.asReversed().joinToString("\n")
    }
}
