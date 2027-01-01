package dev.airbridge.app

import dev.airbridge.core.BatteryStatus
import dev.airbridge.core.FsEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

/** A Mac seen on the local network through mDNS. TXT data is untrusted UI hint material. */
data class DiscoveredDevice(
    val deviceId: String,
    val name: String,
    val host: String,
    val port: Int,
    val fingerprintPrefix: String
)

/** Which link currently carries control and continuity traffic (in Auto: LAN, then relay, then Bluetooth). */
enum class ActiveTransport(val label: String) {
    LAN("LAN"),
    RELAY("Relay"),
    BLUETOOTH("Bluetooth")
}

/** User-selected transport routing mode. */
enum class TransportMode(val wire: String, val label: String) {
    AUTO("auto", "Auto"),
    LAN("lan", "LAN"),
    RELAY("relay", "Relay"),
    BLUETOOTH("bluetooth", "BLE");

    companion object {
        fun fromWire(value: String?): TransportMode =
            entries.firstOrNull { it.wire == value } ?: AUTO
    }
}

sealed interface ConnectionState {
    data object Stopped : ConnectionState
    data object Searching : ConnectionState
    data class Connected(
        val peerName: String,
        val peerDeviceId: String,
        val transport: ActiveTransport = ActiveTransport.LAN
    ) : ConnectionState
}

sealed interface PairingState {
    data object Idle : PairingState
    data object InProgress : PairingState
    data class WaitingForApproval(val hostName: String) : PairingState
    data class Succeeded(val peerName: String) : PairingState
    data class Failed(val message: String) : PairingState
}

enum class TransferDirection { INCOMING, OUTGOING }

enum class TransferState { OFFERED, WAITING, TRANSFERRING, COMPLETED, FAILED, CANCELLED }

enum class ClipboardEntryKind { TEXT, OTP, IMAGE }

data class ClipboardHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val kind: ClipboardEntryKind,
    val direction: TransferDirection,
    val text: String? = null,
    val imagePath: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val expiresAt: Long? = null,
    val pinned: Boolean = false
) {
    fun isExpired(now: Long = System.currentTimeMillis()): Boolean =
        expiresAt != null && now >= expiresAt
}

data class TransferItem(
    val id: String,
    val direction: TransferDirection,
    val title: String,
    val state: TransferState,
    val filesDone: Int = 0,
    val filesTotal: Int = 1,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val bytesPerSecond: Long = 0L,
    val openedUri: String? = null,
    val mimeType: String? = null,
    val detail: String? = null,
    val updatedAt: Long = System.currentTimeMillis()
)

data class PeerStatus(
    val battery: BatteryStatus? = null,
    val clipboardSync: Boolean = false,
    val notificationSync: Boolean = false
)

data class MacFileSearchState(
    val query: String = "",
    val requestId: String? = null,
    val searching: Boolean = false,
    val results: List<dev.airbridge.core.FileSearchResult> = emptyList(),
    val error: String? = null,
    val hasSearched: Boolean = false,
    val requestedResultIds: Set<String> = emptySet(),
    val awaitingApprovalResultIds: Set<String> = emptySet(),
    val declinedResultIds: Set<String> = emptySet()
)

data class MacStorageState(
    val currentPath: String = "",
    val entries: List<FsEntry> = emptyList(),
    val writable: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val activeDownloadPath: String? = null
)

data class RemoteFeedback(
    val requestId: String,
    val label: String,
    val status: dev.airbridge.core.RemoteResultStatus,
    val output: String? = null,
    val exitCode: Int? = null,
    val timestamp: Long = System.currentTimeMillis()
)

data class MacRemoteState(
    val capabilities: dev.airbridge.core.RemoteCapabilitiesPayload? = null,
    val pendingLabels: Map<String, String> = emptyMap(),
    val awaitingApprovalIds: Set<String> = emptySet(),
    val lastFeedback: RemoteFeedback? = null
)

