import CoreBluetooth
import Foundation

// MARK: - Bluetooth state

/// Coarse CoreBluetooth state, safe to publish from the main thread.
public enum BluetoothState: Equatable, Sendable {
    case unknown
    case resetting
    case unsupported
    case unauthorized
    case poweredOff
    case poweredOn

    public var canUseBluetooth: Bool { self == .poweredOn }

    public var displayName: String {
        switch self {
        case .unknown: return "Starting…"
        case .resetting: return "Bluetooth is restarting"
        case .unsupported: return "Bluetooth is not supported on this Mac"
        case .unauthorized: return "Bluetooth permission was denied"
        case .poweredOff: return "Bluetooth is off"
        case .poweredOn: return "Bluetooth is on"
        }
    }
}

// MARK: - Errors

public enum BleTransportError: Error, Equatable, Sendable, LocalizedError {
    case notStarted
    case notConnected
    case notSubscribed
    case bluetoothUnavailable(BluetoothState)
    case chunkingFailed

    public var errorDescription: String? {
        switch self {
        case .notStarted:
            return "The Bluetooth transport is not running"
        case .notConnected:
            return "No phone is connected over Bluetooth"
        case .notSubscribed:
            return "The phone has not subscribed to Bluetooth updates"
        case .bluetoothUnavailable(let state):
            return state.displayName
        case .chunkingFailed:
            return "The Bluetooth payload could not be chunked"
        }
    }
}

// MARK: - BLE peripheral transport

/// GATT server (peripheral) side of the BLE continuity channel (PROTOCOL §16.2/§16.3).
///
/// The Mac advertises the AirBridge service with a notifying TX characteristic and
/// a writable RX characteristic. All CoreBluetooth work is confined to one private
/// serial queue; public methods hop onto it. Delegate callbacks are forwarded as
/// `@Sendable` closures so the app can move them to the main actor itself.
///
/// ## Handshake direction (pinned for Android Step 4)
/// On BLE GATT the **Android central ALWAYS initiates `hello`** after subscribing
/// to TX, and the **macOS peripheral ALWAYS replies `hello_ack`**. This is
/// independent of the device-ID-based relay role: the BLE peripheral is always the
/// E2EE responder. Both sides still verify the peer's pinned certificate.
public final class BlePeripheralTransport: NSObject, @unchecked Sendable {
    public typealias StateHandler = @Sendable (BluetoothState) -> Void
    public typealias PeerHandler = @Sendable (TrustedPeer) -> Void
    public typealias VoidHandler = @Sendable () -> Void
    public typealias EnvelopeHandler = @Sendable (ControlEnvelope, TrustedPeer) -> Void
    public typealias BinaryPayloadHandler = @Sendable (Data, TrustedPeer) -> Void

    private let identity: DeviceIdentity
    private let trustStore: any TrustStore
    private let queue = DispatchQueue(label: "dev.airbridge.ble.peripheral")
    private let lock = NSLock()

    private let onStateChange: StateHandler?
    private let onConnected: PeerHandler?
    private let onDisconnected: VoidHandler?
    private let onEnvelope: EnvelopeHandler?
    private let onBinaryPayload: BinaryPayloadHandler?

    // Snapshots readable from any thread.
    private var snapshotState: BluetoothState = .unknown
    private var snapshotConnected = false

    // Everything below is confined to `queue`.
    private var peripheralManager: CBPeripheralManager?
    private var started = false
    private var serviceAdded = false
    private var txCharacteristic: CBMutableCharacteristic?
    private var rxCharacteristic: CBMutableCharacteristic?
    private var subscribedCentral: CBCentral?
    private var handshake: E2EEHandshakeState?
    private var session: E2EESession?
    private var connectedPeer: TrustedPeer?
    private var reassembler = BleChunkReassembler()
    private var nextMessageId: UInt16 = 0
    private var txQueue: [Data] = []
    private var expiryTimer: DispatchSourceTimer?

    public init(
        identity: DeviceIdentity,
        trustStore: any TrustStore,
        onStateChange: StateHandler? = nil,
        onConnected: PeerHandler? = nil,
        onDisconnected: VoidHandler? = nil,
        onEnvelope: EnvelopeHandler? = nil,
        onBinaryPayload: BinaryPayloadHandler? = nil
    ) {
        self.identity = identity
        self.trustStore = trustStore
        self.onStateChange = onStateChange
        self.onConnected = onConnected
        self.onDisconnected = onDisconnected
        self.onEnvelope = onEnvelope
        self.onBinaryPayload = onBinaryPayload
        super.init()
    }

    // MARK: Public state

    public var state: BluetoothState {
        lock.lock()
        defer { lock.unlock() }
        return snapshotState
    }

    public var isConnected: Bool {
        lock.lock()
        defer { lock.unlock() }
        return snapshotConnected
    }

    // MARK: Lifecycle

