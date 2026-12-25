package com.ssc.transmitter

import android.app.ProgressDialog
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Checks the latest stable NSSC release and offers a checksum-verified APK
 * download. Installation is always handed to Android's package installer.
 */
class NsscUpdater(private val activity: SettingsActivity) {
    private val main = Handler(Looper.getMainLooper())
    private val apiUrl =
        "https://api.github.com/repos/KattySaurus/NSSC-System/releases/latest"

    data class Release(
        val versionCode: Long,
        val notes: String,
        val downloadUrl: String,
        val sha256: String
    )

    fun check() {
        android.widget.Toast.makeText(activity, "Checking for NSSC updates…", android.widget.Toast.LENGTH_SHORT).show()
        Thread({
            try {
                val connection = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12000
                    readTimeout = 12000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                    setRequestProperty("User-Agent", "NSSC-System-Updater")
                }
                val code = connection.responseCode
                if (code != 200) {
                    val detail = if (code == 404) {
                        "The development release could not be found. The GitHub repository may still be private."
                    } else "GitHub returned HTTP $code."
                    connection.disconnect()
                    throw IllegalStateException(detail)
                }
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                connection.disconnect()
                val json = JSONObject(body)
                if (json.optBoolean("prerelease", false) || json.optBoolean("draft", false)) {
                    throw IllegalStateException("The latest release is not a published stable release.")
                }
                val notes = json.optString("body", "")
                val version = Regex("NSSC_VERSION_CODE=(\\d+)").find(notes)
                    ?.groupValues?.get(1)?.toLongOrNull()
                    ?: throw IllegalStateException("Release metadata is missing its version code.")
                val expectedHash = Regex("NSSC_SHA256=([a-fA-F0-9]{64})").find(notes)
                    ?.groupValues?.get(1)?.lowercase()
                    ?: throw IllegalStateException("Release metadata is missing its SHA-256 checksum.")
                val assets = json.optJSONArray("assets")
                    ?: throw IllegalStateException("The release contains no APK assets.")
                var apkUrl: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url").takeIf { it.startsWith("https://") }
                        break
                    }
                }
                val release = Release(version, notes, apkUrl
                    ?: throw IllegalStateException("No downloadable APK was found."), expectedHash)
                val installedInfo = activity.packageManager.getPackageInfo(activity.packageName, 0)
                val installed = if (android.os.Build.VERSION.SDK_INT >= 28) installedInfo.longVersionCode else installedInfo.versionCode.toLong()
                main.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (release.versionCode <= installed) {
                        AlertDialog.Builder(activity)
                            .setTitle("NSSC is up to date")
                            .setMessage("Installed build: $installed\nLatest build: ${release.versionCode}")
                            .setPositiveButton("OK", null).show()
                    } else {
                        val summary = notes.substringAfter("\n\n", notes).take(1400)
                        AlertDialog.Builder(activity)
                            .setTitle("NSSC update available")
                            .setMessage("Build ${release.versionCode} is available (installed: $installed).\n\n$summary")
                            .setNegativeButton("Later", null)
                            .setPositiveButton("Download and install") { _, _ -> download(release) }
                            .show()
                    }
                }
            } catch (t: Throwable) {
                main.post {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        AlertDialog.Builder(activity)
                            .setTitle("Update check failed")
                            .setMessage(t.message ?: "Could not check for updates.")
                            .setPositiveButton("OK", null).show()
                    }
                }
            }
        }, "nssc-update-check").start()
    }

    private fun download(release: Release) {
        val cancelled = AtomicBoolean(false)
        val progress = ProgressDialog(activity).apply {
            setTitle("Downloading NSSC")
            setMessage("Downloading and verifying the update…")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            isIndeterminate = true
            setCancelable(true)
            setOnCancelListener { cancelled.set(true) }
            setButton(ProgressDialog.BUTTON_NEGATIVE, "Cancel") { _, _ -> cancelled.set(true) }
            show()
        }
        Thread({
            val target = File(activity.cacheDir, "updates/NSSC-update.apk")
            try {
                target.parentFile?.mkdirs()
                val connection = (URL(release.downloadUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "NSSC-System-Updater")
                }
                if (connection.responseCode !in 200..299) {
                    throw IllegalStateException("APK download failed: HTTP ${connection.responseCode}.")
                }
                val total = connection.contentLengthLong
                main.post {
                    if (total > 0) {
                        progress.isIndeterminate = false
                        progress.max = 1000
                    }
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var received = 0L
                connection.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled.get()) throw InterruptedException("Download cancelled.")
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            received += count
                            if (total > 0) {
                                val value = ((received * 1000L) / total).toInt().coerceIn(0, 1000)
                                main.post { if (progress.isShowing) progress.progress = value }
                            }
                        }
                    }
                }
                connection.disconnect()
                val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualHash.equals(release.sha256, ignoreCase = true)) {
                    throw SecurityException("The downloaded APK failed its SHA-256 check. It will not be installed.")
                }
                main.post {
                    if (progress.isShowing) progress.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed) install(target)
                }
            } catch (t: Throwable) {
                target.delete()
                main.post {
                    if (progress.isShowing) progress.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed && !cancelled.get()) {
                        AlertDialog.Builder(activity)
                            .setTitle("Download failed")
                            .setMessage(t.message ?: "Could not download the update.")
                            .setPositiveButton("OK", null).show()
                    }
                }
            }
        }, "nssc-update-download").start()
    }

    private fun install(apk: File) {
        if (android.os.Build.VERSION.SDK_INT >= 26 &&
            !activity.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle("Allow NSSC updates")
                .setMessage("Android needs permission to install updates downloaded by NSSC. Enable 'Allow from this source', return here, then check for updates again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open settings") { _, _ ->
                    activity.startActivity(Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")))
                }.show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                activity, "${activity.packageName}.updates", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (t: Throwable) {
            AlertDialog.Builder(activity)
                .setTitle("Cannot start installer")
                .setMessage(t.message ?: "Android could not open the package installer.")
                .setPositiveButton("OK", null).show()
        }
    }
}
