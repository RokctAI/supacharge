package com.app.demo

import android.app.Activity
import android.content.Context
import android.content.Intent
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * One press: the app as the phone's assistant app, opened from any other app
 * by holding the assistant button. The phone's half of comms_sdk's OnePress
 * (one_press.dart); moved out of the Sticks app's SticksLauncherBridge on
 * 2026-12-22 for any app with someone to talk to. Built by Claude Duet.
 *
 * On its own this file gives an app nothing: a phone only lists an app as an
 * assistant when the app's own manifest has an entry for
 * android.intent.action.ASSIST, and Dart asks here only once the app has
 * switched one press on. What an app adds is in comms_sdk's
 * presentation/blind/AGENTS.md.
 *
 * Registered by base_sdk MainActivity's OPTIONAL_BRIDGES.
 */
object OnePressBridge {
    private const val CHANNEL = "rokct.comms_sdk/one_press"

    @JvmStatic
    fun register(messenger: BinaryMessenger, activity: Activity) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "launchAction" -> {
                    // Read once: a later resume must not open the app's page again.
                    val a = activity.intent?.action
                    if (a == Intent.ACTION_ASSIST) activity.intent?.action = Intent.ACTION_MAIN
                    result.success(a)
                }
                "openAssistSettings" -> result.success(openAssistSettings(activity))
                "isAssistant" -> result.success(isAssistant(activity))
                else -> result.notImplemented()
            }
        }
    }

    /**
     * Opens the phone's own assistant setting, where the app is
     * picked as the digital assistant app. Phones differ, so this walks a
     * list until one screen opens: the assistant and voice input page
     * (Pixel and most phones), then Default apps (which lists Digital
     * assistant app), then Settings itself. False only when none opened.
     */
    private fun openAssistSettings(activity: Activity): Boolean {
        val pages = listOf(
            android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS,
            android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            android.provider.Settings.ACTION_SETTINGS,
        )
        for (page in pages) {
            try {
                // No resolveActivity check first: Android 11's package
                // visibility can hide Settings from it, so just try.
                activity.startActivity(Intent(page))
                return true
            } catch (e: Exception) {
                // This phone has no such page, or refused it: try the next.
            }
        }
        return false
    }

    /**
     * True when the app is already the phone's digital assistant app, so
     * blind mode's setup can skip one press or say it worked. Android 10 and
     * up ask the role manager; older phones keep the choice in the
     * "assistant" secure setting as a component name.
     */
    private fun isAssistant(context: Context): Boolean {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val roles = context.getSystemService(android.app.role.RoleManager::class.java)
                roles?.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT) == true
            } else {
                val v = android.provider.Settings.Secure.getString(context.contentResolver, "assistant") ?: ""
                v.substringBefore('/') == context.packageName
            }
        } catch (e: Exception) {
            false
        }
    }
}
