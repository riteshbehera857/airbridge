package dev.airbridge.app.ui

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.airbridge.app.ActiveTransport
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ConnectionState
import dev.airbridge.app.DiscoveredDevice
import dev.airbridge.app.PeerStatus
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.TransferDirection
import dev.airbridge.app.TransferItem
import dev.airbridge.app.TransferState
import dev.airbridge.app.TransportMode
import dev.airbridge.app.transport.RelayClientTransport
import dev.airbridge.core.ClipboardSetPayload

@Composable
fun HomeScreen(
    container: AppContainer,
    modifier: Modifier = Modifier,
    onScan: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    val connection by container.state.connection.collectAsStateWithLifecycle()
    val discovered by container.state.discoveredDevices.collectAsStateWithLifecycle()
    val transfers by container.state.transfers.collectAsStateWithLifecycle()
    val peerStatus by container.state.peerStatus.collectAsStateWithLifecycle()
    val trustedPeers by container.state.trustedPeers.collectAsStateWithLifecycle()
    val transportMode by container.preferences.transportMode.collectAsStateWithLifecycle()
    val relayUrl by container.preferences.relayUrl.collectAsStateWithLifecycle()
    val hasValidRelayUrl = RelayClientTransport.isValidBaseUrl(relayUrl.trim())

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) container.submit(ServiceCommand.SendFiles(listOf(uri)))
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "AirBridge",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    "Android ↔ Mac, on LAN, Bluetooth or relay",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Outlined.Settings, contentDescription = "Settings")
            }
        }

        ConnectionCard(
            connection = connection,
            peerStatus = peerStatus,
            transportMode = transportMode,
            hasValidRelayUrl = hasValidRelayUrl,
            onSelectMode = { mode ->
                container.preferences.setTransportMode(mode)
                container.submit(ServiceCommand.SetTransportMode(mode))
            },
            onScan = onScan,
            onTryLan = { container.submit(ServiceCommand.CheckLanNow) },
            onOpenSettings = onOpenSettings
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton(
                onClick = { filePicker.launch(arrayOf("*/*")) },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Send file")
            }
            FilledTonalButton(
                onClick = { sendClipboard(context, container) },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Outlined.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Clipboard")
            }
        }

        if (discovered.isNotEmpty()) {
            SectionHeader("Nearby Macs")
            discovered.forEach { device ->
                DeviceRow(
                    device = device,
                    trusted = trustedPeers.any { it.deviceId == device.deviceId },
                    onConnect = { container.submit(ServiceCommand.Connect(device.deviceId, device.host, device.port)) },
                    onScan = onScan
                )
            }
        }

        SectionHeader("Recent transfers")
        if (transfers.isEmpty()) {
            Text(
                "Files, clipboard sends and incoming shares will show up here.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            transfers.take(10).forEach { item ->
                TransferRow(
                    item = item,
                    onAccept = { container.submit(ServiceCommand.AcceptFileOffer(item.id)) },
                    onDecline = { container.submit(ServiceCommand.DeclineFileOffer(item.id)) }
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ConnectionCard(
    connection: ConnectionState,
    peerStatus: PeerStatus,
    transportMode: TransportMode,
    hasValidRelayUrl: Boolean,
    onSelectMode: (TransportMode) -> Unit,
    onScan: () -> Unit,
    onTryLan: () -> Unit,
    onOpenSettings: () -> Unit
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val label = when (connection) {
                    is ConnectionState.Connected -> "Connected to ${connection.peerName}"
                    ConnectionState.Searching -> "Searching for your Mac"
                    ConnectionState.Stopped -> "Relay stopped"
                }
                val dot = when (connection) {
                    is ConnectionState.Connected -> Color(0xFF2E7D32)
                    ConnectionState.Searching -> Color(0xFFF9A825)
                    ConnectionState.Stopped -> MaterialTheme.colorScheme.outline
                }
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dot)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                if (connection is ConnectionState.Connected) {
                    if (transportMode == TransportMode.AUTO &&
                        (connection.transport == ActiveTransport.RELAY ||
                            connection.transport == ActiveTransport.BLUETOOTH)
                    ) {
                        TextButton(
                            onClick = onTryLan,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text(
                                "Try LAN",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                    }
                    TransportBadge(connection.transport)
                } else {
                    TextButton(onClick = onScan) { Text("Pair") }
                }
            }
            if (connection is ConnectionState.Connected) {
                val battery = peerStatus.battery
                val batteryLabel = if (battery == null) {
                    "Mac battery unknown"
                } else {
                    "Mac battery ${battery.level}%" + if (battery.charging) " · charging" else ""
                }
                Text(
                    "$batteryLabel · notifications " +
                        if (peerStatus.notificationSync) "on" else "off",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    "Scan the QR code shown on your Mac to pair.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                val modes = TransportMode.entries
                modes.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = transportMode == mode,
                        onClick = { onSelectMode(mode) },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = modes.size
                        ),
                        label = {
                            Text(
                                mode.label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    )
                }
            }
            if (transportMode == TransportMode.RELAY && !hasValidRelayUrl) {
                TextButton(
                    onClick = onOpenSettings,
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
                ) {
                    Text(
                        "Set Relay URL in Settings",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun TransportBadge(transport: ActiveTransport) {
    val color = when (transport) {
        ActiveTransport.LAN -> MaterialTheme.colorScheme.primary
        ActiveTransport.BLUETOOTH -> Color(0xFF1565C0)
        ActiveTransport.RELAY -> Color(0xFF6A1B9A)
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.12f),
        contentColor = color
    ) {
        Text(
            transport.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun DeviceRow(
    device: DiscoveredDevice,
    trusted: Boolean,
    onConnect: () -> Unit,
    onScan: () -> Unit
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Outlined.Computer, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(device.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    "${device.host}:${device.port} · fp ${device.fingerprintPrefix}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (trusted) {
                TextButton(onClick = onConnect) { Text("Connect") }
            } else {
                TextButton(onClick = onScan) { Text("Scan QR") }
            }
        }
    }
}

@Composable
private fun TransferRow(
    item: TransferItem,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (item.direction == TransferDirection.INCOMING) {
                        Icons.Outlined.Download
                    } else {
                        Icons.Outlined.Upload
                    },
                    contentDescription = null
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        item.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        stateLabel(item),
                        style = MaterialTheme.typography.bodySmall,
                        color = when (item.state) {
                            TransferState.FAILED -> MaterialTheme.colorScheme.error
                            TransferState.COMPLETED -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                if (item.filesTotal > 1) {
                    Text(
                        "${item.filesDone}/${item.filesTotal}",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            if (item.state == TransferState.OFFERED) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onDecline) { Text("Decline") }
                    Button(onClick = onAccept) { Text("Accept") }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
}

private fun stateLabel(item: TransferItem): String = when (item.state) {
    TransferState.OFFERED -> "Waiting for your confirmation"
    TransferState.WAITING -> "Waiting for the Mac"
    TransferState.TRANSFERRING -> "Transferring…"
    TransferState.COMPLETED -> "Completed"
    TransferState.FAILED -> item.detail ?: "Failed"
}

private fun sendClipboard(context: Context, container: AppContainer) {
    val text = try {
        val manager = context.getSystemService(ClipboardManager::class.java)
        manager.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()
    } catch (_: Exception) {
        null
    }
    if (text.isNullOrEmpty()) {
        Toast.makeText(context, "The clipboard has no text", Toast.LENGTH_SHORT).show()
        return
    }
    if (container.state.connection.value !is ConnectionState.Connected) {
        Toast.makeText(context, "Connect to your Mac first", Toast.LENGTH_SHORT).show()
        return
    }
    container.echoGuard.record(text)
    container.submit(ServiceCommand.Send(ClipboardSetPayload(text)))
}
