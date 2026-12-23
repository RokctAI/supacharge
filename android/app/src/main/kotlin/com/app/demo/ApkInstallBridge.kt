package com.app.demo

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.File

/**
 * Opens Android's installer on an update APK that base_sdk's NewVersionSheet
 * downloaded into the cache dir. Only GitHub APK installs get there; the Play
 * AppBundle ships without REQUEST_INSTALL_PACKAGES. When the person has not
 * yet allowed this app to install apps, it opens that setting instead and
 * answers "needs_permission".
 *
 * It also runs the download itself through Android's DownloadManager
 * ("download", "status", "cancel"), so the file keeps coming while the app
 * is in the background or closed, picks up again after the network drops,
 * and shows its progress in a notification that Android draws (Ray
 * 2026-12-18). That notification is the system's, so it needs no
 * notification permission. The file lands in the app's own external files
 * folder (Download/), which needs no storage permission either.
 */
object ApkInstallBridge {

    const val CHANNEL = "rokct.base_sdk/apk_install"

    fun register(messenger: BinaryMessenger, activity: Activity) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "download" -> download(activity, call.argument("url"), call.argument("name"), call.argument("title"), result)
                "status" -> status(activity, call.argument<Number>("id")?.toLong(), result)
                "cancel" -> {
                    call.argument<Number>("id")?.toLong()?.let { downloads(activity).remove(it) }
                    result.success(null)
                }
                "install" -> install(activity, call.argument("path"), result)
                else -> result.notImplemented()
            }
        }
    }

    private fun downloads(context: Context) = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private fun updateDir(context: Context): File? = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)

    /** Starts the download; answers its id. An earlier file of the same name is removed first. */
    private fun download(activity: Activity, url: String?, name: String?, title: String?, result: MethodChannel.Result) {
        try {
            val dir = updateDir(activity)
            if (url == null || name == null || dir == null || name.contains('/') || !url.startsWith("https://")) {
                result.error("bad_request", "No update to download", null)
                return
            }
            File(dir, name).delete()
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(title ?: name)
                .setMimeType("application/vnd.android.package-archive")
                // Progress shows while it runs; the app opens the installer
                // itself when it is done, so no "complete" notification stays.
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, name)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
            result.success(downloads(activity).enqueue(request))
        } catch (e: Exception) {
            result.error("download_failed", e.message, null)
        }
    }

    /**
     * Where a download stands: state (pending, running, paused, done,
     * failed, or gone when Android no longer has it), bytes so far, total
     * bytes (-1 when the server gave none) and, when done, the file's path.
     */
    private fun status(activity: Activity, id: Long?, result: MethodChannel.Result) {
        if (id == null) {
            result.success(mapOf("state" to "gone"))
            return
        }
        try {
            downloads(activity).query(DownloadManager.Query().setFilterById(id)).use { c ->
                if (!c.moveToFirst()) {
                    result.success(mapOf("state" to "gone"))
                    return
                }
                val state = when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                    DownloadManager.STATUS_PENDING -> "pending"
                    DownloadManager.STATUS_RUNNING -> "running"
                    DownloadManager.STATUS_PAUSED -> "paused"
                    DownloadManager.STATUS_SUCCESSFUL -> "done"
                    else -> "failed"
                }
                val local = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
                result.success(
                    mapOf(
                        "state" to state,
                        "got" to c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                        "total" to c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                        "path" to local?.let { Uri.parse(it).path },
                    )
                )
            }
        } catch (e: Exception) {
            result.error("status_failed", e.message, null)
        }
    }

    /**
     * The address Android's installer reads the file at. An app shell that
     * still holds an older res/xml/apk_paths.xml does not share Download/;
     * the file then goes through the cache folder, which every version of
     * that list shares.
     */
    private fun shareable(activity: Activity, file: File): Uri {
        val authority = "${activity.packageName}.apkprovider"
        return try {
            FileProvider.getUriForFile(activity, authority, file)
        } catch (e: IllegalArgumentException) {
            val copy = File(activity.cacheDir, file.name)
            file.copyTo(copy, overwrite = true)
            FileProvider.getUriForFile(activity, authority, copy)
        }
    }

    private fun install(activity: Activity, path: String?, result: MethodChannel.Result) {
        try {
            val file = path?.let { File(it) }
            val inside = file != null && listOfNotNull(activity.cacheDir, updateDir(activity))
                .any { file.canonicalPath.startsWith(it.canonicalPath) }
            if (file == null || !file.exists() || !inside) {
                result.error("bad_path", "No update APK at that path", null)
                return
            }
            // Half a download, or a file damaged on the way: the installer
            // would only say "problem parsing the package".
            if (activity.packageManager.getPackageArchiveInfo(file.path, 0) == null) {
                result.error("bad_apk", "The update file is not a whole app", null)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !activity.packageManager.canRequestPackageInstalls()) {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                )
                result.success("needs_permission")
                return
            }
            val uri = shareable(activity, file)
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            result.success("started")
        } catch (e: Exception) {
            result.error("install_failed", e.message, null)
        }
    }
}
