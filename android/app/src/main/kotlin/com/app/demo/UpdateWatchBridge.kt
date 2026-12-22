package com.app.demo

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.OnNewIntentProvider
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Tells the person about a new release while the app is closed, like
 * Metrolist does (Ray 2026-12-20: "Metrolist 14.2.0 is ready. Tap to download
 * and install the update").
 *
 * base_sdk's NewVersionSheet only checks when the app is opened. For a copy
 * installed from GitHub (never a store install: the store updates those),
 * Dart calls "watch" once per start with the releases repo and the
 * notification's words in the person's language. That keeps a WorkManager
 * job ([UpdateCheckWorker]) that asks GitHub about twice a day, with a
 * network, and posts one notification per new version. A tap opens the app
 * with [EXTRA_OPEN_UPDATE]; Dart reads it with "takeOpened" and starts the
 * download at once.
 *
 * "unwatch" stops the job (a store install, or no repo). "clear" removes the
 * notification once the app is showing the update itself.
 */
object UpdateWatchBridge {

    const val CHANNEL = "rokct.base_sdk/update_watch"
    const val EXTRA_OPEN_UPDATE = "rokct.base_sdk.open_update"
    const val WORK = "rokct_update_check"
    const val PREFS = "rokct_update_watch"
    const val NOTIFICATION_ID = 0x5EED

    /** How often the job asks GitHub. */
    const val EVERY_HOURS = 12L

    /** Set when the notification's tap brought an already running app forward. */
    @Volatile
    private var openedWhileRunning = false

    fun register(messenger: BinaryMessenger, activity: Activity) {
        (activity as? OnNewIntentProvider)?.addOnNewIntentListener { intent ->
            if (intent.getBooleanExtra(EXTRA_OPEN_UPDATE, false)) {
                intent.removeExtra(EXTRA_OPEN_UPDATE)
                openedWhileRunning = true
            }
        }
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            try {
                when (call.method) {
                    "watch" -> {
                        watch(
                            activity.applicationContext,
                            call.argument("repo"),
                            call.argument("title"),
                            call.argument("body"),
                            call.argument("channel"),
                        )
                        result.success(true)
                    }
                    "unwatch" -> {
                        unwatch(activity.applicationContext)
                        result.success(null)
                    }
                    "clear" -> {
                        clearNotice(activity.applicationContext)
                        result.success(null)
                    }
                    "takeOpened" -> result.success(takeOpened(activity))
                    else -> result.notImplemented()
                }
            } catch (e: Exception) {
                result.error("update_watch_failed", e.message, null)
            }
        }
    }

    /** True once when the app was opened from the update notification. */
    private fun takeOpened(activity: Activity): Boolean {
        val intent = activity.intent
        val cold = intent?.getBooleanExtra(EXTRA_OPEN_UPDATE, false) == true
        if (cold) intent?.removeExtra(EXTRA_OPEN_UPDATE)
        val warm = openedWhileRunning
        openedWhileRunning = false
        return cold || warm
    }

    private fun watch(context: Context, repo: String?, title: String?, body: String?, channel: String?) {
        if (repo == null || !UpdateRelease.validRepo(repo)) {
            unwatch(context)
            return
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("repo", repo)
            .putString("title", title)
            .putString("body", body)
            .putString("channel", channel)
            .apply()
        // A notification for a version that is now installed (or older)
        // has done its job.
        val shown = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("notified", null)
        val current = currentVersion(context)
        if (shown != null && current != null && UpdateRelease.compare(shown, current) <= 0) {
            clearNotice(context)
        }
        val request = PeriodicWorkRequest.Builder(UpdateCheckWorker::class.java, EVERY_HOURS, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        // KEEP: the schedule survives each start; the job reads the words
        // and repo saved above every time it runs.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    private fun unwatch(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("repo").apply()
    }

    /** Removes the notice and the conversation shortcut behind it. */
    private fun clearNotice(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        try {
            ShortcutManagerCompat.removeLongLivedShortcuts(context, listOf(UPDATE_SHORTCUT))
        } catch (e: Exception) {
            // No shortcut, or a launcher that keeps none.
        }
    }

    fun currentVersion(context: Context): String? = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    } catch (e: Exception) {
        null
    }
}

/** The job behind [UpdateWatchBridge]: one look at GitHub, at most one notification. */
class UpdateCheckWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val context = applicationContext
        val prefs = context.getSharedPreferences(UpdateWatchBridge.PREFS, Context.MODE_PRIVATE)
        val repo = prefs.getString("repo", null) ?: return Result.success()
        if (!UpdateRelease.validRepo(repo)) return Result.success()
        val current = UpdateWatchBridge.currentVersion(context) ?: return Result.success()
        val latest = try {
            fetch(repo)?.let { UpdateRelease.newerApk(it, current) }
        } catch (e: Exception) {
            null
        } ?: return Result.success()
        // One notification per version, however often the job runs.
        if (prefs.getString("notified", null) == latest) return Result.success()
        // Notifications off (Android 13+ asks first): try again next time.
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return Result.success()
        if (post(context, latest, prefs.getString("title", null), prefs.getString("body", null), prefs.getString("channel", null))) {
            prefs.edit().putString("notified", latest).apply()
        }
        return Result.success()
    }

    private fun fetch(repo: String): String? {
        val conn = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (conn.responseCode != 200) null else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Posts the notice; false when Android would not show it (no permission). */
    private fun post(context: Context, version: String, title: String?, body: String?, channel: String?): Boolean {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "app_updates"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, channel ?: "App updates", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val app = context.applicationInfo.loadLabel(context.packageManager).toString()
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            putExtra(UpdateWatchBridge.EXTRA_OPEN_UPDATE, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        } ?: return false
        val tap = PendingIntent.getActivity(
            context,
            UpdateWatchBridge.NOTIFICATION_ID,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // The app's white silhouette, as FCM and comms_sdk use; the launcher
        // icon only when a shell has none.
        val icon = context.resources.getIdentifier("notification_icon", "drawable", context.packageName)
            .takeIf { it != 0 } ?: context.applicationInfo.icon
        val heading = UpdateRelease.title(title, app, version)
        val text = body ?: "Tap to download and install the update"
        // Drawn like the Sticks' own notifications (Ray 2026-12-20: "The
        // icons"): a conversation, so the phone shows the app's logo large
        // with the small icon at its corner and the header reads
        // "Sticks 1.2.46 is ready · Sticks · now". Older phones (or no
        // shortcut) get the plain notice with the same words.
        val shortcut = shortcut(context, heading)
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(icon)
            .setContentTitle(heading)
            .setContentText(text)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .apply {
                if (shortcut != null) {
                    val sender = Person.Builder().setName(heading).setKey(UPDATE_SHORTCUT).build()
                    val me = Person.Builder().setName(app).build()
                    setStyle(
                        NotificationCompat.MessagingStyle(me)
                            .setGroupConversation(false)
                            .addMessage(text, System.currentTimeMillis(), sender),
                    )
                    setShortcutId(shortcut)
                    setCategory(NotificationCompat.CATEGORY_MESSAGE)
                }
            }
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(UpdateWatchBridge.NOTIFICATION_ID, notification)
            true
        } catch (e: SecurityException) {
            false
        }
    }
}

