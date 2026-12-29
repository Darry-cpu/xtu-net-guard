package cn.xtu.netguard.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.LifecycleOwner
import cn.xtu.netguard.R
import cn.xtu.netguard.service.ApkInstallOutcome
import cn.xtu.netguard.service.AppUpdateChecker
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * Miuix / Liquid-Glass style rounded modal dialog replacing default square AlertDialogs.
 */
object GlassDialogHelper {
    private fun isContextAlive(context: Context): Boolean {
        val act = context as? Activity ?: return true
        return !act.isFinishing && !act.isDestroyed
    }

    /** Prevents WindowLeaked on Activity rotation/destroy by auto-dismissing when LifecycleOwner destroys. */
    private fun bindAutoDismissOnDestroy(context: Context, dialog: Dialog) {
        val owner = context as? LifecycleOwner ?: return
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (dialog.isShowing) runCatching { dialog.dismiss() }
            }
        }
        owner.lifecycle.addObserver(observer)
        dialog.setOnDismissListener {
            runCatching { owner.lifecycle.removeObserver(observer) }
        }
    }

    fun showConfirm(
        context: Context,
        title: String,
        message: String,
        confirmText: String = "确认",
        cancelText: String = "取消",
        iconRes: Int = R.drawable.ic_shield_check,
        onConfirm: () -> Unit,
        onCancel: (() -> Unit)? = null,
    ) {
        if (!isContextAlive(context)) return
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_glass_confirm, null)
        dialog.setContentView(view)
        dialog.setCancelable(true)

        view.findViewById<ImageView>(R.id.ivDialogIcon).setImageResource(iconRes)
        view.findViewById<TextView>(R.id.tvDialogTitle).text = title
        view.findViewById<TextView>(R.id.tvDialogMessage).text = message

        val btnCancel = view.findViewById<MaterialButton>(R.id.btnDialogCancel)
        val btnConfirm = view.findViewById<MaterialButton>(R.id.btnDialogConfirm)
        btnCancel.text = cancelText
        btnConfirm.text = confirmText

        btnCancel.setOnClickListener {
            HapticHelper.tick(it)
            dialog.dismiss()
            onCancel?.invoke()
        }
        btnConfirm.setOnClickListener {
            HapticHelper.primaryAction(it)
            dialog.dismiss()
            onConfirm()
        }
        dialog.setOnCancelListener { onCancel?.invoke() }
        bindAutoDismissOnDestroy(context, dialog)

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            setWindowAnimations(R.style.XtuGlassDialogAnim)
            val dm = context.resources.displayMetrics
            val maxPx = (420 * dm.density).toInt()
            val widthPx = ((dm.widthPixels * 0.88f).toInt()).coerceAtMost(maxPx)
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.45f)
        }
        dialog.show()
    }

    fun showCaptcha(
        context: Context,
        challenge: cn.xtu.netguard.core.model.CasCaptchaChallenge,
        onSubmit: (String) -> Unit,
        onCancel: (() -> Unit)? = null,
    ) {
        if (!isContextAlive(context)) return
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_glass_captcha, null)
        dialog.setContentView(view)
        dialog.setCancelable(true)

        view.findViewById<TextView>(R.id.tvCaptchaHint).text = challenge.hintMessage
        val iv = view.findViewById<ImageView>(R.id.ivCaptchaImage)
        challenge.imageBytes?.let { bytes ->
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp != null) iv.setImageBitmap(bmp)
        }
        val et = view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etCaptchaInput)

        view.findViewById<MaterialButton>(R.id.btnCaptchaCancel).setOnClickListener {
            HapticHelper.tick(it)
            dialog.dismiss()
            onCancel?.invoke()
        }
        view.findViewById<MaterialButton>(R.id.btnCaptchaSubmit).setOnClickListener {
            val code = et.text?.toString()?.trim().orEmpty()
            if (code.isNotBlank()) {
                HapticHelper.primaryAction(it)
                dialog.dismiss()
                onSubmit(code)
            } else {
                HapticHelper.reject(it)
            }
        }
        dialog.setOnCancelListener { onCancel?.invoke() }
        bindAutoDismissOnDestroy(context, dialog)

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            setWindowAnimations(R.style.XtuGlassDialogAnim)
            val dm = context.resources.displayMetrics
            val maxPx = (400 * dm.density).toInt()
            val widthPx = ((dm.widthPixels * 0.88f).toInt()).coerceAtMost(maxPx)
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.48f)
        }
        dialog.show()
    }

    fun showManualDevicePicker(
        context: Context,
        devices: List<cn.xtu.netguard.core.model.OnlineDevice>,
        protectedSessionKeys: Set<String>,
        protectedIps: Set<String>,
        protectedMacs: Set<String>,
        onPickDevice: (cn.xtu.netguard.core.model.OnlineDevice) -> Unit,
        onCancel: (() -> Unit)? = null,
    ) {
        if (!isContextAlive(context)) return
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_glass_device_picker, null)
        dialog.setContentView(view)
        dialog.setCancelable(true)

        val container = view.findViewById<android.widget.LinearLayout>(R.id.containerPickerDevices)
        val dm = context.resources.displayMetrics
        val dp = { v: Int -> (v * dm.density).toInt() }

        for (dev in devices) {
            val isProtected = dev.isServerTaggedProtected ||
                (dev.sessionKey.isNotBlank() && dev.sessionKey in protectedSessionKeys) ||
                (dev.ip.isNotBlank() && dev.ip in protectedIps) ||
                (dev.mac in protectedMacs)
            val displayName = dev.deviceName
                .removePrefix(cn.xtu.netguard.core.model.OnlineDevice.PROTECTED_NAME_PREFIX)
                .removePrefix(cn.xtu.netguard.core.model.OnlineDevice.MOBILE_NAME_PREFIX)
                .trim()
                .ifBlank { dev.terminalType.ifBlank { "在线终端" } }

            val item = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_device_item)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
            }

            val infoCol = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(context).apply {
                text = if (isProtected) "$displayName  [已锁定保护]" else displayName
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(
                    androidx.core.content.ContextCompat.getColor(
                        context,
                        if (isProtected) R.color.xtu_primary else R.color.xtu_text_primary,
                    )
                )
            }
            val meta = TextView(context).apply {
                val parts = buildList {
                    if (dev.ip.isNotBlank()) add("IP ${dev.ip}")
                    if (dev.onlineDuration.isNotBlank()) add("在线 ${dev.onlineDuration}")
                }
                text = parts.joinToString(" · ")
                textSize = 11f
                setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.xtu_text_secondary))
            }
            infoCol.addView(title)
            infoCol.addView(meta)

            val btn = MaterialButton(context).apply {
                text = if (isProtected) "强行下线" else "下线并连网"
                textSize = 12f
                insetTop = 0
                insetBottom = 0
                cornerRadius = dp(18)
                setBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(
                        androidx.core.content.ContextCompat.getColor(
                            context,
                            if (isProtected) R.color.xtu_status_error_soft else R.color.xtu_primary,
                        )
                    )
                )
                setTextColor(
                    if (isProtected) {
                        androidx.core.content.ContextCompat.getColor(context, R.color.xtu_status_error)
                    } else {
                        Color.WHITE
                    }
                )
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(36),
                ).apply { marginStart = dp(8) }
                setOnClickListener {
                    if (isProtected) HapticHelper.reject(it) else HapticHelper.primaryAction(it)
                    dialog.dismiss()
                    onPickDevice(dev)
                }
            }

            item.addView(infoCol)
            item.addView(btn)
            container.addView(item)
        }

        view.findViewById<MaterialButton>(R.id.btnPickerCancel).setOnClickListener {
            HapticHelper.tick(it)
            dialog.dismiss()
            onCancel?.invoke()
        }
        dialog.setOnCancelListener { onCancel?.invoke() }
        bindAutoDismissOnDestroy(context, dialog)

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            setWindowAnimations(R.style.XtuGlassDialogAnim)
            val maxPx = (440 * dm.density).toInt()
            val widthPx = ((dm.widthPixels * 0.90f).toInt()).coerceAtMost(maxPx)
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.48f)
        }
        dialog.show()
    }

    /**
     * 3-step interactive Liquid-Glass Onboarding Walkthrough for first-time / non-technical users.
     */
    fun showOnboardingGuide(
        context: Context,
        onFinished: () -> Unit = {},
    ) {
        if (!isContextAlive(context)) return
        data class GuideStep(val iconRes: Int, val title: String, val body: String)
        val steps = listOf(
            GuideStep(
                iconRes = R.drawable.ic_brand_logo,
                title = "一键直连湘大校园网",
                body = "1. 只需保存一次湘大学号和校园网密码（硬件芯片加密保存在本机，绝不上传第三方）。\n\n2. 以后连上 XTU-STUDENT 或 XTU-FREE，点一下首页「一键连网」即可直连认证上网，零定位权限、开箱即用。",
            ),
            GuideStep(
                iconRes = R.drawable.ic_devices,
                title = "牢牢保护宿舍主力电脑",
                body = "1. 湘大校园网最多同时连 2 台设备。左滑或点底部「多设备」可直查当前在线设备，无需反复登录网页。\n\n2. 给主力电脑点一下「锁定保护此会话」；同时本 App 会自动关闭手机/平板的网关无感认证 (MAB)，防止手机偷偷把电脑挤掉。",
            ),
            GuideStep(
                iconRes = R.drawable.ic_shield_check,
                title = "两种切换模式 & 小贴士",
                body = "• 智能无感切换（本人推荐）：满 2 台时自动保电脑、静默换下另一台手机或平板。\n• 安全确认模式：满 2 台弹窗让你亲自选，绝不私自踢人。\n• 湘大校园网下线约需 30 秒生效；桌面小部件与高级策略可在右上角「设置」里找到。",
            ),
        )

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_glass_onboarding, null)
        dialog.setContentView(view)
        dialog.setCancelable(true)

        val tvBadge = view.findViewById<TextView>(R.id.tvGuideStepBadge)
        val ivIcon = view.findViewById<ImageView>(R.id.ivGuideIcon)
        val iconFrame = ivIcon.parent as? android.view.View
        val tvTitle = view.findViewById<TextView>(R.id.tvGuideTitle)
        val tvBody = view.findViewById<TextView>(R.id.tvGuideBody)
        val dots = listOf(
            view.findViewById<android.view.View>(R.id.dotStep1),
            view.findViewById<android.view.View>(R.id.dotStep2),
            view.findViewById<android.view.View>(R.id.dotStep3),
        )
        val btnSkip = view.findViewById<MaterialButton>(R.id.btnGuideSkip)
        val btnNext = view.findViewById<MaterialButton>(R.id.btnGuideNext)

        val dm = context.resources.displayMetrics
        val dp = { v: Int -> (v * dm.density).toInt() }
        val activeDotColor = androidx.core.content.ContextCompat.getColor(context, R.color.xtu_primary)
        val idleDotColor = androidx.core.content.ContextCompat.getColor(context, R.color.xtu_stroke)

        var idx = 0
        fun renderStep(animate: Boolean) {
            val s = steps[idx]
            tvBadge.text = "新手引导 · 第 ${idx + 1} / ${steps.size} 步"
            ivIcon.setImageResource(s.iconRes)
            val isBrandLogo = s.iconRes == R.drawable.ic_brand_logo
            iconFrame?.setBackgroundResource(if (isBrandLogo) 0 else R.drawable.bg_circle_btn)
            val iconPx = dp(if (isBrandLogo) 62 else 36)
            ivIcon.layoutParams = ivIcon.layoutParams.apply { width = iconPx; height = iconPx }
            tvTitle.text = s.title
            tvBody.text = s.body
            btnSkip.text = if (idx == 0) "跳过" else "上一步"
            btnNext.text = if (idx == steps.lastIndex) "开始使用" else "下一步"

            dots.forEachIndexed { i, d ->
                val lp = d.layoutParams
                lp.width = dp(if (i == idx) 22 else 7)
                d.layoutParams = lp
                d.backgroundTintList = android.content.res.ColorStateList.valueOf(
                    if (i == idx) activeDotColor else idleDotColor
                )
            }

            if (animate) {
                tvTitle.alpha = 0f
                tvBody.alpha = 0f
                ivIcon.scaleX = 0.88f
                ivIcon.scaleY = 0.88f
                tvTitle.animate().alpha(1f).setDuration(180L).start()
                tvBody.animate().alpha(1f).setDuration(200L).start()
                ivIcon.animate().scaleX(1f).scaleY(1f).setDuration(200L).start()
            }
        }

        renderStep(animate = false)

        btnSkip.setOnClickListener {
            HapticHelper.tick(it)
            if (idx == 0) {
                dialog.dismiss()
                onFinished()
            } else {
                idx--
                renderStep(animate = true)
            }
        }
        btnNext.setOnClickListener {
            if (idx < steps.lastIndex) {
                HapticHelper.tick(it)
                idx++
                renderStep(animate = true)
            } else {
                HapticHelper.confirm(it)
                dialog.dismiss()
                onFinished()
            }
        }
        dialog.setOnCancelListener { onFinished() }
        bindAutoDismissOnDestroy(context, dialog)

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            setWindowAnimations(R.style.XtuGlassDialogAnim)
            val maxPx = (440 * dm.density).toInt()
            val widthPx = ((dm.widthPixels * 0.90f).toInt()).coerceAtMost(maxPx)
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.48f)
        }
        dialog.show()
    }

    /**
     * Non-dismissible (modal) Liquid-Glass Update Dialog with explicit "跳过" / "不再提示此版本" actions
     * and one-tap automatic in-app APK download + native installer launch.
     */
    fun showUpdateAvailable(
        context: Context,
        scope: LifecycleCoroutineScope,
        currentVersion: String,
        release: cn.xtu.netguard.core.update.AppReleaseInfo,
        onIgnoreVersion: () -> Unit,
    ) {
        if (!isContextAlive(context)) return
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_glass_update, null)
        dialog.setContentView(view)
        // Force explicit choice: cannot dismiss accidentally by tapping outside or back gesture
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        val cleanNotes = formatReleaseNotesForDisplay(release.notes)

        view.findViewById<TextView>(R.id.tvUpdateVersionBadge).text = "v$currentVersion  →  ${release.tagName}"
        view.findViewById<TextView>(R.id.tvUpdateTitle).text = "发现新版本 ${release.tagName}"
        view.findViewById<TextView>(R.id.tvUpdateNotes).text = cleanNotes

        val panelProgress = view.findViewById<View>(R.id.panelUpdateProgress)
        val tvProgress = view.findViewById<TextView>(R.id.tvUpdateProgressStatus)
        val tvPercent = view.findViewById<TextView>(R.id.tvUpdateProgressPercent)
        val tvProgressDetail = view.findViewById<TextView>(R.id.tvUpdateProgressDetail)
        val progressBar = view.findViewById<LinearProgressIndicator>(R.id.progressUpdateDownload)
        val btnSkip = view.findViewById<MaterialButton>(R.id.btnUpdateSkip)
        val btnAction = view.findViewById<MaterialButton>(R.id.btnUpdateAction)
        val tvIgnore = view.findViewById<TextView>(R.id.tvUpdateIgnoreVersion)
        val tvBrowser = view.findViewById<TextView>(R.id.tvUpdateBrowserFallback)

        var downloadJob: Job? = null
        var downloadedFile: File? = null

        fun setActionButtonBusy(busy: Boolean, label: String) {
            btnAction.isEnabled = !busy
            btnAction.text = label
            btnAction.animate().alpha(if (busy) 0.68f else 1f).setDuration(180L).start()
        }

        fun triggerInstall(apkFile: File) {
            when (AppUpdateChecker.installDownloadedApk(context, apkFile)) {
                ApkInstallOutcome.LAUNCHED_INSTALLER -> {
                    tvProgress.text = "安装包已就绪"
                    tvPercent.text = "100%"
                    tvProgressDetail.text = "正在呼出系统安装器，请确认安装"
                    setActionButtonBusy(false, "重新安装")
                    btnSkip.text = "关闭"
                }
                ApkInstallOutcome.NEED_INSTALL_PERMISSION -> {
                    tvProgress.text = "需要安装授权"
                    tvPercent.text = "100%"
                    tvProgressDetail.text = "请在系统设置中允许「安装未知应用」，返回后点击「立即安装」"
                    setActionButtonBusy(false, "立即安装")
                    btnSkip.text = "关闭"
                    Toast.makeText(context, "请开启「允许来自此来源的应用」后返回点击安装", Toast.LENGTH_LONG).show()
                }
                ApkInstallOutcome.FAILED -> {
                    tvProgress.text = "无法呼出安装器"
                    tvPercent.text = ""
                    tvProgressDetail.text = "可点击下方「改用浏览器下载」手动安装"
                    tvBrowser.visibility = View.VISIBLE
                    setActionButtonBusy(false, "重试安装")
                    btnSkip.text = "跳过"
                }
            }
        }

        fun startAutoDownload() {
            downloadedFile?.takeIf { it.exists() }?.let {
                triggerInstall(it)
                return
            }

            fun setProgressIndeterminateSafe() {
                if (!progressBar.isIndeterminate) {
                    val prevVis = progressBar.visibility
                    progressBar.visibility = View.INVISIBLE
                    progressBar.isIndeterminate = true
                    progressBar.visibility = prevVis
                }
            }

            if (panelProgress.visibility != View.VISIBLE) {
                progressBar.isIndeterminate = true
                panelProgress.alpha = 0f
                panelProgress.visibility = View.VISIBLE
                panelProgress.animate().alpha(1f).setDuration(220L).start()
            } else {
                setProgressIndeterminateSafe()
            }
            tvProgress.text = "正在优选加速节点..."
            tvPercent.text = ""
            tvProgressDetail.text = "正在并发测速国内加速节点，自动选择最快通道..."
            setActionButtonBusy(true, "下载中...")
            btnSkip.text = "取消"
            tvIgnore.visibility = View.GONE
            tvBrowser.visibility = View.VISIBLE

            downloadJob?.cancel()
            var transferEnded = false
            downloadJob = scope.launch {
                val result = AppUpdateChecker.downloadReleaseApk(
                    context = context,
                    release = release,
                    onStatus = { statusMsg ->
                        view.post {
                            if (transferEnded || !dialog.isShowing) return@post
                            tvProgressDetail.text = statusMsg
                        }
                    },
                    onProgress = { downloaded, total, sourceLabel ->
                        view.post {
                            if (transferEnded || !dialog.isShowing) return@post
                            if (total > 0L) {
                                val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                // setProgressCompat safely transitions Material 3 LinearProgressIndicator from indeterminate -> determinate!
                                progressBar.setProgressCompat(pct, true)
                                tvProgress.text = "正在下载 ${release.tagName}"
                                tvPercent.text = "$pct%"
                                tvProgressDetail.text = "${AppUpdateChecker.formatSize(downloaded)} / ${AppUpdateChecker.formatSize(total)} · $sourceLabel"
                                btnAction.text = "下载中 $pct%"
                            } else {
                                setProgressIndeterminateSafe()
                                tvProgress.text = "正在下载 ${release.tagName}"
                                tvPercent.text = ""
                                tvProgressDetail.text = "已下载 ${AppUpdateChecker.formatSize(downloaded)} · $sourceLabel"
                            }
                        }
                    },
                )
                transferEnded = true
                if (!dialog.isShowing) return@launch
                result.onSuccess { apkFile ->
                    HapticHelper.confirm(view)
                    downloadedFile = apkFile
                    progressBar.setProgressCompat(100, true)
                    triggerInstall(apkFile)
                }.onFailure { err ->
                    HapticHelper.reject(view)
                    progressBar.setProgressCompat(0, false)
                    tvProgress.text = "下载未完成"
                    tvPercent.text = ""
                    tvProgressDetail.text = "${err.message ?: "网络连接超时"}，可重试或改用浏览器下载"
                    setActionButtonBusy(false, "重试下载")
                    btnSkip.text = "跳过"
                    tvIgnore.visibility = View.VISIBLE
                    tvBrowser.visibility = View.VISIBLE
                }
            }
        }

        btnAction.setOnClickListener {
            HapticHelper.primaryAction(it)
            startAutoDownload()
        }
        btnSkip.setOnClickListener {
            HapticHelper.tick(it)
            downloadJob?.cancel()
            dialog.dismiss()
        }
        tvIgnore.setOnClickListener {
            HapticHelper.click(it)
            downloadJob?.cancel()
            onIgnoreVersion()
            dialog.dismiss()
        }
        tvBrowser.setOnClickListener {
            HapticHelper.click(it)
            downloadJob?.cancel()
            AppUpdateChecker.openReleaseDownload(context, release)
            dialog.dismiss()
        }
        val owner = context as? LifecycleOwner
        val destroyObserver = if (owner != null) {
            object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    downloadJob?.cancel()
                    if (dialog.isShowing) runCatching { dialog.dismiss() }
                }
            }.also { owner.lifecycle.addObserver(it) }
        } else {
            null
        }
        dialog.setOnDismissListener {
            downloadJob?.cancel()
            if (owner != null && destroyObserver != null) {
                runCatching { owner.lifecycle.removeObserver(destroyObserver) }
            }
        }

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            setWindowAnimations(R.style.XtuGlassDialogAnim)
            val dm = context.resources.displayMetrics
            val maxPx = (440 * dm.density).toInt()
            val widthPx = ((dm.widthPixels * 0.90f).toInt()).coerceAtMost(maxPx)
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.55f)
        }
        dialog.show()
    }

    private fun formatReleaseNotesForDisplay(raw: String): String {
        val lines = raw.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("### 下载说明") && !it.startsWith("## ") }
            .map { line ->
                line.replace(Regex("""^#+\s*"""), "")
                    .replace(Regex("""^[-*]\s+"""), "• ")
                    .replace("**", "")
                    .replace("`", "")
                    .trim()
            }
            .filter { it.isNotBlank() }
        val joined = lines.joinToString("\n").trim()
        if (joined.isBlank()) return "包含体验优化与问题修复，建议更新至最新版本。"
        return if (joined.length > 1200) joined.take(1200).trimEnd() + "…" else joined
    }
}
