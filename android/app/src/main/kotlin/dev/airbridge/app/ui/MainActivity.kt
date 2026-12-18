package dev.airbridge.app.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.airbridge.app.AirBridgeApplication
import dev.airbridge.app.PairingState
import dev.airbridge.app.service.AirBridgeService

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { AirBridgeService.start(this) }

        setContent {
            AirBridgeTheme {
                val container = (application as AirBridgeApplication).container
                var destination by rememberSaveable { mutableStateOf(DESTINATION_HOME) }
                var scannerOpen by rememberSaveable { mutableStateOf(false) }

                if (scannerOpen) {
                    QrScannerScreen(
                        container = container,
                        onBack = { scannerOpen = false },
                        onPaired = { scannerOpen = false }
                    )
                } else {
                    Scaffold(
                        bottomBar = {
                            NavigationBar {
                                NavigationBarItem(
                                    selected = destination == DESTINATION_HOME,
                                    onClick = { destination = DESTINATION_HOME },
                                    icon = { Icon(Icons.Outlined.Home, contentDescription = null) },
                                    label = { Text("Home") }
                                )
                                NavigationBarItem(
                                    selected = destination == DESTINATION_SETTINGS,
                                    onClick = { destination = DESTINATION_SETTINGS },
                                    icon = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                                    label = { Text("Settings") }
                                )
                            }
                        }
                    ) { padding ->
                        when (destination) {
                            DESTINATION_HOME -> HomeScreen(
                                container = container,
                                modifier = Modifier.padding(padding),
                                onScan = {
                                    container.state.setPairing(PairingState.Idle)
                                    scannerOpen = true
                                },
                                onOpenSettings = { destination = DESTINATION_SETTINGS }
                            )

                            else -> SettingsScreen(
                                container = container,
                                modifier = Modifier.padding(padding)
                            )
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val DESTINATION_HOME = "home"
        const val DESTINATION_SETTINGS = "settings"
    }
}
