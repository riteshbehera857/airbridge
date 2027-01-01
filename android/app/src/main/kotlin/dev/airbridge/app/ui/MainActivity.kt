package dev.airbridge.app.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.airbridge.app.AirBridgeApplication
import dev.airbridge.app.PairingState
import dev.airbridge.app.service.AirBridgeService
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        runCatching { AirBridgeService.start(this) }

        setContent {
            AirBridgeTheme {
                val container = (application as AirBridgeApplication).container
                var destination by rememberSaveable { mutableStateOf(DESTINATION_HOME) }
                var scannerOpen by rememberSaveable { mutableStateOf(false) }
                val lastError by container.state.lastError.collectAsStateWithLifecycle()
                val snackbarHostState = remember { SnackbarHostState() }
                val scope = rememberCoroutineScope()

                val showMessage: (String) -> Unit = remember(snackbarHostState, scope) {
                    { message ->
                        scope.launch { snackbarHostState.showSnackbar(message) }
                    }
                }

                LaunchedEffect(lastError) {
                    val error = lastError ?: return@LaunchedEffect
                    snackbarHostState.showSnackbar(error)
                    container.state.setError(null)
                }

                // System Back on the scanner returns to the main screen, same as its back arrow.
                BackHandler(enabled = scannerOpen) { scannerOpen = false }

                AnimatedContent(
                    targetState = scannerOpen,
                    transitionSpec = {
                        fadeIn(tween(220)) togetherWith fadeOut(tween(180))
                    },
                    label = "rootNavigation"
                ) { isScannerOpen ->
                    if (isScannerOpen) {
                        QrScannerScreen(
                            container = container,
                            onBack = { scannerOpen = false },
                            onPaired = { scannerOpen = false }
                        )
                    } else {
                        Scaffold(
                            containerColor = MaterialTheme.colorScheme.background,
                            snackbarHost = { SnackbarHost(snackbarHostState) },
                            bottomBar = {
                                val navItemColors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onSurface,
                                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                    indicatorColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Column {
                                    HorizontalDivider(
                                        thickness = 1.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                    NavigationBar(
                                        containerColor = MaterialTheme.colorScheme.background,
                                        tonalElevation = 0.dp
                                    ) {
                                        val homeSelected = destination == DESTINATION_HOME
                                        NavigationBarItem(
                                            selected = homeSelected,
                                            onClick = { destination = DESTINATION_HOME },
                                            icon = {
                                                Icon(
                                                    if (homeSelected) Icons.Filled.Home else Icons.Outlined.Home,
                                                    contentDescription = null
                                                )
                                            },
                                            label = { Text("Home") },
                                            colors = navItemColors
                                        )
                                        val filesSelected = destination == DESTINATION_FILES
                                        NavigationBarItem(
                                            selected = filesSelected,
                                            onClick = { destination = DESTINATION_FILES },
                                            icon = {
                                                Icon(
                                                    if (filesSelected) Icons.Filled.Folder else Icons.Outlined.Folder,
                                                    contentDescription = null
                                                )
                                            },
                                            label = { Text("Files") },
                                            colors = navItemColors
                                        )
                                        val remoteSelected = destination == DESTINATION_REMOTE
                                        NavigationBarItem(
                                            selected = remoteSelected,
                                            onClick = { destination = DESTINATION_REMOTE },
                                            icon = {
                                                Icon(
                                                    if (remoteSelected) Icons.Filled.SettingsRemote else Icons.Outlined.SettingsRemote,
                                                    contentDescription = null
                                                )
                                            },
                                            label = { Text("Remote") },
                                            colors = navItemColors
                                        )
                                        val settingsSelected = destination == DESTINATION_SETTINGS
                                        NavigationBarItem(
                                            selected = settingsSelected,
                                            onClick = { destination = DESTINATION_SETTINGS },
                                            icon = {
                                                Icon(
                                                    if (settingsSelected) Icons.Filled.Settings else Icons.Outlined.Settings,
                                                    contentDescription = null
                                                )
                                            },
                                            label = { Text("Settings") },
                                            colors = navItemColors
                                        )
                                    }
                                }
                            }
                        ) { padding ->
                            AnimatedContent(
                                targetState = destination,
                                transitionSpec = {
                                    fadeIn(tween(220)) togetherWith fadeOut(tween(180))
                                },
                                label = "tabNavigation"
                            ) { currentDestination ->
                                when (currentDestination) {
                                    DESTINATION_HOME -> HomeScreen(
                                        container = container,
                                        modifier = Modifier.padding(padding),
                                        onScan = {
                                            val problem = container.state.identityProblem.value
                                            if (problem != null) {
                                                showMessage(problem)
                                            } else {
                                                container.state.setPairing(PairingState.Idle)
                                                scannerOpen = true
                                            }
                                        },
                                        onOpenSettings = { destination = DESTINATION_SETTINGS },
                                        onShowMessage = showMessage
                                    )

                                    DESTINATION_FILES -> MacStorageScreen(
                                        container = container,
                                        modifier = Modifier.padding(padding),
                                        onShowMessage = showMessage
                                    )

                                    DESTINATION_REMOTE -> RemoteScreen(
                                        container = container,
                                        modifier = Modifier.padding(padding),
                                        onShowMessage = showMessage
                                    )

                                    else -> SettingsScreen(
                                        container = container,
                                        modifier = Modifier.padding(padding),
                                        onShowMessage = showMessage
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val DESTINATION_HOME = "home"
        const val DESTINATION_FILES = "files"
        const val DESTINATION_REMOTE = "remote"
        const val DESTINATION_SETTINGS = "settings"
    }
}
