package dev.airbridge.app.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import dev.airbridge.core.BleChunkCodec
import dev.airbridge.core.BleChunkException
import dev.airbridge.core.BleChunkReassembler
import dev.airbridge.core.BleUuids
import dev.airbridge.core.ControlEnvelope
import dev.airbridge.core.DeviceIdentity
import dev.airbridge.core.E2EESession
import dev.airbridge.core.LanEndpointHint
import dev.airbridge.core.RelayRole
import dev.airbridge.core.TrustStore
import dev.airbridge.core.TrustedPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * GATT client (central) side of the BLE continuity channel (PROTOCOL §16.2/§16.3),
 * the Android counterpart of the macOS `BlePeripheralTransport`.
 *
 * The Android central ALWAYS initiates the E2EE `hello` after requesting MTU 517
 * and enabling TX notifications (CCCD `0x2902`); the macOS peripheral ALWAYS
 * answers `hello_ack`. RX chunks are written one at a time, awaiting
 * `onCharacteristicWrite`; TX notifications are reassembled with
 * [BleChunkReassembler] (64 KiB cap, 10 s expiry).
 *
 * Missing permissions, Bluetooth being off and devices without BLE are reported
 * through [onStatus] and never crash the caller.
 */
@SuppressLint("MissingPermission") // Every GATT call is gated by hasPermissions()/adapter checks.
class BleCentralTransport(
    private val context: Context,    private val identity: DeviceIdentity,
    private val trustStore: TrustStore,
    private val scope: CoroutineScope,
    private val onConnected: (TrustedPeer) -> Unit = {},
    private val onDisconnected: () -> Unit = {},
    private val onEnvelope: (ControlEnvelope, TrustedPeer) -> Unit = { _, _ -> },
    private val onBinaryPayload: (ByteArray, TrustedPeer) -> Unit = { _, _ -> },
    private val onStatus: (String) -> Unit = {}
) : ContinuityTransport {

    private val lock = Any()
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)

    @Volatile
    private var running = false

    private var scanning = false
    private var connecting = false
    private var gatt: BluetoothGatt? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null
    private var rxCharacteristic: BluetoothGattCharacteristic? = null
    private var mtu = DEFAULT_ATT_MTU

    private var handshake: E2EEHandshakeDriver? = null
    private var session: E2EESession? = null
    private var connectedPeer: TrustedPeer? = null

    private var reassembler = BleChunkReassembler()
    private var nextMessageId = 0

    /** TX chunks waiting for `onCharacteristicWrite`; one write in flight at a time. */
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeInProgress = false

    private var retryJob: Job? = null
    private var expiryJob: Job? = null
    private var adapterReceiver: BroadcastReceiver? = null

    override val isConnected: Boolean
        get() = synchronized(lock) { session != null && connectedPeer != null }

    override val activePeer: TrustedPeer?
        get() = synchronized(lock) { connectedPeer }

    // MARK: Lifecycle

    override fun start() {
        synchronized(lock) {
            if (running) return
            running = true
        }
        registerAdapterReceiver()
        startExpiryTimer()
        beginOrReport()
    }

    /** Re-checks hardware/permissions/adapter state, e.g. after a permission grant. */
    fun refresh() {
        if (running) beginOrReport()
    }

    override fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
        }
        unregisterAdapterReceiver()
        retryJob?.cancel()
        retryJob = null
        expiryJob?.cancel()
        expiryJob = null
        stopScan()
        closeGatt(notify = true)
    }

    private fun startExpiryTimer() {
        if (expiryJob != null) return
        expiryJob = scope.launch {
            while (isActive) {
                delay(EXPIRY_TICK_MILLIS)
                synchronized(lock) { reassembler.purgeExpired() }
            }
        }
    }

    private fun registerAdapterReceiver() {
        if (adapterReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) beginOrReport()
            }
        }
        adapterReceiver = receiver
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (error: Exception) {
            Log.w(TAG, "could not watch the Bluetooth adapter", error)
            adapterReceiver = null
        }
    }

    private fun unregisterAdapterReceiver() {
        val receiver = adapterReceiver ?: return
        adapterReceiver = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    /** Checks hardware, permissions and adapter state, then scans. Never throws. */
    private fun beginOrReport() {
        if (!running) return
        val adapter = bluetoothManager?.adapter
        when {
            adapter == null -> onStatus("This device does not support Bluetooth")
            !hasPermissions(context) -> onStatus("Bluetooth permission was denied")
            !hasScanPermission() -> onStatus(
                "Location permission is required for Bluetooth scanning on Android 11 and below"
            )

            !adapter.isEnabled -> onStatus("Bluetooth is off")
            else -> startScan(adapter)
        }
    }

    // MARK: Scanning

    @SuppressLint("MissingPermission")
    private fun startScan(adapter: BluetoothAdapter) {
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            onStatus("Bluetooth LE is not available")
            return
        }
        synchronized(lock) {
            if (!running || scanning || gatt != null) return
            scanning = true
        }
        val filters = listOf(
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(filters, settings, scanCallback)
            onStatus("Scanning for your Mac over Bluetooth…")
        } catch (error: SecurityException) {
            synchronized(lock) { scanning = false }
            onStatus("Bluetooth permission was denied")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        val adapter = bluetoothManager?.adapter ?: return
        synchronized(lock) {
            if (!scanning) return
            scanning = false
        }
        if (!hasScanPermission()) return
        try {
            adapter.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
            // The adapter may already be off.
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            connect(result.device)
        }

        override fun onScanFailed(errorCode: Int) {
            synchronized(lock) { scanning = false }
            onStatus("Bluetooth scan failed ($errorCode)")
        }
    }

    // MARK: Connection

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        if (!running || !hasPermissions(context)) return
        synchronized(lock) {
            if (gatt != null || connecting) return
            connecting = true
        }
        stopScan()
        synchronized(lock) {
            handshake = E2EEHandshakeDriver(RelayRole.INITIATOR)
            session = null
            connectedPeer = null
            reassembler = BleChunkReassembler()
            writeQueue.clear()
            writeInProgress = false
            mtu = DEFAULT_ATT_MTU
            nextMessageId = 0
        }
        val created = try {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (error: Exception) {
            Log.w(TAG, "connectGatt failed", error)
            null
        }
        if (created == null) {
            synchronized(lock) { connecting = false }
            scheduleRetry()
            return
        }
        synchronized(lock) {
            connecting = false
            if (running) gatt = created
        }
        if (!running) created.close()
        onStatus("Connecting to your Mac over Bluetooth…")
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when {
                newState == BluetoothProfile.STATE_CONNECTED &&
                    status == BluetoothGatt.GATT_SUCCESS -> {
                    onStatus("Bluetooth connected; negotiating MTU")
                    if (!gatt.requestMtu(REQUESTED_MTU)) gatt.discoverServices()
                }

                newState == BluetoothProfile.STATE_DISCONNECTED -> handleDisconnected(gatt)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            synchronized(lock) { this@BleCentralTransport.mtu = mtu }
            if (!gatt.discoverServices()) {
                onStatus("Could not discover Bluetooth services")
                gatt.disconnect()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                gatt.disconnect()
                return
            }
            val service = gatt.getService(SERVICE_UUID)
            val tx = service?.getCharacteristic(TX_UUID)
            val rx = service?.getCharacteristic(RX_UUID)
            if (tx == null || rx == null) {
                onStatus("The Mac does not expose the AirBridge Bluetooth service")
                gatt.disconnect()
                return
            }
            synchronized(lock) {
                txCharacteristic = tx
                rxCharacteristic = rx
            }
            if (!gatt.setCharacteristicNotification(tx, true)) {
                gatt.disconnect()
                return
            }
            val descriptor = tx.getDescriptor(CCCD_UUID)
            if (descriptor == null) {
                gatt.disconnect()
                return
            }
            val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val written = if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeDescriptor(descriptor, enable) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = enable
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
            if (!written) gatt.disconnect()
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.uuid != CCCD_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS &&
                descriptor.characteristic.uuid == TX_UUID
            ) {
                startHandshake()
            } else {
                gatt.disconnect()
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid != RX_UUID) return
            val succeeded = synchronized(lock) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    writeQueue.removeFirstOrNull()
                    true
                } else {
                    writeQueue.clear()
                    false
                }.also { writeInProgress = false }
            }
            if (!succeeded) {
                onStatus("Bluetooth write failed ($status)")
                gatt.disconnect()
                return
            }
            pumpWrites()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            if (characteristic.uuid == TX_UUID) handleNotification(value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == TX_UUID) handleNotification(value)
        }
    }

    private fun handleDisconnected(gatt: BluetoothGatt) {
        val wasConnected = synchronized(lock) {
            if (this.gatt !== gatt) return@synchronized false
            val was = connectedPeer != null
            connecting = false
            this.gatt = null
            txCharacteristic = null
            rxCharacteristic = null
            handshake = null
            session = null
            connectedPeer = null
            reassembler = BleChunkReassembler()
            writeQueue.clear()
            writeInProgress = false
            was
        }
        runCatching { gatt.close() }
        if (wasConnected) onDisconnected()
        scheduleRetry()
    }

    private fun scheduleRetry() {
        if (!running) return
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(RETRY_DELAY_MILLIS)
            if (running) beginOrReport()
        }
    }

    private fun closeGatt(notify: Boolean) {
        val current = synchronized(lock) { gatt.also { gatt = null } }
        val wasConnected = synchronized(lock) {
            val was = connectedPeer != null
            connecting = false
            txCharacteristic = null
            rxCharacteristic = null
            handshake = null
            session = null
            connectedPeer = null
            reassembler = BleChunkReassembler()
            writeQueue.clear()
            writeInProgress = false
            was
        }
        if (current != null) {
            runCatching { current.disconnect() }
            runCatching { current.close() }
        }
        if (notify && wasConnected) onDisconnected()
    }

    // MARK: E2EE handshake and records

    private fun startHandshake() {
        val hello = synchronized(lock) {
            val driver = handshake ?: E2EEHandshakeDriver(RelayRole.INITIATOR)
                .also { handshake = it }
            try {
                driver.makeInitiatorHello(identity)
            } catch (error: Exception) {
                onStatus("Could not start the handshake: ${error.message}")
                null
            }
        } ?: return
        onStatus("Securing the Bluetooth link…")
        enqueueMessage(hello)
    }

    private fun handleNotification(chunk: ByteArray) {
        val message = try {
            synchronized(lock) { reassembler.accept(chunk) }
        } catch (_: BleChunkException) {
            // A malformed/duplicate chunk poisons only the current assembly.
            synchronized(lock) { reassembler = BleChunkReassembler() }
            return
        } ?: return
        processMessage(message)
    }

    private fun processMessage(message: ByteArray) {
        if (E2EEHandshakeDriver.isHandshakeMessage(message)) {
            var peer: TrustedPeer? = null
            var failed = false
            synchronized(lock) {
                val driver = handshake
                if (driver == null) {
                    failed = true
                } else {
                    try {
                        val outcome = driver.receive(message, identity, trustStore)
                        handshake = null
                        session = outcome.session
                        connectedPeer = outcome.peer
                        peer = outcome.peer
                    } catch (error: Exception) {
                        onStatus("Handshake failed: ${error.message}")
                        handshake = null
                        failed = true
                    }
                }
            }
            if (failed) {
                closeGatt(notify = true)
                scheduleRetry()
            } else {
                peer?.let {
                    onStatus("E2EE session established over Bluetooth")
                    onConnected(it)
                }
            }
            return
        }

        var envelope: ControlEnvelope? = null
        var envelopePeer: TrustedPeer? = null
        var binaryPayload: ByteArray? = null
        var binaryPeer: TrustedPeer? = null
        var failed = false
        synchronized(lock) {
            val current = session
            val peer = connectedPeer
            if (current == null || peer == null) {
                failed = true
            } else {
                try {
                    val plaintext = current.open(message)
                    if (plaintext.isNotEmpty() && plaintext[0] == LanEndpointHint.MAGIC) {
                        binaryPayload = plaintext
                        binaryPeer = peer
                    } else {
                        envelope = ControlEnvelope.decodeIfKnown(plaintext)
                        envelopePeer = peer
                    }
                } catch (error: Exception) {
                    onStatus("Encrypted record rejected: ${error.message}")
                    failed = true
                }
            }
        }
        if (failed) {
            closeGatt(notify = true)
            scheduleRetry()
            return
        }
        envelope?.let { message -> envelopePeer?.let { onEnvelope(message, it) } }
        binaryPayload?.let { data -> binaryPeer?.let { onBinaryPayload(data, it) } }
    }

    // MARK: Sending

    override suspend fun send(envelope: ControlEnvelope) {
        sendRawPayload(envelope.canonicalJsonBytes())
    }

    /**
     * Seals an arbitrary plaintext (for example a [LanEndpointHint]) and enqueues it
     * on the GATT write queue. Shares [lock] with [send] so AEAD counters never reorder.
     */
    suspend fun sendRawPayload(data: ByteArray) {
        synchronized(lock) {
            val current = session ?: throw BleTransportException("not connected")
            enqueueMessageLocked(current.seal(data))
        }
    }

    private fun enqueueMessage(payload: ByteArray) {
        synchronized(lock) { enqueueMessageLocked(payload) }
    }

    private fun enqueueMessageLocked(payload: ByteArray) {
        if (!writeQueueReadyLocked()) return
        // Android's BluetoothGatt rejects single writes above 512 bytes even at MTU 517,
        // so stay at 500 bytes of ATT payload to leave room for the ATT header.
        val maxWriteBytes = minOf(mtu - ATT_HEADER_BYTES, MAX_GATT_WRITE_BYTES)
        val maxChunkBytes = (maxWriteBytes - BleChunkCodec.HEADER_LENGTH).coerceAtLeast(1)
        val chunks = try {
            BleChunkCodec.chunks(payload, nextMessageId, maxChunkBytes)
        } catch (error: BleChunkException) {
            onStatus("Bluetooth payload rejected: ${error.message}")
            return
        }
        nextMessageId = (nextMessageId + 1) and 0xFFFF
        writeQueue.addAll(chunks)
        pumpLocked()
    }

    private fun writeQueueReadyLocked(): Boolean =
        gatt != null && rxCharacteristic != null

    private fun pumpWrites() {
        synchronized(lock) { pumpLocked() }
    }

    @SuppressLint("MissingPermission")
    private fun pumpLocked() {
        if (writeInProgress) return
        val gatt = gatt ?: return
        val rx = rxCharacteristic ?: return
        val chunk = writeQueue.firstOrNull() ?: return
        writeInProgress = true
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(
                rx,
                chunk,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            rx.value = chunk
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(rx)
        }
        if (!started) writeInProgress = false
    }

    // MARK: Permissions

    companion object {
        private const val TAG = "BleCentralTransport"
        private const val REQUESTED_MTU = 517
        private const val DEFAULT_ATT_MTU = 23
        private const val ATT_HEADER_BYTES = 3

        /** BluetoothGatt caps a single characteristic write at 512 bytes. */
        private const val MAX_GATT_WRITE_BYTES = 500
        private const val RETRY_DELAY_MILLIS = 3_000L
        private const val EXPIRY_TICK_MILLIS = 5_000L

        private val SERVICE_UUID: UUID = UUID.fromString(BleUuids.SERVICE)
        private val TX_UUID: UUID = UUID.fromString(BleUuids.TX)
        private val RX_UUID: UUID = UUID.fromString(BleUuids.RX)
        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** Runtime permissions needed before scanning/connecting (none below API 31). */
        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            } else {
                emptyArray()
            }

        fun hasPermissions(context: Context): Boolean =
            requiredPermissions().all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
    }

    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
}

class BleTransportException(message: String) : Exception(message)
