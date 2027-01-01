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
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.RingVolume
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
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
import dev.airbridge.app.util.Haptics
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
    val identityProblem by container.state.identityProblem.collectAsStateWithLifecycle()
    val ringing by container.state.ringing.collectAsStateWithLifecycle()
    val transportMode by container.preferences.transportMode.collectAsStateWithLifecycle()
    val relayUrl by container.preferences.relayUrl.collectAsStateWithLifecycle()
    val hasValidRelayUrl = RelayClientTransport.isValidBaseUrl(relayUrl.trim())
    var showOpenLinkDialog by remember { mutableStateOf(false) }
    var showHistorySheet by remember { mutableStateOf(false) }
    var showMacSearchSheet by remember { mutableStateOf(false) }
    val macFileSearch by container.state.macFileSearch.collectAsStateWithLifecycle()
    val activeHistory = remember(clipboardHistory) { clipboardHistory.filterNot { it.isExpired() } }
    val vivoSetupDone by container.preferences.vivoBackgroundSetupDone.collectAsStateWithLifecycle()
    var batteryExempt by remember {
        mutableStateOf(BackgroundReliability.isIgnoringBatteryOptimizations(context))
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        batteryExempt = BackgroundReliability.isIgnoringBatteryOptimizations(context)
    }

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
            .padding(horizontal = 20.dp)
            .padding(top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "AirBridge",
                    style = MaterialTheme.typography.titleLarge,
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
                shape = InlinePillShape,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.QrCodeScanner,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text("Pair", style = MaterialTheme.typography.labelLarge)
            }
        }

        if (ringing) {
            RingingBannerCard(
                onStop = { container.submit(ServiceCommand.StopRinging) }
            )
        }

        if (trustedPeers.isNotEmpty()) {
            if (!batteryExempt) {
                BackgroundPromptCard(
                    title = "Let AirBridge run in the background",
                    body = "Android is limiting AirBridge, so OTPs can wait until you open the app.",
                    primaryLabel = "Allow",
                    onPrimary = { BackgroundReliability.requestBatteryExemption(context) }
                )
            } else if (BackgroundReliability.isVivo && !vivoSetupDone) {
                BackgroundPromptCard(
                    title = "One more step on vivo",
                    body = "In Settings, turn on vivo Autostart and allow background power " +
                        "for AirBridge, so OTPs keep reaching your Mac.",
                    primaryLabel = "Open Settings",
                    onPrimary = onOpenSettings,
                    secondaryLabel = "Done",
                    onSecondary = { container.preferences.setVivoBackgroundSetupDone(true) }
                )
            }
        }

        ConnectionCard(
            connection = connection,
            peerStatus = peerStatus,
            trustedPeers = trustedPeers,
            identityProblem = identityProblem,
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
            PrimaryActionButton(
                label = "Send file",
                emphasized = true,
                onClick = {
                    Haptics.confirm(context)
                    filePicker.launch(arrayOf("*/*"))
                },
                modifier = Modifier.weight(1f)
            )
            PrimaryActionButton(
                label = "Send clipboard",
                emphasized = false,
                onClick = {
                    Haptics.confirm(context)
                    sendClipboard(context, container, onShowMessage)
                },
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

        QuietGroup {
            UtilityRow(
                label = "Open link on Mac",
                onClick = {
                    Haptics.confirm(context)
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
            GroupDivider()
            UtilityRow(
                label = "Clipboard history",
                count = activeHistory.size,
                onClick = {
                    container.state.pruneExpiredClipboardEntries()
                    showHistorySheet = true
                }
            )
        }

        if (discovered.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionLabel("Nearby Macs", count = discovered.size)
                QuietGroup {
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
                            GroupDivider()
                        }
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("Recent transfers", count = transfers.size)
            QuietGroup {
                if (transfers.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            "No transfers yet",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "Files, clipboard sends, and incoming shares appear here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    val visibleTransfers = transfers.take(10)
                    visibleTransfers.forEachIndexed { index, item ->
                        TransferRow(
                            item = item,
                            onAccept = {
                                Haptics.confirm(context)
                                container.submit(ServiceCommand.AcceptFileOffer(item.id))
                            },
                            onDecline = {
                                Haptics.tick(context)
                                container.submit(ServiceCommand.DeclineFileOffer(item.id))
                            },
                            onCancel = {
                                Haptics.tick(context)
                                container.submit(ServiceCommand.CancelTransfer(item.id))
                            },
                            onOpen = {
                                val uriString = item.openedUri ?: return@TransferRow
                                openReceivedFile(context, uriString, item.mimeType, onShowMessage)
                            }
                        )
                        if (index < visibleTransfers.lastIndex) {
                            GroupDivider()
                        }
                    }
                }
            }
        }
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
                Haptics.confirm(context)
                container.submit(ServiceCommand.FetchMacFile(resultId))
            }
        )
    }
}