/**
 * Single source of truth shared by the UI, the foreground service and the relay bridges.
 * Everything is exposed as a [StateFlow] so Compose and the service observe the same values.
 */
class AirBridgeState {
    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Stopped)
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredDevice>> = _discoveredDevices.asStateFlow()

    private val _trustedPeers = MutableStateFlow<List<dev.airbridge.core.TrustedPeer>>(emptyList())
    val trustedPeers: StateFlow<List<dev.airbridge.core.TrustedPeer>> =
        _trustedPeers.asStateFlow()

    private val _transfers = MutableStateFlow<List<TransferItem>>(emptyList())
    val transfers: StateFlow<List<TransferItem>> = _transfers.asStateFlow()

    private val _clipboardHistory = MutableStateFlow<List<ClipboardHistoryEntry>>(emptyList())
    val clipboardHistory: StateFlow<List<ClipboardHistoryEntry>> = _clipboardHistory.asStateFlow()

    private val _pairing = MutableStateFlow<PairingState>(PairingState.Idle)
    val pairing: StateFlow<PairingState> = _pairing.asStateFlow()

    private val _peerStatus = MutableStateFlow(PeerStatus())
    val peerStatus: StateFlow<PeerStatus> = _peerStatus.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _identityProblem = MutableStateFlow<String?>(null)

    /** Why AirBridge is offline and what to do, when its stored identity could not be loaded. */
    val identityProblem: StateFlow<String?> = _identityProblem.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _ringing = MutableStateFlow(false)
    val ringing: StateFlow<Boolean> = _ringing.asStateFlow()

    private val _macFileSearch = MutableStateFlow(MacFileSearchState())
    val macFileSearch: StateFlow<MacFileSearchState> = _macFileSearch.asStateFlow()

    private val _macStorage = MutableStateFlow(MacStorageState())
    val macStorage: StateFlow<MacStorageState> = _macStorage.asStateFlow()

    private val _macRemote = MutableStateFlow(MacRemoteState())
    val macRemote: StateFlow<MacRemoteState> = _macRemote.asStateFlow()

    fun setConnected(
        peerName: String,
        peerDeviceId: String,
        transport: ActiveTransport = ActiveTransport.LAN
    ) {
        val previous = _connection.value
        val next = ConnectionState.Connected(peerName, peerDeviceId, transport)
        if (previous == next) return
        // A switch between links invalidates the peer status gathered on the old one.
        if (previous is ConnectionState.Connected && previous.transport != transport) {
            _peerStatus.value = PeerStatus()
        }
        _connection.value = next
    }

    fun setDisconnected() {
        _connection.value = if (_serviceRunning.value) {
            ConnectionState.Searching
        } else {
            ConnectionState.Stopped
        }
        _peerStatus.value = PeerStatus()
        _macRemote.update { current ->
            current.copy(
                capabilities = null,
                pendingLabels = emptyMap(),
                awaitingApprovalIds = emptySet()
            )
        }
    }

    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
        if (!running) _connection.value = ConnectionState.Stopped
    }

    fun setSearching() {
        _connection.value = ConnectionState.Searching
    }

    fun upsertDiscovered(device: DiscoveredDevice) {
        _discoveredDevices.update { list ->
            (list.filterNot { it.deviceId == device.deviceId } + device)
                .sortedBy { it.name.lowercase() }
        }
    }

    fun removeDiscovered(deviceId: String) {
        _discoveredDevices.update { list -> list.filterNot { it.deviceId == deviceId } }
    }

    fun setTrustedPeers(peers: List<dev.airbridge.core.TrustedPeer>) {
        _trustedPeers.value = peers.sortedBy { it.name.lowercase() }
    }

    fun upsertTransfer(item: TransferItem) {
        _transfers.update { list ->
            val without = list.filterNot { it.id == item.id }
            (listOf(item) + without).take(20)
        }
    }

    fun updateTransfer(id: String, mutate: (TransferItem) -> TransferItem) {
        _transfers.update { list ->
            list.map { if (it.id == id) mutate(it).copy(updatedAt = System.currentTimeMillis()) else it }
        }
    }

    fun failActiveIncoming(message: String) {
        _transfers.update { list ->
            val index = list.indexOfFirst {
                it.direction == TransferDirection.INCOMING &&
                    (it.state == TransferState.WAITING || it.state == TransferState.TRANSFERRING)
            }
            if (index < 0) list else list.toMutableList().also {
                it[index] = it[index].copy(state = TransferState.FAILED, detail = message)
            }
        }
    }

    fun setPairing(state: PairingState) {
        _pairing.value = state
    }

    fun setPeerStatus(status: PeerStatus) {
        _peerStatus.value = status
    }

    fun setError(message: String?) {
        _lastError.value = message
    }

    fun setIdentityProblem(message: String) {
        _identityProblem.value = message
    }

    fun setRinging(active: Boolean) {
        _ringing.value = active
    }

    fun setMacFileSearch(state: MacFileSearchState) {
        _macFileSearch.value = state
    }

    fun updateMacFileSearch(mutate: (MacFileSearchState) -> MacFileSearchState) {
        _macFileSearch.update(mutate)
    }

    fun clearMacFileSearch() {
        _macFileSearch.value = MacFileSearchState()
    }

    fun setMacStorage(state: MacStorageState) {
        _macStorage.value = state
    }

    fun updateMacStorage(mutate: (MacStorageState) -> MacStorageState) {
        _macStorage.update(mutate)
    }

    fun setMacRemoteCapabilities(capabilities: dev.airbridge.core.RemoteCapabilitiesPayload?) {
        _macRemote.update { current -> current.copy(capabilities = capabilities) }
    }

    fun updateMacRemote(mutate: (MacRemoteState) -> MacRemoteState) {
        _macRemote.update(mutate)
    }

    fun clearMacRemoteFeedback() {
        _macRemote.update { current -> current.copy(lastFeedback = null) }
    }

    fun recordClipboardEntry(entry: ClipboardHistoryEntry) {
        val now = System.currentTimeMillis()
        _clipboardHistory.update { list ->
            val pruned = list.filterNot { it.isExpired(now) }.toMutableList()
            if (entry.isExpired(now)) return@update pruned
            val existingIndex = pruned.indexOfFirst { existing ->
                when (entry.kind) {
                    ClipboardEntryKind.IMAGE ->
                        existing.kind == ClipboardEntryKind.IMAGE &&
                            entry.imagePath != null &&
                            existing.imagePath == entry.imagePath

                    ClipboardEntryKind.TEXT, ClipboardEntryKind.OTP ->
                        existing.kind == entry.kind &&
                            entry.text != null &&
                            existing.text == entry.text
                }
            }
            val toInsert = if (existingIndex >= 0) {
                val existing = pruned.removeAt(existingIndex)
                entry.copy(pinned = entry.pinned || existing.pinned)
            } else {
                entry
            }
            pruned.add(0, toInsert)
            while (pruned.size > MAX_CLIPBOARD_HISTORY) {
                val oldestUnpinned = pruned.indexOfLast { !it.pinned }
                if (oldestUnpinned >= 0) {
                    pruned.removeAt(oldestUnpinned)
                } else {
                    break
                }
            }
            pruned
        }
    }

    fun togglePinClipboardEntry(id: String) {
        _clipboardHistory.update { list ->
            list.map { if (it.id == id) it.copy(pinned = !it.pinned) else it }
        }
    }

    fun clearClipboardHistory() {
        _clipboardHistory.value = emptyList()
    }

    fun pruneExpiredClipboardEntries(now: Long = System.currentTimeMillis()) {
        _clipboardHistory.update { list ->
            val filtered = list.filterNot { it.isExpired(now) }
            if (filtered.size == list.size) list else filtered
        }
    }

    companion object {
        const val MAX_CLIPBOARD_HISTORY = 15
        const val OTP_HISTORY_TTL_MILLIS = 180_000L
    }
}