    public func start() {
        queue.async { [self] in
            guard !started else { return }
            started = true
            if peripheralManager == nil {
                peripheralManager = CBPeripheralManager(
                    delegate: self,
                    queue: queue,
                    options: [CBPeripheralManagerOptionShowPowerAlertKey: false]
                )
            } else {
                setUpServiceIfReady()
            }
            startExpiryTimer()
        }
    }

    public func stop() {
        queue.async { [self] in
            guard started else { return }
            started = false
            peripheralManager?.stopAdvertising()
            if serviceAdded {
                peripheralManager?.removeAllServices()
                serviceAdded = false
            }
            txCharacteristic = nil
            rxCharacteristic = nil
            subscribedCentral = nil
            expiryTimer?.cancel()
            expiryTimer = nil
            resetConnection(notify: true)
        }
    }

    // MARK: Sending

    /// Encrypts one control envelope, chunks it and queues it for TX notification.
    ///
    /// Returns once the chunks are queued; actual delivery drains through
    /// `peripheralManagerIsReady(toUpdateSubscribers:)` when the ATT queue is full.
    public func send(_ envelope: ControlEnvelope) async throws {
        try await sendPlaintext(try envelope.canonicalJSON())
    }

    /// Encrypts an arbitrary plaintext (for example a `LanEndpointHint`) into the
    /// E2EE record stream and queues it for TX notification. Shares the serial
    /// queue with ``send(_:)`` so AEAD counters never reorder.
    public func sendRawPayload(_ data: Data) async throws {
        try await sendPlaintext(data)
    }

    private func sendPlaintext(_ plaintext: Data) async throws {
        try await withCheckedThrowingContinuation { continuation in
            queue.async { [self] in
                do {
                    guard var current = session else {
                        throw BleTransportError.notConnected
                    }
                    let record = try current.seal(plaintext)
                    session = current
                    try enqueueMessage(record)
                    continuation.resume()
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }

    // MARK: Queue-confined state

    private func setUpServiceIfReady() {
        guard started, peripheralManager?.state == .poweredOn else { return }
        guard !serviceAdded else {
            startAdvertising()
            return
        }
        let tx = CBMutableCharacteristic(
            type: CBUUID(string: BleUUIDs.tx),
            properties: [.notify],
            value: nil,
            permissions: [.readable]
        )
        let rx = CBMutableCharacteristic(
            type: CBUUID(string: BleUUIDs.rx),
            properties: [.write, .writeWithoutResponse],
            value: nil,
            permissions: [.writeable]
        )
        txCharacteristic = tx
        rxCharacteristic = rx
        let service = CBMutableService(type: CBUUID(string: BleUUIDs.service), primary: true)
        service.characteristics = [tx, rx]
        peripheralManager?.add(service)
    }

    private func startAdvertising() {
        guard started, peripheralManager?.state == .poweredOn,
              peripheralManager?.isAdvertising != true
        else { return }
        peripheralManager?.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [CBUUID(string: BleUUIDs.service)],
            CBAdvertisementDataLocalNameKey: "AirBridge"
        ])
    }

    private func startExpiryTimer() {
        guard expiryTimer == nil else { return }
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 5, repeating: 5)
        timer.setEventHandler { [weak self] in
            self?.reassembler.purgeExpired()
        }
        timer.resume()
        expiryTimer = timer
    }

    private func resetConnection(notify: Bool) {
        let wasConnected = connectedPeer != nil
        session = nil
        connectedPeer = nil
        handshake = nil
        reassembler = BleChunkReassembler()
        txQueue.removeAll()
        setSnapshotConnected(false)
        if notify, wasConnected {
            onDisconnected?()
        }
    }

    private func setSnapshotState(_ state: BluetoothState) {
        lock.lock()
        snapshotState = state
        lock.unlock()
    }

    private func setSnapshotConnected(_ connected: Bool) {
        lock.lock()
        snapshotConnected = connected
        lock.unlock()
    }

    // MARK: RX

    private func handleIncoming(_ chunk: Data) {
        let message: Data?
        do {
            message = try reassembler.accept(chunk)
        } catch {
            // A malformed/duplicate chunk poisons only the current assembly.
            reassembler = BleChunkReassembler()
            return
        }
        guard let message else { return }
        processMessage(message)
    }

    private func processMessage(_ message: Data) {
        if E2EEHandshakeState.isHandshakeMessage(message) {
            // A fresh `hello` always restarts the handshake. Encrypted records
            // start with 0x01, so they can never be mistaken for JSON.
            resetConnection(notify: true)
            handshake = E2EEHandshakeState(role: .responder)
            guard var state = handshake else { return }
            do {
                let outcome = try state.receive(
                    message,
                    identity: identity,
                    trustStore: trustStore
                )
                handshake = nil
                switch outcome {
                case .established(let reply, let newSession, let peer):
                    if let reply {
                        try? enqueueMessage(reply)
                    }
                    session = newSession
                    connectedPeer = peer
                    setSnapshotConnected(true)
                    onConnected?(peer)
                }
            } catch {
                handshake = nil
            }
            return
        }

        guard var current = session, let peer = connectedPeer else { return }
        do {
            let plaintext = try current.open(message)
            session = current
            if plaintext.first == LanEndpointHint.magic {
                // Binary continuity payload: LAN reachability hint.
                onBinaryPayload?(plaintext, peer)
                return
            }
            guard let envelope = try ControlEnvelope.decodeIfKnown(from: plaintext) else { return }
            onEnvelope?(envelope, peer)
        } catch {
            // Authentication/replay failure: drop the session; a new `hello`
            // from the central starts a fresh one.
            resetConnection(notify: true)
            handshake = E2EEHandshakeState(role: .responder)
        }
    }

