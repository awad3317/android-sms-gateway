package me.capcom.smsgateway.portal

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ServiceWorkerController
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import me.capcom.smsgateway.MainActivity
import me.capcom.smsgateway.databinding.ActivityPortalBinding
import me.capcom.smsgateway.helpers.SettingsHelper
import me.capcom.smsgateway.modules.localserver.WebService
import me.capcom.smsgateway.modules.messages.MessagesService
import me.capcom.smsgateway.modules.orchestrator.OrchestratorService
import me.capcom.smsgateway.modules.webhooks.WebHooksService
import me.capcom.smsgateway.modules.webhooks.WebhooksSettings
import org.koin.android.ext.android.inject
import java.util.Locale

class PortalActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPortalBinding

    private val messagesService: MessagesService by inject()
    private val webHooksService: WebHooksService by inject()
    private val webhooksSettings: WebhooksSettings by inject()
    private val orchestratorService: OrchestratorService by inject()

    private var hasLoadedPortalPage: Boolean = false
    private var mainFrameLoadFailed: Boolean = false
    private var pendingCameraPermissionRequest: PermissionRequest? = null

    private val portalPrefs by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingCameraPermissionRequest
        pendingCameraPermissionRequest = null
        if (pending != null) {
            if (granted) {
                pending.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
            } else {
                pending.deny()
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)

        val lang = SettingsHelper(newBase).language
        if (lang.isNotEmpty()) {
            val locale = Locale.forLanguageTag(lang)
            Locale.setDefault(locale)
            val overrideConfig = Configuration().apply {
                setLocale(locale)
                setLayoutDirection(locale)
            }
            applyOverrideConfiguration(overrideConfig)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityPortalBinding.inflate(layoutInflater)
        setContentView(binding.root)

        autoStartGatewayIfNeeded()

        setupBackNavigation()
        setupOfflineRetry()
        setupWebView()

        if (savedInstanceState == null) {
            loadPortal()
            if (isNetworkAvailable()) {
                AppUpdater.checkForUpdate(this, manual = false)
            }
        } else {
            val restored = binding.webView.restoreState(savedInstanceState)
            if (restored == null) {
                loadPortal()
            } else {
                hasLoadedPortalPage = !binding.webView.url.isNullOrBlank() &&
                        binding.webView.url != "about:blank"
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        binding.webView.onPause()
        super.onPause()
    }

    override fun onStop() {
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onDestroy() {
        pendingCameraPermissionRequest?.deny()
        pendingCameraPermissionRequest = null

        binding.webView.removeJavascriptInterface(TiyarBridge.JS_INTERFACE_NAME)
        binding.webView.destroy()
        super.onDestroy()
    }

    private fun isGatewayRunning(): Boolean = WebService.STATUS.value == true

    private fun autoStartGatewayIfNeeded() {
        if (!hasSmsSendPermission() || isGatewayRunning()) {
            return
        }

        try {
            orchestratorService.start(applicationContext, false)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to auto-start SMSGate service", e)
        }
    }

    private fun hasSmsSendPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.SEND_SMS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    private fun setupOfflineRetry() {
        binding.buttonRetry.setOnClickListener {
            mainFrameLoadFailed = false
            binding.offlineOverlay.isVisible = false
            binding.webView.isVisible = true
            binding.progressBar.isVisible = true
            loadPortal()
        }

        binding.buttonOpenSmsSettings.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    private fun loadPortal() {
        val online = isNetworkAvailable()
        binding.webView.settings.cacheMode = if (online) {
            WebSettings.LOAD_DEFAULT
        } else {
            WebSettings.LOAD_CACHE_ELSE_NETWORK
        }
        val targetUrl = if (online) {
            PORTAL_URL
        } else {
            getSavedPortalUrl() ?: PORTAL_URL
        }
        binding.webView.loadUrl(targetUrl)
    }

    private fun savePortalUrlIfEligible(url: String?) {
        if (url.isNullOrBlank()) return
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
        if (!isTrustedOrigin(uri)) return

        val path = uri.path?.lowercase().orEmpty()
        val isOfficePath = path == "/office" || path.startsWith("/office/")
        val isLoginPath = path == "/office/login" || path.startsWith("/office/login/")
        if (isOfficePath && !isLoginPath) {
            portalPrefs.edit().putString(KEY_LAST_PORTAL_URL, url).apply()
        }
    }

    private fun getSavedPortalUrl(): String? {
        return portalPrefs.getString(KEY_LAST_PORTAL_URL, null)
            ?.takeIf { it.isNotBlank() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.webView

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
                    allowContentAccess = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to configure ServiceWorkerController", e)
            }
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = if (isNetworkAvailable()) {
                WebSettings.LOAD_DEFAULT
            } else {
                WebSettings.LOAD_CACHE_ELSE_NETWORK
            }
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(false)
        }

        val bridge = TiyarBridge(
            activity = this,
            webView = webView,
            messagesService = messagesService,
            webHooksService = webHooksService,
            webhooksSettings = webhooksSettings,
            isGatewayRunning = ::isGatewayRunning,
        )
        webView.addJavascriptInterface(bridge, TiyarBridge.JS_INTERFACE_NAME)

        webView.webViewClient = PortalWebViewClient()
        webView.webChromeClient = PortalWebChromeClient()
    }

    private fun showOfflineFallback() {
        binding.progressBar.isVisible = false
        binding.webView.isVisible = false
        binding.offlineOverlay.isVisible = true
    }

    private fun handleExternalUri(uri: Uri?): Boolean {
        if (uri == null) return false

        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()

        val isExternalScheme = scheme in EXTERNAL_SCHEMES
        val isWhatsAppWebLink = (scheme == "http" || scheme == "https") && host == "wa.me"

        if (!isExternalScheme && !isWhatsAppWebLink) {
            return false
        }

        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No activity found to handle external URI: $uri", e)
            true
        }
    }

    private fun isTrustedOrigin(origin: Uri?): Boolean {
        if (origin == null) return false
        val scheme = origin.scheme?.lowercase() ?: return false
        val host = origin.host?.lowercase() ?: return false
        return scheme == "https" && host in TRUSTED_HOSTS
    }

    private inner class PortalWebViewClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
        ): Boolean {
            return handleExternalUri(request?.url)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
            return handleExternalUri(url?.let(Uri::parse))
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (url != null && url != "about:blank" && !url.startsWith("data:")) {
                mainFrameLoadFailed = false
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            binding.progressBar.isVisible = false

            if (!mainFrameLoadFailed && url != null && url != "about:blank" && !url.startsWith("data:")) {
                hasLoadedPortalPage = true
                savePortalUrlIfEligible(url)
                binding.offlineOverlay.isVisible = false
                binding.webView.isVisible = true
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            super.onReceivedError(view, request, error)
            if (request?.isForMainFrame == true && !hasLoadedPortalPage) {
                mainFrameLoadFailed = true
                showOfflineFallback()
            }
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onReceivedError(
            view: WebView?,
            errorCode: Int,
            description: String?,
            failingUrl: String?,
        ) {
            super.onReceivedError(view, errorCode, description, failingUrl)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M && !hasLoadedPortalPage) {
                mainFrameLoadFailed = true
                showOfflineFallback()
            }
        }
    }

    private inner class PortalWebChromeClient : WebChromeClient() {

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            super.onProgressChanged(view, newProgress)
            if (binding.offlineOverlay.isVisible) {
                binding.progressBar.isVisible = false
                return
            }
            binding.progressBar.progress = newProgress
            binding.progressBar.isVisible = newProgress in 1..99
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    request.deny()
                    return@runOnUiThread
                }

                if (!isTrustedOrigin(request.origin)) {
                    request.deny()
                    return@runOnUiThread
                }

                val requestsVideo = request.resources.contains(
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE
                )
                if (!requestsVideo) {
                    request.deny()
                    return@runOnUiThread
                }

                val hasCamera = ContextCompat.checkSelfPermission(
                    this@PortalActivity,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED

                if (hasCamera) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                } else {
                    pendingCameraPermissionRequest?.deny()
                    pendingCameraPermissionRequest = request
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            if (pendingCameraPermissionRequest == request) {
                pendingCameraPermissionRequest = null
            }
            super.onPermissionRequestCanceled(request)
        }
    }

    companion object {
        private const val TAG = "PortalActivity"
        private const val PREFS_NAME = "tiyar_portal_prefs"
        private const val KEY_LAST_PORTAL_URL = "last_portal_url"

        const val PORTAL_URL = "https://mursl.tiyar.cc/office/dashboard"

        private val TRUSTED_HOSTS = setOf(
            "tiyar.cc",
            "mursl.tiyar.cc",
            "testmursl.tiyar.cc",
        )

        private val EXTERNAL_SCHEMES = setOf(
            "tel",
            "sms",
            "mailto",
            "whatsapp",
        )
    }
}
