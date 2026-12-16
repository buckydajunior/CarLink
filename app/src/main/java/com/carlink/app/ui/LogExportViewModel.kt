package com.carlink.app.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.carlink.app.BuildConfig
import com.carlink.app.R
import com.carlink.app.diagnostics.ConnectionLog
import com.carlink.app.diagnostics.LogDocumentStore
import com.shilapi.xcertplay.AirPlayPersistence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.Locale

enum class LogExportStage { IDLE, PREPARING, CHOOSING, SAVING, SHARING, SAVED, CANCELLED, FAILED }

data class LogExportUiState(val stage: LogExportStage = LogExportStage.IDLE, val message: String? = null) {
    val busy: Boolean get() = when (stage) {
        LogExportStage.PREPARING, LogExportStage.CHOOSING, LogExportStage.SAVING, LogExportStage.SHARING -> true
        else -> false
    }
}

internal data class LogExportRequest(val filename: String, val save: Boolean)

/** Capture before opening external UI; keep the immutable capture across picker recreation/retry. */
class LogExportViewModel(application: Application, private val savedState: SavedStateHandle) : AndroidViewModel(application) {
    private val app = application
    private var route: Route? = null
    private var operation: Job? = null
    internal var workerDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val _ui = MutableStateFlow(LogExportUiState(message =
        if (savedState.get<String>(PREPARED) != null) app.getString(R.string.carlink_f150_log_retained) else null))
    val ui = _ui.asStateFlow()
    private val _requests = MutableStateFlow<LogExportRequest?>(null)
    internal val requests = _requests.asStateFlow()

    internal fun onRouteShown(next: Route) {
        route = next
        if (!exportRoute() && (_requests.value != null ||
            _ui.value.stage == LogExportStage.PREPARING || _ui.value.stage == LogExportStage.CHOOSING)) {
            operation?.cancel()
            _requests.value = null
            _ui.value = LogExportUiState()
        }
    }

    fun saveToUsb() = prepare(save = true)
    fun share() = prepare(save = false)

    private fun prepare(save: Boolean) {
        if (_ui.value.busy || !exportRoute()) return
        _ui.value = state(LogExportStage.PREPARING, R.string.carlink_f150_log_preparing)
        operation = viewModelScope.launch {
            try {
                val retained = savedState.get<String>(PREPARED)
                val filename = withContext(workerDispatcher) {
                    val kept = retained?.let { runCatching { LogDocumentStore.require(app, it) }.getOrNull() }
                    if (save) {
                        (kept ?: LogDocumentStore.prepare(app, header())).filename
                    } else {
                        (if (kept != null) LogDocumentStore.sharePrepared(app, kept.filename)
                        else ConnectionLog.export(app, header())).name
                    }
                }
                if (!exportRoute()) return@launch
                if (save) savedState[PREPARED] = filename
                _requests.value = LogExportRequest(filename, save)
                _ui.value = state(if (save) LogExportStage.CHOOSING else LogExportStage.SHARING,
                    if (save) R.string.carlink_f150_log_choose else R.string.carlink_f150_log_sharing)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _ui.value = state(LogExportStage.FAILED, R.string.carlink_f150_log_prepare_failed)
            }
        }
    }

    /** Home consumes these only while RESUMED. Route changes discard delayed external launches. */
    internal fun takeRequest(expected: LogExportRequest): Boolean {
        if (!exportRoute() || _requests.value != expected) return false
        _requests.value = null
        return true
    }

    internal fun pickerUnavailable() {
        _ui.value = state(LogExportStage.FAILED, R.string.carlink_f150_log_picker_unavailable)
    }

    internal fun shared(opened: Boolean) {
        _ui.value = state(if (opened) LogExportStage.IDLE else LogExportStage.FAILED,
            if (opened) R.string.carlink_f150_log_shared else R.string.carlink_f150_log_share_unavailable)
    }

    internal fun destinationChosen(uri: Uri?) {
        val filename = savedState.get<String>(PREPARED) ?: return
        if (_ui.value.stage == LogExportStage.SAVING) return
        if (uri == null) {
            _ui.value = state(LogExportStage.CANCELLED, R.string.carlink_f150_log_cancelled)
            return
        }
        _ui.value = state(LogExportStage.SAVING, R.string.carlink_f150_log_saving)
        operation = viewModelScope.launch {
            try {
                val result = runInterruptible(workerDispatcher) { LogDocumentStore.save(app, filename, uri) }
                savedState.remove<String>(PREPARED)
                _ui.value = LogExportUiState(LogExportStage.SAVED, app.getString(R.string.carlink_f150_log_saved,
                    result.displayName, String.format(Locale.getDefault(), "%,d", result.bytes)))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _ui.value = state(LogExportStage.FAILED, R.string.carlink_f150_log_save_failed)
            }
        }
    }

    private fun exportRoute() = route == Route.SETTINGS || route == Route.CALL_AUDIO
    private fun state(stage: LogExportStage, message: Int) = LogExportUiState(stage, app.getString(message))

    private fun header(): String = "F-150 Lariat / Linkswell / USB CarPlay\n" +
        "Version ${BuildConfig.VERSION_NAME}; Android ${android.os.Build.VERSION.RELEASE}\n" +
        "Device ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}; " +
        "CarPlay width ${AirPlayPersistence.loadWidthPhysicalMm(app)} mm\n" +
        "Reported microphone: external, plugged into Linkswell\n" +
        "Software call echo cancellation requested: ${AirPlayPersistence.loadCallEchoCancellation(app)}"

    companion object {
        private const val PREPARED = "prepared_connection_log"

        internal fun createDocumentIntent(filename: String): Intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TITLE, filename)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }
}
