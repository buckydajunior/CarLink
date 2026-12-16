package com.carlink.app.launcher

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings
import com.carlink.app.ui.HomeActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 33], application = Application::class)
class LauncherAccessTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        val launches = mutableListOf<Intent>()
        var failure: (Intent) -> RuntimeException? = { null }
        var packageManagerReads = 0
        var packageManagerFailure: RuntimeException? = null
        override fun getPackageManager(): PackageManager {
            packageManagerReads++
            packageManagerFailure?.let { throw it }
            return super.getPackageManager()
        }
        override fun startActivity(intent: Intent) {
            launches += Intent(intent)
            failure(intent)?.let { throw it }
        }
    }

    @Test fun homeSettingsIsPreferredAndNoFallbackIsLaunchedAfterSuccess() {
        val context = RecordingContext(app)
        assertTrue(LauncherAccess.openHomeSettings(context))
        assertEquals(listOf(Settings.ACTION_HOME_SETTINGS), context.launches.map { it.action })
        val intent = context.launches.single()
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertNull(intent.component)
        assertNull(intent.categories)
        assertNull(intent.extras)
        assertEquals(0, context.packageManagerReads)
    }

    @Test fun unavailableHomeSettingsFallsBackToDefaultAppSettings() {
        val context = RecordingContext(app)
        context.failure = { if (it.action == Settings.ACTION_HOME_SETTINGS) ActivityNotFoundException() else null }
        assertTrue(LauncherAccess.openHomeSettings(context))
        assertEquals(listOf(Settings.ACTION_HOME_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            context.launches.map { it.action })
        assertTrue(context.launches.all { it.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0 })
    }

    @Test fun deniedOrMissingSpecializedSettingsFallsBackToGeneralSettingsInOrder() {
        val context = RecordingContext(app)
        context.failure = {
            when (it.action) {
                Settings.ACTION_HOME_SETTINGS -> SecurityException()
                Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS -> ActivityNotFoundException()
                else -> null
            }
        }
        assertTrue(LauncherAccess.openHomeSettings(context))
        assertEquals(listOf(Settings.ACTION_HOME_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            Settings.ACTION_SETTINGS), context.launches.map { it.action })
    }

    @Test fun allUnavailableSettingsStopAfterThreeAttempts() {
        val context = RecordingContext(app)
        context.failure = { ActivityNotFoundException() }
        assertFalse(LauncherAccess.openHomeSettings(context))
        assertEquals(listOf(Settings.ACTION_HOME_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            Settings.ACTION_SETTINGS), context.launches.map { it.action })
        assertEquals(3, context.launches.size)
        assertEquals(0, context.packageManagerReads)
    }

    @Test fun returningToFactoryLauncherUsesItsExactComponentEvenWhenWeAreDefaultHome() {
        val context = RecordingContext(app)
        setHome(target(app.packageName, HomeActivity::class.java.name))
        assertEquals(HomeSelection.OUR_APP, LauncherAccess.selection(app))
        assertTrue(LauncherAccess.openFactoryHome(context))
        val intent = context.launches.single()
        assertEquals(LauncherAccess.factoryHome, intent.component)
        assertEquals("com.choiceway.index", intent.component!!.packageName)
        assertEquals("com.choiceway.index.Launcher", intent.component!!.className)
        assertEquals(Intent.ACTION_MAIN, intent.action)
        assertEquals(setOf(Intent.CATEGORY_LAUNCHER), intent.categories)
        assertFalse(intent.hasCategory(Intent.CATEGORY_HOME))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED != 0)
        assertEquals(0, context.packageManagerReads) // No implicit HOME/getLaunchIntent lookup can select ourselves.
    }

    @Test fun factoryLauncherDenialOrAbsenceNeverFallsBackToImplicitHome() {
        for (error in listOf(SecurityException(), ActivityNotFoundException())) {
            val context = RecordingContext(app)
            context.failure = { error }
            assertFalse(LauncherAccess.openFactoryHome(context))
            assertEquals(1, context.launches.size)
            assertEquals(LauncherAccess.factoryHome, context.launches.single().component)
            assertFalse(context.launches.single().hasCategory(Intent.CATEGORY_HOME))
            assertEquals(0, context.packageManagerReads)
        }
    }

    @Test fun selectionRequiresOurExactHomeComponentAndRecognizesOtherOrUnselectedHomes() {
        val context = RecordingContext(app)
        setHome(target(app.packageName, HomeActivity::class.java.name))
        assertEquals(HomeSelection.OUR_APP, LauncherAccess.selection(context))

        for (other in listOf(target(app.packageName, "com.carlink.app.OtherActivity"),
            target("com.choiceway.index", "com.choiceway.index.Launcher"),
            target("android", "com.android.internal.app.ResolverActivity"), null)) {
            setHome(other)
            assertEquals(HomeSelection.OTHER, LauncherAccess.selection(context))
        }
        assertTrue(context.launches.isEmpty())
        assertEquals(5, context.packageManagerReads)
    }

    @Test fun packageManagerFailuresReportUnavailableWithoutStartingAnything() {
        for (failure in listOf(SecurityException(), IllegalStateException())) {
            val context = RecordingContext(app)
            context.packageManagerFailure = failure
            assertEquals(HomeSelection.UNAVAILABLE, LauncherAccess.selection(context))
            assertTrue(context.launches.isEmpty())
            assertEquals(1, context.packageManagerReads)
        }
    }

    @Test fun onlyMainHomeIntentsRequestHomeNavigation() {
        assertTrue(LauncherAccess.isHomeIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)))
        assertTrue(LauncherAccess.isHomeIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            .addCategory(Intent.CATEGORY_DEFAULT)))
        for (intent in listOf(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_CAR_DOCK),
            Intent(Intent.ACTION_MAIN).putExtra("page", "settings"),
            Intent(Intent.ACTION_MAIN), Intent(Intent.ACTION_VIEW).addCategory(Intent.CATEGORY_HOME),
            Intent().addCategory(Intent.CATEGORY_HOME))) {
            assertFalse(LauncherAccess.isHomeIntent(intent))
        }
    }

    private fun target(packageName: String, name: String) = ResolveInfo().apply {
        activityInfo = ActivityInfo().also {
            it.packageName = packageName
            it.name = name
            it.enabled = true
            it.exported = true
            it.applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                enabled = true
                flags = ApplicationInfo.FLAG_INSTALLED
            }
        }
    }

    private fun setHome(info: ResolveInfo?) {
        val pm = shadowOf(app.packageManager)
        // Clear only this sandbox's manifest HOME candidate so fixture resolution is unambiguous.
        // No preferred-activity or actual device setting is changed.
        pm.clearIntentFilterForActivity(ComponentName(app, HomeActivity::class.java))
        pm.setResolveInfosForIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            listOfNotNull(info))
    }
}