@Composable
private fun BackgroundPromptCard(
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: () -> Unit = {}
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
    ) {
        Column(
            modifier = Modifier.padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(body, style = MaterialTheme.typography.bodyMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                if (secondaryLabel != null) {
                    TextButton(onClick = onSecondary) { Text(secondaryLabel) }
                }
                FilledTonalButton(onClick = onPrimary, shape = InlinePillShape) {
                    Text(primaryLabel, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun RingingBannerCard(onStop: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.RingVolume,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = "Mac is ringing this phone",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = onStop,
                shape = InlinePillShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(
                    "Stop ringing",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

/** The two everyday sends. "Send file" is the screen's call to action, so it alone is ink-filled. */
@Composable
private fun PrimaryActionButton(
    label: String,
    emphasized: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = MaterialTheme.shapes.medium
    val padding = PaddingValues(horizontal = 12.dp, vertical = 16.dp)
    val content: @Composable RowScope.() -> Unit = {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    if (emphasized) {
        Button(
            onClick = onClick,
            modifier = modifier.heightIn(min = 56.dp),
            shape = shape,
            contentPadding = padding,
            content = content
        )
    } else {
        FilledTonalButton(
            onClick = onClick,
            modifier = modifier.heightIn(min = 56.dp),
            shape = shape,
            contentPadding = padding,
            content = content
        )
    }
}

@Composable
private fun UtilityRow(
    label: String,
    onClick: () -> Unit,
    count: Int = 0
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick, role = Role.Button)
            .heightIn(min = 56.dp)
            .padding(start = 18.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (count > 0) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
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
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp)
        ) {
            SheetHeader(title = "Clipboard history") {
                if (entries.isNotEmpty()) {
                    TextButton(onClick = onClear) {
                        Text("Clear", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            if (entries.isEmpty()) {
                SheetEmptyState(
                    title = "No clipboard history yet",
                    body = "Synced text, OTP codes, and images appear here."
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)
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
                            GroupDivider(inset = 0.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetHeader(
    title: String,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(start = 24.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        trailing()
    }
}

@Composable
private fun SheetEmptyState(title: String, body: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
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

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel("Ask Mac for a file")
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                enabled = isConnected,
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = airBridgeFieldColors(),
                placeholder = {
                    Text(
                        "e.g. resume pdf from last week",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                trailingIcon = if (canRecognizeSpeech) {
                    {
                        IconButton(
                            onClick = {
                                Haptics.tick(context)
                                speechLauncher.launch(speechIntent)
                            },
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
                onClick = {
                    Haptics.confirm(context)
                    submitSearch(query)
                },
                enabled = isConnected && query.isNotBlank(),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.size(56.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Search,
                    contentDescription = "Search"
                )
            }
        }
        Text(
            text = "Search your Mac's folders and send a file here",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        if (!isConnected) {
            Text(
                text = "Connect to your Mac to search it",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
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
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp)
        ) {
            SheetHeader(title = "Results for “${search.query}”") {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (search.searching) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp)
                    )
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
                                .padding(horizontal = 20.dp),
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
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
                        SheetEmptyState(
                            title = "No matching files",
                            body = "Try other words, or add folders in AirBridge Settings on your Mac."
                        )
                    }

                    if (search.results.isNotEmpty()) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 460.dp),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp)
                        ) {
                            itemsIndexed(search.results, key = { _, result -> result.resultId }) { index, result ->
                                MacSearchResultRow(
                                    result = result,
                                    requested = result.resultId in search.requestedResultIds,
                                    awaitingApproval =
                                        result.resultId in search.awaitingApprovalResultIds,
                                    declined = result.resultId in search.declinedResultIds,
                                    onSend = { onFetch(result.resultId) }
                                )
                                if (index < search.results.lastIndex) {
                                    GroupDivider(inset = 0.dp)
                                }
                            }
                        }
                        Text(
                            text = "Sent files appear under Recent transfers.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp)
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
    awaitingApproval: Boolean = false,
    declined: Boolean = false,
    onSend: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(
            imageVector = searchResultIcon(result),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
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
            when {
                awaitingApproval -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StatusDot(
                        filled = false,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        size = 6.dp
                    )
                    Text(
                        text = "Waiting for approval on your Mac…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                declined -> Text(
                    text = "Your Mac declined",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        InlinePillButton(
            text = when {
                awaitingApproval -> "Waiting…"
                requested -> "Requested…"
                else -> "Send"
            },
            onClick = onSend,
            emphasized = true,
            enabled = !requested && !awaitingApproval
        )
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
            .padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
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
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = formatRelativeTime(entry.createdAt),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (otpMinsLeft != null) {
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ) {
                    Text(
                        text = "OTP · ${otpMinsLeft}m left",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum"
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onCopy) {
                Icon(
                    imageVector = Icons.Outlined.ContentCopy,
                    contentDescription = "Copy",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(onClick = onTogglePin) {
                Icon(
                    imageVector = if (entry.pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                    contentDescription = if (entry.pinned) "Unpin" else "Pin",
                    tint = if (entry.pinned) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(18.dp)
                )
            }
            if (isConnected) {
                IconButton(onClick = onSend) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.Send,
                        contentDescription = "Send to Mac",
                        tint = MaterialTheme.colorScheme.onSurface,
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
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = { Text("Open link on Mac", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Paste or type an http:// or https:// URL to open in your Mac's browser.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    colors = airBridgeFieldColors(
                        container = MaterialTheme.colorScheme.surfaceContainerHighest
                    ),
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
                onClick = { if (extracted != null) onOpen(extracted) },
                shape = InlinePillShape
            ) {
                Text("Open", style = MaterialTheme.typography.labelLarge)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", style = MaterialTheme.typography.labelLarge)
            }
        }
    )
}

@Composable
private fun ConnectionCard(
    connection: ConnectionState,
    peerStatus: PeerStatus,
    trustedPeers: List<TrustedPeer>,
    identityProblem: String?,
    transportMode: TransportMode,
    hasValidRelayUrl: Boolean,
    onSelectMode: (TransportMode) -> Unit,
    onScan: () -> Unit,
    onTryLan: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val isConnected = connection is ConnectionState.Connected

    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ConnectionStatusDot(connection)
                Text(
                    text = when (connection) {
                        is ConnectionState.Connected -> "Connected · ${connection.transport.label}"
                        ConnectionState.Searching -> "Not connected"
                        ConnectionState.Stopped -> "Stopped"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isConnected) {
                        AirBridgeTheme.colors.live
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1
                )
            }
            Text(
                text = when (connection) {
                    is ConnectionState.Connected -> connection.peerName
                    ConnectionState.Searching -> "Searching for your Mac…"
                    ConnectionState.Stopped -> "Service paused"
                },
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (connection is ConnectionState.Connected) {
                val battery = peerStatus.battery
                val batteryText = when {
                    battery == null -> "Battery unknown"
                    battery.charging -> "Battery ${battery.level}%, charging"
                    else -> "Battery ${battery.level}%"
                }
                val alertsText = if (peerStatus.notificationSync) "Alerts on" else "Alerts off"
                Text(
                    text = "$batteryText  ·  $alertsText",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else if (identityProblem != null) {
                Text(
                    identityProblem,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            } else if (trustedPeers.isEmpty()) {
                Text(
                    "Pair your Mac to share files, notifications, calls, and clipboard.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    "Waiting for ${trustedPeers.first().name} on LAN, Relay, or Bluetooth…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (!isConnected && trustedPeers.isEmpty()) {
            Button(
                onClick = onScan,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp),
                shape = MaterialTheme.shapes.medium
            ) {
                Icon(
                    imageVector = Icons.Outlined.QrCodeScanner,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text("Scan Mac QR code", style = MaterialTheme.typography.labelLarge)
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val showTryLan = connection is ConnectionState.Connected &&
                transportMode == TransportMode.AUTO &&
                connection.transport != ActiveTransport.LAN
            SectionLabel(
                "Connection route",
                trailing = if (showTryLan) {
                    {
                        TextButton(
                            onClick = onTryLan,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Try LAN", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                } else {
                    null
                }
            )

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
                        colors = airBridgeSegmentedColors(),
                        icon = {},
                        label = {
                            Text(
                                mode.label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    )
                }
            }

            if (transportMode == TransportMode.RELAY && !hasValidRelayUrl) {
                Surface(
                    onClick = onOpenSettings,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            "Set Relay URL in Settings",
                            style = MaterialTheme.typography.labelLarge,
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

/** Filled mint when connected, a ring while searching, filled grey when the service is stopped. */
@Composable
private fun ConnectionStatusDot(connection: ConnectionState) {
    when (connection) {
        is ConnectionState.Connected -> StatusDot(
            filled = true,
            color = AirBridgeTheme.colors.live
        )

        ConnectionState.Searching -> StatusDot(
            filled = false,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        ConnectionState.Stopped -> StatusDot(
            filled = true,
            color = MaterialTheme.colorScheme.outline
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
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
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
        InlinePillButton(
            text = if (trusted) "Connect" else "Pair",
            onClick = if (trusted) onConnect else onScan
        )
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
    val iconTint = when (item.state) {
        TransferState.FAILED -> MaterialTheme.colorScheme.error
        TransferState.COMPLETED -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val statusColor = when (item.state) {
        TransferState.FAILED -> MaterialTheme.colorScheme.error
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
            .padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Icon(
                imageVector = if (isIncoming) Icons.Outlined.Download else Icons.Outlined.Upload,
                contentDescription = if (isIncoming) "Received" else "Sent",
                tint = iconTint,
                modifier = Modifier.size(20.dp)
            )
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
                Text(
                    "${item.filesDone}/${item.filesTotal}",
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFeatureSettings = "tnum"
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (canCancel) {
                IconButton(onClick = onCancel) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Cancel transfer",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            if (canOpen) {
                InlinePillButton(text = "Open", onClick = onOpen)
            }
        }

        if (canCancel) {
            val progressModifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(InlinePillShape)
            val progressColor = AirBridgeTheme.colors.live
            val progressTrack = MaterialTheme.colorScheme.surfaceContainerHighest
            when {
                item.state == TransferState.TRANSFERRING && item.totalBytes > 0L -> {
                    LinearProgressIndicator(
                        progress = {
                            (item.bytesTransferred.toFloat() / item.totalBytes.toFloat())
                                .coerceIn(0f, 1f)
                        },
                        modifier = progressModifier,
                        color = progressColor,
                        strokeCap = StrokeCap.Round,
                        trackColor = progressTrack
                    )
                }

                item.state == TransferState.TRANSFERRING && item.filesTotal > 1 -> {
                    LinearProgressIndicator(
                        progress = { (item.filesDone.toFloat() / item.filesTotal).coerceIn(0f, 1f) },
                        modifier = progressModifier,
                        color = progressColor,
                        strokeCap = StrokeCap.Round,
                        trackColor = progressTrack
                    )
                }

                else -> {
                    LinearProgressIndicator(
                        modifier = progressModifier,
                        color = progressColor,
                        strokeCap = StrokeCap.Round,
                        trackColor = progressTrack
                    )
                }
            }
        }

        if (item.state == TransferState.OFFERED) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                InlinePillButton(text = "Decline", onClick = onDecline)
                InlinePillButton(text = "Accept", onClick = onAccept, emphasized = true)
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
