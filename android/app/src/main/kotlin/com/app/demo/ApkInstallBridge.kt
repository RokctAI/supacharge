package com.app.demo

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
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
 */
object ApkInstallBridge {

    const val CHANNEL = "rokct.base_sdk/apk_install"

    fun register(messenger: BinaryMessenger, activity: Activity) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            if (call.method != "install") {
                result.notImplemented()
                return@setMethodCallHandler
            }
            try {
                val path = call.argument<String>("path")
                val file = path?.let { File(it) }
                if (file == null || !file.exists() || !file.canonicalPath.startsWith(activity.cacheDir.canonicalPath)) {
                    result.error("bad_path", "No update APK at that path", null)
                    return@setMethodCallHandler
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !activity.packageManager.canRequestPackageInstalls()) {
                    activity.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                    )
                    result.success("needs_permission")
                    return@setMethodCallHandler
                }
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.apkprovider", file)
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
}
