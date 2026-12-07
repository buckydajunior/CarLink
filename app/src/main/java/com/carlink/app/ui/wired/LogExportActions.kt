package com.carlink.app.ui.wired

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.carlink.app.R
import com.carlink.app.ui.LogExportStage
import com.carlink.app.ui.LogExportUiState
import com.carlink.app.ui.theme.CarLinkTokens

@Composable
fun LogExportActions(state: LogExportUiState = LogExportUiState(), onSave: () -> Unit = {}, onShare: () -> Unit = {}) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.carlink_f150_log_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.carlink_f150_log_usb_help), style = MaterialTheme.typography.bodyLarge)
            Button(onSave, Modifier.fillMaxWidth().heightIn(min = CarLinkTokens.dimens.minTouch), enabled = !state.busy) {
                Text(stringResource(R.string.carlink_f150_save_log_usb))
            }
            OutlinedButton(onShare, Modifier.fillMaxWidth().heightIn(min = CarLinkTokens.dimens.minTouch), enabled = !state.busy) {
                Text(stringResource(R.string.carlink_f150_share_log))
            }
            state.message?.let { message ->
                Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (state.stage == LogExportStage.FAILED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
