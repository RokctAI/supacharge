package com.app.demo

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * One look for every app's notifications (Ray 2026-12-20: "Can that look be
 * the standard all app use?", "If in comms or base SDK not in agent they all
 * get it", "Every SDK has jurisdiction": notifications are comms_sdk's;
 * built by Claude Duet).
 *
 * On Android 11 and newer a notice is drawn as a conversation: the app's own
 * logo shows large with its small notification icon at the corner, and the
 * header reads "<name> · <app> · now". That needs a long-lived shortcut with
 * the app's launcher icon, which only native code can make, so it lives in
 * comms_sdk's template and is used by:
 *
 * - comms_sdk's LocalNotifications (alerts, pushes shown while the app is
 *   open, reminders), through the `rokct.comms_sdk/notify_look` channel
 *   (comms_sdk's Dart NotifyLook).
 * - SticksNotifyBridge (agent_sdk): each Stick's chat, with the Stick's own
 *   drawing in place of the logo.
 *
 * base_sdk's update notice (UpdateWatchBridge) draws the same look itself:
 * base_sdk's template must compile in an app composed without comms_sdk.
 * Registered by base_sdk MainActivity's OPTIONAL_BRIDGES.
 *
 * Each conversation stands by itself in the shade ([alone]). Android takes the
 * small icon and the app's name off notices that share a group and puts them
 * on a heading above it, so a group would undo the look as soon as two people
 * write (Ray 2026-12-28: "Did notification reverted back to this").
 *
 * Android 10 and older, or a launcher that takes no shortcuts, get the plain
 * notice with the same words: [conversation] returns null and nothing else
 * changes.
 */
object NotifyLook {
    private const val CHANNEL = "rokct.comms_sdk/notify_look"

    /** Shortcut ids made for comms_sdk's notices start with this. */
    const val PREFIX = "rokct_look."

    @JvmStatic
    fun register(messenger: BinaryMessenger, activity: Activity) {
        val app = activity.applicationContext
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "conversation" -> {
                    val key = call.argument<String>("key") ?: ""
                    val name = call.argument<String>("name") ?: ""
                    val id = if (key.isEmpty()) null else conversation(app, PREFIX + key, name)
                    result.success(id?.let { mapOf("id" to it, "app" to appName(app)) })
                }
                "forget" -> {
                    val keys = call.argument<List<String>>("keys").orEmpty()
                    forget(app, keys.map { PREFIX + it })
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
    }

    /**
     * The status-bar icon: the app's white-on-transparent notification_icon,
     * which every app shell ships (its pushes use the same one). The launcher
     * icon is in colour and Android would draw it as a flat shape, so it is
     * only the fallback for a shell without the file.
     */
    @JvmStatic
    fun smallIcon(context: Context): Int {
        val id = context.resources.getIdentifier("notification_icon", "drawable", context.packageName)
        return if (id != 0) id else context.applicationInfo.icon
    }

    /** The app's own name, as the launcher shows it. */
    @JvmStatic
    fun appName(context: Context): String =
        context.applicationInfo.loadLabel(context.packageManager).toString()

    /**
     * The group of a notice in conversation [shortcut]: its own, never shared
     * and without a heading. Android gathers four notices without any group
     * under a heading of its own, so none is left without one.
     */
    @JvmStatic
    fun alone(shortcut: String): String = "alone.$shortcut"

    /** Who a notice is from: [name], kept apart from other senders by [key]. */
    @JvmStatic
    fun person(name: String, key: String): Person = Person.Builder().setName(name).setKey(key).build()

    /**
     * Makes (or refreshes) the long-lived shortcut [id] that turns a
     * notification into a conversation headed by [name]. Its large picture is
     * [face], the drawing of whoever writes, or without one the app's own
     * launcher icon. Opening it just opens the app.
     * Returns [id] for setShortcutId, or null below Android 11 or when the
     * shortcut can't be made; the notice is then a plain one.
     */
    @JvmStatic
    @JvmOverloads
    fun conversation(context: Context, id: String, name: String, person: Person = person(name, id), face: IconCompat? = null): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || id.isEmpty() || name.isEmpty()) return null
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        val logo = IconCompat.createWithResource(context, context.applicationInfo.icon)
        // A picture that the phone refuses must not cost the look.
        return (if (face == null) null else push(context, id, name, person, face, launch)) ?: push(context, id, name, person, logo, launch)
    }

    private fun push(context: Context, id: String, name: String, person: Person, icon: IconCompat, launch: Intent): String? =
        try {
            val info = ShortcutInfoCompat.Builder(context, id)
                .setShortLabel(name)
                .setLongLived(true)
                .setPerson(person)
                .setIcon(icon)
                .setIntent(launch.setAction(Intent.ACTION_MAIN))
                .build()
            ShortcutManagerCompat.pushDynamicShortcut(context, info)
            id
        } catch (e: Exception) {
            null
        }

    /**
     * Draws a one-message notice in the shared look: [text] from [sender]
     * ([name]), in the conversation [shortcut]. With no shortcut (an older
     * phone) the builder is left as it is, so it shows the plain notice.
     */
    @JvmStatic
    fun apply(
        builder: NotificationCompat.Builder,
        context: Context,
        shortcut: String?,
        name: String,
        text: String,
        at: Long = System.currentTimeMillis(),
    ): NotificationCompat.Builder {
        if (shortcut == null) return builder
        val me = Person.Builder().setName(appName(context)).build()
        return builder
            .setStyle(
                NotificationCompat.MessagingStyle(me)
                    .setGroupConversation(false)
                    .addMessage(text, at, person(name, shortcut)),
            )
            .setShortcutId(shortcut)
            .setGroup(alone(shortcut))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
    }

    /** Removes the conversation shortcuts [ids] (their notices were cleared). */
    @JvmStatic
    fun forget(context: Context, ids: List<String>) {
        if (ids.isEmpty()) return
        try {
            ShortcutManagerCompat.removeLongLivedShortcuts(context, ids)
        } catch (e: Exception) {
            // No shortcut, or a launcher that keeps none.
        }
    }
}
