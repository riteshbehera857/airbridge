package dev.airbridge.app.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.BatteryUnknown
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.LaptopMac
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RingVolume
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import dev.airbridge.core.OpenUrlPayload
import dev.airbridge.core.TrustedPeer
import java.util.Locale

@Composable
fun HomeScreen(
    container: AppContainer,
    modifier: Modifier = Modifier,
    onScan: () -> Unit,
    onOpenSettings: () -> Unit,
    onShowMessage: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val connection by container.state.connection.collectAsStateWithLifecycle()
    val discovered by container.state.discoveredDevices.collectAsStateWithLifecycle()
    val transfers by container.state.transfers.collectAsStateWithLifecycle()
    val peerStatus by container.state.peerStatus.collectAsStateWithLifecycle()
    val trustedPeers by container.state.trustedPeers.collectAsStateWithLifecycle()
    val ringing by container.state.ringing.collectAsStateWithLifecycle()
    val transportMode by container.preferences.transportMode.collectAsStateWithLifecycle()
    val relayUrl by container.preferences.relayUrl.collectAsStateWithLifecycle()
    val hasValidRelayUrl = RelayClientTransport.isValidBaseUrl(relayUrl.trim())
    var showOpenLinkDialog by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) container.submit(ServiceCommand.SendFiles(uris))
    }

    val subtitle = when {
        connection is ConnectionState.Connected -> "Continuity active"
        trustedPeers.isNotEmpty() -> "${trustedPeers.size} paired Mac${if (trustedPeers.size == 1) "" else "s"}"
        else -> "Android ↔ Mac Continuity"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.SwapHoriz,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "AirBridge",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            FilledTonalButton(
                onClick = onScan,
                shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.QrCodeScanner,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Pair", style = MaterialTheme.typography.labelLarge)
            }
        }

        if (ringing) {
            RingingBannerCard(
                onStop = { container.submit(ServiceCommand.StopRinging) }
            )
        }

        ConnectionCard(
            connection = connection,
            peerStatus = peerStatus,
            trustedPeers = trustedPeers,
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ActionBentoCard(
                icon = Icons.Outlined.UploadFile,
                title = "Send file",
                subtitle = "Photos, docs, any file",
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                onClick = { filePicker.launch(arrayOf("*/*")) },
                modifier = Modifier.weight(1f)
            )
            ActionBentoCard(
                icon = Icons.Outlined.ContentPaste,
                title = "Send clipboard",
                subtitle = "Push text to Mac",
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                onClick = { sendClipboard(context, container, onShowMessage) },
                modifier = Modifier.weight(1f)
            )
        }

        OpenLinkRow(
            onClick = {
                val clipText = readClipboardText(context)
                val extracted = clipText?.let { OpenUrlPayload.extractHttpUrl(it) }
                if (extracted != null) {
                    if (container.state.connection.value !is ConnectionState.Connected) {
                        onShowMessage("Connect to your Mac first")
                    } else {
                        container.submit(ServiceCommand.Send(OpenUrlPayload(url = extracted)))
                        onShowMessage("Opening link on Mac")
                    }
                } else {
                    showOpenLinkDialog = true
                }
            }
        )

        if (discovered.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader("Nearby Macs", count = discovered.size)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column {
                        discovered.forEachIndexed { index, device ->
                            DeviceRow(
                                device = device,
                                trusted = trustedPeers.any { it.deviceId == device.deviceId },
                                onConnect = {
                                    container.submit(
                                        ServiceCommand.Connect(
                                            device.deviceId,
                                            device.host,
                                            device.port
                                        )
                                    )
                                },
                                onScan = onScan
                            )
                            if (index < discovered.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                )
                            }
                        }
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader("Recent transfers", count = transfers.size)
            if (transfers.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            modifier = Modifier.size(48.dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.SwapHoriz,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                        Text(
                            "No transfers yet",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "Files, clipboard sends, and incoming shares appear here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                val visibleTransfers = transfers.take(10)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column {
                        visibleTransfers.forEachIndexed { index, item ->
                            TransferRow(
                                item = item,
                                onAccept = { container.submit(ServiceCommand.AcceptFileOffer(item.id)) },
                                onDecline = { container.submit(ServiceCommand.DeclineFileOffer(item.id)) },
                                onCancel = { container.submit(ServiceCommand.CancelTransfer(item.id)) },
                                onOpen = {
                                    val uriString = item.openedUri ?: return@TransferRow
                                    openReceivedFile(context, uriString, item.mimeType, onShowMessage)
                                }
                            )
                            if (index < visibleTransfers.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }

    if (showOpenLinkDialog) {
        OpenLinkDialog(
            onDismiss = { showOpenLinkDialog = false },
            onOpen = { url ->
                showOpenLinkDialog = false
                if (container.state.connection.value !is ConnectionState.Connected) {
                    onShowMessage("Connect to your Mac first")
                } else {
                    container.submit(ServiceCommand.Send(OpenUrlPayload(url = url)))
                    onShowMessage("Opening link on Mac")
                }
            }
        )
    }
}

@Composable
private fun RingingBannerCard(onStop: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(38.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
                contentColor = MaterialTheme.colorScheme.error
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.RingVolume,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Text(
                text = "Mac is ringing this phone",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = onStop,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(
                    "Stop ringing",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun OpenLinkRow(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(32.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.OpenInBrowser,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Text(
                text = "Open link on Mac",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun OpenLinkDialog(
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit
) {
    var input by remember { mutableStateOf("") }
    val extracted = OpenUrlPayload.extractHttpUrl(input)
    val showError = input.isNotBlank() && extracted == null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open link on Mac") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Paste or type an http:// or https:// URL to open in your Mac's browser.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    placeholder = { Text("https://example.com") },
                    isError = showError,
                    supportingText = if (showError) {
                        { Text("Enter a valid http:// or https:// URL") }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = extracted != null,
                onClick = { if (extracted != null) onOpen(extracted) }
            ) {
                Text("Open")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun ConnectionCard(
    connection: ConnectionState,
    peerStatus: PeerStatus,
    trustedPeers: List<TrustedPeer>,
    transportMode: TransportMode,
    hasValidRelayUrl: Boolean,
    onSelectMode: (TransportMode) -> Unit,
    onScan: () -> Unit,
    onTryLan: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val isConnected = connection is ConnectionState.Connected
    val gradientColors = if (isConnected) {
        listOf(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
            Color.Transparent
        )
    } else {
        listOf(Color.Transparent, Color.Transparent)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(gradientColors))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ConnectionStatusDot(connection)
                Text(
                    text = when (connection) {
                        is ConnectionState.Connected -> connection.peerName
                        ConnectionState.Searching -> "Searching for your Mac…"
                        ConnectionState.Stopped -> "Service paused"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (connection is ConnectionState.Connected) {
                    TransportBadge(connection.transport)
                }
            }

            if (connection is ConnectionState.Connected) {
                val battery = peerStatus.battery
                val batteryIcon = when {
                    battery == null -> Icons.AutoMirrored.Outlined.BatteryUnknown
                    battery.charging -> Icons.Outlined.BatteryChargingFull
                    else -> Icons.Outlined.BatteryStd
                }
                val batteryText = when {
                    battery == null -> "Battery —"
                    battery.charging -> "${battery.level}% · Charging"
                    else -> "${battery.level}%"
                }
                val alertsIcon = if (peerStatus.notificationSync) {
                    Icons.Outlined.NotificationsActive
                } else {
                    Icons.Outlined.NotificationsOff
                }
                val alertsText = if (peerStatus.notificationSync) "Alerts on" else "Alerts off"

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TelemetryPill(
                        icon = batteryIcon,
                        label = batteryText,
                        tabularNumerals = true
                    )
                    TelemetryPill(
                        icon = alertsIcon,
                        label = alertsText
                    )
                }
            } else if (trustedPeers.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "Pair your Mac to share files, notifications, calls, and clipboard.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onScan,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(vertical = 12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.QrCodeScanner,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Scan Mac QR code")
                    }
                }
            } else {
                Text(
                    "Waiting for ${trustedPeers.first().name} on LAN, Relay, or Bluetooth…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Connection route",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    if (connection is ConnectionState.Connected &&
                        transportMode == TransportMode.AUTO &&
                        connection.transport != ActiveTransport.LAN
                    ) {
                        Surface(
                            onClick = onTryLan,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    "Try LAN",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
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
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(onClick = onOpenSettings),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Warning,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                "Set Relay URL in Settings",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionStatusDot(connection: ConnectionState) {
    when (connection) {
        is ConnectionState.Connected -> {
            Box(
                modifier = Modifier.size(18.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(AirBridgeTheme.colors.successContent)
                )
            }
        }

        ConnectionState.Searching -> {
            val transition = rememberInfiniteTransition(label = "searchingPulse")
            val haloScale by transition.animateFloat(
                initialValue = 0.8f,
                targetValue = 1.6f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart
                ),
                label = "haloScale"
            )
            val haloAlpha by transition.animateFloat(
                initialValue = 0.55f,
                targetValue = 0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart
                ),
                label = "haloAlpha"
            )
            val pulseColor = AirBridgeTheme.colors.warningContent
            Box(
                modifier = Modifier.size(18.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .graphicsLayer {
                            scaleX = haloScale
                            scaleY = haloScale
                            alpha = haloAlpha
                        }
                        .clip(CircleShape)
                        .background(pulseColor)
                )
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(pulseColor)
                )
            }
        }

        ConnectionState.Stopped -> {
            Box(
                modifier = Modifier.size(18.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.outline)
                )
            }
        }
    }
}

@Composable
private fun TelemetryPill(
    icon: ImageVector,
    label: String,
    tabularNumerals: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.85f),
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp)
            )
            Text(
                text = label,
                style = if (tabularNumerals) {
                    MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
                } else {
                    MaterialTheme.typography.labelMedium
                },
                maxLines = 1
            )
        }
    }
}

@Composable
private fun TransportBadge(transport: ActiveTransport) {
    val semantics = AirBridgeTheme.colors
    val containerColor: Color
    val contentColor: Color
    val icon: ImageVector
    when (transport) {
        ActiveTransport.LAN -> {
            containerColor = semantics.lanContainer
            contentColor = semantics.lanContent
            icon = Icons.Outlined.Wifi
        }

        ActiveTransport.RELAY -> {
            containerColor = semantics.relayContainer
            contentColor = semantics.relayContent
            icon = Icons.Outlined.CloudQueue
        }

        ActiveTransport.BLUETOOTH -> {
            containerColor = semantics.bluetoothContainer
            contentColor = semantics.bluetoothContent
            icon = Icons.Outlined.Bluetooth
        }
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor,
        contentColor = contentColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(14.dp)
            )
            Text(
                transport.label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun ActionBentoCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 108.dp),
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
        contentColor = contentColor
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                modifier = Modifier.size(36.dp),
                shape = CircleShape,
                color = contentColor.copy(alpha = 0.12f),
                contentColor = contentColor
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun DeviceRow(
    device: DiscoveredDevice,
    trusted: Boolean,
    onConnect: () -> Unit,
    onScan: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Outlined.LaptopMac,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                device.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "${device.host}:${device.port} · ${device.fingerprintPrefix}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        FilledTonalButton(
            onClick = if (trusted) onConnect else onScan,
            shape = RoundedCornerShape(50),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(
                if (trusted) "Connect" else "Pair",
                style = MaterialTheme.typography.labelMedium
            )
        }
    }
}

@Composable
private fun TransferRow(
    item: TransferItem,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onCancel: () -> Unit,
    onOpen: () -> Unit
) {
    val isIncoming = item.direction == TransferDirection.INCOMING
    val canOpen = item.state == TransferState.COMPLETED && item.openedUri != null
    val canCancel = item.state == TransferState.WAITING || item.state == TransferState.TRANSFERRING
    val badgeContainer = when (item.state) {
        TransferState.FAILED -> MaterialTheme.colorScheme.errorContainer
        TransferState.COMPLETED -> AirBridgeTheme.colors.successContainer
        TransferState.CANCELLED -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
    }
    val badgeContent = when (item.state) {
        TransferState.FAILED -> MaterialTheme.colorScheme.onErrorContainer
        TransferState.COMPLETED -> AirBridgeTheme.colors.successContent
        TransferState.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }
    val statusColor = when (item.state) {
        TransferState.FAILED -> MaterialTheme.colorScheme.error
        TransferState.COMPLETED -> AirBridgeTheme.colors.successContent
        TransferState.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val telemetryText = when (item.state) {
        TransferState.TRANSFERRING -> {
            val base = "${formatBytes(item.bytesTransferred)} / ${formatBytes(item.totalBytes)}"
            if (item.bytesPerSecond > 0L) "$base · ${formatBytes(item.bytesPerSecond)}/s" else base
        }

        TransferState.COMPLETED -> formatBytes(item.totalBytes)
        else -> null
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (canOpen) Modifier.clickable(onClick = onOpen) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(38.dp),
                shape = CircleShape,
                color = badgeContainer,
                contentColor = badgeContent
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isIncoming) Icons.Outlined.Download else Icons.Outlined.Upload,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    item.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${stateLabel(item)} · ${formatRelativeTime(item.updatedAt)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (telemetryText != null) {
                    Text(
                        telemetryText,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum"
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (item.filesTotal > 1) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                ) {
                    Text(
                        "${item.filesDone}/${item.filesTotal}",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum"
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            if (canCancel) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Cancel transfer",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            if (canOpen) {
                FilledTonalButton(
                    onClick = onOpen,
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("Open", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        if (canCancel) {
            when {
                item.state == TransferState.TRANSFERRING && item.totalBytes > 0L -> {
                    LinearProgressIndicator(
                        progress = {
                            (item.bytesTransferred.toFloat() / item.totalBytes.toFloat())
                                .coerceIn(0f, 1f)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(50)),
                        strokeCap = StrokeCap.Round,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                }

                item.state == TransferState.TRANSFERRING && item.filesTotal > 1 -> {
                    LinearProgressIndicator(
                        progress = { (item.filesDone.toFloat() / item.filesTotal).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(50)),
                        strokeCap = StrokeCap.Round,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                }

                else -> {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(50)),
                        strokeCap = StrokeCap.Round,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                }
            }
        }

        if (item.state == TransferState.OFFERED) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                OutlinedButton(
                    onClick = onDecline,
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Text("Decline", style = MaterialTheme.typography.labelLarge)
                }
                Button(
                    onClick = onAccept,
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp)
                ) {
                    Text("Accept", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground
        )
        if (count > 0) {
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                Text(
                    count.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFeatureSettings = "tnum"
                    ),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }
    }
}

private fun stateLabel(item: TransferItem): String = when (item.state) {
    TransferState.OFFERED -> "Waiting for confirmation"
    TransferState.WAITING -> "Waiting for Mac"
    TransferState.TRANSFERRING -> "Transferring…"
    TransferState.COMPLETED -> "Completed"
    TransferState.FAILED -> item.detail ?: "Failed"
    TransferState.CANCELLED -> "Cancelled"
}

private fun formatBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1024L -> "$safe B"
        safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
    }
}

private fun openReceivedFile(
    context: Context,
    uriString: String,
    mimeType: String?,
    onShowMessage: (String) -> Unit
) {
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(Uri.parse(uriString), mimeType ?: "*/*")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
        onShowMessage("No app available to open this file")
    }
}

private fun formatRelativeTime(timestampMillis: Long): String {
    val diffSeconds = ((System.currentTimeMillis() - timestampMillis) / 1000L).coerceAtLeast(0L)
    return when {
        diffSeconds < 5L -> "Just now"
        diffSeconds < 60L -> "${diffSeconds}s ago"
        diffSeconds < 3600L -> "${diffSeconds / 60L}m ago"
        diffSeconds < 86_400L -> "${diffSeconds / 3600L}h ago"
        else -> "${diffSeconds / 86_400L}d ago"
    }
}

private fun readClipboardText(context: Context): String? = try {
    val manager = context.getSystemService(ClipboardManager::class.java)
    manager.primaryClip?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)?.coerceToText(context)?.toString()
} catch (_: Exception) {
    null
}

private fun sendClipboard(
    context: Context,
    container: AppContainer,
    onShowMessage: (String) -> Unit
) {
    val text = readClipboardText(context)
    if (text.isNullOrEmpty()) {
        onShowMessage("The clipboard has no text")
        return
    }
    if (container.state.connection.value !is ConnectionState.Connected) {
        onShowMessage("Connect to your Mac first")
        return
    }
    container.echoGuard.record(text)
    container.submit(ServiceCommand.Send(ClipboardSetPayload(text)))
    onShowMessage("Clipboard sent to Mac")
}
