package com.fujimanager.updates

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.os.Environment
import androidx.core.net.toUri

/**
 * Avvia il download dell'APK release tramite `DownloadManager` di sistema
 * (in `Download/`) oppure apre la pagina release GitHub nel browser.
 * Non richiede permessi extra nel Manifest.
 */
object AppUpdateDownloader {

    /**
     * @return `true` se il download è stato accodato in `DownloadManager`,
     *         `false` se aperto nel browser di fallback.
     */
    fun startDownload(context: Context, update: ReleaseUpdateInfo): Boolean {
        val apkUrl = update.apkDownloadUrl
        if (!apkUrl.isNullOrBlank()) {
            val downloadManager = context.getSystemService(DownloadManager::class.java)
            if (downloadManager != null) {
                val safeName = sanitizeApkFilename(
                    update.apkAssetName ?: "FujiManager-v${update.versionName}.apk"
                )
                val queued = runCatching {
                    val request = DownloadManager.Request(apkUrl.toUri())
                        .setTitle("FujiManager ${update.versionName}")
                        .setDescription("Download aggiornamento da GitHub Releases")
                        .setMimeType("application/vnd.android.package-archive")
                        .setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        )
                        .setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            safeName
                        )
                    downloadManager.enqueue(request)
                }.isSuccess
                if (queued) {
                    return true
                }
            }
        }

        openUrlInBrowser(context, update.preferredDownloadUrl)
        return false
    }

    fun openReleasePage(context: Context, update: ReleaseUpdateInfo) {
        openUrlInBrowser(context, update.htmlUrl)
    }

    private fun openUrlInBrowser(context: Context, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    private val UNSAFE_APK_NAME_REGEX = Regex("[^A-Za-z0-9._-]")

    private fun sanitizeApkFilename(raw: String): String {
        val clean = raw.replace(UNSAFE_APK_NAME_REGEX, "_")
        return if (clean.endsWith(".apk", ignoreCase = true)) clean else "$clean.apk"
    }
}
