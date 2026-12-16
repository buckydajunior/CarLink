package com.carlink.app.launcher

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import com.carlink.app.ui.HomeActivity

internal enum class HomeSelection { OUR_APP, OTHER, UNAVAILABLE }

/** User-managed Android Home choice and an explicit escape to the verified factory launcher. */
internal object LauncherAccess {
    val factoryHome = ComponentName("com.choiceway.index", "com.choiceway.index.Launcher")

    fun isHomeIntent(intent: Intent): Boolean =
        intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)

    /** Run off Main; never change preferred activities or query at boot. */
    fun selection(context: Context): HomeSelection = try {
        val target = context.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo
        if (target != null && target.packageName == context.packageName && target.name == HomeActivity::class.java.name) {
            HomeSelection.OUR_APP
        } else HomeSelection.OTHER
    } catch (_: RuntimeException) { HomeSelection.UNAVAILABLE }

    fun openHomeSettings(context: Context): Boolean {
        for (action in listOf(Settings.ACTION_HOME_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            Settings.ACTION_SETTINGS)) {
            if (start(context, Intent(action))) return true
        }
        return false
    }

    fun openFactoryHome(context: Context): Boolean = start(context,
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(factoryHome)
            .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) { false }
      catch (_: SecurityException) { false }
}
