package cn.xtu.netguard.ui

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.os.Bundle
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
import cn.xtu.netguard.net.NetworkBinder
import org.json.JSONObject

/**
 * Wi-Fi-bound WebView for viewing online devices or completing interactive CAPTCHA.
 * Improvements:
 * - Persists SESSION cookies via CookieManager.flush() so users don't repeatedly re-login.
 * - Strictly checks PortalAllowList before auto-filling saved encrypted credentials on XTU SSO pages.
 * - Explicitly binds process to TRANSPORT_WIFI while open and releases binding onDestroy.
 */
class PortalWebFallbackActivity : AppCompatActivity() {
    private val app get() = application as XtuNetGuardApp
    private var cm: ConnectivityManager? = null
    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_web_fallback)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            HapticHelper.tick(it)
            finish()
        }

        val requestedUrl = intent.getStringExtra(EXTRA_URL) ?: PortalAllowList.SELF_SERVICE_URL
        val safeUrl = if (PortalAllowList.isAllowedUrl(requestedUrl)) {
            requestedUrl
        } else {
            PortalAllowList.SELF_SERVICE_URL
        }

        val banner = findViewById<TextView>(R.id.tvWebBindingBanner)
        val wifi = app.networkBinder.findActiveWifi()
        val activeNet = wifi ?: app.networkBinder.findAnyOnlineNetworkForSelfService()
        cm = getSystemService(ConnectivityManager::class.java)
        if (wifi != null) {
            if (!wifi.vpnActive || !wifi.isValidated) {
                // Bind to physical wlan0 for unauthenticated captive-portal login or normal Wi-Fi
                cm?.bindProcessToNetwork(wifi.network)
                banner.text = "已直连校园 Wi-Fi · 自动保持登录态"
            } else {
                // Keep system active route when a validated Wi-Fi runs under a non-bypassable VPN
                banner.text = "已连接湘大校园网 · 自动保持登录态"
            }
        } else if (activeNet != null) {
            if (!activeNet.vpnActive) {
                cm?.bindProcessToNetwork(activeNet.network)
            }
            banner.text = "当前使用移动网络访问湘大自助服务 · 自动保持登录态"
        } else {
            banner.text = "当前无可用网络，请检查 Wi-Fi 或移动数据"
            Toast.makeText(this, "当前无可用网络", Toast.LENGTH_LONG).show()
        }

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
                if (url != null && PortalAllowList.isAllowedUrl(url) &&
                    (url.contains("/cas-sso/login") || url.contains("/sam-sso/login") || url.contains("/eportal/"))
                ) {
                    autoFillSavedCredentials(view)
                }
            }
        }
        webView.loadUrl(safeUrl)
    }

    /**
     * Auto-fills saved encrypted credentials ONLY on allow-listed XTU login pages
     * so users never have to type their student ID & password repeatedly.
     */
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
        cm?.bindProcessToNetwork(null)
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
    }
}
