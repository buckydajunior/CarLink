package com.carlink.app.ui.wired

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.carlink.app.R
import com.carlink.app.linkswell.LinkswellMusicControls
import com.carlink.app.linkswell.TrackControlResult
import com.carlink.app.ui.theme.CarLinkTokens
import kotlinx.coroutines.launch

@Composable
internal fun TrackControlsPanel(controls: LinkswellMusicControls, automatic: Boolean,
    onAutomatic: (Boolean) -> Unit, automaticResult: TrackControlResult?) {
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val foreground = remember(view, lifecycle) { TrackControlsForeground(view, lifecycle) }
    DisposableEffect(foreground) {
        foreground.observe()
        onDispose { foreground.close() }
    }
    var result by remember { mutableStateOf(TrackControlResult.IDLE) }
    val shown = if (result == TrackControlResult.IDLE) automaticResult ?: result else result
    TrackControlsContent(shown, automatic = automatic, onAutomatic = onAutomatic, onUse = {
        if (shown != TrackControlResult.CHECKING) {
            result = TrackControlResult.CHECKING
            scope.launch {
                result = controls.request(foreground::isVisible)
            }
        }
    })
}

@Composable
internal fun TrackControlsContent(result: TrackControlResult = TrackControlResult.IDLE, onUse: () -> Unit = {},
    automatic: Boolean = true, onAutomatic: (Boolean) -> Unit = {}) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.carlink_f150_track_title), style = MaterialTheme.typography.titleLarge)
            PreferenceSwitch(stringResource(R.string.carlink_f150_track_automatic), automatic, onAutomatic)
            Text(stringResource(R.string.carlink_f150_track_help), style = MaterialTheme.typography.bodyLarge)
            OutlinedButton(onUse, Modifier.fillMaxWidth().heightIn(min = CarLinkTokens.dimens.minTouch),
                enabled = result != TrackControlResult.CHECKING) {
                Text(stringResource(R.string.carlink_f150_track_use))
            }
            val status = when (result) {
                TrackControlResult.IDLE -> null
                TrackControlResult.CHECKING -> R.string.carlink_f150_track_checking
                TrackControlResult.NEED_MUSIC -> R.string.carlink_f150_track_need_music
                TrackControlResult.NOT_VISIBLE -> R.string.carlink_f150_track_cancelled
                TrackControlResult.UNSAFE -> R.string.carlink_f150_track_unsafe
                TrackControlResult.ALREADY_AVAILABLE -> R.string.carlink_f150_track_already
                TrackControlResult.UNSUPPORTED_SOURCE -> R.string.carlink_f150_track_source_unsupported
                TrackControlResult.REQUESTED -> R.string.carlink_f150_track_requested
                TrackControlResult.NOT_CONFIRMED -> R.string.carlink_f150_track_not_confirmed
                TrackControlResult.UNAVAILABLE -> R.string.carlink_f150_track_unavailable
                TrackControlResult.UNSUPPORTED_FIRMWARE -> R.string.carlink_f150_track_firmware_unsupported
                TrackControlResult.BUSY -> R.string.carlink_f150_track_checking
            }
            status?.let {
                Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
