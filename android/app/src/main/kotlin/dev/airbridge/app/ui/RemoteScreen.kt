package dev.airbridge.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.automirrored.outlined.VolumeDown
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.BrightnessHigh
import androidx.compose.material.icons.outlined.BrightnessLow
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SkipPrevious
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.airbridge.app.ActiveTransport
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ConnectionState
import dev.airbridge.app.MacRemoteState
import dev.airbridge.app.RemoteFeedback
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.util.Haptics
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.RemoteActionKind
import dev.airbridge.core.RemoteActionSummary
import dev.airbridge.core.RemoteCapabilitiesPayload
import dev.airbridge.core.RemoteInputKind
import dev.airbridge.core.RemoteInputPayload
import dev.airbridge.core.RemoteKey
import dev.airbridge.core.RemoteKeyModifier
import dev.airbridge.core.RemoteMouseButton
import dev.airbridge.core.RemoteResultStatus
import dev.airbridge.core.RemoteSystemCommand
import dev.airbridge.core.TrackpadAcceleration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class RemoteTab(val label: String) {
    CONTROLS("Controls"),
    TRACKPAD("Trackpad"),
    ACTIONS("Actions")
}

private enum class TrackpadSensitivity(val label: String, val multiplier: Float) {
    LOW("Low", 0.75f),
    MEDIUM("Med", 1.25f),
    HIGH("High", 2.0f);

    fun next(): TrackpadSensitivity = when (this) {
        LOW -> MEDIUM
        MEDIUM -> HIGH
        HIGH -> LOW
    }
}

private data class ShortcutChip(
    val label: String,
    val key: RemoteKey,
    val modifiers: List<RemoteKeyModifier> = emptyList()
)

private val ShortcutChips = listOf(
    ShortcutChip("⌘C", RemoteKey.C, listOf(RemoteKeyModifier.CMD)),
    ShortcutChip("⌘V", RemoteKey.V, listOf(RemoteKeyModifier.CMD)),
    ShortcutChip("⌘Tab", RemoteKey.TAB, listOf(RemoteKeyModifier.CMD)),
    ShortcutChip("⌘Space", RemoteKey.SPACE, listOf(RemoteKeyModifier.CMD)),
    ShortcutChip("Esc", RemoteKey.ESCAPE),
    ShortcutChip("⌫", RemoteKey.DELETE),
    ShortcutChip("⏎", RemoteKey.RETURN),
    ShortcutChip("←", RemoteKey.LEFT),
    ShortcutChip("↑", RemoteKey.UP),
    ShortcutChip("↓", RemoteKey.DOWN),
    ShortcutChip("→", RemoteKey.RIGHT)
)

