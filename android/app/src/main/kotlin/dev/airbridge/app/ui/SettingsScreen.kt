package dev.airbridge.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ServiceCommand
import dev.airbridge.core.TrustedPeer

@Composable
fun SettingsScreen(
    container: AppContainer,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val preferences = container.preferences
    val trustedPeers by container.state.trustedPeers.collectAsStateWithLifecycle()
    val autoCopyOtp by preferences.autoCopyOtp.collectAsStateWithLifecycle()
    val clipboardSync by preferences.clipboardSync.collectAsStateWithLifecycle()
    val autoAcceptFiles by preferences.autoAcceptTrustedFiles.collectAsStateWithLifecycle()
    val bleFallbackEnabled by preferences.bleFallbackEnabled.collectAsStateWithLifecycle()
    val relayEnabled by preferences.relayEnabled.collectAsStateWithLifecycle()
    val relayUrl by preferences.relayUrl.collectAsStateWithLifecycle()

    var refresh by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }

    val phonePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refresh++ }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh++ }
    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refresh++
        container.submit(ServiceCommand.RefreshTransports)
    }

    val notificationAccess = remember(refresh) {
        NotificationManagerCompat.getEnabledListenerPackages(context)
            .contains(context.packageName)
    }
    val phonePermissions = remember(refresh) {
        PHONE_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
    val bluetoothPermissionsGranted = remember(refresh) {
        Build.VERSION.SDK_INT < 31 || BLUETOOTH_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
    val notificationsGranted = remember(refresh) {
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }
    val ignoringBatteryOptimizations = remember(refresh) {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)

        SectionTitle("Permissions")
        PermissionCard(
            title = "Notification access",
            description = "Mirror notifications and send quick replies.",
            granted = notificationAccess,
            onAction = {
                openSettings(context, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
        )
        PermissionCard(
            title = "Phone & call permissions",
            description = "Show incoming calls and silence or reject them.",
            granted = phonePermissions,
            onAction = {
                if (phonePermissions) {
                    openSettings(
                        context,
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        context.packageName
                    )
                } else {
                    phonePermissionLauncher.launch(PHONE_PERMISSIONS)
                }
            }
        )
        PermissionCard(
            title = "Notifications",
            description = "Show the AirBridge relay notification.",
            granted = notificationsGranted,
            onAction = {
                if (Build.VERSION.SDK_INT >= 33 && !notificationsGranted) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    openNotificationSettings(context)
                }
            }
        )
        PermissionCard(
            title = "Battery optimization",
            description = "Exempt AirBridge so the relay keeps running.",
            granted = ignoringBatteryOptimizations,
            onAction = {
                openSettings(context, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            }
        )

        SectionTitle("Sync")
        ToggleRow(
            title = "Auto-copy OTPs",
            description = "Detect one-time codes in notifications and copy them.",
            checked = autoCopyOtp,
            onCheckedChange = preferences::setAutoCopyOtp
        )
        ToggleRow(
            title = "Clipboard sync",
            description = "Send and receive clipboard text while connected.",
            checked = clipboardSync,
            onCheckedChange = preferences::setClipboardSync
        )
        ToggleRow(
            title = "Auto-accept trusted files",
            description = "Accept files from paired Macs without asking.",
            checked = autoAcceptFiles,
            onCheckedChange = preferences::setAutoAcceptTrustedFiles
        )

        SectionTitle("Connectivity (Off-LAN)")
        ToggleRow(
            title = "Nearby Bluetooth",
            description = "Keep Continuity running over Bluetooth when the Mac is not on this network.",
            checked = bleFallbackEnabled,
            onCheckedChange = {
                preferences.setBleFallbackEnabled(it)
                container.submit(ServiceCommand.RefreshTransports)
            }
        )
        if (bleFallbackEnabled) {
            PermissionCard(
                title = "Bluetooth permissions",
                description = if (Build.VERSION.SDK_INT >= 31) {
                    "Allow AirBridge to find and connect to your Mac over Bluetooth."
                } else {
                    "Bluetooth access is granted at install time on this Android version."
                },
                granted = bluetoothPermissionsGranted,
                onAction = {
                    if (Build.VERSION.SDK_INT >= 31 && !bluetoothPermissionsGranted) {
                        bluetoothPermissionLauncher.launch(BLUETOOTH_PERMISSIONS)
                    } else {
                        openSettings(
                            context,
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            context.packageName
                        )
                    }
                }
            )
        }
        ToggleRow(
            title = "Blind E2EE Relay",
            description = "Reach your Mac through a blind relay when no direct path exists.",
            checked = relayEnabled,
            onCheckedChange = {
                preferences.setRelayEnabled(it)
                container.submit(ServiceCommand.RefreshTransports)
            }
        )
        if (relayEnabled) {
            RelayUrlCard(savedUrl = relayUrl) { url ->
                preferences.setRelayUrl(url)
                container.submit(ServiceCommand.RefreshTransports)
            }
        }

        SectionTitle("Background clipboard")
        BackgroundClipboardCard(context)

        SectionTitle("Trusted devices")
        if (trustedPeers.isEmpty()) {
            Text(
                "No paired Macs yet. Scan a pairing QR code from the Home tab.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            trustedPeers.forEach { peer ->
                TrustedPeerRow(peer = peer, onUnpair = { container.unpair(peer.deviceId) })
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PermissionCard(
    title: String,
    description: String,
    granted: Boolean,
    onAction: () -> Unit
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (granted) Icons.Outlined.CheckCircle else Icons.Outlined.Warning,
                contentDescription = null,
                tint = if (granted) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = onAction) {
                Text(if (granted) "Open" else "Grant")
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun BackgroundClipboardCard(context: Context) {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Automatic Android → Mac clipboard",
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                "Android 10+ restricts clipboard reads in the background while another app " +
                    "has focus. Run one of these commands once through ADB or Shizuku to grant " +
                    "AirBridge clipboard access, or use the AirBridge Clipboard Quick Settings " +
                    "tile to send the Android clipboard to your Mac. Mac → Android paste and " +
                    "Android OTP auto-copy work automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            CommandRow(ADB_COMMAND) {
                clipboard?.setPrimaryClip(ClipData.newPlainText("command", ADB_COMMAND))
            }
            CommandRow(SHIZUKU_COMMAND) {
                clipboard?.setPrimaryClip(ClipData.newPlainText("command", SHIZUKU_COMMAND))
            }
        }
    }
}

@Composable
private fun CommandRow(command: String, onCopy: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            command,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onCopy) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy command")
        }
    }
}

@Composable
private fun TrustedPeerRow(peer: TrustedPeer, onUnpair: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Outlined.Computer, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(peer.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    "${peer.os.wire} · ${peer.deviceId.take(8)} · ${peer.certificateSha256.take(12)}…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = onUnpair) {
                Text("Unpair", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun RelayUrlCard(savedUrl: String, onSave: (String) -> Unit) {
    var text by remember(savedUrl) { mutableStateOf(savedUrl) }
    val valid = text.isBlank() || isValidRelayUrl(text)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Relay server URL", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                placeholder = { Text("wss://relay.example.com") },
                isError = !valid,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                if (valid) {
                    "The relay only sees an opaque room ID and end-to-end encrypted " +
                        "payloads. It cannot read your clipboard, notifications or calls."
                } else {
                    "Enter a ws://, wss://, http:// or https:// URL."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (valid) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    enabled = valid && text.trim() != savedUrl,
                    onClick = { onSave(text.trim()) }
                ) {
                    Text("Save")
                }
            }
        }
    }
}

private fun isValidRelayUrl(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return false
    val uri = try {
        java.net.URI(trimmed)
    } catch (_: Exception) {
        return false
    }
    val scheme = uri.scheme?.lowercase() ?: return false
    return scheme in setOf("ws", "wss", "http", "https") && !uri.host.isNullOrEmpty()
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
}

private fun openSettings(context: Context, action: String, packageName: String? = null) {
    val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (packageName != null) intent.data = Uri.fromParts("package", packageName, null)
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
        // Some OEM builds hide individual settings screens.
    }
}

private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
        openSettings(context, Settings.ACTION_APPLICATION_DETAILS_SETTINGS, context.packageName)
    }
}

private val PHONE_PERMISSIONS = arrayOf(
    Manifest.permission.READ_PHONE_STATE,
    Manifest.permission.ANSWER_PHONE_CALLS,
    Manifest.permission.READ_CALL_LOG
)

private val BLUETOOTH_PERMISSIONS = arrayOf(
    Manifest.permission.BLUETOOTH_SCAN,
    Manifest.permission.BLUETOOTH_CONNECT
)

private const val ADB_COMMAND =
    "adb shell appops set dev.airbridge.app READ_CLIPBOARD allow"

private const val SHIZUKU_COMMAND =
    "appops set dev.airbridge.app READ_CLIPBOARD allow"
