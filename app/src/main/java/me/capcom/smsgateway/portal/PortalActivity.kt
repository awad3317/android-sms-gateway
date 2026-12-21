package me.capcom.smsgateway.portal

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.PermissionRequest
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
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.capcom.smsgateway.databinding.ActivityPortalBinding
import me.capcom.smsgateway.helpers.LocaleHelper
import me.capcom.smsgateway.modules.gateway.GatewayService
import me.capcom.smsgateway.modules.gateway.GatewaySettings
import me.capcom.smsgateway.modules.gateway.workers.PullMessagesWorker
import me.capcom.smsgateway.modules.localserver.LocalServerService
import me.capcom.smsgateway.modules.localserver.LocalServerSettings
import me.capcom.smsgateway.modules.localserver.WebService
import me.capcom.smsgateway.modules.messages.MessagesService
import me.capcom.smsgateway.modules.orchestrator.OrchestratorService
import org.koin.android.ext.android.inject

class PortalActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPortalBinding

    private val messagesService: MessagesService by inject()
    private val localServerService: LocalServerService by inject()
    private val gatewayService: GatewayService by inject()
    private val orchestratorService: OrchestratorService by inject()
    private val localServerSettings: LocalServerSettings by inject()
    private val gatewaySettings: GatewaySettings by inject()

    @Volatile
    private var isLocalServerRunning: Boolean = false

    @Volatile
    private var isGatewayWorkerRunning: Boolean = false

    private var hasLoadedPortalPage: Boolean = false
    private var mainFrameLoadFailed: Boolean = false
    private var pendingCameraPermissionRequest: PermissionRequest? = null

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
        super.attachBaseContext(LocaleHelper.onAttach(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityPortalBinding.inflate(layoutInflater)
        setContentView(binding.root)

        observeGatewayStatus()
        autoStartGatewayIfNeeded()

        setupBackNavigation()
        setupOfflineRetry()
        setupWebView()

        if (savedInstanceState == null) {
            binding.webView.loadUrl(PORTAL_URL)
        } else {
            val restored = binding.webView.restoreState(savedInstanceState)
            if (restored == null) {
                binding.webView.loadUrl(PORTAL_URL)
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

    private fun observeGatewayStatus() {
        isLocalServerRunning = WebService.STATUS.value == true
        localServerService.isActiveLiveData(this).observe(this) { running ->
            isLocalServerRunning = running
        }
        gatewayService.isActiveLiveData(this).observe(this) { running ->
            isGatewayWorkerRunning = running
        }
    }

    private fun isAnyGatewayRunning(): Boolean {
        if (WebService.STATUS.value == true || isLocalServerRunning) {
            return true
        }
        if (isGatewayWorkerRunning) {
            return true
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return false
        }
        return queryGatewayWorkerRunningSync()
    }

    private fun queryGatewayWorkerRunningSync(): Boolean {
        return try {
            val infos = WorkManager.getInstance(applicationContext)
                .getWorkInfosForUniqueWork(PullMessagesWorker.NAME)
                .get()
            infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        } catch (_: Throwable) {
            false
        }
    }

    private fun autoStartGatewayIfNeeded() {
        if (!hasSmsSendPermission()) {
            return
        }

        lifecycleScope.launch {
            val localRunning = WebService.STATUS.value == true
            val gatewayRunning = withContext(Dispatchers.IO) {
                queryGatewayWorkerRunningSync()
            }
            isLocalServerRunning = localRunning
            isGatewayWorkerRunning = gatewayRunning

            val anyRunning = localRunning || gatewayRunning
            val needsLocalStart = localServerSettings.enabled && !localRunning
            val needsGatewayStart = gatewaySettings.enabled && !gatewayRunning

            if (!anyRunning || needsLocalStart || needsGatewayStart) {
                try {
                    orchestratorService.start(applicationContext, false)
                } catch (e: Throwable) {
                    Log.w(TAG, "Failed to auto-start SMSGate service", e)
                }
            }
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
            binding.webView.loadUrl(PORTAL_URL)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.webView

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(false)
        }

        val bridge = TiyarBridge(
            activity = this,
            webView = webView,
            messagesService = messagesService,
            isGatewayRunning = ::isAnyGatewayRunning,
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

        const val PORTAL_URL = "https://mursl.tiyar.cc/office/login"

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
