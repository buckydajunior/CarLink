package com.carlink.app.ui

import android.app.Application
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.Bundle
import android.os.UserManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import com.carlink.app.entry.HomeLauncher
import com.carlink.app.launcher.LauncherAccess
import com.carlink.app.CarLinkApplication
import com.carlink.app.R
import com.carlink.app.ui.theme.RenderingMode
import com.carlink.core.connection.AdapterEvent
import com.carlink.core.connection.Connection
import com.carlink.core.connection.CarLinkCore
import com.carlink.core.connection.CarLinkHost
import com.carlink.core.connection.EngineAdapter
import com.carlink.core.connection.SessionManager
import com.carlink.core.connection.SessionPlan
import com.carlink.core.connection.SessionRequest
import com.carlink.core.entry.UsbWatcher
import com.carlink.core.entry.AfterUserUnlock
import com.shilapi.xcertplay.CarPlayHostActivity
import com.shilapi.xcertplay.CarPlayHostIntegration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadows.ShadowLog
import kotlinx.coroutines.CoroutineDispatcher
import java.lang.reflect.Proxy
import java.lang.reflect.Modifier
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/** Real Home lifecycle/intent handling, with a fake connected engine and no USB hardware. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 29], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HomeProjectionHandoffTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var session: SessionManager
    private lateinit var engineEvents: (AdapterEvent) -> Unit
    private var starts = 0
    private var stops = 0
    private var engineRunning = false
    private val activities = mutableListOf<ActivityController<HomeActivity>>()
    private lateinit var hostRegistry: Any
    private lateinit var hostType: Class<*>
    private lateinit var projectionHost: Any

    @Before fun prepare() {
        // AndroidX caches its first Application across these Robolectric test instances.
        // A real process has one Application; each test gets a fresh one and must use its own.
        val factory = ViewModelProvider.AndroidViewModelFactory::class.java
        factory.declaredFields.single { it.type == factory && Modifier.isStatic(it.modifiers) }
            .apply { isAccessible = true }.set(null, null)
        // Match the installed app's own signature grant used by pre-33 NOT_EXPORTED receivers.
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        UiPreferences(app).renderingMode = RenderingMode.LITE
        session = SessionManager(
            adapter = object : EngineAdapter {
                override fun hasSession() = engineRunning
                override fun start(plan: SessionPlan, listener: (AdapterEvent) -> Unit) {
                    starts++
                    engineRunning = true
                    engineEvents = listener
                }
                override fun stop(onStopped: () -> Unit) { stops++; engineRunning = false; onStopped() }
            },
            environment = object : SessionManager.Environment {
                override fun preflight(request: SessionRequest) = emptyList<com.carlink.core.connection.Problem>()
                override fun usbPhonePresent() = true
                override fun returnHome() = Unit
                override fun log(message: String) = Unit
            },
            applySettings = {}, worker = { it.run() },
        )
        ReflectionHelpers.setStaticField(Connection::class.java, "instance", session)
        ReflectionHelpers.setStaticField(UsbWatcher::class.java, "instance", null)
        val registry = Class.forName("com.shilapi.xcertplay.HostSessions")
        hostRegistry = registry.getField("INSTANCE").get(null)
        hostType = Class.forName("com.shilapi.xcertplay.HostSessions\$Host")
        projectionHost = Proxy.newProxyInstance(hostType.classLoader, arrayOf(hostType)) { _, method, _ ->
            when (method.name) {
                "getEnded" -> false
                "retryNow", "setInterfaceSizeLive" -> false
                else -> null
            }
        }
        registry.getDeclaredMethod("opened", hostType).invoke(hostRegistry, projectionHost)
        assertTrue(CarPlayHostIntegration.hasSession())
        session.connectUsb(); idle()
    }

    @After fun cleanup() {
        activities.asReversed().forEach { it.pause().stop().destroy() }
        UsbWatcher.get(app).stop()
        session.stop(); idle()
        hostRegistry.javaClass.getDeclaredMethod("closed", hostType).invoke(hostRegistry, projectionHost)
        ReflectionHelpers.setStaticField(Connection::class.java, "instance", null)
        ReflectionHelpers.setStaticField(UsbWatcher::class.java, "instance", null)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun home(usbStartup: Boolean = true): ActivityController<HomeActivity> =
        Robolectric.buildActivity(HomeActivity::class.java,
            if (usbStartup) HomeActivity.usbStartupIntent(app) else HomeActivity.intent(app))
            .also(activities::add).create().start().visible()
    private fun launcherIntent(): Intent = HomeActivity.intent(app)
        .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    private fun vm(activity: HomeActivity) = ViewModelProvider(activity)[CarLinkViewModel::class.java].also {
        assertSame("The ViewModel must use this test's current Application", app, it.getApplication<Application>())
    }
    private fun exportVm(activity: HomeActivity) = ViewModelProvider(activity)[LogExportViewModel::class.java]
    private fun readyHome(controller: ActivityController<HomeActivity>) {
        vm(controller.get()).onRouteShown(Route.HOME)
        controller.resume(); idle()
        assertEquals(Lifecycle.State.RESUMED, controller.get().lifecycle.currentState)
    }
    private fun connected() { engineEvents(AdapterEvent.Connected); idle() }
    private fun launches(): List<Intent> = buildList {
        val shadow = shadowOf(app)
        while (true) add(shadow.nextStartedActivity ?: break)
    }
    private fun projections() = launches().filter { it.component?.className == CarPlayHostActivity::class.java.name }
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test fun aPreparedLogCannotOpenThePickerBehindAStoppedHome() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        val worker = QueuedLogWorker()
        val export = exportVm(controller.get()).apply {
            workerDispatcher = worker
            onRouteShown(Route.SETTINGS)
        }
        export.saveToUsb()
        assertEquals(LogExportStage.PREPARING, export.ui.value.stage)
        controller.pause().stop(); idle()
        worker.completeNext(); idle()
        assertEquals(LogExportStage.CHOOSING, export.ui.value.stage)
        assertNull(shadowOf(controller.get()).peekNextStartedActivityForResult())

        controller.start(); idle()
        assertNull("STARTED alone must not launch external UI", shadowOf(controller.get()).peekNextStartedActivityForResult())
        controller.resume(); idle()
        val picker = shadowOf(controller.get()).nextStartedActivityForResult
            ?: throw AssertionError("Save did not launch a document picker")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, picker.intent.action)
        assertTrue(picker.intent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals("text/plain", picker.intent.type)
        assertNotNull(picker.intent.getStringExtra(Intent.EXTRA_TITLE))
        assertNull(export.requests.value)
        assertNull("A delivered request is one-shot", shadowOf(controller.get()).peekNextStartedActivityForResult())
    }

    @Test fun navigatingAwayBeforeWorkerDeliveryDiscardsThePendingPicker() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        val worker = QueuedLogWorker()
        val export = exportVm(controller.get()).apply {
            workerDispatcher = worker
            onRouteShown(Route.SETTINGS)
        }
        export.saveToUsb()
        // The snapshot finishes on IO, but its continuation has not reached main yet.
        worker.completeNext()
        export.onRouteShown(Route.ABOUT)
        idle()
        assertEquals(LogExportStage.IDLE, export.ui.value.stage)
        assertNull(export.requests.value)
        assertNull(shadowOf(controller.get()).peekNextStartedActivityForResult())

        export.onRouteShown(Route.SETTINGS)
        controller.pause().stop().start().resume(); idle()
        assertNull("Returning later must not replay the cancelled Save", shadowOf(controller.get()).peekNextStartedActivityForResult())
    }

    @Test fun recreationAndPickerCancellationKeepTheSamePreparedFilenameForRetry() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        val worker = QueuedLogWorker()
        val export = exportVm(controller.get()).apply {
            workerDispatcher = worker
            onRouteShown(Route.SETTINGS)
        }
        export.saveToUsb()
        worker.completeNext(); idle()
        val picker = shadowOf(controller.get()).nextStartedActivityForResult
            ?: throw AssertionError("Save did not launch a document picker")
        val filename = picker.intent.getStringExtra(Intent.EXTRA_TITLE)
        assertNotNull(filename)

        controller.recreate(); idle()
        assertSame("An Android recreation retains the export operation's ViewModel", export, exportVm(controller.get()))
        shadowOf(controller.get()).callOnActivityResult(picker.requestCode, Activity.RESULT_CANCELED, null)
        idle()
        assertEquals(LogExportStage.CANCELLED, export.ui.value.stage)
        assertNull("A recreated Home must not launch a second picker automatically", shadowOf(controller.get()).peekNextStartedActivityForResult())

        export.onRouteShown(Route.SETTINGS)
        export.saveToUsb()
        worker.completeNext(); idle()
        val retry = shadowOf(controller.get()).nextStartedActivityForResult
            ?: throw AssertionError("Retry did not launch a document picker")
        assertEquals("Retry keeps the pre-picker report instead of recapturing newer events",
            filename, retry.intent.getStringExtra(Intent.EXTRA_TITLE))
    }

    /** Keep file work off main while choosing exactly when its result can return to the Activity. */
    private class QueuedLogWorker : CoroutineDispatcher() {
        private val queued = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queued.add(block) }

        fun completeNext() {
            val next = queued.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("No log worker was queued")
            val failure = AtomicReference<Throwable?>()
            val worker = thread(name = "test-log-export") {
                try { next.run() } catch (error: Throwable) { failure.set(error) }
            }
            worker.join(5_000)
            assertFalse("Log file work did not finish", worker.isAlive)
            failure.get()?.let { throw AssertionError("Log worker failed", it) }
        }
    }

    @Test fun usbStartupWaitsForResumedHomeThenReordersOnceWithoutAnotherSession() {
        connected()
        val controller = home()
        vm(controller.get()).onRouteShown(Route.HOME); idle()
        assertTrue(projections().isEmpty())
        controller.resume(); idle()
        assertEquals(Lifecycle.State.RESUMED, controller.get().lifecycle.currentState)
        assertEquals(com.carlink.core.core.LinkStage.CONNECTED, vm(controller.get()).link.value.stage)
        assertFalse("The resumed handoff must consume its one-shot marker", vm(controller.get()).usbStartupPending)
        assertTrue("The existing projection host must remain available", CarPlayHostIntegration.hasSession())
        val opened = projections()
        assertEquals("Projection launch warnings: ${ShadowLog.getLogsForTag("CarLink")}", 1, opened.size)
        val intent = opened.single()
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0)
        assertEquals(1, starts)
        controller.pause().resume(); idle()
        assertTrue(projections().isEmpty())
    }

    @Test fun aLaterConnectionOpensOnlyAfterTheBackgroundHomeResumes() {
        val controller = home()
        readyHome(controller)
        controller.pause().stop(); idle()
        connected()
        assertTrue(projections().isEmpty())
        controller.start().resume(); idle()
        assertEquals(1, projections().size)
        assertEquals(1, starts)
    }

    @Test fun ordinaryHomeHasNoAutomaticProjectionRequest() {
        connected()
        readyHome(home(usbStartup = false))
        assertTrue(projections().isEmpty())
    }

    @Test fun anInitialAndroidHomeIntentShowsTheClockAndPreservesTheLiveProjectionSession() {
        connected()
        val originalStarts = starts
        val originalStops = stops
        val controller = Robolectric.buildActivity(HomeActivity::class.java, launcherIntent())
            .also(activities::add).create().start().visible()
        readyHome(controller)
        val model = vm(controller.get())
        assertNull("The rendered clock entry has been acknowledged", model.entryRequests.value)
        assertTrue(model.isHomeRouteVisible)
        assertFalse("An initial launcher start must allow a later phone-startup handoff", model.launcherHomeRequested)
        assertFalse(model.usbStartupPending)
        assertTrue(projections().isEmpty())
        assertTrue(engineRunning)
        assertTrue(CarPlayHostIntegration.hasSession())
        assertEquals(originalStarts, starts)
        assertEquals(originalStops, stops)
    }

    @Test fun anInitialClockFrameDoesNotBlockTheAlreadyPluggedPhoneStartupHandoff() {
        connected()
        val originalStarts = starts
        val originalStops = stops
        val controller = Robolectric.buildActivity(HomeActivity::class.java, launcherIntent())
            .also(activities::add).create().start().visible()
        readyHome(controller)
        assertTrue(vm(controller.get()).isHomeRouteVisible)
        assertNull(vm(controller.get()).entryRequests.value)
        assertTrue(projections().isEmpty())
        HomeLauncher.openProjection(app); idle()
        assertEquals(1, projections().size)
        assertEquals(originalStarts, starts)
        assertEquals(originalStops, stops)
    }

    @Test fun aNewAndroidHomeIntentCancelsARealPendingUsbStartupHandoff() {
        val controller = home()
        readyHome(controller)
        val model = vm(controller.get())
        assertTrue(model.usbStartupPending)
        val originalStarts = starts
        val originalStops = stops
        controller.newIntent(launcherIntent())
        assertEquals(Route.HOME, model.entryRequests.value?.route)
        idle()
        assertNull(model.entryRequests.value)
        assertTrue(model.launcherHomeRequested)
        assertFalse(model.usbStartupPending)
        connected()
        HomeLauncher.openProjection(app); idle()
        assertTrue(model.isHomeRouteVisible)
        assertTrue(projections().isEmpty())
        assertEquals(originalStarts, starts)
        assertEquals(originalStops, stops)
        assertTrue(engineRunning)
    }

    @Test fun theLatestHomeIntentWinsOverCarSettingsAndAStaleSettingsFrame() {
        connected()
        val controller = home(usbStartup = false)
        readyHome(controller)
        val originalStarts = starts
        val originalStops = stops
        controller.pause(); idle()
        controller.newIntent(HomeActivity.carSettingsIntent(app))
        controller.newIntent(launcherIntent())
        val model = vm(controller.get())
        assertEquals(EntryRequest(2L, Route.HOME), model.entryRequests.value)
        model.onRouteRendered(Route.SETTINGS) // Old Compose frame before the latest entry effect.
        assertTrue("A stale Settings frame must not undo the pending Home route", model.isHomeRouteVisible)
        HomeLauncher.openProjection(app)
        assertFalse(model.usbStartupPending)
        controller.resume(); idle()
        assertTrue(model.isHomeRouteVisible)
        assertTrue(projections().isEmpty())
        assertEquals(originalStarts, starts)
        assertEquals(originalStops, stops)
    }

    @Test fun theLatestCarSettingsIntentWinsOverHomeAndAStaleClockFrame() {
        connected()
        val controller = home(usbStartup = false)
        readyHome(controller)
        controller.pause(); idle()
        controller.newIntent(launcherIntent())
        controller.newIntent(HomeActivity.carSettingsIntent(app))
        val model = vm(controller.get())
        assertEquals(EntryRequest(2L, Route.SETTINGS), model.entryRequests.value)
        model.onRouteRendered(Route.HOME)
        assertFalse(model.isHomeRouteVisible)
        HomeLauncher.openProjection(app)
        assertFalse(model.usbStartupPending)
        controller.resume(); idle()
        assertFalse(model.isHomeRouteVisible)
        assertTrue(projections().isEmpty())
    }

    @Test fun anAndroidHomeIntentOverridesEvenAConflictingUsbStartupMarker() {
        connected()
        val intent = HomeActivity.usbStartupIntent(app).setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
        val controller = Robolectric.buildActivity(HomeActivity::class.java, intent)
            .also(activities::add).create().start().visible()
        readyHome(controller)
        assertNull(vm(controller.get()).entryRequests.value)
        assertTrue(vm(controller.get()).isHomeRouteVisible)
        assertFalse(vm(controller.get()).launcherHomeRequested)
        assertFalse(vm(controller.get()).usbStartupPending)
        assertFalse(controller.get().intent.hasExtra("com.carlink.app.USB_STARTUP"))
        assertTrue(projections().isEmpty())
    }

    @Test fun theClockChoiceSurvivesRecreationButAGenuinelyNewUsbIntentCanRearmProjection() {
        connected()
        val controller = Robolectric.buildActivity(HomeActivity::class.java, launcherIntent())
            .also(activities::add).create().start().visible()
        readyHome(controller)
        controller.newIntent(launcherIntent()); idle() // A real Home press, not initial boot entry.
        controller.recreate(); idle()
        assertTrue(vm(controller.get()).launcherHomeRequested)
        HomeLauncher.openProjection(app); idle()
        assertFalse(vm(controller.get()).usbStartupPending)
        assertTrue(projections().isEmpty())
        controller.newIntent(HomeActivity.usbStartupIntent(app)); idle()
        assertFalse(vm(controller.get()).launcherHomeRequested)
        assertEquals(1, projections().size)
        assertEquals(1, starts)
    }

    @Test fun aStaleOriginalHomeIntentCannotCancelAGenuinelySavedUsbPendingFlag() {
        connected()
        val first = Robolectric.buildActivity(HomeActivity::class.java, launcherIntent())
            .also(activities::add).create().start().visible()
        readyHome(first)
        first.pause(); idle()
        first.newIntent(HomeActivity.usbStartupIntent(app))
        assertTrue(vm(first.get()).usbStartupPending)
        assertFalse(vm(first.get()).launcherHomeRequested)
        val state = Bundle()
        first.saveInstanceState(state).stop().destroy()
        activities.remove(first)
        // Android can recreate with the old launch intent; the saved one-shot is authoritative.
        val restored = Robolectric.buildActivity(HomeActivity::class.java, launcherIntent())
            .also(activities::add).create(state).start().visible()
        assertTrue(vm(restored.get()).usbStartupPending)
        assertFalse(vm(restored.get()).launcherHomeRequested)
        readyHome(restored)
        assertEquals(1, projections().size)
        assertEquals(1, starts)
    }

    @Test fun aLockedHomeConsumesOnlyTheLatestAndroidHomeIntentAfterUnlock() {
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(false)
        val controller = home()
        controller.resume()
        controller.newIntent(HomeActivity.carSettingsIntent(app))
        controller.newIntent(launcherIntent()); idle()
        val lazyVm = ReflectionHelpers.getField<Lazy<CarLinkViewModel>>(controller.get(), "vm\$delegate")
        assertFalse(lazyVm.isInitialized())
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED)); idle()
        assertTrue(lazyVm.isInitialized())
        val model = vm(controller.get())
        assertNull(model.entryRequests.value)
        assertTrue(model.isHomeRouteVisible)
        assertTrue(model.launcherHomeRequested)
        assertFalse(model.usbStartupPending)
        connected()
        assertTrue(projections().isEmpty())
    }

    @Test fun anAndroidHomeIntentDiscardsALogPickerQueuedWhileSettingsIsPaused() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        controller.newIntent(HomeActivity.carSettingsIntent(app)); idle()
        val worker = QueuedLogWorker()
        val export = exportVm(controller.get()).apply { workerDispatcher = worker }
        controller.pause(); idle()
        export.saveToUsb()
        worker.completeNext(); idle()
        assertEquals(LogExportStage.CHOOSING, export.ui.value.stage)
        assertNotNull(export.requests.value)
        assertNull(shadowOf(controller.get()).peekNextStartedActivityForResult())
        controller.newIntent(launcherIntent())
        assertNull(export.requests.value)
        assertEquals(LogExportStage.IDLE, export.ui.value.stage)
        controller.resume(); idle()
        assertTrue(vm(controller.get()).isHomeRouteVisible)
        assertNull("Returning Home must not open the old Settings picker", shadowOf(controller.get()).peekNextStartedActivityForResult())
    }

    @Test fun navigationAcknowledgementIsOneShotAndCannotConsumeANewerDestination() {
        val controller = home(usbStartup = false)
        val model = vm(controller.get())
        model.openSettingsFromCar()
        val first = model.entryRequests.value!!
        assertEquals(EntryRequest(1L, Route.SETTINGS), first)
        assertTrue(model.takeEntryRequest(first))
        assertFalse(model.takeEntryRequest(first))
        assertNull(model.entryRequests.value)
        model.openClockFromLauncher()
        val oldHome = model.entryRequests.value!!
        assertEquals(EntryRequest(2L, Route.HOME), oldHome)
        model.openSettingsFromCar()
        val latest = model.entryRequests.value!!
        assertEquals(EntryRequest(3L, Route.SETTINGS), latest)
        assertFalse(model.takeEntryRequest(oldHome))
        assertFalse(model.takeEntryRequest(first))
        assertEquals(latest, model.entryRequests.value)
        assertTrue(model.takeEntryRequest(latest))
        model.openClockFromLauncher()
        val next = model.entryRequests.value!!
        assertEquals(EntryRequest(4L, Route.HOME), next)
        assertTrue(model.takeEntryRequest(next))
        assertNull(model.entryRequests.value)
    }

    @Test fun anAcknowledgedHomeEntryDoesNotReplayOverUserSettingsAfterRecreation() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        controller.newIntent(launcherIntent()); idle()
        val model = vm(controller.get())
        assertNull("Compose must consume the Home request once", model.entryRequests.value)
        assertTrue(model.isHomeRouteVisible)
        val settings = descendants(controller.get().window.decorView).filterIsInstance<Button>()
            .single { it.text == app.getString(R.string.carlink_f150_settings) }
        assertTrue(settings.performClick()); idle()
        assertFalse("Use the actual native button to update Compose's saved route", model.isHomeRouteVisible)
        assertNull(model.entryRequests.value)
        controller.recreate(); idle()
        assertFalse("The consumed Home request must not overwrite restored Settings", vm(controller.get()).isHomeRouteVisible)
        assertNull(vm(controller.get()).entryRequests.value)
        assertTrue(projections().isEmpty())
    }

    @Test fun navigatingToAnySettingsPageCancelsThePendingStartupHandoff() {
        val controller = home()
        readyHome(controller)
        val model = vm(controller.get())
        for (route in listOf(Route.SETTINGS, Route.EQUALIZER, Route.CALL_AUDIO, Route.ABOUT)) {
            model.requestUsbStartupProjection()
            model.onRouteShown(route)
            assertFalse(model.usbStartupPending)
            model.onRouteShown(Route.HOME)
        }
        connected()
        assertTrue(projections().isEmpty())
    }

    @Test fun aCarTileSettingsIntentCancelsStartupEvenBeforeComposeNavigates() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        connected()
        controller.pause(); idle() // The USB router/dialog temporarily covers Home.
        controller.newIntent(HomeActivity.carSettingsIntent(app))
        HomeLauncher.openProjection(app) // Before a Compose frame can render Settings.
        assertFalse(vm(controller.get()).usbStartupPending)
        assertEquals(1L, vm(controller.get()).entryRequests.value?.sequence)
        assertEquals(Route.SETTINGS, vm(controller.get()).entryRequests.value?.route)
        controller.resume(); idle()
        assertTrue(projections().isEmpty())
    }

    @Test fun anOldHomeFrameCannotOverrideThePendingCarSettingsRoute() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        connected()
        controller.pause(); idle()
        controller.newIntent(HomeActivity.carSettingsIntent(app))
        val model = vm(controller.get())
        // Reproduce an old HOME SideEffect before the navigation LaunchedEffect runs.
        model.onRouteRendered(Route.HOME)
        HomeLauncher.openProjection(app)
        assertFalse(model.isHomeRouteVisible)
        assertFalse(model.usbStartupPending)
        assertTrue(projections().isEmpty())

        model.onRouteRendered(Route.SETTINGS)
        model.onRouteShown(Route.HOME) // A subsequent deliberate return to Home is allowed.
        HomeLauncher.openProjection(app)
        assertTrue("The guard ends after the requested Settings frame", model.usbStartupPending)
    }

    @Test fun exitingToTheLinkswellLauncherCancelsPendingStartup() {
        val controller = home()
        readyHome(controller)
        ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "exitToCarHome")
        assertTrue(launches().any { it.action == Intent.ACTION_MAIN && it.component == LauncherAccess.factoryHome &&
            it.hasCategory(Intent.CATEGORY_LAUNCHER) && !it.hasCategory(Intent.CATEGORY_HOME) })
        connected()
        assertTrue(projections().isEmpty())
    }

    @Test fun aUsbIntentDeliveredToAnExistingHomeArmsTheHandoff() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        controller.newIntent(HomeActivity.usbStartupIntent(app)); idle()
        connected()
        assertEquals(1, projections().size)
    }

    @Test fun lockedHomeDoesNotCreateItsViewModelAndDestroyedSetupCannotResume() {
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(false)
        val controller = home()
        controller.resume(); idle()
        val lazyVm = ReflectionHelpers.getField<Lazy<CarLinkViewModel>>(controller.get(), "vm\$delegate")
        assertFalse(lazyVm.isInitialized())
        controller.pause().stop().destroy()
        activities.remove(controller)
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED)); idle()
        assertFalse(lazyVm.isInitialized())
        assertTrue(projections().isEmpty())
    }

    @Test fun aLockedHomeConsumesTheLatestSettingsIntentOnlyAfterUnlock() {
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(false)
        val controller = home()
        controller.resume()
        controller.newIntent(HomeActivity.carSettingsIntent(app)); idle()
        val lazyVm = ReflectionHelpers.getField<Lazy<CarLinkViewModel>>(controller.get(), "vm\$delegate")
        assertFalse(lazyVm.isInitialized())
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED)); idle()
        assertTrue(lazyVm.isInitialized())
        assertNull(vm(controller.get()).entryRequests.value)
        assertFalse(vm(controller.get()).isHomeRouteVisible)
        connected()
        assertTrue(projections().isEmpty())
    }

    @Test fun returningToProjectionWithoutAnExistingHostDoesNotStartOne() {
        hostRegistry.javaClass.getDeclaredMethod("closed", hostType).invoke(hostRegistry, projectionHost)
        HomeLauncher.returnToExistingProjection(app)
        assertTrue(projections().isEmpty())
        assertEquals(1, starts)
    }

    @Test fun aRouterCallbackOnlyArmsThePausedHomeUntilItResumes() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        connected()
        controller.pause(); idle()
        HomeLauncher.openProjection(app); idle()
        assertTrue(vm(controller.get()).usbStartupPending)
        assertTrue(projections().isEmpty())
        controller.resume(); idle()
        assertEquals(1, projections().size)
        assertEquals(1, starts)
    }

    @Test fun aRouterCallbackCannotOverrideSettingsOrAStoppedHomeBehindAnotherApp() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        connected()
        val model = vm(controller.get())
        model.onRouteShown(Route.SETTINGS)
        HomeLauncher.openProjection(app); idle()
        assertFalse(model.usbStartupPending)
        model.onRouteShown(Route.HOME)
        controller.pause().stop(); idle()
        HomeLauncher.openProjection(app); idle()
        assertFalse(model.usbStartupPending)
        controller.start().resume(); idle()
        assertTrue(projections().isEmpty())
    }

    @Test fun exitingHomeRejectsRouterCallbacksEvenBeforeAndroidDeliversOnStop() {
        val controller = home(usbStartup = false)
        readyHome(controller)
        connected()
        ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "exitToCarHome")
        launches()
        HomeLauncher.openProjection(app); idle()
        assertFalse(vm(controller.get()).usbStartupPending)
        assertTrue(projections().isEmpty())
    }

    @Test fun recreationDoesNotRearmAConsumedOriginalIntentButANewUsbIntentStillWorks() {
        connected()
        val first = home()
        readyHome(first)
        assertEquals(1, projections().size)
        val state = Bundle()
        first.saveInstanceState(state).pause().stop().destroy()
        activities.remove(first)
        val restored = Robolectric.buildActivity(HomeActivity::class.java, HomeActivity.usbStartupIntent(app))
            .also(activities::add).create(state).start().visible()
        readyHome(restored)
        assertTrue("The original startup marker was already consumed", projections().isEmpty())
        restored.newIntent(HomeActivity.usbStartupIntent(app)); idle()
        assertEquals(1, projections().size)
        assertEquals(1, starts)
    }

    @Test fun theLauncherMarksOnlyUsbStartupHomesForAutomaticProjection() {
        connected()
        for (reason in listOf(CarLinkHost.OpenReason.USB_ATTACHED, CarLinkHost.OpenReason.UNPLUGGED)) {
            HomeLauncher.openHome(app, reason)
            val intent = shadowOf(app).nextStartedActivity
            assertEquals(HomeActivity::class.java.name, intent.component!!.className)
            val controller = Robolectric.buildActivity(HomeActivity::class.java, intent)
                .also(activities::add).create().start().visible()
            readyHome(controller)
            assertEquals(if (reason == CarLinkHost.OpenReason.USB_ATTACHED) 1 else 0, projections().size)
        }
        assertEquals(1, starts)
    }

    @Test fun theActualApplicationDoesNotInitializeCredentialSettingsOrCoreWhileLocked() {
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(false)
        val application = CarLinkApplication()
        ReflectionHelpers.callInstanceMethod<Unit>(application, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, app))
        val profile = app.getSharedPreferences("f150_profile", Context.MODE_PRIVATE)
        assertTrue(profile.all.isEmpty())
        assertNull(ReflectionHelpers.getStaticField<Any?>(CarLinkCore::class.java, "installed"))
        try {
            application.onCreate(); idle()
            assertTrue("Application startup must defer credential preference writes", profile.all.isEmpty())
            assertNull("Core must not initialize before credential unlock",
                ReflectionHelpers.getStaticField<Any?>(CarLinkCore::class.java, "installed"))
        } finally {
            // Replace/cancel that exact queued initializer without executing production engine setup.
            AfterUserUnlock.run(app, application) {}.cancel()
        }
    }
}
