package com.carlink.app.launcher

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Default-home eligibility must reuse the receiver's existing visible task and privileges. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 33], application = Application::class)
class LauncherManifestTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val home = "com.carlink.app.ui.HomeActivity"

    private fun resolve(vararg categories: String): List<String> {
        val intent = Intent(Intent.ACTION_MAIN).setPackage(app.packageName)
        categories.forEach { intent.addCategory(it) }
        return app.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.name }
    }

    @Test fun androidHomeAndAppLauncherUseTheSameSingleExistingActivity() {
        assertEquals(listOf(home), resolve(Intent.CATEGORY_HOME))
        assertEquals(listOf(home), resolve(Intent.CATEGORY_LAUNCHER))
        assertEquals(listOf(home), resolve(Intent.CATEGORY_CAR_DOCK))
        val launcher = app.packageManager.getLaunchIntentForPackage(app.packageName)
        assertNotNull(launcher)
        assertEquals(ComponentName(app, home), launcher!!.component)
    }

    @Test fun homeAndLauncherCategoriesRemainSeparateSoCombinedIntentsDoNotMatch() {
        assertTrue(resolve(Intent.CATEGORY_HOME, Intent.CATEGORY_LAUNCHER).isEmpty())
        assertTrue(resolve(Intent.CATEGORY_HOME, Intent.CATEGORY_CAR_DOCK).isEmpty())
        assertTrue(resolve(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_CAR_DOCK).isEmpty())
    }

    @Test fun launcherKeepsOneVisibleTaskAndWaitsForCredentialStorageUnlock() {
        val pm = app.packageManager
        val receiver = pm.getActivityInfo(ComponentName(app, home), 0)
        val projection = pm.getActivityInfo(ComponentName(app, "com.shilapi.xcertplay.CarPlayHostActivity"), 0)
        assertTrue(receiver.exported)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, receiver.launchMode)
        assertFalse(receiver.directBootAware)
        assertFalse(receiver.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        assertTrue(projection.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        assertFalse(projection.exported)
        assertNotEquals(receiver.taskAffinity, projection.taskAffinity)
    }

    @Test fun claimingHomeAddsNoSystemSettingsBootOrHardwarePrivileges() {
        val permissions = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        // These are the existing wired receiver's merged permissions, including its two local
        // signature-protected receiver permissions. HOME eligibility needs no new permission.
        assertEquals(setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.CHANGE_NETWORK_STATE",
            "android.permission.RECORD_AUDIO",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.PACKAGE_USAGE_STATS",
            "${app.packageName}.USB_PERMISSION_RESULT",
            "android.permission.MODIFY_AUDIO_SETTINGS",
            "android.permission.MANAGE_OWN_CALLS",
            "android.permission.ACCESS_LOCAL_NETWORK",
            "android.permission.WAKE_LOCK",
            "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        ), permissions)
    }
}
