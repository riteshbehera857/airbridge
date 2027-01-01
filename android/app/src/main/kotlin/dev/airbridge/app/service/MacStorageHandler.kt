package dev.airbridge.app.service

import dev.airbridge.app.AirBridgeState
import dev.airbridge.app.MacStorageState
import dev.airbridge.app.TransferDirection
import dev.airbridge.app.TransferItem
import dev.airbridge.app.TransferState
import dev.airbridge.app.storage.MacStorageBridge
import dev.airbridge.core.AcceptedFile
import dev.airbridge.core.ControlEnvelope
import dev.airbridge.core.FileAcceptPayload
import dev.airbridge.core.FileCompletePayload
import dev.airbridge.core.FileOfferPayload
import dev.airbridge.core.FileTransferService
import dev.airbridge.core.FsListRequestPayload
import dev.airbridge.core.FsListResponsePayload
import dev.airbridge.core.FsMkdirRequestPayload
import dev.airbridge.core.FsOpResponsePayload
import dev.airbridge.core.FsReadRequestPayload
import dev.airbridge.core.PacketPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates `fs_*` directory listing, file read/mkdir request correlation, incoming
 * storage fetch handling, and [MacStorageBridge] callbacks for [AirBridgeService].
 */
internal class MacStorageHandler(
    private val scope: CoroutineScope,
    private val state: AirBridgeState,
    private val storageBridge: MacStorageBridge,
    private val hasAnyLink: () -> Boolean,
    private val deliverEnvelope: suspend (ControlEnvelope) -> Boolean,
    private val hasPendingOffer: (transferId: String) -> Boolean,
    private val onResetIncomingOfferState: (offer: FileOfferPayload) -> Unit,
    private val onCleanupCompletedFetch: (transferId: String) -> Unit,
    private val isRelayOffer: (transferId: String) -> Boolean,
    private val partialOffset: (
        transferId: String,
        transferUuid: UUID?,
        fileId: String,
        fileUuid: UUID?,
        fileSize: Long,
        isRelay: Boolean
    ) -> Long,
    private val issueTransferToken: (transferId: String, fileId: String) -> String,
    private val sendFileResponse: suspend (PacketPayload, String) -> Unit,
    private val acceptFileOffer: suspend (String) -> Unit,
    private val sendCompletePayload: suspend (FileCompletePayload, overRelay: Boolean) -> Unit,
    private val yieldRelayIfIdle: () -> Unit
) {
    private val cacheStorageFetchTransfers = ConcurrentHashMap.newKeySet<String>()
    private val explicitStorageDownloads = ConcurrentHashMap<String, Boolean>()
    private val explicitStorageDownloadPaths = ConcurrentHashMap<String, String>()
    private val explicitStorageDownloadRequestIds = ConcurrentHashMap<String, String>()
    @Volatile
    private var activeBrowseRequestId: String? = null
    private val activeMkdirRequests = ConcurrentHashMap<String, String>()

    fun isCacheFetch(transferId: String): Boolean = transferId in cacheStorageFetchTransfers

    fun removeCacheFetch(transferId: String): Boolean =
        cacheStorageFetchTransfers.remove(transferId)

    fun failCacheFetchOnCancel(transferId: String) {
        if (cacheStorageFetchTransfers.remove(transferId) ||
            storageBridge.hasFetchWaiter(transferId)
        ) {
            storageBridge.failFetchWaiter(transferId, CancellationException("Cancelled"))
        }
    }

    fun failFetchWaiter(transferId: String, error: Throwable) {
        storageBridge.failFetchWaiter(transferId, error)
    }

    fun invalidateDirectory(path: String) {
        storageBridge.invalidateDirectory(path)
    }

    /**
     * Clears explicit download tracking for a completed incoming file and returns whether
     * the exported file should be opened immediately.
     */
    fun finishExplicitDownload(transferId: String): Boolean {
        val openAfter = explicitStorageDownloads.remove(transferId)
        val downloadedPath = explicitStorageDownloadPaths.remove(transferId)
        if (downloadedPath != null) {
            state.updateMacStorage { current ->
                if (current.activeDownloadPath == downloadedPath) {
                    current.copy(activeDownloadPath = null)
                } else {
                    current
                }
            }
        }
        return openAfter == true
    }

    fun clearExplicitDownloadState(transferId: String) {
        explicitStorageDownloads.remove(transferId)
        val path = explicitStorageDownloadPaths.remove(transferId) ?: return
        explicitStorageDownloadRequestIds.entries.removeAll { it.value == transferId }
        state.updateMacStorage { current ->
            if (current.activeDownloadPath == path) current.copy(activeDownloadPath = null) else current
        }
    }

    /**
     * Delivers outgoing `fs_*` payloads initiated by [MacStorageBridge], synthesizing a
     * local error response when no link is available. Returns true if handled.
     */
    suspend fun handleOutgoingFsRequest(payload: PacketPayload): Boolean = when (payload) {
        is FsListRequestPayload -> {
            if (!deliverEnvelope(ControlEnvelope.create(payload))) {
                handleFsListResponse(
                    FsListResponsePayload(
                        requestId = payload.requestId,
                        path = payload.path.orEmpty(),
                        entries = emptyList(),
                        writable = false,
                        error = "Connect to your Mac first"
                    )
                )
            }
            true
        }

        is FsReadRequestPayload -> {
            if (!deliverEnvelope(ControlEnvelope.create(payload))) {
                handleFsOpResponse(
                    FsOpResponsePayload(
                        requestId = payload.requestId,
                        ok = false,
                        error = "Connect to your Mac first"
                    )
                )
            }
            true
        }

        is FsMkdirRequestPayload -> {
            if (!deliverEnvelope(ControlEnvelope.create(payload))) {
                handleFsOpResponse(
                    FsOpResponsePayload(
                        requestId = payload.requestId,
                        ok = false,
                        error = "Connect to your Mac first"
                    )
                )
            }
            true
        }

        else -> false
    }

    suspend fun handleStorageFetchOffer(offer: FileOfferPayload) {
        onResetIncomingOfferState(offer)

        if (storageBridge.hasFetchWaiter(offer.transferId)) {
            cacheStorageFetchTransfers.add(offer.transferId)
            val isRelay = isRelayOffer(offer.transferId)
            val transferUuid = runCatching { UUID.fromString(offer.transferId) }.getOrNull()
            val accepted = offer.files.map { file ->
                val fileUuid = runCatching { UUID.fromString(file.fileId) }.getOrNull()
                val offset = partialOffset(
                    offer.transferId,
                    transferUuid,
                    file.fileId,
                    fileUuid,
                    file.size,
                    isRelay
                )
                AcceptedFile(
                    fileId = file.fileId,
                    transferToken = issueTransferToken(offer.transferId, file.fileId),
                    resumeOffset = offset.takeIf { it > 0L }
                )
            }
            sendFileResponse(FileAcceptPayload(offer.transferId, accepted), offer.transferId)
            return
        }

        val title = if (offer.files.size == 1) {
            offer.files.first().name
        } else {
            "${offer.files.size} files"
        }
        val totalBytes = offer.files.sumOf { it.size }
        state.upsertTransfer(
            TransferItem(
                id = offer.transferId,
                direction = TransferDirection.INCOMING,
                title = title,
                state = TransferState.OFFERED,
                filesTotal = offer.files.size,
                totalBytes = totalBytes
            )
        )
        acceptFileOffer(offer.transferId)
    }

    suspend fun completeIncomingStorageFetch(
        transferId: String,
        fileId: String,
        source: File,
        sha256: String,
        overRelay: Boolean
    ) {
        val waiter = storageBridge.fetchWaiter(transferId)
        val computedHash = sha256.ifEmpty { FileTransferService.hashFile(source.toPath()) }
        val cachedFile = if (waiter != null) {
            storageBridge.storeInCache(
                path = waiter.path,
                size = waiter.expectedSize ?: source.length(),
                modifiedAt = waiter.expectedModifiedAt,
                source = source
            )
        } else {
            source
        }

        val completePayload = FileCompletePayload(
            transferId = transferId,
            fileId = fileId,
            ok = true,
            sha256 = computedHash
        )
        sendCompletePayload(completePayload, overRelay)

        cacheStorageFetchTransfers.remove(transferId)
        onCleanupCompletedFetch(transferId)

        if (waiter != null) {
            storageBridge.completeFetchWaiter(transferId, cachedFile)
        } else {
            runCatching { source.delete() }
        }
        if (overRelay) yieldRelayIfIdle()
    }

    suspend fun browseMacDirectory(path: String?, includeHidden: Boolean = false) {
        val targetPath = path.orEmpty()
        if (!hasAnyLink()) {
            state.setMacStorage(
                MacStorageState(
                    currentPath = targetPath,
                    error = "Connect to your Mac to browse files"
                )
            )
            return
        }
        val requestId = UUID.randomUUID().toString()
        activeBrowseRequestId = requestId
        state.updateMacStorage { current ->
            current.copy(
                currentPath = targetPath,
                loading = true,
                error = null
            )
        }
        val sent = deliverEnvelope(
            ControlEnvelope.create(
                FsListRequestPayload(
                    requestId = requestId,
                    path = path?.takeIf { it.isNotEmpty() },
                    includeHidden = if (includeHidden) true else null
                )
            )
        )
        if (!sent) {
            if (activeBrowseRequestId == requestId) {
                state.updateMacStorage { current ->
                    current.copy(loading = false, error = "Couldn't reach your Mac")
                }
            }
            return
        }
        scope.launch {
            delay(AirBridgeService.SEARCH_TIMEOUT_MILLIS)
            if (activeBrowseRequestId == requestId && state.macStorage.value.loading) {
                state.updateMacStorage { current ->
                    current.copy(loading = false, error = "Your Mac didn't respond")
                }
            }
        }
    }

    suspend fun downloadMacFile(
        path: String,
        name: String,
        openAfterDownload: Boolean
    ) {
        if (!hasAnyLink()) {
            state.setError("Connect to your Mac first")
            return
        }
        val requestId = UUID.randomUUID().toString()
        val transferId = UUID.randomUUID().toString()
        explicitStorageDownloads[transferId] = openAfterDownload
        explicitStorageDownloadPaths[transferId] = path
        explicitStorageDownloadRequestIds[requestId] = transferId
        state.updateMacStorage { it.copy(activeDownloadPath = path, error = null) }
        val sent = deliverEnvelope(
            ControlEnvelope.create(
                FsReadRequestPayload(
                    requestId = requestId,
                    path = path,
                    transferId = transferId
                )
            )
        )
        if (!sent) {
            explicitStorageDownloadRequestIds.remove(requestId)
            clearExplicitDownloadState(transferId)
            state.setError("Couldn't reach your Mac")
        } else {
            scope.launch {
                delay(AirBridgeService.FETCH_WATCHDOG_MILLIS)
                if (explicitStorageDownloadRequestIds.remove(requestId) != null &&
                    !hasPendingOffer(transferId) &&
                    state.macStorage.value.activeDownloadPath == path
                ) {
                    clearExplicitDownloadState(transferId)
                    state.setError("Your Mac didn't start sending $name")
                }
            }
        }
    }

    suspend fun createMacFolder(parentPath: String, name: String) {
        if (!hasAnyLink()) {
            state.setError("Connect to your Mac first")
            return
        }
        val safeName = name.trim()
        if (safeName.isEmpty()) return
        val requestId = UUID.randomUUID().toString()
        activeMkdirRequests[requestId] = parentPath
        val sent = deliverEnvelope(
            ControlEnvelope.create(
                FsMkdirRequestPayload(
                    requestId = requestId,
                    parentPath = parentPath,
                    name = safeName
                )
            )
        )
        if (!sent) {
            activeMkdirRequests.remove(requestId)
            state.setError("Couldn't reach your Mac")
        }
    }

    fun handleFsListResponse(payload: FsListResponsePayload) {
        storageBridge.onListResponse(payload)
        if (payload.requestId == activeBrowseRequestId) {
            state.updateMacStorage { current ->
                current.copy(
                    currentPath = payload.path,
                    entries = payload.entries,
                    writable = payload.writable,
                    loading = false,
                    error = payload.error
                )
            }
        }
    }

    fun handleFsOpResponse(payload: FsOpResponsePayload) {
        storageBridge.onOpResponse(payload)
        if (!payload.ok) {
            val failedTransferId = explicitStorageDownloadRequestIds.remove(payload.requestId)
            if (failedTransferId != null) {
                clearExplicitDownloadState(failedTransferId)
                state.setError(payload.error ?: "Couldn't download file from Mac")
            }
        }
        val mkdirParent = activeMkdirRequests.remove(payload.requestId)
        if (mkdirParent != null) {
            if (payload.ok) {
                storageBridge.invalidateDirectory(mkdirParent)
                if (state.macStorage.value.currentPath == mkdirParent) {
                    scope.launch { browseMacDirectory(mkdirParent) }
                }
            } else {
                state.setError(payload.error ?: "Couldn't create folder on Mac")
            }
        }
    }
}
