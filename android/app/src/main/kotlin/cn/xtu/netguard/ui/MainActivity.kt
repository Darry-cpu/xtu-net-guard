package cn.xtu.netguard.ui

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import cn.xtu.netguard.R
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.model.CasCaptchaChallenge
import cn.xtu.netguard.core.model.HandoverMode
import cn.xtu.netguard.core.model.HandoverTrigger
import cn.xtu.netguard.core.model.OnlineDevice
import cn.xtu.netguard.core.protocol.SelfServiceResult
import cn.xtu.netguard.core.update.UpdateCheckResult
import cn.xtu.netguard.core.util.MacNormalizer
import cn.xtu.netguard.net.LocalTrafficMonitor
import cn.xtu.netguard.net.SystemWifiStatsReader
import cn.xtu.netguard.net.WifiControlHelper
import cn.xtu.netguard.net.WifiDisableOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import cn.xtu.netguard.service.AppUpdateChecker
import cn.xtu.netguard.service.GuardSnapshot
import cn.xtu.netguard.service.GuardUiState
import cn.xtu.netguard.service.NetGuardService
import cn.xtu.netguard.storage.MonthlyTrafficSnapshot
import cn.xtu.netguard.storage.MonthlyTrafficStore
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class MainActivity : AppCompatActivity() {
    private val app get() = application as XtuNetGuardApp

    // ViewPager2 & Floating Liquid-Glass Dock
    private lateinit var viewPagerMain: ViewPager2
    private lateinit var homePageView: View
    private lateinit var devicesPageView: View
    private lateinit var dockIndicator: View
    private lateinit var dockTabHome: View
    private lateinit var dockTabDevices: View
    private lateinit var ivDockHome: ImageView
    private lateinit var tvDockHome: TextView
    private lateinit var ivDockDevices: ImageView
    private lateinit var tvDockDevices: TextView

    private val argbEvaluator = ArgbEvaluator()
    private var dockActiveColor: Int = 0
    private var dockIdleColor: Int = 0
    private var currentTab: Int = TAB_HOME
    private var pagerReadyForHaptics: Boolean = false

    // Home Tab Views
    private lateinit var orbContainer: View
    private lateinit var tvHeroTitle: TextView
    private lateinit var tvHeroSubtitle: TextView
    private lateinit var tvHeroPill: TextView
    private lateinit var btnPrimaryConnect: MaterialButton

    private lateinit var cardQuickSetup: View
    private lateinit var etQuickUser: TextInputEditText
    private lateinit var etQuickPass: TextInputEditText

    private lateinit var tvBentoMode: TextView
    private lateinit var tvBentoProtected: TextView
    private lateinit var tvBentoHeartbeat: TextView

    private lateinit var tvTrafficMonth: TextView
    private lateinit var tvLiveSpeed: TextView
    private lateinit var tvTrafficMain: TextView
    private lateinit var tvTrafficSub: TextView

    // Multi-Device Tab Views
    private lateinit var tvOnlineSummary: TextView
    private lateinit var containerOnlineDevices: LinearLayout
    private lateinit var cardModeSeamless: MaterialCardView
    private lateinit var cardModeStrict: MaterialCardView
    private lateinit var tvBadgeSeamless: TextView
    private lateinit var tvBadgeStrict: TextView

    private var pulseAnimator: ObjectAnimator? = null
    private var foregroundProbeJob: Job? = null
    private var trafficTickerJob: Job? = null
    private var kickCountdownJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        dockActiveColor = ContextCompat.getColor(this, R.color.xtu_primary)
        dockIdleColor = ContextCompat.getColor(this, R.color.xtu_text_secondary)

        initPagerAndViews()
        bindActions()
        observeCoordinator()
        requestNotificationPermissionIfNeeded()

        val initialTab = savedInstanceState?.getInt(KEY_CURRENT_TAB)
            ?: intent?.getIntExtra(EXTRA_OPEN_TAB, TAB_HOME)
            ?: TAB_HOME
        currentTab = initialTab
        viewPagerMain.setCurrentItem(initialTab, false)
        dockIndicator.post {
            applyDockVisualProgress(initialTab.toFloat())
            pagerReadyForHaptics = true
        }

        // Gently welcome brand-new users with the 3-step Liquid-Glass walkthrough once
        if (!app.settings.onboardingCompleted) {
            dockIndicator.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    GlassDialogHelper.showOnboardingGuide(this) {
                        app.settings.onboardingCompleted = true
                        runStartupUpdateCheck()
                    }
                }
            }, 350L)
        } else {
            runStartupUpdateCheck()
        }
    }

    private fun runStartupUpdateCheck() {
        if (!AppUpdateChecker.shouldRunStartupCheck()) return
        lifecycleScope.launch {
            delay(1_000L)
            val res = AppUpdateChecker.checkLatestRelease(this@MainActivity)
            if (res is UpdateCheckResult.UpdateAvailable) {
                app.settings.lastUpdateCheckMs = System.currentTimeMillis()
                if (res.release.tagName != app.settings.ignoredUpdateTag && !isFinishing && !isDestroyed) {
                    GlassDialogHelper.showUpdateAvailable(
                        context = this@MainActivity,
                        scope = lifecycleScope,
                        currentVersion = AppUpdateChecker.getInstalledVersionName(this@MainActivity),
                        release = res.release,
                        onIgnoreVersion = { app.settings.ignoredUpdateTag = res.release.tagName },
                    )
                }
            } else if (res is UpdateCheckResult.UpToDate) {
                app.settings.lastUpdateCheckMs = System.currentTimeMillis()
            } else if (res is UpdateCheckResult.Error) {
                AppUpdateChecker.resetStartupCheckThrottle()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val requested = intent.getIntExtra(EXTRA_OPEN_TAB, -1)
        if (requested == TAB_HOME || requested == TAB_DEVICES) {
            viewPagerMain.setCurrentItem(requested, true)
        }
    }

    override fun onResume() {
        super.onResume()
        NetGuardService.ensureRunningIfEnabled(this, app.settings.persistentNotificationEnabled)
        refreshDashboardMeta()
        renderDeviceModeState()
        startForegroundLiveCheck()
        startTrafficTicker()
        if (currentTab == TAB_DEVICES) {
            refreshOnlineDevices()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_CURRENT_TAB, currentTab)
    }

    override fun onPause() {
        val state = app.coordinator.snapshot.value.uiState
        if (state == GuardUiState.ONLINE) {
            app.applicationScope.launch(Dispatchers.IO) {
                val vpn = app.networkBinder.findActiveWifi()?.vpnActive == true
                runCatching { app.monthlyTraffic.sampleForState(state, isVpnActive = vpn) }
            }
        }
        foregroundProbeJob?.cancel()
        foregroundProbeJob = null
        trafficTickerJob?.cancel()
        trafficTickerJob = null
        super.onPause()
    }

    override fun onDestroy() {
        stopOrbPulse()
        kickCountdownJob?.cancel()
        super.onDestroy()
    }

    private fun initPagerAndViews() {
        viewPagerMain = findViewById(R.id.viewPagerMain)
        dockIndicator = findViewById(R.id.dockIndicator)
        dockTabHome = findViewById(R.id.dockTabHome)
        dockTabDevices = findViewById(R.id.dockTabDevices)
        ivDockHome = findViewById(R.id.ivDockHome)
        tvDockHome = findViewById(R.id.tvDockHome)
        ivDockDevices = findViewById(R.id.ivDockDevices)
        tvDockDevices = findViewById(R.id.tvDockDevices)

        val inflater = LayoutInflater.from(this)
        homePageView = inflater.inflate(R.layout.page_tab_home, viewPagerMain, false)
        devicesPageView = inflater.inflate(R.layout.page_tab_devices, viewPagerMain, false)

        viewPagerMain.adapter = StaticTwoPageAdapter(listOf(homePageView, devicesPageView))
        viewPagerMain.offscreenPageLimit = 1

        // Silky BiliPai/iOS depth-scale + soft fade horizontal page transition
        viewPagerMain.setPageTransformer { page, position ->
            val absPos = abs(position).coerceIn(0f, 1f)
            page.alpha = 1f - absPos * 0.22f
            val scale = 1f - absPos * 0.035f
            page.scaleX = scale
            page.scaleY = scale
        }

        // Frame-by-frame synchronized liquid pill glide + elastic stretch + color morph!
        viewPagerMain.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
                val progress = (position + positionOffset).coerceIn(0f, 1f)
                applyDockVisualProgress(progress)
            }

            override fun onPageSelected(position: Int) {
                val changed = position != currentTab
                currentTab = position
                if (pagerReadyForHaptics && changed) {
                    HapticHelper.tick(dockIndicator)
                }
                if (position == TAB_DEVICES) {
                    renderDeviceModeState()
                    refreshOnlineDevices()
                } else {
                    refreshDashboardMeta()
                }
            }
        })

        // Bind Home Page Views
        orbContainer = homePageView.findViewById(R.id.orbContainer)
        tvHeroTitle = homePageView.findViewById(R.id.tvHeroTitle)
        tvHeroSubtitle = homePageView.findViewById(R.id.tvHeroSubtitle)
        tvHeroPill = homePageView.findViewById(R.id.tvHeroPill)
        btnPrimaryConnect = homePageView.findViewById(R.id.btnPrimaryConnect)

        cardQuickSetup = homePageView.findViewById(R.id.cardQuickSetup)
        etQuickUser = homePageView.findViewById(R.id.etQuickUser)
        etQuickPass = homePageView.findViewById(R.id.etQuickPass)

        tvBentoMode = homePageView.findViewById(R.id.tvBentoMode)
        tvBentoProtected = homePageView.findViewById(R.id.tvBentoProtected)
        tvBentoHeartbeat = homePageView.findViewById(R.id.tvBentoHeartbeat)

        tvTrafficMonth = homePageView.findViewById(R.id.tvTrafficMonth)
        tvLiveSpeed = homePageView.findViewById(R.id.tvLiveSpeed)
        tvTrafficMain = homePageView.findViewById(R.id.tvTrafficMain)
        tvTrafficSub = homePageView.findViewById(R.id.tvTrafficSub)

        // Bind Multi-Device Page Views
        tvOnlineSummary = devicesPageView.findViewById(R.id.tvOnlineSummary)
        containerOnlineDevices = devicesPageView.findViewById(R.id.containerOnlineDevices)
        cardModeSeamless = devicesPageView.findViewById(R.id.cardModeSeamless)
        cardModeStrict = devicesPageView.findViewById(R.id.cardModeStrict)
        tvBadgeSeamless = devicesPageView.findViewById(R.id.tvBadgeSeamless)
        tvBadgeStrict = devicesPageView.findViewById(R.id.tvBadgeStrict)
    }

    private fun applyDockVisualProgress(progress: Float) {
        val travel = (dockTabDevices.x - dockTabHome.x).takeIf { abs(it) > 1f }
            ?: (resources.displayMetrics.density * 134f)
        dockIndicator.translationX = travel * progress

        // Subtle liquid-glass elastic squash & stretch while gliding mid-flight
        val wave = sin(progress * PI).toFloat()
        dockIndicator.scaleX = 1f + wave * 0.085f
        dockIndicator.scaleY = 1f - wave * 0.055f

        val homeColor = argbEvaluator.evaluate(progress, dockActiveColor, dockIdleColor) as Int
        val devicesColor = argbEvaluator.evaluate(progress, dockIdleColor, dockActiveColor) as Int

        tvDockHome.setTextColor(homeColor)
        ImageViewCompat.setImageTintList(ivDockHome, ColorStateList.valueOf(homeColor))

        tvDockDevices.setTextColor(devicesColor)
        ImageViewCompat.setImageTintList(ivDockDevices, ColorStateList.valueOf(devicesColor))
    }

    private fun animateDockTapBounce(target: View) {
        target.animate().cancel()
        target.scaleX = 0.94f
        target.scaleY = 0.94f
        target.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .start()
    }

    private fun bindActions() {
        findViewById<ImageButton>(R.id.btnNavHelp).setOnClickListener {
            HapticHelper.tick(it)
            GlassDialogHelper.showOnboardingGuide(this) {
                app.settings.onboardingCompleted = true
            }
        }
        findViewById<ImageButton>(R.id.btnNavSettings).setOnClickListener {
            HapticHelper.tick(it)
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        homePageView.findViewById<View?>(R.id.cardQuickGuide)?.setOnClickListener {
            HapticHelper.click(it)
            GlassDialogHelper.showOnboardingGuide(this) {
                app.settings.onboardingCompleted = true
            }
        }
        devicesPageView.findViewById<View?>(R.id.cardDevicesQuickGuide)?.setOnClickListener {
            HapticHelper.click(it)
            GlassDialogHelper.showOnboardingGuide(this) {
                app.settings.onboardingCompleted = true
            }
        }

        // Floating Dock Navigation
        dockTabHome.setOnClickListener {
            animateDockTapBounce(dockTabHome)
            if (currentTab == TAB_HOME) HapticHelper.tick(it)
            viewPagerMain.setCurrentItem(TAB_HOME, true)
        }
        dockTabDevices.setOnClickListener {
            animateDockTapBounce(dockTabDevices)
            if (currentTab == TAB_DEVICES) HapticHelper.tick(it)
            viewPagerMain.setCurrentItem(TAB_DEVICES, true)
        }

        // Home Bento & Traffic Actions
        homePageView.findViewById<View>(R.id.cardBentoDevices).setOnClickListener {
            HapticHelper.click(it)
            viewPagerMain.setCurrentItem(TAB_DEVICES, true)
        }
        homePageView.findViewById<View>(R.id.cardBentoKeepAlive).setOnClickListener {
            HapticHelper.click(it)
            startActivity(Intent(this, KeepAliveGuideActivity::class.java))
        }
        homePageView.findViewById<View>(R.id.cardTrafficMonitor).setOnClickListener {
            HapticHelper.click(it)
            if (!SystemWifiStatsReader.hasUsageStatsPermission(this)) {
                GlassDialogHelper.showConfirm(
                    context = this,
                    title = "开启系统精准流量统计？",
                    message = "开启「使用情况访问权限」后，即使关闭本 App 或重启手机，也能直接读取系统底层 Wi-Fi 统计，精准对齐系统设置且绝不重复计算流量。\n\n仅用于读取本月 Wi-Fi 统计，无需任何定位权限。",
                    confirmText = "去开启",
                    cancelText = "暂不",
                    onConfirm = {
                        if (!SystemWifiStatsReader.openUsageAccessSettings(this)) {
                            Toast.makeText(this, "请在系统设置中搜索「使用情况访问权限」并允许本应用", Toast.LENGTH_LONG).show()
                        }
                    },
                )
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val state = app.coordinator.snapshot.value.uiState
                val vpn = app.networkBinder.findActiveWifi()?.vpnActive == true
                val snap = withContext(Dispatchers.IO) {
                    app.monthlyTraffic.sampleForState(state, isVpnActive = vpn, forceSystemRefresh = true)
                }
                renderMonthlyTraffic(snap, state == GuardUiState.ONLINE)
                Toast.makeText(
                    this@MainActivity,
                    "${MonthlyTrafficStore.formatMonthLabel(snap.monthKey)}系统精准统计：${LocalTrafficMonitor.formatBytes(snap.monthTotalBytes)}（下载 ${LocalTrafficMonitor.formatBytes(snap.monthRxBytes)} · 上传 ${LocalTrafficMonitor.formatBytes(snap.monthTxBytes)}）",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        btnPrimaryConnect.setOnClickListener {
            if (!app.secureStore.hasSavedCredentials) {
                HapticHelper.reject(it)
                cardQuickSetup.visibility = View.VISIBLE
                etQuickUser.requestFocus()
                Toast.makeText(this, "请先在下方填写学号和密码，只需填一次", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            HapticHelper.primaryAction(it)
            runManualConnect()
        }

        homePageView.findViewById<MaterialButton>(R.id.btnQuickSaveAndConnect).setOnClickListener {
            val user = etQuickUser.text?.toString()?.trim().orEmpty()
            val pwd = etQuickPass.text?.toString().orEmpty()
            if (user.isBlank() || pwd.isEmpty()) {
                HapticHelper.reject(it)
                Toast.makeText(this, "请完整填写学号和密码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            HapticHelper.primaryAction(it)
            app.secureStore.saveCredentials(user, pwd)
            app.settings.appendMaskedLog("首次引导完成：已硬件加密保存账号", user, pwd)
            cardQuickSetup.visibility = View.GONE
            Toast.makeText(this, "账号已加密保存，正在连网...", Toast.LENGTH_SHORT).show()
            runManualConnect()
        }

        // Multi-Device Tab Actions
        devicesPageView.findViewById<MaterialButton>(R.id.btnRefreshOnline).setOnClickListener {
            HapticHelper.click(it)
            refreshOnlineDevices()
        }

        cardModeSeamless.setOnClickListener {
            if (app.settings.handoverMode == HandoverMode.PERSONAL_SEAMLESS) {
                HapticHelper.tick(it)
                return@setOnClickListener
            }
            HapticHelper.click(it)
            GlassDialogHelper.showConfirm(
                context = this,
                title = "开启“智能无感切换”？",
                message = "牢牢保护已锁定会话与主力电脑，满 2 台时自动静默下线另一台非保护的手机/平板。\n请确认该校园网账号仅由你本人使用。",
                confirmText = "确认开启",
                cancelText = "先不用",
                onConfirm = {
                    app.settings.handoverMode = HandoverMode.PERSONAL_SEAMLESS
                    app.settings.appendMaskedLog("已切换为智能无感切换模式")
                    renderDeviceModeState()
                    refreshDashboardMeta()
                },
            )
        }

        cardModeStrict.setOnClickListener {
            if (app.settings.handoverMode == HandoverMode.STRICT) {
                HapticHelper.tick(it)
            } else {
                HapticHelper.toggle(it, true)
            }
            app.settings.handoverMode = HandoverMode.STRICT
            app.settings.appendMaskedLog("已切换为安全确认模式")
            renderDeviceModeState()
            refreshDashboardMeta()
        }

        devicesPageView.findViewById<View>(R.id.cardMoreDeviceSettings).setOnClickListener {
            HapticHelper.click(it)
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun startTrafficTicker() {
        trafficTickerJob?.cancel()
        renderMonthlyTraffic(
            app.monthlyTraffic.peekCurrent(),
            isCampusOnline = app.coordinator.snapshot.value.uiState == GuardUiState.ONLINE,
        )
        trafficTickerJob = lifecycleScope.launch {
            var firstTick = true
            while (isActive) {
                val state = app.coordinator.snapshot.value.uiState
                val vpn = app.networkBinder.findActiveWifi()?.vpnActive == true
                val snap = withContext(Dispatchers.IO) {
                    app.monthlyTraffic.sampleForState(
                        uiState = state,
                        isVpnActive = vpn,
                        forceSystemRefresh = firstTick,
                    )
                }
                firstTick = false
                renderMonthlyTraffic(snap, state == GuardUiState.ONLINE)
                delay(2_000L)
            }
        }
    }

    private fun renderMonthlyTraffic(
        snap: MonthlyTrafficSnapshot,
        isCampusOnline: Boolean,
    ) {
        tvTrafficMonth.text = MonthlyTrafficStore.formatMonthLabel(snap.monthKey)
        tvLiveSpeed.text = if (isCampusOnline) {
            "↓ ${LocalTrafficMonitor.formatSpeed(snap.rxBytesPerSec)}  ↑ ${LocalTrafficMonitor.formatSpeed(snap.txBytesPerSec)}"
        } else {
            "待连校园网"
        }
        tvTrafficMain.text = LocalTrafficMonitor.formatBytes(snap.monthTotalBytes)
        val tail = snap.sourceLabel.ifBlank {
            if (isCampusOnline) "实时统计中" else "断网重连自动续计"
        }
        tvTrafficSub.text = "下载 ${LocalTrafficMonitor.formatBytes(snap.monthRxBytes)} · 上传 ${LocalTrafficMonitor.formatBytes(snap.monthTxBytes)} · $tail"
    }

    private fun startForegroundLiveCheck() {
        foregroundProbeJob?.cancel()
        foregroundProbeJob = lifecycleScope.launch {
            delay(300L)
            while (isActive) {
                app.coordinator.probeOnly()
                delay(15_000L)
            }
        }
    }

    private fun runManualConnect(
        captchaCode: String = "",
        pendingChallenge: CasCaptchaChallenge? = null,
    ) {
        foregroundProbeJob?.cancel()
        lifecycleScope.launch {
            val (snap, challenge) = app.coordinator.connect(
                trigger = HandoverTrigger.USER_MANUAL,
                captchaCode = captchaCode,
                pendingChallenge = pendingChallenge,
            )
            if (challenge != null) {
                GlassDialogHelper.showCaptcha(
                    context = this@MainActivity,
                    challenge = challenge,
                    onSubmit = { code -> runManualConnect(code, challenge) },
                )
            } else if (snap.manualSelectDevices.isNotEmpty()) {
                GlassDialogHelper.showManualDevicePicker(
                    context = this@MainActivity,
                    devices = snap.manualSelectDevices,
                    protectedSessionKeys = app.settings.getProtectedSessionKeys(),
                    protectedIps = app.settings.getProtectedIps(),
                    protectedMacs = app.settings.getProtectedMacs(),
                    onPickDevice = { picked ->
                        foregroundProbeJob?.cancel()
                        lifecycleScope.launch {
                            app.coordinator.kickDeviceAndConnect(picked)
                            startForegroundLiveCheck()
                        }
                    },
                    onCancel = {
                        Toast.makeText(this@MainActivity, "已取消连网，当前在线设备未受影响", Toast.LENGTH_SHORT).show()
                    },
                )
            } else if (!snap.suggestWebFallbackUrl.isNullOrBlank()) {
                HapticHelper.reject(btnPrimaryConnect)
                Toast.makeText(this@MainActivity, "可左滑或点击底部“多设备”手动处理", Toast.LENGTH_LONG).show()
            } else if (snap.uiState == GuardUiState.ONLINE) {
                HapticHelper.confirm(btnPrimaryConnect)
            } else if (snap.uiState == GuardUiState.HARD_FUSE) {
                HapticHelper.reject(btnPrimaryConnect)
            }
            startForegroundLiveCheck()
        }
    }

    private fun observeCoordinator() {
        lifecycleScope.launch {
            app.coordinator.snapshot.collect { snap ->
                renderSnapshot(snap)
                val isOnline = snap.uiState == GuardUiState.ONLINE
                renderMonthlyTraffic(app.monthlyTraffic.peekCurrent(), isOnline)
            }
        }
        lifecycleScope.launch {
            app.coordinator.onlineDevices.collect { list ->
                if (list.isNotEmpty() && kickCountdownJob?.isActive != true) {
                    renderOnlineDevices(list)
                }
            }
        }
    }

    private fun refreshOnlineDevices(captchaCode: String = "", pending: CasCaptchaChallenge? = null) {
        tvOnlineSummary.text = "正在查询在线设备..."
        lifecycleScope.launch {
            when (val res = app.coordinator.fetchOnlineDevicesNative(captchaCode, pending)) {
                is SelfServiceResult.Success -> {
                    renderOnlineDevices(res.data)
                    renderDeviceModeState()
                    refreshDashboardMeta()
                }
                is SelfServiceResult.CaptchaRequired -> {
                    tvOnlineSummary.text = "需要输入一次安全验证码"
                    GlassDialogHelper.showCaptcha(
                        context = this@MainActivity,
                        challenge = res.challenge,
                        onSubmit = { code -> refreshOnlineDevices(code, res.challenge) },
                        onCancel = { tvOnlineSummary.text = "已取消验证（点“刷新”重试）" },
                    )
                }
                is SelfServiceResult.CredentialRejected -> {
                    tvOnlineSummary.text = "账号或密码不对，请点右上角设置核对"
                    Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_LONG).show()
                }
                is SelfServiceResult.Failure -> {
                    tvOnlineSummary.text = res.message
                }
            }
        }
    }

    private fun renderOnlineDevices(devices: List<OnlineDevice>) {
        containerOnlineDevices.removeAllViews()
        tvOnlineSummary.text = "当前在线 ${devices.size} 台（上限 2 台）"
        if (devices.isEmpty()) {
            val empty = TextView(this).apply {
                text = "当前账号下没有在线设备"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.xtu_text_muted))
                textSize = 12f
                setPadding(0, 16, 0, 4)
            }
            containerOnlineDevices.addView(empty)
            return
        }

        val protectedMacs = app.settings.getProtectedMacs()
        val protectedUuids = app.settings.getProtectedSessionKeys()
        val protectedIps = app.settings.getProtectedIps()
        val inflater = LayoutInflater.from(this)
        for (dev in devices) {
            val row = inflater.inflate(R.layout.item_online_device, containerOnlineDevices, false)
            val isProtected = dev.isServerTaggedProtected ||
                (dev.sessionKey.isNotBlank() && dev.sessionKey in protectedUuids) ||
                (dev.ip.isNotBlank() && dev.ip in protectedIps) ||
                (dev.mac in protectedMacs)

            val displayName = dev.deviceName
                .removePrefix(OnlineDevice.PROTECTED_NAME_PREFIX)
                .removePrefix(OnlineDevice.MOBILE_NAME_PREFIX)
                .trim()
                .ifBlank { dev.terminalType.ifBlank { "在线终端" } }
            row.findViewById<TextView>(R.id.tvDevTitle).text = displayName

            val badge = row.findViewById<TextView>(R.id.tvDevBadge)
            val tags = buildList {
                if (dev.isCurrentDevice) add("本机")
                if (isProtected) add("已锁定保护")
                else if (dev.isServerTaggedMobile) add("移动端")
            }
            if (tags.isNotEmpty()) {
                badge.visibility = View.VISIBLE
                badge.text = tags.joinToString(" · ")
                badge.setTextColor(
                    ContextCompat.getColor(
                        this,
                        when {
                            isProtected -> R.color.xtu_primary
                            dev.isCurrentDevice -> R.color.xtu_status_online
                            else -> R.color.xtu_gold
                        }
                    )
                )
            }

            val metaParts = buildList {
                if (dev.ip.isNotBlank()) add("IP ${dev.ip}")
                if (dev.onlineDuration.isNotBlank()) add("在线 ${dev.onlineDuration}")
                add(MacNormalizer.formatColon(dev.mac))
            }
            row.findViewById<TextView>(R.id.tvDevMeta).text = metaParts.joinToString("  ·  ")

            val rowMab = row.findViewById<View>(R.id.rowMabWarning)
            if (dev.bindNoSense && dev.noSenseUuid.isNotBlank()) {
                rowMab.visibility = View.VISIBLE
                val tvMabHint = row.findViewById<TextView>(R.id.tvMabHint)
                tvMabHint.text = if (isProtected) {
                    "已开网关无感(MAB) · 主力电脑可保留"
                } else {
                    "已开网关无感(MAB)：连 Wi-Fi 会绕过本 App 挤掉电脑"
                }
                row.findViewById<MaterialButton>(R.id.btnDisableMab).setOnClickListener {
                    HapticHelper.click(it)
                    GlassDialogHelper.showConfirm(
                        context = this,
                        title = "关闭网关无感认证 (MAB)？",
                        message = "设备：$displayName\n关闭后，该设备连上 XTU-STUDENT 时不再由学校网关偷偷直接挤掉电脑，而是交由本 App 按模式安全处理。",
                        confirmText = "确认关闭",
                        cancelText = "先保留",
                        onConfirm = {
                            lifecycleScope.launch {
                                tvOnlineSummary.text = "正在关闭 $displayName 的无感认证..."
                                when (val u = app.coordinator.unbindNoSenseNative(dev)) {
                                    is SelfServiceResult.Success -> {
                                        HapticHelper.confirm(containerOnlineDevices)
                                        renderOnlineDevices(u.data)
                                        Toast.makeText(this@MainActivity, "已关闭无感认证，以后连网将走保护流程", Toast.LENGTH_LONG).show()
                                    }
                                    is SelfServiceResult.Failure -> {
                                        HapticHelper.reject(containerOnlineDevices)
                                        Toast.makeText(this@MainActivity, u.message, Toast.LENGTH_LONG).show()
                                        refreshOnlineDevices()
                                    }
                                    else -> refreshOnlineDevices()
                                }
                            }
                        },
                    )
                }
            } else {
                rowMab.visibility = View.GONE
            }

            val btnProtect = row.findViewById<MaterialButton>(R.id.btnDevProtect)
            btnProtect.text = if (isProtected) "取消锁定" else "锁定保护此会话"
            btnProtect.setOnClickListener {
                HapticHelper.primaryAction(it)
                lifecycleScope.launch {
                    val synced = app.coordinator.toggleProtectDeviceNative(dev, !isProtected)
                    HapticHelper.confirm(containerOnlineDevices)
                    val tip = if (!isProtected) {
                        if (synced) "已按实时会话锁定保护（并同步到校园网账号）" else "已按实时会话锁定保护（不依赖 MAC）"
                    } else {
                        "已取消锁定保护"
                    }
                    Toast.makeText(this@MainActivity, tip, Toast.LENGTH_SHORT).show()
                    refreshOnlineDevices()
                }
            }

            val btnKick = row.findViewById<MaterialButton>(R.id.btnDevKick)
            btnKick.text = if (dev.isCurrentDevice) "本机下线" else "下线"
            btnKick.setOnClickListener {
                HapticHelper.reject(it)
                val extraHint = if (dev.isCurrentDevice && app.settings.autoCloseWifiAfterSelfKick) {
                    "\n下线后将自动关闭 Wi-Fi（或弹出系统快捷开关）并暂停自动回连。"
                } else {
                    "\n注意：湘大校园网网关同步较慢，提交后约需等待 30 秒才会彻底断开生效。"
                }
                GlassDialogHelper.showConfirm(
                    context = this,
                    title = if (dev.isCurrentDevice) "下线本机并关闭 Wi-Fi？" else "下线这台设备？",
                    message = "设备：$displayName\nIP：${dev.ip.ifBlank { "未知" }}$extraHint",
                    confirmText = "立即下线",
                    cancelText = "取消",
                    onConfirm = {
                        lifecycleScope.launch {
                            tvOnlineSummary.text = "正在提交下线指令（$displayName）..."
                            val outcome = app.coordinator.kickDeviceNative(dev)
                            when (val k = outcome.result) {
                                is SelfServiceResult.Success -> {
                                    renderOnlineDevices(k.data)
                                    if (outcome.wasCurrentDevice && app.settings.autoCloseWifiAfterSelfKick) {
                                        when (WifiControlHelper.disableWifiOrOpenPanel(this@MainActivity)) {
                                            WifiDisableOutcome.DISABLED_DIRECTLY ->
                                                Toast.makeText(this@MainActivity, "本机已下线，已自动关闭 Wi-Fi（网关约 30 秒释放）", Toast.LENGTH_LONG).show()
                                            WifiDisableOutcome.OPENED_SYSTEM_PANEL ->
                                                Toast.makeText(this@MainActivity, "本机已下线，请轻点下方开关关闭 Wi-Fi（已防自动回连）", Toast.LENGTH_LONG).show()
                                            WifiDisableOutcome.FAILED ->
                                                Toast.makeText(this@MainActivity, "本机已下线，请手动关闭 Wi-Fi", Toast.LENGTH_LONG).show()
                                        }
                                    } else {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "已提交下线 $displayName，湘大网关需约 30 秒彻底生效",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        startKickGatewayCountdown(displayName, dev.sessionKey)
                                    }
                                }
                                is SelfServiceResult.Failure -> {
                                    if (outcome.kickSucceeded && outcome.wasCurrentDevice && app.settings.autoCloseWifiAfterSelfKick) {
                                        WifiControlHelper.disableWifiOrOpenPanel(this@MainActivity)
                                        Toast.makeText(this@MainActivity, "本机已下线，已触发关闭 Wi-Fi", Toast.LENGTH_LONG).show()
                                    } else {
                                        Toast.makeText(this@MainActivity, k.message, Toast.LENGTH_LONG).show()
                                        refreshOnlineDevices()
                                    }
                                }
                                else -> refreshOnlineDevices()
                            }
                        }
                    },
                )
            }

            containerOnlineDevices.addView(row)
        }
    }

    private fun startKickGatewayCountdown(displayName: String, kickedSessionKey: String) {
        kickCountdownJob?.cancel()
        kickCountdownJob = lifecycleScope.launch {
            for (rem in 30 downTo 1) {
                if (!isActive) return@launch
                tvOnlineSummary.text = "已下线 $displayName · 校园网网关生效倒计时 ${rem}s"
                if (rem == 22 || rem == 12 || rem == 1) {
                    val res = app.coordinator.fetchOnlineDevicesNative()
                    if (res is SelfServiceResult.Success) {
                        renderOnlineDevices(res.data)
                        val stillPresent = kickedSessionKey.isNotBlank() &&
                            res.data.any { it.sessionKey == kickedSessionKey }
                        if (!stillPresent && rem <= 22) {
                            tvOnlineSummary.text = "已下线 $displayName（如对方仍短暂有网，属校园网约 30 秒缓存）"
                            return@launch
                        }
                    }
                }
                delay(1_000L)
            }
            refreshOnlineDevices()
        }
    }

    private fun renderDeviceModeState() {
        val seamless = app.settings.handoverMode == HandoverMode.PERSONAL_SEAMLESS
        val activeColor = ContextCompat.getColor(this, R.color.xtu_primary)
        val idleColor = ContextCompat.getColor(this, R.color.xtu_stroke)
        val dp2 = (resources.displayMetrics.density * 2).toInt()
        val dp1 = (resources.displayMetrics.density * 1).toInt().coerceAtLeast(1)

        cardModeSeamless.strokeColor = if (seamless) activeColor else idleColor
        cardModeSeamless.strokeWidth = if (seamless) dp2 else dp1
        tvBadgeSeamless.visibility = if (seamless) View.VISIBLE else View.GONE

        cardModeStrict.strokeColor = if (!seamless) activeColor else idleColor
        cardModeStrict.strokeWidth = if (!seamless) dp2 else dp1
        tvBadgeStrict.visibility = if (!seamless) View.VISIBLE else View.GONE
    }

    private fun renderSnapshot(snap: GuardSnapshot) {
        val (orbBg, heroTitle, heroSub, ctaText) = when (snap.uiState) {
            GuardUiState.ONLINE -> Quad(
                R.drawable.bg_orb_online,
                "湘大校园网已连通",
                snap.detail.ifBlank { "当前校园网畅通" },
                "重新检测连接",
            )
            GuardUiState.EXTERNAL_WIFI -> Quad(
                R.drawable.bg_orb_idle,
                "非湘大校园网",
                snap.detail.ifBlank { "当前连的是普通 Wi-Fi 或手机热点" },
                "重新检测网络",
            )
            GuardUiState.WORKING -> Quad(
                R.drawable.bg_orb_working,
                snap.title.ifBlank { "正在快速连网..." },
                snap.detail.ifBlank { "已自动绑定 Wi-Fi，请稍候" },
                "连接中...",
            )
            GuardUiState.PORTAL_REQUIRED -> Quad(
                R.drawable.bg_orb_warn,
                "需要登录校园网",
                snap.detail.ifBlank { "点一下下方按钮即可上网" },
                "一键连网",
            )
            GuardUiState.COOLDOWN -> Quad(
                R.drawable.bg_orb_warn,
                "已暂停自动抢网",
                "检测到多设备争抢名额，点下方按钮可立即恢复",
                "立即恢复连网",
            )
            GuardUiState.HARD_FUSE -> Quad(
                R.drawable.bg_orb_error,
                snap.title.ifBlank { "请检查校园网账号" },
                snap.detail.ifBlank { "已暂停重试防锁号，请核对学号密码或余额" },
                "修改账号后重试",
            )
            GuardUiState.OFFLINE -> Quad(
                R.drawable.bg_orb_idle,
                snap.title.ifBlank { "未连接校园 Wi-Fi" },
                snap.detail.ifBlank { "请先连上 XTU-STUDENT 或 XTU-FREE" },
                "重新检测 Wi-Fi",
            )
            GuardUiState.IDLE -> Quad(
                R.drawable.bg_orb_idle,
                snap.title.ifBlank { "准备就绪" },
                snap.detail.ifBlank { "连上湘大 Wi-Fi 后点一下即可上网" },
                "一键连网",
            )
        }

        orbContainer.setBackgroundResource(orbBg)
        tvHeroTitle.text = heroTitle
        tvHeroSubtitle.text = heroSub
        btnPrimaryConnect.text = ctaText
        btnPrimaryConnect.isEnabled = snap.uiState != GuardUiState.WORKING

        if (snap.uiState == GuardUiState.WORKING) {
            startOrbPulse()
        } else {
            stopOrbPulse()
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val cd = snap.cooldownUntilEpochSec
        if (cd != null && cd > nowSec) {
            val remMin = ((cd - nowSec) + 59) / 60
            tvHeroPill.visibility = View.VISIBLE
            tvHeroPill.setTextColor(ContextCompat.getColor(this, R.color.xtu_status_warn))
            tvHeroPill.text = "防互踢冷却中 · 剩余约 ${remMin} 分钟（点击按钮立刻解除）"
        } else if (snap.uiState == GuardUiState.ONLINE) {
            tvHeroPill.visibility = View.VISIBLE
            tvHeroPill.setTextColor(ContextCompat.getColor(this, R.color.xtu_status_online))
            tvHeroPill.text = "零定位权限 · 硬件加密保护中"
        } else if (snap.uiState == GuardUiState.EXTERNAL_WIFI) {
            tvHeroPill.visibility = View.VISIBLE
            tvHeroPill.setTextColor(ContextCompat.getColor(this, R.color.xtu_text_secondary))
            tvHeroPill.text = "非校园网环境 · 自动保持静默"
        } else {
            tvHeroPill.visibility = View.GONE
        }

        refreshDashboardMeta()
    }

    private fun refreshDashboardMeta() {
        val hasCreds = app.secureStore.hasSavedCredentials
        cardQuickSetup.visibility = if (!hasCreds) View.VISIBLE else View.GONE
        if (!hasCreds && app.secureStore.consumeCorruptionRecovered()) {
            Toast.makeText(this, "系统密钥已变更，请重新填写学号密码", Toast.LENGTH_LONG).show()
        }

        tvBentoMode.text = when (app.settings.handoverMode) {
            HandoverMode.PERSONAL_SEAMLESS -> "智能无感"
            HandoverMode.STRICT -> "安全确认"
        }
        val protectedCount = maxOf(
            app.settings.getProtectedIps().size,
            app.settings.getProtectedSessionKeys().size,
        ).coerceAtMost(2)
        tvBentoProtected.text = when {
            protectedCount > 0 -> "已锁定保护 $protectedCount 台电脑"
            app.settings.protectLongestOnlineEnabled -> "自动保护在线最久电脑"
            else -> "左滑管理在线设备"
        }

        tvBentoHeartbeat.text = if (app.settings.screenOnHeartbeatEnabled) {
            "亮屏保活中"
        } else {
            "仅手动连网"
        }
    }

    private fun startOrbPulse() {
        if (pulseAnimator?.isRunning == true) return
        val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.07f, 1f)
        val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.07f, 1f)
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(orbContainer, sx, sy).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopOrbPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        orbContainer.scaleX = 1f
        orbContainer.scaleY = 1f
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private class StaticTwoPageAdapter(
        private val pages: List<View>,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = pages.size
        override fun getItemViewType(position: Int): Int = position
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view = pages[viewType]
            (view.parent as? ViewGroup)?.removeView(view)
            view.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            return object : RecyclerView.ViewHolder(view) {}
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
    }

    private data class Quad(val orb: Int, val title: String, val sub: String, val cta: String)

    companion object {
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        private const val KEY_CURRENT_TAB = "key_current_tab"
        const val TAB_HOME = 0
        const val TAB_DEVICES = 1
    }
}
