package com.carlink.app.linkswell

import android.content.Context
import com.carlink.core.connection.Connection
import com.carlink.core.connection.toLinkState
import com.carlink.core.core.LinkStage
import com.carlink.core.diagnostics.EventLog
import com.shilapi.xcertplay.CarPlayHostIntegration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex

internal enum class TrackControlResult {
    IDLE, CHECKING, NEED_MUSIC, NOT_VISIBLE, UNSAFE, ALREADY_AVAILABLE, UNSUPPORTED_SOURCE,
    REQUESTED, NOT_CONFIRMED, UNAVAILABLE, UNSUPPORTED_FIRMWARE, BUSY,
}

internal interface MusicReadiness {
    fun token(): Any?
    fun current(token: Any): Boolean
    fun inCall(): Boolean
}

internal interface MusicSourceSession {
    suspend fun snapshot(): LinkswellMediaService.Snapshot
    suspend fun requestHandoff(eligible: (LinkswellMediaService.Snapshot) -> Boolean, dispatched: () -> Unit): Boolean
}

internal interface MusicSourceGateway {
    suspend fun <T> withSession(block: suspend MusicSourceSession.() -> T): T
}

/** An explicit one-shot source selection, never an automatic key/focus/reconnect policy. */
internal class LinkswellMusicControls(
    context: Context,
    private val readiness: MusicReadiness = object : MusicReadiness {
        override fun token(): Any? = CarPlayHostIntegration.musicSourceToken()
        override fun current(token: Any): Boolean = CarPlayHostIntegration.isCurrentMusicSource(token) &&
            Connection.get(context).state.value.toLinkState().stage == LinkStage.CONNECTED
        override fun inCall(): Boolean = CarPlayHostIntegration.isCallActive(context)
    },
    private val gateway: MusicSourceGateway = object : MusicSourceGateway {
        override suspend fun <T> withSession(block: suspend MusicSourceSession.() -> T): T =
            LinkswellMediaService.withService(context) {
                val native = this
                object : MusicSourceSession {
                    override suspend fun snapshot() = native.snapshot()
                    override suspend fun requestHandoff(eligible: (LinkswellMediaService.Snapshot) -> Boolean,
                        dispatched: () -> Unit) = native.requestHandoff(eligible, dispatched)
                }.block()
            }
    },
    private val note: (String) -> Unit = { EventLog.add("Linkswell", it) },
    private val awaitSource: suspend () -> Unit = { delay(300) },
) {
    private val operation = Mutex()

    suspend fun request(visible: () -> Boolean): TrackControlResult {
        if (!operation.tryLock()) return TrackControlResult.BUSY
        var dispatched = false
        var stage = "readiness"
        try {
            val token = readiness.token() ?: return blocked(TrackControlResult.NEED_MUSIC)
            guard(token, visible)?.let { return blocked(it) }
            stage = "verify_bind"
            return gateway.withSession {
                stage = "read_before"
                val before = snapshot()
                note("track source before mode=${before.mode} reverse=${before.reversing} bt=${before.bluetoothState}")
                currentCoroutineContext().ensureActive()
                guard(token, visible, before)?.let { return@withSession blocked(it) }
                stage = "handoff"
                var skipped: TrackControlResult? = null
                val accepted = requestHandoff(eligible = { latest ->
                    // Runs on the Binder worker: use a thread-safe foreground lease, not View access.
                    note("track source dispatch check mode=${latest.mode} reverse=${latest.reversing} bt=${latest.bluetoothState}")
                    guard(token, visible, latest).also { skipped = it } == null
                }, dispatched = { dispatched = true })
                if (!accepted) return@withSession blocked(skipped ?: TrackControlResult.UNAVAILABLE)
                note("track source handoff requested via=binder125 target=99 from=${before.mode}; not a key acknowledgement")
                stage = "readback_wait"
                awaitSource() // One status readback, not a retry or periodic reclaim loop.
                stage = "read_after"
                val after = snapshot()
                note("track source after mode=${after.mode} reverse=${after.reversing} bt=${after.bluetoothState}")
                if (after.reversing || after.bluetoothState >= 4 || readiness.inCall()) {
                    return@withSession TrackControlResult.UNSAFE
                }
                if (androidMediaKeysAllowed(after.mode)) TrackControlResult.REQUESTED else TrackControlResult.NOT_CONFIRMED
            }
        } catch (error: TimeoutCancellationException) {
            failure(stage, error, dispatched)
            return failed(dispatched)
        } catch (cancelled: CancellationException) {
            note("track source check cancelled stage=$stage dispatched=$dispatched; no automatic retry")
            throw cancelled
        } catch (error: UnsupportedOperationException) {
            failure(stage, error, dispatched)
            return if (dispatched) failed(true) else blocked(TrackControlResult.UNSUPPORTED_FIRMWARE)
        } catch (error: Exception) {
            failure(stage, error, dispatched)
            return failed(dispatched)
        } finally {
            operation.unlock()
        }
    }

    /** Readiness queries and the foreground lease are safe to read on the Binder worker. */
    private fun guard(token: Any, visible: () -> Boolean,
        native: LinkswellMediaService.Snapshot? = null): TrackControlResult? {
        if (!visible()) return TrackControlResult.NOT_VISIBLE
        if (!readiness.current(token)) return TrackControlResult.NEED_MUSIC
        if (readiness.inCall() || native?.reversing == true || (native?.bluetoothState ?: 0) >= 4) {
            return TrackControlResult.UNSAFE
        }
        if (native != null) {
            if (androidMediaKeysAllowed(native.mode)) return TrackControlResult.ALREADY_AVAILABLE
            if (native.mode !in setOf(1, 6, 7, 11)) return TrackControlResult.UNSUPPORTED_SOURCE
        }
        return null
    }

    private fun failure(stage: String, error: Exception, dispatched: Boolean) {
        // Only fixed stage + exception type: never copy platform messages containing paths/identifiers.
        note("track source failure stage=$stage error=${error.javaClass.simpleName} dispatched=$dispatched")
    }

    private fun failed(dispatched: Boolean): TrackControlResult = if (dispatched) {
        note("track source handoff dispatch attempted; outcome unconfirmed; no retry")
        TrackControlResult.NOT_CONFIRMED
    } else blocked(TrackControlResult.UNAVAILABLE)

    private fun blocked(result: TrackControlResult): TrackControlResult {
        note("track source result=${result.name.lowercase()}; no handoff")
        return result
    }

    companion object {
        internal fun androidMediaKeysAllowed(mode: Int): Boolean = mode in 41..255 || mode in setOf(0, 32, 39)
    }
}
