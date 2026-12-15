package com.carlink.app.linkswell

import android.app.Application
import android.os.RemoteException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 33], application = Application::class)
class LinkswellMusicControlsTest {
    private class Ready : MusicReadiness {
        var owner: Any? = Any()
        var playing = true
        var call = false
        override fun token() = owner.takeIf { playing }
        override fun current(token: Any) = token === owner && playing
        override fun inCall() = call
    }

    private class Gateway : MusicSourceGateway, MusicSourceSession {
        var before = LinkswellMediaService.Snapshot(1, false, 0)
        var after = LinkswellMediaService.Snapshot(0, false, 0)
        var binds = 0
        var reads = 0
        var sends = 0
        var releases = 0
        var onRead: suspend (Int) -> Unit = {}
        var onBind: suspend () -> Unit = {}
        var onHandoff: suspend () -> Unit = {}
        var transportError: Exception? = null
        var latest: LinkswellMediaService.Snapshot? = null
        override suspend fun <T> withSession(block: suspend MusicSourceSession.() -> T): T {
            binds++
            try { onBind(); return block() } finally { releases++ }
        }
        override suspend fun snapshot(): LinkswellMediaService.Snapshot {
            reads++
            onRead(reads)
            return if (reads == 1) before else after
        }
        override suspend fun requestHandoff(eligible: (LinkswellMediaService.Snapshot) -> Boolean,
            dispatched: () -> Unit): Boolean {
            onHandoff()
            if (!eligible(latest ?: before)) return false
            dispatched()
            sends++
            transportError?.let { throw it }
            return true
        }
    }

    private class Fixture {
        val ready = Ready()
        val source = Gateway()
        val notes = mutableListOf<String>()
        var visible = true
        var wait: suspend () -> Unit = {}
        val controls = LinkswellMusicControls(RuntimeEnvironment.getApplication(), ready, source,
            notes::add, awaitSource = { wait() })
        suspend fun use() = controls.request { visible }
    }

    @Test fun explicitUseFromNativeAudioRequestsOnceAndLogsBothSnapshots(): Unit = runBlocking {
        for (mode in listOf(1, 6, 7, 11)) {
            val f = Fixture()
            f.source.before = f.source.before.copy(mode = mode)
            assertEquals(TrackControlResult.REQUESTED, f.use())
            assertEquals(1, f.source.sends)
            assertEquals(2, f.source.reads)
            assertEquals(1, f.source.releases)
            assertTrue(f.notes.any { it.contains("before mode=$mode") })
            assertTrue(f.notes.any { it.contains("after mode=0") })
        }
    }

    @Test fun alreadyPermittedModesNeverSendOrRetry(): Unit = runBlocking {
        for (mode in listOf(0, 32, 39, 41, 99, 255)) {
            val f = Fixture()
            f.source.before = f.source.before.copy(mode = mode)
            assertEquals(TrackControlResult.ALREADY_AVAILABLE, f.use())
            assertEquals(0, f.source.sends)
            assertEquals(1, f.source.reads)
        }
    }

    @Test fun auxCameraAndUnknownModesAreNeverChanged(): Unit = runBlocking {
        for (mode in listOf(2, 3, 8, 12, 31, 40)) {
            val f = Fixture()
            f.source.before = f.source.before.copy(mode = mode)
            assertEquals(TrackControlResult.UNSUPPORTED_SOURCE, f.use())
            assertEquals(0, f.source.sends)
        }
    }

    @Test fun missingPlaybackCallOrBackgroundScreenDoesNotEvenBind(): Unit = runBlocking {
        for (condition in 0..3) {
            val f = Fixture()
            val expected = when (condition) {
                0 -> { f.ready.owner = null; TrackControlResult.NEED_MUSIC }
                1 -> { f.ready.playing = false; TrackControlResult.NEED_MUSIC }
                2 -> { f.ready.call = true; TrackControlResult.UNSAFE }
                else -> { f.visible = false; TrackControlResult.NOT_VISIBLE }
            }
            assertEquals(expected, f.use())
            assertEquals(0, f.source.binds)
            assertEquals(0, f.source.sends)
        }
    }

    @Test fun nativeReverseAndBluetoothCallStatesBlockTheHandoff(): Unit = runBlocking {
        for (status in listOf(LinkswellMediaService.Snapshot(1, true, 0)) +
            (4..7).map { LinkswellMediaService.Snapshot(1, false, it) }) {
            val f = Fixture()
            f.source.before = status
            assertEquals(TrackControlResult.UNSAFE, f.use())
            assertEquals(0, f.source.sends)
            assertEquals(1, f.source.releases)
        }
    }

    @Test fun sessionReplacementPauseCallAndNavigationDuringBackgroundCheckBlockSending(): Unit = runBlocking {
        for (condition in 0..3) {
            val f = Fixture()
            f.source.onRead = {
                when (condition) {
                    0 -> f.ready.owner = Any()
                    1 -> f.ready.playing = false
                    2 -> f.ready.call = true
                    else -> f.visible = false
                }
            }
            val result = f.use()
            assertTrue(result in setOf(TrackControlResult.NEED_MUSIC, TrackControlResult.UNSAFE, TrackControlResult.NOT_VISIBLE))
            assertEquals(0, f.source.sends)
            assertEquals(1, f.source.releases)
        }
    }

    @Test fun failedVerificationAndStatusReadNeverSend(): Unit = runBlocking {
        val unsupported = Fixture()
        unsupported.source.onBind = { throw UnsupportedOperationException() }
        assertEquals(TrackControlResult.UNSUPPORTED_FIRMWARE, unsupported.use())
        assertEquals(0, unsupported.source.sends)
        val unavailable = Fixture()
        unavailable.source.onRead = { throw IOException() }
        assertEquals(TrackControlResult.UNAVAILABLE, unavailable.use())
        assertEquals(0, unavailable.source.sends)
    }

