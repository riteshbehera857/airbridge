package dev.airbridge.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.airbridge.app.ActiveTransport
import dev.airbridge.app.AirBridgeApplication
import dev.airbridge.app.AirBridgeState
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ClipboardEntryKind
import dev.airbridge.app.ClipboardHistoryEntry
import dev.airbridge.app.ConnectionState
import dev.airbridge.app.DiscoveredDevice
import dev.airbridge.app.MacFileSearchState
import dev.airbridge.app.MacStorageState
import dev.airbridge.app.RemoteFeedback
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.TransferDirection
import dev.airbridge.app.TransferItem
import dev.airbridge.app.TransferState
import dev.airbridge.app.TransportMode
import dev.airbridge.app.relay.AirBridgeNotificationListener
import dev.airbridge.app.relay.CallMonitor
import dev.airbridge.app.relay.CallerNameLookup
import dev.airbridge.app.relay.MissedCallReporter
import dev.airbridge.app.relay.PhoneRinger
import dev.airbridge.app.transport.BleCentralTransport
import dev.airbridge.app.transport.ContinuityTransport
import dev.airbridge.app.transport.RelayClientTransport
import dev.airbridge.app.transport.RelayTransportException
import dev.airbridge.app.ui.MainActivity
import dev.airbridge.app.util.Haptics
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.AcceptedFile
import dev.airbridge.core.AirBridgeDefaults
import dev.airbridge.core.BatteryStatus
import dev.airbridge.core.CallActionPayload
import dev.airbridge.core.CallDialPayload
import dev.airbridge.core.CallDialStatus
import dev.airbridge.core.CallDialStatusPayload
import dev.airbridge.core.CallStatePayload
import dev.airbridge.core.ChannelDiscriminator
import dev.airbridge.core.ClipboardSetPayload
import dev.airbridge.core.ControlEnvelope
import dev.airbridge.core.DeviceStatusPayload
import dev.airbridge.core.FileAcceptPayload
import dev.airbridge.core.FileCancelPayload
import dev.airbridge.core.FileCompletePayload
import dev.airbridge.core.FileFetchRequestPayload
import dev.airbridge.core.FileFetchStatus
import dev.airbridge.core.FileFetchStatusPayload
import dev.airbridge.core.FileOfferPayload
import dev.airbridge.core.FileRejectPayload
import dev.airbridge.core.FileRejectReason
import dev.airbridge.core.FileSearchRequestPayload
import dev.airbridge.core.FileSearchResultsPayload
import dev.airbridge.core.FileTransferException
import dev.airbridge.core.FileTransferPurpose
import dev.airbridge.core.FileTransferService
import dev.airbridge.core.FilenameSanitizer
import dev.airbridge.core.FsListRequestPayload
import dev.airbridge.core.FsListResponsePayload
import dev.airbridge.core.FsMkdirRequestPayload
import dev.airbridge.core.FsOpResponsePayload
import dev.airbridge.core.FsReadRequestPayload
import dev.airbridge.core.Hex
import dev.airbridge.core.LanAddressMatcher
import dev.airbridge.core.LanEndpointHint
import dev.airbridge.core.MissedCallPayload
import dev.airbridge.core.MissedCallsRequestPayload
import dev.airbridge.core.NotificationDismissPayload
import dev.airbridge.core.NotificationPostPayload
import dev.airbridge.core.NotificationReplyPayload
import dev.airbridge.core.OfferedFile
import dev.airbridge.core.OpenUrlPayload
import dev.airbridge.core.OtpExtractor
import dev.airbridge.core.PacketPayload
import dev.airbridge.core.PairRejectPayload
import dev.airbridge.core.PairRejectReason
import dev.airbridge.core.PairRequestPayload
import dev.airbridge.core.PeerVerification
import dev.airbridge.core.PingPayload
import dev.airbridge.core.PongPayload
import dev.airbridge.core.RelayFileChunk
import dev.airbridge.core.RelayFileReceiver
import dev.airbridge.core.RemoteActionRunPayload
import dev.airbridge.core.RemoteCapabilitiesPayload
import dev.airbridge.core.RemoteCapabilitiesRequestPayload
import dev.airbridge.core.RemoteResultPayload
import dev.airbridge.core.RemoteResultStatus
import dev.airbridge.core.RemoteSystemCommand
import dev.airbridge.core.RemoteSystemControlPayload
import dev.airbridge.core.RingAction
import dev.airbridge.core.RingDevicePayload
import dev.airbridge.core.SecureRandomHex
import dev.airbridge.core.TlsClient
import dev.airbridge.core.TlsConnection
import dev.airbridge.core.TlsServer
import dev.airbridge.core.TlsTransportException
import dev.airbridge.core.TrustedPeer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Persistent foreground relay (PROTOCOL §3): mDNS discovery, the pinned mutual-TLS
 * listener, the active control channel, clipboard/notification/call bridges and the
 * bulk-file channel.
 */
class AirBridgeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val container: AppContainer by lazy {
        (application as AirBridgeApplication).container
    }

    private val sessionLock = Any()
    private var session: ControlSession? = null
    private var connecting = false
    private var startedForeground = false

    private var server: TlsServer? = null
    @Volatile
    private var localPort: Int? = null
    private val mdnsLock = Any()
    private var mdns: MdnsDiscovery? = null
    private var callMonitor: CallMonitor? = null
    private lateinit var missedCallReporter: MissedCallReporter
    private lateinit var phoneRinger: PhoneRinger
    private val linkNotificationId = AtomicInteger(LINK_NOTIFICATION_ID_BASE)
    private val transferNotificationId = AtomicInteger(TRANSFER_NOTIFICATION_ID_BASE)
    private var batteryReceiver: BroadcastReceiver? = null
    private var connectivityManager: ConnectivityManager? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastLanIPv4s: List<String> = emptyList()
    @Volatile
    private var lastOffLanKeepalive: Long = 0L
    private var serviceJob: Job? = null
    private var commandJob: Job? = null
    private var keepaliveJob: Job? = null
    private var lanUpgradeJob: Job? = null
    private var clipboardJob: Job? = null

    // Off-LAN continuity links (PROTOCOL §15/§16), priority in Auto: LAN > Relay > Bluetooth.
    private var bleTransport: BleCentralTransport? = null
    private var relayTransport: RelayClientTransport? = null
    private var blePeer: TrustedPeer? = null
    private var relayPeer: TrustedPeer? = null
    private var relayTargetPeerId: String? = null
    private var relayTargetUrl: String? = null
    private val continuityInbox = Channel<Pair<ControlEnvelope, ContinuityTransport>>(
        Channel.UNLIMITED
    )

    private val pendingResponses = ConcurrentHashMap<String, CompletableDeferred<PacketPayload>>()
    private val fetchWatches = ConcurrentHashMap<String, FetchWatch>()
    private val fetchWatchTokenCounter = AtomicLong(0L)
    private val remoteTimeouts = ConcurrentHashMap<String, Job>()
    private val pendingOffers = ConcurrentHashMap<String, FileOfferPayload>()
    private val offerPurposes = ConcurrentHashMap<String, FileTransferPurpose>()
    private val cacheStorageFetchTransfers = ConcurrentHashMap.newKeySet<String>()
    private val explicitStorageDownloads = ConcurrentHashMap<String, Boolean>()
    private val explicitStorageDownloadPaths = ConcurrentHashMap<String, String>()
    private val explicitStorageDownloadRequestIds = ConcurrentHashMap<String, String>()
    @Volatile
    private var activeBrowseRequestId: String? = null
    private val activeMkdirRequests = ConcurrentHashMap<String, String>()
    private val outgoingFiles = ConcurrentHashMap<String, Map<String, PreparedFile>>()
    private val completedFiles = ConcurrentHashMap<String, MutableSet<String>>()
    private val clipboardCacheDir: File by lazy {
        File(cacheDir, "clipboard-cache").apply { mkdirs() }
    }
    private val connectAttempts = ConcurrentHashMap<String, Long>()
    private val seenEnvelopeIds = java.util.Collections.newSetFromMap(
        ConcurrentHashMap<String, Boolean>()
    )

    /** Relay-origin file offers, so accept/reject/complete replies go back over the relay. */
    private val relayOfferedTransfers = ConcurrentHashMap.newKeySet<String>()
    private val activeOutgoingRelayTransfers = ConcurrentHashMap.newKeySet<String>()
    private val pendingFileCompletes =
        ConcurrentHashMap<String, CompletableDeferred<FileCompletePayload>>()
    private val activeTransferJobs = ConcurrentHashMap<String, Job>()
    private val activeIncomingConnections = ConcurrentHashMap<String, TlsConnection>()
    private val cancelledTransfers: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val incomingCompletedBytes = ConcurrentHashMap<String, Long>()
    private val incomingTrackers = ConcurrentHashMap<String, TransferProgressTracker>()
    private val incomingRelayLockIds = ConcurrentHashMap.newKeySet<String>()
    private val progressNotificationIds = ConcurrentHashMap<String, Int>()
    private val progressNotificationIdCounter = AtomicInteger(PROGRESS_NOTIFICATION_ID_BASE)
    private val lastProgressNotificationNanos = ConcurrentHashMap<String, Long>()
    private val notifiedCompletedTransfers = ConcurrentHashMap.newKeySet<String>()
    private val notifiedFailedTransfers = ConcurrentHashMap.newKeySet<String>()
    private val relayBinaryInbox = Channel<ByteArray>(capacity = 8)

    /** Call states in the order Android reported them; sent one at a time. */
    private val callStateOutbox = Channel<CallStatePayload>(Channel.UNLIMITED)
    private val relayFileReceiver = RelayFileReceiver()
    private val pendingRelayPongs = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val relayWindowNonceCounter = AtomicLong(0L)
    private val outgoingDir: File by lazy {
        File(cacheDir, "outgoing")
    }

    private val transferLockMonitor = Any()
    private val transferLockRefCount = AtomicInteger(0)
    private val transferWakeLock: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirBridge:transfer")
            .apply { setReferenceCounted(false) }
    }
    private val transferWifiLock: WifiManager.WifiLock by lazy {
        val wifiMode = if (Build.VERSION.SDK_INT >= 29) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(wifiMode, "AirBridge:transfer")
            .apply { setReferenceCounted(false) }
    }

    private val lanHints = ConcurrentHashMap<String, LanEndpointHint>()
    private val lastLanUpgradeAttempt = ConcurrentHashMap<String, Long>()
    private val lanUpgradeInFlight = ConcurrentHashMap.newKeySet<String>()

    /** Notifications and clipboard text waiting for a link to the Mac (see [holdUntilLinked]). */
    private data class HeldPayload(val payload: PacketPayload, val heldAt: Long)
    private val outboxLock = Any()
    private val outbox = ArrayDeque<HeldPayload>()
    private val lastReconnectNudge = AtomicLong(0L)
    private val reconnectWakeLock: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirBridge:reconnect")
            .apply { setReferenceCounted(false) }
    }

    private data class ControlSession(
        val connection: TlsConnection,
        val peer: TrustedPeer,
        val initiatorId: UUID,
        val endpoint: Pair<String, Int>?,
        @Volatile var lastActivity: Long = System.currentTimeMillis()
    )

    private data class FetchWatch(val token: Long, val deadline: Long)

    private data class PreparedFile(
        val fileId: String,
        val name: String,
        val size: Long,
        val sha256: String,
        val file: File
    )

    private class TransferProgressTracker(
        private val totalBytes: Long,
        private val onUpdate: (bytesTransferred: Long, bytesPerSecond: Long) -> Unit
    ) {
        private val startedAtNanos = System.nanoTime()
        private var lastEmitNanos = 0L

        fun update(bytesTransferred: Long, force: Boolean = false) {
            val clamped = if (totalBytes > 0L) bytesTransferred.coerceIn(0L, totalBytes) else 0L
            val now = System.nanoTime()
            if (!force && clamped < totalBytes && now - lastEmitNanos < PROGRESS_THROTTLE_NANOS) {
                return
            }
            lastEmitNanos = now
            val elapsedNanos = (now - startedAtNanos).coerceAtLeast(1L)
            val rate = if (clamped > 0L) {
                ((clamped.toDouble() * 1_000_000_000.0) / elapsedNanos.toDouble()).toLong()
            } else {
                0L
            }
            onUpdate(clamped, rate)
        }
    }

    // MARK: Lifecycle

    override fun onCreate() {
        super.onCreate()
        pruneOutgoingCache()
        container.fileTransferService.pruneStalePartials()
        relayFileReceiver.pruneStalePartials(container.incomingDirectory.toPath())
        missedCallReporter = MissedCallReporter(this, scope) {
            container.state.missedCallsRequested.value
        }
        phoneRinger = PhoneRinger(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startedForeground) {
            startedForeground = true
            if (!startForegroundSafely()) {
                stopSelf()
                return START_NOT_STICKY
            }
            startWork()
        }
        when (intent?.action) {
            ACTION_STOP_RING -> stopRinging(notifyPeer = true)
            ACTION_CANCEL_TRANSFER -> {
                val transferId = intent.getStringExtra(EXTRA_TRANSFER_ID)
                if (!transferId.isNullOrBlank()) {
                    scope.launch { cancelTransfer(transferId, notifyPeer = true) }
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        container.state.setServiceRunning(false)
        unregisterWifiNetworkCallback()
        lanUpgradeJob?.cancel()
        lanUpgradeJob = null
        stopBle()
        stopRelay()
        scope.cancel()
        relayBinaryInbox.cancel()
        try {
            server?.close()
        } catch (_: Exception) {
            // Already closed.
        }
        server = null
        localPort = null
        synchronized(sessionLock) {
            session?.connection?.close()
            session = null
        }
        synchronized(mdnsLock) {
            mdns?.stop()
            mdns = null
        }
        callMonitor?.stop()
        remoteTimeouts.values.forEach { it.cancel() }
        remoteTimeouts.clear()
        runCatching { if (reconnectWakeLock.isHeld) reconnectWakeLock.release() }
        releaseAllTransferLocks()
        phoneRinger.stop()
        container.state.setRinging(false)
        batteryReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    // MARK: Foreground notification

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(dev.airbridge.app.R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(dev.airbridge.app.R.string.service_channel_description)
            setShowBadge(false)
        }
        val progressChannel = NotificationChannel(
            TRANSFER_PROGRESS_CHANNEL_ID,
            "Transfer progress",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Live progress for active AirBridge file transfers"
            setShowBadge(false)
        }
        val transfersChannel = NotificationChannel(
            TRANSFERS_CHANNEL_ID,
            "File transfers",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Completed and failed AirBridge file transfers"
        }
        manager.createNotificationChannel(channel)
        manager.createNotificationChannel(progressChannel)
        manager.createNotificationChannel(transfersChannel)
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val connection = container.state.connection.value
        val text = if (connection is ConnectionState.Connected) {
            getString(
                dev.airbridge.app.R.string.service_notification_text_connected,
                connection.peerName,
                connection.transport.label
            )
        } else {
            getString(dev.airbridge.app.R.string.service_notification_text)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(dev.airbridge.app.R.drawable.ic_notification)
            .setContentTitle(getString(dev.airbridge.app.R.string.service_notification_title))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    /** Keeps the ongoing notification's text in step with the link to the Mac. */
    private suspend fun connectionNotificationLoop() {
        val manager = getSystemService(NotificationManager::class.java)
        container.state.connection.collect { connection ->
            // Stopped means the service is going away along with its notification.
            if (connection != ConnectionState.Stopped) {
                manager.notify(NOTIFICATION_ID, buildNotification())
            }
        }
    }

    /**
     * Runs as `connectedDevice` only. Android 15+ limits `dataSync` services to 6 hours a day
     * and then crashes the app (ForegroundServiceDidNotStopInTimeException); the budget only
     * resets when the app is opened, so OTPs stopped reaching the Mac overnight.
     */
    private fun startForegroundSafely(): Boolean {
        val type = if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            true
        } catch (error: Exception) {
            Log.w(TAG, "could not enter the foreground", error)
            false
        }
    }

    // MARK: Work

    private fun startWork() {
        container.state.setServiceRunning(true)
        container.state.setSearching()

        serviceJob = scope.launch { runServer() }

        commandJob = scope.launch {
            for (command in container.commands) {
                try {
                    handleCommand(command)
                } catch (error: Exception) {
                    container.state.setError(error.message ?: "Command failed")
                }
            }
        }

        lastLanIPv4s = localPrivateIPv4s()
        keepaliveJob = scope.launch { keepaliveLoop() }
        lanUpgradeJob = scope.launch { lanUpgradeLoop() }
        clipboardJob = scope.launch { clipboardLoop() }
        scope.launch { continuityLoop() }
        scope.launch { connectionNotificationLoop() }
        scope.launch { relayBinaryLoop() }
        scope.launch { observeTransportPreferences() }
        registerWifiNetworkCallback()
        registerBatteryReceiver()

        scope.launch {
            val callerNames = CallerNameLookup(this@AirBridgeService)
            for (payload in callStateOutbox) {
                sendPayload(payload.copy(contact = callerNames.nameFor(payload.number)))
            }
        }
        callMonitor = CallMonitor(this, { callState, number ->
            runCatching { CallStatePayload(callState, number) }
                .getOrNull()
                ?.let { callStateOutbox.trySend(it) }
        }, { missedCallReporter.onMissedCallCandidate { sendPayload(it) } }).also { it.start() }
    }

    /** Re-evaluates the BLE/relay transports whenever a setting, mode, or peer list changes. */
    private suspend fun observeTransportPreferences() {
        combine(
            container.preferences.bleFallbackEnabled,
            container.preferences.relayEnabled,
            container.preferences.relayUrl,
            container.preferences.transportMode,
            container.state.trustedPeers
        ) { _, _, _, _, _ -> Unit }
            .collect { updateOffLanTransports() }
    }

    /** Dispatches E2EE envelopes from BLE/relay sequentially through the LAN handlers. */
    private suspend fun continuityLoop() {
        for ((envelope, transport) in continuityInbox) {
            try {
                dispatch(envelope, continuity = transport)
            } catch (_: Exception) {
                // A bad envelope must not tear down the continuity link.
            }
        }
    }

    /** Ingests relay file chunks sequentially so offsets never race. */
    private suspend fun relayBinaryLoop() {
        for (data in relayBinaryInbox) {
            try {
                handleRelayBinaryPayload(data)
            } catch (_: Exception) {
                // A bad chunk must not tear down the relay link.
            }
        }
    }

    private suspend fun runServer() {
        try {
            val localServer = bindServer()
            server = localServer
            localPort = localServer.port
            val discovery = startMdnsDiscovery(localServer.port)
            synchronized(mdnsLock) { mdns = discovery }
            scope.launch { sendLanEndpointHintToOffLanTransports() }
            acceptLoop(localServer)
        } catch (error: Exception) {
            Log.w(TAG, "service loop stopped", error)
            container.state.setError(error.message ?: "The AirBridge service stopped")
            container.state.setServiceRunning(false)
        }
    }

    private fun bindServer(): TlsServer {
        var lastError: Exception? = null
        for (candidate in intArrayOf(AirBridgeDefaults.DEFAULT_PORT, 0)) {
            try {
                return TlsServer(
                    identity = container.identity,
                    verification = PeerVerification.Pairing(expectedFingerprint = null),
                    bindHost = "0.0.0.0",
                    port = candidate
                )
            } catch (error: Exception) {
                lastError = error
                Log.w(TAG, "could not bind TLS server on port $candidate", error)
            }
        }
        throw lastError ?: IllegalStateException("could not bind TLS server")
    }

    private fun startMdnsDiscovery(port: Int): MdnsDiscovery? = try {
        val discovery = MdnsDiscovery(
            context = this,
            selfDeviceId = container.identity.deviceId.toString(),
            onServiceFound = { device ->
                container.state.upsertDiscovered(device)
                maybeConnect(device)
            },
            onServiceLost = { deviceId -> container.state.removeDiscovered(deviceId) }
        )
        discovery.register(
            serviceName = container.deviceName,
            port = port,
            txt = mapOf(
                "v" to "1",
                "id" to container.identity.deviceId.toString(),
                "name" to container.deviceName,
                "os" to "android",
                "fp" to container.identity.fingerprintPrefix
            )
        )
        discovery.discover()
        discovery
    } catch (error: Exception) {
        Log.w(TAG, "could not start mDNS discovery", error)
        null
    }

    private fun restartMdnsDiscovery() {
        val port = localPort ?: server?.port ?: return
        val previous = synchronized(mdnsLock) { mdns.also { mdns = null } }
        previous?.stop()
        val discovery = startMdnsDiscovery(port)
        synchronized(mdnsLock) { mdns = discovery }
    }

    private suspend fun acceptLoop(localServer: TlsServer) {
        while (currentCoroutineContext().isActive) {
            val connection = try {
                localServer.accept()
            } catch (error: Exception) {
                if (!currentCoroutineContext().isActive) break
                delay(250)
                continue
            }
            scope.launch { handleIncoming(connection) }
        }
    }

    // MARK: Incoming connections

    private suspend fun handleIncoming(connection: TlsConnection) {
        try {
            when (connection.receiveChannel(10_000)) {
                ChannelDiscriminator.CONTROL -> handleIncomingControl(connection)
                ChannelDiscriminator.BULK_FILE -> handleBulkFile(connection)
            }
        } catch (_: Exception) {
            connection.close()
        }
    }

    private suspend fun handleIncomingControl(connection: TlsConnection) {
        val first = try {
            connection.receiveEnvelope(15_000)
        } catch (_: Exception) {
            connection.close()
            return
        }
        if (first.payload is PairRequestPayload) {
            trySend(connection, PairRejectPayload(PairRejectReason.DECLINED))
            connection.close()
            return
        }
        if (!allowsLan()) {
            connection.close()
            return
        }
        val peer = container.trustStore.peerByCertificate(connection.peerCertificateFingerprint)
            ?: run {
                connection.close()
                return
            }
        container.trustStore.updateLastSeen(peer.deviceId, System.currentTimeMillis())
        container.refreshTrustedPeers()

        val candidate = ControlSession(
            connection = connection,
            peer = peer,
            initiatorId = runCatching { UUID.fromString(peer.deviceId) }.getOrNull()
                ?: UUID.randomUUID(),
            endpoint = endpointFor(peer.deviceId)
        )
        if (!install(candidate)) return
        try {
            dispatch(first, candidate)
        } catch (_: Exception) {
            connection.close()
            clearSession(candidate)
            return
        }
        runControlLoop(candidate)
    }

    private suspend fun handleBulkFile(connection: TlsConnection) {
        var activeTransferId: String? = null
        val job = currentCoroutineContext()[Job]
        acquireTransferLocks()
        try {
            container.trustStore.peerByCertificate(connection.peerCertificateFingerprint)
                ?: run {
                    connection.close()
                    return
                }
            val received = container.fileTransferService.receiveFile(
                connection = connection,
                preservePartialOnInterrupt = true,
                onHeader = { header ->
                    activeTransferId = header.transferId
                    if (job != null) activeTransferJobs[header.transferId] = job
                    activeIncomingConnections[header.transferId] = connection
                    if (header.transferId !in cancelledTransfers &&
                        offerPurposes[header.transferId] != FileTransferPurpose.CLIPBOARD_IMAGE &&
                        header.transferId !in cacheStorageFetchTransfers
                    ) {
                        val total = container.state.transfers.value
                            .firstOrNull { it.id == header.transferId }?.totalBytes
                            ?: pendingOffers[header.transferId]?.files?.sumOf { it.size }
                            ?: header.size
                        incomingTrackers.getOrPut(header.transferId) {
                            TransferProgressTracker(total) { bytes, rate ->
                                updateTransferProgress(header.transferId, bytes, rate)
                            }
                        }
                        container.state.updateTransfer(header.transferId) { item ->
                            if (item.state == TransferState.COMPLETED ||
                                item.state == TransferState.CANCELLED
                            ) {
                                item
                            } else {
                                item.copy(state = TransferState.TRANSFERRING)
                            }
                        }
                        container.state.transfers.value
                            .firstOrNull { it.id == header.transferId }
                            ?.let { postProgressNotification(it, force = true) }
                    }
                },
                onProgress = { written ->
                    val transferId = activeTransferId ?: return@receiveFile
                    if (transferId in cancelledTransfers) return@receiveFile
                    if (offerPurposes[transferId] == FileTransferPurpose.CLIPBOARD_IMAGE ||
                        transferId in cacheStorageFetchTransfers
                    ) {
                        return@receiveFile
                    }
                    val base = incomingCompletedBytes[transferId] ?: 0L
                    incomingTrackers[transferId]?.update(base + written)
                },
                isCancelled = {
                    val transferId = activeTransferId
                    transferId != null && transferId in cancelledTransfers
                }
            )
            connection.close()

            if (received.transferId in cancelledTransfers) {
                runCatching { Files.deleteIfExists(received.path) }
                return
            }

            if (offerPurposes[received.transferId] == FileTransferPurpose.CLIPBOARD_IMAGE) {
                completeIncomingClipboardImage(
                    transferId = received.transferId,
                    fileId = received.fileId,
                    source = received.path.toFile(),
                    sha256 = received.sha256,
                    overRelay = false
                )
                return
            }

            if (received.transferId in cacheStorageFetchTransfers) {
                completeIncomingStorageFetch(
                    transferId = received.transferId,
                    fileId = received.fileId,
                    source = received.path.toFile(),
                    sha256 = received.sha256,
                    overRelay = false
                )
                return
            }

            val source = received.path.toFile()
            val exported = FileExporter.export(this, source, source.name)
            val mimeType = FileExporter.mimeTypeFor(source.name)
            val cumulative = incomingCompletedBytes.merge(received.transferId, received.size, Long::plus)
                ?: received.size
            container.state.updateTransfer(received.transferId) { item ->
                if (item.state == TransferState.CANCELLED) {
                    item
                } else {
                    val done = item.filesDone + 1
                    val finished = done >= item.filesTotal
                    item.copy(
                        filesDone = done,
                        state = if (finished) TransferState.COMPLETED else TransferState.TRANSFERRING,
                        bytesTransferred = if (finished) {
                            item.totalBytes
                        } else {
                            maxOf(item.bytesTransferred, cumulative)
                        },
                        bytesPerSecond = if (finished) 0L else item.bytesPerSecond,
                        openedUri = exported?.toString() ?: item.openedUri,
                        mimeType = if (exported != null) mimeType else item.mimeType,
                        detail = exported?.toString() ?: source.parent
                    )
                }
            }
            if (exported != null) {
                postFileReceivedNotification(source.name, exported, mimeType)
            }
            val openAfter = explicitStorageDownloads.remove(received.transferId)
            val downloadedPath = explicitStorageDownloadPaths.remove(received.transferId)
            if (downloadedPath != null) {
                container.state.updateMacStorage { current ->
                    if (current.activeDownloadPath == downloadedPath) {
                        current.copy(activeDownloadPath = null)
                    } else {
                        current
                    }
                }
            }
            if (openAfter == true && exported != null) {
                openExportedFile(exported, mimeType)
            }
            sendPayload(
                FileCompletePayload(
                    transferId = received.transferId,
                    fileId = received.fileId,
                    ok = true,
                    sha256 = received.sha256
                )
            )
            val item = container.state.transfers.value
                .firstOrNull { it.id == received.transferId }
            if (item != null && item.filesDone >= item.filesTotal) {
                cancelProgressNotification(received.transferId)
                if (notifiedCompletedTransfers.add(received.transferId)) {
                    Haptics.success(this)
                }
                pendingOffers.remove(received.transferId)
                offerPurposes.remove(received.transferId)
                container.fileTransferService.unregisterOffer(received.transferId)
                incomingCompletedBytes.remove(received.transferId)
                incomingTrackers.remove(received.transferId)
                cancelledTransfers.remove(received.transferId)
            }
        } catch (error: Exception) {
            connection.close()
            if (error is FileTransferException.Cancelled ||
                error is CancellationException ||
                (activeTransferId != null && activeTransferId in cancelledTransfers)
            ) {
                return
            }
            val message = error.message ?: "File transfer failed"
            if (activeTransferId != null) {
                incomingCompletedBytes.remove(activeTransferId)
                incomingTrackers.remove(activeTransferId)
                cancelProgressNotification(activeTransferId)
                if (cacheStorageFetchTransfers.remove(activeTransferId)) {
                    offerPurposes.remove(activeTransferId)
                    pendingOffers.remove(activeTransferId)
                    container.fileTransferService.unregisterOffer(activeTransferId)
                    cancelledTransfers.remove(activeTransferId)
                    container.storageBridge.failFetchWaiter(activeTransferId, error)
                    return
                }
                if (offerPurposes.remove(activeTransferId) == FileTransferPurpose.CLIPBOARD_IMAGE) {
                    pendingOffers.remove(activeTransferId)
                    container.fileTransferService.unregisterOffer(activeTransferId)
                    container.state.setError(error.message ?: "Image clipboard receive failed")
                    return
                }
                clearExplicitDownloadState(activeTransferId)
                val itemTitle = container.state.transfers.value
                    .firstOrNull { it.id == activeTransferId }?.title ?: "File"
                container.state.updateTransfer(activeTransferId) { item ->
                    if (item.state == TransferState.CANCELLED || item.state == TransferState.COMPLETED) {
                        item
                    } else {
                        item.copy(state = TransferState.FAILED, bytesPerSecond = 0L, detail = message)
                    }
                }
                notifyTransferFailedOnce(activeTransferId, itemTitle, message)
            } else {
                container.state.failActiveIncoming(message)
            }
        } finally {
            if (activeTransferId != null) {
                activeIncomingConnections.remove(activeTransferId)
                activeTransferJobs.remove(activeTransferId)
            }
            releaseTransferLocks()
        }
    }

    // MARK: Session management

    private fun activeSession(): ControlSession? = synchronized(sessionLock) { session }

    private fun allowsLan(mode: TransportMode = container.preferences.transportMode.value): Boolean =
        mode == TransportMode.AUTO || mode == TransportMode.LAN

    private fun closeActiveLanSession() {
        val current = synchronized(sessionLock) {
            session.also { session = null }
        }
        current?.let { runCatching { it.connection.close() } }
    }

    private fun install(candidate: ControlSession): Boolean {
        if (!allowsLan()) {
            candidate.connection.close()
            return false
        }
        synchronized(sessionLock) {
            val existing = session
            if (existing != null && existing !== candidate) {
                if (candidate.initiatorId.toString() < existing.initiatorId.toString()) {
                    existing.connection.close()
                    session = candidate
                } else {
                    candidate.connection.close()
                    return false
                }
            } else {
                session = candidate
            }
        }
        container.state.setConnected(
            candidate.peer.name,
            candidate.peer.deviceId,
            ActiveTransport.LAN
        )
        updateOffLanTransports()
        flushOutboxSoon()
        scope.launch { sendPayload(RemoteCapabilitiesRequestPayload, candidate) }
        return true
    }

    private fun clearSession(candidate: ControlSession) {
        synchronized(sessionLock) {
            if (session === candidate) {
                session = null
            }
        }
        if (activeSession() == null) {
            refreshConnectionState()
            updateOffLanTransports()
            // A relay or Bluetooth link may already be up to take what the LAN dropped.
            flushOutboxSoon()
        }
    }

    /**
     * Opens a trusted control session to [endpoint] for the peer identified by [deviceId].
     * Returns true when a control session was installed; false when the peer is unknown
     * or another session already owns the connection.
     */
    private suspend fun openControlSession(deviceId: String, endpoint: Pair<String, Int>): Boolean {
        val connection = TlsClient.connect(
            host = endpoint.first,
            port = endpoint.second,
            identity = container.identity,
            verification = PeerVerification.Trusted(container.trustStore)
        )
        connection.sendChannel(ChannelDiscriminator.CONTROL)
        val peer = container.trustStore.peer(deviceId)
            ?: run {
                connection.close()
                return false
            }
        val candidate = ControlSession(
            connection = connection,
            peer = peer,
            initiatorId = container.identity.deviceId,
            endpoint = endpoint
        )
        if (install(candidate)) {
            scope.launch { runControlLoop(candidate) }
            sendDeviceStatus()
            sendPayload(PingPayload(SecureRandomHex.token(4)), candidate)
            return true
        }
        return false
    }

    private suspend fun runControlLoop(controlSession: ControlSession) {
        try {
            while (currentCoroutineContext().isActive) {
                val envelope = controlSession.connection.receiveEnvelope(LAN_RECEIVE_TIMEOUT_MILLIS)
                controlSession.lastActivity = System.currentTimeMillis()
                dispatch(envelope, controlSession)
            }
        } catch (_: Exception) {
            // Peer closed the channel or went away.
        } finally {
            controlSession.connection.close()
            clearSession(controlSession)
        }
    }

    private fun maybeConnect(device: DiscoveredDevice, force: Boolean = false) {
        scope.launch {
            if (!allowsLan()) return@launch
            val now = System.currentTimeMillis()
            if (!force && now - (connectAttempts[device.deviceId] ?: 0L) < 10_000) return@launch
            if (container.trustStore.peer(device.deviceId) == null) return@launch
            if (activeSession() != null) return@launch
            if (hasActiveRelayTransfer()) return@launch

            var started = false
            synchronized(sessionLock) {
                if (session == null && !connecting) {
                    connecting = true
                    started = true
                }
            }
            if (!started) return@launch
            connectAttempts[device.deviceId] = now
            try {
                openControlSession(device.deviceId, device.host to device.port)
            } catch (_: Exception) {
                // The Mac may be busy pairing; discovery retries.
            } finally {
                synchronized(sessionLock) { connecting = false }
            }
        }
    }

    private fun endpointFor(deviceId: String): Pair<String, Int>? =
        container.state.discoveredDevices.value
            .firstOrNull { it.deviceId == deviceId }
            ?.let { it.host to it.port }

    // MARK: Off-LAN continuity transports

    /** Starts/stops the BLE and relay transports from [TransportMode] and preferences. */
    @Synchronized
    private fun updateOffLanTransports() {
        val mode = container.preferences.transportMode.value
        val trusted = container.state.trustedPeers.value
        val bleEnabled = container.preferences.bleFallbackEnabled.value
        val relayEnabled = container.preferences.relayEnabled.value
        val relayUrl = container.preferences.relayUrl.value.trim()
        val hasValidRelayUrl = RelayClientTransport.isValidBaseUrl(relayUrl)

        if (!allowsLan(mode)) {
            closeActiveLanSession()
        }
        val lanActive = activeSession() != null

        val shouldRunBle: Boolean
        val shouldRunRelay: Boolean
        when (mode) {
            TransportMode.AUTO -> {
                shouldRunBle = bleEnabled && trusted.isNotEmpty() &&
                    BleCentralTransport.hasPermissions(this)
                // The relay yields to a live LAN session once no relay file transfer is active,
                // and resumes when it drops.
                val keepRelayForTransfer = lanActive && hasActiveRelayTransfer()
                shouldRunRelay = relayEnabled && hasValidRelayUrl && trusted.isNotEmpty() &&
                    (!lanActive || keepRelayForTransfer)
            }

            TransportMode.LAN -> {
                shouldRunBle = false
                shouldRunRelay = false
            }

            TransportMode.RELAY -> {
                shouldRunBle = false
                shouldRunRelay = hasValidRelayUrl && trusted.isNotEmpty()
            }

            TransportMode.BLUETOOTH -> {
                shouldRunBle = trusted.isNotEmpty() && BleCentralTransport.hasPermissions(this)
                shouldRunRelay = false
            }
        }

        if (mode == TransportMode.RELAY && !hasValidRelayUrl) {
            container.state.setError(MISSING_RELAY_URL_ERROR)
        } else if (container.state.lastError.value == MISSING_RELAY_URL_ERROR) {
            container.state.setError(null)
        }

        if (shouldRunBle) {
            startBleIfNeeded()
        } else {
            stopBle()
        }

        if (shouldRunRelay) {
            startRelayIfNeeded(relayUrl, trusted.first())
        } else {
            val yieldsToLan = mode == TransportMode.AUTO && lanActive && relayEnabled &&
                hasValidRelayUrl && trusted.isNotEmpty()
            stopRelay(
                if (yieldsToLan) "Paused while connected over LAN; resumes if LAN drops" else "Stopped"
            )
        }
        refreshConnectionState()
    }

    private fun startBleIfNeeded() {
        val existing = bleTransport
        if (existing != null) {
            existing.refresh()
            return
        }
        val transport = BleCentralTransport(
            context = this,
            identity = container.identity,
            trustStore = container.trustStore,
            scope = scope,
            onConnected = { peer ->
                blePeer = peer
                runCatching {
                    container.trustStore.updateLastSeen(peer.deviceId, System.currentTimeMillis())
                }
                refreshConnectionState()
                flushOutboxSoon()
                scope.launch {
                    sendLanEndpointHint(ActiveTransport.BLUETOOTH)
                    runCatching {
                        bleTransport?.takeIf { it.isConnected }
                            ?.send(ControlEnvelope.create(RemoteCapabilitiesRequestPayload))
                    }
                }
            },
            onDisconnected = {
                val removedId = blePeer?.deviceId
                blePeer = null
                if (removedId != null && relayPeer?.deviceId != removedId) {
                    lanHints.remove(removedId)
                }
                refreshConnectionState()
            },
            onEnvelope = { envelope, _ ->
                bleTransport?.let { continuityInbox.trySend(envelope to it) }
            },
            onBinaryPayload = { data, peer ->
                if (data.isNotEmpty() && data[0] == LanEndpointHint.MAGIC) {
                    scope.launch { handleLanEndpointHint(data, peer) }
                }
            },
            onStatus = { message -> Log.i(TAG, "BLE: $message") }
        )
        bleTransport = transport
        transport.start()
    }

    private fun stopBle() {
        val transport = bleTransport ?: return
        bleTransport = null
        blePeer = null
        transport.stop()
    }

    private fun startRelayIfNeeded(url: String, peer: TrustedPeer) {
        if (relayTransport != null && relayTargetUrl == url && relayTargetPeerId == peer.deviceId) {
            return
        }
        stopRelay()
        val transport = RelayClientTransport(
            identity = container.identity,
            trustStore = container.trustStore,
            peer = peer,
            baseURL = url,
            scope = scope,
            onConnected = { connected ->
                relayPeer = connected
                runCatching {
                    container.trustStore.updateLastSeen(
                        connected.deviceId,
                        System.currentTimeMillis()
                    )
                }
                refreshConnectionState()
                flushOutboxSoon()
                scope.launch {
                    sendLanEndpointHint(ActiveTransport.RELAY)
                    runCatching {
                        relayTransport?.takeIf { it.isConnected }
                            ?.send(ControlEnvelope.create(RemoteCapabilitiesRequestPayload))
                    }
                }
            },
            onDisconnected = {
                val removedId = relayPeer?.deviceId
                relayPeer = null
                relayFileReceiver.suspendAll()
                releaseAllIncomingRelayLocks()
                activeOutgoingRelayTransfers.clear()
                failPendingRelayPongs(RelayTransportException("Relay disconnected"))
                if (removedId != null && blePeer?.deviceId != removedId) {
                    lanHints.remove(removedId)
                }
                refreshConnectionState()
            },
            onEnvelope = { envelope, _ ->
                (envelope.payload as? FileOfferPayload)?.let {
                    relayOfferedTransfers.add(it.transferId)
                }
                relayTransport?.let { continuityInbox.trySend(envelope to it) }
            },
            onBinaryPayload = { data, peer ->
                if (data.isNotEmpty() && data[0] == LanEndpointHint.MAGIC) {
                    scope.launch { handleLanEndpointHint(data, peer) }
                } else {
                    runCatching {
                        runBlocking { relayBinaryInbox.send(data) }
                    }
                }
            },
            onStatus = { message -> Log.i(TAG, "Relay: $message") }
        )
        relayTransport = transport
        relayTargetUrl = url
        relayTargetPeerId = peer.deviceId
        transport.start()
    }

    private fun stopRelay(reason: String = "Stopped") {
        failPendingRelayPongs(RelayTransportException("Relay disconnected"))
        val transport = relayTransport ?: return
        relayTransport = null
        relayPeer = null
        relayTargetUrl = null
        relayTargetPeerId = null
        Log.i(TAG, "Relay: $reason")
        transport.stop()
    }

    private fun failPendingRelayPongs(error: Exception) {
        val keys = pendingRelayPongs.keys.toList()
        for (key in keys) {
            pendingRelayPongs.remove(key)?.completeExceptionally(error)
        }
    }

    /** Recomputes the preferred link according to [TransportMode]; AUTO is LAN > Relay > Bluetooth. */
    private fun refreshConnectionState() {
        val mode = container.preferences.transportMode.value
        val lan = activeSession()
        val transport = when (mode) {
            TransportMode.AUTO -> when {
                lan != null -> ActiveTransport.LAN
                relayPeer != null -> ActiveTransport.RELAY
                blePeer != null -> ActiveTransport.BLUETOOTH
                else -> null
            }

            TransportMode.LAN -> if (lan != null) ActiveTransport.LAN else null
            TransportMode.RELAY -> if (relayPeer != null) ActiveTransport.RELAY else null
            TransportMode.BLUETOOTH -> if (blePeer != null) ActiveTransport.BLUETOOTH else null
        }
        if (transport == null) {
            container.state.setDisconnected()
            return
        }
        val peer = when (transport) {
            ActiveTransport.LAN -> lan!!.peer
            ActiveTransport.RELAY -> relayPeer!!
            ActiveTransport.BLUETOOTH -> blePeer!!
        }
        container.state.setConnected(peer.name, peer.deviceId, transport)
    }

    // MARK: Intelligent LAN switching

    private fun registerWifiNetworkCallback() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = manager
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handleWifiNetworkChanged()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                handleWifiNetworkChanged()
            }

            override fun onLost(network: Network) {
                lastLanIPv4s = localPrivateIPv4s()
                val lan = activeSession()
                if (lan != null) {
                    Log.i(TAG, "Wi-Fi lost; closing LAN session for immediate failover")
                    runCatching { lan.connection.close() }
                    clearSession(lan)
                }
            }
        }
        wifiNetworkCallback = callback
        try {
            manager.registerNetworkCallback(request, callback)
        } catch (error: Exception) {
            Log.w(TAG, "could not register Wi-Fi network callback", error)
            wifiNetworkCallback = null
        }
    }

    private fun unregisterWifiNetworkCallback() {
        wifiNetworkCallback?.let { callback ->
            runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
        }
        wifiNetworkCallback = null
        connectivityManager = null
    }

    private fun handleWifiNetworkChanged() {
        val current = localPrivateIPv4s()
        val changed = current != lastLanIPv4s
        lastLanIPv4s = current
        if (!changed || current.isEmpty()) return
        if (!allowsLan() || activeSession() != null) return
        scope.launch {
            restartMdnsDiscovery()
            sendLanEndpointHintToOffLanTransports()
            attemptLanUpgrade(ignoreCooldown = true)
        }
    }

    private fun localPrivateIPv4s(): List<String> = try {
        val preferred = mutableListOf<String>()
        val other = mutableListOf<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val name = iface.name.lowercase()
            if (name.startsWith("rmnet") ||
                name.startsWith("ccmni") ||
                name.startsWith("pdp") ||
                name.startsWith("wwan") ||
                name.startsWith("tun") ||
                name.startsWith("tap") ||
                name.startsWith("ppp") ||
                name.startsWith("ipsec") ||
                name.startsWith("wg") ||
                name.startsWith("dummy")
            ) {
                continue
            }
            val target = if (name.startsWith("wlan") || name.startsWith("eth")) {
                preferred
            } else {
                other
            }
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is Inet4Address && !address.isLoopbackAddress) {
                    val host = address.hostAddress ?: continue
                    if (LanAddressMatcher.isPrivateIPv4(host)) {
                        target.add(host)
                    }
                }
            }
        }
        (preferred + other).distinct()
    } catch (_: Exception) {
        emptyList()
    }

    private fun hasActiveRelayTransfer(): Boolean {
        if (relayTransport == null) return false
        val activeIds = container.state.transfers.value
            .filter {
                it.state == TransferState.OFFERED ||
                    it.state == TransferState.WAITING ||
                    it.state == TransferState.TRANSFERRING
            }
            .map { it.id }
            .toSet()
        return activeOutgoingRelayTransfers.any { it in activeIds || outgoingFiles.containsKey(it) } ||
            relayOfferedTransfers.any {
                it in activeIds ||
                    offerPurposes[it] == FileTransferPurpose.CLIPBOARD_IMAGE ||
                    offerPurposes[it] == FileTransferPurpose.STORAGE_FETCH
            }
    }

    private fun yieldRelayIfIdle() {
        if (activeSession() != null && relayTransport != null && !hasActiveRelayTransfer()) {
            updateOffLanTransports()
        }
    }

    private fun makeLanEndpointHintBytes(): ByteArray? {
        val port = localPort ?: return null
        if (port !in 1..65535) return null
        val hosts = localPrivateIPv4s().take(LanEndpointHint.MAX_HOSTS)
        if (hosts.isEmpty()) return null
        return try {
            LanEndpointHint(hosts, port).encode()
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun sendLanEndpointHint(transport: ActiveTransport) {
        if (!allowsLan()) return
        val data = makeLanEndpointHintBytes() ?: return
        when (transport) {
            ActiveTransport.BLUETOOTH -> {
                val ble = bleTransport?.takeIf { it.isConnected } ?: return
                runCatching { ble.sendRawPayload(data) }
            }

            ActiveTransport.RELAY -> {
                val relay = relayTransport?.takeIf { it.isConnected } ?: return
                runCatching { relay.sendRawPayload(data) }
            }

            ActiveTransport.LAN -> Unit
        }
    }

    private suspend fun sendLanEndpointHintToOffLanTransports() {
        if (!allowsLan()) return
        val data = makeLanEndpointHintBytes() ?: return
        bleTransport?.takeIf { it.isConnected }?.let { ble ->
            runCatching { ble.sendRawPayload(data) }
        }
        relayTransport?.takeIf { it.isConnected }?.let { relay ->
            runCatching { relay.sendRawPayload(data) }
        }
    }

    private suspend fun handleLanEndpointHint(data: ByteArray, peer: TrustedPeer) {
        val hint = try {
            LanEndpointHint.decode(data)
        } catch (_: Exception) {
            return
        }
        if (hint.hosts.isEmpty()) {
            lanHints.remove(peer.deviceId)
            return
        }
        lanHints[peer.deviceId] = hint
        if (!allowsLan() || activeSession() != null || hasActiveRelayTransfer()) return
        attemptLanUpgrade(peer.deviceId, preferredHint = hint, ignoreCooldown = false)
    }

    private suspend fun lanUpgradeLoop() {
        while (currentCoroutineContext().isActive) {
            delay(LAN_UPGRADE_CHECK_INTERVAL_MILLIS)
            val mode = container.preferences.transportMode.value
            if (!allowsLan(mode)) continue
            if (activeSession() != null) continue
            if (mode == TransportMode.AUTO && blePeer == null && relayPeer == null) continue
            if (hasActiveRelayTransfer()) continue
            if (localPrivateIPv4s().isEmpty()) continue
            attemptLanUpgrade(ignoreCooldown = false)
        }
    }

    private suspend fun attemptLanUpgrade(ignoreCooldown: Boolean = false) {
        if (!allowsLan() || activeSession() != null || hasActiveRelayTransfer()) return
        val seen = LinkedHashSet<String>()
        listOfNotNull(blePeer?.deviceId, relayPeer?.deviceId).forEach { seen.add(it) }
        val trustedIds = container.state.trustedPeers.value.map { it.deviceId }.toSet()
        container.state.discoveredDevices.value.forEach { device ->
            if (device.deviceId in trustedIds) seen.add(device.deviceId)
        }
        for (deviceId in seen) {
            if (!allowsLan() || activeSession() != null || hasActiveRelayTransfer()) break
            attemptLanUpgrade(deviceId, ignoreCooldown = ignoreCooldown)
        }
    }

    private suspend fun attemptLanUpgrade(
        deviceId: String,
        preferredHint: LanEndpointHint? = null,
        ignoreCooldown: Boolean = false
    ) {
        if (!allowsLan() || activeSession() != null || hasActiveRelayTransfer()) return
        if (container.trustStore.peer(deviceId) == null) return

        val now = System.currentTimeMillis()
        if (!ignoreCooldown &&
            now - (lastLanUpgradeAttempt[deviceId] ?: 0L) < LAN_UPGRADE_COOLDOWN_MILLIS
        ) {
            return
        }
        val localHosts = localPrivateIPv4s()
        if (localHosts.isEmpty()) return
        if (!lanUpgradeInFlight.add(deviceId)) return
        lastLanUpgradeAttempt[deviceId] = now
        try {
            val hint = preferredHint ?: lanHints[deviceId]
            if (hint != null) {
                val candidates = LanAddressMatcher.prioritizeCandidates(hint.hosts, localHosts)
                for (host in candidates) {
                    if (!allowsLan() || activeSession() != null || hasActiveRelayTransfer()) return
                    if (tryUpgradeConnect(deviceId, host, hint.port)) return
                }
            }
            if (!allowsLan() || activeSession() != null || hasActiveRelayTransfer()) return
            val endpoint = endpointFor(deviceId) ?: return
            tryUpgradeConnect(deviceId, endpoint.first, endpoint.second)
        } finally {
            lanUpgradeInFlight.remove(deviceId)
        }
    }

    private suspend fun tryUpgradeConnect(deviceId: String, host: String, port: Int): Boolean {
        val peer = container.trustStore.peer(deviceId) ?: return false
        val connection = try {
            TlsClient.connect(
                host = host,
                port = port,
                identity = container.identity,
                verification = PeerVerification.Trusted(container.trustStore),
                timeoutMillis = LAN_PROBE_TIMEOUT_MILLIS
            )
        } catch (_: Exception) {
            return false
        }
        if (!allowsLan() || activeSession() != null || hasActiveRelayTransfer()) {
            connection.close()
            return false
        }
        return try {
            connection.sendChannel(ChannelDiscriminator.CONTROL)
            val candidate = ControlSession(
                connection = connection,
                peer = peer,
                initiatorId = container.identity.deviceId,
                endpoint = host to port
            )
            if (install(candidate)) {
                scope.launch { runControlLoop(candidate) }
                sendDeviceStatus()
                sendPayload(PingPayload(SecureRandomHex.token(4)), candidate)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            connection.close()
            false
        }
    }

    // MARK: Dispatch

    private suspend fun dispatch(
        envelope: ControlEnvelope,
        controlSession: ControlSession? = null,
        continuity: ContinuityTransport? = null
    ) {
        if (!seenEnvelopeIds.add(envelope.id)) return
        if (seenEnvelopeIds.size > 512) seenEnvelopeIds.clear()

        when (val payload = envelope.payload) {
            is PingPayload -> respond(PongPayload(payload.nonce), controlSession, continuity)
            is PongPayload -> pendingRelayPongs.remove(payload.nonce)?.complete(Unit)
            is DeviceStatusPayload -> container.state.setPeerStatus(
                dev.airbridge.app.PeerStatus(
                    battery = payload.battery,
                    clipboardSync = payload.clipboardSync,
                    notificationSync = payload.notificationSync
                )
            )

            is ClipboardSetPayload -> receiveClipboard(payload)
            is NotificationDismissPayload ->
                AirBridgeNotificationListener.dismissByProtocolKey(payload.key)

            is NotificationReplyPayload ->
                AirBridgeNotificationListener.replyByProtocolKey(payload.key, payload.text)

            is CallActionPayload -> callMonitor?.handleAction(payload.action)
            is OpenUrlPayload -> handleOpenUrl(payload)
            is RingDevicePayload -> handleRingDevice(payload)
            is FileOfferPayload -> handleFileOffer(payload)
            is FileAcceptPayload ->
                pendingResponses.remove(payload.transferId)?.complete(payload)

            is FileRejectPayload ->
                pendingResponses.remove(payload.transferId)?.complete(payload)

            is FileCompletePayload -> handleFileComplete(payload)
            is FileCancelPayload -> cancelTransfer(payload.transferId, notifyPeer = false)
            is PairRequestPayload ->
                respond(PairRejectPayload(PairRejectReason.BUSY), controlSession, continuity)

            is FileSearchResultsPayload -> {
                container.state.updateMacFileSearch { current ->
                    if (payload.requestId == current.requestId) {
                        current.copy(
                            searching = false,
                            results = payload.results,
                            error = payload.error
                        )
                    } else {
                        current
                    }
                }
            }

            is FileSearchRequestPayload, is FileFetchRequestPayload -> Unit
            is FileFetchStatusPayload -> handleFetchStatus(payload)
            is FsListResponsePayload -> handleFsListResponse(payload)
            is FsOpResponsePayload -> handleFsOpResponse(payload)
            is FsListRequestPayload, is FsReadRequestPayload, is FsMkdirRequestPayload -> Unit
            is RemoteCapabilitiesPayload -> container.state.setMacRemoteCapabilities(payload)
            is RemoteResultPayload -> handleRemoteResult(payload)

            is CallDialPayload -> {
                val status = callMonitor?.placeCall(payload.number, container.preferences.callsFromMac.value)
                    ?: CallDialStatus.NO_PERMISSION
                respond(CallDialStatusPayload(payload.requestId, status), controlSession, continuity)
            }
            is MissedCallsRequestPayload -> {
                container.state.setMissedCallsRequested(true)
                missedCallReporter.answerRequest(payload.since) { respond(it, controlSession, continuity) }
            }
            is CallDialStatusPayload, is MissedCallPayload -> Unit

            else -> Unit
        }
    }

    /** Replies on the link the envelope arrived on, falling back to the active one. */
    private suspend fun respond(
        payload: PacketPayload,
        controlSession: ControlSession?,
        continuity: ContinuityTransport?
    ) {
        when {
            controlSession != null -> sendPayload(payload, controlSession)
            continuity != null -> try {
                continuity.send(ControlEnvelope.create(payload))
            } catch (_: Exception) {
                // The continuity link may have just dropped.
            }

            else -> sendPayload(payload)
        }
    }

    private suspend fun sendPayload(
        payload: PacketPayload,
        target: ControlSession? = null
    ) {
        val envelope = ControlEnvelope.create(payload)
        if (target != null) {
            try {
                target.connection.send(envelope)
            } catch (_: Exception) {
                target.connection.close()
            }
            return
        }
        sendEnvelope(envelope)
    }

    /** Sends now, or holds notifications and clipboard text until a link to the Mac is up. */
    private suspend fun sendEnvelope(envelope: ControlEnvelope) {
        if (deliverEnvelope(envelope)) return
        holdUntilLinked(envelope.payload)
    }

    /**
     * Routes one envelope according to [TransportMode]; AUTO is LAN > Relay > Bluetooth.
     * Returns false when no link took it.
     */
    private suspend fun deliverEnvelope(envelope: ControlEnvelope): Boolean {
        when (container.preferences.transportMode.value) {
            TransportMode.AUTO -> {
                val lan = activeSession()
                if (lan != null) {
                    return try {
                        lan.connection.send(envelope)
                        true
                    } catch (_: Exception) {
                        lan.connection.close()
                        false
                    }
                }
                val relay = relayTransport
                if (relay != null && relay.isConnected) {
                    try {
                        relay.send(envelope)
                        return true
                    } catch (_: Exception) {
                        // Fall through to Bluetooth.
                    }
                }
                val ble = bleTransport
                if (ble != null && ble.isConnected) {
                    try {
                        ble.send(envelope)
                        return true
                    } catch (_: Exception) {
                        // Nothing else to try.
                    }
                }
                return false
            }

            TransportMode.LAN -> {
                val lan = activeSession() ?: return false
                return try {
                    lan.connection.send(envelope)
                    true
                } catch (_: Exception) {
                    lan.connection.close()
                    false
                }
            }

            TransportMode.RELAY -> {
                val relay = relayTransport?.takeIf { it.isConnected } ?: return false
                return try {
                    relay.send(envelope)
                    true
                } catch (_: Exception) {
                    false
                }
            }

            TransportMode.BLUETOOTH -> {
                val ble = bleTransport?.takeIf { it.isConnected } ?: return false
                return try {
                    ble.send(envelope)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    // MARK: Outbox

    /**
     * Keeps a notification or clipboard payload that found no link (the relay was just
     * restarted, or the LAN session dropped while the screen was off) and nudges a reconnect.
     * Other payloads are stale by the time a link returns, so they are still dropped.
     */
    private fun holdUntilLinked(payload: PacketPayload) {
        if (outboxTtlMillis(payload) == null) return
        val now = System.currentTimeMillis()
        val held = synchronized(outboxLock) {
            pruneOutboxLocked(now)
            // Only the newest clipboard text matters.
            if (payload is ClipboardSetPayload) outbox.removeAll { it.payload is ClipboardSetPayload }
            outbox.addLast(HeldPayload(payload, now))
            while (outbox.size > OUTBOX_LIMIT) outbox.removeFirst()
            outbox.size
        }
        Log.i(TAG, "no link to the Mac; holding ${payload.javaClass.simpleName} ($held held)")
        val lastNudge = lastReconnectNudge.get()
        if (now - lastNudge >= RECONNECT_NUDGE_INTERVAL_MILLIS &&
            lastReconnectNudge.compareAndSet(lastNudge, now)
        ) {
            runCatching { reconnectWakeLock.acquire(RECONNECT_WAKELOCK_MILLIS) }
            if (allowsLan() && activeSession() == null) {
                scope.launch { attemptLanUpgrade(ignoreCooldown = true) }
            }
        }
    }

    private fun flushOutboxSoon() {
        scope.launch { flushOutbox() }
    }

    private suspend fun flushOutbox() {
        val all = synchronized(outboxLock) {
            pruneOutboxLocked(System.currentTimeMillis())
            outbox.toList().also { outbox.clear() }
        }
        if (all.isEmpty()) return
        Log.i(TAG, "link to the Mac is up; sending ${all.size} held message(s)")
        val (missedCalls, held) = all.partition { isHeldDialerMissedCall(it.payload) }
        if (missedCalls.isNotEmpty()) deferHeldMissedCalls(missedCalls)
        for ((index, item) in held.withIndex()) {
            if (!deliverEnvelope(ControlEnvelope.create(item.payload))) {
                synchronized(outboxLock) {
                    held.drop(index).asReversed().forEach { outbox.addFirst(it) }
                }
                return
            }
        }
        runCatching { if (reconnectWakeLock.isHeld) reconnectWakeLock.release() }
    }

    private fun isHeldDialerMissedCall(payload: PacketPayload): Boolean =
        payload is NotificationPostPayload &&
            AirBridgeNotificationListener.isDialerMissedCallKey(payload.key)

    /**
     * A Mac that asks for missed calls right after connecting gets the same calls from the
     * call log, so a held dialer notification is only sent when no such request arrives.
     */
    private fun deferHeldMissedCalls(items: List<HeldPayload>) {
        scope.launch {
            delay(MISSED_CALLS_REQUEST_WAIT_MILLIS)
            if (container.state.missedCallsRequested.value) return@launch
            for (item in items) {
                // Its key is forgotten once the notification was dismissed on the phone.
                if (isHeldDialerMissedCall(item.payload)) sendPayload(item.payload)
            }
        }
    }

    private fun pruneOutboxLocked(now: Long) {
        outbox.removeAll { held ->
            val ttl = outboxTtlMillis(held.payload) ?: 0L
            now - held.heldAt > ttl
        }
    }

    private fun outboxTtlMillis(payload: PacketPayload): Long? = when (payload) {
        is ClipboardSetPayload -> OUTBOX_CLIPBOARD_TTL_MILLIS
        is NotificationPostPayload, is NotificationDismissPayload -> OUTBOX_NOTIFICATION_TTL_MILLIS
        else -> null
    }

    private fun hasAnyLink(): Boolean = when (container.preferences.transportMode.value) {
        TransportMode.AUTO ->
            activeSession() != null ||
                relayTransport?.isConnected == true ||
                bleTransport?.isConnected == true

        TransportMode.LAN -> activeSession() != null
        TransportMode.RELAY -> relayTransport?.isConnected == true
        TransportMode.BLUETOOTH -> bleTransport?.isConnected == true
    }

    private fun trySend(connection: TlsConnection, payload: PacketPayload) {
        try {
            connection.send(ControlEnvelope.create(payload))
        } catch (_: Exception) {
            // The peer already went away.
        }
    }

    // MARK: Clipboard

    private fun receiveClipboard(payload: ClipboardSetPayload) {
        if (!payload.hasValidHash()) return
        if (!container.preferences.clipboardSync.value) return
        if (container.echoGuard.shouldSuppress(payload.text)) return

        val manager = getSystemService(ClipboardManager::class.java)
        val current = try {
            manager.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (_: Exception) {
            null
        }
        if (current == payload.text) {
            container.echoGuard.record(payload.text)
            return
        }
        container.echoGuard.record(payload.text)
        recordTextClipboardHistory(payload.text, TransferDirection.INCOMING)
        try {
            manager.setPrimaryClip(ClipData.newPlainText(CLIPBOARD_LABEL, payload.text))
        } catch (_: Exception) {
            // Clipboard access can be denied while in the background.
        }
    }

    private fun recordTextClipboardHistory(text: String, direction: TransferDirection) {
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        val isOtp = OtpExtractor.extract(text) != null
        container.state.recordClipboardEntry(
            ClipboardHistoryEntry(
                kind = if (isOtp) ClipboardEntryKind.OTP else ClipboardEntryKind.TEXT,
                direction = direction,
                text = text,
                createdAt = now,
                expiresAt = if (isOtp) now + AirBridgeState.OTP_HISTORY_TTL_MILLIS else null
            )
        )
    }

    private fun isImageClip(clip: ClipData, item: ClipData.Item): Boolean {
        val uri = item.uri ?: return false
        if (contentResolver.getType(uri)?.startsWith("image/") == true) return true
        val desc = clip.description
        for (index in 0 until desc.mimeTypeCount) {
            if (desc.getMimeType(index)?.startsWith("image/") == true) return true
        }
        return false
    }

    private fun readClipboardText(): String? {
        return try {
            val manager = getSystemService(ClipboardManager::class.java)
            val clip = manager.primaryClip?.takeIf { it.itemCount > 0 } ?: return null
            val item = clip.getItemAt(0)
            if (item.text == null && isImageClip(clip, item)) return null
            item.coerceToText(this)?.toString()
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun clipboardLoop() {
        var last = readClipboardText().orEmpty()
        while (currentCoroutineContext().isActive) {
            delay(1_500)
            if (!container.preferences.clipboardSync.value) continue
            if (!hasAnyLink()) continue
            val text = readClipboardText() ?: continue
            if (text.isEmpty() || text == last) continue
            last = text
            if (container.echoGuard.shouldSuppress(text)) continue
            container.echoGuard.record(text)
            recordTextClipboardHistory(text, TransferDirection.OUTGOING)
            sendPayload(ClipboardSetPayload(text))
        }
    }

    // MARK: Device status

    private fun registerBatteryReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                scope.launch { sendDeviceStatus() }
            }
        }
        batteryReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    private fun batteryStatus(): BatteryStatus {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) {
            (level * 100 / scale).coerceIn(0, 100)
        } else {
            50
        }
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return BatteryStatus(percent, charging)
    }

    private suspend fun sendDeviceStatus() {
        if (!hasAnyLink()) return
        val notificationSync = NotificationManagerCompat
            .getEnabledListenerPackages(this).contains(packageName)
        sendPayload(
            DeviceStatusPayload(
                battery = batteryStatus(),
                clipboardSync = container.preferences.clipboardSync.value,
                notificationSync = notificationSync
            )
        )
    }

    private suspend fun keepaliveLoop() {
        while (currentCoroutineContext().isActive) {
            delay(LAN_KEEPALIVE_INTERVAL_MILLIS)
            val controlSession = activeSession()
            if (controlSession != null) {
                if (System.currentTimeMillis() - controlSession.lastActivity >
                    LAN_INACTIVITY_TIMEOUT_MILLIS
                ) {
                    controlSession.connection.close()
                    clearSession(controlSession)
                    continue
                }
                sendPayload(PingPayload(SecureRandomHex.token(4)), controlSession)
                sendDeviceStatus()
            } else {
                if (!hasAnyLink()) continue
                val now = System.currentTimeMillis()
                if (now - lastOffLanKeepalive < OFF_LAN_KEEPALIVE_INTERVAL_MILLIS) continue
                lastOffLanKeepalive = now
                sendPayload(PingPayload(SecureRandomHex.token(4)))
                sendDeviceStatus()
            }
        }
    }

    // MARK: Files

    private suspend fun handleFileOffer(offer: FileOfferPayload) {
        if (offer.purpose == FileTransferPurpose.CLIPBOARD_IMAGE) {
            handleClipboardImageOffer(offer)
            return
        }
        if (offer.purpose == FileTransferPurpose.STORAGE_FETCH) {
            handleStorageFetchOffer(offer)
            return
        }
        cancelledTransfers.remove(offer.transferId)
        notifiedCompletedTransfers.remove(offer.transferId)
        notifiedFailedTransfers.remove(offer.transferId)
        incomingCompletedBytes.remove(offer.transferId)
        incomingTrackers.remove(offer.transferId)
        offerPurposes[offer.transferId] = offer.purpose
        pendingOffers[offer.transferId] = offer
        container.fileTransferService.registerOffer(offer)
        relayFileReceiver.registerOffer(offer)
        val title = if (offer.files.size == 1) {
            offer.files.first().name
        } else {
            "${offer.files.size} files"
        }
        val totalBytes = offer.files.sumOf { it.size }
        container.state.upsertTransfer(
            TransferItem(
                id = offer.transferId,
                direction = TransferDirection.INCOMING,
                title = title,
                state = TransferState.OFFERED,
                filesTotal = offer.files.size,
                totalBytes = totalBytes
            )
        )
        if (container.preferences.autoAcceptTrustedFiles.value) {
            acceptFileOffer(offer.transferId)
        }
    }

    private suspend fun handleStorageFetchOffer(offer: FileOfferPayload) {
        cancelledTransfers.remove(offer.transferId)
        notifiedCompletedTransfers.remove(offer.transferId)
        notifiedFailedTransfers.remove(offer.transferId)
        incomingCompletedBytes.remove(offer.transferId)
        incomingTrackers.remove(offer.transferId)
        offerPurposes[offer.transferId] = offer.purpose
        pendingOffers[offer.transferId] = offer
        container.fileTransferService.registerOffer(offer)
        relayFileReceiver.registerOffer(offer)

        if (container.storageBridge.hasFetchWaiter(offer.transferId)) {
            cacheStorageFetchTransfers.add(offer.transferId)
            val isRelay = relayOfferedTransfers.contains(offer.transferId)
            val transferUuid = runCatching { UUID.fromString(offer.transferId) }.getOrNull()
            val accepted = offer.files.map { file ->
                val fileUuid = runCatching { UUID.fromString(file.fileId) }.getOrNull()
                val offset = if (isRelay && transferUuid != null && fileUuid != null) {
                    relayFileReceiver.partialOffset(
                        transferUuid,
                        fileUuid,
                        file.size,
                        container.incomingDirectory.toPath()
                    )
                } else {
                    container.fileTransferService.partialOffset(offer.transferId, file.fileId, file.size)
                }
                AcceptedFile(
                    fileId = file.fileId,
                    transferToken = container.fileTransferService.tokenStore
                        .issue(offer.transferId, file.fileId).token,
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
        container.state.upsertTransfer(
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

    private suspend fun completeIncomingStorageFetch(
        transferId: String,
        fileId: String,
        source: File,
        sha256: String,
        overRelay: Boolean
    ) {
        val waiter = container.storageBridge.fetchWaiter(transferId)
        val computedHash = sha256.ifEmpty { FileTransferService.hashFile(source.toPath()) }
        val cachedFile = if (waiter != null) {
            container.storageBridge.storeInCache(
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
        if (overRelay) {
            runCatching { sendRelayPayload(completePayload) }
        } else {
            sendPayload(completePayload)
        }

        cacheStorageFetchTransfers.remove(transferId)
        offerPurposes.remove(transferId)
        pendingOffers.remove(transferId)
        container.fileTransferService.unregisterOffer(transferId)
        runCatching { relayFileReceiver.unregisterOffer(UUID.fromString(transferId)) }
        relayOfferedTransfers.remove(transferId)
        incomingCompletedBytes.remove(transferId)
        incomingTrackers.remove(transferId)
        cancelledTransfers.remove(transferId)

        if (waiter != null) {
            container.storageBridge.completeFetchWaiter(transferId, cachedFile)
        } else {
            runCatching { source.delete() }
        }
        if (overRelay) yieldRelayIfIdle()
    }

    private fun clearExplicitDownloadState(transferId: String) {
        explicitStorageDownloads.remove(transferId)
        val path = explicitStorageDownloadPaths.remove(transferId) ?: return
        explicitStorageDownloadRequestIds.entries.removeAll { it.value == transferId }
        container.state.updateMacStorage { current ->
            if (current.activeDownloadPath == path) current.copy(activeDownloadPath = null) else current
        }
    }

    private fun openExportedFile(uri: Uri, mimeType: String) {
        val openIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(openIntent) }
            .onFailure { container.state.setError("No app available to open this file") }
    }

    private suspend fun handleClipboardImageOffer(offer: FileOfferPayload) {
        val rejectReason = when {
            !container.preferences.clipboardSync.value -> FileRejectReason.DECLINED
            offer.files.size != 1 -> FileRejectReason.DECLINED
            offer.files[0].size > MAX_CLIPBOARD_IMAGE_BYTES -> FileRejectReason.TOO_LARGE
            else -> null
        }
        if (rejectReason != null) {
            sendFileResponse(FileRejectPayload(offer.transferId, rejectReason), offer.transferId)
            relayOfferedTransfers.remove(offer.transferId)
            yieldRelayIfIdle()
            return
        }

        cancelledTransfers.remove(offer.transferId)
        notifiedCompletedTransfers.remove(offer.transferId)
        notifiedFailedTransfers.remove(offer.transferId)
        incomingCompletedBytes.remove(offer.transferId)
        incomingTrackers.remove(offer.transferId)
        offerPurposes[offer.transferId] = offer.purpose
        pendingOffers[offer.transferId] = offer
        container.fileTransferService.registerOffer(offer)
        relayFileReceiver.registerOffer(offer)

        val file = offer.files[0]
        val accepted = listOf(
            AcceptedFile(
                fileId = file.fileId,
                transferToken = container.fileTransferService.tokenStore
                    .issue(offer.transferId, file.fileId).token
            )
        )
        sendFileResponse(FileAcceptPayload(offer.transferId, accepted), offer.transferId)
    }

    private suspend fun completeIncomingClipboardImage(
        transferId: String,
        fileId: String,
        source: File,
        sha256: String,
        overRelay: Boolean
    ) {
        val safeName = FilenameSanitizer.sanitize(source.name.ifEmpty { "clipboard-image.png" })
        val target = FilenameSanitizer.availablePath(
            "clip-${System.currentTimeMillis()}-$safeName",
            clipboardCacheDir.toPath()
        ).toFile()
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: Exception) {
            source.copyTo(target, overwrite = true)
            runCatching { source.delete() }
        }
        pruneClipboardCache()

        val computedHash = sha256.ifEmpty { FileTransferService.hashFile(target.toPath()) }
        container.echoGuard.recordHash(computedHash)

        val contentUri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", target)
        }.getOrNull()
        if (contentUri != null) {
            try {
                val manager = getSystemService(ClipboardManager::class.java)
                manager.setPrimaryClip(
                    ClipData.newUri(contentResolver, CLIPBOARD_IMAGE_LABEL, contentUri)
                )
            } catch (_: Exception) {
                // Clipboard access can be denied while in the background.
            }
        }

        container.state.recordClipboardEntry(
            ClipboardHistoryEntry(
                kind = ClipboardEntryKind.IMAGE,
                direction = TransferDirection.INCOMING,
                imagePath = target.absolutePath
            )
        )

        val completePayload = FileCompletePayload(
            transferId = transferId,
            fileId = fileId,
            ok = true,
            sha256 = computedHash
        )
        if (overRelay) {
            runCatching { sendRelayPayload(completePayload) }
        } else {
            sendPayload(completePayload)
        }

        offerPurposes.remove(transferId)
        pendingOffers.remove(transferId)
        container.fileTransferService.unregisterOffer(transferId)
        runCatching { relayFileReceiver.unregisterOffer(UUID.fromString(transferId)) }
        relayOfferedTransfers.remove(transferId)
        incomingCompletedBytes.remove(transferId)
        incomingTrackers.remove(transferId)
        cancelledTransfers.remove(transferId)
        if (overRelay) yieldRelayIfIdle()
    }

    private fun pruneClipboardCache() {
        val files = clipboardCacheDir.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= MAX_CLIPBOARD_CACHE_FILES) return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_CLIPBOARD_CACHE_FILES)
            .forEach { runCatching { it.delete() } }
    }

    private suspend fun acceptFileOffer(transferId: String) {
        val offer = pendingOffers[transferId] ?: return
        val isRelay = relayOfferedTransfers.contains(transferId)
        val transferUuid = runCatching { UUID.fromString(transferId) }.getOrNull()
        if (isRelay &&
            offerPurposes[transferId] != FileTransferPurpose.CLIPBOARD_IMAGE &&
            transferId !in cacheStorageFetchTransfers
        ) {
            acquireIncomingRelayLock(transferId)
        }
        val accepted = offer.files.map { file ->
            val fileUuid = runCatching { UUID.fromString(file.fileId) }.getOrNull()
            val offset = if (isRelay && transferUuid != null && fileUuid != null) {
                relayFileReceiver.partialOffset(
                    transferUuid,
                    fileUuid,
                    file.size,
                    container.incomingDirectory.toPath()
                )
            } else {
                container.fileTransferService.partialOffset(transferId, file.fileId, file.size)
            }
            AcceptedFile(
                fileId = file.fileId,
                transferToken = container.fileTransferService.tokenStore
                    .issue(transferId, file.fileId).token,
                resumeOffset = offset.takeIf { it > 0L }
            )
        }
        sendFileResponse(FileAcceptPayload(transferId, accepted), transferId)
        container.state.updateTransfer(transferId) {
            it.copy(state = TransferState.WAITING, filesTotal = accepted.size)
        }
    }

    private suspend fun declineFileOffer(transferId: String) {
        sendFileResponse(FileRejectPayload(transferId, FileRejectReason.DECLINED), transferId)
        pendingOffers.remove(transferId)?.files?.forEach { file ->
            container.fileTransferService.cleanupPartial(transferId, file.fileId)
        }
        offerPurposes.remove(transferId)
        container.fileTransferService.unregisterOffer(transferId)
        relayFileReceiver.abort(transferId)
        relayOfferedTransfers.remove(transferId)
        cancelProgressNotification(transferId)
        releaseIncomingRelayLock(transferId)
        yieldRelayIfIdle()
        container.state.updateTransfer(transferId) {
            it.copy(state = TransferState.FAILED, detail = "Declined")
        }
    }

    /** Replies on the relay for relay-origin offers, even when a BLE link is also live. */
    private suspend fun sendFileResponse(payload: PacketPayload, transferId: String) {
        if (relayOfferedTransfers.contains(transferId)) {
            val relay = relayTransport?.takeIf { it.isConnected }
            if (relay != null) {
                relay.send(ControlEnvelope.create(payload))
                return
            }
        }
        sendPayload(payload)
    }

    private fun handleFileComplete(payload: FileCompletePayload) {
        pendingFileCompletes
            .remove("${payload.transferId}/${payload.fileId}")
            ?.complete(payload)
        if (!payload.ok) {
            container.state.updateTransfer(payload.transferId) {
                it.copy(
                    state = TransferState.FAILED,
                    detail = payload.error ?: "The Mac could not save the file"
                )
            }
            return
        }
        markFileComplete(payload.transferId, payload.fileId)
    }

    /**
     * Tracks completed file IDs instead of a counter, because the bulk ack and
     * `file_complete` arrive on different connections and may race.
     */
    private suspend fun cancelTransfer(transferId: String, notifyPeer: Boolean) {
        val current = container.state.transfers.value.firstOrNull { it.id == transferId }
        if (current?.state == TransferState.COMPLETED) return

        cancelledTransfers.add(transferId)
        activeTransferJobs.remove(transferId)?.cancel()
        activeIncomingConnections.remove(transferId)?.let { runCatching { it.close() } }
        pendingResponses.remove(transferId)?.cancel()
        val prefix = "$transferId/"
        pendingFileCompletes.keys.filter { it.startsWith(prefix) }.forEach { key ->
            pendingFileCompletes.remove(key)?.cancel()
        }
        relayFileReceiver.abort(transferId)
        pendingOffers[transferId]?.files?.forEach { file ->
            container.fileTransferService.cleanupPartial(transferId, file.fileId)
        }
        container.fileTransferService.tokenStore.revokeTransfer(transferId)
        container.fileTransferService.unregisterOffer(transferId)
        pendingOffers.remove(transferId)
        offerPurposes.remove(transferId)
        if (cacheStorageFetchTransfers.remove(transferId) ||
            container.storageBridge.hasFetchWaiter(transferId)
        ) {
            container.storageBridge.failFetchWaiter(transferId, CancellationException("Cancelled"))
        }
        clearExplicitDownloadState(transferId)
        outgoingFiles.remove(transferId)
        completedFiles.remove(transferId)
        incomingCompletedBytes.remove(transferId)
        incomingTrackers.remove(transferId)
        cancelProgressNotification(transferId)
        releaseIncomingRelayLock(transferId)

        val wasRelay = relayOfferedTransfers.remove(transferId) ||
            activeOutgoingRelayTransfers.remove(transferId)

        container.state.updateTransfer(transferId) { item ->
            if (item.state == TransferState.COMPLETED) {
                item
            } else {
                item.copy(
                    state = TransferState.CANCELLED,
                    bytesPerSecond = 0L,
                    detail = "Cancelled"
                )
            }
        }

        if (notifyPeer) {
            val payload = FileCancelPayload(transferId = transferId, reason = "user_cancelled")
            if (wasRelay) {
                val relay = relayTransport?.takeIf { it.isConnected }
                if (relay != null) {
                    runCatching { relay.send(ControlEnvelope.create(payload)) }
                } else {
                    sendPayload(payload)
                }
            } else {
                sendPayload(payload)
            }
        }
        yieldRelayIfIdle()
    }

    private fun updateTransferProgress(transferId: String, bytesTransferred: Long, bytesPerSecond: Long) {
        if (transferId in cancelledTransfers) return
        var latestItem: TransferItem? = null
        container.state.updateTransfer(transferId) { item ->
            if (item.state == TransferState.COMPLETED ||
                item.state == TransferState.CANCELLED ||
                item.state == TransferState.FAILED
            ) {
                item
            } else {
                item.copy(
                    state = TransferState.TRANSFERRING,
                    bytesTransferred = bytesTransferred,
                    bytesPerSecond = bytesPerSecond
                ).also { latestItem = it }
            }
        }
        latestItem?.let { postProgressNotification(it) }
    }

    private fun markFileComplete(transferId: String, fileId: String) {
        val completed = completedFiles.getOrPut(transferId) { ConcurrentHashMap.newKeySet() }
        completed.add(fileId)
        val done = completed.size
        var finishedItem: TransferItem? = null
        container.state.updateTransfer(transferId) { item ->
            if (item.state == TransferState.CANCELLED) {
                item
            } else {
                val finished = done >= item.filesTotal
                item.copy(
                    filesDone = done.coerceAtMost(item.filesTotal),
                    state = if (finished) TransferState.COMPLETED else TransferState.TRANSFERRING,
                    bytesTransferred = if (finished) item.totalBytes else item.bytesTransferred,
                    bytesPerSecond = if (finished) 0L else item.bytesPerSecond
                ).also {
                    if (finished && item.state != TransferState.COMPLETED) {
                        finishedItem = it
                    }
                }
            }
        }
        val itemNow = finishedItem
        if (itemNow != null) {
            cancelProgressNotification(transferId)
            if (itemNow.direction == TransferDirection.OUTGOING &&
                notifiedCompletedTransfers.add(transferId)
            ) {
                Haptics.success(this)
                postFileSentNotification(itemNow.title)
            }
        }
        if (done >= (container.state.transfers.value.firstOrNull { it.id == transferId }?.filesTotal ?: 1)) {
            outgoingFiles.remove(transferId)
        }
    }

    private suspend fun sendFiles(uris: List<Uri>, destinationPath: String? = null) {
        val prepared = uris.mapNotNull { prepareOutgoing(it) }
        if (prepared.isEmpty()) {
            container.state.setError("No readable files were selected")
            return
        }
        sendPreparedFiles(prepared, destinationPath = destinationPath, externalStagedFiles = false)
    }

    private suspend fun uploadStagedFile(
        file: File,
        displayName: String,
        destinationPath: String
    ) {
        if (!file.isFile) {
            container.state.setError("Staged upload file is missing")
            return
        }
        val sha256 = try {
            FileTransferService.hashFile(file.toPath())
        } catch (error: Exception) {
            runCatching { file.delete() }
            container.state.setError(error.message ?: "Could not read staged upload")
            return
        }
        val prepared = PreparedFile(
            fileId = UUID.randomUUID().toString(),
            name = FilenameSanitizer.sanitize(displayName.ifEmpty { file.name }),
            size = file.length(),
            sha256 = sha256,
            file = file
        )
        sendPreparedFiles(
            prepared = listOf(prepared),
            destinationPath = destinationPath,
            externalStagedFiles = true
        )
    }

    private suspend fun sendPreparedFiles(
        prepared: List<PreparedFile>,
        destinationPath: String? = null,
        externalStagedFiles: Boolean = false
    ) {
        val mode = container.preferences.transportMode.value
        val initialSession = if (allowsLan(mode)) activeSession() else null
        val initialRelay = if (mode == TransportMode.AUTO || mode == TransportMode.RELAY) {
            relayTransport?.takeIf { it.isConnected }
        } else {
            null
        }
        if (initialSession == null && initialRelay == null) {
            if (externalStagedFiles) {
                prepared.forEach { runCatching { it.file.delete() } }
            } else {
                deleteStagedOutgoingFiles(prepared)
            }
            if (mode == TransportMode.BLUETOOTH || bleTransport?.isConnected == true) {
                container.state.setError("File transfer requires Wi-Fi or Relay")
            } else {
                container.state.setError("Connect to your Mac first")
            }
            return
        }

        val transferId = UUID.randomUUID().toString()
        val title = if (prepared.size == 1) prepared.first().name else "${prepared.size} files"
        val totalBytes = prepared.sumOf { it.size }
        container.state.upsertTransfer(
            TransferItem(
                id = transferId,
                direction = TransferDirection.OUTGOING,
                title = title,
                state = TransferState.WAITING,
                filesTotal = prepared.size,
                totalBytes = totalBytes
            )
        )
        outgoingFiles[transferId] = prepared.associateBy { it.fileId }
        currentCoroutineContext()[Job]?.let { activeTransferJobs[transferId] = it }
        val tracker = TransferProgressTracker(totalBytes) { bytes, rate ->
            updateTransferProgress(transferId, bytes, rate)
        }
        val sentFileIds = ConcurrentHashMap.newKeySet<String>()
        val fileProgress = ConcurrentHashMap<String, Long>()
        var isRelayTransfer = false
        var lastError: Exception? = null
        var succeeded = false

        acquireTransferLocks()
        try {
            for (attempt in 0..RETRY_BACKOFF_MILLIS.size) {
                if (transferId in cancelledTransfers) return

                val activeMode = container.preferences.transportMode.value
                var controlSession: ControlSession?
                var relay: RelayClientTransport?
                if (attempt == 0) {
                    controlSession = initialSession
                    relay = initialRelay
                } else {
                    val retryDetail = "Reconnecting & resuming ($attempt/${RETRY_BACKOFF_MILLIS.size})…"
                    var waitingItem: TransferItem? = null
                    container.state.updateTransfer(transferId) { item ->
                        if (item.state == TransferState.CANCELLED ||
                            item.state == TransferState.COMPLETED
                        ) {
                            item
                        } else {
                            item.copy(
                                state = TransferState.WAITING,
                                bytesPerSecond = 0L,
                                detail = retryDetail
                            ).also { waitingItem = it }
                        }
                    }
                    waitingItem?.let { postProgressNotification(it, detailOverride = retryDetail, force = true) }
                    delay(RETRY_BACKOFF_MILLIS[attempt - 1])
                    if (transferId in cancelledTransfers) return
                    controlSession = if (allowsLan(activeMode)) activeSession() else null
                    relay = if (activeMode == TransportMode.AUTO || activeMode == TransportMode.RELAY) {
                        relayTransport?.takeIf { it.isConnected }
                    } else {
                        null
                    }
                }

                if (controlSession == null && relay == null) {
                    lastError = IOException("Disconnected from your Mac")
                    continue
                }

                val remaining = prepared.filter { it.fileId !in sentFileIds }
                if (remaining.isEmpty()) {
                    succeeded = true
                    break
                }

                val offer = FileOfferPayload(
                    transferId = transferId,
                    files = remaining.map {
                        OfferedFile(fileId = it.fileId, name = it.name, size = it.size, sha256 = it.sha256)
                    },
                    destinationPath = destinationPath
                )
                val response = CompletableDeferred<PacketPayload>()
                pendingResponses[transferId] = response
                isRelayTransfer = controlSession == null
                if (isRelayTransfer) {
                    activeOutgoingRelayTransfers.add(transferId)
                    try {
                        relay!!.send(ControlEnvelope.create(offer))
                    } catch (error: Exception) {
                        pendingResponses.remove(transferId)
                        activeOutgoingRelayTransfers.remove(transferId)
                        lastError = error
                        if (isRetryableTransferError(error) && attempt < RETRY_BACKOFF_MILLIS.size) {
                            continue
                        }
                        failOutgoingTransfer(transferId, error)
                        container.state.setError(error.message ?: "Relay send failed")
                        return
                    }
                } else {
                    val lanSession = controlSession!!
                    activeOutgoingRelayTransfers.remove(transferId)
                    try {
                        lanSession.connection.send(ControlEnvelope.create(offer))
                    } catch (error: Exception) {
                        pendingResponses.remove(transferId)
                        lanSession.connection.close()
                        lastError = error
                        if (isRetryableTransferError(error) && attempt < RETRY_BACKOFF_MILLIS.size) {
                            continue
                        }
                        failOutgoingTransfer(transferId, error)
                        return
                    }
                }

                val reply = withTimeoutOrNull(30_000) { response.await() }
                pendingResponses.remove(transferId)
                if (transferId in cancelledTransfers) return
                if (reply == null) {
                    cancelProgressNotification(transferId)
                    container.state.updateTransfer(transferId) {
                        if (it.state == TransferState.CANCELLED || it.state == TransferState.COMPLETED) {
                            it
                        } else {
                            it.copy(
                                state = TransferState.FAILED,
                                bytesPerSecond = 0L,
                                detail = "The Mac did not answer"
                            )
                        }
                    }
                    notifyTransferFailedOnce(transferId, title, "The Mac did not answer")
                    return
                }

                when (reply) {
                    is FileAcceptPayload -> {
                        var activeItem: TransferItem? = null
                        container.state.updateTransfer(transferId) {
                            if (it.state == TransferState.CANCELLED || it.state == TransferState.COMPLETED) {
                                it
                            } else {
                                it.copy(
                                    state = TransferState.TRANSFERRING,
                                    filesTotal = prepared.size,
                                    detail = null
                                ).also { updated -> activeItem = updated }
                            }
                        }
                        activeItem?.let { postProgressNotification(it, force = true) }

                        if (controlSession != null) {
                            val errors = Collections.synchronizedList(mutableListOf<Exception>())
                            val semaphore = Semaphore(LAN_MAX_CONCURRENT_FILES)
                            val sessionForSend = controlSession
                            coroutineScope {
                                reply.files.map { accepted ->
                                    async {
                                        if (transferId in cancelledTransfers) return@async
                                        if (accepted.fileId in sentFileIds) return@async
                                        val file = outgoingFiles[transferId]?.get(accepted.fileId)
                                            ?: return@async
                                        val resumeOffset = accepted.resumeOffset ?: 0L
                                        fileProgress[accepted.fileId] = resumeOffset
                                        semaphore.withPermit {
                                            if (transferId in cancelledTransfers) return@withPermit
                                            try {
                                                sendOneBulkFile(
                                                    controlSession = sessionForSend,
                                                    transferId = transferId,
                                                    accepted = accepted,
                                                    prepared = file,
                                                    resumeOffset = resumeOffset,
                                                    onProgress = { sent ->
                                                        fileProgress[accepted.fileId] = sent
                                                        tracker.update(fileProgress.values.sum())
                                                    },
                                                    isCancelled = { transferId in cancelledTransfers }
                                                )
                                                sentFileIds.add(accepted.fileId)
                                                fileProgress[accepted.fileId] = file.size
                                                tracker.update(fileProgress.values.sum(), force = true)
                                            } catch (error: Exception) {
                                                if (error is FileTransferException.Cancelled ||
                                                    error is CancellationException ||
                                                    transferId in cancelledTransfers
                                                ) {
                                                    return@withPermit
                                                }
                                                errors.add(error)
                                            }
                                        }
                                    }
                                }.awaitAll()
                            }
                            if (transferId in cancelledTransfers) return
                            if (errors.isEmpty()) {
                                succeeded = true
                                break
                            }
                            val nonRetryable = errors.firstOrNull { !isRetryableTransferError(it) }
                            val chosen = nonRetryable ?: errors.first()
                            lastError = chosen
                            if (nonRetryable == null && attempt < RETRY_BACKOFF_MILLIS.size) {
                                continue
                            }
                            failOutgoingTransfer(transferId, chosen)
                            return
                        } else {
                            try {
                                sendAcceptedFilesOverRelay(
                                    relay = relay!!,
                                    transferId = transferId,
                                    accepted = reply,
                                    tracker = tracker,
                                    sentFileIds = sentFileIds,
                                    fileProgress = fileProgress
                                )
                                succeeded = true
                                break
                            } catch (error: Exception) {
                                if (error is FileTransferException.Cancelled ||
                                    error is CancellationException ||
                                    transferId in cancelledTransfers
                                ) {
                                    return
                                }
                                lastError = error
                                if (isRetryableTransferError(error) &&
                                    attempt < RETRY_BACKOFF_MILLIS.size
                                ) {
                                    continue
                                }
                                failOutgoingTransfer(transferId, error)
                                return
                            }
                        }
                    }

                    is FileRejectPayload -> {
                        val reason = "The Mac declined (${reply.reason.wire})"
                        cancelProgressNotification(transferId)
                        container.state.updateTransfer(transferId) {
                            if (it.state == TransferState.CANCELLED || it.state == TransferState.COMPLETED) {
                                it
                            } else {
                                it.copy(
                                    state = TransferState.FAILED,
                                    bytesPerSecond = 0L,
                                    detail = reason
                                )
                            }
                        }
                        notifyTransferFailedOnce(transferId, title, reason)
                        return
                    }

                    else -> return
                }
            }

            if (succeeded && transferId !in cancelledTransfers) {
                cancelProgressNotification(transferId)
                if (notifiedCompletedTransfers.add(transferId)) {
                    Haptics.success(this)
                    postFileSentNotification(title)
                }
                if (destinationPath != null) {
                    container.storageBridge.invalidateDirectory(destinationPath)
                    if (container.state.macStorage.value.currentPath == destinationPath) {
                        browseMacDirectory(destinationPath)
                    }
                }
            } else if (!succeeded && transferId !in cancelledTransfers) {
                failOutgoingTransfer(
                    transferId,
                    lastError ?: IOException("Transfer failed after retries")
                )
            }
        } catch (error: CancellationException) {
            if (transferId !in cancelledTransfers) throw error
        } finally {
            cancelProgressNotification(transferId)
            activeTransferJobs.remove(transferId)
            pendingResponses.remove(transferId)
            outgoingFiles.remove(transferId)
            cancelledTransfers.remove(transferId)
            notifiedCompletedTransfers.remove(transferId)
            notifiedFailedTransfers.remove(transferId)
            if (externalStagedFiles) {
                prepared.forEach { runCatching { it.file.delete() } }
            } else {
                deleteStagedOutgoingFiles(prepared)
            }
            if (isRelayTransfer) {
                activeOutgoingRelayTransfers.remove(transferId)
                yieldRelayIfIdle()
            }
            releaseTransferLocks()
        }
    }

    private fun failOutgoingTransfer(transferId: String, error: Exception) {
        outgoingFiles.remove(transferId)
        cancelProgressNotification(transferId)
        val detail = error.message ?: "Transfer failed"
        val title = container.state.transfers.value
            .firstOrNull { it.id == transferId }?.title ?: "File"
        var shouldNotify = false
        container.state.updateTransfer(transferId) {
            if (it.state == TransferState.CANCELLED || it.state == TransferState.COMPLETED) {
                it
            } else {
                shouldNotify = true
                it.copy(
                    state = TransferState.FAILED,
                    bytesPerSecond = 0L,
                    detail = detail
                )
            }
        }
        if (shouldNotify) {
            notifyTransferFailedOnce(transferId, title, detail)
        }
    }

    private fun isRetryableTransferError(error: Throwable): Boolean = when (error) {
        is CancellationException,
        is FileTransferException.Cancelled,
        is FileTransferException.HashMismatch,
        is FileTransferException.PeerRejected -> false
        is TlsTransportException,
        is RelayTransportException,
        is IOException,
        is FileTransferException.SizeMismatch -> true
        else -> {
            val msg = error.message.orEmpty()
            msg.contains("disconnect", ignoreCase = true) ||
                msg.contains("not connected", ignoreCase = true) ||
                msg.contains("closed", ignoreCase = true) ||
                msg.contains("timeout", ignoreCase = true) ||
                msg.contains("timed out", ignoreCase = true) ||
                msg.contains("broken pipe", ignoreCase = true) ||
                msg.contains("reset", ignoreCase = true) ||
                msg.contains("stopped acknowledging", ignoreCase = true)
        }
    }

    /** Streams accepted files as [RelayFileChunk]s and waits for each `file_complete`. */
    private suspend fun sendAcceptedFilesOverRelay(
        relay: RelayClientTransport,
        transferId: String,
        accepted: FileAcceptPayload,
        tracker: TransferProgressTracker,
        sentFileIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap()),
        fileProgress: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    ) {
        for (acceptedFile in accepted.files) {
            if (transferId in cancelledTransfers) throw FileTransferException.Cancelled()
            if (acceptedFile.fileId in sentFileIds) continue
            val file = outgoingFiles[transferId]?.get(acceptedFile.fileId) ?: continue
            val resumeOffset = acceptedFile.resumeOffset ?: 0L
            fileProgress[acceptedFile.fileId] = resumeOffset
            val key = "${transferId}/${acceptedFile.fileId}"
            val completion = CompletableDeferred<FileCompletePayload>()
            pendingFileCompletes[key] = completion
            try {
                sendOneRelayFile(
                    relay = relay,
                    transferId = transferId,
                    fileId = acceptedFile.fileId,
                    prepared = file,
                    resumeOffset = resumeOffset,
                    onProgress = { sent ->
                        fileProgress[acceptedFile.fileId] = sent
                        tracker.update(fileProgress.values.sum())
                    }
                )
                val result = withTimeoutOrNull(RELAY_FILE_COMPLETE_TIMEOUT_MILLIS) {
                    completion.await()
                } ?: throw IllegalStateException("The Mac did not confirm the file")
                if (!result.ok) {
                    throw IllegalStateException(result.error ?: "The Mac could not save the file")
                }
                sentFileIds.add(acceptedFile.fileId)
                fileProgress[acceptedFile.fileId] = file.size
                tracker.update(fileProgress.values.sum(), force = true)
            } finally {
                pendingFileCompletes.remove(key)
            }
        }
    }

    private suspend fun sendOneRelayFile(
        relay: RelayClientTransport,
        transferId: String,
        fileId: String,
        prepared: PreparedFile,
        resumeOffset: Long = 0L,
        onProgress: (Long) -> Unit
    ) {
        val transferUuid = UUID.fromString(transferId)
        val fileUuid = UUID.fromString(fileId)
        val size = prepared.file.length()
        if (transferId in cancelledTransfers) throw FileTransferException.Cancelled()
        val startOffset = resumeOffset.coerceIn(0L, size)
        if (size == 0L) {
            relay.sendRawPayload(
                RelayFileChunk(
                    transferId = transferUuid,
                    fileId = fileUuid,
                    offset = 0L,
                    isLastChunk = true,
                    data = ByteArray(0)
                ).encode()
            )
            onProgress(0L)
            relay.flushQueue(RELAY_FILE_COMPLETE_TIMEOUT_MILLIS)
            return
        }
        val inFlightWindows = ArrayDeque<Pair<String, CompletableDeferred<Unit>>>()
        var chunksSincePing = 0

        suspend fun awaitOldestWindow() {
            val (nonce, deferred) = inFlightWindows.removeFirst()
            try {
                withTimeoutOrNull(RELAY_PONG_TIMEOUT_MILLIS) {
                    deferred.await()
                } ?: throw IllegalStateException("Relay peer stopped acknowledging chunks")
            } finally {
                pendingRelayPongs.remove(nonce, deferred)
            }
        }

        try {
            FileChannel.open(prepared.file.toPath(), StandardOpenOption.READ).use { channel ->
                channel.position(startOffset)
                var offset = startOffset
                val buffer = ByteArray(RelayFileChunk.SEND_CHUNK_BYTES)
                val byteBuffer = ByteBuffer.wrap(buffer)
                while (offset < size) {
                    if (transferId in cancelledTransfers) throw FileTransferException.Cancelled()
                    byteBuffer.clear()
                    byteBuffer.limit(minOf(buffer.size.toLong(), size - offset).toInt())
                    val read = channel.read(byteBuffer)
                    if (read <= 0) throw IllegalStateException("Could not read ${prepared.name}")
                    val isLast = offset + read >= size
                    relay.sendRawPayload(
                        RelayFileChunk(
                            transferId = transferUuid,
                            fileId = fileUuid,
                            offset = offset,
                            isLastChunk = isLast,
                            data = buffer.copyOf(read)
                        ).encode()
                    )
                    offset += read
                    onProgress(offset)
                    chunksSincePing += 1
                    if (!isLast && chunksSincePing >= RELAY_WINDOW_CHUNKS) {
                        chunksSincePing = 0
                        val nonce = "rw-${relayWindowNonceCounter.incrementAndGet()}"
                        val deferred = CompletableDeferred<Unit>()
                        pendingRelayPongs[nonce] = deferred
                        try {
                            relay.send(ControlEnvelope.create(PingPayload(nonce)))
                        } catch (error: Exception) {
                            pendingRelayPongs.remove(nonce, deferred)
                            throw error
                        }
                        inFlightWindows.addLast(nonce to deferred)
                        while (inFlightWindows.size >= RELAY_MAX_IN_FLIGHT_WINDOWS) {
                            if (transferId in cancelledTransfers) throw FileTransferException.Cancelled()
                            awaitOldestWindow()
                        }
                    }
                    if (isLast) break
                }
            }
            while (inFlightWindows.isNotEmpty()) {
                if (transferId in cancelledTransfers) throw FileTransferException.Cancelled()
                awaitOldestWindow()
            }
            relay.flushQueue(RELAY_FILE_COMPLETE_TIMEOUT_MILLIS)
        } finally {
            while (inFlightWindows.isNotEmpty()) {
                val (nonce, deferred) = inFlightWindows.removeFirst()
                pendingRelayPongs.remove(nonce, deferred)
                deferred.cancel()
            }
        }
    }

    private suspend fun handleRelayBinaryPayload(data: ByteArray) {
        val chunk = try {
            RelayFileChunk.decode(data)
        } catch (error: Exception) {
            container.state.setError(error.message ?: "Malformed relay file chunk")
            return
        }
        val transferId = chunk.transferId.toString()
        if (transferId in cancelledTransfers) return
        val isClipboardImage = offerPurposes[transferId] == FileTransferPurpose.CLIPBOARD_IMAGE
        val isCacheFetch = transferId in cacheStorageFetchTransfers
        try {
            val tracker = if (isClipboardImage || isCacheFetch) {
                null
            } else {
                val total = container.state.transfers.value
                    .firstOrNull { it.id == transferId }?.totalBytes
                    ?: pendingOffers[transferId]?.files?.sumOf { it.size }
                    ?: 0L
                incomingTrackers.getOrPut(transferId) {
                    TransferProgressTracker(total) { bytes, rate ->
                        updateTransferProgress(transferId, bytes, rate)
                    }
                }
            }
            val completed = relayFileReceiver.ingest(
                chunk,
                container.incomingDirectory.toPath()
            )
            if (tracker != null) {
                val base = incomingCompletedBytes[transferId] ?: 0L
                tracker.update(base + chunk.offset + chunk.data.size, force = chunk.isLastChunk)
            }
            if (completed == null) return

            if (transferId in cancelledTransfers) {
                runCatching { Files.deleteIfExists(completed.path) }
                return
            }

            if (isClipboardImage) {
                completeIncomingClipboardImage(
                    transferId = transferId,
                    fileId = completed.fileId.toString(),
                    source = completed.path.toFile(),
                    sha256 = completed.sha256,
                    overRelay = true
                )
                return
            }

            if (isCacheFetch) {
                completeIncomingStorageFetch(
                    transferId = transferId,
                    fileId = completed.fileId.toString(),
                    source = completed.path.toFile(),
                    sha256 = completed.sha256,
                    overRelay = true
                )
                return
            }

            val source = completed.path.toFile()
            val exported = FileExporter.export(this, source, source.name)
            val mimeType = FileExporter.mimeTypeFor(source.name)
            val cumulative = incomingCompletedBytes.merge(transferId, completed.size, Long::plus)
                ?: completed.size
            container.state.updateTransfer(transferId) { item ->
                if (item.state == TransferState.CANCELLED) {
                    item
                } else {
                    val done = item.filesDone + 1
                    val finished = done >= item.filesTotal
                    item.copy(
                        filesDone = done,
                        state = if (finished) TransferState.COMPLETED else TransferState.TRANSFERRING,
                        bytesTransferred = if (finished) {
                            item.totalBytes
                        } else {
                            maxOf(item.bytesTransferred, cumulative)
                        },
                        bytesPerSecond = if (finished) 0L else item.bytesPerSecond,
                        openedUri = exported?.toString() ?: item.openedUri,
                        mimeType = if (exported != null) mimeType else item.mimeType,
                        detail = exported?.toString() ?: completed.path.parent?.toString()
                    )
                }
            }
            if (exported != null) {
                postFileReceivedNotification(source.name, exported, mimeType)
            }
            val openAfter = explicitStorageDownloads.remove(transferId)
            val downloadedPath = explicitStorageDownloadPaths.remove(transferId)
            if (downloadedPath != null) {
                container.state.updateMacStorage { current ->
                    if (current.activeDownloadPath == downloadedPath) {
                        current.copy(activeDownloadPath = null)
                    } else {
                        current
                    }
                }
            }
            if (openAfter == true && exported != null) {
                openExportedFile(exported, mimeType)
            }
            sendRelayPayload(
                FileCompletePayload(
                    transferId = transferId,
                    fileId = completed.fileId.toString(),
                    ok = true,
                    sha256 = completed.sha256
                )
            )
            finishRelayTransferIfComplete(transferId)
        } catch (error: Exception) {
            if (transferId in cancelledTransfers) return
            if (cacheStorageFetchTransfers.remove(transferId)) {
                pendingOffers.remove(transferId)
                offerPurposes.remove(transferId)
                container.fileTransferService.unregisterOffer(transferId)
                relayFileReceiver.unregisterOffer(chunk.transferId)
                relayOfferedTransfers.remove(transferId)
                container.storageBridge.failFetchWaiter(transferId, error)
                yieldRelayIfIdle()
                return
            }
            clearExplicitDownloadState(transferId)
            val message = error.message ?: "File transfer failed"
            val itemTitle = container.state.transfers.value
                .firstOrNull { it.id == transferId }?.title ?: "File"
            cancelProgressNotification(transferId)
            container.state.setError(message)
            container.state.updateTransfer(transferId) {
                if (it.state == TransferState.CANCELLED || it.state == TransferState.COMPLETED) {
                    it
                } else {
                    it.copy(state = TransferState.FAILED, bytesPerSecond = 0L, detail = message)
                }
            }
            if (!isClipboardImage) {
                notifyTransferFailedOnce(transferId, itemTitle, message)
            }
            try {
                sendRelayPayload(
                    FileCompletePayload(
                        transferId = transferId,
                        fileId = chunk.fileId.toString(),
                        ok = false,
                        error = relayErrorText(message)
                    )
                )
            } catch (_: Exception) {
                // The relay may have dropped; the transfer is already marked failed.
            }
            pendingOffers.remove(transferId)
            offerPurposes.remove(transferId)
            container.fileTransferService.unregisterOffer(transferId)
            relayFileReceiver.unregisterOffer(chunk.transferId)
            relayOfferedTransfers.remove(transferId)
            incomingCompletedBytes.remove(transferId)
            incomingTrackers.remove(transferId)
            releaseIncomingRelayLock(transferId)
            yieldRelayIfIdle()
        }
    }

    private fun finishRelayTransferIfComplete(transferId: String) {
        val item = container.state.transfers.value.firstOrNull { it.id == transferId } ?: return
        if (item.filesDone < item.filesTotal) return
        cancelProgressNotification(transferId)
        if (notifiedCompletedTransfers.add(transferId)) {
            Haptics.success(this)
        }
        pendingOffers.remove(transferId)
        offerPurposes.remove(transferId)
        container.fileTransferService.unregisterOffer(transferId)
        relayFileReceiver.unregisterOffer(UUID.fromString(transferId))
        relayOfferedTransfers.remove(transferId)
        incomingCompletedBytes.remove(transferId)
        incomingTrackers.remove(transferId)
        cancelledTransfers.remove(transferId)
        releaseIncomingRelayLock(transferId)
        yieldRelayIfIdle()
    }

    private suspend fun sendRelayPayload(payload: PacketPayload) {
        val relay = relayTransport?.takeIf { it.isConnected } ?: return
        relay.send(ControlEnvelope.create(payload))
    }

    /** `file_complete.error` is capped at 256 UTF-8 bytes by the protocol. */
    private fun relayErrorText(message: String): String =
        truncateUtf8(message, 256).ifEmpty { "error" }

    private suspend fun sendOneBulkFile(
        controlSession: ControlSession,
        transferId: String,
        accepted: AcceptedFile,
        prepared: PreparedFile,
        resumeOffset: Long = 0L,
        onProgress: (Long) -> Unit,
        isCancelled: () -> Boolean
    ) {
        val endpoint = controlSession.endpoint ?: endpointFor(controlSession.peer.deviceId)
            ?: throw IOException("The Mac is not on this network")
        val connection = TlsClient.connect(
            host = endpoint.first,
            port = endpoint.second,
            identity = container.identity,
            verification = PeerVerification.Trusted(container.trustStore)
        )
        try {
            connection.sendChannel(ChannelDiscriminator.BULK_FILE)
            container.fileTransferService.sendFile(
                source = prepared.file.toPath(),
                transferId = transferId,
                fileId = accepted.fileId,
                transferToken = accepted.transferToken,
                sha256 = prepared.sha256,
                connection = connection,
                resumeOffset = resumeOffset,
                onProgress = onProgress,
                isCancelled = isCancelled
            )
            if (!isCancelled()) {
                markFileComplete(transferId, accepted.fileId)
            }
        } finally {
            connection.close()
        }
    }

    private suspend fun sendClipboardImage(uri: Uri) {
        val mode = container.preferences.transportMode.value
        val controlSession = if (allowsLan(mode)) activeSession() else null
        val relay = if (mode == TransportMode.AUTO || mode == TransportMode.RELAY) {
            relayTransport?.takeIf { it.isConnected }
        } else {
            null
        }
        if (controlSession == null && relay == null) {
            if (mode == TransportMode.BLUETOOTH || bleTransport?.isConnected == true) {
                container.state.setError("Image clipboard requires LAN or Relay")
            } else {
                container.state.setError("Connect to your Mac first")
            }
            return
        }
        if (controlSession != null &&
            controlSession.endpoint == null &&
            endpointFor(controlSession.peer.deviceId) == null
        ) {
            container.state.setError("The Mac is not on this network")
            return
        }

        val encoded = readAndFitClipboardImage(uri)
        if (encoded == null) {
            container.state.setError("Clipboard image could not be read or exceeds 10 MB")
            return
        }
        val (bytes, extension) = encoded
        val transferId = UUID.randomUUID().toString()
        val fileId = UUID.randomUUID().toString()
        val fileName = "clipboard-${System.currentTimeMillis()}.$extension"
        val cachedFile = File(clipboardCacheDir, fileName)
        cachedFile.writeBytes(bytes)
        pruneClipboardCache()

        val sha256 = FileTransferService.hashFile(cachedFile.toPath())
        container.echoGuard.recordHash(sha256)
        container.state.recordClipboardEntry(
            ClipboardHistoryEntry(
                kind = ClipboardEntryKind.IMAGE,
                direction = TransferDirection.OUTGOING,
                imagePath = cachedFile.absolutePath
            )
        )

        val prepared = PreparedFile(
            fileId = fileId,
            name = fileName,
            size = cachedFile.length(),
            sha256 = sha256,
            file = cachedFile
        )
        outgoingFiles[transferId] = mapOf(fileId to prepared)
        val offer = FileOfferPayload(
            transferId = transferId,
            files = listOf(
                OfferedFile(
                    fileId = fileId,
                    name = fileName,
                    size = prepared.size,
                    sha256 = sha256
                )
            ),
            purpose = FileTransferPurpose.CLIPBOARD_IMAGE
        )
        val response = CompletableDeferred<PacketPayload>()
        pendingResponses[transferId] = response
        val isRelayTransfer = controlSession == null

        if (controlSession != null) {
            sendPayload(offer, controlSession)
        } else {
            activeOutgoingRelayTransfers.add(transferId)
            try {
                relay!!.send(ControlEnvelope.create(offer))
            } catch (error: Exception) {
                activeOutgoingRelayTransfers.remove(transferId)
                pendingResponses.remove(transferId)
                outgoingFiles.remove(transferId)
                container.state.setError(error.message ?: "Relay send failed")
                return
            }
        }

        try {
            val reply = withTimeoutOrNull(30_000) { response.await() }
            pendingResponses.remove(transferId)
            if (reply == null) {
                container.state.setError("The Mac did not answer the image clipboard offer")
                return
            }
            when (reply) {
                is FileAcceptPayload -> {
                    val accepted = reply.files.firstOrNull { it.fileId == fileId } ?: return
                    if (controlSession != null) {
                        sendOneBulkFile(
                            controlSession = controlSession,
                            transferId = transferId,
                            accepted = accepted,
                            prepared = prepared,
                            onProgress = {},
                            isCancelled = { false }
                        )
                    } else {
                        val noOpTracker = TransferProgressTracker(prepared.size) { _, _ -> }
                        sendAcceptedFilesOverRelay(relay!!, transferId, reply, noOpTracker)
                    }
                }

                is FileRejectPayload ->
                    container.state.setError("The Mac declined the image clipboard (${reply.reason.wire})")

                else -> Unit
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            container.state.setError(error.message ?: "Image clipboard send failed")
        } finally {
            pendingResponses.remove(transferId)
            outgoingFiles.remove(transferId)
            if (isRelayTransfer) {
                activeOutgoingRelayTransfers.remove(transferId)
                yieldRelayIfIdle()
            }
        }
    }

    private fun readAndFitClipboardImage(uri: Uri): Pair<ByteArray, String>? {
        val mime = contentResolver.getType(uri)?.lowercase().orEmpty()
        val initialExt = when (mime) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "jpg"
        }
        val raw = contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RAW_CLIPBOARD_IMAGE_BYTES) return null
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        } ?: return null

        if (raw.isEmpty()) return null
        if (raw.size <= MAX_CLIPBOARD_IMAGE_BYTES) return raw to initialExt

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while ((bounds.outWidth / sampleSize) > 2560 || (bounds.outHeight / sampleSize) > 2560) {
            sampleSize *= 2
        }
        var bitmap = BitmapFactory.decodeByteArray(
            raw,
            0,
            raw.size,
            BitmapFactory.Options().apply { inSampleSize = sampleSize }
        ) ?: return null

        try {
            if (initialExt == "png") {
                val pngBytes = compressBitmap(bitmap, Bitmap.CompressFormat.PNG, 100)
                if (pngBytes.size <= MAX_CLIPBOARD_IMAGE_BYTES) return pngBytes to "png"
            }
            for (scaleStep in 0..3) {
                for (quality in intArrayOf(90, 80, 70, 60, 50, 40)) {
                    val jpgBytes = compressBitmap(bitmap, Bitmap.CompressFormat.JPEG, quality)
                    if (jpgBytes.size <= MAX_CLIPBOARD_IMAGE_BYTES) return jpgBytes to "jpg"
                }
                if (scaleStep < 3) {
                    val nextWidth = (bitmap.width * 0.75f).toInt().coerceAtLeast(1)
                    val nextHeight = (bitmap.height * 0.75f).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(bitmap, nextWidth, nextHeight, true)
                    if (scaled !== bitmap) bitmap.recycle()
                    bitmap = scaled
                }
            }
            return null
        } finally {
            bitmap.recycle()
        }
    }

    private fun compressBitmap(
        bitmap: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int
    ): ByteArray = ByteArrayOutputStream().use { out ->
        bitmap.compress(format, quality, out)
        out.toByteArray()
    }

    private fun prepareOutgoing(uri: Uri): PreparedFile? {
        val name = displayName(uri) ?: "shared_file"
        val directory = outgoingDir.apply { mkdirs() }
        val target = FilenameSanitizer
            .availablePath(FilenameSanitizer.sanitize(name), directory.toPath())
            .toFile()
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            contentResolver.openInputStream(uri)?.use { rawInput ->
                DigestInputStream(rawInput, digest).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            } ?: return null
        } catch (_: Exception) {
            target.delete()
            return null
        }
        return PreparedFile(
            fileId = UUID.randomUUID().toString(),
            name = target.name,
            size = target.length(),
            sha256 = Hex.encode(digest.digest()),
            file = target
        )
    }

    private fun deleteStagedOutgoingFiles(files: List<PreparedFile>) {
        val stagingRoot = outgoingDir.canonicalFile
        for (prepared in files) {
            runCatching {
                if (prepared.file.canonicalFile.parentFile == stagingRoot) {
                    prepared.file.delete()
                }
            }
        }
    }

    private fun pruneOutgoingCache() {
        runCatching {
            val directory = outgoingDir
            if (!directory.isDirectory) return
            directory.listFiles()?.forEach { file ->
                if (file.isFile) runCatching { file.delete() }
            }
        }
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            return uri.lastPathSegment
        }
        return contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    // MARK: Commands

    private suspend fun handleCommand(command: ServiceCommand) {
        when (command) {
            is ServiceCommand.Send -> {
                val payload = command.payload
                if (payload is ClipboardSetPayload) {
                    container.echoGuard.record(payload.text)
                    recordTextClipboardHistory(payload.text, TransferDirection.OUTGOING)
                }
                when (payload) {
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
                    }

                    else -> sendPayload(payload)
                }
            }

            is ServiceCommand.SendFiles -> scope.launch {
                runCatching { sendFiles(command.uris) }
                    .onFailure { container.state.setError(it.message ?: "File send failed") }
            }

            is ServiceCommand.SendClipboardImage -> scope.launch {
                runCatching { sendClipboardImage(command.uri) }
                    .onFailure { container.state.setError(it.message ?: "Image clipboard send failed") }
            }
            is ServiceCommand.AcceptFileOffer -> acceptFileOffer(command.transferId)
            is ServiceCommand.DeclineFileOffer -> declineFileOffer(command.transferId)
            is ServiceCommand.CancelTransfer -> cancelTransfer(command.transferId, notifyPeer = true)
            is ServiceCommand.Connect -> {
                if (!allowsLan() || activeSession() != null) return
                val device = container.state.discoveredDevices.value
                    .firstOrNull { it.deviceId == command.deviceId }
                if (device == null && container.trustStore.peer(command.deviceId) == null) {
                    container.state.setError("That Mac is not on this network")
                    return
                }
                scope.launch {
                    try {
                        openControlSession(command.deviceId, command.host to command.port)
                    } catch (_: Exception) {
                        // The Mac may be busy pairing.
                    }
                }
            }

            is ServiceCommand.Disconnect -> disconnect(command.deviceId)
            ServiceCommand.RefreshTransports -> updateOffLanTransports()
            is ServiceCommand.SetTransportMode -> {
                container.preferences.setTransportMode(command.mode)
                updateOffLanTransports()
                if (command.mode == TransportMode.LAN || command.mode == TransportMode.AUTO) {
                    checkLanNow()
                }
            }

            ServiceCommand.CheckLanNow -> checkLanNow()
            ServiceCommand.StopRinging -> stopRinging(notifyPeer = true)
            is ServiceCommand.SearchMacFiles -> searchMacFiles(command.query)
            is ServiceCommand.FetchMacFile -> fetchMacFile(command.resultId)
            ServiceCommand.ClearMacFileSearch -> container.state.clearMacFileSearch()
            is ServiceCommand.BrowseMacDirectory -> browseMacDirectory(command.path, command.includeHidden)
            is ServiceCommand.DownloadMacFile -> downloadMacFile(
                command.path,
                command.name,
                command.openAfterDownload
            )
            is ServiceCommand.CreateMacFolder -> createMacFolder(command.parentPath, command.name)
            is ServiceCommand.UploadFilesToMacPath -> scope.launch {
                runCatching { sendFiles(command.uris, command.destinationPath) }
                    .onFailure { container.state.setError(it.message ?: "File upload failed") }
            }
            is ServiceCommand.UploadStagedFileToMacPath -> scope.launch {
                runCatching {
                    uploadStagedFile(command.file, command.displayName, command.destinationPath)
                }.onFailure { container.state.setError(it.message ?: "File upload failed") }
            }
            ServiceCommand.RequestMacRemoteCapabilities -> sendRemoteCapabilitiesRequest()
            is ServiceCommand.SendRemoteSystemControl ->
                sendRemoteSystemControl(command.command, command.label)
            is ServiceCommand.SendRemoteInput ->
                runCatching { sendPayload(command.payload) }
            is ServiceCommand.RunRemoteAction -> runRemoteAction(command)
            ServiceCommand.ClearRemoteFeedback -> container.state.clearMacRemoteFeedback()
        }
    }

    private suspend fun browseMacDirectory(path: String?, includeHidden: Boolean = false) {
        val targetPath = path.orEmpty()
        if (!hasAnyLink()) {
            container.state.setMacStorage(
                MacStorageState(
                    currentPath = targetPath,
                    error = "Connect to your Mac to browse files"
                )
            )
            return
        }
        val requestId = UUID.randomUUID().toString()
        activeBrowseRequestId = requestId
        container.state.updateMacStorage { current ->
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
                container.state.updateMacStorage { current ->
                    current.copy(loading = false, error = "Couldn't reach your Mac")
                }
            }
            return
        }
        scope.launch {
            delay(SEARCH_TIMEOUT_MILLIS)
            if (activeBrowseRequestId == requestId && container.state.macStorage.value.loading) {
                container.state.updateMacStorage { current ->
                    current.copy(loading = false, error = "Your Mac didn't respond")
                }
            }
        }
    }

    private suspend fun downloadMacFile(
        path: String,
        name: String,
        openAfterDownload: Boolean
    ) {
        if (!hasAnyLink()) {
            container.state.setError("Connect to your Mac first")
            return
        }
        val requestId = UUID.randomUUID().toString()
        val transferId = UUID.randomUUID().toString()
        explicitStorageDownloads[transferId] = openAfterDownload
        explicitStorageDownloadPaths[transferId] = path
        explicitStorageDownloadRequestIds[requestId] = transferId
        container.state.updateMacStorage { it.copy(activeDownloadPath = path, error = null) }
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
            container.state.setError("Couldn't reach your Mac")
        } else {
            scope.launch {
                delay(FETCH_WATCHDOG_MILLIS)
                if (explicitStorageDownloadRequestIds.remove(requestId) != null &&
                    !pendingOffers.containsKey(transferId) &&
                    container.state.macStorage.value.activeDownloadPath == path
                ) {
                    clearExplicitDownloadState(transferId)
                    container.state.setError("Your Mac didn't start sending $name")
                }
            }
        }
    }

    private suspend fun createMacFolder(parentPath: String, name: String) {
        if (!hasAnyLink()) {
            container.state.setError("Connect to your Mac first")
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
            container.state.setError("Couldn't reach your Mac")
        }
    }

    private fun handleFsListResponse(payload: FsListResponsePayload) {
        container.storageBridge.onListResponse(payload)
        if (payload.requestId == activeBrowseRequestId) {
            container.state.updateMacStorage { current ->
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

    private fun handleFsOpResponse(payload: FsOpResponsePayload) {
        container.storageBridge.onOpResponse(payload)
        if (!payload.ok) {
            val failedTransferId = explicitStorageDownloadRequestIds.remove(payload.requestId)
            if (failedTransferId != null) {
                clearExplicitDownloadState(failedTransferId)
                container.state.setError(payload.error ?: "Couldn't download file from Mac")
            }
        }
        val mkdirParent = activeMkdirRequests.remove(payload.requestId)
        if (mkdirParent != null) {
            if (payload.ok) {
                container.storageBridge.invalidateDirectory(mkdirParent)
                if (container.state.macStorage.value.currentPath == mkdirParent) {
                    scope.launch { browseMacDirectory(mkdirParent) }
                }
            } else {
                container.state.setError(payload.error ?: "Couldn't create folder on Mac")
            }
        }
    }

    private suspend fun searchMacFiles(rawQuery: String) {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return
        val query = truncateUtf8(trimmed, 256)
        if (container.state.connection.value !is ConnectionState.Connected) {
            container.state.setMacFileSearch(
                MacFileSearchState(
                    query = query,
                    error = "Connect to your Mac first",
                    hasSearched = true
                )
            )
            return
        }
        val requestId = UUID.randomUUID().toString()
        container.state.setMacFileSearch(
            MacFileSearchState(
                query = query,
                requestId = requestId,
                searching = true,
                results = emptyList(),
                error = null,
                hasSearched = true
            )
        )
        try {
            sendPayload(FileSearchRequestPayload(requestId, query, limit = 15))
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            container.state.updateMacFileSearch { current ->
                if (current.requestId == requestId) {
                    current.copy(searching = false, error = "Couldn't reach your Mac")
                } else {
                    current
                }
            }
            return
        }
        scope.launch {
            delay(SEARCH_TIMEOUT_MILLIS)
            container.state.updateMacFileSearch { current ->
                if (current.requestId == requestId && current.searching) {
                    current.copy(
                        searching = false,
                        error = "Your Mac didn't answer. Make sure AirBridge is running " +
                            "there and Remote File Search is on."
                    )
                } else {
                    current
                }
            }
        }
    }

    private suspend fun fetchMacFile(resultId: String) {
        val requestedName = container.state.macFileSearch.value.results
            .firstOrNull { it.resultId == resultId }?.name
        val requestedAt = System.currentTimeMillis()
        container.state.updateMacFileSearch { current ->
            current.copy(
                requestedResultIds = current.requestedResultIds + resultId,
                declinedResultIds = current.declinedResultIds - resultId,
                awaitingApprovalResultIds = current.awaitingApprovalResultIds - resultId
            )
        }
        // Registered before sending so a fast awaiting_approval reply can extend it.
        val token = fetchWatchTokenCounter.incrementAndGet()
        val initialWatch = FetchWatch(token, requestedAt + FETCH_WATCHDOG_MILLIS)
        fetchWatches[resultId] = initialWatch
        try {
            sendPayload(FileFetchRequestPayload(resultId))
        } catch (error: Exception) {
            fetchWatches.remove(resultId, initialWatch)
            if (error is CancellationException) throw error
            container.state.updateMacFileSearch { current ->
                if (resultId in current.requestedResultIds) {
                    current.copy(
                        requestedResultIds = current.requestedResultIds - resultId,
                        error = "Couldn't reach your Mac"
                    )
                } else {
                    current
                }
            }
            return
        }
        scope.launch {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (hasIncomingTransfer(requestedName, requestedAt)) {
                    container.state.updateMacFileSearch { current ->
                        current.copy(
                            requestedResultIds = current.requestedResultIds - resultId,
                            awaitingApprovalResultIds =
                                current.awaitingApprovalResultIds - resultId
                        )
                    }
                    fetchWatches[resultId]?.takeIf { it.token == token }?.let {
                        fetchWatches.remove(resultId, it)
                    }
                    return@launch
                }
                val watch = fetchWatches[resultId]
                if (watch == null || watch.token != token) return@launch
                if (System.currentTimeMillis() >= watch.deadline) break
                delay(FETCH_WATCHDOG_POLL_MILLIS)
            }
            if (hasIncomingTransfer(requestedName, requestedAt)) {
                container.state.updateMacFileSearch { current ->
                    current.copy(
                        requestedResultIds = current.requestedResultIds - resultId,
                        awaitingApprovalResultIds = current.awaitingApprovalResultIds - resultId
                    )
                }
            } else {
                container.state.updateMacFileSearch { current ->
                    if (resultId in current.requestedResultIds ||
                        resultId in current.awaitingApprovalResultIds
                    ) {
                        val error = if (resultId in current.awaitingApprovalResultIds) {
                            "Your Mac didn't answer in time."
                        } else {
                            "Your Mac didn't send the file. Results expire after " +
                                "10 minutes — search again."
                        }
                        current.copy(
                            requestedResultIds = current.requestedResultIds - resultId,
                            awaitingApprovalResultIds =
                                current.awaitingApprovalResultIds - resultId,
                            error = error
                        )
                    } else {
                        current
                    }
                }
            }
            fetchWatches[resultId]?.takeIf { it.token == token }?.let {
                fetchWatches.remove(resultId, it)
            }
        }
    }

    private fun handleFetchStatus(payload: FileFetchStatusPayload) {
        val resultId = payload.resultId
        if (resultId !in container.state.macFileSearch.value.requestedResultIds) return
        when (payload.status) {
            FileFetchStatus.AWAITING_APPROVAL -> {
                container.state.updateMacFileSearch { current ->
                    current.copy(
                        awaitingApprovalResultIds = current.awaitingApprovalResultIds + resultId
                    )
                }
                fetchWatches.computeIfPresent(resultId) { _, watch ->
                    watch.copy(deadline = System.currentTimeMillis() + FETCH_APPROVAL_WAIT_MILLIS)
                }
            }

            FileFetchStatus.DENIED -> {
                fetchWatches.remove(resultId)
                container.state.updateMacFileSearch { current ->
                    current.copy(
                        requestedResultIds = current.requestedResultIds - resultId,
                        awaitingApprovalResultIds = current.awaitingApprovalResultIds - resultId,
                        declinedResultIds = current.declinedResultIds + resultId
                    )
                }
            }

            FileFetchStatus.UNAVAILABLE -> {
                fetchWatches.remove(resultId)
                container.state.updateMacFileSearch { current ->
                    current.copy(
                        requestedResultIds = current.requestedResultIds - resultId,
                        awaitingApprovalResultIds = current.awaitingApprovalResultIds - resultId,
                        error = "Your Mac can't send that file now. Search again."
                    )
                }
            }
        }
    }

    private fun hasIncomingTransfer(fileName: String?, requestedAt: Long): Boolean {
        if (fileName == null) return false
        return container.state.transfers.value.any { item ->
            item.direction == TransferDirection.INCOMING &&
                item.title == fileName &&
                item.updatedAt >= requestedAt
        }
    }

    private suspend fun sendRemoteCapabilitiesRequest() {
        if (container.state.connection.value !is ConnectionState.Connected) return
        runCatching { sendPayload(RemoteCapabilitiesRequestPayload) }
    }

    private suspend fun sendRemoteSystemControl(command: RemoteSystemCommand, label: String) {
        val requestId = UUID.randomUUID().toString()
        if (container.state.connection.value !is ConnectionState.Connected) {
            container.state.updateMacRemote { current ->
                current.copy(
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = label,
                        status = RemoteResultStatus.FAILED,
                        output = "Connect to your Mac first"
                    )
                )
            }
            return
        }
        val payload = RemoteSystemControlPayload(requestId = requestId, command = command)
        sendTrackedRemoteRequest(requestId = requestId, label = label, payload = payload)
    }

    private suspend fun runRemoteAction(command: ServiceCommand.RunRemoteAction) {
        val requestId = UUID.randomUUID().toString()
        if (container.state.connection.value !is ConnectionState.Connected) {
            container.state.updateMacRemote { current ->
                current.copy(
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = command.label,
                        status = RemoteResultStatus.FAILED,
                        output = "Connect to your Mac first"
                    )
                )
            }
            return
        }
        val trimmedVoice = command.voiceQuery?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { truncateUtf8(it, 256) }
        val trimmedRaw = command.rawCommand?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { truncateUtf8(it, 512) }
        val payload = runCatching {
            RemoteActionRunPayload(
                requestId = requestId,
                actionId = command.actionId,
                voiceQuery = trimmedVoice,
                rawCommand = trimmedRaw
            )
        }.getOrElse { error ->
            container.state.updateMacRemote { current ->
                current.copy(
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = command.label,
                        status = RemoteResultStatus.FAILED,
                        output = error.message ?: "Invalid action request"
                    )
                )
            }
            return
        }
        sendTrackedRemoteRequest(requestId = requestId, label = command.label, payload = payload)
    }

    private suspend fun sendTrackedRemoteRequest(
        requestId: String,
        label: String,
        payload: dev.airbridge.core.PacketPayload
    ) {
        container.state.updateMacRemote { current ->
            current.copy(pendingLabels = current.pendingLabels + (requestId to label))
        }
        scheduleRemoteTimeout(requestId, REMOTE_INITIAL_TIMEOUT_MILLIS)
        try {
            sendPayload(payload)
        } catch (error: Exception) {
            remoteTimeouts.remove(requestId)?.cancel()
            if (error is CancellationException) throw error
            container.state.updateMacRemote { current ->
                current.copy(
                    pendingLabels = current.pendingLabels - requestId,
                    awaitingApprovalIds = current.awaitingApprovalIds - requestId,
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = label,
                        status = RemoteResultStatus.FAILED,
                        output = error.message ?: "Couldn't reach your Mac"
                    )
                )
            }
        }
    }

    private fun handleRemoteResult(payload: RemoteResultPayload) {
        val requestId = payload.requestId
        if (payload.status == RemoteResultStatus.AWAITING_APPROVAL) {
            container.state.updateMacRemote { current ->
                current.copy(awaitingApprovalIds = current.awaitingApprovalIds + requestId)
            }
            scheduleRemoteTimeout(requestId, REMOTE_APPROVAL_TIMEOUT_MILLIS)
        } else {
            remoteTimeouts.remove(requestId)?.cancel()
            container.state.updateMacRemote { current ->
                val label = current.pendingLabels[requestId] ?: "Remote command"
                current.copy(
                    pendingLabels = current.pendingLabels - requestId,
                    awaitingApprovalIds = current.awaitingApprovalIds - requestId,
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = label,
                        status = payload.status,
                        output = payload.output,
                        exitCode = payload.exitCode
                    )
                )
            }
        }
    }

    private fun scheduleRemoteTimeout(requestId: String, delayMillis: Long) {
        val job = scope.launch {
            delay(delayMillis)
            currentCoroutineContext().ensureActive()
            val self = currentCoroutineContext()[Job]
            if (self != null && !remoteTimeouts.remove(requestId, self)) {
                return@launch
            }
            container.state.updateMacRemote { current ->
                if (requestId !in current.pendingLabels &&
                    requestId !in current.awaitingApprovalIds
                ) {
                    current
                } else {
                    val label = current.pendingLabels[requestId] ?: "Remote command"
                    current.copy(
                        pendingLabels = current.pendingLabels - requestId,
                        awaitingApprovalIds = current.awaitingApprovalIds - requestId,
                        lastFeedback = RemoteFeedback(
                            requestId = requestId,
                            label = label,
                            status = RemoteResultStatus.FAILED,
                            output = "Your Mac didn't answer"
                        )
                    )
                }
            }
        }
        remoteTimeouts.put(requestId, job)?.cancel()
    }

    private fun handleOpenUrl(payload: OpenUrlPayload) {
        if (!OpenUrlPayload.isValidHttpUrl(payload.url)) return
        val uri = runCatching { Uri.parse(payload.url) }.getOrNull() ?: return
        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(viewIntent) }
        postLinkNotification(payload, viewIntent)
    }

    private fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun acquireTransferLocks() {
        synchronized(transferLockMonitor) {
            if (transferLockRefCount.incrementAndGet() == 1) {
                runCatching { transferWakeLock.acquire(TRANSFER_WAKELOCK_TIMEOUT_MILLIS) }
                runCatching { transferWifiLock.acquire() }
            }
        }
    }

    private fun releaseTransferLocks() {
        synchronized(transferLockMonitor) {
            val current = transferLockRefCount.get()
            if (current <= 0) return
            if (transferLockRefCount.decrementAndGet() == 0) {
                runCatching { if (transferWakeLock.isHeld) transferWakeLock.release() }
                runCatching { if (transferWifiLock.isHeld) transferWifiLock.release() }
            }
        }
    }

    private fun releaseAllTransferLocks() {
        synchronized(transferLockMonitor) {
            incomingRelayLockIds.clear()
            transferLockRefCount.set(0)
            runCatching { if (transferWakeLock.isHeld) transferWakeLock.release() }
            runCatching { if (transferWifiLock.isHeld) transferWifiLock.release() }
        }
    }

    private fun acquireIncomingRelayLock(transferId: String) {
        if (incomingRelayLockIds.add(transferId)) {
            acquireTransferLocks()
        }
    }

    private fun releaseIncomingRelayLock(transferId: String) {
        if (incomingRelayLockIds.remove(transferId)) {
            releaseTransferLocks()
        }
    }

    private fun releaseAllIncomingRelayLocks() {
        val ids = incomingRelayLockIds.toList()
        for (id in ids) {
            releaseIncomingRelayLock(id)
        }
    }

    private fun formatTransferBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }

    private fun postProgressNotification(
        item: TransferItem,
        detailOverride: String? = null,
        force: Boolean = false
    ) {
        if (!canPostNotifications()) return
        val now = System.nanoTime()
        val last = lastProgressNotificationNanos[item.id] ?: 0L
        if (!force && now - last < PROGRESS_NOTIFICATION_THROTTLE_NANOS) return
        lastProgressNotificationNanos[item.id] = now

        val notificationId = progressNotificationIds.computeIfAbsent(item.id) {
            progressNotificationIdCounter.getAndIncrement()
        }
        val verb = if (item.direction == TransferDirection.OUTGOING) "Sending" else "Receiving"
        val title = "$verb ${item.title}"
        val indeterminate = item.totalBytes <= 0L
        val pct = if (!indeterminate) {
            ((item.bytesTransferred.toDouble() / item.totalBytes.toDouble()) * 100.0)
                .toInt()
                .coerceIn(0, 100)
        } else {
            0
        }
        val text = detailOverride ?: buildString {
            if (!indeterminate) {
                append(pct)
                append("% · ")
                append(formatTransferBytes(item.bytesTransferred))
                append(" / ")
                append(formatTransferBytes(item.totalBytes))
            } else {
                append(formatTransferBytes(item.bytesTransferred))
            }
            if (item.bytesPerSecond > 0L) {
                append(" · ")
                append(formatTransferBytes(item.bytesPerSecond))
                append("/s")
            }
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            notificationId,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelIntent = Intent(this, AirBridgeService::class.java).apply {
            action = ACTION_CANCEL_TRANSFER
            putExtra(EXTRA_TRANSFER_ID, item.id)
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            notificationId,
            cancelIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, TRANSFER_PROGRESS_CHANNEL_ID)
            .setSmallIcon(dev.airbridge.app.R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Cancel", cancelPendingIntent)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post progress notification", error)
        }
    }

    private fun cancelProgressNotification(transferId: String) {
        lastProgressNotificationNanos.remove(transferId)
        val notificationId = progressNotificationIds.remove(transferId) ?: return
        runCatching { NotificationManagerCompat.from(this).cancel(notificationId) }
    }

    private fun notifyTransferFailedOnce(transferId: String, title: String, detail: String?) {
        if (!notifiedFailedTransfers.add(transferId)) return
        Haptics.error(this)
        postTransferFailedNotification(title, detail)
    }

    private fun postFileSentNotification(displayName: String) {
        if (!canPostNotifications()) return
        val notificationId = transferNotificationId.getAndIncrement()
        val pendingIntent = PendingIntent.getActivity(
            this,
            notificationId,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, TRANSFERS_CHANNEL_ID)
            .setSmallIcon(dev.airbridge.app.R.drawable.ic_notification)
            .setContentTitle("Sent $displayName to Mac")
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post sent notification", error)
        }
    }

    private fun postTransferFailedNotification(title: String, detail: String?) {
        if (!canPostNotifications()) return
        val notificationId = transferNotificationId.getAndIncrement()
        val pendingIntent = PendingIntent.getActivity(
            this,
            notificationId,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, TRANSFERS_CHANNEL_ID)
            .setSmallIcon(dev.airbridge.app.R.drawable.ic_notification)
            .setContentTitle("Transfer failed: $title")
            .setContentText(detail ?: "Could not complete transfer")
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post failure notification", error)
        }
    }

    private fun postLinkNotification(payload: OpenUrlPayload, viewIntent: Intent) {
        if (!canPostNotifications()) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            LINKS_CHANNEL_ID,
            "Links from Mac",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Links sent from your paired Mac"
        }
        manager.createNotificationChannel(channel)

        val notificationId = linkNotificationId.getAndIncrement()
        val pendingIntent = PendingIntent.getActivity(
            this,
            notificationId,
            viewIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, LINKS_CHANNEL_ID)
            .setSmallIcon(dev.airbridge.app.R.drawable.ic_notification)
            .setContentTitle("Link from Mac")
            .setContentText(payload.title ?: payload.url)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post link notification", error)
        }
    }

    private fun postFileReceivedNotification(displayName: String, uri: Uri, mimeType: String) {
        if (!canPostNotifications()) {
            return
        }
        val openIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val notificationId = transferNotificationId.getAndIncrement()
        val pendingIntent = PendingIntent.getActivity(
            this,
            notificationId,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, TRANSFERS_CHANNEL_ID)
            .setSmallIcon(dev.airbridge.app.R.drawable.ic_notification)
            .setContentTitle("Received from Mac")
            .setContentText(displayName)
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post transfer notification", error)
        }
    }

    private fun handleRingDevice(payload: RingDevicePayload) {
        when (payload.action) {
            RingAction.START -> {
                container.state.setRinging(true)
                phoneRinger.start {
                    container.state.setRinging(false)
                    scope.launch { sendPayload(RingDevicePayload(RingAction.STOP)) }
                }
            }

            RingAction.STOP -> stopRinging(notifyPeer = false)
        }
    }

    private fun stopRinging(notifyPeer: Boolean) {
        phoneRinger.stop()
        container.state.setRinging(false)
        if (notifyPeer) {
            scope.launch { sendPayload(RingDevicePayload(RingAction.STOP)) }
        }
    }

    private fun checkLanNow() {
        if (!allowsLan() || activeSession() != null) return
        scope.launch {
            restartMdnsDiscovery()
            sendLanEndpointHintToOffLanTransports()
            attemptLanUpgrade(ignoreCooldown = true)
        }
    }

    private fun disconnect(deviceId: String) {
        synchronized(sessionLock) {
            val current = session
            if (current != null && current.peer.deviceId == deviceId) {
                current.connection.close()
                session = null
            }
        }
        refreshConnectionState()
        updateOffLanTransports()
    }

    companion object {
        private const val TAG = "AirBridgeService"
        const val CHANNEL_ID = "airbridge_connection"
        const val LINKS_CHANNEL_ID = "airbridge_links"
        const val TRANSFERS_CHANNEL_ID = "airbridge_transfers"
        const val TRANSFER_PROGRESS_CHANNEL_ID = "airbridge_transfer_progress"
        const val NOTIFICATION_ID = 41
        private const val LINK_NOTIFICATION_ID_BASE = 100
        private const val TRANSFER_NOTIFICATION_ID_BASE = 200
        private const val PROGRESS_NOTIFICATION_ID_BASE = 1000
        private const val PROGRESS_THROTTLE_NANOS = 150_000_000L
        private const val PROGRESS_NOTIFICATION_THROTTLE_NANOS = 400_000_000L
        const val ACTION_STOP_RING = "dev.airbridge.app.action.STOP_RING"
        const val ACTION_CANCEL_TRANSFER = "dev.airbridge.app.action.CANCEL_TRANSFER"
        const val EXTRA_TRANSFER_ID = "transfer_id"
        private const val CLIPBOARD_LABEL = "AirBridge"
        private const val CLIPBOARD_IMAGE_LABEL = "AirBridge Image"
        private const val MAX_CLIPBOARD_IMAGE_BYTES = 10 * 1024 * 1024
        private const val MAX_RAW_CLIPBOARD_IMAGE_BYTES = 50 * 1024 * 1024
        private const val MAX_CLIPBOARD_CACHE_FILES = 20
        private const val MISSING_RELAY_URL_ERROR = "Set a Relay URL in Settings first"
        private const val RELAY_FILE_COMPLETE_TIMEOUT_MILLIS = 120_000L
        // 960 KiB relay chunks: 4 chunks = 3.75 MiB per window, 3 windows = 11.25 MiB in flight.
        private const val RELAY_WINDOW_CHUNKS = 4
        private const val RELAY_MAX_IN_FLIGHT_WINDOWS = 3
        private const val RELAY_PONG_TIMEOUT_MILLIS = 45_000L
        private const val LAN_MAX_CONCURRENT_FILES = 2
        private val RETRY_BACKOFF_MILLIS = longArrayOf(1_500L, 3_000L, 5_000L)
        private const val TRANSFER_WAKELOCK_TIMEOUT_MILLIS = 900_000L
        private const val LAN_KEEPALIVE_INTERVAL_MILLIS = 10_000L
        private const val LAN_INACTIVITY_TIMEOUT_MILLIS = 25_000L
        private const val LAN_RECEIVE_TIMEOUT_MILLIS = 30_000
        private const val OFF_LAN_KEEPALIVE_INTERVAL_MILLIS = 30_000L
        private const val LAN_UPGRADE_CHECK_INTERVAL_MILLIS = 15_000L
        private const val LAN_UPGRADE_COOLDOWN_MILLIS = 8_000L
        private const val LAN_PROBE_TIMEOUT_MILLIS = 2_000
        private const val SEARCH_TIMEOUT_MILLIS = 15_000L
        private const val FETCH_WATCHDOG_MILLIS = 20_000L
        private const val FETCH_WATCHDOG_POLL_MILLIS = 500L
        private const val FETCH_APPROVAL_WAIT_MILLIS = 90_000L
        private const val REMOTE_INITIAL_TIMEOUT_MILLIS = 20_000L
        private const val REMOTE_APPROVAL_TIMEOUT_MILLIS = 90_000L
        private const val OUTBOX_LIMIT = 64
        private const val MISSED_CALLS_REQUEST_WAIT_MILLIS = 5_000L
        private const val OUTBOX_CLIPBOARD_TTL_MILLIS = 2 * 60_000L
        private const val OUTBOX_NOTIFICATION_TTL_MILLIS = 10 * 60_000L
        private const val RECONNECT_NUDGE_INTERVAL_MILLIS = 30_000L
        private const val RECONNECT_WAKELOCK_MILLIS = 30_000L

        fun start(context: Context) {
            val intent = Intent(context, AirBridgeService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Starts the relay from an entry point that is not the UI: the notification listener
         * (rebound by Android after a crash, force-stop or update), boot or an app update.
         * Does nothing until a Mac is paired. Android 12+ refuses a background foreground-service
         * start unless an exemption applies (battery optimization off, boot, update), so a refusal
         * is logged instead of thrown.
         */
        fun startFromBackground(context: Context, reason: String) {
            val container = (context.applicationContext as AirBridgeApplication).container
            if (container.state.serviceRunning.value) return
            if (container.state.trustedPeers.value.isEmpty()) return
            try {
                start(context)
                Log.i(TAG, "started the relay ($reason)")
            } catch (error: Exception) {
                Log.w(TAG, "could not start the relay ($reason)", error)
            }
        }
    }
}
