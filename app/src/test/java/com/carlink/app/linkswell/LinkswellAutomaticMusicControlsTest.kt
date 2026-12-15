package com.carlink.app.linkswell

import android.app.Activity
import android.app.Application
import com.carlink.core.connection.Connection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 33], application = LinkswellAutomaticMusicControlsTest.TrackingApplication::class)
class LinkswellAutomaticMusicControlsTest {
    class TrackingApplication : Application() {
        val registrations = mutableListOf<ActivityLifecycleCallbacks>()
        override fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) {
            super.registerActivityLifecycleCallbacks(callback)
            registrations += callback
        }
        override fun unregisterActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) {
            super.unregisterActivityLifecycleCallbacks(callback)
            registrations.remove(callback)
        }
    }

    private val app get() = RuntimeEnvironment.getApplication() as TrackingApplication
    private fun connectionInstance(): Any? = ReflectionHelpers.getStaticField(Connection::class.java, "instance")

    @Test fun idleInstallAndPreferenceChangesDoNotCreateConnectionOrControls() {
        val before = connectionInstance()
        var created = 0
        val owner = LinkswellAutomaticMusicControls(app) {
            created++
            error("Idle installation must not construct controls or run native probes")
        }
        try {
            owner.install()
            owner.setEnabled(false)
            owner.setEnabled(true)
            assertTrue(app.registrations.contains(owner))
            assertSame(before, connectionInstance())
            assertEquals(0, created)
            assertNull(owner.result.value)
        } finally { owner.close() }
    }

    @Test fun ordinaryActivityLifecycleAndWindowFocusDoNotStartSourceSelection() {
        val before = connectionInstance()
        var created = 0
        val owner = LinkswellAutomaticMusicControls(app) {
            created++
            error("A non-projection screen must not construct music controls")
        }
        owner.install()
        val first = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            first.windowFocusChanged(true)
            first.windowFocusChanged(false)
            first.pause().stop().start().resume()
            first.windowFocusChanged(true)
            val second = Robolectric.buildActivity(Activity::class.java).setup().visible()
            second.windowFocusChanged(true)
            second.pause().stop().destroy()
            assertSame(before, connectionInstance())
            assertEquals(0, created)
            assertNull(owner.result.value)
        } finally {
            owner.close()
            first.pause().stop().destroy()
        }
    }

    @Test fun installationAndCleanupAreIdempotentAndClosedObserversStayUnregistered() {
        val before = connectionInstance()
        val registrations = app.registrations.toList()
        val owner = LinkswellAutomaticMusicControls(app) {
            error("Closed source observer must never create music controls")
        }
        owner.install()
        owner.install()
        assertEquals(1, app.registrations.count { it === owner })
        owner.close()
        owner.close()
        owner.install()
        assertEquals(registrations, app.registrations)
        val later = Robolectric.buildActivity(Activity::class.java).setup().visible()
        later.windowFocusChanged(true)
        later.pause().stop().destroy()
        assertSame(before, connectionInstance())
        assertNull(owner.result.value)
    }
}
