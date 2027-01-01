package dev.airbridge.app

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import dev.airbridge.app.storage.MacStorageBridge
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.ChannelDiscriminator
import dev.airbridge.core.ClipboardEchoGuard
import dev.airbridge.core.ControlEnvelope
import dev.airbridge.core.DeviceIdentity
import dev.airbridge.core.DeviceOs
import dev.airbridge.core.FileTransferService
import dev.airbridge.core.FileTrustStore
import dev.airbridge.core.PairAcceptPayload
import dev.airbridge.core.PairRejectPayload
import dev.airbridge.core.PairRequestPayload
import dev.airbridge.core.PairingUri
import dev.airbridge.core.PeerVerification
import dev.airbridge.core.TlsClient
import dev.airbridge.core.TrustedPeer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom
import java.util.UUID

class PairingFailedException(message: String) : Exception(message)

/**
 * Application-wide dependency graph. It survives activity recreation and is shared by the
 * foreground service, the notification listener, the tile and the Compose UI.
 */
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext

    val state = AirBridgeState()
    val preferences = AppPreferences(appContext)
    val echoGuard = ClipboardEchoGuard()

    val identity: DeviceIdentity by lazy { loadOrCreateIdentity() }

    val trustStore: FileTrustStore by lazy {
        FileTrustStore(File(appContext.filesDir, "truststore.json").toPath())
    }

    /** Staging area for bulk transfers; received files are exported to Downloads/AirBridge. */
    val incomingDirectory: File by lazy {
        val external = appContext.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
        val base = external ?: File(appContext.filesDir, "downloads")
        File(base, "AirBridge").apply { mkdirs() }
    }

    val fileTransferService: FileTransferService by lazy {
        FileTransferService(incomingDirectory.toPath())
    }

    val storageBridge: MacStorageBridge by lazy {
        MacStorageBridge(appContext) { command -> submit(command) }
    }

    val commands = Channel<ServiceCommand>(Channel.UNLIMITED)

    val deviceName: String = deviceDisplayName()

    fun start() {
        refreshTrustedPeers()
    }

    fun submit(command: ServiceCommand) {
        commands.trySend(command)
    }

    fun refreshTrustedPeers() {
        state.setTrustedPeers(runCatching { trustStore.allPeers() }.getOrDefault(emptyList()))
    }

    fun unpair(deviceId: String) {
        runCatching { trustStore.remove(deviceId) }
        refreshTrustedPeers()
        submit(ServiceCommand.Disconnect(deviceId))
    }

    /**
     * Scanner side of QR pairing (PROTOCOL §5.2): pin the QR host certificate, send
     * `pair_request`, verify `pair_accept`, then persist the host in the TrustStore.
     */
    suspend fun pairWith(uri: PairingUri): TrustedPeer = withContext(Dispatchers.IO) {
        state.setPairing(PairingState.InProgress)
        try {
            Log.d(TAG, "pairing: connecting to ${uri.host}:${uri.port}")
            val connection = TlsClient.connect(
                host = uri.host,
                port = uri.port,
                identity = identity,
                verification = PeerVerification.Pairing(uri.fp)
            )
            connection.use {
                it.sendChannel(ChannelDiscriminator.CONTROL)
                it.send(
                    ControlEnvelope.create(
                        PairRequestPayload(
                            deviceId = identity.deviceId.toString(),
                            name = deviceName,
                            os = DeviceOs.ANDROID,
                            fp = identity.fingerprint,
                            token = uri.token
                        )
                    )
                )
                Log.d(TAG, "pairing: sent pair_request")
                state.setPairing(PairingState.WaitingForApproval(uri.name))
                val response = it.receiveEnvelope(PAIRING_TIMEOUT_MILLIS)
                Log.d(TAG, "pairing: received pair response")
                when (val payload = response.payload) {
                    is PairAcceptPayload -> {
                        if (payload.deviceId != uri.id) {
                            throw PairingFailedException("The Mac did not match the QR code")
                        }
                        if (payload.fp != uri.fp) {
                            throw PairingFailedException("The Mac certificate did not match the QR code")
                        }
                        val now = System.currentTimeMillis()
                        val peer = TrustedPeer(
                            deviceId = payload.deviceId,
                            certificateSha256 = payload.fp,
                            name = payload.name,
                            os = payload.os,
                            pairedAt = now,
                            lastSeenAt = now
                        )
                        trustStore.save(peer)
                        refreshTrustedPeers()
                        submit(ServiceCommand.Connect(peer.deviceId, uri.host, uri.port))
                        state.setPairing(PairingState.Succeeded(peer.name))
                        peer
                    }

                    is PairRejectPayload -> throw PairingFailedException(
                        when (payload.reason) {
                            dev.airbridge.core.PairRejectReason.DECLINED ->
                                "Pairing was declined on the Mac"

                            dev.airbridge.core.PairRejectReason.BAD_TOKEN ->
                                "The pairing code expired. Show a new QR code on the Mac."

                            dev.airbridge.core.PairRejectReason.BUSY ->
                                "The Mac is already pairing with another device"

                            dev.airbridge.core.PairRejectReason.TIMEOUT -> "Pairing timed out"
                        }
                    )

                    else -> throw PairingFailedException("Unexpected pairing response")
                }
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            Log.e(TAG, "pairing failed: ${error.message ?: error.javaClass.simpleName}")
            state.setPairing(PairingState.Failed(error.message ?: "Pairing failed"))
            throw error
        }
    }

    // MARK: Identity

    private fun loadOrCreateIdentity(): DeviceIdentity {
        val file = File(appContext.filesDir, IDENTITY_FILE).toPath()
        val prefs = appContext.getSharedPreferences(IDENTITY_PREFS, Context.MODE_PRIVATE)
        val password = prefs.getString(KEY_IDENTITY_PASSWORD, null) ?: generatePassword().also {
            prefs.edit().putString(KEY_IDENTITY_PASSWORD, it).apply()
        }
        if (File(appContext.filesDir, IDENTITY_FILE).exists()) {
            runCatching { DeviceIdentity.loadPkcs12(file, password.toCharArray()) }
                .getOrNull()
                ?.let { return it }
        }
        val created = DeviceIdentity.generate(deviceId = UUID.randomUUID())
        created.savePkcs12(file, password.toCharArray())
        return created
    }

    private fun generatePassword(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun deviceDisplayName(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val raw = when {
            model.isEmpty() -> "Android"
            manufacturer.isEmpty() || model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
        return truncateUtf8(raw.ifEmpty { "Android" }, 64)
    }

    private companion object {
        private const val TAG = "AppContainer"
        const val IDENTITY_FILE = "identity.p12"
        const val IDENTITY_PREFS = "airbridge_identity"
        const val KEY_IDENTITY_PASSWORD = "password"
        const val PAIRING_TIMEOUT_MILLIS = 20_000
    }
}
