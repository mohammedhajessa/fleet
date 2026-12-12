package com.fleet.dpc.feature.commands

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log

/** Only the device actions needed to request the two operator-controlled Settings screens. */
internal interface SettingsNavigator {
    fun hasAllFilesAccess(): Boolean
    /** Returns false only when Android has no activity for this intent. */
    fun openNotificationAccess(): Boolean
    fun openSettings(): Boolean
    fun openAllFilesForApp(): Boolean
    fun openAllFilesList(): Boolean
}

/**
 * Stateless per-command control flow; a fake navigator makes the fallback paths JVM-testable.
 * An acknowledgment means only that Android was asked to open Settings, not that a screen
 * actually appeared or that an operator granted notification or file access.
 */
internal class SettingsCommandHandler(private val navigator: SettingsNavigator) {
    fun handlers(): Map<String, CommandHandler> = mapOf(
        "open_notification_access_settings" to CommandHandler { _, _ -> openNotificationAccessSettings() },
        "open_all_files_access_settings" to CommandHandler { _, _ -> openAllFilesAccessSettings() },
    )

    private fun openNotificationAccessSettings() {
        if (!navigator.openNotificationAccess() && !navigator.openSettings()) {
            error(
                "this device has no notification access settings screen to open. " +
                    "Enable it manually in Android Settings, under Notification access",
            )
        }
    }

    private fun openAllFilesAccessSettings() {
        if (navigator.hasAllFilesAccess()) return
        if (navigator.openAllFilesForApp() || navigator.openAllFilesList()) return
        error(
            "this device has no All files access screen to open. Turn it on in Android " +
                "Settings under Apps, Special app access, All files access",
        )
    }
}

/** Framework adapter. Only ActivityNotFoundException triggers a fallback; other failures propagate. */
internal class AndroidSettingsNavigator(
    private val context: Context,
    private val allFilesAccess: () -> Boolean,
) : SettingsNavigator {
    private companion object {
        const val TAG = "CommandExecutor"
    }

    override fun hasAllFilesAccess(): Boolean = allFilesAccess().also { granted ->
        if (granted) Log.w(TAG, "openAllFilesAccessSettings: all files access is already granted")
    }

    override fun openNotificationAccess(): Boolean = try {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Log.w(TAG, "openNotificationAccessSettings: requested the notification access settings screen")
        true
    } catch (e: ActivityNotFoundException) {
        Log.w(TAG, "openNotificationAccessSettings: no notification access screen on this device", e)
        false
    }

    override fun openSettings(): Boolean = try {
        context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Log.w(TAG, "openNotificationAccessSettings: fell back to the main settings screen")
        true
    } catch (e: ActivityNotFoundException) {
        false
    }

    override fun openAllFilesForApp(): Boolean = openAllFiles(
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")),
    )

    override fun openAllFilesList(): Boolean = openAllFiles(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))

    private fun openAllFiles(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Log.w(TAG, "openAllFilesAccessSettings: opened the all files access screen")
        true
    } catch (e: ActivityNotFoundException) {
        Log.w(TAG, "openAllFilesAccessSettings: ${intent.action} is not available here", e)
        false
    }
}
