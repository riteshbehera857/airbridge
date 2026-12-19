package dev.airbridge.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.BatteryUnknown
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.LaptopMac
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RingVolume
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.airbridge.app.ActiveTransport
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ClipboardEntryKind
import dev.airbridge.app.ClipboardHistoryEntry
import dev.airbridge.app.ConnectionState
import dev.airbridge.app.DiscoveredDevice
import dev.airbridge.app.MacFileSearchState
import dev.airbridge.app.PeerStatus
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.TransferDirection
import dev.airbridge.app.TransferItem
import dev.airbridge.app.TransferState
import dev.airbridge.app.TransportMode
import dev.airbridge.app.transport.RelayClientTransport
import dev.airbridge.core.ClipboardSetPayload
import dev.airbridge.core.FileSearchResult
import dev.airbridge.core.OpenUrlPayload
import dev.airbridge.core.TrustedPeer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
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
    val clipboardHistory by container.state.clipboardHistory.collectAsStateWithLifecycle()
    val peerStatus by container.state.peerStatus.collectAsStateWithLifecycle()
    val trustedPeers by container.state.trustedPeers.collectAsStateWithLifecycle()
    val ringing by container.state.ringing.collectAsStateWithLifecycle()
    val transportMode by container.preferences.transportMode.collectAsStateWithLifecycle()
    val relayUrl by container.preferences.relayUrl.collectAsStateWithLifecycle()
    val hasValidRelayUrl = RelayClientTransport.isValidBaseUrl(relayUrl.trim())
    var showOpenLinkDialog by remember { mutableStateOf(false) }
    var showHistorySheet by remember { mutableStateOf(false) }
    var showMacSearchSheet by remember { mutableStateOf(false) }
    val macFileSearch by container.state.macFileSearch.collectAsStateWithLifecycle()
    val activeHistory = remember(clipboardHistory) { clipboardHistory.filterNot { it.isExpired() } }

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
                subtitle = "Text or image to Mac",
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                onClick = { sendClipboard(context, container, onShowMessage) },
                modifier = Modifier.weight(1f)
            )
        }

        AskMacCard(
            isConnected = connection is ConnectionState.Connected,
            onSubmit = { text ->
                container.submit(ServiceCommand.SearchMacFiles(text))
                showMacSearchSheet = true
            }
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            UtilityPillButton(
                icon = Icons.Outlined.OpenInBrowser,
                label = "Open link on Mac",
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
                },
                modifier = Modifier.weight(1f)
            )
            UtilityPillButton(
                icon = Icons.Outlined.History,
                label = "History",
                badgeCount = activeHistory.size,
                onClick = {
                    container.state.pruneExpiredClipboardEntries()
                    showHistorySheet = true
                },
                modifier = Modifier.weight(1f)
            )
        }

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

    if (showHistorySheet) {
        ClipboardHistorySheet(
            entries = activeHistory,
            isConnected = connection is ConnectionState.Connected,
            onDismiss = { showHistorySheet = false },
            onClear = { container.state.clearClipboardHistory() },
            onCopy = { entry -> copyHistoryEntry(context, container, entry, onShowMessage) },
            onTogglePin = { entry -> container.state.togglePinClipboardEntry(entry.id) },
            onSend = { entry -> sendHistoryEntry(context, container, entry, onShowMessage) },
            onPruneExpired = { container.state.pruneExpiredClipboardEntries() }
        )
    }

    if (showMacSearchSheet) {
        MacSearchResultsSheet(
            search = macFileSearch,
            onDismiss = {
                showMacSearchSheet = false
                container.submit(ServiceCommand.ClearMacFileSearch)
            },
            onFetch = { resultId ->
                container.submit(ServiceCommand.FetchMacFile(resultId))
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
private fun UtilityPillButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badgeCount: Int = 0
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                modifier = Modifier.size(28.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (badgeCount > 0) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Text(
                        text = badgeCount.toString(),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum"
                        ),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClipboardHistorySheet(
    entries: List<ClipboardHistoryEntry>,
    isConnected: Boolean,
    onDismiss: () -> Unit,
    onClear: () -> Unit,
    onCopy: (ClipboardHistoryEntry) -> Unit,
    onTogglePin: (ClipboardHistoryEntry) -> Unit,
    onSend: (ClipboardHistoryEntry) -> Unit,
    onPruneExpired: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    LaunchedEffect(Unit) { onPruneExpired() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 20.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Clipboard history",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (entries.isNotEmpty()) {
                    TextButton(onClick = onClear) {
                        Text("Clear")
                    }
                }
            }

            if (entries.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 36.dp),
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
                                imageVector = Icons.Outlined.History,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                    Text(
                        text = "No clipboard history yet",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Synced text, OTP codes, and images appear here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    itemsIndexed(entries, key = { _, entry -> entry.id }) { index, entry ->
                        ClipboardHistoryRow(
                            entry = entry,
                            isConnected = isConnected,
                            onCopy = { onCopy(entry) },
                            onTogglePin = { onTogglePin(entry) },
                            onSend = { onSend(entry) }
                        )
                        if (index < entries.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AskMacCard(
    isConnected: Boolean,
    onSubmit: (String) -> Unit
) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }

    fun submitSearch(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || !isConnected) return
        query = trimmed
        onSubmit(trimmed)
    }

    val speechIntent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "What file do you need from your Mac?")
        }
    }
    val canRecognizeSpeech = remember(context, speechIntent) {
        val packageManager = context.packageManager
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.resolveActivity(
                speechIntent,
                PackageManager.ResolveInfoFlags.of(0L)
            ) != null
        } else {
            @Suppress("DEPRECATION")
            speechIntent.resolveActivity(packageManager) != null
        }
    }
    val speechLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spoken.isNullOrBlank()) submitSearch(spoken)
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Ask Mac for a file",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Search your Mac's folders and send a file here",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    enabled = isConnected,
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    placeholder = { Text("e.g. resume pdf from last week") },
                    trailingIcon = if (canRecognizeSpeech) {
                        {
                            IconButton(
                                onClick = { speechLauncher.launch(speechIntent) },
                                enabled = isConnected
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Mic,
                                    contentDescription = "Speak"
                                )
                            }
                        }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submitSearch(query) }),
                    modifier = Modifier.weight(1f)
                )
                FilledIconButton(
                    onClick = { submitSearch(query) },
                    enabled = isConnected && query.isNotBlank()
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = "Search"
                    )
                }
            }
            if (!isConnected) {
                Text(
                    text = "Connect to your Mac to search it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MacSearchResultsSheet(
    search: MacFileSearchState,
    onDismiss: () -> Unit,
    onFetch: (String) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 20.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Results for “${search.query}”",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close"
                    )
                }
            }

            if (search.searching) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 36.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = "Searching your Mac…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val error = search.error
                    if (error != null) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            shape = RoundedCornerShape(14.dp),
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
                                    text = error,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }

                    if (search.hasSearched && search.results.isEmpty() && error == null) {
                        Text(
                            text = "No matching files. Try other words, or add folders in " +
                                "AirBridge Settings on your Mac.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 24.dp)
                        )
                    }

                    if (search.results.isNotEmpty()) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 460.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)
                        ) {
                            itemsIndexed(search.results, key = { _, result -> result.resultId }) { index, result ->
                                MacSearchResultRow(
                                    result = result,
                                    requested = result.resultId in search.requestedResultIds,
                                    onSend = { onFetch(result.resultId) }
                                )
                                if (index < search.results.lastIndex) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 4.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                    )
                                }
                            }
                        }
                        Text(
                            text = "Sent files appear under Recent transfers.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MacSearchResultRow(
    result: FileSearchResult,
    requested: Boolean,
    onSend: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 12.dp),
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
                    imageVector = searchResultIcon(result),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = result.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${result.folder} · ${formatBytes(result.size)} · " +
                    formatRelativeTime(result.modifiedAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        FilledTonalButton(
            onClick = onSend,
            enabled = !requested,
            shape = RoundedCornerShape(50),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(
                text = if (requested) "Requested…" else "Send",
                style = MaterialTheme.typography.labelMedium
            )
        }
    }
}

