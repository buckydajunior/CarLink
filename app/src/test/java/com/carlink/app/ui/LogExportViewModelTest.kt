package com.carlink.app.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import com.carlink.core.diagnostics.EventLog
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 33], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LogExportViewModelTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val worker = QueuedWorker()

    @After fun clearEvents() { EventLog.clear() }

    @Test fun pickerUsesOneTimeDocumentAccessWithoutBroadStoragePermissions() {
        val intent = LogExportViewModel.createDocumentIntent("captured-log.txt")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals("text/plain", intent.type)
        assertEquals("captured-log.txt", intent.getStringExtra(Intent.EXTRA_TITLE))
        assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    @Test fun captureFinishesOffMainBeforePickerAndRepeatedTapsAreCoalesced() {
        val vm = model()
        vm.saveToUsb(); vm.saveToUsb(); vm.share()
        assertEquals(LogExportStage.PREPARING, vm.ui.value.stage)
        assertNull(vm.requests.value)
        assertEquals(1, worker.size)
        runWorker()
        val request = vm.requests.value!!
        assertTrue(request.save)
        assertTrue(File(app.cacheDir, "pending-logs/${request.filename}").length() > 0)
        assertTrue(vm.takeRequest(request))
        assertFalse(vm.takeRequest(request))
    }

    @Test fun cancelledPickerKeepsExactCapturedLogForRetryAndRestoredState() {
        val vm = model()
        vm.saveToUsb(); runWorker()
        val first = vm.requests.value!!
        val captured = File(app.cacheDir, "pending-logs/${first.filename}").readBytes()
        vm.takeRequest(first); vm.destinationChosen(null)
        assertEquals(LogExportStage.CANCELLED, vm.ui.value.stage)
        assertEquals(0, worker.size)
        EventLog.add("New", "after the picker opened")
        val restored = model(SavedStateHandle(mapOf("prepared_connection_log" to first.filename)))
        restored.saveToUsb(); runWorker()
        assertEquals(first.filename, restored.requests.value!!.filename)
        assertArrayEquals(captured, File(app.cacheDir, "pending-logs/${first.filename}").readBytes())
    }

    @Test fun failedSaveKeepsSourceAndShareFallbackUsesThatSnapshot() {
        val vm = model()
        vm.saveToUsb(); runWorker()
        val first = vm.requests.value!!
        val snapshot = File(app.cacheDir, "pending-logs/${first.filename}").readBytes()
        vm.takeRequest(first)
        vm.destinationChosen(Uri.parse("file:///ungranted/report.txt")); runWorker()
        assertEquals(LogExportStage.FAILED, vm.ui.value.stage)
        EventLog.add("New", "event after the failed save")
        vm.share(); runWorker()
        val share = vm.requests.value!!
        assertFalse(share.save)
        assertArrayEquals(snapshot, File(app.cacheDir, "shared/${share.filename}").readBytes())
        assertArrayEquals(snapshot, File(app.cacheDir, "pending-logs/${first.filename}").readBytes())
    }

    @Test fun missingCacheSnapshotCanBeRecapturedRatherThanTrappingRetry() {
        val vm = model()
        vm.saveToUsb(); runWorker()
        val first = vm.requests.value!!
        vm.takeRequest(first); vm.destinationChosen(null)
        assertTrue(File(app.cacheDir, "pending-logs/${first.filename}").delete())
        vm.saveToUsb(); runWorker()
        assertNotEquals(first.filename, vm.requests.value!!.filename)
    }

    @Test fun navigationCancelsDelayedPickerAndDeferredShare() {
        val vm = model()
        vm.saveToUsb()
        vm.onRouteShown(Route.ABOUT)
        runWorker()
        assertNull(vm.requests.value)
        assertFalse(vm.ui.value.busy)
        vm.onRouteShown(Route.SETTINGS)
        vm.share(); runWorker()
        assertFalse(vm.requests.value!!.save)
        vm.onRouteShown(Route.HOME)
        assertNull(vm.requests.value)
        assertFalse(vm.ui.value.busy)
        vm.onRouteShown(Route.SETTINGS)
        assertNull(vm.requests.value)
    }

    @Test fun absentPickerShowsFailureAndAllowsRetryOfTheSameSnapshot() {
        val vm = model()
        vm.saveToUsb(); runWorker()
        val first = vm.requests.value!!
        vm.takeRequest(first); vm.pickerUnavailable()
        assertEquals(LogExportStage.FAILED, vm.ui.value.stage)
        vm.saveToUsb(); runWorker()
        assertEquals(first.filename, vm.requests.value!!.filename)
    }

    private fun model(state: SavedStateHandle = SavedStateHandle()) = LogExportViewModel(app, state).also {
        it.workerDispatcher = worker
        it.onRouteShown(Route.SETTINGS)
    }

    private fun runWorker() {
        shadowOf(Looper.getMainLooper()).idle()
        val task = worker.queue.poll(2, TimeUnit.SECONDS) ?: error("Expected queued file work")
        val thread = Thread({
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            task.run()
        }, "log-export-test-worker")
        thread.start(); thread.join(3000)
        assertFalse("File worker must complete", thread.isAlive)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private class QueuedWorker : CoroutineDispatcher() {
        val queue = LinkedBlockingQueue<Runnable>()
        val size get() = queue.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
    }
}
