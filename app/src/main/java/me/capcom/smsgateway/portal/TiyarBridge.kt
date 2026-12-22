package me.capcom.smsgateway.portal

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import androidx.annotation.Keep
import com.aventrix.jnanoid.jnanoid.NanoIdUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.capcom.smsgateway.BuildConfig
import me.capcom.smsgateway.MainActivity
import me.capcom.smsgateway.data.entities.Message as DbMessage
import me.capcom.smsgateway.domain.EntitySource
import me.capcom.smsgateway.domain.MessageContent
import me.capcom.smsgateway.modules.messages.MessagesService
import me.capcom.smsgateway.modules.messages.data.Message as DomainMessage
import me.capcom.smsgateway.modules.messages.data.SendParams
import me.capcom.smsgateway.modules.messages.data.SendRequest
import me.capcom.smsgateway.modules.messages.exceptions.ConflictException
import me.capcom.smsgateway.modules.webhooks.WebHooksService
import me.capcom.smsgateway.modules.webhooks.WebhooksSettings
import me.capcom.smsgateway.modules.webhooks.domain.WebHookDTO
import me.capcom.smsgateway.modules.webhooks.domain.WebHookEvent
import org.json.JSONObject
import java.net.URL
import java.util.Date

@Keep
class TiyarBridge(
    private val activity: Activity,
    private val webView: WebView,
    private val messagesService: MessagesService,
    private val webHooksService: WebHooksService,
    private val webhooksSettings: WebhooksSettings,
    private val isGatewayRunning: () -> Boolean,
) {

    @JavascriptInterface
    fun isNativeApp(): Boolean = true

    @JavascriptInterface
    fun openSmsSettings() {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            activity.startActivity(Intent(activity, MainActivity::class.java))
        }
    }

    @JavascriptInterface
    fun printPage() {
        try {
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                webView.post {
                    try {
                        if (activity.isFinishing || activity.isDestroyed) return@post
                        if (!webView.isAttachedToWindow) {
                            Log.w(TAG, "printPage skipped: WebView is not attached to window")
                            Toast.makeText(
                                activity,
                                "تعذّر فتح نافذة الطباعة: WebView not attached",
                                Toast.LENGTH_LONG,
                            ).show()
                            return@post
                        }

                        val printManager =
                            activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager
                        if (printManager == null) {
                            Toast.makeText(
                                activity,
                                "خدمة الطباعة غير متوفرة في هذا الجهاز",
                                Toast.LENGTH_LONG,
                            ).show()
                            return@post
                        }

                        val printAdapter = webView.createPrintDocumentAdapter("Mursal_Document")
                        val attributes = PrintAttributes.Builder()
                            .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                            .setResolution(PrintAttributes.Resolution("mursal_pdf", "PDF", 300, 300))
                            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                            .build()

                        printManager.print("Mursal_Document", printAdapter, attributes)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Failed to open print dialog", t)
                        runCatching {
                            Toast.makeText(
                                activity,
                                "تعذّر فتح نافذة الطباعة: ${t.javaClass.simpleName}: ${t.message ?: ""}",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to dispatch printPage", t)
        }
    }

    @JavascriptInterface
    fun checkForUpdate() {
        try {
            AppUpdater.checkForUpdate(activity, manual = true)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to trigger manual update check", t)
        }
    }

    @JavascriptInterface
    fun getGatewayStatus(): String {
        val running = try {
            isGatewayRunning()
        } catch (_: Throwable) {
            false
        }
        return JSONObject()
            .put("running", running)
            .put("versionName", BuildConfig.VERSION_NAME)
            .toString()
    }

    /**
     * Enqueues a text SMS through SMSGate's internal [MessagesService.enqueueMessage]
     * pipeline (matching `POST /messages` in `MessagesRoutes`), preserving queueing,
     * send intervals, SIM selection, delivery reports, and webhook events.
     */
    @JavascriptInterface
    fun sendSms(payloadJson: String): String {
        return try {
            val json = JSONObject(payloadJson)

            val id = json.optNullableString("id")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: NanoIdUtils.randomNanoId()

            val phone = json.optNullableString("phone")?.trim().orEmpty()
            if (phone.isEmpty()) {
                return errorJson("phone is required")
            }

            val messageText = json.optNullableString("message").orEmpty()
            if (messageText.isEmpty()) {
                return errorJson("message is required")
            }

            val simNumber = json.optNullableInt("simNumber")
            if (simNumber != null && simNumber < 1) {
                return errorJson("SIM number cannot be less than 1")
            }

            val withDeliveryReport = json.optNullableBoolean("withDeliveryReport") ?: true

            val sendRequest = SendRequest(
                source = EntitySource.Local,
                message = DomainMessage(
                    id = id,
                    content = MessageContent.Text(messageText),
                    phoneNumbers = listOf(phone),
                    isEncrypted = false,
                    createdAt = Date(),
                ),
                params = SendParams(
                    withDeliveryReport = withDeliveryReport,
                    skipPhoneValidation = false,
                    simNumber = simNumber,
                    validUntil = null,
                    scheduleAt = null,
                    priority = DbMessage.PRIORITY_DEFAULT,
                ),
            )

            val enqueued = runBlocking(Dispatchers.IO) {
                messagesService.enqueueMessage(sendRequest)
            }

            JSONObject()
                .put("ok", true)
                .put("id", enqueued.message.id)
                .toString()
        } catch (_: ConflictException) {
            errorJson("Message with this id already exists")
        } catch (e: Throwable) {
            errorJson(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Registers or updates local webhook subscriptions and HMAC-SHA256 signing key
     * directly via [WebHooksService] and [WebhooksSettings] without HTTP Basic Auth.
     */
    @JavascriptInterface
    fun registerWebhooks(payloadJson: String): String {
        return try {
            val json = JSONObject(payloadJson)

            val url = json.optNullableString("url")?.trim().orEmpty()
            val hasValidHttpsUrl = url.startsWith("https://", ignoreCase = true) &&
                    URLUtil.isHttpsUrl(url) &&
                    runCatching { URL(url).host.isNotBlank() }.getOrDefault(false)
            if (!hasValidHttpsUrl) {
                return errorJson("url must be a valid https:// URL")
            }

            val eventsArray = json.optJSONArray("events")
                ?: return errorJson("events must be a non-empty array")
            if (eventsArray.length() == 0) {
                return errorJson("events must be a non-empty array")
            }

            val eventsByValue = WebHookEvent.values().associateBy { it.value }
            val parsedEvents = LinkedHashSet<WebHookEvent>()
            for (i in 0 until eventsArray.length()) {
                val rawEvent = if (eventsArray.isNull(i)) {
                    ""
                } else {
                    eventsArray.getString(i).trim()
                }
                val event = eventsByValue[rawEvent]
                    ?: return errorJson("Unsupported webhook event: $rawEvent")
                parsedEvents.add(event)
            }

            val secret = json.optNullableString("secret")?.trim()

            val registered = runBlocking(Dispatchers.IO) {
                if (!secret.isNullOrBlank()) {
                    webhooksSettings.import(mapOf(WebhooksSettings.SIGNING_KEY to secret))
                }

                val existingLocal = webHooksService.select(EntitySource.Local)
                var count = 0
                for (event in parsedEvents) {
                    val matching = existingLocal.filter { it.event == event && it.url == url }
                    val keepId = matching.firstOrNull()?.id

                    webHooksService.replace(
                        EntitySource.Local,
                        WebHookDTO(
                            id = keepId,
                            deviceId = null,
                            url = url,
                            event = event,
                            source = EntitySource.Local,
                        ),
                    )

                    matching.drop(1).forEach { duplicate ->
                        duplicate.id?.let { dupId ->
                            webHooksService.delete(EntitySource.Local, dupId)
                        }
                    }
                    count++
                }
                count
            }

            JSONObject()
                .put("ok", true)
                .put("registered", registered)
                .toString()
        } catch (e: Throwable) {
            errorJson(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun errorJson(reason: String): String {
        return JSONObject()
            .put("ok", false)
            .put("error", reason)
            .toString()
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return getString(key)
    }

    private fun JSONObject.optNullableInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        return when (val raw = get(key)) {
            is Number -> {
                val d = raw.toDouble()
                if (d.isNaN() || d.isInfinite() || d % 1.0 != 0.0) {
                    throw IllegalArgumentException("$key must be an integer")
                }
                d.toInt()
            }

            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) {
                    null
                } else {
                    trimmed.toIntOrNull()
                        ?: throw IllegalArgumentException("$key must be an integer")
                }
            }

            else -> throw IllegalArgumentException("$key must be an integer")
        }
    }

    private fun JSONObject.optNullableBoolean(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        return when (val raw = get(key)) {
            is Boolean -> raw
            is String -> raw.trim().toBooleanStrictOrNull()
                ?: throw IllegalArgumentException("$key must be a boolean")

            else -> throw IllegalArgumentException("$key must be a boolean")
        }
    }

    companion object {
        private const val TAG = "TiyarBridge"
        const val JS_INTERFACE_NAME = "TiyarApp"
    }
}