    // MARK: TX

    private func enqueueMessage(_ payload: Data) throws {
        guard let central = subscribedCentral, txCharacteristic != nil else {
            throw BleTransportError.notSubscribed
        }
        let capacity = Int(central.maximumUpdateValueLength)
        guard capacity > BleChunkCodec.headerLength else {
            throw BleTransportError.chunkingFailed
        }
        let maxChunkBytes = capacity - BleChunkCodec.headerLength
        let messageId = nextMessageId
        nextMessageId &+= 1
        let chunks: [Data]
        do {
            chunks = try BleChunkCodec.chunks(
                payload,
                messageId: messageId,
                maxChunkBytes: maxChunkBytes
            )
        } catch {
            throw BleTransportError.chunkingFailed
        }
        txQueue.append(contentsOf: chunks)
        pumpTx()
    }

    /// Drains queued chunks while the ATT notification queue accepts them.
    private func pumpTx() {
        guard let manager = peripheralManager,
              let tx = txCharacteristic,
              let central = subscribedCentral
        else { return }
        while let chunk = txQueue.first {
            let sent = manager.updateValue(
                chunk,
                for: tx,
                onSubscribedCentrals: [central]
            )
            guard sent else { return }
            txQueue.removeFirst()
        }
    }
}

// MARK: - CBPeripheralManagerDelegate

extension BlePeripheralTransport: CBPeripheralManagerDelegate {
    public func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        let state = Self.map(peripheral.state)
        setSnapshotState(state)
        onStateChange?(state)

        guard started else { return }
        switch state {
        case .poweredOn:
            setUpServiceIfReady()
        case .unknown, .resetting, .unsupported, .unauthorized, .poweredOff:
            peripheral.stopAdvertising()
            resetConnection(notify: true)
        @unknown default:
            peripheral.stopAdvertising()
            resetConnection(notify: true)
        }
    }

    public func peripheralManager(
        _ peripheral: CBPeripheralManager,
        didAdd service: CBService,
        error: (any Error)?
    ) {
        guard error == nil else { return }
        serviceAdded = true
        startAdvertising()
    }

    public func peripheralManagerDidStartAdvertising(
        _ peripheral: CBPeripheralManager,
        error: (any Error)?
    ) {
        // Advertising errors are non-fatal: the transport simply stays idle.
    }

    public func peripheralManager(
        _ peripheral: CBPeripheralManager,
        central: CBCentral,
        didSubscribeTo characteristic: CBCharacteristic
    ) {
        guard characteristic.uuid == CBUUID(string: BleUUIDs.tx) else { return }
        if let existing = subscribedCentral, existing.identifier != central.identifier {
            resetConnection(notify: true)
        }
        subscribedCentral = central
        resetConnection(notify: true)
        // BLE peripheral is ALWAYS the E2EE responder: the Android central sends
        // `hello` after subscribing to TX (see the type documentation).
        handshake = E2EEHandshakeState(role: .responder)
    }

    public func peripheralManager(
        _ peripheral: CBPeripheralManager,
        central: CBCentral,
        didUnsubscribeFrom characteristic: CBCharacteristic
    ) {
        guard characteristic.uuid == CBUUID(string: BleUUIDs.tx),
              subscribedCentral?.identifier == central.identifier
        else { return }
        subscribedCentral = nil
        resetConnection(notify: true)
    }

    public func peripheralManager(
        _ peripheral: CBPeripheralManager,
        didReceiveWrite requests: [CBATTRequest]
    ) {
        for request in requests {
            guard request.characteristic.uuid == CBUUID(string: BleUUIDs.rx) else {
                peripheral.respond(to: request, withResult: .requestNotSupported)
                continue
            }
            guard request.offset == 0 else {
                peripheral.respond(to: request, withResult: .invalidOffset)
                continue
            }
            if let value = request.value {
                handleIncoming(value)
            }
            if request.characteristic.properties.contains(.write) {
                peripheral.respond(to: request, withResult: .success)
            }
        }
    }

    public func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        pumpTx()
    }

    private static func map(_ state: CBManagerState) -> BluetoothState {
        switch state {
        case .poweredOn: return .poweredOn
        case .poweredOff: return .poweredOff
        case .unauthorized: return .unauthorized
        case .unsupported: return .unsupported
        case .resetting: return .resetting
        case .unknown: return .unknown
        @unknown default: return .unknown
        }
    }
}