/**
 * The long-lived shortcut that makes the notice a conversation (Android 11+),
 * with the app's own icon, as SticksNotifyBridge does for each Stick. Null
 * when it can't be made; the notice is then a plain one.
 */
internal const val UPDATE_SHORTCUT = "rokct_update_notice"

private fun shortcut(context: Context, label: String): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || label.isEmpty()) return null
    // The plain launch: the shortcut can show in the launcher's long-press
    // menu until the notice is cleared, and opening from there just opens the app.
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
    return try {
        val info = ShortcutInfoCompat.Builder(context, UPDATE_SHORTCUT)
            .setShortLabel(label)
            .setLongLived(true)
            .setPerson(Person.Builder().setName(label).setKey(UPDATE_SHORTCUT).build())
            .setIcon(IconCompat.createWithResource(context, context.applicationInfo.icon))
            .setIntent(launch.setAction(Intent.ACTION_MAIN))
            .build()
        ShortcutManagerCompat.pushDynamicShortcut(context, info)
        UPDATE_SHORTCUT
    } catch (e: Exception) {
        null
    }
}

/** The rules, without Android: kept apart so they can be tested on a plain JVM. */
object UpdateRelease {

    private val REPO = Regex("^[\\w.-]+/[\\w.-]+$")

    fun validRepo(repo: String) = REPO.matches(repo)

    /**
     * The newer version in GitHub's latest-release answer [json], when it is
     * newer than [current], is not a draft or prerelease and carries a phone
     * APK (not the debug one). Null otherwise. Same rule as base_sdk's
     * NewVersionCheck.decide for Android.
     */
    fun newerApk(json: String, current: String): String? {
        val release = JSONObject(json)
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null
        val tag = clean(release.optString("tag_name"))
        if (tag.isEmpty() || compare(tag, current) <= 0) return null
        val assets = release.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name").lowercase()
            val url = a.optString("browser_download_url")
            if (url.startsWith("https://") && name.endsWith(".apk") && !name.contains("debug")) return tag
        }
        return null
    }

    /** Dotted versions, as NewVersionCheck.compare: `1.2.13` beats `1.2.9`. */
    fun compare(a: String, b: String): Int {
        fun parts(v: String) = clean(v).split(Regex("[+-]")).first().split(".").map { it.toIntOrNull() ?: 0 }
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrNull(i) ?: 0) - (y.getOrNull(i) ?: 0)
            if (d != 0) return Integer.signum(d)
        }
        return 0
    }

    /** "{app} {version} is ready", filled in; English when Dart sent no words. */
    fun title(template: String?, app: String, version: String): String =
        (template ?: "{app} {version} is ready").replace("{app}", app).replace("{version}", version).trim()

    private fun clean(v: String) = v.trim().removePrefix("v").removePrefix("V")
}
