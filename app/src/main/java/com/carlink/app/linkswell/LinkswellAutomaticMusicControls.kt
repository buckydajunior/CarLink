package com.carlink.app.linkswell

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.carlink.app.ui.UiPreferences
import com.carlink.app.ui.wired.TrackControlsForeground
import com.carlink.core.connection.Connection
import com.carlink.core.connection.toLinkState
import com.carlink.core.core.LinkStage
import com.carlink.core.diagnostics.EventLog
import com.shilapi.xcertplay.CarPlayHostActivity
import com.shilapi.xcertplay.CarPlayHostIntegration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Idle installation is only lifecycle registration; source observation starts at projection. */
internal class LinkswellAutomaticMusicControls(
    private val app: Application,
    private val controls: () -> LinkswellMusicControls,
) : Application.ActivityLifecycleCallbacks, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val foreground = MutableStateFlow(false)
    private val enabled = MutableStateFlow(true)
    private val _result = MutableStateFlow<TrackControlResult?>(null)
    val result = _result.asStateFlow()
    private var configured = false
    private var started = false
    private var installed = false
    private var closed = false
    private var activity: Activity? = null
    private var lease: TrackControlsForeground? = null
    private var policy: AutomaticMusicSourcePolicy? = null
    private var resultOwner: Any? = null

    fun install() {
        if (closed || installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(this)
    }

    fun setEnabled(value: Boolean) {
        if (closed) return
        configured = true
        enabled.value = value
        if (!value) { resultOwner = null; _result.value = null }
    }

    override fun onActivityResumed(next: Activity) {
        if (closed) return
        if (next !is CarPlayHostActivity) return
        lease?.close()
        activity = next
        lease = TrackControlsForeground(next.window.decorView, next.lifecycle) { foreground.value = it }
            .also { it.observe() }
        if (started) return
        started = true
        scope.launch {
            if (!configured) {
                val saved = withContext(Dispatchers.IO) { UiPreferences(app).automaticTrackControls }
                if (!configured) enabled.value = saved
            }
            // A projection already exists: do not instantiate Connection or the engine at boot.
            val session = Connection.get(app)
            val connected = session.state.map { it.toLinkState().stage == LinkStage.CONNECTED }
                .onEach { if (!it) { resultOwner = null; _result.value = null } }
                .stateIn(scope, SharingStarted.Eagerly, session.state.value.toLinkState().stage == LinkStage.CONNECTED)
            policy = AutomaticMusicSourcePolicy(scope, connected, enabled, foreground,
                music = CarPlayHostIntegration::musicSourceChanges,
                current = CarPlayHostIntegration::isCurrentMusicSource,
                select = { visible ->
                    val owner = Any().also { resultOwner = it }
                    _result.value = TrackControlResult.CHECKING
                    try {
                        controls().request(visible).also { if (resultOwner === owner) _result.value = it }
                    } catch (cancelled: CancellationException) {
                        if (resultOwner === owner) _result.value = null
                        throw cancelled
                    }
                }, note = { EventLog.add("Linkswell", it) })
        }
    }

    private fun leave(next: Activity) {
        if (activity !== next) return
        activity = null
        lease?.close()
        lease = null
    }

    override fun onActivityPaused(next: Activity) = leave(next)
    override fun onActivityDestroyed(next: Activity) = leave(next)
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun close() {
        if (closed) return
        closed = true
        lease?.close()
        lease = null
        activity = null
        policy?.close()
        scope.cancel()
        resultOwner = null
        _result.value = null
        if (installed) app.unregisterActivityLifecycleCallbacks(this)
        installed = false
    }
}
