package com.carlink.app.ui.wired

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.carlink.app.R
import com.carlink.app.launcher.HomeSelection
import com.carlink.app.launcher.LauncherAccess
import com.carlink.app.ui.theme.CarLinkTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

@Composable
internal fun LauncherPanel(openFactoryHome: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var selection by remember { mutableStateOf(HomeSelection.OTHER) }
    LaunchedEffect(context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            selection = withContext(Dispatchers.IO) { LauncherAccess.selection(context.applicationContext) }
            awaitCancellation() // Refresh once on return from Android's chooser; no polling.
        }
    }
    LauncherContent(selection, choose = {
        if (!LauncherAccess.openHomeSettings(context)) {
            Toast.makeText(context, R.string.carlink_f150_home_settings_unavailable, Toast.LENGTH_LONG).show()
        }
    }, openFactoryHome = openFactoryHome)
}

@Composable
internal fun LauncherContent(selection: HomeSelection = HomeSelection.OTHER,
    choose: () -> Unit = {}, openFactoryHome: () -> Unit = {}) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.carlink_f150_home_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.carlink_f150_home_body), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(when (selection) {
                HomeSelection.OUR_APP -> R.string.carlink_f150_home_selected
                HomeSelection.OTHER -> R.string.carlink_f150_home_choose_hint
                HomeSelection.UNAVAILABLE -> R.string.carlink_f150_home_status_unavailable
            }), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge)
            Button(choose, Modifier.fillMaxWidth().heightIn(min = CarLinkTokens.dimens.minTouch)) {
                Text(stringResource(R.string.carlink_f150_home_choose))
            }
            OutlinedButton(openFactoryHome, Modifier.fillMaxWidth().heightIn(min = CarLinkTokens.dimens.minTouch)) {
                Text(stringResource(R.string.carlink_f150_linkswell_home))
            }
        }
    }
}