@Composable
fun RemoteScreen(
    container: AppContainer,
    modifier: Modifier = Modifier,
    onShowMessage: (String) -> Unit = {}
) {
    val connection by container.state.connection.collectAsStateWithLifecycle()
    val remoteState by container.state.macRemote.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableStateOf(RemoteTab.CONTROLS) }

    val connected = connection as? ConnectionState.Connected
    val capabilities = remoteState.capabilities

    LaunchedEffect(connected?.peerDeviceId, connected?.transport) {
        if (connected != null && capabilities == null) {
            container.submit(ServiceCommand.RequestMacRemoteCapabilities)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
            .padding(top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        RemoteHeader(
            connection = connection,
            canRefresh = connected != null,
            onRefresh = { container.submit(ServiceCommand.RequestMacRemoteCapabilities) }
        )

        when {
            connected == null -> {
                RemoteGuardCard(
                    title = "Not connected to your Mac",
                    body = "Connect to your Mac on LAN, Relay, or Bluetooth to use Mac Remote."
                )
            }

            capabilities == null -> {
                QuietGroup {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "Checking Mac Remote status…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            !capabilities.enabled -> {
                RemoteGuardCard(
                    title = "Mac Remote is turned off",
                    body = "Turn on Mac Remote in AirBridge Settings on your Mac."
                )
            }

            else -> {
                if (!capabilities.accessibilityGranted) {
                    AccessibilityBanner()
                }

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    val tabs = RemoteTab.entries
                    tabs.forEachIndexed { index, tab ->
                        SegmentedButton(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = tabs.size
                            ),
                            colors = airBridgeSegmentedColors(),
                            icon = {},
                            label = {
                                Text(
                                    text = tab.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        )
                    }
                }

                when (selectedTab) {
                    RemoteTab.CONTROLS -> ControlsTabContent(
                        capabilities = capabilities,
                        remoteState = remoteState,
                        transport = connected.transport,
                        onCommand = { command, label ->
                            container.submit(ServiceCommand.SendRemoteSystemControl(command, label))
                        },
                        onClearFeedback = {
                            container.submit(ServiceCommand.ClearRemoteFeedback)
                        },
                        onShowMessage = onShowMessage,
                        modifier = Modifier.weight(1f)
                    )

                    RemoteTab.TRACKPAD -> TrackpadTabContent(
                        capabilities = capabilities,
                        transport = connected.transport,
                        onSendInput = { payload ->
                            container.submit(ServiceCommand.SendRemoteInput(payload))
                        },
                        modifier = Modifier.weight(1f)
                    )

                    RemoteTab.ACTIONS -> ActionsTabContent(
                        capabilities = capabilities,
                        remoteState = remoteState,
                        transport = connected.transport,
                        onRunAction = { action ->
                            container.submit(
                                ServiceCommand.RunRemoteAction(
                                    label = action.name,
                                    actionId = action.actionId
                                )
                            )
                        },
                        onRunVoiceQuery = { query ->
                            container.submit(
                                ServiceCommand.RunRemoteAction(
                                    label = query,
                                    voiceQuery = query
                                )
                            )
                        },
                        onRunRawCommand = { raw ->
                            container.submit(
                                ServiceCommand.RunRemoteAction(
                                    label = raw,
                                    rawCommand = raw
                                )
                            )
                        },
                        onClearFeedback = {
                            container.submit(ServiceCommand.ClearRemoteFeedback)
                        },
                        onShowMessage = onShowMessage,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteHeader(
    connection: ConnectionState,
    canRefresh: Boolean,
    onRefresh: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "Mac Remote",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = when (connection) {
                    is ConnectionState.Connected -> connection.peerName
                    ConnectionState.Searching -> "Searching for your Mac…"
                    ConnectionState.Stopped -> "Service paused"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (connection is ConnectionState.Connected) {
            Surface(
                shape = InlinePillShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StatusDot(filled = true, color = AirBridgeTheme.colors.live, size = 7.dp)
                    Text(
                        text = connection.transport.label,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
        IconButton(onClick = onRefresh, enabled = canRefresh) {
            Icon(
                imageVector = Icons.Outlined.Refresh,
                contentDescription = "Refresh capabilities"
            )
        }
    }
}

@Composable
private fun RemoteGuardCard(title: String, body: String) {
    QuietGroup {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AccessibilityBanner() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = Color(0xFF33260F).takeIf { isDarkSurface() } ?: Color(0xFFFFF1D6),
        contentColor = Color(0xFFFFD584).takeIf { isDarkSurface() } ?: Color(0xFF6B4200),
        border = BorderStroke(
            width = 1.dp,
            color = (Color(0xFFFFD584).takeIf { isDarkSurface() } ?: Color(0xFF6B4200))
                .copy(alpha = 0.25f)
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.Warning,
                contentDescription = null,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(18.dp)
            )
            Text(
                text = "Trackpad, Keyboard, and Media/Brightness keys need Accessibility permission in Mac AirBridge Settings. Volume and Actions still work.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun isDarkSurface(): Boolean {
    val bg = MaterialTheme.colorScheme.background
    return (bg.red + bg.green + bg.blue) / 3f < 0.5f
}

// MARK: - Controls tab

@Composable
private fun ControlsTabContent(
    capabilities: RemoteCapabilitiesPayload,
    remoteState: MacRemoteState,
    transport: ActiveTransport,
    onCommand: (RemoteSystemCommand, String) -> Unit,
    onClearFeedback: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val quickEnabled = capabilities.quickControlsEnabled
    val keyControlsEnabled = quickEnabled && capabilities.accessibilityGranted
    val awaitingCount = remoteState.awaitingApprovalIds.size

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        if (!quickEnabled) {
            Text(
                text = "Quick controls are turned off in Mac AirBridge Settings.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Media")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ControlTonalButton(
                    icon = Icons.Outlined.SkipPrevious,
                    label = "Prev",
                    enabled = keyControlsEnabled,
                    onClick = { onCommand(RemoteSystemCommand.PREV_TRACK, "Previous track") },
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { onCommand(RemoteSystemCommand.PLAY_PAUSE, "Play / Pause") },
                    enabled = keyControlsEnabled,
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 16.dp),
                    modifier = Modifier
                        .weight(1.35f)
                        .heightIn(min = 60.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "Play / Pause",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                ControlTonalButton(
                    icon = Icons.Outlined.SkipNext,
                    label = "Next",
                    enabled = keyControlsEnabled,
                    onClick = { onCommand(RemoteSystemCommand.NEXT_TRACK, "Next track") },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Volume")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ControlTonalButton(
                    icon = Icons.AutoMirrored.Outlined.VolumeOff,
                    label = "Mute",
                    enabled = quickEnabled,
                    onClick = { onCommand(RemoteSystemCommand.MUTE_TOGGLE, "Mute") },
                    modifier = Modifier.weight(1f)
                )
                ControlTonalButton(
                    icon = Icons.AutoMirrored.Outlined.VolumeDown,
                    label = "Vol −",
                    enabled = quickEnabled,
                    onClick = { onCommand(RemoteSystemCommand.VOLUME_DOWN, "Volume down") },
                    modifier = Modifier.weight(1f)
                )
                ControlTonalButton(
                    icon = Icons.AutoMirrored.Outlined.VolumeUp,
                    label = "Vol +",
                    enabled = quickEnabled,
                    onClick = { onCommand(RemoteSystemCommand.VOLUME_UP, "Volume up") },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Brightness")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ControlTonalButton(
                    icon = Icons.Outlined.BrightnessLow,
                    label = "Dim",
                    enabled = keyControlsEnabled,
                    onClick = { onCommand(RemoteSystemCommand.BRIGHTNESS_DOWN, "Brightness down") },
                    modifier = Modifier.weight(1f)
                )
                ControlTonalButton(
                    icon = Icons.Outlined.BrightnessHigh,
                    label = "Bright",
                    enabled = keyControlsEnabled,
                    onClick = { onCommand(RemoteSystemCommand.BRIGHTNESS_UP, "Brightness up") },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Power")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ControlTonalButton(
                    icon = Icons.Outlined.Lock,
                    label = "Lock",
                    enabled = quickEnabled,
                    onClick = { onCommand(RemoteSystemCommand.LOCK_SCREEN, "Lock Mac") },
                    modifier = Modifier.weight(1f)
                )
                ControlTonalButton(
                    icon = Icons.Outlined.Bedtime,
                    label = "Sleep",
                    enabled = quickEnabled,
                    onClick = { onCommand(RemoteSystemCommand.SLEEP_MAC, "Sleep Mac") },
                    modifier = Modifier.weight(1f)
                )
            }
            if (transport != ActiveTransport.LAN) {
                Text(
                    text = "Lock or Sleep may require LAN or approval on your Mac when connected via ${transport.label}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }

        if (awaitingCount > 0 || remoteState.lastFeedback != null) {
            RemoteFeedbackCard(
                feedback = remoteState.lastFeedback,
                awaitingApprovalCount = awaitingCount,
                onClear = onClearFeedback,
                onShowMessage = onShowMessage
            )
        }
    }
}

@Composable
private fun ControlTonalButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 14.dp),
        modifier = modifier.heightIn(min = 56.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// MARK: - Trackpad tab (NO outer verticalScroll!)

@Composable
private fun TrackpadTabContent(
    capabilities: RemoteCapabilitiesPayload,
    transport: ActiveTransport,
    onSendInput: (RemoteInputPayload) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val viewConfig = LocalViewConfiguration.current
    var sensitivity by rememberSaveable { mutableStateOf(TrackpadSensitivity.MEDIUM) }
    var dragLocked by remember { mutableStateOf(false) }
    var keyboardText by rememberSaveable { mutableStateOf("") }

    val inputDisabledReason: String? = when {
        !capabilities.inputEnabled -> "Trackpad & keyboard are turned off in Mac AirBridge Settings."
        capabilities.inputLanOnly && transport != ActiveTransport.LAN ->
            "Trackpad & keyboard require a direct LAN connection."
        !capabilities.accessibilityGranted ->
            "Grant Accessibility permission in Mac AirBridge Settings to use input."
        else -> null
    }
    val inputEnabled = inputDisabledReason == null

    val latestOnSendInput by rememberUpdatedState(onSendInput)
    val latestDragLocked by rememberUpdatedState(dragLocked)
    val latestInputEnabled by rememberUpdatedState(inputEnabled)

    // Always release a held mouse button if this screen leaves composition.
    DisposableEffect(Unit) {
        onDispose {
            if (latestDragLocked) {
                latestOnSendInput(
                    RemoteInputPayload(
                        kind = RemoteInputKind.MOUSE_UP,
                        button = RemoteMouseButton.LEFT
                    )
                )
            }
        }
    }

    LaunchedEffect(inputEnabled) {
        if (!inputEnabled && dragLocked) {
            dragLocked = false
            latestOnSendInput(
                RemoteInputPayload(
                    kind = RemoteInputKind.MOUSE_UP,
                    button = RemoteMouseButton.LEFT
                )
            )
        }
    }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val padShape = MaterialTheme.shapes.large
        val padColor = MaterialTheme.colorScheme.surfaceContainerLow
        val padBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

        var pendingClickJob by remember { mutableStateOf<Job?>(null) }
        var lastTapUpMillis by remember { mutableLongStateOf(0L) }

        DisposableEffect(Unit) {
            onDispose { pendingClickJob?.cancel() }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(padShape)
                .background(padColor)
                .border(padBorder, padShape)
                .then(
                    if (inputEnabled) {
                        Modifier.pointerInput(sensitivity, dragLocked) {
                            val touchSlopPx = viewConfig.touchSlop
                            awaitEachGesture {
                                val firstDown = awaitFirstDown(requireUnconsumed = false)
                                firstDown.consume()
                                val downTime = SystemClock.uptimeMillis()
                                val startPos = firstDown.position
                                var lastSinglePos = firstDown.position
                                var lastTwoFingerCenter: Offset? = null
                                var isTwoFinger = false
                                var movedBeyondSlop = false
                                var accumDx = 0f
                                var accumDy = 0f
                                var lastFlushMillis = downTime
                                var lastMoveEventMillis = firstDown.uptimeMillis

                                fun flushDeltas(kind: RemoteInputKind, force: Boolean) {
                                    val now = SystemClock.uptimeMillis()
                                    if (!force && now - lastFlushMillis < INPUT_FLUSH_INTERVAL_MILLIS) {
                                        return
                                    }
                                    val sendDx = accumDx.roundToInt().coerceIn(-4096, 4096)
                                    val sendDy = accumDy.roundToInt().coerceIn(-4096, 4096)
                                    if (sendDx != 0 || sendDy != 0) {
                                        accumDx -= sendDx
                                        accumDy -= sendDy
                                        lastFlushMillis = now
                                        latestOnSendInput(
                                            RemoteInputPayload(
                                                kind = kind,
                                                dx = sendDx,
                                                dy = sendDy
                                            )
                                        )
                                    }
                                }

                                while (true) {
                                    val event = awaitPointerEvent()
                                    val pressed = event.changes.filter { it.pressed }
                                    if (pressed.isEmpty()) {
                                        event.changes.forEach { it.consume() }
                                        break
                                    }

                                    if (pressed.size >= 2) {
                                        val center = (pressed[0].position + pressed[1].position) / 2f
                                        if (!isTwoFinger) {
                                            // Cancel a pending single tap when switching to two-finger gesture.
                                            pendingClickJob?.cancel()
                                            pendingClickJob = null
                                            lastTapUpMillis = 0L
                                            isTwoFinger = true
                                            accumDx = 0f
                                            accumDy = 0f
                                            lastTwoFingerCenter = center
                                        } else {
                                            val prev = lastTwoFingerCenter ?: center
                                            val delta = center - prev
                                            lastTwoFingerCenter = center
                                            if (!movedBeyondSlop &&
                                                (abs(delta.x) > touchSlopPx || abs(delta.y) > touchSlopPx)
                                            ) {
                                                movedBeyondSlop = true
                                            }
                                            if (movedBeyondSlop) {
                                                accumDx += delta.x * sensitivity.multiplier * 0.5f
                                                accumDy += delta.y * sensitivity.multiplier * 0.5f
                                                flushDeltas(RemoteInputKind.SCROLL, force = false)
                                            }
                                        }
                                    } else if (!isTwoFinger) {
                                        val current = pressed[0]
                                        val delta = current.position - lastSinglePos
                                        lastSinglePos = current.position
                                        val eventMillis = current.uptimeMillis
                                        val dtMillis = eventMillis - lastMoveEventMillis
                                        lastMoveEventMillis = eventMillis
                                        if (!movedBeyondSlop) {
                                            val totalDist = (current.position - startPos).getDistance()
                                            if (totalDist > touchSlopPx) {
                                                movedBeyondSlop = true
                                                // If a tap is still waiting and user starts dragging, flush it first.
                                                if (pendingClickJob?.isActive == true) {
                                                    pendingClickJob?.cancel()
                                                    pendingClickJob = null
                                                    lastTapUpMillis = 0L
                                                    Haptics.tick(context)
                                                    latestOnSendInput(
                                                        RemoteInputPayload(
                                                            kind = RemoteInputKind.CLICK,
                                                            button = RemoteMouseButton.LEFT,
                                                            count = 1
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                        if (movedBeyondSlop) {
                                            val accelerated = TrackpadAcceleration.apply(
                                                dx = delta.x,
                                                dy = delta.y,
                                                dtMillis = dtMillis,
                                                sensitivityMultiplier = sensitivity.multiplier
                                            )
                                            accumDx += accelerated.dx
                                            accumDy += accelerated.dy
                                            flushDeltas(RemoteInputKind.MOVE, force = false)
                                        }
                                    }
                                    event.changes.forEach { it.consume() }
                                }

                                val upTime = SystemClock.uptimeMillis()
                                val duration = upTime - downTime
                                if (isTwoFinger) {
                                    if (movedBeyondSlop) {
                                        flushDeltas(RemoteInputKind.SCROLL, force = true)
                                    } else if (duration <= TWO_FINGER_TAP_MAX_MILLIS) {
                                        Haptics.tick(context)
                                        latestOnSendInput(
                                            RemoteInputPayload(
                                                kind = RemoteInputKind.CLICK,
                                                button = RemoteMouseButton.RIGHT,
                                                count = 1
                                            )
                                        )
                                    }
                                } else {
                                    if (movedBeyondSlop) {
                                        flushDeltas(RemoteInputKind.MOVE, force = true)
                                    } else if (duration <= SINGLE_TAP_MAX_MILLIS) {
                                        if (upTime - lastTapUpMillis <= DOUBLE_TAP_TIMEOUT_MILLIS &&
                                            pendingClickJob?.isActive == true
                                        ) {
                                            pendingClickJob?.cancel()
                                            pendingClickJob = null
                                            lastTapUpMillis = 0L
                                            Haptics.confirm(context)
                                            latestOnSendInput(
                                                RemoteInputPayload(
                                                    kind = RemoteInputKind.CLICK,
                                                    button = RemoteMouseButton.LEFT,
                                                    count = 2
                                                )
                                            )
                                        } else {
                                            lastTapUpMillis = upTime
                                            pendingClickJob = scope.launch {
                                                delay(DOUBLE_TAP_TIMEOUT_MILLIS)
                                                if (latestInputEnabled) {
                                                    Haptics.tick(context)
                                                    latestOnSendInput(
                                                        RemoteInputPayload(
                                                            kind = RemoteInputKind.CLICK,
                                                            button = RemoteMouseButton.LEFT,
                                                            count = 1
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Modifier
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            if (inputDisabledReason != null) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = inputDisabledReason,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.TouchApp,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier.size(28.dp)
                    )
                    Text(
                        text = if (dragLocked) {
                            "Drag lock on · move finger to drag"
                        } else {
                            "Drag to move · Tap to click · 2 fingers to scroll or right-click"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                }
            }
        }

        // Mouse button row + sensitivity chip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalButton(
                onClick = {
                    onSendInput(
                        RemoteInputPayload(
                            kind = RemoteInputKind.CLICK,
                            button = RemoteMouseButton.LEFT,
                            count = 1
                        )
                    )
                },
                enabled = inputEnabled,
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text("Left", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }

            if (dragLocked) {
                Button(
                    onClick = {
                        Haptics.confirm(context)
                        dragLocked = false
                        onSendInput(
                            RemoteInputPayload(
                                kind = RemoteInputKind.MOUSE_UP,
                                button = RemoteMouseButton.LEFT
                            )
                        )
                    },
                    enabled = inputEnabled,
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Drag On", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            } else {
                OutlinedButton(
                    onClick = {
                        Haptics.confirm(context)
                        dragLocked = true
                        onSendInput(
                            RemoteInputPayload(
                                kind = RemoteInputKind.MOUSE_DOWN,
                                button = RemoteMouseButton.LEFT
                            )
                        )
                    },
                    enabled = inputEnabled,
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Drag", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }

            FilledTonalButton(
                onClick = {
                    onSendInput(
                        RemoteInputPayload(
                            kind = RemoteInputKind.CLICK,
                            button = RemoteMouseButton.RIGHT,
                            count = 1
                        )
                    )
                },
                enabled = inputEnabled,
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text("Right", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }

            FilterChip(
                selected = false,
                enabled = inputEnabled,
                onClick = { sensitivity = sensitivity.next() },
                shape = MaterialTheme.shapes.extraSmall,
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    labelColor = MaterialTheme.colorScheme.onSurface
                ),
                border = null,
                label = {
                    Text(
                        text = sensitivity.label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1
                    )
                }
            )
        }

        // Shortcut chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ShortcutChips.forEach { chip ->
                Surface(
                    onClick = {
                        onSendInput(
                            RemoteInputPayload(
                                kind = RemoteInputKind.KEY,
                                key = chip.key,
                                modifiers = chip.modifiers.takeIf { it.isNotEmpty() }
                            )
                        )
                    },
                    enabled = inputEnabled,
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ) {
                    Text(
                        text = chip.label,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }
        }

        // Text input bar
        fun sendText() {
            val trimmed = truncateUtf8(keyboardText, 512)
            if (trimmed.isEmpty() || !inputEnabled) return
            onSendInput(
                RemoteInputPayload(
                    kind = RemoteInputKind.TEXT,
                    text = trimmed
                )
            )
            keyboardText = ""
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = keyboardText,
                onValueChange = { keyboardText = it },
                enabled = inputEnabled,
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = airBridgeFieldColors(),
                placeholder = {
                    Text(
                        "Type text to send to Mac",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { sendText() }),
                modifier = Modifier.weight(1f)
            )
            FilledIconButton(
                onClick = { sendText() },
                enabled = inputEnabled && keyboardText.isNotEmpty(),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.size(56.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.Send,
                    contentDescription = "Send text"
                )
            }
        }
    }
}

// MARK: - Actions tab

@Composable
private fun ActionsTabContent(
    capabilities: RemoteCapabilitiesPayload,
    remoteState: MacRemoteState,
    transport: ActiveTransport,
    onRunAction: (RemoteActionSummary) -> Unit,
    onRunVoiceQuery: (String) -> Unit,
    onRunRawCommand: (String) -> Unit,
    onClearFeedback: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var voiceQuery by rememberSaveable { mutableStateOf("") }
    var rawCommand by rememberSaveable { mutableStateOf("") }
    val actionsEnabled = capabilities.actionsEnabled

    val speechIntent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PROMPT, "What action should your Mac run?")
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

    fun submitVoice(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || !actionsEnabled) return
        voiceQuery = trimmed
        onRunVoiceQuery(trimmed)
    }

    val speechLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spoken.isNullOrBlank()) submitVoice(spoken)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // Voice / query bar
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Run by name or voice")
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = voiceQuery,
                    onValueChange = { voiceQuery = it },
                    enabled = actionsEnabled,
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    colors = airBridgeFieldColors(),
                    placeholder = {
                        Text(
                            "e.g. open VS Code or run deploy",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    trailingIcon = if (canRecognizeSpeech) {
                        {
                            IconButton(
                                onClick = { speechLauncher.launch(speechIntent) },
                                enabled = actionsEnabled
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Mic,
                                    contentDescription = "Speak action"
                                )
                            }
                        }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submitVoice(voiceQuery) }),
                    modifier = Modifier.weight(1f)
                )
                FilledIconButton(
                    onClick = { submitVoice(voiceQuery) },
                    enabled = actionsEnabled && voiceQuery.isNotBlank(),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.size(56.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.Send,
                        contentDescription = "Run action"
                    )
                }
            }
            if (!actionsEnabled) {
                Text(
                    text = "Actions are turned off in Mac AirBridge Settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }

        // Configured actions
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Configured actions", count = capabilities.actions.size)
            QuietGroup {
                if (capabilities.actions.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 22.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "No actions configured",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Add Shortcuts, apps, or scripts in AirBridge Settings on your Mac.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    capabilities.actions.forEachIndexed { index, action ->
                        val isPending = remoteState.pendingLabels.values.any { it == action.name }
                        val blockedByLan = action.lanOnly && transport != ActiveTransport.LAN
                        ActionRow(
                            action = action,
                            enabled = actionsEnabled && !blockedByLan && !isPending,
                            pending = isPending,
                            onRun = { onRunAction(action) }
                        )
                        if (index < capabilities.actions.lastIndex) {
                            GroupDivider()
                        }
                    }
                }
            }
        }

        // Optional Raw Command section (only when enabled on Mac)
        if (capabilities.rawShellEnabled) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionLabel("Raw command")
                OutlinedTextField(
                    value = rawCommand,
                    onValueChange = { rawCommand = it },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    colors = airBridgeFieldColors(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace
                    ),
                    placeholder = {
                        Text(
                            "e.g. git status",
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            val trimmed = rawCommand.trim()
                            if (trimmed.isNotEmpty()) {
                                onRunRawCommand(trimmed)
                            }
                        }
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        val trimmed = rawCommand.trim()
                        if (trimmed.isNotEmpty()) {
                            onRunRawCommand(trimmed)
                        }
                    },
                    enabled = rawCommand.isNotBlank(),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Text("Run (asks Mac)", style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        // Output / Feedback card
        if (remoteState.awaitingApprovalIds.isNotEmpty() || remoteState.lastFeedback != null) {
            RemoteFeedbackCard(
                feedback = remoteState.lastFeedback,
                awaitingApprovalCount = remoteState.awaitingApprovalIds.size,
                onClear = onClearFeedback,
                onShowMessage = onShowMessage
            )
        }
    }
}

@Composable
private fun ActionRow(
    action: RemoteActionSummary,
    enabled: Boolean,
    pending: Boolean,
    onRun: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = action.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SmallMetaTag(actionKindLabel(action.kind))
                if (action.requiresApproval) {
                    SmallMetaTag("Approval")
                }
                if (action.lanOnly) {
                    SmallMetaTag("LAN only")
                }
            }
        }
        if (pending) {
            FilledTonalButton(
                onClick = {},
                enabled = false,
                shape = InlinePillShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Waiting…", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        } else {
            InlinePillButton(
                text = "Run",
                enabled = enabled,
                onClick = onRun
            )
        }
    }
}

@Composable
private fun SmallMetaTag(text: String) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

private fun actionKindLabel(kind: RemoteActionKind): String = when (kind) {
    RemoteActionKind.SHORTCUT -> "Shortcut"
    RemoteActionKind.APP -> "App"
    RemoteActionKind.SCRIPT -> "Script"
}

// MARK: - Shared feedback card

@Composable
private fun RemoteFeedbackCard(
    feedback: RemoteFeedback?,
    awaitingApprovalCount: Int,
    onClear: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel(
            "Output",
            trailing = if (feedback != null) {
                {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!feedback.output.isNullOrEmpty()) {
                            IconButton(
                                onClick = {
                                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                                    clipboard?.setPrimaryClip(
                                        ClipData.newPlainText("AirBridge Remote Output", feedback.output)
                                    )
                                    onShowMessage("Copied output")
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.ContentCopy,
                                    contentDescription = "Copy output",
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        TextButton(
                            onClick = onClear,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Text("Clear", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            } else {
                null
            }
        )

        if (awaitingApprovalCount > 0) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (awaitingApprovalCount == 1) {
                            "Waiting for approval on your Mac…"
                        } else {
                            "Waiting for approval on your Mac ($awaitingApprovalCount)…"
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        if (feedback != null) {
            QuietGroup {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatusBadge(feedback.status)
                        Text(
                            text = feedback.label,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (feedback.exitCode != null) {
                            Text(
                                text = "exit ${feedback.exitCode}",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontFeatureSettings = "tnum"
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (!feedback.output.isNullOrEmpty()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            Text(
                                text = feedback.output,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: RemoteResultStatus) {
    val isOk = status == RemoteResultStatus.OK
    val isWaiting = status == RemoteResultStatus.AWAITING_APPROVAL
    val container = when {
        isOk -> MaterialTheme.colorScheme.tertiaryContainer
        isWaiting -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.errorContainer
    }
    val content = when {
        isOk -> MaterialTheme.colorScheme.onTertiaryContainer
        isWaiting -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onErrorContainer
    }
    val label = when (status) {
        RemoteResultStatus.OK -> "OK"
        RemoteResultStatus.AWAITING_APPROVAL -> "Approval"
        RemoteResultStatus.FAILED -> "Failed"
        RemoteResultStatus.DENIED -> "Denied"
        RemoteResultStatus.DISABLED -> "Disabled"
        RemoteResultStatus.LAN_REQUIRED -> "LAN only"
        RemoteResultStatus.PERMISSION_REQUIRED -> "Permission"
        RemoteResultStatus.NOT_FOUND -> "Not found"
    }
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = container,
        contentColor = content
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

private const val INPUT_FLUSH_INTERVAL_MILLIS = 16L
private const val SINGLE_TAP_MAX_MILLIS = 300L
private const val TWO_FINGER_TAP_MAX_MILLIS = 350L
private const val DOUBLE_TAP_TIMEOUT_MILLIS = 260L
