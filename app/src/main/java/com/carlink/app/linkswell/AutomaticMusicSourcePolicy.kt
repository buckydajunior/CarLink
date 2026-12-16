package com.carlink.app.linkswell

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** One event-driven attempt for each eligible music owner during a connected interval. */
internal class AutomaticMusicSourcePolicy(
    scope: CoroutineScope,
    private val connected: StateFlow<Boolean>,
    private val enabled: StateFlow<Boolean>,
    private val foreground: StateFlow<Boolean>,
    private val music: () -> Flow<Any?>,
    private val current: (Any) -> Boolean,
    private val select: suspend (() -> Boolean) -> TrackControlResult,
    private val note: (String) -> Unit,
) : AutoCloseable {
    private class Input(val enabled: Boolean, val foreground: Boolean, val token: Any?)

    private val job = scope.launch {
        connected.collectLatest connection@{ isConnected ->
            if (!isConnected) return@connection
            var consumed: Any? = null
            try {
                // Merely constructing this policy while disconnected does not observe the engine.
                combine(enabled, foreground, music()) { on, visible, token -> Input(on, visible, token) }
                    .distinctUntilChanged { old, new ->
                        old.enabled == new.enabled && old.foreground == new.foreground && old.token === new.token
                    }
                    .collectLatest selection@{ input ->
                        val token = input.token ?: return@selection
                        if (!input.enabled || !input.foreground || token === consumed) return@selection
                        val ready = try {
                            current(token)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            consumed = token
                            note("automatic music source readiness unavailable error=${error.javaClass.simpleName}; no retry")
                            false
                        }
                        if (!ready) return@selection
                        // Consume before any suspension/dispatch, including skips and failures.
                        consumed = token
                        val requestJob = currentCoroutineContext().job
                        try {
                            val result = select {
                                requestJob.isActive && connected.value && enabled.value &&
                                    foreground.value && current(token)
                            }
                            note("automatic music source result=${result.name.lowercase()}; attempt consumed")
                        } catch (cancelled: CancellationException) {
                            note("automatic music source cancelled; attempt consumed")
                            throw cancelled
                        } catch (error: Exception) {
                            note("automatic music source unavailable error=${error.javaClass.simpleName}; no retry")
                        }
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A failed input stream is not restarted within this connected interval.
                note("automatic music source observation unavailable error=${error.javaClass.simpleName}; no retry")
            }
        }
    }

    override fun close() { job.cancel() }
}