private fun searchResultIcon(result: FileSearchResult): ImageVector {
    val mime = result.mime?.lowercase() ?: ""
    val extension = result.name.substringAfterLast('.', "").lowercase()
    return when {
        mime.startsWith("image/") ||
            extension in listOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "heic") ->
            Icons.Outlined.Image

        mime.startsWith("video/") ||
            extension in listOf("mp4", "mov", "mkv", "avi", "webm", "m4v") ->
            Icons.Outlined.Movie

        mime.startsWith("audio/") ||
            extension in listOf("mp3", "wav", "flac", "ogg", "m4a", "aac") ->
            Icons.Outlined.MusicNote

        mime == "application/pdf" || extension == "pdf" ->
            Icons.Outlined.PictureAsPdf

        mime.startsWith("text/") || mime == "application/json" ||
            extension in listOf(
                "doc", "docx", "txt", "md", "rtf", "odt", "xls", "xlsx", "csv", "ppt", "pptx"
            ) ->
            Icons.Outlined.Description

        mime.contains("zip") || mime.contains("tar") || mime.contains("gzip") ||
            extension in listOf("zip", "tar", "gz", "bz2", "xz", "7z", "rar") ->
            Icons.Outlined.FolderZip

        else -> Icons.AutoMirrored.Outlined.InsertDriveFile
    }
}

