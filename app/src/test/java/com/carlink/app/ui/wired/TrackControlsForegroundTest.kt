package com.carlink.app.ui.wired

import android.app.Activity
import android.app.Application
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 33], application = Application::class)
class TrackControlsForegroundTest {
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    @Test fun pauseAndWindowFocusLossInvalidateTheWorkerLease(): Unit = runBlocking {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val view = View(controller.get())
        controller.get().setContentView(view)
        controller.windowFocusChanged(true)
        val owner = Owner().apply { lifecycle.currentState = Lifecycle.State.RESUMED }
        val changes = mutableListOf<Boolean>()
        val lease = TrackControlsForeground(view, owner.lifecycle, changes::add)
        try {
            assertFalse(lease.isVisible()) // Must not be usable before effects are installed.
            lease.observe()
            assertTrue(withContext(Dispatchers.IO) { lease.isVisible() })
            controller.windowFocusChanged(false)
            assertFalse(withContext(Dispatchers.IO) { lease.isVisible() })
            controller.windowFocusChanged(true)
            assertTrue(lease.isVisible())
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            assertFalse(withContext(Dispatchers.IO) { lease.isVisible() })
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            assertTrue(lease.isVisible())
        } finally { lease.close(); controller.pause().stop().destroy() }
        assertEquals(listOf(true, false, true, false, true, false), changes)
    }

    @Test fun detachingAndReattachingTheViewCannotLeaveStaleWindowEligibility() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val container = FrameLayout(controller.get())
        val view = View(controller.get())
        container.addView(view)
        controller.get().setContentView(container)
        controller.windowFocusChanged(true)
        val owner = Owner().apply { lifecycle.currentState = Lifecycle.State.RESUMED }
        val lease = TrackControlsForeground(view, owner.lifecycle)
        try {
            lease.observe()
            assertTrue(lease.isVisible())
            container.removeView(view)
            assertFalse(lease.isVisible())
            container.addView(view)
            assertTrue(lease.isVisible())
        } finally { lease.close(); controller.pause().stop().destroy() }
    }

    @Test fun disposalAndLaterLifecycleOrWindowEventsCannotReenableTheLease() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val view = View(controller.get())
        controller.get().setContentView(view)
        controller.windowFocusChanged(true)
        val owner = Owner().apply { lifecycle.currentState = Lifecycle.State.RESUMED }
        val lease = TrackControlsForeground(view, owner.lifecycle)
        lease.observe()
        assertTrue(lease.isVisible())
        lease.close()
        lease.close()
        controller.windowFocusChanged(false)
        controller.windowFocusChanged(true)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        lease.observe()
        assertFalse(lease.isVisible())
        controller.pause().stop().destroy()
    }
}
