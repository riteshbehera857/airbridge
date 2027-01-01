package dev.airbridge.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ConnectionState
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.util.Haptics
import dev.airbridge.core.FsEntry
import java.util.Locale

@Composable
fun MacStorageScreen(
    container: AppContainer,
    modifier: Modifier = Modifier,
    onShowMessage: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val connection by container.state.connection.collectAsStateWithLifecycle()
    val storage by container.state.macStorage.collectAsStateWithLifecycle()
    val isConnected = connection is ConnectionState.Connected
    val canMutate = isConnected && storage.writable && storage.currentPath.isNotEmpty()

    var filterQuery by rememberSaveable(storage.currentPath) { mutableStateOf("") }
    var showNewFolderDialog by remember { mutableStateOf(false) }

    val uploadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty() && storage.currentPath.isNotEmpty()) {
            container.submit(ServiceCommand.UploadFilesToMacPath(uris, storage.currentPath))
            onShowMessage(
                if (uris.size == 1) "Uploading to Mac…" else "Uploading ${uris.size} files to Mac…"
            )
        }
    }

    LaunchedEffect(isConnected) {
        if (isConnected && storage.currentPath.isEmpty() && storage.entries.isEmpty() && !storage.loading) {
            container.submit(ServiceCommand.BrowseMacDirectory(path = null))
        }
    }

    BackHandler(enabled = storage.currentPath.isNotEmpty()) {
        Haptics.tick(context)
        val parent = storage.currentPath.substringBeforeLast('/', "").ifEmpty { null }
        container.submit(ServiceCommand.BrowseMacDirectory(path = parent))
    }

    val filteredEntries = remember(storage.entries, filterQuery) {
        val needle = filterQuery.trim().lowercase(Locale.ROOT)
        val base = if (needle.isEmpty()) {
            storage.entries
        } else {
            storage.entries.filter { it.name.lowercase(Locale.ROOT).contains(needle) }
        }
        base.sortedWith(
            compareByDescending<FsEntry> { it.isDirectory }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
            .padding(top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Mac Files",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                ConnectionPill(connection = connection)
            }
            IconButton(
                onClick = {
                    Haptics.confirm(context)
                    uploadPicker.launch(arrayOf("*/*"))
                },
                enabled = canMutate
            ) {
                Icon(
                    imageVector = Icons.Outlined.UploadFile,
                    contentDescription = "Upload here"
                )
            }
            IconButton(
                onClick = {
                    Haptics.tick(context)
                    showNewFolderDialog = true
                },
                enabled = canMutate
            ) {
                Icon(
                    imageVector = Icons.Outlined.CreateNewFolder,
                    contentDescription = "New folder"
                )
            }
            IconButton(
                onClick = {
                    Haptics.tick(context)
                    container.submit(
                        ServiceCommand.BrowseMacDirectory(
                            path = storage.currentPath.ifEmpty { null }
                        )
                    )
                },
                enabled = isConnected && !storage.loading
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = "Refresh"
                )
            }
        }

        // Info banner
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "Also available in Android's Files app as AirBridge Mac",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Breadcrumbs
        BreadcrumbBar(
            currentPath = storage.currentPath,
            enabled = isConnected,
            onNavigate = { targetPath ->
                Haptics.tick(context)
                container.submit(ServiceCommand.BrowseMacDirectory(path = targetPath))
            }
        )

        // Quick filter
        if (storage.entries.isNotEmpty() || filterQuery.isNotEmpty()) {
            OutlinedTextField(
                value = filterQuery,
                onValueChange = { filterQuery = it },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = airBridgeFieldColors(),
                placeholder = {
                    Text(
                        "Filter this folder…",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                trailingIcon = if (filterQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { filterQuery = "" }) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Clear filter",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Error banner
        val error = storage.error
        if (error != null && isConnected) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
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
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            container.submit(
                                ServiceCommand.BrowseMacDirectory(
                                    path = storage.currentPath.ifEmpty { null }
                                )
                            )
                        }
                    ) {
                        Text("Retry", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }

        // Body
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                !isConnected -> StorageStateCard(
                    title = "Mac is offline",
                    body = "Connect to your paired Mac on Wi-Fi or Relay to browse, open, and upload files.",
                    actionLabel = "Check connection",
                    onAction = { container.submit(ServiceCommand.CheckLanNow) }
                )

                storage.loading && storage.entries.isEmpty() -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Loading folder…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                filteredEntries.isEmpty() && error == null -> StorageStateCard(
                    title = if (filterQuery.isNotBlank()) "No matching items" else "This folder is empty",
                    body = when {
                        filterQuery.isNotBlank() -> "Try a different filter term."
                        storage.currentPath.isEmpty() ->
                            "No shared Mac folders are available. Enable storage access in AirBridge on your Mac."
                        storage.writable -> "Use Upload or New folder above to add files here."
                        else -> "There are no files in this folder."
                    },
                    actionLabel = if (filterQuery.isNotBlank()) "Clear filter" else null,
                    onAction = if (filterQuery.isNotBlank()) ({ filterQuery = "" }) else null
                )

                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    item(key = "__top__") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Column {
                                filteredEntries.forEachIndexed { index, entry ->
                                    StorageEntryRow(
                                        entry = entry,
                                        downloading = storage.activeDownloadPath == entry.path,
                                        onOpen = {
                                            if (entry.isDirectory) {
                                                Haptics.tick(context)
                                                container.submit(
                                                    ServiceCommand.BrowseMacDirectory(path = entry.path)
                                                )
                                            } else {
                                                Haptics.confirm(context)
                                                container.submit(
                                                    ServiceCommand.DownloadMacFile(
                                                        path = entry.path,
                                                        name = entry.name,
                                                        openAfterDownload = true
                                                    )
                                                )
                                                onShowMessage("Downloading ${entry.name}…")
                                            }
                                        },
                                        onDownload = {
                                            Haptics.confirm(context)
                                            container.submit(
                                                ServiceCommand.DownloadMacFile(
                                                    path = entry.path,
                                                    name = entry.name,
                                                    openAfterDownload = false
                                                )
                                            )
                                            onShowMessage("Saving ${entry.name} to Downloads…")
                                        }
                                    )
                                    if (index < filteredEntries.lastIndex) {
                                        GroupDivider(inset = 52.dp)
                                    }
                                }
                            }
                        }
                    }
                    if (storage.loading) {
                        item(key = "__loading__") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(
                                    10.dp,
                                    Alignment.CenterHorizontally
                                ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Refreshing…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNewFolderDialog) {
        NewFolderDialog(
            onDismiss = { showNewFolderDialog = false },
            onCreate = { folderName ->
                showNewFolderDialog = false
                container.submit(
                    ServiceCommand.CreateMacFolder(
                        parentPath = storage.currentPath,
                        name = folderName
                    )
                )
            }
        )
    }
}

@Composable
private fun ConnectionPill(connection: ConnectionState) {
    val connected = connection is ConnectionState.Connected
    val label = when (connection) {
        is ConnectionState.Connected -> "${connection.peerName} · ${connection.transport.label}"
        ConnectionState.Searching -> "Searching…"
        ConnectionState.Stopped -> "Offline"
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        StatusDot(
            filled = connected,
            color = if (connected) {
                AirBridgeTheme.colors.live
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            size = 7.dp
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun BreadcrumbBar(
    currentPath: String,
    enabled: Boolean,
    onNavigate: (String?) -> Unit
) {
    val scrollState = rememberScrollState()
    val segments = remember(currentPath) {
        currentPath.split('/').filter { it.isNotEmpty() }
    }

    LaunchedEffect(currentPath) {
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(scrollState),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        BreadcrumbChip(
            label = "Mac",
            isCurrent = segments.isEmpty(),
            enabled = enabled && segments.isNotEmpty(),
            onClick = { onNavigate(null) }
        )
        segments.forEachIndexed { index, segment ->
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            val pathAtIndex = segments.take(index + 1).joinToString("/")
            val isCurrent = index == segments.lastIndex
            BreadcrumbChip(
                label = segment,
                isCurrent = isCurrent,
                enabled = enabled && !isCurrent,
                onClick = { onNavigate(pathAtIndex) }
            )
        }
    }
}

@Composable
private fun BreadcrumbChip(
    label: String,
    isCurrent: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = if (isCurrent) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier
            .clip(MaterialTheme.shapes.extraSmall)
            .clickable(enabled = enabled, onClick = onClick, role = Role.Button)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (isCurrent) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun StorageEntryRow(
    entry: FsEntry,
    downloading: Boolean,
    onOpen: () -> Unit,
    onDownload: () -> Unit
) {
    val metadata = if (entry.isDirectory) {
        val count = entry.childCount
        when {
            count == null -> "Folder"
            count == 1L -> "1 item"
            else -> "$count items"
        }
    } else {
        "${formatStorageBytes(entry.size)} · ${formatStorageRelativeTime(entry.modifiedAt)}"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen, role = Role.Button)
            .heightIn(min = 60.dp)
            .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(
            imageVector = storageEntryIcon(entry),
            contentDescription = null,
            tint = if (entry.isDirectory) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(22.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = metadata,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        when {
            downloading -> Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp)
                )
            }

            entry.isDirectory -> Box(
                modifier = Modifier.size(40.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }

            else -> IconButton(onClick = onDownload) {
                Icon(
                    imageVector = Icons.Outlined.Download,
                    contentDescription = "Download ${entry.name}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun StorageStateCard(
    title: String,
    body: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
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
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(6.dp))
                InlinePillButton(text = actionLabel, onClick = onAction)
            }
        }
    }
}

@Composable
private fun NewFolderDialog(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    val trimmed = name.trim()
    val valid = trimmed.isNotEmpty() && !trimmed.contains('/') && !trimmed.contains('\\')

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New folder") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = airBridgeFieldColors(),
                placeholder = { Text("Folder name") },
                isError = trimmed.isNotEmpty() && !valid,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { onCreate(trimmed) },
                enabled = valid,
                shape = InlinePillShape
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun storageEntryIcon(entry: FsEntry): ImageVector {
    if (entry.isDirectory) return Icons.Outlined.Folder
    val mime = entry.mime?.lowercase(Locale.ROOT).orEmpty()
    val extension = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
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

private fun formatStorageBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1024L -> "$safe B"
        safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
    }
}

private fun formatStorageRelativeTime(timestampMillis: Long): String {
    val diffSeconds = ((System.currentTimeMillis() - timestampMillis) / 1000L).coerceAtLeast(0L)
    return when {
        diffSeconds < 5L -> "Just now"
        diffSeconds < 60L -> "${diffSeconds}s ago"
        diffSeconds < 3600L -> "${diffSeconds / 60L}m ago"
        diffSeconds < 86_400L -> "${diffSeconds / 3600L}h ago"
        else -> "${diffSeconds / 86_400L}d ago"
    }
}
