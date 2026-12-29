package cn.xtu.netguard.ui

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import cn.xtu.netguard.R
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.protocol.PortalAllowList
import org.json.JSONObject

/**
 * Wi-Fi-bound WebView for viewing online devices or completing interactive CAPTCHA.
 * - Binds process network ONLY while visible (`onStart` / `onStop`) so backgrounding never
 *   corrupts networking in GuardCoordinator / AppUpdateChecker.
 * - Upgrades `http://zz.xtu.edu.cn` to `https://` to satisfy network_security_config.
 * - Cleanly detaches WebView from parent before destroy() to prevent leaks & JS teardown crashes.
 */
class PortalWebFallbackActivity : AppCompatActivity() {
    private val app get() = application as XtuNetGuardApp
    private var cm: ConnectivityManager? = null
    private var boundNetwork: Network? = null
    private lateinit var webView: WebView
    private lateinit var banner: TextView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_web_fallback)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            HapticHelper.tick(it)
            finish()
        }

        val requestedUrl = intent.getStringExtra(EXTRA_URL) ?: PortalAllowList.SELF_SERVICE_URL
        val normalizedUrl = if (requestedUrl.startsWith("http://zz.xtu.edu.cn", ignoreCase = true)) {
            "https://" + requestedUrl.removePrefix("http://")
        } else {
            requestedUrl
        }
        val safeUrl = if (PortalAllowList.isAllowedUrl(normalizedUrl)) {
            normalizedUrl
        } else {
            PortalAllowList.SELF_SERVICE_URL
        }

        banner = findViewById(R.id.tvWebBindingBanner)
        cm = getSystemService(ConnectivityManager::class.java)
        bindNetworkIfAppropriate()

        webView = findViewById(R.id.webView)
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val next = request?.url?.toString().orEmpty()
                return !PortalAllowList.isAllowedUrl(next)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                if (!isFinishing && !isDestroyed && url != null && PortalAllowList.isAllowedUrl(url) &&
                    (url.contains("/cas-sso/login") || url.contains("/sam-sso/login") || url.contains("/eportal/"))
                ) {
                    autoFillSavedCredentials(view)
                }
            }
        }
        webView.loadUrl(safeUrl)
    }

    override fun onStart() {
        super.onStart()
        bindNetworkIfAppropriate()
    }

    override fun onStop() {
        unbindNetworkIfBound()
        CookieManager.getInstance().flush()
        super.onStop()
    }

    private fun bindNetworkIfAppropriate() {
        val wifi = app.networkBinder.findActiveWifi()
        val activeNet = wifi ?: app.networkBinder.findAnyOnlineNetworkForSelfService()
        if (wifi != null) {
            if (!wifi.vpnActive || !wifi.isValidated) {
                cm?.bindProcessToNetwork(wifi.network)
                boundNetwork = wifi.network
                banner.text = "已直连校园 Wi-Fi · 自动保持登录态"
            } else {
                unbindNetworkIfBound()
                banner.text = "已连接湘大校园网 · 自动保持登录态"
            }
        } else if (activeNet != null) {
            if (!activeNet.vpnActive) {
                cm?.bindProcessToNetwork(activeNet.network)
                boundNetwork = activeNet.network
            } else {
                unbindNetworkIfBound()
            }
            banner.text = "当前使用移动网络访问湘大自助服务 · 自动保持登录态"
        } else {
            unbindNetworkIfBound()
            banner.text = "当前无可用网络，请检查 Wi-Fi 或移动数据"
            Toast.makeText(this, "当前无可用网络", Toast.LENGTH_LONG).show()
        }
    }

    private fun unbindNetworkIfBound() {
        if (boundNetwork != null) {
            runCatching { cm?.bindProcessToNetwork(null) }
            boundNetwork = null
        }
    }

    private fun autoFillSavedCredentials(view: WebView?) {
        val creds = app.secureStore.loadCredentials() ?: return
        val uJson = JSONObject.quote(creds.studentId)
        val pJson = JSONObject.quote(creds.password)
        val js = """
            (function() {
              function setNativeValue(el, val) {
                if (!el) return;
                var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                setter.call(el, val);
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
              }
              var attempts = 0;
              var timer = setInterval(function() {
                attempts++;
                var u = document.querySelector('input[name="username"], input[placeholder*="学号"], input[placeholder*="账号"], input[type="text"]');
                var p = document.querySelector('input[name="password"], input[type="password"]');
                if (u && p) {
                  if (!u.value) setNativeValue(u, $uJson);
                  if (!p.value) setNativeValue(p, $pJson);
                  clearInterval(timer);
                }
                if (attempts > 15) clearInterval(timer);
              }, 300);
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        unbindNetworkIfBound()
        runCatching {
            webView.webViewClient = WebViewClient()
            webView.stopLoading()
            webView.loadUrl("about:blank")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.removeAllViews()
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
    }
}
