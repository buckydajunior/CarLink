package com.carlink.app.linkswell

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Pure flow scheduling: no Android runtime, clocks, sleeps, radio or service access. */
class AutomaticMusicSourcePolicyTest {
    @Test fun musicIsNotEvenRequestedUntilConnectedAndUnsubscribesOnDisconnect(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            f.owner(Any()); f.foreground.value = true
            settle()
            assertEquals(0, f.factories)
            assertEquals(0, f.subscriptions)
            assertEquals(0, f.attempts)
            f.connected.value = true; settle()
            assertEquals(1, f.factories)
            assertEquals(1, f.subscriptions)
            assertEquals(1, f.attempts)
            f.connected.value = false; settle()
            assertEquals(0, f.subscriptions)
            f.enabled.value = false; f.enabled.value = true
            f.owner(Any()); settle()
            assertEquals(1, f.factories)
            assertEquals(1, f.attempts)
        } finally { f.policy.close(); settle() }
    }

    @Test fun allInputsAndCurrentOwnershipAreRequiredBeforeAnySelection(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            val token = Any()
            f.enabled.value = false
            f.owner(token)
            f.connected.value = true; settle()
            assertEquals(0, f.attempts)
            f.enabled.value = true; settle()
            assertEquals(0, f.attempts) // Projection is not foreground.
            f.currentOwner.set(Any())
            f.foreground.value = true; settle()
            assertEquals(0, f.attempts) // Music input is stale.
            f.currentOwner.set(token)
            f.foreground.value = false; settle()
            f.foreground.value = true; settle()
            assertEquals(1, f.attempts)
        } finally { f.policy.close(); settle() }
    }

    @Test fun aNullMusicInputNeverSelectsEvenWhenOtherwiseReady(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            f.connected.value = true
            f.foreground.value = true
            settle()
            assertEquals(1, f.subscriptions)
            assertEquals(0, f.attempts)
            f.owner(Any()); settle()
            assertEquals(1, f.attempts)
        } finally { f.policy.close(); settle() }
    }

    @Test fun consumedOwnerIsNotReclaimedBySongsPauseFocusResumeOrPreferenceChanges(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            val token = Any()
            f.start(token); settle()
            assertEquals(1, f.attempts)
            repeat(3) { f.owner(token); settle() } // New metadata/song, same session identity.
            f.owner(null); settle() // Paused or lost focus.
            f.foreground.value = false; settle()
            f.enabled.value = false; settle()
            f.owner(token); settle()
            f.enabled.value = true; settle()
            f.foreground.value = true; settle()
            assertEquals(1, f.attempts)
            assertFalse(f.leases.single()()) // Completed attempts cannot acquire a new lease.
        } finally { f.policy.close(); settle() }
    }

    @Test fun repeatedSameOwnerMetadataDoesNotCancelAnInFlightFirstAttempt(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            f.selection = { awaitCancellation() }
            val token = Any()
            f.start(token); settle()
            val lease = f.leases.single()
            repeat(3) { f.owner(token); settle() }
            assertEquals(1, f.attempts)
            assertEquals(0, f.cancelled)
            assertTrue(lease())
            f.owner(null); settle()
            assertEquals(1, f.cancelled)
            assertFalse(lease())
            f.owner(token); settle()
            assertEquals(1, f.attempts)
        } finally { f.policy.close(); settle() }
    }

    @Test fun distinctOwnerIdentityStartsOneNewAttemptEvenWhenEqualsSaysTheyMatch(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            val first = EqualOwner()
            val second = EqualOwner()
            assertEquals(first, second)
            f.start(first); settle()
            f.owner(second); settle()
            assertEquals(2, f.attempts)
            f.musicEvents.emit(first); settle() // Stale old callback cannot consume the current owner.
            assertEquals(2, f.attempts)
            f.owner(second); settle()
            assertEquals(2, f.attempts)
        } finally { f.policy.close(); settle() }
    }

    @Test fun realDisconnectStartsANewIntervalEvenIfMusicTokenIsRetained(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            f.start(Any()); settle()
            assertEquals(1, f.attempts)
            f.connected.value = false; settle()
            assertEquals(0, f.subscriptions)
            f.connected.value = true; settle()
            assertEquals(2, f.attempts)
            assertEquals(2, f.factories)
        } finally { f.policy.close(); settle() }
    }

    @Test fun changedInputsCancelInFlightWorkAndNeverReviveItsWorkerLease(): Unit = runBlocking {
        for (change in listOf("disable", "background", "disconnect", "owner")) {
            val f = Fixture(this)
            try {
                f.selection = { if (f.attempts == 1) awaitCancellation() else TrackControlResult.REQUESTED }
                f.start(Any()); settle()
                val lease = f.leases.single()
                assertTrue(withContext(Dispatchers.Default) { lease() })
                when (change) {
                    "disable" -> f.enabled.value = false
                    "background" -> f.foreground.value = false
                    "disconnect" -> f.connected.value = false
                    "owner" -> f.owner(Any())
                }
                settle()
                assertEquals("$change cancellation", 1, f.cancelled)
                assertFalse(withContext(Dispatchers.Default) { lease() })
                when (change) {
                    "disable" -> f.enabled.value = true
                    "background" -> f.foreground.value = true
                    "disconnect" -> f.connected.value = true
                }
                settle()
                assertFalse("$change old lease must stay false", withContext(Dispatchers.Default) { lease() })
                assertEquals(if (change == "disconnect" || change == "owner") 2 else 1, f.attempts)
            } finally { f.policy.close(); settle() }
        }
    }

    @Test fun leaseReadsLatestFlowValuesAndCurrentOwnerBeforeQueuedCancellationRuns(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            f.selection = { awaitCancellation() }
            val token = Any()
            f.start(token); settle()
            val lease = f.leases.single()
            f.enabled.value = false
            assertFalse(lease()) // No collector scheduling required for this final eligibility read.
            f.enabled.value = true
            f.foreground.value = false
            assertFalse(lease())
            f.foreground.value = true
            f.connected.value = false
            assertFalse(lease())
            f.connected.value = true
            f.currentOwner.set(Any())
            assertFalse(lease())
        } finally { f.policy.close(); settle() }
    }

    @Test fun skipAndFailureResultsConsumeTheAttemptWithoutAutomaticRetry(): Unit = runBlocking {
        for (result in listOf(TrackControlResult.UNAVAILABLE, TrackControlResult.UNSAFE,
            TrackControlResult.ALREADY_AVAILABLE, TrackControlResult.NOT_CONFIRMED, TrackControlResult.BUSY)) {
            val f = Fixture(this)
            try {
                f.selection = { result }
                val token = Any()
                f.start(token); settle()
                f.owner(null); settle()
                f.owner(token); settle()
                f.foreground.value = false; settle()
                f.foreground.value = true; settle()
                assertEquals(1, f.attempts)
                assertTrue(f.notes.any { it.contains("result=${result.name.lowercase()}") })
            } finally { f.policy.close(); settle() }
        }
    }

    @Test fun thrownSelectionErrorIsBoundedAndDoesNotRetryOrLeakItsMessage(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            f.selection = { throw IOException("private /storage/phone-identifier") }
            val first = Any()
            f.start(first); settle()
            f.owner(null); settle()
            f.owner(first); settle()
            assertEquals(1, f.attempts)
            assertTrue(f.notes.any { it.contains("error=IOException") })
            assertFalse(f.notes.any { it.contains("private") || it.contains("identifier") || it.contains("/storage") })
            f.selection = { TrackControlResult.REQUESTED }
            f.owner(Any()); settle()
            assertEquals(2, f.attempts)
        } finally { f.policy.close(); settle() }
    }

    @Test fun failedMusicObservationIsNotResubscribedUntilAnotherConnection(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            f.observationError = IOException("private source details")
            f.start(Any()); settle()
            assertEquals(1, f.factories)
            assertEquals(0, f.subscriptions)
            assertEquals(0, f.attempts)
            f.enabled.value = false; settle()
            f.enabled.value = true; settle()
            f.owner(Any()); settle()
            assertEquals(1, f.factories)
            assertFalse(f.notes.any { it.contains("private") })
            f.observationError = null
            f.connected.value = false; settle()
            f.connected.value = true; settle()
            assertEquals(2, f.factories)
            assertEquals(1, f.attempts)
        } finally { f.policy.close(); settle() }
    }

    @Test fun readinessExceptionDoesNotRetryTheSameOwnerButAllowsANewOwner(): Unit = runBlocking {
        val f = Fixture(this)
        try {
            f.readinessError = IOException("private readiness")
            val first = Any()
            f.start(first); settle()
            f.readinessError = null
            f.foreground.value = false; settle()
            f.foreground.value = true; settle()
            assertEquals(0, f.attempts)
            f.owner(Any()); settle()
            assertEquals(1, f.attempts)
            assertFalse(f.notes.any { it.contains("private") })
        } finally { f.policy.close(); settle() }
    }

    @Test fun closeCancelsWorkReleasesObserverAndPermanentlyInvalidatesLease(): Unit = runBlocking {
        val f = Fixture(this)
        f.selection = { awaitCancellation() }
        f.start(Any()); settle()
        val lease = f.leases.single()
        f.policy.close(); f.policy.close(); settle()
        assertEquals(1, f.cancelled)
        assertEquals(0, f.subscriptions)
        assertFalse(lease())
        f.connected.value = false; settle()
        f.connected.value = true; f.owner(Any()); settle()
        assertEquals(1, f.factories)
        assertEquals(1, f.attempts)
    }

    private class Fixture(scope: CoroutineScope) {
        val connected = MutableStateFlow(false)
        val enabled = MutableStateFlow(true)
        val foreground = MutableStateFlow(false)
        val musicEvents = MutableSharedFlow<Any?>(replay = 1, extraBufferCapacity = 16).apply { tryEmit(null) }
        val currentOwner = AtomicReference<Any?>(null)
        var factories = 0
        var subscriptions = 0
        var attempts = 0
        var cancelled = 0
        var observationError: Exception? = null
        var readinessError: Exception? = null
        var selection: suspend (() -> Boolean) -> TrackControlResult = { TrackControlResult.REQUESTED }
        val leases = mutableListOf<() -> Boolean>()
        val notes = mutableListOf<String>()
        val policy = AutomaticMusicSourcePolicy(scope, connected, enabled, foreground,
            music = { factories++; musicFlow() },
            current = { token -> readinessError?.let { throw it }; currentOwner.get() === token },
            select = { lease ->
                attempts++
                leases += lease
                try { selection(lease) } catch (cancelled: CancellationException) {
                    this.cancelled++
                    throw cancelled
                }
            }, note = notes::add)

        suspend fun owner(token: Any?) { currentOwner.set(token); musicEvents.emit(token) }
        suspend fun start(token: Any) { owner(token); foreground.value = true; connected.value = true }
        private fun musicFlow(): Flow<Any?> = flow {
            subscriptions++
            try { observationError?.let { throw it }; emitAll(musicEvents) } finally { subscriptions-- }
        }
    }

    private class EqualOwner {
        override fun equals(other: Any?): Boolean = other is EqualOwner
        override fun hashCode(): Int = 1
    }

    private suspend fun settle() { repeat(12) { yield() } }
}
