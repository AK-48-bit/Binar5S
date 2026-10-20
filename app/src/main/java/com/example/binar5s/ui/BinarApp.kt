package com.example.binar5s.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.binar5s.R
import com.example.binar5s.session.BinarSession
import com.example.binar5s.ui.theme.Binar5STheme

/**
 * Application shell: permission gate + bottom navigation with the five sections of the app.
 *
 * The tab indices are named because the live panel is selected automatically once data arrives.
 */
private const val TAB_CONNECT = 0
private const val TAB_PANEL = 1
private const val TAB_WORKLOG = 2
private const val TAB_SETTINGS = 3
private const val TAB_LOG = 4
private const val TAB_ABOUT = 5

@Composable
fun BinarApp(session: BinarSession) {
    val context = LocalContext.current
    var permissionsGranted by remember { mutableStateOf(hasAllBlePermissions(context)) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        permissionsGranted = hasAllBlePermissions(context)
    }

    if (!permissionsGranted) {
        PermissionScreen(
            onRequest = { permissionLauncher.launch(requiredBlePermissions().toTypedArray()) },
            onOpenSettings = { openAppSettings(context) },
        )
        return
    }

    var selectedTab by rememberSaveable { mutableIntStateOf(TAB_CONNECT) }

    // Reconnect to the heater that last delivered readings. Runs once, after the permissions are
    // in place, and survives rotation via rememberSaveable so it cannot fire twice.
    var autoConnectDone by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(permissionsGranted) {
        if (permissionsGranted && !autoConnectDone) {
            autoConnectDone = true
            session.autoConnectIfAvailable()
        }
    }

    // Jump to the live panel as soon as real data starts flowing, so the user is not left
    // staring at an empty screen wondering whether the connection worked. This fires once per
    // session: the value only changes when the first usable reading arrives, so it never fights
    // the user afterwards.
    val ui by session.ui.collectAsState()
    LaunchedEffect(ui.liveDataStartedAt) {
        if (ui.liveDataStartedAt > 0L) selectedTab = TAB_PANEL
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = { BottomBar(selectedTab) { selectedTab = it } },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (selectedTab) {
                TAB_CONNECT -> ConnectScreen(session)
                TAB_PANEL -> PanelScreen(session)
                TAB_WORKLOG -> StageLogScreen(session)
                TAB_SETTINGS -> SettingsScreen(session)
                TAB_LOG -> LogScreen(session.diagnostics)
                TAB_ABOUT -> AboutScreen(session)
                else -> ConnectScreen(session)
            }
        }
    }
}

@Composable
private fun BottomBar(selected: Int, onSelect: (Int) -> Unit) {
    // Six short labels: they have to stay readable on a 360 dp wide phone.
    val labels = listOf(
        stringResource(R.string.nav_connect),
        stringResource(R.string.nav_panel),
        stringResource(R.string.nav_worklog),
        stringResource(R.string.nav_settings),
        stringResource(R.string.nav_log),
        stringResource(R.string.nav_about),
    )
    Surface(tonalElevation = 3.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // The bar has to stay tall enough for its labels regardless of how the system
                // reports the navigation bar inset.
                .heightIn(min = 56.dp)
                .navigationBarsPadding(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            labels.forEachIndexed { index, label ->
                val isSelected = index == selected
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onSelect(index) }
                        .padding(vertical = 8.dp, horizontal = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

/**
 * Without the permissions the app explains why it needs them and offers a retry.
 */
@Composable
private fun PermissionScreen(onRequest: () -> Unit, onOpenSettings: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(R.string.perm_title),
            style = MaterialTheme.typography.titleLarge,
        )
        Text(
            text = stringResource(R.string.perm_explain),
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(onClick = onRequest) {
            Text(stringResource(R.string.perm_request))
        }
        Button(onClick = onOpenSettings) {
            Text(stringResource(R.string.perm_settings))
        }
    }
}

/**
 * Pins down the bottom bar. Six labels on a 360 dp phone is the tightest case, so it is the one
 * rendered here: the labels must not be clipped by the navigation bar inset.
 */
@Preview(name = "Bottom bar 360dp", showBackground = true, widthDp = 360)
@Composable
private fun BottomBarPreview() {
    Binar5STheme(dynamicColor = false) {
        BottomBar(selected = TAB_WORKLOG, onSelect = {})
    }
}
