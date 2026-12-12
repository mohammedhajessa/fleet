package com.fleet.dpc.feature.commands

import android.content.Context
import android.content.Intent
import org.json.JSONObject

/** Preparing the intent is distinct from starting it: only startActivity was caught by the legacy command. */
internal fun interface AppLauncher {
    fun prepareLaunch(packageName: String): () -> Unit
}

/** Uses the facade's existing package check, shared with the other app-management commands. */
internal class LaunchAppCommandHandler(
    private val requirePackage: (JSONObject) -> String,
    private val launcher: AppLauncher,
) : CommandHandler {
    override fun execute(payload: JSONObject, uuid: String) {
        val packageName = requirePackage(payload)
        val start = launcher.prepareLaunch(packageName)
        try {
            start()
        } catch (e: Exception) {
            error("could not launch $packageName: ${e.message}")
        }
    }
}

/** Android-only adapter; resolver and flag failures are intentionally outside the handler's start catch. */
internal class AndroidAppLauncher(private val context: Context) : AppLauncher {
    override fun prepareLaunch(packageName: String): () -> Unit {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: error("$packageName has no launcher activity")
        // Commands execute outside an Activity context.
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return { context.startActivity(intent) }
    }
}
