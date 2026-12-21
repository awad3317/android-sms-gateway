package me.capcom.smsgateway.portal

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.webkit.URLUtil
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import me.capcom.smsgateway.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object AppUpdater {
    private const val TAG = "AppUpdater"

    const val VERSION_URL = "https://mursl.tiyar.cc/downloads/app-version.json"

    private const val CONNECT_TIMEOUT_MS = 8000
    private const val READ_TIMEOUT_MS = 8000
    private const val DOWNLOAD_TIMEOUT_MS = 30000
    private const val UPDATE_DIR_NAME = "updates"
    private const val UPDATE_APK_NAME = "mursal-update.apk"

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var isDownloading = false

    fun checkForUpdate(activity: Activity, manual: Boolean) {
        val activityRef = WeakReference(activity)
        executor.execute {
            var connection: HttpURLConnection? = null
            try {
                val url = URL(VERSION_URL)
                connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    useCaches = false
                    instanceFollowRedirects = true
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("Pragma", "no-cache")
                }

                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw IOException("HTTP $responseCode")
                }

                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)

                val remoteVersionCode = json.getInt("versionCode")
                val remoteVersionName = json.optString("versionName", "")
                    .trim()
                    .ifEmpty { remoteVersionCode.toString() }
                val apkUrl = json.optString("apkUrl", "").trim()
                val notes = if (json.has("notes") && !json.isNull("notes")) {
                    json.getString("notes").trim()
                } else {
                    ""
                }
                val force = json.optBoolean("force", false)

                if (remoteVersionCode > BuildConfig.VERSION_CODE) {
                    if (!isTrustedHttpsUrl(apkUrl)) {
                        throw IllegalArgumentException("Untrusted or invalid APK URL")
                    }

                    runOnActiveActivity(activityRef) { act ->
                        showUpdateDialog(act, remoteVersionName, apkUrl, notes, force)
                    }
                } else if (manual) {
                    runOnActiveActivity(activityRef) { act ->
                        Toast.makeText(
                            act,
                            "التطبيق محدّث لآخر إصدار (${BuildConfig.VERSION_NAME})",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Update check failed", t)
                if (manual) {
                    runOnActiveActivity(activityRef) { act ->
                        Toast.makeText(
                            act,
                            "تعذّر التحقق من التحديثات",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
    }

    private fun showUpdateDialog(
        activity: Activity,
        versionName: String,
        apkUrl: String,
        notes: String,
        force: Boolean,
    ) {
        try {
            val message = buildString {
                append("الإصدار المتاح: ")
                append(versionName)
                if (notes.isNotBlank()) {
                    append("\n\n")
                    append(notes)
                }
            }

            val builder = AlertDialog.Builder(activity)
                .setTitle("تحديث جديد لتطبيق مرسل")
                .setMessage(message)
                .setCancelable(!force)
                .setPositiveButton("تحديث الآن") { _, _ ->
                    downloadAndInstall(activity, apkUrl)
                }

            if (!force) {
                builder.setNegativeButton("لاحقاً", null)
            }

            builder.show()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to display update dialog", t)
        }
    }

    private fun downloadAndInstall(activity: Activity, apkUrl: String) {
        if (isDownloading) {
            return
        }
        isDownloading = true

        val activityRef = WeakReference(activity)
        val appContext = activity.applicationContext
        val progressUi = showProgressDialog(activity)

        executor.execute {
            var connection: HttpURLConnection? = null
            val updateDir = File(appContext.cacheDir, UPDATE_DIR_NAME)
            val apkFile = File(updateDir, UPDATE_APK_NAME)
            var downloadSucceeded = false

            try {
                if (!isTrustedHttpsUrl(apkUrl)) {
                    throw IllegalArgumentException("Untrusted or invalid APK URL")
                }

                if (!updateDir.exists() && !updateDir.mkdirs()) {
                    throw IOException("Failed to create updates cache directory")
                }
                if (apkFile.exists()) {
                    apkFile.delete()
                }

                connection = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = DOWNLOAD_TIMEOUT_MS
                    useCaches = false
                    instanceFollowRedirects = true
                }

                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw IOException("HTTP $responseCode")
                }

                if (!isTrustedHttpsUrl(connection.url.toString())) {
                    throw IllegalArgumentException("Redirected APK URL is not trusted")
                }

                val totalBytes = connection.contentLength.toLong()
                var downloadedBytes = 0L
                var lastPercent = -1

                connection.inputStream.use { input ->
                    FileOutputStream(apkFile, false).use { output ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloadedBytes += read

                            if (totalBytes > 0L) {
                                val percent = ((downloadedBytes * 100L) / totalBytes)
                                    .toInt()
                                    .coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    runOnActiveActivity(activityRef) {
                                        progressUi?.updateProgress(percent)
                                    }
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (!apkFile.exists() || apkFile.length() == 0L) {
                    throw IOException("Downloaded APK is empty")
                }

                downloadSucceeded = true
            } catch (t: Throwable) {
                Log.e(TAG, "APK download failed", t)
                runCatching {
                    if (apkFile.exists()) {
                        apkFile.delete()
                    }
                }
                runOnActiveActivity(activityRef) { act ->
                    progressUi?.dismiss()
                    Toast.makeText(
                        act,
                        "تعذّر تحميل التحديث",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } finally {
                runCatching { connection?.disconnect() }
                isDownloading = false
            }

            if (downloadSucceeded) {
                runOnActiveActivity(activityRef) { act ->
                    progressUi?.dismiss()
                    installApk(act, apkFile)
                }
            }
        }
    }

    private fun installApk(activity: Activity, apkFile: File) {
        try {
            if (activity.isFinishing || activity.isDestroyed) return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !activity.packageManager.canRequestPackageInstalls()
            ) {
                Toast.makeText(
                    activity,
                    "يرجى السماح لتطبيق مرسل بتثبيت التحديثات ثم أعد المحاولة",
                    Toast.LENGTH_LONG,
                ).show()

                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}"),
                )
                activity.startActivity(settingsIntent)
                return
            }

            val apkUri = FileProvider.getUriForFile(
                activity,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to launch APK installer", t)
            runCatching {
                Toast.makeText(
                    activity,
                    "تعذّر فتح مثبّت التحديث",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun showProgressDialog(activity: Activity): DownloadProgressUi? {
        return try {
            if (activity.isFinishing || activity.isDestroyed) return null

            val density = activity.resources.displayMetrics.density
            val paddingH = (24 * density).toInt()
            val paddingV = (16 * density).toInt()
            val gap = (12 * density).toInt()

            val statusText = TextView(activity).apply {
                text = "جاري تحميل التحديث... 0%"
                textSize = 15f
                setTextColor(Color.DKGRAY)
            }

            val progressBar = ProgressBar(
                activity,
                null,
                android.R.attr.progressBarStyleHorizontal,
            ).apply {
                max = 100
                progress = 0
                isIndeterminate = true
            }

            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(paddingH, paddingV, paddingH, paddingV)
                addView(statusText)
                addView(
                    progressBar,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = gap
                    },
                )
            }

            val dialog = AlertDialog.Builder(activity)
                .setTitle("تحديث تطبيق مرسل")
                .setView(container)
                .setCancelable(false)
                .create()
            dialog.show()

            DownloadProgressUi(dialog, statusText, progressBar)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to show download progress dialog", t)
            null
        }
    }

    private fun isTrustedHttpsUrl(rawUrl: String): Boolean {
        if (!rawUrl.startsWith("https://", ignoreCase = true)) return false
        if (!URLUtil.isHttpsUrl(rawUrl)) return false
        val host = runCatching { URL(rawUrl).host?.lowercase() }.getOrNull() ?: return false
        return host == "tiyar.cc" || host.endsWith(".tiyar.cc")
    }

    private inline fun runOnActiveActivity(
        activityRef: WeakReference<Activity>,
        crossinline block: (Activity) -> Unit,
    ) {
        val activity = activityRef.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    block(activity)
                }
            }
        }
    }

    private class DownloadProgressUi(
        private val dialog: AlertDialog,
        private val statusText: TextView,
        private val progressBar: ProgressBar,
    ) {
        fun updateProgress(percent: Int) {
            runCatching {
                progressBar.isIndeterminate = false
                progressBar.progress = percent
                statusText.text = "جاري تحميل التحديث... $percent%"
            }
        }

        fun dismiss() {
            runCatching {
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
            }
        }
    }
}
