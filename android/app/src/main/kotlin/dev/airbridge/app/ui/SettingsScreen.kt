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
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.Pin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Column(
            modifier = Modifier.padding(top = 4.dp, start = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                "Settings",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                "Permissions, sync, and paired Macs",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        ReadinessBannerCard(
            grantedCount = grantedCount,
            totalCount = totalCount
        )

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle("Permissions")
            SettingsGroup {
                PermissionRow(
                    icon = Icons.Outlined.NotificationsActive,
                    title = "Notification access",
                    description = "Mirror notifications and send quick replies.",
                    granted = notificationAccess,
                    onAction = {
                        openSettings(context, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    }
                )
                GroupDivider()
                PermissionRow(
                    icon = Icons.Outlined.Call,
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
                GroupDivider()
                PermissionRow(
                    icon = Icons.Outlined.NotificationsNone,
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
                    icon = Icons.Outlined.BatteryChargingFull,
                    title = "Battery optimization",
                    description = "Exempt AirBridge so the relay keeps running.",
                    granted = ignoringBatteryOptimizations,
                    onAction = {
                        openSettings(context, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    }
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle("Sync")
            SettingsGroup {
                ToggleSettingRow(
                    icon = Icons.Outlined.Pin,
                    title = "Auto-copy OTPs",
                    description = "Detect one-time codes in notifications and copy them.",
                    checked = autoCopyOtp,
                    onCheckedChange = preferences::setAutoCopyOtp
                )
                GroupDivider()
                ToggleSettingRow(
                    icon = Icons.Outlined.ContentPaste,
                    title = "Clipboard sync",
                    description = "Send and receive clipboard text while connected.",
                    checked = clipboardSync,
                    onCheckedChange = preferences::setClipboardSync
                )
                GroupDivider()
                ToggleSettingRow(
                    icon = Icons.Outlined.UploadFile,
                    title = "Auto-accept trusted files",
                    description = "Accept files from paired Macs without asking.",
                    checked = autoAcceptFiles,
                    onCheckedChange = preferences::setAutoAcceptTrustedFiles
                )
                GroupDivider()
                val mutedCount = mutedPackages.size
                ActionSettingRow(
                    icon = Icons.Outlined.FilterList,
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

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle("Connectivity (Off-LAN)")
            SettingsGroup {
                ToggleSettingRow(
                    icon = Icons.Outlined.Bluetooth,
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
                            icon = Icons.Outlined.Bluetooth,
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
                    icon = Icons.Outlined.CloudQueue,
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

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle("Background clipboard")
            SettingsGroup {
                BackgroundClipboardContent(
                    context = context,
                    onCopied = { onShowMessage("Command copied") }
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle("Trusted devices")
            SettingsGroup {
                if (trustedPeers.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 22.dp),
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

        Spacer(Modifier.height(16.dp))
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
            title = { Text("Unpair ${peer.name}?") },
            text = {
                Text(
                    "AirBridge will stop connecting to this Mac until you scan its pairing QR code again."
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
                    Text("Unpair")
                }
            },
            dismissButton = {
                TextButton(onClick = { peerToUnpair = null }) {
                    Text("Cancel")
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
    val containerColor = if (allGranted) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (allGranted) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
        contentColor = contentColor
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    modifier = Modifier.size(38.dp),
                    shape = CircleShape,
                    color = if (allGranted) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                    } else {
                        AirBridgeTheme.colors.warningContainer
                    },
                    contentColor = if (allGranted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        AirBridgeTheme.colors.warningContent
                    }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (allGranted) {
                                Icons.Outlined.CheckCircle
                            } else {
                                Icons.Outlined.Warning
                            },
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (allGranted) {
                            "All permissions ready"
                        } else {
                            "$grantedCount of $totalCount permissions ready"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (allGranted) {
                            "AirBridge can run reliably in the background."
                        } else {
                            "Grant the remaining permissions below for full Continuity."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (allGranted) {
                            contentColor.copy(alpha = 0.8f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
            if (!allGranted) {
                LinearProgressIndicator(
                    progress = {
                        if (totalCount > 0) grantedCount.toFloat() / totalCount else 0f
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(50)),
                    strokeCap = StrokeCap.Round,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            }
        }
    }
}

@Composable
private fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(content = content)
    }
}

@Composable
private fun GroupDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    )
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    description: String,
    granted: Boolean,
    onAction: () -> Unit
) {
    val badgeContainer = if (granted) {
        AirBridgeTheme.colors.successContainer
    } else {
        AirBridgeTheme.colors.warningContainer
    }
    val badgeContent = if (granted) {
        AirBridgeTheme.colors.successContent
    } else {
        AirBridgeTheme.colors.warningContent
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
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
                    imageVector = if (granted) Icons.Outlined.CheckCircle else icon,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
        FilledTonalButton(
            onClick = onAction,
            shape = RoundedCornerShape(50),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(
                if (granted) "Open" else "Grant",
                style = MaterialTheme.typography.labelMedium
            )
        }
    }
}

@Composable
private fun ToggleSettingRow(
    icon: ImageVector,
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
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            modifier = Modifier.size(36.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
        Switch(
            checked = checked,
            onCheckedChange = null
        )
    }
}

@Composable
private fun ActionSettingRow(
    icon: ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            modifier = Modifier.size(36.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.82f)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "App notification filter",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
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
                shape = RoundedCornerShape(14.dp),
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
                FilterChip(
                    selected = !showMutedOnly,
                    onClick = { showMutedOnly = false },
                    label = { Text("All") }
                )
                FilterChip(
                    selected = showMutedOnly,
                    onClick = { showMutedOnly = true },
                    label = { Text("Muted ($mutedCount)") }
                )
                Spacer(Modifier.weight(1f))
                if (mutedCount > 0) {
                    TextButton(onClick = onAllowAll) {
                        Text("Allow all")
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            when {
                apps == null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(28.dp))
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
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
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
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                )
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
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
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
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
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
                    imageVector = Icons.Outlined.Computer,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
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
            Text("Unpair")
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
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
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
            shape = RoundedCornerShape(14.dp),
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
            FilledTonalButton(
                enabled = valid && text.trim() != savedUrl,
                onClick = { onSave(text.trim()) },
                shape = RoundedCornerShape(50)
            ) {
                Text("Save")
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
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.padding(horizontal = 4.dp)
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
