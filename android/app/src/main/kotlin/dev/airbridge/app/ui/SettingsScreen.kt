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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ServiceCommand
import dev.airbridge.core.TrustedPeer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    container: AppContainer,
    modifier: Modifier = Modifier,
    onShowMessage: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val preferences = container.preferences
    val trustedPeers by container.state.trustedPeers.collectAsStateWithLifecycle()
    val autoCopyOtp by preferences.autoCopyOtp.collectAsStateWithLifecycle()
    val clipboardSync by preferences.clipboardSync.collectAsStateWithLifecycle()
    val callsFromMac by preferences.callsFromMac.collectAsStateWithLifecycle()
    val autoAcceptFiles by preferences.autoAcceptTrustedFiles.collectAsStateWithLifecycle()
    val bleFallbackEnabled by preferences.bleFallbackEnabled.collectAsStateWithLifecycle()
    val relayEnabled by preferences.relayEnabled.collectAsStateWithLifecycle()
    val relayUrl by preferences.relayUrl.collectAsStateWithLifecycle()
    val mutedPackages by preferences.mutedNotificationPackages.collectAsStateWithLifecycle()

    var peerToUnpair by remember { mutableStateOf<TrustedPeer?>(null) }
    var showAppFilterSheet by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }

    val phonePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refresh++ }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh++ }
    val callPhonePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refresh++
        if (granted) preferences.setCallsFromMac(true)
    }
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

    val permissionStates = buildList {
        add(notificationAccess)
        add(phonePermissions)
        add(notificationsGranted)
        add(ignoringBatteryOptimizations)
        if (bleFallbackEnabled) add(bluetoothPermissionsGranted)
    }
    val grantedCount = permissionStates.count { it }
    val totalCount = permissionStates.size

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                "Settings",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                "Permissions, sync, and paired Macs",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        ReadinessBannerCard(
            grantedCount = grantedCount,
            totalCount = totalCount
        )

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("Permissions")
            QuietGroup {
                PermissionRow(
                    title = "Notification access",
                    description = "Mirror notifications and send quick replies.",
                    granted = notificationAccess,
                    onAction = {
                        openSettings(context, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    }
                )
                GroupDivider()
                PermissionRow(
                    title = "Phone & call permissions",
                    description = "Show calls and callers' names on your Mac, and answer, silence, reject or hang up from there.",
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
                GroupDivider()
                ToggleSettingRow(
                    title = "Calls from Mac",
                    description = "Your Mac can start calls on this phone. Codes with * or # are never dialed.",
                    checked = callsFromMac,
                    onCheckedChange = { enabled ->
                        if (!enabled) {
                            preferences.setCallsFromMac(false)
                        } else if (
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.CALL_PHONE
                            ) == PackageManager.PERMISSION_GRANTED
                        ) {
                            preferences.setCallsFromMac(true)
                        } else {
                            callPhonePermissionLauncher.launch(Manifest.permission.CALL_PHONE)
                        }
                    }
                )
                GroupDivider()
                PermissionRow(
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
                GroupDivider()
                PermissionRow(
                    title = "Battery optimization",
                    description = "Exempt AirBridge so OTPs reach your Mac with the screen off.",
                    granted = ignoringBatteryOptimizations,
                    onAction = {
                        if (ignoringBatteryOptimizations) {
                            openSettings(context, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        } else {
                            BackgroundReliability.requestBatteryExemption(context)
                        }
                    }
                )
                if (BackgroundReliability.isVivo) {
                    GroupDivider()
                    ActionSettingRow(
                        title = "vivo Autostart",
                        description = "Let AirBridge start in the background, so it comes back if vivo stops it.",
                        onClick = { BackgroundReliability.openVivoAutostart(context) }
                    )
                    GroupDivider()
                    ActionSettingRow(
                        title = "vivo background power",
                        description = "Allow high background power use for AirBridge.",
                        onClick = { BackgroundReliability.openVivoBackgroundPower(context) }
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("Sync")
            QuietGroup {
                ToggleSettingRow(
                    title = "Auto-copy OTPs",
                    description = "Detect one-time codes in notifications and copy them.",
                    checked = autoCopyOtp,
                    onCheckedChange = preferences::setAutoCopyOtp
                )
                GroupDivider()
                ToggleSettingRow(
                    title = "Clipboard sync",
                    description = "Send and receive clipboard text while connected.",
                    checked = clipboardSync,
                    onCheckedChange = preferences::setClipboardSync
                )
                GroupDivider()
                ToggleSettingRow(
                    title = "Auto-accept trusted files",
                    description = "Accept files from paired Macs without asking.",
                    checked = autoAcceptFiles,
                    onCheckedChange = preferences::setAutoAcceptTrustedFiles
                )
                GroupDivider()
                val mutedCount = mutedPackages.size
                ActionSettingRow(
                    title = "App notification filter",
                    description = if (mutedCount == 0) {
                        "All apps mirrored"
                    } else {
                        "$mutedCount app${if (mutedCount == 1) "" else "s"} muted"
                    },
                    onClick = { showAppFilterSheet = true }
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("Connectivity (Off-LAN)")
            QuietGroup {
                ToggleSettingRow(
                    title = "Nearby Bluetooth",
                    description = "Keep Continuity running over Bluetooth off-network.",
                    checked = bleFallbackEnabled,
                    onCheckedChange = {
                        preferences.setBleFallbackEnabled(it)
                        container.submit(ServiceCommand.RefreshTransports)
                    }
                )
                AnimatedVisibility(
                    visible = bleFallbackEnabled,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column {
                        GroupDivider()
                        PermissionRow(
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
                }
                GroupDivider()
                ToggleSettingRow(
                    title = "Blind E2EE Relay",
                    description = "Reach your Mac through a blind relay when no direct path exists.",
                    checked = relayEnabled,
                    onCheckedChange = {
                        preferences.setRelayEnabled(it)
                        container.submit(ServiceCommand.RefreshTransports)
                    }
                )
                AnimatedVisibility(
                    visible = relayEnabled,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column {
                        GroupDivider()
                        RelayUrlEditor(
                            savedUrl = relayUrl,
                            onSave = { url ->
                                preferences.setRelayUrl(url)
                                container.submit(ServiceCommand.RefreshTransports)
                                onShowMessage("Relay URL saved")
                            }
                        )
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("Background clipboard")
            QuietGroup {
                BackgroundClipboardContent(
                    context = context,
                    onCopied = { onShowMessage("Command copied") }
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("Trusted devices")
            QuietGroup {
                if (trustedPeers.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            "No paired Macs yet",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "Scan a pairing QR code from the Home tab to link your Mac.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    trustedPeers.forEachIndexed { index, peer ->
                        TrustedPeerRow(
                            peer = peer,
                            onUnpairClick = { peerToUnpair = peer }
                        )
                        if (index < trustedPeers.lastIndex) {
                            GroupDivider()
                        }
                    }
                }
            }
        }
    }

    if (showAppFilterSheet) {
        AppNotificationFilterSheet(
            mutedPackages = mutedPackages,
            onTogglePackage = { pkg, muted -> preferences.setPackageMuted(pkg, muted) },
            onAllowAll = { preferences.setMutedNotificationPackages(emptySet()) },
            onDismiss = { showAppFilterSheet = false }
        )
    }

    peerToUnpair?.let { peer ->
        AlertDialog(
            onDismissRequest = { peerToUnpair = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            title = {
                Text("Unpair ${peer.name}?", style = MaterialTheme.typography.titleLarge)
            },
            text = {
                Text(
                    "AirBridge will stop connecting to this Mac until you scan its pairing QR code again.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        container.unpair(peer.deviceId)
                        peerToUnpair = null
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("Unpair", style = MaterialTheme.typography.labelLarge)
                }
            },
            dismissButton = {
                TextButton(onClick = { peerToUnpair = null }) {
                    Text("Cancel", style = MaterialTheme.typography.labelLarge)
                }
            }
        )
    }
}

@Composable
private fun ReadinessBannerCard(
    grantedCount: Int,
    totalCount: Int
) {
    val allGranted = grantedCount == totalCount
    QuietGroup {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                PermissionMark(granted = allGranted, describe = false)
                SettingText(
                    title = if (allGranted) {
                        "All permissions ready"
                    } else {
                        "$grantedCount of $totalCount permissions ready"
                    },
                    description = if (allGranted) {
                        "AirBridge can run reliably in the background."
                    } else {
                        "Grant the remaining permissions below for full Continuity."
                    },
                    modifier = Modifier.weight(1f)
                )
            }
            if (!allGranted) {
                LinearProgressIndicator(
                    progress = {
                        if (totalCount > 0) grantedCount.toFloat() / totalCount else 0f
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(InlinePillShape),
                    strokeCap = StrokeCap.Round,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            }
        }
    }
}

/** Filled check once granted, an empty ring while it still needs the user. */
@Composable
private fun PermissionMark(granted: Boolean, describe: Boolean = true) {
    Icon(
        imageVector = if (granted) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
        contentDescription = when {
            !describe -> null
            granted -> "Granted"
            else -> "Not granted"
        },
        tint = if (granted) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier.size(22.dp)
    )
}

@Composable
private fun SettingText(
    title: String,
    description: String,
    modifier: Modifier = Modifier
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun PermissionRow(
    title: String,
    description: String,
    granted: Boolean,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        PermissionMark(granted = granted)
        SettingText(title, description, Modifier.weight(1f))
        InlinePillButton(
            text = if (granted) "Open" else "Grant",
            onClick = onAction,
            emphasized = !granted
        )
    }
}

@Composable
private fun ToggleSettingRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .padding(start = 18.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        SettingText(title, description, Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = null
        )
    }
}

@Composable
private fun ActionSettingRow(
    title: String,
    description: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick, role = Role.Button)
            .padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingText(title, description, Modifier.weight(1f))
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }
}

private data class LaunchableApp(
    val packageName: String,
    val label: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppNotificationFilterSheet(
    mutedPackages: Set<String>,
    onTogglePackage: (packageName: String, muted: Boolean) -> Unit,
    onAllowAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var apps by remember { mutableStateOf<List<LaunchableApp>?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var showMutedOnly by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            resolved
                .mapNotNull { info ->
                    val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                    if (pkg == context.packageName) return@mapNotNull null
                    val label = runCatching { info.loadLabel(pm).toString() }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: pkg
                    LaunchableApp(packageName = pkg, label = label)
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }
    }

    val mutedCount = mutedPackages.size
    val query = searchQuery.trim().lowercase()
    val filteredApps = remember(apps, query, showMutedOnly, mutedPackages) {
        val all = apps ?: return@remember emptyList()
        all.filter { app ->
            val matchesFilter = !showMutedOnly || app.packageName in mutedPackages
            val matchesQuery = query.isEmpty() ||
                app.label.lowercase().contains(query) ||
                app.packageName.lowercase().contains(query)
            matchesFilter && matchesQuery
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.82f)
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    "App notification filter",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    "Choose which apps mirror notifications to your Mac.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = airBridgeFieldColors(),
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Clear search",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                } else {
                    null
                },
                placeholder = { Text("Search apps") },
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val chipColors = FilterChipDefaults.filterChipColors(
                    containerColor = Color.Transparent,
                    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                )
                val chipShape = MaterialTheme.shapes.extraSmall
                FilterChip(
                    selected = !showMutedOnly,
                    onClick = { showMutedOnly = false },
                    label = { Text("All", style = MaterialTheme.typography.labelLarge) },
                    shape = chipShape,
                    colors = chipColors,
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = !showMutedOnly,
                        borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                        selectedBorderColor = Color.Transparent
                    )
                )
                FilterChip(
                    selected = showMutedOnly,
                    onClick = { showMutedOnly = true },
                    label = { Text("Muted ($mutedCount)", style = MaterialTheme.typography.labelLarge) },
                    shape = chipShape,
                    colors = chipColors,
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = showMutedOnly,
                        borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                        selectedBorderColor = Color.Transparent
                    )
                )
                Spacer(Modifier.weight(1f))
                if (mutedCount > 0) {
                    TextButton(onClick = onAllowAll) {
                        Text("Allow all", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

            when {
                apps == null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }

                filteredApps.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (showMutedOnly && mutedCount == 0) {
                                "No muted apps"
                            } else {
                                "No matching apps"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentPadding = PaddingValues(bottom = 24.dp)
                    ) {
                        itemsIndexed(
                            items = filteredApps,
                            key = { _, app -> app.packageName }
                        ) { index, app ->
                            val isMuted = app.packageName in mutedPackages
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .toggleable(
                                        value = !isMuted,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            onTogglePackage(app.packageName, !enabled)
                                        }
                                    )
                                    .padding(start = 4.dp, top = 12.dp, bottom = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        app.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        app.packageName,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Switch(
                                    checked = !isMuted,
                                    onCheckedChange = null
                                )
                            }
                            if (index < filteredApps.lastIndex) {
                                GroupDivider(inset = 0.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackgroundClipboardContent(
    context: Context,
    onCopied: () -> Unit
) {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "Automatic Android → Mac clipboard",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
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
        CommandCodeBlock(
            command = ADB_COMMAND,
            onCopy = {
                clipboard?.setPrimaryClip(ClipData.newPlainText("command", ADB_COMMAND))
                onCopied()
            }
        )
        CommandCodeBlock(
            command = SHIZUKU_COMMAND,
            onCopy = {
                clipboard?.setPrimaryClip(ClipData.newPlainText("command", SHIZUKU_COMMAND))
                onCopied()
            }
        )
    }
}

@Composable
private fun CommandCodeBlock(
    command: String,
    onCopy: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                command,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onCopy) {
                Icon(
                    imageVector = Icons.Outlined.ContentCopy,
                    contentDescription = "Copy command",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun TrustedPeerRow(
    peer: TrustedPeer,
    onUnpairClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                peer.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "${peer.os.wire} · ${peer.deviceId.take(8)} · ${peer.certificateSha256.take(12)}…",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        TextButton(
            onClick = onUnpairClick,
            colors = ButtonDefaults.textButtonColors(
                contentColor = MaterialTheme.colorScheme.error
            )
        ) {
            Text("Unpair", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun RelayUrlEditor(
    savedUrl: String,
    onSave: (String) -> Unit
) {
    var text by remember(savedUrl) { mutableStateOf(savedUrl) }
    val valid = text.isBlank() || isValidRelayUrl(text)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "Relay server URL",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            singleLine = true,
            shape = MaterialTheme.shapes.medium,
            colors = airBridgeFieldColors(),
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
            InlinePillButton(
                text = "Save",
                onClick = { onSave(text.trim()) },
                emphasized = true,
                enabled = valid && text.trim() != savedUrl
            )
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
    Manifest.permission.READ_CALL_LOG,
    Manifest.permission.READ_CONTACTS
)

private val BLUETOOTH_PERMISSIONS = arrayOf(
    Manifest.permission.BLUETOOTH_SCAN,
    Manifest.permission.BLUETOOTH_CONNECT
)

private const val ADB_COMMAND =
    "adb shell appops set dev.airbridge.app READ_CLIPBOARD allow"

private const val SHIZUKU_COMMAND =
    "appops set dev.airbridge.app READ_CLIPBOARD allow"