    @Test fun unchangedSourceAfterRequestIsReportedWithoutRetry(): Unit = runBlocking {
        val f = Fixture()
        f.source.after = f.source.before
        assertEquals(TrackControlResult.NOT_CONFIRMED, f.use())
        assertEquals(1, f.source.sends)
        assertEquals(2, f.source.reads)
    }

    @Test fun errorAfterSendingCannotClaimThatNoHandoffWasMade(): Unit = runBlocking {
        val f = Fixture()
        f.source.onRead = { if (it == 2) throw IOException() }
        assertEquals(TrackControlResult.NOT_CONFIRMED, f.use())
        assertEquals(1, f.source.sends)
        assertTrue(f.notes.any { it.contains("handoff dispatch attempted") })
        assertFalse(f.notes.any { it.contains("no handoff") })
    }

    @Test fun callOrReverseDuringReadbackDoesNotSendAnotherCommand(): Unit = runBlocking {
        val f = Fixture()
        f.source.after = f.source.after.copy(reversing = true)
        assertEquals(TrackControlResult.UNSAFE, f.use())
        assertEquals(1, f.source.sends)
        assertEquals(2, f.source.reads)
    }

    @Test fun overlappingTapDoesNotBindOrSendTwice(): Unit = runBlocking {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.source.onRead = { if (it == 1) { entered.complete(Unit); release.await() } }
        val first = async { f.use() }
        entered.await()
        assertEquals(TrackControlResult.BUSY, f.use())
        assertEquals(1, f.source.binds)
        release.complete(Unit)
        assertEquals(TrackControlResult.REQUESTED, first.await())
        assertEquals(1, f.source.sends)
    }

    @Test fun cancellationBeforeHandoffReleasesAndDoesNotSend(): Unit = runBlocking {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        f.source.onRead = { entered.complete(Unit); hold.await() }
        val job = launch { f.use() }
        entered.await()
        job.cancelAndJoin()
        assertEquals(0, f.source.sends)
        assertEquals(1, f.source.releases)
        f.source.onRead = {}
        f.source.reads = 0
        assertEquals(TrackControlResult.REQUESTED, f.use()) // Mutex released, only explicit retry.
    }

    @Test fun cancellationAfterHandoffDoesNotRetryOrPretendItWasNotSent(): Unit = runBlocking {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        f.wait = { entered.complete(Unit); hold.await() }
        val job = launch { f.use() }
        entered.await()
        job.cancelAndJoin()
        assertEquals(1, f.source.sends)
        assertEquals(1, f.source.reads)
        assertEquals(1, f.source.releases)
        assertTrue(f.notes.any { it.contains("cancelled") && it.contains("dispatched=true") })
    }

    @Test fun staleForegroundOrMusicOwnerOnBinderQueueNeverDispatches(): Unit = runBlocking {
        for (condition in 0..3) {
            val f = Fixture()
            f.source.onHandoff = {
                when (condition) {
                    0 -> f.visible = false
                    1 -> f.ready.owner = Any()
                    2 -> f.ready.playing = false
                    else -> f.ready.call = true
                }
            }
            assertTrue(f.use() in setOf(TrackControlResult.NOT_VISIBLE, TrackControlResult.NEED_MUSIC,
                TrackControlResult.UNSAFE))
            assertEquals(0, f.source.sends)
            assertEquals(1, f.source.releases)
        }
    }

    @Test fun freshNativeStateAfterBinderQueueCanCancelTheRequest(): Unit = runBlocking {
        for ((latest, expected) in listOf(
            LinkswellMediaService.Snapshot(1, true, 1) to TrackControlResult.UNSAFE,
            LinkswellMediaService.Snapshot(1, false, 4) to TrackControlResult.UNSAFE,
            LinkswellMediaService.Snapshot(0, false, 1) to TrackControlResult.ALREADY_AVAILABLE,
            LinkswellMediaService.Snapshot(40, false, 1) to TrackControlResult.UNSUPPORTED_SOURCE,
        )) {
            val f = Fixture()
            f.source.latest = latest
            assertEquals(expected, f.use())
            assertEquals(0, f.source.sends)
            assertTrue(f.notes.any { it.contains("dispatch check mode=${latest.mode}") })
        }
    }

    @Test fun remoteFailureAfterDispatchCannotClaimNoRequestAndNeverCopiesErrorMessage(): Unit = runBlocking {
        val f = Fixture()
        f.source.transportError = RemoteException("private /storage/device-id/phone-name")
        assertEquals(TrackControlResult.NOT_CONFIRMED, f.use())
        assertEquals(1, f.source.sends)
        assertEquals(1, f.source.reads)
        assertTrue(f.notes.any { it.contains("stage=handoff error=RemoteException dispatched=true") })
        assertFalse(f.notes.any { it.contains("no handoff") || it.contains("private") || it.contains("device-id") })
    }

    @Test fun failureBeforeTransportLogsItsStageAndDoesNotPretendToSend(): Unit = runBlocking {
        val f = Fixture()
        f.source.onHandoff = { throw IOException("private /storage/identifier") }
        assertEquals(TrackControlResult.UNAVAILABLE, f.use())
        assertEquals(0, f.source.sends)
        assertTrue(f.notes.any { it.contains("stage=handoff error=IOException dispatched=false") })
        assertFalse(f.notes.any { it.contains("private") || it.contains("identifier") })
    }
}
