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
    suspend fun requestHandoff()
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
                    override suspend fun requestHandoff() = native.requestHandoff()
                }.block()
            }
    },
    private val note: (String) -> Unit = { EventLog.add("Linkswell", it) },
    private val awaitSource: suspend () -> Unit = { delay(300) },
) {
    private val operation = Mutex()

    suspend fun request(visible: () -> Boolean): TrackControlResult {
        if (!operation.tryLock()) return TrackControlResult.BUSY
        var sent = false
        try {
            val token = readiness.token() ?: return blocked(TrackControlResult.NEED_MUSIC)
            if (!visible()) return blocked(TrackControlResult.NOT_VISIBLE)
            if (!readiness.current(token)) return blocked(TrackControlResult.NEED_MUSIC)
            if (readiness.inCall()) return blocked(TrackControlResult.UNSAFE)
            return gateway.withSession {
                val before = snapshot()
                note("track source before mode=${before.mode} reverse=${before.reversing} bt=${before.bluetoothState}")
                currentCoroutineContext().ensureActive()
                // Recheck after all background verification/binding/reads, immediately before sending.
                if (!visible()) return@withSession blocked(TrackControlResult.NOT_VISIBLE)
                if (!readiness.current(token)) return@withSession blocked(TrackControlResult.NEED_MUSIC)
                if (readiness.inCall() || before.reversing || before.bluetoothState >= 4) {
                    return@withSession blocked(TrackControlResult.UNSAFE)
                }
                if (androidMediaKeysAllowed(before.mode)) {
                    return@withSession blocked(TrackControlResult.ALREADY_AVAILABLE)
                }
                // Only known native audio sources; never AUX/camera, TV, DVD or unknown modes.
                if (before.mode !in setOf(1, 6, 7, 11)) {
                    return@withSession blocked(TrackControlResult.UNSUPPORTED_SOURCE)
                }
                requestHandoff()
                sent = true
                note("track source handoff requested from=${before.mode}; OEM command is delayed, not acknowledged")
                awaitSource() // One status readback, not a retry or periodic reclaim loop.
                val after = snapshot()
                note("track source after mode=${after.mode} reverse=${after.reversing} bt=${after.bluetoothState}")
                if (after.reversing || after.bluetoothState >= 4 || readiness.inCall()) {
                    return@withSession TrackControlResult.UNSAFE
                }
                if (androidMediaKeysAllowed(after.mode)) TrackControlResult.REQUESTED else TrackControlResult.NOT_CONFIRMED
            }
        } catch (_: TimeoutCancellationException) {
            return failed(sent)
        } catch (cancelled: CancellationException) {
            note("track source check cancelled sent=$sent; no automatic retry")
            throw cancelled
        } catch (_: UnsupportedOperationException) {
            return if (sent) failed(true) else blocked(TrackControlResult.UNSUPPORTED_FIRMWARE)
        } catch (_: Exception) {
            return failed(sent)
        } finally {
            operation.unlock()
        }
    }

    private fun failed(sent: Boolean): TrackControlResult = if (sent) {
        note("track source handoff was sent; status verification unavailable; no retry")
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