@Composable
private fun ClipboardHistoryRow(
    entry: ClipboardHistoryEntry,
    isConnected: Boolean,
    onCopy: () -> Unit,
    onTogglePin: () -> Unit,
    onSend: () -> Unit
) {
    val isIncoming = entry.direction == TransferDirection.INCOMING
    val now = System.currentTimeMillis()
    val otpMinsLeft = if (entry.kind == ClipboardEntryKind.OTP && entry.expiresAt != null) {
        val remaining = (entry.expiresAt - now).coerceAtLeast(1L)
        ((remaining + 59_999L) / 60_000L).coerceAtLeast(1L)
    } else {
        null
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (isIncoming) Icons.Outlined.Download else Icons.Outlined.Upload,
                contentDescription = if (isIncoming) "Received" else "Sent",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = formatRelativeTime(entry.createdAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (otpMinsLeft != null) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                ) {
                    Text(
                        text = "OTP · ${otpMinsLeft}m left",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum"
                        ),
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = onCopy,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.ContentCopy,
                    contentDescription = "Copy",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(
                onClick = onTogglePin,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = if (entry.pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                    contentDescription = if (entry.pinned) "Unpin" else "Pin",
                    tint = if (entry.pinned) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(18.dp)
                )
            }
            if (isConnected) {
                IconButton(
                    onClick = onSend,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.Send,
                        contentDescription = "Send to Mac",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        if (entry.kind == ClipboardEntryKind.IMAGE) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ClipboardImageThumbnail(path = entry.imagePath)
                Text(
                    text = "Image",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        } else {
            Text(
                text = entry.text.orEmpty(),
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = if (entry.kind == ClipboardEntryKind.OTP) {
                        FontFamily.Monospace
                    } else {
                        FontFamily.Default
                    }
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ClipboardImageThumbnail(path: String?) {
    val thumbSizeDp = 48.dp
    val thumbSizePx = with(LocalDensity.current) { thumbSizeDp.roundToPx() }
    var bitmap by remember(path, thumbSizePx) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(path, thumbSizePx) {
        bitmap = if (path != null) {
            withContext(Dispatchers.IO) {
                decodeSampledBitmap(path, thumbSizePx)?.asImageBitmap()
            }
        } else {
            null
        }
    }

    val loaded = bitmap
    if (loaded != null) {
        Image(
            bitmap = loaded,
            contentDescription = "Clipboard image thumbnail",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(thumbSizeDp)
                .clip(RoundedCornerShape(10.dp))
        )
    } else {
        Surface(
            modifier = Modifier.size(thumbSizeDp),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Outlined.Image,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

private fun decodeSampledBitmap(path: String, reqSizePx: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) return null
    var inSampleSize = 1
    while (width / inSampleSize > reqSizePx * 2 || height / inSampleSize > reqSizePx * 2) {
        inSampleSize *= 2
    }
    val options = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
    BitmapFactory.decodeFile(path, options)
}.getOrNull()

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

private fun isImageClip(context: Context, clip: ClipData, item: ClipData.Item): Boolean {
    val uri = item.uri ?: return false
    if (context.contentResolver.getType(uri)?.startsWith("image/") == true) return true
    val desc = clip.description
    for (index in 0 until desc.mimeTypeCount) {
        if (desc.getMimeType(index)?.startsWith("image/") == true) return true
    }
    return false
}

private fun readClipboardImageUri(context: Context): Uri? {
    return try {
        val manager = context.getSystemService(ClipboardManager::class.java)
        val clip = manager.primaryClip?.takeIf { it.itemCount > 0 } ?: return null
        val item = clip.getItemAt(0)
        val uri = item.uri ?: return null
        if (isImageClip(context, clip, item)) uri else null
    } catch (_: Exception) {
        null
    }
}

private fun readClipboardText(context: Context): String? {
    return try {
        val manager = context.getSystemService(ClipboardManager::class.java)
        val clip = manager.primaryClip?.takeIf { it.itemCount > 0 } ?: return null
        val item = clip.getItemAt(0)
        if (item.text == null && isImageClip(context, clip, item)) return null
        item.coerceToText(context)?.toString()
    } catch (_: Exception) {
        null
    }
}

private fun sendClipboard(
    context: Context,
    container: AppContainer,
    onShowMessage: (String) -> Unit
) {
    val imageUri = readClipboardImageUri(context)
    if (imageUri != null) {
        if (container.state.connection.value !is ConnectionState.Connected) {
            onShowMessage("Connect to your Mac first")
            return
        }
        container.submit(ServiceCommand.SendClipboardImage(imageUri))
        onShowMessage("Sending image clipboard to Mac")
        return
    }
    val text = readClipboardText(context)
    if (text.isNullOrEmpty()) {
        onShowMessage("The clipboard has no text or image")
        return
    }
    if (container.state.connection.value !is ConnectionState.Connected) {
        onShowMessage("Connect to your Mac first")
        return
    }
    container.echoGuard.record(text)
    container.submit(ServiceCommand.Send(ClipboardSetPayload(text)))
    onShowMessage("Sent to Mac clipboard")
}

private fun copyHistoryEntry(
    context: Context,
    container: AppContainer,
    entry: ClipboardHistoryEntry,
    onShowMessage: (String) -> Unit
) {
    val manager = context.getSystemService(ClipboardManager::class.java)
    if (entry.kind == ClipboardEntryKind.IMAGE) {
        val path = entry.imagePath ?: return
        val file = File(path)
        if (!file.exists()) {
            onShowMessage("Image is no longer cached")
            return
        }
        val contentUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull() ?: run {
            onShowMessage("Could not copy image")
            return
        }
        runCatching {
            manager.setPrimaryClip(
                ClipData.newUri(context.contentResolver, "AirBridge Image", contentUri)
            )
            onShowMessage("Copied")
        }.onFailure {
            onShowMessage("Could not copy image")
        }
    } else {
        val text = entry.text ?: return
        container.echoGuard.record(text)
        runCatching {
            manager.setPrimaryClip(ClipData.newPlainText("AirBridge", text))
            onShowMessage("Copied")
        }.onFailure {
            onShowMessage("Could not copy text")
        }
    }
}

private fun sendHistoryEntry(
    context: Context,
    container: AppContainer,
    entry: ClipboardHistoryEntry,
    onShowMessage: (String) -> Unit
) {
    if (container.state.connection.value !is ConnectionState.Connected) {
        onShowMessage("Connect to your Mac first")
        return
    }
    if (entry.kind == ClipboardEntryKind.IMAGE) {
        val path = entry.imagePath ?: return
        val file = File(path)
        if (!file.exists()) {
            onShowMessage("Image is no longer cached")
            return
        }
        val contentUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrElse { Uri.fromFile(file) }
        container.submit(ServiceCommand.SendClipboardImage(contentUri))
        onShowMessage("Sending image clipboard to Mac")
    } else {
        val text = entry.text ?: return
        container.echoGuard.record(text)
        container.submit(ServiceCommand.Send(ClipboardSetPayload(text)))
        onShowMessage("Sent to Mac clipboard")
    }
}
