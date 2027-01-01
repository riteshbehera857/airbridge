import AppKit
import Combine
import Foundation
import Network
import ServiceManagement
import UniformTypeIdentifiers
import AirBridgeCore

// MARK: - Control session

/// One authenticated control channel plus the peer it belongs to.
@MainActor
final class ControlSession {
    let id = UUID()
    let connection: TLSConnection
    let peer: TrustedPeer
    /// Device UUID of whoever opened the TCP connection, used for the §5.4 tie-break.
    let initiatorId: UUID
    var lastActivity = Date()

    init(connection: TLSConnection, peer: TrustedPeer, initiatorId: UUID) {
        self.connection = connection
        self.peer = peer
        self.initiatorId = initiatorId
    }
}

// MARK: - App controller

@MainActor
final class AppController: ObservableObject {
    // MARK: Preferences

    private enum PreferenceKey {
        static let autoAcceptTrustedFiles = "autoAcceptTrustedFiles"
        static let autoCopyOtp = "autoCopyOtp"
        static let clipboardSyncEnabled = "clipboardSyncEnabled"
        static let downloadsDirectory = "downloadsDirectory"
        static let bleFallbackEnabled = "bleFallbackEnabled"
        static let relayEnabled = "relayEnabled"
        static let relayURL = "relayURL"
        static let transportMode = "transportMode"
        static let remoteFileSearchEnabled = "remoteFileSearchEnabled"
        static let remoteFetchRequiresApproval = "remoteFetchRequiresApproval"
        static let searchableDirectories = "searchableDirectories"
        static let fullStorageAccessEnabled = "fullStorageAccessEnabled"
        static let storageWriteEnabled = "storageWriteEnabled"
        static let macRemotePolicy = "macRemotePolicy"
    }

    private static let missingRelayURLError = "Set a Relay URL in Settings first"
    private static let maxClipboardHistoryItems = 15
    private static let otpExpirySeconds: TimeInterval = 180
    private static let maxClipboardCacheImages = 25
    // With 960 KiB relay chunks: 4 chunks per window (3.75 MiB), 3 windows in flight (11.25 MiB).
    private static let relayWindowChunks = 4
    private static let relayMaxInFlightWindows = 3
    private static let transferRetryDelays: [Duration] = [
        .milliseconds(1500),
        .seconds(3),
        .seconds(5)
    ]
    private static let maxConcurrentLanFiles = 2
    private static let relayPongTimeout: Duration = .seconds(45)
    private static let fetchApprovalTimeout: TimeInterval = 60
    private static let remoteApprovalTimeout: TimeInterval = 60

    private final class RelayPongWaiter {
        var resolved = false
        var error: Error?
        var continuation: CheckedContinuation<Void, Error>?
        var timeoutTask: Task<Void, Never>?

        func resolve(with result: Result<Void, Error>) {
            guard !resolved else { return }
            resolved = true
            timeoutTask?.cancel()
            timeoutTask = nil
            if case .failure(let err) = result {
                error = err
            }
            if let cont = continuation {
                continuation = nil
                cont.resume(with: result)
            }
        }
    }

    private enum TransportTiming {
        static let lanKeepaliveInterval: Duration = .seconds(10)
        static let lanInactivityTimeout: TimeInterval = 25
        static let lanReceiveTimeout: TimeInterval = 30
        static let offLanKeepaliveInterval: TimeInterval = 30
        static let lanUpgradeCheckInterval: Duration = .seconds(15)
        static let lanUpgradeCooldown: TimeInterval = 8
        static let lanProbeTimeout: TimeInterval = 2.0
        static let pathChangePingTimeout: Duration = .seconds(3)
    }

    private enum OutgoingResponse {
        case accepted(FileAcceptPayload)
        case rejected(FileRejectPayload)
    }

    private struct PendingFetchApproval {
        let resultId: UUID
        let url: URL
        let fileName: String
        let detail: String
    }

    private enum PendingRemoteOperation {
        case systemControl(RemoteSystemCommand)
        case action(ResolvedRemoteAction)
    }

    private struct PendingRemoteApproval {
        let requestId: UUID
        let title: String
        let detail: String
        let operation: PendingRemoteOperation
    }

    // MARK: Published state

    @Published private(set) var status: ConnectionStatus = .stopped
    @Published private(set) var peerName: String?
    @Published private(set) var deviceStatus = DeviceStatusState()
    @Published private(set) var notifications = NotificationRelayState()
    @Published private(set) var callState = CallRelayState()
    @Published private(set) var transfers: [TransferItem] = []
    @Published private(set) var clipboardHistory: [ClipboardHistoryEntry] = []
    @Published private(set) var trustedPeers: [TrustedPeer] = []
    @Published private(set) var discoveredDevices: [DiscoveredService] = []
    @Published private(set) var pairingURI: String?
    @Published private(set) var pairingExpiresAt: Date?
    @Published private(set) var pendingPairRequest: PendingPairRequest?
    @Published private(set) var lastError: String?
    @Published private(set) var isRingingPeer: Bool = false
    @Published private(set) var launchAtLogin: Bool = false
    @Published var isPairingSheetPresented = false

    var canConfigureLaunchAtLogin: Bool {
        MacNotificationBridge.isRunningInAppBundle
    }

    /// The link currently carrying traffic (in Auto mode: LAN first, then relay, then BLE).
    @Published private(set) var activeTransport: ActiveTransport?
    /// Last reported CoreBluetooth state, for the settings screen.
    @Published private(set) var bluetoothState: BluetoothState = .unknown

    /// User-selected transport routing mode (default `.auto`).
    @Published var transportMode: TransportMode {
        didSet {
            guard transportMode != oldValue else { return }
            defaults.set(transportMode.rawValue, forKey: PreferenceKey.transportMode)
            applyTransportMode()
        }
    }

    // MARK: Preferences

    @Published var autoAcceptTrustedFiles: Bool {
        didSet {
            defaults.set(autoAcceptTrustedFiles, forKey: PreferenceKey.autoAcceptTrustedFiles)
            guard autoAcceptTrustedFiles else { return }
            for offer in pendingOffers.values
            where transfers.first(where: { $0.id == offer.transferId })?.state == .offered {
                acceptTransfer(offer.transferId)
            }
        }
    }

    @Published var autoCopyOtp: Bool {
        didSet { defaults.set(autoCopyOtp, forKey: PreferenceKey.autoCopyOtp) }
    }

    @Published var clipboardSyncEnabled: Bool {
        didSet {
            defaults.set(clipboardSyncEnabled, forKey: PreferenceKey.clipboardSyncEnabled)
            if clipboardSyncEnabled {
                clipboardMonitor.start()
            } else {
                clipboardMonitor.stop()
            }
        }
    }

    @Published var downloadsDirectory: URL {
        didSet {
            defaults.set(downloadsDirectory.path, forKey: PreferenceKey.downloadsDirectory)
            applyDownloadsDirectory()
        }
    }

    /// Nearby Bluetooth continuity when no LAN path exists (default on).
    @Published var bleFallbackEnabled: Bool {
        didSet {
            defaults.set(bleFallbackEnabled, forKey: PreferenceKey.bleFallbackEnabled)
            updateOffLanTransports()
        }
    }

    /// Blind E2EE relay fallback (default off).
    @Published var relayEnabled: Bool {
        didSet {
            defaults.set(relayEnabled, forKey: PreferenceKey.relayEnabled)
            updateOffLanTransports()
        }
    }

    /// Relay base URL, e.g. `wss://relay.example.com` or `ws://localhost:8787`.
    @Published var relayURL: String {
        didSet {
            defaults.set(relayURL, forKey: PreferenceKey.relayURL)
            if transportMode == .relay {
                if relayURLValue == nil {
                    lastError = Self.missingRelayURLError
                } else if lastError == Self.missingRelayURLError {
                    lastError = nil
                }
            }
            updateOffLanTransports()
        }
    }

    @Published var remoteFileSearchEnabled: Bool {
        didSet { defaults.set(remoteFileSearchEnabled, forKey: PreferenceKey.remoteFileSearchEnabled) }
    }

    @Published var remoteFetchRequiresApproval: Bool {
        didSet { defaults.set(remoteFetchRequiresApproval, forKey: PreferenceKey.remoteFetchRequiresApproval) }
    }

    @Published var searchableDirectories: [URL] {
        didSet {
            defaults.set(searchableDirectories.map(\.path), forKey: PreferenceKey.searchableDirectories)
        }
    }

    @Published var fullStorageAccessEnabled: Bool {
        didSet { defaults.set(fullStorageAccessEnabled, forKey: PreferenceKey.fullStorageAccessEnabled) }
    }

    @Published var storageWriteEnabled: Bool {
        didSet { defaults.set(storageWriteEnabled, forKey: PreferenceKey.storageWriteEnabled) }
    }

    @Published var macRemotePolicy: MacRemotePolicyConfig {
        didSet {
            guard macRemotePolicy != oldValue else { return }
            persistMacRemotePolicy()
            pushRemoteCapabilitiesIfConnected()
        }
    }

    @Published private(set) var accessibilityGranted: Bool = false

    // MARK: Fixed dependencies

    let identity: DeviceIdentity
    let deviceName: String
    let supportDirectory: URL

    private let clipboardCacheDirectory: URL
    private let tlsIdentity: TLSIdentity?
    private let trustStore: FileTrustStore
    private var browser: BonjourBrowser
    private let clipboardMonitor: ClipboardMonitor
    private let notificationBridge: MacNotificationBridge
    private let callHUD: IncomingCallHUD
    private var callHUDSilenced = false
    private var callHUDAnswering = false
    private var callHUDDismissed = false
    private var callActiveSince: Date?
    private var callAnswerTimeout: Task<Void, Never>?
    private var callDial = CallDialCoordinator()
    private var callDialTimeout: Task<Void, Never>?
    private var dialedNumberExpiry: Task<Void, Never>?
    private var callHUDFailureDismiss: Task<Void, Never>?
    private var callHUDOutgoing: CallHUDMode?
    @Published var dialInput = ""
    @Published private(set) var telHandlerName: String?
    @Published private(set) var airBridgeHandlesPhoneLinks = false
    private let fetchApprovalHUD = FetchApprovalHUD()
    private var pendingFetchApprovals: [PendingFetchApproval] = []
    private var fetchApprovalTimeouts: [UUID: Task<Void, Never>] = [:]
    private let remoteExecutor = MacRemoteExecutor()
    private let remoteApprovalHUD = RemoteApprovalHUD()
    private var pendingRemoteApprovals: [PendingRemoteApproval] = []
    private var remoteApprovalTimeouts: [UUID: Task<Void, Never>] = [:]
    private let defaults: UserDefaults
    private let searchResultCache = SearchResultCache()
    /// One per phone: call log IDs and times mean nothing across phones.
    private var missedCallTrackers: [UUID: MissedCallTracker] = [:]

    // MARK: Mutable session state

    private var fileTransferService: FileTransferService
    private let relayFileReceiver = RelayFileReceiver()
    private var listener: TLSListener?
    private var listenerPort: UInt16?
    private var activeControlSession: ControlSession?
    private var pairingSession: PairingSession?
    private var pendingPairConnection: TLSConnection?
    private var pendingPairToken: String?
    private var pendingOffers: [UUID: FileOfferPayload] = [:]
    private var transferDestinationDirectories: [UUID: URL] = [:]
    private var outgoingResponses: [UUID: OutgoingResponse] = [:]
    private var outgoingPendingFiles: [UUID: Set<UUID>] = [:]
    private var relayOfferedTransfers: Set<UUID> = []
    private var activeOutgoingRelayTransfers: Set<UUID> = []
    private var clipboardImageTransferIds: Set<UUID> = []
    private var outgoingClipboardImageTransfers: Set<UUID> = []
    private var activeTransferTasks: [UUID: Task<Void, Never>] = [:]
    private var activeTransferConnections: [UUID: [UUID: TLSConnection]] = [:]
    private var cancelledTransferIds: Set<UUID> = []
    private var lastProgressUpdateAt: [UUID: Date] = [:]
    private var relayIncomingBytes: [UUID: [UUID: Int64]] = [:]
    private var lanIncomingBytes: [UUID: [UUID: Int64]] = [:]
    private var lanOutgoingBytes: [UUID: [UUID: Int64]] = [:]
    private let progressThrottleInterval: TimeInterval = 0.15
    private var seenEnvelopeIds: Set<UUID> = []
    private var resolvedEndpoints: [UUID: ServiceResolver.Endpoint] = [:]
    private var keepaliveTask: Task<Void, Never>?
    private var fileSearchTask: Task<Void, Never>?
    private var ringResetTask: Task<Void, Never>?
    private var lastOffLanKeepalive = Date.distantPast
    private var pendingDownloadsDirectory: URL?
    private var started = false

    // Off-LAN continuity transports.
    private var bleTransport: BlePeripheralTransport?
    private var blePeer: TrustedPeer?
    private var relayTransport: RelayClientTransport?
    private var relayPeer: TrustedPeer?
    private var relayTransportURL: String?
    private var relayTargetPeerId: UUID?
    private var updatingOffLanTransports = false
    private var relayBinaryContinuation: AsyncStream<(Data, TrustedPeer)>.Continuation?
    private var relayBinaryConsumerTask: Task<Void, Never>?
    private var pendingRelayPongs: [String: RelayPongWaiter] = [:]
    private var relayWindowCounter: UInt64 = 0

    // Intelligent transport switching: LAN discovery, hints and upgrades.
    private var pathMonitor: NWPathMonitor?
    private var lastLanIPv4s: [String] = []
    private var lanHints: [UUID: LanEndpointHint] = [:]
    private var lastLanUpgradeAttempt: [UUID: Date] = [:]
    private var lanUpgradeInFlight: Set<UUID> = []
    private var lanUpgradeCheckTask: Task<Void, Never>?

    // MARK: Init

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        let deviceName = DeviceName.current()
        self.deviceName = deviceName

        let identity = Self.loadOrCreateIdentity(deviceName: deviceName)
        self.identity = identity
        self.tlsIdentity = try? identity.tlsIdentity()

        let support = FileManager.default
            .urls(for: .applicationSupportDirectory, in: .userDomainMask)
            .first?
            .appendingPathComponent("AirBridge", isDirectory: true)
            ?? FileManager.default.homeDirectoryForCurrentUser
                .appendingPathComponent("Library/Application Support/AirBridge", isDirectory: true)
        try? FileManager.default.createDirectory(at: support, withIntermediateDirectories: true)
        self.supportDirectory = support

        let caches = FileManager.default
            .urls(for: .cachesDirectory, in: .userDomainMask)
            .first?
            .appendingPathComponent("AirBridge/clipboard-cache", isDirectory: true)
            ?? FileManager.default.homeDirectoryForCurrentUser
                .appendingPathComponent("Library/Caches/AirBridge/clipboard-cache", isDirectory: true)
        try? FileManager.default.createDirectory(at: caches, withIntermediateDirectories: true)
        self.clipboardCacheDirectory = caches

        let trustStore = FileTrustStore(directory: support)
        self.trustStore = trustStore
        self.trustedPeers = ((try? trustStore.allPeers()) ?? []).sorted {
            $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }

        let downloads: URL
        if let path = defaults.string(forKey: PreferenceKey.downloadsDirectory), !path.isEmpty {
            downloads = URL(fileURLWithPath: path, isDirectory: true)
        } else {
            downloads = FileManager.default
                .urls(for: .downloadsDirectory, in: .userDomainMask)
                .first
                ?? FileManager.default.homeDirectoryForCurrentUser
                    .appendingPathComponent("Downloads", isDirectory: true)
        }
        self.downloadsDirectory = downloads
        self.autoAcceptTrustedFiles =
            defaults.object(forKey: PreferenceKey.autoAcceptTrustedFiles) as? Bool ?? true
        self.autoCopyOtp = defaults.object(forKey: PreferenceKey.autoCopyOtp) as? Bool ?? true
        self.clipboardSyncEnabled =
            defaults.object(forKey: PreferenceKey.clipboardSyncEnabled) as? Bool ?? true
        self.bleFallbackEnabled =
            defaults.object(forKey: PreferenceKey.bleFallbackEnabled) as? Bool ?? true
        self.relayEnabled =
            defaults.object(forKey: PreferenceKey.relayEnabled) as? Bool ?? false
        self.remoteFileSearchEnabled =
            defaults.object(forKey: PreferenceKey.remoteFileSearchEnabled) as? Bool ?? true
        self.remoteFetchRequiresApproval =
            defaults.object(forKey: PreferenceKey.remoteFetchRequiresApproval) as? Bool ?? false
        self.fullStorageAccessEnabled =
            defaults.object(forKey: PreferenceKey.fullStorageAccessEnabled) as? Bool ?? true
        self.storageWriteEnabled =
            defaults.object(forKey: PreferenceKey.storageWriteEnabled) as? Bool ?? true
        if let storedSearchableDirectories = defaults.stringArray(
            forKey: PreferenceKey.searchableDirectories
        ) {
            var seenPaths = Set<String>()
            var loadedDirectories: [URL] = []
            for path in storedSearchableDirectories where !path.isEmpty {
                let url = URL(fileURLWithPath: path, isDirectory: true).standardizedFileURL
                if seenPaths.insert(url.path).inserted {
                    loadedDirectories.append(url)
                }
            }
            self.searchableDirectories = loadedDirectories
        } else {
            self.searchableDirectories = Self.defaultSearchableDirectories()
        }
        self.relayURL = defaults.string(forKey: PreferenceKey.relayURL) ?? ""
        if let rawPolicy = defaults.data(forKey: PreferenceKey.macRemotePolicy),
           let decodedPolicy = try? JSONDecoder().decode(MacRemotePolicyConfig.self, from: rawPolicy) {
            self.macRemotePolicy = decodedPolicy
        } else {
            self.macRemotePolicy = MacRemotePolicyConfig()
        }
        self.accessibilityGranted = remoteExecutor.isAccessibilityGranted()
        if let rawMode = defaults.string(forKey: PreferenceKey.transportMode),
           let mode = TransportMode(rawValue: rawMode) {
            self.transportMode = mode
        } else {
            self.transportMode = .auto
        }

        self.fileTransferService = FileTransferService(destinationDirectory: downloads)
        self.browser = BonjourBrowser()
        self.clipboardMonitor = ClipboardMonitor()
        self.notificationBridge = MacNotificationBridge()
        self.callHUD = IncomingCallHUD()

        configureCallbacks()
    }

    // MARK: Lifecycle

    func start() async {
        guard !started else { return }
        started = true
        fileTransferService.pruneStalePartials()
        RelayFileReceiver.pruneStalePartials(in: clipboardCacheDirectory)
        refreshLaunchAtLoginStatus()
        refreshTelHandler()
        notificationBridge.start()
        if clipboardSyncEnabled {
            clipboardMonitor.start()
        }
        lastLanIPv4s = LocalNetworkAddress.allPrivateIPv4s()
        startBrowser()
        startPathMonitor()
        startKeepalive()
        startLanUpgradeChecks()
        updateOffLanTransports()
        await startListener()
    }

    func quit() {
        ringResetTask?.cancel()
        lanUpgradeCheckTask?.cancel()
        pathMonitor?.cancel()
        stopRelay()
        NSApplication.shared.terminate(nil)
    }

    private func startListener() async {
        guard let tlsIdentity else {
            status = .stopped
            lastError = "The device TLS identity is unavailable"
            return
        }
        do {
            let serviceInfo = try AirBridgeServiceInfo(identity: identity, name: deviceName)
            var lastFailure: Error?
            // Prefer the stable port so hints and the pairing QR stay valid;
            // fall back to an ephemeral port only when it cannot be bound.
            for candidate in [AirBridgeDefaults.defaultPort, 0] {
                do {
                    let listener = try makeListener(
                        port: candidate,
                        serviceInfo: serviceInfo,
                        tlsIdentity: tlsIdentity
                    )
                    let port = try await listener.start()
                    self.listener = listener
                    self.listenerPort = port
                    if activeControlSession == nil {
                        status = .searching
                    }
                    if allowsLan {
                        Task { await self.sendLanEndpointHintToOffLanTransports() }
                    }
                    return
                } catch {
                    lastFailure = error
                }
            }
            throw lastFailure ?? AppError.listenerUnavailable
        } catch {
            status = .stopped
            lastError = error.localizedDescription
        }
    }

    private func makeListener(
        port: UInt16,
        serviceInfo: AirBridgeServiceInfo,
        tlsIdentity: TLSIdentity
    ) throws -> TLSListener {
        try TLSListener(
            port: port,
            identity: tlsIdentity,
            // The QR host cannot pin a not-yet-paired client certificate at the TLS
            // layer, so the listener admits handshakes and this app enforces trust:
            // pairing requires a live QR session, everything else requires a pinned
            // certificate from the TrustStore (see authenticateTrusted).
            verification: .pairing(expectedFingerprint: nil),
            serviceInfo: serviceInfo
        ) { [weak self] connection in
            guard let self else {
                connection.close()
                return
            }
            Task { await self.handleIncomingConnection(connection) }
        }
    }

    // MARK: Discovery

    private func startBrowser() {
        browser.start { [weak self] services in
            Task { @MainActor in self?.updateDiscoveredServices(services) }
        }
    }

    private func updateDiscoveredServices(_ services: [DiscoveredService]) {
        let relevant = services.filter { service in
            guard let txt = service.txt else { return false }
            return txt.os == .android && txt.deviceId != identity.deviceId
        }
        if relevant.map(\.id) != discoveredDevices.map(\.id) {
            resolvedEndpoints.removeAll()
        }
        discoveredDevices = relevant

        guard allowsLan, activeControlSession == nil, !hasActiveRelayTransfer else { return }
        let trustedIds = Set(trustedPeers.map(\.deviceId))
        let candidateIds = relevant.compactMap { service -> UUID? in
            guard let deviceId = service.txt?.deviceId, trustedIds.contains(deviceId) else {
                return nil
            }
            return deviceId
        }
        guard !candidateIds.isEmpty else { return }
        Task {
            for deviceId in candidateIds {
                if self.activeControlSession != nil || self.hasActiveRelayTransfer { break }
                await self.attemptLanUpgrade(to: deviceId)
            }
        }
    }

    private func restartBrowser() {
        resolvedEndpoints.removeAll()
        browser.stop()
        browser = BonjourBrowser()
        startBrowser()
    }

    private func startPathMonitor() {
        pathMonitor?.cancel()
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            let satisfied = path.status == .satisfied
            Task { @MainActor in
                self?.handleNetworkPathUpdate(pathSatisfied: satisfied)
            }
        }
        pathMonitor = monitor
        monitor.start(queue: DispatchQueue(label: "dev.airbridge.path.monitor"))
    }

    private func handleNetworkPathUpdate(pathSatisfied: Bool) {
        let currentIPv4s = LocalNetworkAddress.allPrivateIPv4s()
        let previousIPv4s = lastLanIPv4s
        let ipsChanged = currentIPv4s != previousIPv4s
        let lanAppeared = previousIPv4s.isEmpty && !currentIPv4s.isEmpty
        lastLanIPv4s = currentIPv4s

        if let session = activeControlSession {
            if currentIPv4s.isEmpty {
                resolvedEndpoints.removeAll()
                session.connection.close()
                return
            }
            guard ipsChanged || !pathSatisfied else { return }
            resolvedEndpoints.removeAll()
            if ipsChanged {
                restartBrowser()
            }
            probeSessionLiveness(session)
            return
        }

        if currentIPv4s.isEmpty {
            if ipsChanged {
                resolvedEndpoints.removeAll()
            }
            return
        }

        guard allowsLan, lanAppeared || ipsChanged else { return }
        restartBrowser()
        Task {
            await self.sendLanEndpointHintToOffLanTransports()
            await self.attemptLanUpgrade(ignoreCooldown: true)
        }
    }

    private func probeSessionLiveness(_ session: ControlSession) {
        let pingSentAt = Date()
        let ping = ControlEnvelope(
            payload: .ping(PingPayload(nonce: SecureRandom.hexToken(byteCount: 4)))
        )
        Task { [weak self] in
            do {
                try await session.connection.send(ping)
            } catch {
                session.connection.close()
                return
            }
            try? await Task.sleep(for: TransportTiming.pathChangePingTimeout)
            guard let self,
                  self.activeControlSession === session,
                  session.lastActivity < pingSentAt
            else { return }
            session.connection.close()
        }
    }

    private func endpoint(for deviceId: UUID) async throws -> ServiceResolver.Endpoint {
        if let cached = resolvedEndpoints[deviceId] {
            return cached
        }
        guard let service = discoveredDevices.first(where: { $0.txt?.deviceId == deviceId }) else {
            // Bonjour can't see the phone right now, but a live connection or LAN hint may still
            // say where it is.
            if let fallback = fallbackEndpoint(for: deviceId) { return fallback }
            throw AppError.peerUnavailable
        }
        do {
            let endpoint = try await ServiceResolver.resolve(
                name: service.name,
                type: service.type,
                domain: service.domain
            )
            resolvedEndpoints[deviceId] = endpoint
            return endpoint
        } catch {
            if let fallback = fallbackEndpoint(for: deviceId) { return fallback }
            throw error
        }
    }

    /// The phone's address without Bonjour: its live LAN control connection, else its latest
    /// LAN hint. Not cached, so a later Bonjour result still takes over.
    private func fallbackEndpoint(for deviceId: UUID) -> ServiceResolver.Endpoint? {
        let session = activeControlSession.flatMap { $0.peer.deviceId == deviceId ? $0 : nil }
        guard let found = LanAddressMatcher.fallbackEndpoint(
            sessionHost: session.flatMap { Self.remoteHost(of: $0.connection.connection) },
            hint: lanHints[deviceId],
            localHosts: LocalNetworkAddress.allPrivateIPv4s()
        ) else { return nil }
        return ServiceResolver.Endpoint(host: found.host, port: found.port)
    }

    /// The numeric address at the other end of a connection.
    private static func remoteHost(of connection: NWConnection) -> String? {
        guard case let .hostPort(host, _) = connection.endpoint else { return nil }
        switch host {
        case .ipv4(let address): return "\(address)"
        case .ipv6(let address): return "\(address)"
        case .name(let name, _): return name
        @unknown default: return nil
        }
    }

    // MARK: Incoming connections

    private func handleIncomingConnection(_ connection: TLSConnection) async {
        do {
            let channel = try await connection.receiveChannel(timeout: 10)
            switch channel {
            case .control:
                await handleControlConnection(connection)
            case .bulkFile:
                await handleBulkConnection(connection)
            }
        } catch {
            connection.close()
        }
    }

    private func handleControlConnection(_ connection: TLSConnection) async {
        do {
            let first = try await connection.receiveEnvelope(timeout: 15)
            if case .pairRequest(let request) = first.payload {
                await handlePairRequest(request, connection: connection)
                return
            }
            guard allowsLan else {
                connection.close()
                return
            }
            guard let peer = authenticateTrusted(connection) else {
                connection.close()
                return
            }
            let candidate = ControlSession(
                connection: connection,
                peer: peer,
                initiatorId: peer.deviceId
            )
            guard install(candidate) === candidate else { return }
            try await dispatch(first, on: candidate)
            await runControlLoop(candidate)
        } catch {
            connection.close()
        }
    }

    private func authenticateTrusted(_ connection: TLSConnection) -> TrustedPeer? {
        guard let presented = connection.peerCertificateFingerprint else { return nil }
        guard let peer = try? trustStore.peer(certificateSha256: presented) else { return nil }
        try? trustStore.updateLastSeen(deviceId: peer.deviceId, at: Self.nowMillis())
        return peer
    }

    /// Keeps the control channel whose initiator has the smaller device UUID (PROTOCOL §5.4).
    @discardableResult
    private func install(_ candidate: ControlSession) -> ControlSession {
        if let existing = activeControlSession {
            if candidate.initiatorId.uuidString < existing.initiatorId.uuidString {
                existing.connection.close()
                activeControlSession = candidate
            } else {
                candidate.connection.close()
                return existing
            }
        } else {
            activeControlSession = candidate
        }
        connectionDidChange()
        pushRemoteCapabilities(via: .lan)
        Task {
            try? await candidate.connection.send(
                ControlEnvelope(payload: .missedCallsRequest(self.missedCallTracker(for: candidate.peer.deviceId).request()))
            )
        }
        return candidate
    }

    private func connectionDidChange() {
        refreshActiveTransport()
        updateOffLanTransports()
    }

    private var allowsLan: Bool {
        transportMode == .auto || transportMode == .lan
    }

    func setTransportMode(_ mode: TransportMode) {
        guard transportMode != mode else {
            if mode == .lan {
                checkLanNow()
            } else if mode == .relay, relayURLValue == nil {
                lastError = Self.missingRelayURLError
            }
            return
        }
        transportMode = mode
    }

    private func applyTransportMode() {
        if lastError == Self.missingRelayURLError,
           transportMode != .relay || relayURLValue != nil {
            lastError = nil
        }

        switch transportMode {
        case .auto:
            updateOffLanTransports()
            if activeControlSession == nil, !hasActiveRelayTransfer {
                checkLanNow()
            }
        case .lan:
            updateOffLanTransports()
            checkLanNow()
        case .relay:
            if let session = activeControlSession {
                session.connection.close()
                activeControlSession = nil
            }
            if relayURLValue == nil {
                lastError = Self.missingRelayURLError
            }
            updateOffLanTransports()
        case .bluetooth:
            if let session = activeControlSession {
                session.connection.close()
                activeControlSession = nil
            }
            updateOffLanTransports()
        }
    }

    /// Recomputes the preferred transport according to `transportMode`.
    /// In `.auto` mode, priority is LAN mTLS > Relay > Bluetooth.
    private func refreshActiveTransport() {
        let transport: ActiveTransport?
        let peer: TrustedPeer?
        switch transportMode {
        case .auto:
            if let session = activeControlSession {
                transport = .lan
                peer = session.peer
            } else if let relayPeer {
                transport = .relay
                peer = relayPeer
            } else if let blePeer {
                transport = .bluetooth
                peer = blePeer
            } else {
                transport = nil
                peer = nil
            }
        case .lan:
            if let session = activeControlSession {
                transport = .lan
                peer = session.peer
            } else {
                transport = nil
                peer = nil
            }
        case .relay:
            if let relayPeer {
                transport = .relay
                peer = relayPeer
            } else {
                transport = nil
                peer = nil
            }
        case .bluetooth:
            if let blePeer {
                transport = .bluetooth
                peer = blePeer
            } else {
                transport = nil
                peer = nil
            }
        }

        let previous = activeTransport
        if previous != transport {
            activeTransport = transport
            deviceStatus = DeviceStatusState()
            callState.clear()
            callHUD.hide()
            callHUDSilenced = false
            callHUDAnswering = false
            callHUDDismissed = false
            callActiveSince = nil
            callAnswerTimeout?.cancel()
            callAnswerTimeout = nil
            if transport == nil {
                let dialWasPending = callDial.pending != nil
                callDialTimeout?.cancel()
                callDialTimeout = nil
                dialedNumberExpiry?.cancel()
                dialedNumberExpiry = nil
                callHUDFailureDismiss?.cancel()
                callHUDFailureDismiss = nil
                callHUDOutgoing = nil
                callDial = CallDialCoordinator()
                if dialWasPending {
                    showCallFailure("Your phone isn't connected.")
                }
            } else {
                // Another link took over: a dial in progress is still valid on it.
                renderCallHUD()
            }
            stopRingingPeerState()
        }
        if let peer {
            status = .connected
            peerName = peer.name
        } else {
            clearFetchApprovals()
            clearRemoteApprovals()
            if started {
                stopRingingPeerState()
                status = .searching
                peerName = nil
            } else {
                stopRingingPeerState()
                status = .stopped
            }
        }
    }

    private func runControlLoop(_ session: ControlSession) async {
        do {
            while !Task.isCancelled {
                let envelope = try await session.connection.receiveEnvelope(
                    timeout: TransportTiming.lanReceiveTimeout
                )
                session.lastActivity = Date()
                try await dispatch(envelope, on: session)
            }
        } catch {
            // The peer closed the channel or stopped answering.
        }
        session.connection.close()
        if activeControlSession === session {
            activeControlSession = nil
            connectionDidChange()
        }
    }

    // MARK: Outgoing connections

    private func ensureControlSession() async throws -> ControlSession {
        guard allowsLan else { throw AppError.peerUnavailable }
        if let existing = activeControlSession {
            return existing
        }
        let trustedIds = Set(trustedPeers.map(\.deviceId))
        guard let service = discoveredDevices.first(where: {
            guard let txt = $0.txt else { return false }
            return trustedIds.contains(txt.deviceId)
        }), let txt = service.txt else {
            throw AppError.peerUnavailable
        }
        return try await openControlSession(to: txt.deviceId)
    }

    private func openControlSession(to deviceId: UUID) async throws -> ControlSession {
        guard let tlsIdentity else { throw AppError.untrustedPeer }
        guard let peer = try trustStore.peer(deviceId: deviceId) else {
            throw AppError.peerUnavailable
        }
        let endpoint = try await endpoint(for: deviceId)
        let connection = try await TLSClient.connect(
            host: endpoint.host,
            port: endpoint.port,
            identity: tlsIdentity,
            verification: .trusted(trustStore)
        )
        try await connection.sendChannel(.control)

        let candidate = ControlSession(
            connection: connection,
            peer: peer,
            initiatorId: identity.deviceId
        )
        let session = install(candidate)
        if session === candidate {
            Task { await self.runControlLoop(candidate) }
            try await connection.send(ControlEnvelope(
                payload: .ping(PingPayload(nonce: SecureRandom.hexToken(byteCount: 4)))
            ))
        }
        return session
    }

    // MARK: Dispatch

    private func dispatch(_ envelope: ControlEnvelope, on session: ControlSession) async throws {
        try await dispatch(envelope, from: session.peer.deviceId, sourceIsLan: true) { reply in
            try await session.connection.send(reply)
        }
    }

    /// Shared packet handling for every transport. `reply` sends on the same
    /// link the envelope arrived on (LAN socket, BLE notifications or relay).
    private func dispatch(
        _ envelope: ControlEnvelope,
        from peerId: UUID,
        sourceIsLan: Bool,
        reply: (ControlEnvelope) async throws -> Void
    ) async throws {
        guard seenEnvelopeIds.insert(envelope.id).inserted else { return }
        if seenEnvelopeIds.count > 512 {
            seenEnvelopeIds.removeAll(keepingCapacity: true)
        }

        switch envelope.payload {
        case .ping(let ping):
            try await reply(
                ControlEnvelope(payload: .pong(PongPayload(nonce: ping.nonce)))
            )
        case .pong(let pong):
            pendingRelayPongs.removeValue(forKey: pong.nonce)?.resolve(with: .success(()))
        case .deviceStatus(let payload):
            deviceStatus.apply(payload)
        case .clipboardSet(let payload):
            handleRemoteClipboard(payload)
        case .notificationPost(let payload):
            notifications.apply(payload)
            notificationBridge.post(payload)
        case .notificationDismiss(let payload):
            handleRemoteDismiss(key: payload.key)
        case .notificationReply:
            break
        case .callState(let payload):
            handleCallState(payload)
        case .callAction:
            break
        case .fileOffer(let offer):
            try await handleFileOffer(offer)
        case .fileAccept(let accept):
            outgoingResponses[accept.transferId] = .accepted(accept)
        case .fileReject(let reject):
            outgoingResponses[reject.transferId] = .rejected(reject)
        case .fileComplete(let complete):
            handleFileComplete(complete)
        case .fileCancel(let cancel):
            handleRemoteFileCancel(cancel)
        case .fileSearchRequest(let request):
            await handleFileSearchRequest(request)
        case .fileSearchResults:
            break
        case .fileFetchStatus:
            break
        case .callDialStatus(let status):
            // A status for an earlier request returns nil and must not cancel the current timeout.
            let outcome = callDial.handle(status)
            if outcome != nil {
                callDialTimeout?.cancel()
                callDialTimeout = nil
            }
            switch outcome {
            case .dialing:
                // call_state active can arrive before this status; re-render so the
                // on-call banner picks up the dialed number.
                if callState.state == .active {
                    renderCallHUD()
                }
                dialedNumberExpiry?.cancel()
                dialedNumberExpiry = Task { @MainActor [weak self] in
                    try? await Task.sleep(for: .seconds(60))
                    guard !Task.isCancelled, let self else { return }
                    guard self.callState.state != .active else { return }
                    self.callDial.clearDialedNumber()
                    if case .calling = self.callHUDOutgoing {
                        self.callHUDOutgoing = nil
                        self.renderCallHUD()
                    }
                }
            case .refused(let reason):
                let message: String
                switch reason {
                case .disabled:
                    message = "Turn on Calls from Mac in AirBridge on your phone."
                case .noPermission:
                    message = "Allow AirBridge to make calls on your phone."
                case .invalidNumber:
                    message = "That isn't a number AirBridge can dial."
                case .busy:
                    message = "Your phone is already on a call."
                case .dialing:
                    message = "That isn't a number AirBridge can dial."
                }
                showCallFailure(message)
            case .noResponse, .none:
                break
            }
        case .missedCall(let missed):
            var tracker = missedCallTracker(for: peerId)
            if tracker.accept(missed) {
                saveMissedCallTracker(tracker, for: peerId)
                notificationBridge.postMissedCall(
                    missed,
                    from: peerId,
                    callBackNumber: missed.number.flatMap { PhoneNumberNormalizer.normalize($0) }
                )
            }
        case .callDial, .missedCallsRequest:
            break
        case .fileFetchRequest(let request):
            await handleFileFetchRequest(request)
        case .fsListRequest(let request):
            handleFsListRequest(request)
        case .fsListResponse:
            break
        case .fsReadRequest(let request):
            await handleFsReadRequest(request, reply: reply)
        case .fsMkdirRequest(let request):
            await handleFsMkdirRequest(request, reply: reply)
        case .fsOpResponse:
            break
        case .pairRequest:
            try await reply(
                ControlEnvelope(payload: .pairReject(PairRejectPayload(reason: .busy)))
            )
        case .pairAccept, .pairReject:
            break
        case .openUrl(let payload):
            guard OpenUrlPayload.isValidHttpUrl(payload.url),
                  let url = URL(string: payload.url)
            else { return }
            NSWorkspace.shared.open(url)
        case .ringDevice(let payload):
            switch payload.action {
            case .stop:
                stopRingingPeerState()
            case .start:
                if NSSound(named: NSSound.Name("Glass"))?.play() != true {
                    NSSound.beep()
                }
            }
        case .remoteCapabilitiesRequest:
            let granted = remoteExecutor.isAccessibilityGranted()
            if accessibilityGranted != granted {
                accessibilityGranted = granted
            }
            try await reply(ControlEnvelope(
                payload: .remoteCapabilities(
                    macRemotePolicy.capabilities(accessibilityGranted: granted)
                )
            ))
        case .remoteCapabilities, .remoteResult:
            break
        case .remoteSystemControl(let payload):
            await handleRemoteSystemControl(payload, sourceIsLan: sourceIsLan, reply: reply)
        case .remoteInput(let payload):
            handleRemoteInput(payload, sourceIsLan: sourceIsLan)
        case .remoteActionRun(let payload):
            await handleRemoteActionRun(payload, sourceIsLan: sourceIsLan, reply: reply)
        }
    }

    private func handleFileSearchRequest(_ request: FileSearchRequestPayload) async {
        if !remoteFileSearchEnabled {
            try? await send(.fileSearchResults(FileSearchResultsPayload(
                requestId: request.requestId,
                results: [],
                error: "Remote file search is turned off on this Mac"
            )))
            return
        }
        if searchableDirectories.isEmpty {
            try? await send(.fileSearchResults(FileSearchResultsPayload(
                requestId: request.requestId,
                results: [],
                error: "No searchable folders are set on this Mac"
            )))
            return
        }

        let roots = searchableDirectories
        fileSearchTask?.cancel()
        fileSearchTask = Task { [weak self] in
            let matches = await Task.detached(priority: .userInitiated) {
                LocalFileSearcher.search(
                    query: request.query,
                    in: roots,
                    limit: request.limit ?? 10
                )
            }.value
            guard !Task.isCancelled, let self else { return }
            let results = matches.prefix(25).map { match in
                FileSearchResult(
                    resultId: self.searchResultCache.store(url: match.url),
                    name: match.name,
                    folder: match.folder,
                    size: match.size,
                    modifiedAt: match.modifiedAt,
                    mime: match.mime
                )
            }
            try? await self.send(.fileSearchResults(FileSearchResultsPayload(
                requestId: request.requestId,
                results: results
            )))
        }
    }

    private func handleFileFetchRequest(_ request: FileFetchRequestPayload) async {
        guard remoteFileSearchEnabled,
              let url = searchResultCache.resolve(resultId: request.resultId),
              let safeURL = LocalFileSearcher.isSafeCandidate(
                  url,
                  within: searchableDirectories
              )
        else {
            try? await send(.fileFetchStatus(FileFetchStatusPayload(
                resultId: request.resultId,
                status: .unavailable
            )))
            return
        }
        guard remoteFetchRequiresApproval else {
            sendFiles([safeURL])
            return
        }
        guard !pendingFetchApprovals.contains(where: { $0.resultId == request.resultId }) else {
            try? await send(.fileFetchStatus(FileFetchStatusPayload(
                resultId: request.resultId,
                status: .awaitingApproval
            )))
            return
        }

        let folderName = safeURL.deletingLastPathComponent().lastPathComponent
        let detail: String
        if let fileSize = (try? safeURL.resourceValues(forKeys: [.fileSizeKey]))?.fileSize {
            let sizeText = ByteCountFormatter.string(
                fromByteCount: Int64(fileSize),
                countStyle: .file
            )
            detail = folderName.isEmpty ? sizeText : "\(folderName) · \(sizeText)"
        } else {
            detail = folderName
        }
        let entry = PendingFetchApproval(
            resultId: request.resultId,
            url: safeURL,
            fileName: safeURL.lastPathComponent,
            detail: detail
        )
        pendingFetchApprovals.append(entry)
        try? await send(.fileFetchStatus(FileFetchStatusPayload(
            resultId: entry.resultId,
            status: .awaitingApproval
        )))
        guard pendingFetchApprovals.contains(where: { $0.resultId == entry.resultId }) else { return }
        let resultId = entry.resultId
        let timeoutTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(Self.fetchApprovalTimeout))
            guard !Task.isCancelled, let self else { return }
            // Drop the handle first so resolve doesn't cancel this task before sending `denied`.
            self.fetchApprovalTimeouts[resultId] = nil
            await self.resolveFetchApproval(resultId, allowed: false)
        }
        fetchApprovalTimeouts[resultId] = timeoutTask
        showNextFetchApproval()
    }

    private func showNextFetchApproval() {
        guard let head = pendingFetchApprovals.first else {
            fetchApprovalHUD.hide()
            return
        }
        fetchApprovalHUD.show(
            phoneName: peerName ?? "Your phone",
            fileName: head.fileName,
            detail: head.detail,
            onAllow: { [weak self] in
                Task { await self?.resolveFetchApproval(head.resultId, allowed: true) }
            },
            onDeny: { [weak self] in
                Task { await self?.resolveFetchApproval(head.resultId, allowed: false) }
            }
        )
    }

    private func resolveFetchApproval(_ resultId: UUID, allowed: Bool) async {
        guard let index = pendingFetchApprovals.firstIndex(where: { $0.resultId == resultId }) else {
            return
        }
        let entry = pendingFetchApprovals.remove(at: index)
        fetchApprovalTimeouts.removeValue(forKey: resultId)?.cancel()
        if allowed {
            if remoteFileSearchEnabled,
               let safeURL = LocalFileSearcher.isSafeCandidate(
                   entry.url,
                   within: searchableDirectories
               ) {
                sendFiles([safeURL])
            } else {
                try? await send(.fileFetchStatus(FileFetchStatusPayload(
                    resultId: resultId,
                    status: .unavailable
                )))
            }
        } else {
            try? await send(.fileFetchStatus(FileFetchStatusPayload(
                resultId: resultId,
                status: .denied
            )))
        }
        showNextFetchApproval()
    }

    private func clearFetchApprovals() {
        for task in fetchApprovalTimeouts.values {
            task.cancel()
        }
        fetchApprovalTimeouts.removeAll()
        pendingFetchApprovals.removeAll()
        fetchApprovalHUD.hide()
    }

    // MARK: Full Mac file storage access

    func openFullDiskAccessSettings() {
        if let url = URL(
            string: "x-apple.systempreferences:com.apple.preference.security?Privacy_AllFiles"
        ) {
            NSWorkspace.shared.open(url)
        }
    }

    private func makeStorageEngine() -> MacStorageEngine {
        MacStorageEngine(
            fullStorageAccess: fullStorageAccessEnabled,
            homeDirectory: FileManager.default.homeDirectoryForCurrentUser,
            customDirectories: searchableDirectories,
            writable: storageWriteEnabled
        )
    }

    private func handleFsListRequest(_ request: FsListRequestPayload) {
        if !fullStorageAccessEnabled && !remoteFileSearchEnabled {
            let response = FsListResponsePayload(
                requestId: request.requestId,
                path: request.path ?? "",
                entries: [],
                writable: false,
                error: "Mac storage access is disabled"
            )
            Task { [weak self] in
                try? await self?.send(.fsListResponse(response))
            }
            return
        }

        let engine = makeStorageEngine()
        let path = request.path
        let includeHidden = request.includeHidden ?? false
        let requestId = request.requestId
        Task { [weak self] in
            let response = await Task.detached(priority: .userInitiated) {
                do {
                    let listing = try engine.list(path: path, includeHidden: includeHidden)
                    return FsListResponsePayload(
                        requestId: requestId,
                        path: listing.path,
                        entries: listing.entries,
                        writable: listing.writable
                    )
                } catch {
                    return FsListResponsePayload(
                        requestId: requestId,
                        path: path ?? "",
                        entries: [],
                        writable: false,
                        error: Self.relayErrorText(error.localizedDescription)
                    )
                }
            }.value
            try? await self?.send(.fsListResponse(response))
        }
    }

    private func handleFsReadRequest(
        _ request: FsReadRequestPayload,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        guard fullStorageAccessEnabled || remoteFileSearchEnabled else {
            try? await reply(ControlEnvelope(payload: .fsOpResponse(FsOpResponsePayload(
                requestId: request.requestId,
                ok: false,
                error: "Mac storage access is disabled"
            ))))
            return
        }

        let engine = makeStorageEngine()
        let fileURL: URL
        do {
            fileURL = try engine.resolveReadableFile(path: request.path)
        } catch {
            try? await reply(ControlEnvelope(payload: .fsOpResponse(FsOpResponsePayload(
                requestId: request.requestId,
                ok: false,
                error: Self.relayErrorText(error.localizedDescription)
            ))))
            return
        }

        sendFiles([fileURL], transferId: request.transferId, purpose: .storageFetch)
    }

    private func handleFsMkdirRequest(
        _ request: FsMkdirRequestPayload,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        guard storageWriteEnabled else {
            try? await reply(ControlEnvelope(payload: .fsOpResponse(FsOpResponsePayload(
                requestId: request.requestId,
                ok: false,
                error: "Write access is disabled on this Mac"
            ))))
            return
        }
        guard fullStorageAccessEnabled || remoteFileSearchEnabled else {
            try? await reply(ControlEnvelope(payload: .fsOpResponse(FsOpResponsePayload(
                requestId: request.requestId,
                ok: false,
                error: "Mac storage access is disabled"
            ))))
            return
        }

        let engine = makeStorageEngine()
        let parentPath = request.parentPath
        let name = request.name
        let requestId = request.requestId
        let response = await Task.detached(priority: .userInitiated) {
            do {
                let entry = try engine.createDirectory(parentPath: parentPath, name: name)
                return FsOpResponsePayload(requestId: requestId, ok: true, entry: entry)
            } catch {
                return FsOpResponsePayload(
                    requestId: requestId,
                    ok: false,
                    error: Self.relayErrorText(error.localizedDescription)
                )
            }
        }.value
        try? await reply(ControlEnvelope(payload: .fsOpResponse(response)))
    }

    private func moveOrCopyToDestination(
        _ sourceURL: URL,
        fileName: String,
        directory: URL
    ) -> URL {
        let sanitized = FilenameSanitizer.sanitize(fileName)
        let destination = FilenameSanitizer.availableURL(for: sanitized, in: directory)
        let fm = FileManager.default
        do {
            try fm.moveItem(at: sourceURL, to: destination)
            return destination
        } catch {
            if (try? fm.copyItem(at: sourceURL, to: destination)) != nil {
                try? fm.removeItem(at: sourceURL)
                return destination
            }
            return sourceURL
        }
    }

    // MARK: Mac Remote

    func refreshAccessibilityStatus() {
        let granted = remoteExecutor.isAccessibilityGranted()
        if accessibilityGranted != granted {
            accessibilityGranted = granted
            pushRemoteCapabilitiesIfConnected()
        }
    }

    func requestAccessibilityPermission() {
        remoteExecutor.promptForAccessibility()
        refreshAccessibilityStatus()
    }

    func addRemoteAction(_ action: MacRemoteActionConfig) {
        macRemotePolicy.actions.append(action)
    }

    func removeRemoteAction(id: UUID) {
        macRemotePolicy.actions.removeAll { $0.id == id }
    }

    func updateRemoteAction(_ action: MacRemoteActionConfig) {
        guard let index = macRemotePolicy.actions.firstIndex(where: { $0.id == action.id }) else {
            return
        }
        macRemotePolicy.actions[index] = action
    }

    private func persistMacRemotePolicy() {
        guard let data = try? JSONEncoder().encode(macRemotePolicy) else { return }
        defaults.set(data, forKey: PreferenceKey.macRemotePolicy)
    }

    private func pushRemoteCapabilitiesIfConnected() {
        guard activeControlSession != nil || relayPeer != nil || blePeer != nil else { return }
        let payload = macRemotePolicy.capabilities(accessibilityGranted: accessibilityGranted)
        Task { [weak self] in
            try? await self?.send(.remoteCapabilities(payload))
        }
    }

    private func pushRemoteCapabilities(via transport: ActiveTransport) {
        let granted = remoteExecutor.isAccessibilityGranted()
        if accessibilityGranted != granted {
            accessibilityGranted = granted
        }
        let payload = macRemotePolicy.capabilities(accessibilityGranted: granted)
        let envelope = ControlEnvelope(payload: .remoteCapabilities(payload))
        Task { [weak self] in
            guard let self else { return }
            switch transport {
            case .lan:
                try? await self.activeControlSession?.connection.send(envelope)
            case .relay:
                if let relay = self.relayTransport, await relay.isConnected {
                    try? await relay.send(envelope)
                }
            case .bluetooth:
                if let ble = self.bleTransport, ble.isConnected {
                    try? await ble.send(envelope)
                }
            }
        }
    }

    private func handleRemoteSystemControl(
        _ payload: RemoteSystemControlPayload,
        sourceIsLan: Bool,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        let granted = remoteExecutor.isAccessibilityGranted()
        if accessibilityGranted != granted {
            accessibilityGranted = granted
            pushRemoteCapabilitiesIfConnected()
        }
        let decision = MacRemotePolicy.evaluateSystemControl(
            payload.command,
            config: macRemotePolicy,
            isLan: sourceIsLan,
            accessibilityGranted: granted
        )
        switch decision {
        case .allow:
            let requestId = payload.requestId
            let command = payload.command
            Task { [weak self] in
                guard let self else { return }
                let result = await self.remoteExecutor.executeSystemControl(command)
                try? await self.send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: result.status,
                    output: result.output,
                    exitCode: result.exitCode
                )))
            }
        case .reject(let status, let message):
            try? await reply(ControlEnvelope(payload: .remoteResult(RemoteResultPayload(
                requestId: payload.requestId,
                status: status,
                output: MacRemoteOutput.truncateUTF8(message)
            ))))
        case .requireApproval(let title, let detail):
            await enqueueRemoteApproval(
                requestId: payload.requestId,
                title: title,
                detail: detail,
                operation: .systemControl(payload.command),
                reply: reply
            )
        }
    }

    private func handleRemoteInput(_ payload: RemoteInputPayload, sourceIsLan: Bool) {
        if let rejection = MacRemotePolicy.evaluateInput(
            payload,
            config: macRemotePolicy,
            isLan: sourceIsLan,
            accessibilityGranted: accessibilityGranted
        ) {
            if rejection == .permissionRequired {
                refreshAccessibilityStatus()
            }
            return
        }
        remoteExecutor.executeInput(payload)
    }

    private func handleRemoteActionRun(
        _ payload: RemoteActionRunPayload,
        sourceIsLan: Bool,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        let (resolved, decision) = MacRemotePolicy.evaluateActionRun(
            payload,
            config: macRemotePolicy,
            isLan: sourceIsLan
        )
        switch decision {
        case .allow:
            guard let resolved else { return }
            let requestId = payload.requestId
            Task { [weak self] in
                guard let self else { return }
                let result = await self.remoteExecutor.executeAction(resolved)
                try? await self.send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: result.status,
                    output: result.output,
                    exitCode: result.exitCode
                )))
            }
        case .reject(let status, let message):
            try? await reply(ControlEnvelope(payload: .remoteResult(RemoteResultPayload(
                requestId: payload.requestId,
                status: status,
                output: MacRemoteOutput.truncateUTF8(message)
            ))))
        case .requireApproval(let title, let detail):
            guard let resolved else { return }
            await enqueueRemoteApproval(
                requestId: payload.requestId,
                title: title,
                detail: detail,
                operation: .action(resolved),
                reply: reply
            )
        }
    }

    private func enqueueRemoteApproval(
        requestId: UUID,
        title: String,
        detail: String,
        operation: PendingRemoteOperation,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        guard !pendingRemoteApprovals.contains(where: { $0.requestId == requestId }) else {
            try? await reply(ControlEnvelope(payload: .remoteResult(RemoteResultPayload(
                requestId: requestId,
                status: .awaitingApproval
            ))))
            return
        }

        let entry = PendingRemoteApproval(
            requestId: requestId,
            title: title,
            detail: detail,
            operation: operation
        )
        pendingRemoteApprovals.append(entry)
        try? await reply(ControlEnvelope(payload: .remoteResult(RemoteResultPayload(
            requestId: requestId,
            status: .awaitingApproval
        ))))
        guard pendingRemoteApprovals.contains(where: { $0.requestId == requestId }) else { return }
        let timeoutTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(Self.remoteApprovalTimeout))
            guard !Task.isCancelled, let self else { return }
            self.remoteApprovalTimeouts[requestId] = nil
            await self.resolveRemoteApproval(requestId, allowed: false)
        }
        remoteApprovalTimeouts[requestId] = timeoutTask
        showNextRemoteApproval()
    }

    private func showNextRemoteApproval() {
        guard let head = pendingRemoteApprovals.first else {
            remoteApprovalHUD.hide()
            return
        }
        remoteApprovalHUD.show(
            phoneName: peerName ?? "Your phone",
            title: head.title,
            detail: head.detail,
            onAllow: { [weak self] in
                Task { await self?.resolveRemoteApproval(head.requestId, allowed: true) }
            },
            onDeny: { [weak self] in
                Task { await self?.resolveRemoteApproval(head.requestId, allowed: false) }
            }
        )
    }

    private func resolveRemoteApproval(_ requestId: UUID, allowed: Bool) async {
        guard let index = pendingRemoteApprovals.firstIndex(where: { $0.requestId == requestId }) else {
            return
        }
        let entry = pendingRemoteApprovals.remove(at: index)
        remoteApprovalTimeouts.removeValue(forKey: requestId)?.cancel()
        showNextRemoteApproval()

        guard allowed else {
            try? await send(.remoteResult(RemoteResultPayload(
                requestId: requestId,
                status: .denied,
                output: "Denied on Mac"
            )))
            return
        }

        let result: (status: RemoteResultStatus, output: String?, exitCode: Int?)
        switch entry.operation {
        case .systemControl(let command):
            guard macRemotePolicy.enabled, macRemotePolicy.quickControlsEnabled else {
                try? await send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: .disabled,
                    output: "Mac Remote quick controls are disabled"
                )))
                return
            }
            result = await remoteExecutor.executeSystemControl(command)
        case .action(let resolved):
            guard macRemotePolicy.enabled, macRemotePolicy.actionsEnabled else {
                try? await send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: .disabled,
                    output: "Mac Remote actions are disabled"
                )))
                return
            }
            if case .rawShell = resolved, !macRemotePolicy.rawShellEnabled {
                try? await send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: .disabled,
                    output: "Raw shell commands are disabled"
                )))
                return
            }
            result = await remoteExecutor.executeAction(resolved)
        }

        try? await send(.remoteResult(RemoteResultPayload(
            requestId: requestId,
            status: result.status,
            output: result.output,
            exitCode: result.exitCode
        )))
    }

    private func clearRemoteApprovals() {
        for task in remoteApprovalTimeouts.values {
            task.cancel()
        }
        remoteApprovalTimeouts.removeAll()
        pendingRemoteApprovals.removeAll()
        remoteApprovalHUD.hide()
    }

    private func send(_ payload: PacketPayload) async throws {
        try await send(ControlEnvelope(payload: payload))
    }

    /// Routes an envelope according to `transportMode`.
    /// In `.auto` mode, priority is LAN mTLS > Relay > Bluetooth.
    private func send(_ envelope: ControlEnvelope) async throws {
        switch transportMode {
        case .auto:
            if let session = activeControlSession {
                try await session.connection.send(envelope)
                return
            }
            try await sendOffLan(envelope)
        case .lan:
            guard let session = activeControlSession else {
                throw AppError.notConnected
            }
            try await session.connection.send(envelope)
        case .relay:
            guard let relay = relayTransport, await relay.isConnected else {
                throw AppError.notConnected
            }
            try await relay.send(envelope)
        case .bluetooth:
            guard let ble = bleTransport, ble.isConnected else {
                throw AppError.notConnected
            }
            try await ble.send(envelope)
        }
    }

    /// Sends over the blind relay or nearby Bluetooth session (no LAN), honoring `transportMode`.
    private func sendOffLan(_ envelope: ControlEnvelope) async throws {
        switch transportMode {
        case .auto:
            if let relay = relayTransport, await relay.isConnected {
                try await relay.send(envelope)
                return
            }
            if let ble = bleTransport, ble.isConnected {
                try await ble.send(envelope)
                return
            }
        case .relay:
            if let relay = relayTransport, await relay.isConnected {
                try await relay.send(envelope)
                return
            }
        case .bluetooth:
            if let ble = bleTransport, ble.isConnected {
                try await ble.send(envelope)
                return
            }
        case .lan:
            break
        }
        throw AppError.notConnected
    }

    // MARK: Off-LAN continuity transports

    private var relayURLValue: URL? {
        let trimmed = relayURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              let url = URL(string: trimmed),
              let scheme = url.scheme?.lowercased(),
              ["ws", "wss", "http", "https"].contains(scheme),
              url.host != nil
        else { return nil }
        return url
    }

    var relayURLIsValid: Bool { relayURL.isEmpty || relayURLValue != nil }

    /// Starts/stops the BLE and relay transports from `transportMode` and preferences.
    private func updateOffLanTransports() {
        guard !updatingOffLanTransports else { return }
        updatingOffLanTransports = true
        defer { updatingOffLanTransports = false }

        let hasPeers = !trustedPeers.isEmpty
        let shouldRunBle: Bool
        let shouldRunRelay: Bool

        switch transportMode {
        case .auto:
            shouldRunBle = bleFallbackEnabled && hasPeers
            // Relay yields to a live LAN control session once no relay file transfer is active,
            // and comes back when it drops.
            let keepRelayForTransfer = activeControlSession != nil && hasActiveRelayTransfer
            shouldRunRelay = relayEnabled && relayURLValue != nil && hasPeers &&
                (activeControlSession == nil || keepRelayForTransfer)
        case .lan:
            shouldRunBle = false
            shouldRunRelay = false
        case .relay:
            shouldRunBle = false
            shouldRunRelay = relayURLValue != nil && hasPeers
        case .bluetooth:
            shouldRunBle = hasPeers
            shouldRunRelay = false
        }

        if transportMode == .relay && relayURLValue == nil {
            lastError = Self.missingRelayURLError
        } else if lastError == Self.missingRelayURLError {
            lastError = nil
        }

        if shouldRunBle {
            startBleIfNeeded()
        } else {
            stopBle()
        }

        if shouldRunRelay {
            startRelayIfNeeded()
        } else {
            stopRelay()
        }

        refreshActiveTransport()
    }

    private func startBleIfNeeded() {
        guard bleTransport == nil else { return }
        let transport = BlePeripheralTransport(
            identity: identity,
            trustStore: trustStore,
            onStateChange: { [weak self] state in
                Task { @MainActor in self?.bluetoothState = state }
            },
            onConnected: { [weak self] peer in
                Task { @MainActor in self?.handleOffLanConnected(peer, via: .bluetooth) }
            },
            onDisconnected: { [weak self] in
                Task { @MainActor in self?.handleOffLanDisconnected(via: .bluetooth) }
            },
            onEnvelope: { [weak self] envelope, peer in
                Task { @MainActor in await self?.dispatchOffLan(envelope, from: peer.deviceId) }
            },
            onBinaryPayload: { [weak self] data, peer in
                Task { @MainActor in
                    await self?.handleBinaryPayload(data, peer: peer, via: .bluetooth)
                }
            }
        )
        bleTransport = transport
        transport.start()
    }

    private func stopBle() {
        guard let transport = bleTransport else { return }
        bleTransport = nil
        blePeer = nil
        bluetoothState = .unknown
        transport.stop()
    }

    private func startRelayIfNeeded() {
        // The relay room is derived per peer pair. With more than one paired
        // phone the first (name-sorted) peer is used; BLE still serves the rest.
        guard let url = relayURLValue, let peer = trustedPeers.first else { return }
        if relayTransport != nil,
           relayTransportURL == relayURL,
           relayTargetPeerId == peer.deviceId {
            return
        }
        stopRelay()
        let (binaryStream, binaryContinuation) = AsyncStream<(Data, TrustedPeer)>.makeStream()
        relayBinaryContinuation = binaryContinuation
        relayBinaryConsumerTask = Task { @MainActor [weak self] in
            for await (data, peer) in binaryStream {
                guard !Task.isCancelled, let self else { break }
                await self.handleRelayBinaryPayload(data, peer: peer)
            }
        }
        let transport = RelayClientTransport(
            identity: identity,
            trustStore: trustStore,
            peer: peer,
            baseURL: url,
            onConnected: { [weak self] peer in
                Task { @MainActor in self?.handleOffLanConnected(peer, via: .relay) }
            },
            onDisconnected: { [weak self] in
                Task { @MainActor in self?.handleOffLanDisconnected(via: .relay) }
            },
            onEnvelope: { [weak self] envelope, peer in
                Task { @MainActor in
                    if case .fileOffer(let offer) = envelope.payload {
                        self?.relayOfferedTransfers.insert(offer.transferId)
                    }
                    await self?.dispatchOffLan(envelope, from: peer.deviceId)
                }
            },
            onBinaryPayload: { [weak self] data, peer in
                if data.first == LanEndpointHint.magic {
                    Task { @MainActor in
                        await self?.handleLanEndpointHint(data, from: peer)
                    }
                } else {
                    binaryContinuation.yield((data, peer))
                }
            }
        )
        relayTransport = transport
        relayTransportURL = relayURL
        relayTargetPeerId = peer.deviceId
        Task { await transport.start() }
    }

    private func stopRelay() {
        relayBinaryContinuation?.finish()
        relayBinaryContinuation = nil
        relayBinaryConsumerTask?.cancel()
        relayBinaryConsumerTask = nil
        failAllPendingRelayPongs(with: AppError.notConnected)
        guard let transport = relayTransport else { return }
        relayTransport = nil
        relayPeer = nil
        relayTransportURL = nil
        relayTargetPeerId = nil
        Task { await transport.stop() }
    }

    private func failAllPendingRelayPongs(with error: Error) {
        let waiters = pendingRelayPongs
        pendingRelayPongs.removeAll()
        for waiter in waiters.values {
            waiter.resolve(with: .failure(error))
        }
    }

    private func handleOffLanConnected(_ peer: TrustedPeer, via transport: ActiveTransport) {
        switch transport {
        case .bluetooth: blePeer = peer
        case .relay: relayPeer = peer
        case .lan: return
        }
        try? trustStore.updateLastSeen(deviceId: peer.deviceId, at: Self.nowMillis())
        refreshActiveTransport()
        pushRemoteCapabilities(via: transport)
        let missedRequest = ControlEnvelope(payload: .missedCallsRequest(missedCallTracker(for: peer.deviceId).request()))
        Task { [weak self] in
            guard let self else { return }
            switch transport {
            case .bluetooth:
                if let ble = self.bleTransport, ble.isConnected {
                    try? await ble.send(missedRequest)
                }
            case .relay:
                if let relay = self.relayTransport, await relay.isConnected {
                    try? await relay.send(missedRequest)
                }
            case .lan:
                break
            }
        }
        Task { await self.sendLanEndpointHint(via: transport) }
    }

    private func handleOffLanDisconnected(via transport: ActiveTransport) {
        let removedPeerId: UUID?
        switch transport {
        case .bluetooth:
            removedPeerId = blePeer?.deviceId
            blePeer = nil
        case .relay:
            removedPeerId = relayPeer?.deviceId
            relayPeer = nil
            activeOutgoingRelayTransfers.removeAll()
            relayFileReceiver.suspendAll()
            failAllPendingRelayPongs(with: AppError.notConnected)
        case .lan:
            return
        }
        if let removedPeerId,
           blePeer?.deviceId != removedPeerId,
           relayPeer?.deviceId != removedPeerId {
            lanHints[removedPeerId] = nil
        }
        refreshActiveTransport()
    }

    // MARK: Intelligent LAN upgrade

    private var hasActiveRelayTransfer: Bool {
        guard relayTransport != nil else { return false }
        if activeOutgoingRelayTransfers.contains(where: { id in
            transfers.first(where: { $0.id == id })?.isActive == true
                || outgoingClipboardImageTransfers.contains(id)
        }) {
            return true
        }
        return relayOfferedTransfers.contains { id in
            transfers.first(where: { $0.id == id })?.isActive == true
                || clipboardImageTransferIds.contains(id)
        }
    }

    private func yieldRelayIfIdle() {
        if activeControlSession != nil, relayTransport != nil, !hasActiveRelayTransfer {
            updateOffLanTransports()
        }
    }

    private func makeLanEndpointHintData() -> Data? {
        guard let port = listenerPort, port > 0 else { return nil }
        let hosts = Array(LocalNetworkAddress.allPrivateIPv4s().prefix(LanEndpointHint.maxHosts))
        guard !hosts.isEmpty else { return nil }
        guard let hint = try? LanEndpointHint(hosts: hosts, port: port),
              let data = try? hint.encode()
        else { return nil }
        return data
    }

    private func sendLanEndpointHint(via transport: ActiveTransport) async {
        guard allowsLan, let data = makeLanEndpointHintData() else { return }
        switch transport {
        case .bluetooth:
            if let ble = bleTransport, ble.isConnected {
                try? await ble.sendRawPayload(data)
            }
        case .relay:
            if let relay = relayTransport, await relay.isConnected {
                try? await relay.sendRawPayload(data)
            }
        case .lan:
            break
        }
    }

    private func sendLanEndpointHintToOffLanTransports() async {
        guard allowsLan, let data = makeLanEndpointHintData() else { return }
        if let ble = bleTransport, ble.isConnected {
            try? await ble.sendRawPayload(data)
        }
        if let relay = relayTransport, await relay.isConnected {
            try? await relay.sendRawPayload(data)
        }
    }

    private func handleBinaryPayload(
        _ data: Data,
        peer: TrustedPeer,
        via transport: ActiveTransport
    ) async {
        if data.first == LanEndpointHint.magic {
            await handleLanEndpointHint(data, from: peer)
            return
        }
        guard transport == .relay else { return }
        await handleRelayBinaryPayload(data, peer: peer)
    }

    private func handleLanEndpointHint(_ data: Data, from peer: TrustedPeer) async {
        guard let hint = try? LanEndpointHint.decode(data) else { return }
        if hint.hosts.isEmpty {
            lanHints[peer.deviceId] = nil
            return
        }
        lanHints[peer.deviceId] = hint
        guard allowsLan, activeControlSession == nil, !hasActiveRelayTransfer else { return }
        await attemptLanUpgrade(to: peer.deviceId, preferredHint: hint)
    }

    private func startLanUpgradeChecks() {
        lanUpgradeCheckTask?.cancel()
        lanUpgradeCheckTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: TransportTiming.lanUpgradeCheckInterval)
                guard let self else { return }
                await self.runPeriodicLanUpgradeCheck()
            }
        }
    }

    private func runPeriodicLanUpgradeCheck() async {
        guard allowsLan,
              activeControlSession == nil,
              !hasActiveRelayTransfer,
              !LocalNetworkAddress.allPrivateIPv4s().isEmpty
        else { return }
        if transportMode == .auto, blePeer == nil, relayPeer == nil {
            return
        }
        await attemptLanUpgrade(ignoreCooldown: false)
    }

    func checkLanNow() {
        guard allowsLan, activeControlSession == nil else { return }
        restartBrowser()
        Task {
            await self.sendLanEndpointHintToOffLanTransports()
            await self.attemptLanUpgrade(ignoreCooldown: true)
        }
    }

    private func attemptLanUpgrade(ignoreCooldown: Bool = false) async {
        guard allowsLan, activeControlSession == nil, !hasActiveRelayTransfer else { return }
        var seen = Set<UUID>()
        var candidateIds: [UUID] = []
        for id in [blePeer?.deviceId, relayPeer?.deviceId].compactMap({ $0 }) {
            if seen.insert(id).inserted { candidateIds.append(id) }
        }
        let trustedIds = Set(trustedPeers.map(\.deviceId))
        for service in discoveredDevices {
            guard let id = service.txt?.deviceId,
                  trustedIds.contains(id),
                  seen.insert(id).inserted
            else { continue }
            candidateIds.append(id)
        }
        for deviceId in candidateIds {
            if activeControlSession != nil || hasActiveRelayTransfer { break }
            await attemptLanUpgrade(to: deviceId, ignoreCooldown: ignoreCooldown)
        }
    }

    private func attemptLanUpgrade(
        to deviceId: UUID,
        preferredHint: LanEndpointHint? = nil,
        ignoreCooldown: Bool = false
    ) async {
        guard allowsLan,
              activeControlSession == nil,
              !hasActiveRelayTransfer,
              !lanUpgradeInFlight.contains(deviceId),
              let tlsIdentity,
              let peer = try? trustStore.peer(deviceId: deviceId)
        else { return }

        let now = Date()
        if !ignoreCooldown,
           let last = lastLanUpgradeAttempt[deviceId],
           now.timeIntervalSince(last) < TransportTiming.lanUpgradeCooldown {
            return
        }

        let localHosts = LocalNetworkAddress.allPrivateIPv4s()
        guard !localHosts.isEmpty else { return }

        lastLanUpgradeAttempt[deviceId] = now
        lanUpgradeInFlight.insert(deviceId)
        defer { lanUpgradeInFlight.remove(deviceId) }

        if let hint = preferredHint ?? lanHints[deviceId] {
            let candidates = LanAddressMatcher.prioritizeCandidates(
                remoteHosts: hint.hosts,
                localHosts: localHosts
            )
            for host in candidates {
                guard allowsLan, activeControlSession == nil, !hasActiveRelayTransfer else { return }
                if let connection = try? await TLSClient.connect(
                    host: host,
                    port: hint.port,
                    identity: tlsIdentity,
                    verification: .trusted(trustStore),
                    timeout: TransportTiming.lanProbeTimeout
                ) {
                    await installProbedControlConnection(connection, peer: peer)
                    return
                }
            }
        }

        guard activeControlSession == nil,
              !hasActiveRelayTransfer,
              discoveredDevices.contains(where: { $0.txt?.deviceId == deviceId })
        else { return }

        do {
            let resolved = try await endpoint(for: deviceId)
            guard allowsLan, activeControlSession == nil, !hasActiveRelayTransfer else { return }
            let connection = try await TLSClient.connect(
                host: resolved.host,
                port: resolved.port,
                identity: tlsIdentity,
                verification: .trusted(trustStore),
                timeout: TransportTiming.lanProbeTimeout
            )
            await installProbedControlConnection(connection, peer: peer)
        } catch {
            resolvedEndpoints[deviceId] = nil
        }
    }

    private func installProbedControlConnection(
        _ connection: TLSConnection,
        peer: TrustedPeer
    ) async {
        guard allowsLan, !hasActiveRelayTransfer else {
            connection.close()
            return
        }
        do {
            try await connection.sendChannel(.control)
        } catch {
            connection.close()
            return
        }

        let candidate = ControlSession(
            connection: connection,
            peer: peer,
            initiatorId: identity.deviceId
        )
        let session = install(candidate)
        guard session === candidate else { return }
        Task { await self.runControlLoop(candidate) }
        do {
            try await connection.send(ControlEnvelope(
                payload: .ping(PingPayload(nonce: SecureRandom.hexToken(byteCount: 4)))
            ))
        } catch {
            connection.close()
        }
    }

    /// Handles a Continuity envelope that arrived over BLE or the relay.
    private func dispatchOffLan(_ envelope: ControlEnvelope, from peerId: UUID) async {
        do {
            try await dispatch(envelope, from: peerId, sourceIsLan: false) { [weak self] reply in
                guard let self else { throw AppError.notConnected }
                try await self.sendOffLan(reply)
            }
        } catch {
            // A failed reply must not tear down the continuity link.
        }
    }

    // MARK: Clipboard

    private func configureCallbacks() {
        clipboardMonitor.onChange = { [weak self] text in
            guard let self, self.clipboardSyncEnabled else { return }
            self.recordClipboardText(text, direction: .outgoing)
            Task { try? await self.send(.clipboardSet(ClipboardSetPayload(text: text))) }
        }

        clipboardMonitor.onImageChange = { [weak self] data in
            guard let self, self.clipboardSyncEnabled else { return }
            self.sendClipboardImageData(data, cachedURL: nil, recordInHistory: true)
        }

        notificationBridge.onReply = { [weak self] key, text in
            guard let self else { return }
            Task {
                try? await self.send(.notificationReply(NotificationReplyPayload(key: key, text: text)))
            }
        }

        notificationBridge.onDismiss = { [weak self] key in
            guard let self else { return }
            self.notifications.dismiss(key: key)
            self.forwardDismiss(key: key)
        }

        notificationBridge.onOpenFile = { [weak self] url in
            _ = self
            NSWorkspace.shared.open(url)
        }

        notificationBridge.onRevealFile = { [weak self] url in
            _ = self
            NSWorkspace.shared.activateFileViewerSelecting([url])
        }

        notificationBridge.onCallBack = { [weak self] number in
            self?.dial(rawInput: number)
        }
    }

    private func handleRemoteClipboard(_ payload: ClipboardSetPayload) {
        guard clipboardSyncEnabled, payload.hasValidHash() else { return }
        clipboardMonitor.applyRemote(payload.text)
        recordClipboardText(payload.text, direction: .incoming)

        if autoCopyOtp, let otp = OtpExtractor.extract(from: payload.text) {
            let pasteboard = SystemClipboardPasteboard()
            pasteboard.writeString(otp)
            clipboardMonitor.echoGuard.record(otp)
        }
    }

    func sendClipboard() {
        let pasteboard = SystemClipboardPasteboard()
        if let text = pasteboard.readString(), !text.isEmpty {
            clipboardMonitor.echoGuard.record(text)
            recordClipboardText(text, direction: .outgoing)
            Task { try? await self.send(.clipboardSet(ClipboardSetPayload(text: text))) }
            return
        }
        if let imageData = pasteboard.readImagePNG(), !imageData.isEmpty {
            guard imageData.count <= ClipboardMonitor.maxClipboardImageBytes else {
                lastError = "Clipboard image exceeds 10 MiB limit"
                return
            }
            clipboardMonitor.echoGuard.record(hash: SHA256Hash.hex(imageData))
            sendClipboardImageData(imageData, cachedURL: nil, recordInHistory: true)
            return
        }
        lastError = "The clipboard is empty"
    }

    // MARK: Clipboard history & images

    func copyHistoryEntry(_ entry: ClipboardHistoryEntry) {
        pruneClipboardHistory()
        guard let current = clipboardHistory.first(where: { $0.id == entry.id }),
              !current.isExpired()
        else { return }
        switch current.kind {
        case .text, .otp:
            guard let text = current.text, !text.isEmpty else { return }
            clipboardMonitor.echoGuard.record(text)
            SystemClipboardPasteboard().writeString(text)
        case .image:
            guard let url = current.imageURL,
                  let data = try? Data(contentsOf: url),
                  !data.isEmpty
            else { return }
            clipboardMonitor.echoGuard.record(hash: SHA256Hash.hex(data))
            SystemClipboardPasteboard().writeImagePNG(data)
        }
    }

    func sendHistoryEntry(_ entry: ClipboardHistoryEntry) {
        pruneClipboardHistory()
        guard let current = clipboardHistory.first(where: { $0.id == entry.id }),
              !current.isExpired()
        else { return }
        switch current.kind {
        case .text, .otp:
            guard let text = current.text, !text.isEmpty else { return }
            clipboardMonitor.echoGuard.record(text)
            Task { try? await self.send(.clipboardSet(ClipboardSetPayload(text: text))) }
        case .image:
            guard let url = current.imageURL,
                  let data = try? Data(contentsOf: url),
                  !data.isEmpty
            else { return }
            sendClipboardImageData(data, cachedURL: url, recordInHistory: false)
        }
    }

    func togglePinHistoryEntry(_ entry: ClipboardHistoryEntry) {
        pruneClipboardHistory()
        guard let index = clipboardHistory.firstIndex(where: { $0.id == entry.id }) else { return }
        clipboardHistory[index].pinned.toggle()
    }

    func clearClipboardHistory() {
        clipboardHistory.removeAll()
        pruneClipboardCache()
    }

    private func pruneClipboardHistory(now: Date = Date()) {
        let before = clipboardHistory.count
        clipboardHistory.removeAll { $0.isExpired(now: now) }
        if clipboardHistory.count != before {
            pruneClipboardCache()
        }
    }

    private func recordClipboardText(_ text: String, direction: ClipboardHistoryEntry.Direction) {
        let now = Date()
        pruneClipboardHistory(now: now)
        let otp = OtpExtractor.extract(from: text)
        let kind: ClipboardHistoryEntry.Kind = otp != nil ? .otp : .text
        let storedText = otp ?? text
        let expiresAt = otp != nil ? now.addingTimeInterval(Self.otpExpirySeconds) : nil

        var preservedPin = false
        if let existingIndex = clipboardHistory.firstIndex(where: {
            $0.kind == kind && $0.text == storedText
        }) {
            preservedPin = clipboardHistory[existingIndex].pinned
            clipboardHistory.remove(at: existingIndex)
        }

        let entry = ClipboardHistoryEntry(
            kind: kind,
            direction: direction,
            text: storedText,
            createdAt: now,
            expiresAt: expiresAt,
            pinned: preservedPin
        )
        insertClipboardHistoryEntry(entry)
    }

    private func recordClipboardImage(url: URL, direction: ClipboardHistoryEntry.Direction) {
        let now = Date()
        pruneClipboardHistory(now: now)
        let entry = ClipboardHistoryEntry(
            kind: .image,
            direction: direction,
            imageURL: url,
            createdAt: now
        )
        insertClipboardHistoryEntry(entry)
        pruneClipboardCache()
    }

    private func insertClipboardHistoryEntry(_ entry: ClipboardHistoryEntry) {
        clipboardHistory.insert(entry, at: 0)
        while clipboardHistory.count > Self.maxClipboardHistoryItems {
            if let evictIndex = clipboardHistory.lastIndex(where: { !$0.pinned }) {
                clipboardHistory.remove(at: evictIndex)
            } else {
                clipboardHistory.removeLast()
            }
        }
    }

    private func writeClipboardImageToCache(_ data: Data, prefix: String = "clip") -> URL? {
        try? FileManager.default.createDirectory(
            at: clipboardCacheDirectory,
            withIntermediateDirectories: true
        )
        let filename = "\(prefix)-\(Self.nowMillis())-\(UUID().uuidString.prefix(8).lowercased()).png"
        let url = clipboardCacheDirectory.appendingPathComponent(filename)
        do {
            try data.write(to: url, options: .atomic)
            return url
        } catch {
            return nil
        }
    }

    private func moveOrCopyToClipboardCache(_ sourceURL: URL, transferId: UUID) -> URL {
        try? FileManager.default.createDirectory(
            at: clipboardCacheDirectory,
            withIntermediateDirectories: true
        )
        let destination = clipboardCacheDirectory
            .appendingPathComponent("clip-\(transferId.uuidString.lowercased()).png")
        let fm = FileManager.default
        if fm.fileExists(atPath: destination.path) {
            try? fm.removeItem(at: destination)
        }
        do {
            try fm.moveItem(at: sourceURL, to: destination)
            return destination
        } catch {
            if (try? fm.copyItem(at: sourceURL, to: destination)) != nil {
                try? fm.removeItem(at: sourceURL)
                return destination
            }
            return sourceURL
        }
    }

    private func pruneClipboardCache() {
        let fm = FileManager.default
        let referenced = Set(clipboardHistory.compactMap { $0.imageURL?.standardizedFileURL.path })
        guard let urls = try? fm.contentsOfDirectory(
            at: clipboardCacheDirectory,
            includingPropertiesForKeys: [.contentModificationDateKey],
            options: [.skipsHiddenFiles]
        ) else { return }

        let unreferenced = urls
            .filter { !referenced.contains($0.standardizedFileURL.path) }
            .sorted { lhs, rhs in
                let lDate = (try? lhs.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                let rDate = (try? rhs.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                return lDate > rDate
            }

        let allowedUnreferenced = max(0, Self.maxClipboardCacheImages - referenced.count)
        if unreferenced.count > allowedUnreferenced {
            for url in unreferenced.dropFirst(allowedUnreferenced) {
                try? fm.removeItem(at: url)
            }
        }
    }

    private func sendClipboardImageData(
        _ data: Data,
        cachedURL: URL?,
        recordInHistory: Bool
    ) {
        guard !data.isEmpty, data.count <= ClipboardMonitor.maxClipboardImageBytes else { return }
        Task { [weak self] in
            guard let self else { return }
            let lanSession: ControlSession?
            let relaySession: RelayClientTransport?
            switch self.transportMode {
            case .auto:
                lanSession = self.activeControlSession
                if lanSession == nil, let relay = self.relayTransport, await relay.isConnected {
                    relaySession = relay
                } else {
                    relaySession = nil
                }
            case .lan:
                lanSession = self.activeControlSession
                relaySession = nil
            case .relay:
                lanSession = nil
                if let relay = self.relayTransport, await relay.isConnected {
                    relaySession = relay
                } else {
                    relaySession = nil
                }
            case .bluetooth:
                lanSession = nil
                relaySession = nil
            }

            // Image clipboard is LAN/Relay only; skip silently on BLE-only or offline.
            guard lanSession != nil || relaySession != nil else { return }

            let fileURL: URL
            if let cachedURL, FileManager.default.fileExists(atPath: cachedURL.path) {
                fileURL = cachedURL
            } else if let written = self.writeClipboardImageToCache(data, prefix: "clip-out") {
                fileURL = written
            } else {
                return
            }

            if recordInHistory {
                self.recordClipboardImage(url: fileURL, direction: .outgoing)
            }

            let sha256 = SHA256Hash.hex(data)
            let transferId = UUID()
            let fileId = UUID()
            let offered = OfferedFile(
                fileId: fileId,
                name: fileURL.lastPathComponent,
                size: Int64(data.count),
                sha256: sha256
            )
            let urlByFileId = [fileId: fileURL]
            self.clipboardImageTransferIds.insert(transferId)
            self.outgoingClipboardImageTransfers.insert(transferId)

            do {
                if let lanSession {
                    try await self.sendFilesOverLAN(
                        lanSession,
                        transferId: transferId,
                        files: [offered],
                        urlByFileId: urlByFileId,
                        totalBytes: offered.size,
                        purpose: .clipboardImage
                    )
                } else if let relaySession {
                    try await self.sendFilesOverRelay(
                        relaySession,
                        transferId: transferId,
                        files: [offered],
                        urlByFileId: urlByFileId,
                        totalBytes: offered.size,
                        purpose: .clipboardImage
                    )
                }
            } catch {
                self.outgoingPendingFiles[transferId] = nil
                self.activeOutgoingRelayTransfers.remove(transferId)
                self.clipboardImageTransferIds.remove(transferId)
                self.outgoingClipboardImageTransfers.remove(transferId)
                self.yieldRelayIfIdle()
            }
        }
    }

    // MARK: Notifications

    private func handleRemoteDismiss(key: String) {
        notifications.dismiss(key: key)
        notificationBridge.removeDelivered(key: key)
    }

    func dismissNotification(_ notification: MirroredNotification) {
        notifications.dismiss(key: notification.key)
        notificationBridge.removeDelivered(key: notification.key)
        forwardDismiss(key: notification.key)
    }

    private func forwardDismiss(key: String) {
        Task { try? await self.send(.notificationDismiss(NotificationDismissPayload(key: key))) }
    }

    func reply(to notification: MirroredNotification, text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, notification.replyable else { return }
        Task {
            try? await self.send(
                .notificationReply(NotificationReplyPayload(key: notification.key, text: trimmed))
            )
        }
    }

    // MARK: Calls

    private func handleCallState(_ payload: CallStatePayload) {
        callDial.callStateChanged(payload.state)
        callState.apply(payload)
        switch callState.state {
        case .ringing:
            callHUDOutgoing = nil
            callHUDFailureDismiss?.cancel()
            callHUDFailureDismiss = nil
            renderCallHUD()
        case .active:
            callAnswerTimeout?.cancel()
            callAnswerTimeout = nil
            callHUDOutgoing = nil
            callHUDFailureDismiss?.cancel()
            callHUDFailureDismiss = nil
            dialedNumberExpiry?.cancel()
            dialedNumberExpiry = nil
            if callActiveSince == nil {
                callActiveSince = Date()
            }
            callHUDSilenced = false
            callHUDAnswering = false
            renderCallHUD()
        case .ended, .none:
            callAnswerTimeout?.cancel()
            callAnswerTimeout = nil
            callHUDSilenced = false
            callHUDAnswering = false
            callHUDDismissed = false
            callActiveSince = nil
            if case .calling = callHUDOutgoing {
                callHUDOutgoing = nil
            }
            renderCallHUD()
        }
    }

    private func renderCallHUD() {
        let onAction: @MainActor (CallAction) -> Void = { [weak self] action in
            self?.sendCallAction(action)
        }
        let onDismiss: @MainActor () -> Void = { [weak self] in
            self?.callHUDDismissed = true
            self?.callHUD.hide()
        }
        let onDismissOutgoing: @MainActor () -> Void = { [weak self] in
            guard let self else { return }
            self.callHUDOutgoing = nil
            self.callHUDFailureDismiss?.cancel()
            self.callHUDFailureDismiss = nil
            self.renderCallHUD()
        }
        // A dial refused during a call shows its message over the on-call banner for a moment.
        if callState.state == .active, case .failed(let message) = callHUDOutgoing {
            callHUD.show(
                callerName: message,
                number: nil,
                mode: .failed(message: message),
                onAction: onAction,
                onDismiss: onDismissOutgoing
            )
            return
        }
        switch callState.state {
        case .ringing:
            callHUD.show(
                callerName: callState.displayName ?? "Unknown caller",
                number: callState.number,
                mode: .ringing(silenced: callHUDSilenced, answering: callHUDAnswering),
                onAction: onAction,
                onDismiss: onDismiss
            )
        case .active:
            guard !callHUDDismissed else {
                callHUD.hide()
                return
            }
            if callActiveSince == nil {
                callActiveSince = Date()
            }
            guard let since = callActiveSince else { return }
            callHUD.show(
                callerName: callDial.dialedNumber ?? callState.displayName ?? "Unknown caller",
                number: callState.number,
                mode: .active(since: since),
                onAction: onAction,
                onDismiss: onDismiss
            )
        case .ended, .none:
            if let outgoing = callHUDOutgoing {
                switch outgoing {
                case .calling(let number):
                    callHUD.show(
                        callerName: number,
                        number: nil,
                        mode: .calling(number: number),
                        onAction: onAction,
                        onDismiss: onDismissOutgoing
                    )
                case .failed(let message):
                    callHUD.show(
                        callerName: message,
                        number: nil,
                        mode: .failed(message: message),
                        onAction: onAction,
                        onDismiss: onDismissOutgoing
                    )
                case .ringing, .active:
                    callHUD.hide()
                }
            } else {
                callHUD.hide()
            }
        }
    }

    func sendCallAction(_ action: CallAction) {
        guard let payload = callState.action(action) else {
            renderCallHUD()
            return
        }
        switch action {
        case .silence:
            callHUDSilenced = true
            renderCallHUD()
        case .answer:
            callHUDAnswering = true
            renderCallHUD()
            callAnswerTimeout?.cancel()
            callAnswerTimeout = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(8))
                guard !Task.isCancelled, let self else { return }
                guard callState.state == .ringing, callHUDAnswering else { return }
                callHUDAnswering = false
                renderCallHUD()
            }
        case .reject, .hangUp:
            callHUD.hide()
        }
        Task { try? await self.send(.callAction(payload)) }
    }

    // MARK: Dialing

    func dial(rawInput: String) {
        guard let number = PhoneNumberNormalizer.normalize(rawInput) else {
            showCallFailure("That isn't a number AirBridge can dial.")
            return
        }
        guard status.isConnected else {
            showCallFailure("Your phone isn't connected.")
            return
        }
        guard callState.state != .ringing, callState.state != .active else {
            showCallFailure("Your phone is already on a call.")
            return
        }
        // A repeated click or Return must not place a second call.
        if case .calling = callHUDOutgoing {
            renderCallHUD()
            return
        }
        let payload = callDial.begin(number: number)
        callHUDOutgoing = .calling(number: number)
        renderCallHUD()
        callDialTimeout?.cancel()
        callDialTimeout = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard !Task.isCancelled, let self else { return }
            if self.callDial.timeoutElapsed(requestId: payload.requestId) == .noResponse {
                self.showCallFailure("Your phone didn't respond. Update AirBridge on your phone and try again.")
            }
        }
        Task { try? await self.send(.callDial(payload)) }
    }

    private func showCallFailure(_ message: String) {
        callHUDOutgoing = .failed(message: message)
        renderCallHUD()
        callHUDFailureDismiss?.cancel()
        callHUDFailureDismiss = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(6))
            guard !Task.isCancelled, let self else { return }
            if case .failed = self.callHUDOutgoing {
                self.callHUDOutgoing = nil
                self.renderCallHUD()
            }
        }
    }

    private static func missedCallTrackerKey(_ peerId: UUID) -> String {
        "missedCallTracker.\(peerId.uuidString.lowercased())"
    }

    private func missedCallTracker(for peerId: UUID) -> MissedCallTracker {
        if let tracker = missedCallTrackers[peerId] { return tracker }
        let tracker = defaults.data(forKey: Self.missedCallTrackerKey(peerId))
            .flatMap { try? JSONDecoder().decode(MissedCallTracker.self, from: $0) }
            ?? MissedCallTracker()
        missedCallTrackers[peerId] = tracker
        return tracker
    }

    private func saveMissedCallTracker(_ tracker: MissedCallTracker, for peerId: UUID) {
        missedCallTrackers[peerId] = tracker
        guard let data = try? JSONEncoder().encode(tracker) else { return }
        defaults.set(data, forKey: Self.missedCallTrackerKey(peerId))
    }

    func refreshTelHandler() {
        guard let url = URL(string: "tel:1") else {
            telHandlerName = nil
            airBridgeHandlesPhoneLinks = false
            return
        }
        guard let appURL = NSWorkspace.shared.urlForApplication(toOpen: url) else {
            telHandlerName = nil
            airBridgeHandlesPhoneLinks = false
            return
        }
        airBridgeHandlesPhoneLinks =
            appURL.resolvingSymlinksInPath().standardizedFileURL ==
            Bundle.main.bundleURL.resolvingSymlinksInPath().standardizedFileURL
        let name = FileManager.default.displayName(atPath: appURL.path)
        if name.isEmpty {
            telHandlerName = appURL.deletingPathExtension().lastPathComponent
        } else {
            telHandlerName = name
        }
    }

    func makeAirBridgeDefaultForPhoneLinks() {
        let bundleURL = Bundle.main.bundleURL
        guard bundleURL.pathExtension == "app" else { return }
        NSWorkspace.shared.setDefaultApplication(at: bundleURL, toOpenURLsWithScheme: "tel") { [weak self] _ in
            Task { @MainActor in
                self?.refreshTelHandler()
            }
        }
    }

    // MARK: Quick actions

    var clipboardHttpUrl: String? {
        guard let raw = NSPasteboard.general.string(forType: .string)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
            OpenUrlPayload.isValidHttpUrl(raw)
        else { return nil }
        return raw
    }

    func toggleRingPhone() {
        if isRingingPeer {
            stopRingingPeerState()
            Task { try? await self.send(.ringDevice(RingDevicePayload(action: .stop))) }
            return
        }
        guard status.isConnected else { return }
        isRingingPeer = true
        ringResetTask?.cancel()
        ringResetTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(60))
            guard !Task.isCancelled else { return }
            self?.isRingingPeer = false
            self?.ringResetTask = nil
        }
        Task { [weak self] in
            do {
                try await self?.send(.ringDevice(RingDevicePayload(action: .start)))
            } catch {
                self?.stopRingingPeerState()
                self?.lastError = error.localizedDescription
            }
        }
    }

    private func stopRingingPeerState() {
        ringResetTask?.cancel()
        ringResetTask = nil
        if isRingingPeer {
            isRingingPeer = false
        }
    }

    func dismissLastError() {
        lastError = nil
    }

    // MARK: Launch at Login

    func refreshLaunchAtLoginStatus() {
        guard canConfigureLaunchAtLogin else {
            launchAtLogin = false
            return
        }
        launchAtLogin = SMAppService.mainApp.status == .enabled
    }

    func setLaunchAtLogin(_ enabled: Bool) {
        guard canConfigureLaunchAtLogin else {
            launchAtLogin = false
            return
        }
        do {
            if enabled {
                try SMAppService.mainApp.register()
            } else {
                try SMAppService.mainApp.unregister()
            }
            refreshLaunchAtLoginStatus()
        } catch {
            refreshLaunchAtLoginStatus()
            lastError = "Launch at Login failed: \(error.localizedDescription)"
        }
    }

    // MARK: Finder & URL ingress

    func openUrlOnPhone(_ rawUrl: String) {
        let trimmed = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard OpenUrlPayload.isValidHttpUrl(trimmed) else {
            lastError = "Only http:// and https:// links can be opened on your phone"
            return
        }
        if lastError == "Only http:// and https:// links can be opened on your phone"
            || lastError == "Copy an http:// or https:// link first" {
            lastError = nil
        }
        Task { [weak self] in
            do {
                try await self?.send(.openUrl(OpenUrlPayload(url: trimmed)))
            } catch {
                self?.lastError = error.localizedDescription
            }
        }
    }

    func handleIncomingFinderURLs(_ urls: [URL]) {
        guard !urls.isEmpty else { return }
        var fileURLs: [URL] = []
        var webURLs: [URL] = []
        for url in urls {
            if url.isFileURL {
                fileURLs.append(url)
            } else if let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" {
                webURLs.append(url)
            }
        }
        if !fileURLs.isEmpty {
            sendFiles(fileURLs)
        }
        for webURL in webURLs {
            openUrlOnPhone(webURL.absoluteString)
        }
    }

    func openClipboardUrlOnPhone() {
        guard let url = clipboardHttpUrl else {
            lastError = "Copy an http:// or https:// link first"
            return
        }
        openUrlOnPhone(url)
    }

    // MARK: Pairing

    func beginPairing() {
        if pairingSession?.isActive != true {
            refreshPairing()
        }
        isPairingSheetPresented = true
    }

    func refreshPairing() {
        guard pendingPairRequest == nil else { return }
        pairingSession?.invalidate()
        pairingSession = nil
        pairingURI = nil
        pairingExpiresAt = nil

        guard let port = listenerPort, port > 0 else {
            lastError = AppError.listenerUnavailable.localizedDescription
            return
        }
        guard let host = LocalNetworkAddress.primaryIPv4() else {
            lastError = "No local network address was found"
            return
        }
        do {
            let session = PairingSession(deviceId: identity.deviceId)
            let uri = try PairingURI(
                id: identity.deviceId,
                name: deviceName,
                host: host,
                port: port,
                fp: identity.fingerprint,
                token: session.token
            )
            pairingSession = session
            pairingURI = uri.string
            pairingExpiresAt = session.expiresAt
        } catch {
            lastError = error.localizedDescription
        }
    }

    func endPairing() {
        isPairingSheetPresented = false
        if let connection = pendingPairConnection {
            Task {
                try? await connection.send(
                    ControlEnvelope(payload: .pairReject(PairRejectPayload(reason: .declined)))
                )
                connection.close()
            }
        }
        clearPendingPairRequest()
        pairingSession?.invalidate()
        pairingSession = nil
        pairingURI = nil
        pairingExpiresAt = nil
    }

    func copyPairingURI() {
        guard let pairingURI else { return }
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.setString(pairingURI, forType: .string)
    }

    private func handlePairRequest(
        _ request: PairRequestPayload,
        connection: TLSConnection
    ) async {
        guard pendingPairRequest == nil else {
            try? await connection.send(
                ControlEnvelope(payload: .pairReject(PairRejectPayload(reason: .busy)))
            )
            connection.close()
            return
        }
        guard let session = pairingSession, session.isActive else {
            try? await connection.send(
                ControlEnvelope(payload: .pairReject(PairRejectPayload(reason: .busy)))
            )
            connection.close()
            return
        }

        let presented = connection.peerCertificateFingerprint ?? ""
        do {
            try session.validate(
                token: request.token,
                claimedFingerprint: request.fp,
                presentedFingerprint: presented
            )
        } catch {
            let reason = (error as? PairingError)?.rejectReason ?? .badToken
            try? await connection.send(
                ControlEnvelope(payload: .pairReject(PairRejectPayload(reason: reason)))
            )
            connection.close()
            return
        }

        pendingPairToken = request.token
        pendingPairConnection = connection
        pendingPairRequest = PendingPairRequest(
            deviceId: request.deviceId,
            name: request.name,
            os: request.os,
            fingerprint: request.fp
        )
        NSApplication.shared.activate(ignoringOtherApps: true)
        NSSound.beep()
        isPairingSheetPresented = true
    }

    func acceptPendingPairing() {
        Task { await acceptPendingPairingTask() }
    }

    private func acceptPendingPairingTask() async {
        guard let request = pendingPairRequest,
              let connection = pendingPairConnection,
              let token = pendingPairToken,
              let session = pairingSession
        else { return }

        let presented = connection.peerCertificateFingerprint ?? ""
        let now = Self.nowMillis()
        let peer = TrustedPeer(
            deviceId: request.deviceId,
            certificateSha256: request.fingerprint,
            name: request.name,
            os: request.os,
            pairedAt: now,
            lastSeenAt: now
        )

        do {
            try session.completePairing(
                peer: peer,
                token: token,
                claimedFingerprint: request.fingerprint,
                presentedFingerprint: presented,
                trustStore: trustStore
            )
        } catch {
            let reason = (error as? PairingError)?.rejectReason ?? .badToken
            try? await connection.send(
                ControlEnvelope(payload: .pairReject(PairRejectPayload(reason: reason)))
            )
            connection.close()
            clearPendingPairRequest()
            pairingSession = nil
            pairingURI = nil
            pairingExpiresAt = Date()
            lastError = error.localizedDescription
            return
        }

        do {
            try await connection.send(
                ControlEnvelope(payload: .pairAccept(PairAcceptPayload(
                    deviceId: identity.deviceId,
                    name: deviceName,
                    os: .macos,
                    fp: identity.fingerprint
                )))
            )
        } catch {
            // The phone never learned it is paired: do not trust it either.
            try? trustStore.remove(deviceId: peer.deviceId)
            connection.close()
            clearPendingPairRequest()
            pairingSession = nil
            pairingURI = nil
            pairingExpiresAt = Date()
            lastError = "The phone did not confirm pairing"
            return
        }

        clearPendingPairRequest()
        pairingSession = nil
        pairingURI = nil
        pairingExpiresAt = nil
        isPairingSheetPresented = false
        refreshTrustedPeers()

        let candidate = ControlSession(
            connection: connection,
            peer: peer,
            initiatorId: peer.deviceId
        )
        guard install(candidate) === candidate else { return }
        Task { await self.runControlLoop(candidate) }
    }

    func declinePendingPairing() {
        guard let connection = pendingPairConnection else { return }
        clearPendingPairRequest()
        pairingSession?.invalidate()
        Task {
            try? await connection.send(
                ControlEnvelope(payload: .pairReject(PairRejectPayload(reason: .declined)))
            )
            connection.close()
            self.refreshPairing()
        }
    }

    private func clearPendingPairRequest() {
        pendingPairRequest = nil
        pendingPairConnection = nil
        pendingPairToken = nil
    }

    private func refreshTrustedPeers() {
        trustedPeers = ((try? trustStore.allPeers()) ?? []).sorted {
            $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }
        updateOffLanTransports()
    }

    func unpair(_ peer: TrustedPeer) {
        do {
            try trustStore.remove(deviceId: peer.deviceId)
        } catch {
            lastError = error.localizedDescription
        }
        refreshTrustedPeers()
        resolvedEndpoints[peer.deviceId] = nil
        lanHints[peer.deviceId] = nil
        lastLanUpgradeAttempt[peer.deviceId] = nil
        missedCallTrackers[peer.deviceId] = nil
        defaults.removeObject(forKey: Self.missedCallTrackerKey(peer.deviceId))
        if activeControlSession?.peer.deviceId == peer.deviceId {
            activeControlSession?.connection.close()
        }
    }

    // MARK: Files

    func pickFilesToSend() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        panel.message = "Choose files to send to your phone"
        panel.prompt = "Send"
        if panel.runModal() == .OK {
            sendFiles(panel.urls)
        }
    }

    func handleDroppedFiles(_ providers: [NSItemProvider]) -> Bool {
        let fileProviders = providers.filter {
            $0.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
        }
        guard !fileProviders.isEmpty else { return false }

        let collector = DroppedURLCollector(expected: fileProviders.count) { [weak self] urls in
            Task { @MainActor in self?.sendFiles(urls) }
        }
        for provider in fileProviders {
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) {
                item, _ in
                collector.append(Self.fileURL(from: item))
            }
        }
        return true
    }

    nonisolated private static func fileURL(from item: NSSecureCoding?) -> URL? {
        if let url = item as? URL { return url }
        if let url = item as? NSURL { return url as URL }
        if let data = item as? Data {
            if let url = URL(dataRepresentation: data, relativeTo: nil) { return url }
            if let string = String(data: data, encoding: .utf8) { return URL(string: string) }
        }
        if let string = item as? String { return URL(string: string) }
        return nil
    }

    func sendFiles(
        _ urls: [URL],
        transferId: UUID = UUID(),
        purpose: FileTransferPurpose = .file
    ) {
        guard !urls.isEmpty else { return }
        Task { await self.sendFilesTask(urls, transferId: transferId, purpose: purpose) }
    }

    private func sendFilesTask(
        _ urls: [URL],
        transferId: UUID = UUID(),
        purpose: FileTransferPurpose = .file
    ) async {
        var files: [OfferedFile] = []
        var urlByFileId: [UUID: URL] = [:]

        for url in urls {
            guard let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
                  values.isRegularFile == true
            else { continue }
            let size = Int64(values.fileSize ?? 0)
            let hash = await Task.detached(priority: .userInitiated) {
                FileTransferService.hashFile(at: url)
            }.value
            guard !hash.isEmpty else { continue }
            let fileId = UUID()
            files.append(
                OfferedFile(fileId: fileId, name: url.lastPathComponent, size: size, sha256: hash)
            )
            urlByFileId[fileId] = url
        }

        guard !files.isEmpty else {
            lastError = "No readable files were selected"
            return
        }

        let title = files.count == 1 ? files[0].name : "\(files.count) files"
        let totalBytes = files.reduce(Int64(0)) { $0 + $1.size }
        upsertTransfer(
            TransferItem(
                id: transferId,
                direction: .outgoing,
                title: title,
                state: .accepted,
                filesTotal: files.count,
                totalBytes: totalBytes,
                startedAt: Date()
            )
        )

        let task = Task { [weak self] in
            guard let self else { return }
            defer {
                self.activeTransferTasks[transferId] = nil
                self.activeTransferConnections[transferId] = nil
                self.lastProgressUpdateAt[transferId] = nil
            }
            let maxRetries = Self.transferRetryDelays.count
            var attempt = 0
            while true {
                do {
                    try Task.checkCancellation()
                    if self.cancelledTransferIds.contains(transferId) {
                        throw CancellationError()
                    }
                    try await self.sendFilesAttempt(
                        transferId: transferId,
                        files: files,
                        urlByFileId: urlByFileId,
                        totalBytes: totalBytes,
                        purpose: purpose
                    )
                    return
                } catch is CancellationError {
                    self.cleanupCancelledOutgoing(transferId)
                    return
                } catch {
                    if self.cancelledTransferIds.contains(transferId) {
                        self.cleanupCancelledOutgoing(transferId)
                        return
                    }
                    self.outgoingResponses.removeValue(forKey: transferId)
                    self.outgoingPendingFiles[transferId] = nil
                    self.activeOutgoingRelayTransfers.remove(transferId)
                    self.activeTransferConnections.removeValue(forKey: transferId)?.values.forEach { $0.close() }

                    if self.isRetryableTransferError(error), attempt < maxRetries {
                        let delay = Self.transferRetryDelays[attempt]
                        attempt += 1
                        self.updateTransfer(transferId) {
                            $0.state = .reconnecting(attempt: attempt, maxAttempts: maxRetries)
                            $0.bytesPerSecond = 0
                        }
                        do {
                            try await Task.sleep(for: delay)
                            try Task.checkCancellation()
                            if self.cancelledTransferIds.contains(transferId) {
                                throw CancellationError()
                            }
                            continue
                        } catch is CancellationError {
                            self.cleanupCancelledOutgoing(transferId)
                            return
                        } catch {
                            self.cleanupCancelledOutgoing(transferId)
                            return
                        }
                    }

                    self.updateTransfer(transferId) {
                        $0.state = .failed(error.localizedDescription)
                        $0.bytesPerSecond = 0
                    }
                    self.lastError = error.localizedDescription
                    self.yieldRelayIfIdle()
                    return
                }
            }
        }
        activeTransferTasks[transferId] = task
    }

    private func sendFilesAttempt(
        transferId: UUID,
        files: [OfferedFile],
        urlByFileId: [UUID: URL],
        totalBytes: Int64,
        purpose: FileTransferPurpose = .file
    ) async throws {
        switch transportMode {
        case .auto:
            if let session = await preferredControlSession() {
                try await sendFilesOverLAN(
                    session,
                    transferId: transferId,
                    files: files,
                    urlByFileId: urlByFileId,
                    totalBytes: totalBytes,
                    purpose: purpose
                )
            } else if let relay = relayTransport, await relay.isConnected {
                try await sendFilesOverRelay(
                    relay,
                    transferId: transferId,
                    files: files,
                    urlByFileId: urlByFileId,
                    totalBytes: totalBytes,
                    purpose: purpose
                )
            } else if bleTransport?.isConnected == true {
                throw AppError.transferRejected("File transfer requires Wi-Fi or Relay")
            } else {
                throw AppError.notConnected
            }
        case .lan:
            guard let session = await preferredControlSession() else {
                throw AppError.notConnected
            }
            try await sendFilesOverLAN(
                session,
                transferId: transferId,
                files: files,
                urlByFileId: urlByFileId,
                totalBytes: totalBytes,
                purpose: purpose
            )
        case .relay:
            guard let relay = relayTransport, await relay.isConnected else {
                throw AppError.notConnected
            }
            try await sendFilesOverRelay(
                relay,
                transferId: transferId,
                files: files,
                urlByFileId: urlByFileId,
                totalBytes: totalBytes,
                purpose: purpose
            )
        case .bluetooth:
            if bleTransport?.isConnected == true {
                throw AppError.transferRejected("File transfer requires Wi-Fi or Relay")
            } else {
                throw AppError.notConnected
            }
        }
    }

    private func isRetryableTransferError(_ error: Error) -> Bool {
        if error is CancellationError { return false }
        if let appError = error as? AppError {
            switch appError {
            case .transferRejected, .untrustedPeer:
                return false
            case .notConnected, .peerUnavailable, .listenerUnavailable, .timeout, .notificationUnavailable:
                return true
            }
        }
        if let transferError = error as? FileTransferError {
            switch transferError {
            case .hashMismatch:
                return false
            case .peerRejected(let code):
                return code != BulkTransferErrorCode.hashMismatch.rawValue
            case .badToken, .expiredToken, .unknownTransfer, .unknownFile,
                 .invalidHeaderLength, .invalidAckLength, .noSpace:
                return false
            case .sizeMismatch, .ioFailure:
                return true
            }
        }
        return true
    }

    private func cleanupCancelledOutgoing(_ transferId: UUID) {
        outgoingResponses.removeValue(forKey: transferId)
        outgoingPendingFiles[transferId] = nil
        activeOutgoingRelayTransfers.remove(transferId)
        updateTransfer(transferId) {
            if $0.state != .completed {
                $0.state = .cancelled
                $0.bytesPerSecond = 0
            }
        }
        yieldRelayIfIdle()
    }

    /// The live LAN control session, opening one when a paired phone is discoverable.
    private func preferredControlSession() async -> ControlSession? {
        guard allowsLan else { return nil }
        if let existing = activeControlSession {
            return existing
        }
        return try? await ensureControlSession()
    }

    /// The direct LAN path: control offer/accept, then the bulk 0x02 mTLS channel.
    private func sendFilesOverLAN(
        _ session: ControlSession,
        transferId: UUID,
        files: [OfferedFile],
        urlByFileId: [UUID: URL],
        totalBytes: Int64,
        purpose: FileTransferPurpose = .file
    ) async throws {
        let bulkEndpoint = try await endpoint(for: session.peer.deviceId)
        try Task.checkCancellation()
        try await session.connection.send(
            ControlEnvelope(payload: .fileOffer(FileOfferPayload(
                transferId: transferId,
                files: files,
                purpose: purpose
            )))
        )
        updateTransfer(transferId) { $0.state = .awaitingConfirmation }

        let response = try await waitForOutgoingResponse(transferId)
        try Task.checkCancellation()
        let accepted: FileAcceptPayload
        switch response {
        case .accepted(let payload):
            accepted = payload
        case .rejected(let payload):
            throw AppError.transferRejected(payload.reason.rawValue)
        }

        let sizeByFileId = Dictionary(uniqueKeysWithValues: files.map { ($0.fileId, $0.size) })
        let acceptedTotalBytes = accepted.files.reduce(Int64(0)) {
            $0 + (sizeByFileId[$1.fileId] ?? 0)
        }
        let effectiveTotal = acceptedTotalBytes > 0 ? acceptedTotalBytes : totalBytes
        var initialPerFile: [UUID: Int64] = [:]
        for acceptedFile in accepted.files {
            let fileSize = sizeByFileId[acceptedFile.fileId] ?? 0
            let resume = min(max(0, acceptedFile.resumeOffset ?? 0), fileSize)
            initialPerFile[acceptedFile.fileId] = resume
        }
        lanOutgoingBytes[transferId] = initialPerFile
        defer { lanOutgoingBytes[transferId] = nil }
        let initialBytes = initialPerFile.values.reduce(Int64(0), +)
        let startedAt = Date()

        updateTransfer(transferId) {
            $0.state = .transferring
            $0.filesTotal = accepted.files.count
            $0.filesDone = 0
            $0.bytesTransferred = initialBytes
            $0.totalBytes = effectiveTotal
            $0.bytesPerSecond = 0
            $0.startedAt = startedAt
        }
        outgoingPendingFiles[transferId] = Set(accepted.files.map(\.fileId))

        guard let tlsIdentity else { throw AppError.untrustedPeer }
        let service = fileTransferService
        let trustStore = self.trustStore
        let maxConcurrency = min(Self.maxConcurrentLanFiles, accepted.files.count)
        var nextIndex = 0

        try await withThrowingTaskGroup(of: (UUID, Int64).self) { group in
            func enqueueNext() -> Bool {
                while nextIndex < accepted.files.count {
                    let acceptedFile = accepted.files[nextIndex]
                    nextIndex += 1
                    guard let url = urlByFileId[acceptedFile.fileId] else { continue }
                    let fileSize = sizeByFileId[acceptedFile.fileId] ?? 0
                    let resumeOffset = min(max(0, acceptedFile.resumeOffset ?? 0), fileSize)
                    let fileId = acceptedFile.fileId
                    let token = acceptedFile.transferToken
                    group.addTask { [weak self] in
                        try Task.checkCancellation()
                        let connection = try await TLSClient.connect(
                            host: bulkEndpoint.host,
                            port: bulkEndpoint.port,
                            identity: tlsIdentity,
                            verification: .trusted(trustStore)
                        )
                        let connId = UUID()
                        await MainActor.run { [weak self] in
                            var conns = self?.activeTransferConnections[transferId] ?? [:]
                            conns[connId] = connection
                            self?.activeTransferConnections[transferId] = conns
                        }
                        defer {
                            connection.close()
                            Task { @MainActor [weak self] in
                                self?.activeTransferConnections[transferId]?[connId] = nil
                            }
                        }
                        try await connection.sendChannel(.bulkFile)
                        let onProgress: @Sendable (Int64) -> Void = { [weak self] fileBytes in
                            Task { @MainActor [weak self] in
                                guard let self else { return }
                                var perFile = self.lanOutgoingBytes[transferId] ?? [:]
                                perFile[fileId] = fileBytes
                                self.lanOutgoingBytes[transferId] = perFile
                                let totalDone = perFile.values.reduce(Int64(0), +)
                                self.reportTransferProgress(
                                    transferId,
                                    bytesTransferred: totalDone,
                                    totalBytes: effectiveTotal
                                )
                            }
                        }
                        _ = try await service.sendFile(
                            at: url,
                            transferId: transferId,
                            fileId: fileId,
                            transferToken: token,
                            resumeOffset: resumeOffset,
                            over: connection,
                            onProgress: onProgress
                        )
                        return (fileId, fileSize)
                    }
                    return true
                }
                return false
            }

            for _ in 0..<maxConcurrency {
                if !enqueueNext() { break }
            }

            while let (finishedFileId, fileSize) = try await group.next() {
                try Task.checkCancellation()
                var perFile = lanOutgoingBytes[transferId] ?? [:]
                perFile[finishedFileId] = fileSize
                lanOutgoingBytes[transferId] = perFile
                let cumulativeBytes = perFile.values.reduce(Int64(0), +)
                reportTransferProgress(
                    transferId,
                    bytesTransferred: cumulativeBytes,
                    totalBytes: effectiveTotal,
                    force: true
                )
                updateTransfer(transferId) {
                    $0.filesDone += 1
                    if $0.filesDone >= $0.filesTotal, $0.state != .completed {
                        $0.state = .awaitingConfirmation
                        $0.bytesPerSecond = 0
                    }
                }
                _ = enqueueNext()
            }
        }
    }

    /// The relay path: offer/accept as control envelopes, then binary file chunks
    /// sealed into the same E2EE record stream.
    private func sendFilesOverRelay(
        _ relay: RelayClientTransport,
        transferId: UUID,
        files: [OfferedFile],
        urlByFileId: [UUID: URL],
        totalBytes: Int64,
        purpose: FileTransferPurpose = .file
    ) async throws {
        activeOutgoingRelayTransfers.insert(transferId)
        try Task.checkCancellation()
        try await relay.send(
            ControlEnvelope(payload: .fileOffer(FileOfferPayload(
                transferId: transferId,
                files: files,
                purpose: purpose
            )))
        )
        updateTransfer(transferId) { $0.state = .awaitingConfirmation }

        let response = try await waitForOutgoingResponse(transferId)
        try Task.checkCancellation()
        let accepted: FileAcceptPayload
        switch response {
        case .accepted(let payload):
            accepted = payload
        case .rejected(let payload):
            throw AppError.transferRejected(payload.reason.rawValue)
        }

        let sizeByFileId = Dictionary(uniqueKeysWithValues: files.map { ($0.fileId, $0.size) })
        let acceptedTotalBytes = accepted.files.reduce(Int64(0)) {
            $0 + (sizeByFileId[$1.fileId] ?? 0)
        }
        let effectiveTotal = acceptedTotalBytes > 0 ? acceptedTotalBytes : totalBytes
        let initialResumedBytes = accepted.files.reduce(Int64(0)) { total, file in
            let fileSize = sizeByFileId[file.fileId] ?? 0
            let resume = min(max(0, file.resumeOffset ?? 0), fileSize)
            return total + resume
        }
        let startedAt = Date()

        updateTransfer(transferId) {
            $0.state = .transferring
            $0.filesTotal = accepted.files.count
            $0.filesDone = 0
            $0.bytesTransferred = initialResumedBytes
            $0.totalBytes = effectiveTotal
            $0.bytesPerSecond = 0
            $0.startedAt = startedAt
        }
        outgoingPendingFiles[transferId] = Set(accepted.files.map(\.fileId))

        var completedBytes: Int64 = 0
        for acceptedFile in accepted.files {
            try Task.checkCancellation()
            guard let url = urlByFileId[acceptedFile.fileId] else { continue }
            let fileSize = sizeByFileId[acceptedFile.fileId] ?? 0
            let resumeOffset = (acceptedFile.resumeOffset ?? 0)
            let safeResume = (resumeOffset > 0 && resumeOffset < fileSize) ? resumeOffset : 0
            try await sendRelayFile(
                at: url,
                transferId: transferId,
                fileId: acceptedFile.fileId,
                resumeOffset: safeResume,
                over: relay,
                baseBytes: completedBytes,
                totalBytes: effectiveTotal
            )
            completedBytes += fileSize
            updateTransfer(transferId) {
                $0.filesDone += 1
                if $0.filesDone >= $0.filesTotal, $0.state != .completed {
                    $0.state = .awaitingConfirmation
                    $0.bytesPerSecond = 0
                }
            }
        }
    }

    private func sendRelayFile(
        at url: URL,
        transferId: UUID,
        fileId: UUID,
        resumeOffset: Int64 = 0,
        over relay: RelayClientTransport,
        baseBytes: Int64,
        totalBytes: Int64
    ) async throws {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        let size = (attributes[.size] as? NSNumber)?.uint64Value ?? 0
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }

        var offset: UInt64 = 0
        if resumeOffset > 0, UInt64(resumeOffset) < size {
            try handle.seek(toOffset: UInt64(resumeOffset))
            offset = UInt64(resumeOffset)
        }

        var inFlightWindows: [(nonce: String, waiter: RelayPongWaiter)] = []
        var chunksSincePing = 0
        defer {
            for (nonce, waiter) in inFlightWindows {
                pendingRelayPongs.removeValue(forKey: nonce)
                waiter.resolve(with: .failure(CancellationError()))
            }
        }

        while true {
            try Task.checkCancellation()
            let data = try handle.read(upToCount: RelayFileChunk.sendChunkBytes) ?? Data()
            if data.isEmpty, offset < size {
                throw FileTransferError.sizeMismatch(
                    expected: Int64(size),
                    actual: Int64(offset)
                )
            }
            let isLast = offset + UInt64(data.count) >= size
            let chunk = try RelayFileChunk(
                transferId: transferId,
                fileId: fileId,
                offset: offset,
                isLastChunk: isLast,
                data: data
            )
            try await relay.sendRawPayload(chunk.encode())
            offset += UInt64(data.count)
            reportTransferProgress(
                transferId,
                bytesTransferred: baseBytes + Int64(offset),
                totalBytes: totalBytes,
                force: isLast
            )
            chunksSincePing += 1
            if !isLast, chunksSincePing >= Self.relayWindowChunks {
                chunksSincePing = 0
                relayWindowCounter &+= 1
                let nonce = "rw-\(relayWindowCounter)"
                let waiter = RelayPongWaiter()
                pendingRelayPongs[nonce] = waiter
                do {
                    try await relay.send(
                        ControlEnvelope(payload: .ping(PingPayload(nonce: nonce)))
                    )
                } catch {
                    pendingRelayPongs.removeValue(forKey: nonce)
                    waiter.resolve(with: .failure(error))
                    throw error
                }
                inFlightWindows.append((nonce: nonce, waiter: waiter))
                while inFlightWindows.count >= Self.relayMaxInFlightWindows {
                    try Task.checkCancellation()
                    let oldest = inFlightWindows.removeFirst()
                    try await awaitRelayPong(nonce: oldest.nonce, waiter: oldest.waiter)
                }
            }
            if isLast { break }
        }
        while !inFlightWindows.isEmpty {
            try Task.checkCancellation()
            let oldest = inFlightWindows.removeFirst()
            try await awaitRelayPong(nonce: oldest.nonce, waiter: oldest.waiter)
        }
    }

    private func awaitRelayPong(nonce: String, waiter: RelayPongWaiter) async throws {
        try Task.checkCancellation()
        if waiter.resolved {
            if let error = waiter.error { throw error }
            return
        }
        waiter.timeoutTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: Self.relayPongTimeout)
            guard !Task.isCancelled else { return }
            self?.pendingRelayPongs.removeValue(forKey: nonce)?.resolve(with: .failure(AppError.timeout))
        }
        defer {
            waiter.timeoutTask?.cancel()
            waiter.timeoutTask = nil
            pendingRelayPongs.removeValue(forKey: nonce)
        }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                if waiter.resolved {
                    if let error = waiter.error {
                        continuation.resume(throwing: error)
                    } else {
                        continuation.resume()
                    }
                } else if Task.isCancelled {
                    waiter.resolve(with: .failure(CancellationError()))
                    continuation.resume(throwing: CancellationError())
                } else {
                    waiter.continuation = continuation
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in
                self?.pendingRelayPongs.removeValue(forKey: nonce)?.resolve(with: .failure(CancellationError()))
            }
        }
    }

    private func handleRelayBinaryPayload(_ data: Data, peer: TrustedPeer) async {
        let chunk: RelayFileChunk
        do {
            chunk = try RelayFileChunk.decode(data)
        } catch {
            lastError = error.localizedDescription
            return
        }
        if cancelledTransferIds.contains(chunk.transferId) {
            return
        }

        let isClipboardImage = clipboardImageTransferIds.contains(chunk.transferId)
        let targetDirectory = isClipboardImage ? clipboardCacheDirectory : downloadsDirectory

        do {
            let completed = try relayFileReceiver.ingest(
                chunk,
                destinationDirectory: targetDirectory
            )

            if isClipboardImage {
                guard let completed else { return }
                if let data = try? Data(contentsOf: completed.url), !data.isEmpty {
                    clipboardMonitor.applyRemoteImage(data)
                    recordClipboardImage(url: completed.url, direction: .incoming)
                }
                if let relay = relayTransport {
                    try await relay.send(
                        ControlEnvelope(payload: .fileComplete(FileCompletePayload(
                            transferId: completed.transferId,
                            fileId: completed.fileId,
                            ok: true,
                            sha256: completed.sha256
                        )))
                    )
                }
                pendingOffers[completed.transferId] = nil
                relayIncomingBytes[completed.transferId] = nil
                lastProgressUpdateAt[completed.transferId] = nil
                fileTransferService.unregisterOffer(transferId: completed.transferId)
                relayFileReceiver.unregisterOffer(transferId: completed.transferId)
                relayOfferedTransfers.remove(completed.transferId)
                clipboardImageTransferIds.remove(completed.transferId)
                yieldRelayIfIdle()
                return
            }

            var perFile = relayIncomingBytes[chunk.transferId] ?? [:]
            perFile[chunk.fileId] = Int64(chunk.offset) + Int64(chunk.data.count)
            relayIncomingBytes[chunk.transferId] = perFile
            let cumulativeBytes = perFile.values.reduce(Int64(0), +)
            let totalBytes = pendingOffers[chunk.transferId]?.files.reduce(Int64(0)) { $0 + $1.size }
                ?? transfers.first(where: { $0.id == chunk.transferId })?.totalBytes
                ?? 0
            updateTransfer(chunk.transferId) { item in
                if item.state == .accepted {
                    item.state = .transferring
                    item.startedAt = Date()
                }
            }
            reportTransferProgress(
                chunk.transferId,
                bytesTransferred: cumulativeBytes,
                totalBytes: totalBytes,
                force: chunk.isLastChunk
            )

            guard let completed else { return }

            let finalURL: URL
            if let destinationDirectory = transferDestinationDirectories[completed.transferId] {
                let offeredName = pendingOffers[completed.transferId]?.files
                    .first(where: { $0.fileId == completed.fileId })?.name
                    ?? completed.url.lastPathComponent
                finalURL = moveOrCopyToDestination(
                    completed.url,
                    fileName: offeredName,
                    directory: destinationDirectory
                )
            } else {
                finalURL = completed.url
            }

            var didComplete = false
            var completedTitle = ""
            updateTransfer(completed.transferId) { item in
                item.filesDone += 1
                item.localURL = finalURL
                if item.filesDone >= item.filesTotal {
                    item.state = .completed
                    item.bytesTransferred = item.totalBytes > 0 ? item.totalBytes : cumulativeBytes
                    item.bytesPerSecond = 0
                    didComplete = true
                    completedTitle = item.title
                } else {
                    item.state = .transferring
                }
            }
            if didComplete {
                notificationBridge.postFileReceived(
                    transferId: completed.transferId,
                    title: completedTitle,
                    fileURL: finalURL
                )
            }
            if let relay = relayTransport {
                try await relay.send(
                    ControlEnvelope(payload: .fileComplete(FileCompletePayload(
                        transferId: completed.transferId,
                        fileId: completed.fileId,
                        ok: true,
                        sha256: completed.sha256
                    )))
                )
            }
            finishRelayTransferIfComplete(completed.transferId)
        } catch {
            let message = error.localizedDescription
            lastError = message
            updateTransfer(chunk.transferId) {
                $0.state = .failed(message)
                $0.bytesPerSecond = 0
            }
            if let relay = relayTransport {
                try? await relay.send(
                    ControlEnvelope(payload: .fileComplete(FileCompletePayload(
                        transferId: chunk.transferId,
                        fileId: chunk.fileId,
                        ok: false,
                        error: Self.relayErrorText(message)
                    )))
                )
            }
            pendingOffers[chunk.transferId] = nil
            transferDestinationDirectories[chunk.transferId] = nil
            relayIncomingBytes[chunk.transferId] = nil
            lastProgressUpdateAt[chunk.transferId] = nil
            relayFileReceiver.unregisterOffer(transferId: chunk.transferId)
            relayOfferedTransfers.remove(chunk.transferId)
            clipboardImageTransferIds.remove(chunk.transferId)
            yieldRelayIfIdle()
        }
    }

    private func finishRelayTransferIfComplete(_ transferId: UUID) {
        guard let offer = pendingOffers[transferId],
              let item = transfers.first(where: { $0.id == transferId }),
              item.filesDone >= offer.files.count
        else { return }
        pendingOffers[transferId] = nil
        transferDestinationDirectories[transferId] = nil
        relayIncomingBytes[transferId] = nil
        lastProgressUpdateAt[transferId] = nil
        fileTransferService.unregisterOffer(transferId: transferId)
        relayFileReceiver.unregisterOffer(transferId: transferId)
        relayOfferedTransfers.remove(transferId)
        yieldRelayIfIdle()
    }

    /// `file_complete.error` is capped at 256 UTF-8 bytes by the protocol.
    nonisolated private static func relayErrorText(_ text: String) -> String {
        let maxBytes = 256
        var result = ""
        var used = 0
        for scalar in text.unicodeScalars {
            let width = String(scalar).utf8.count
            if used + width > maxBytes { break }
            result.unicodeScalars.append(scalar)
            used += width
        }
        return result.isEmpty ? "error" : result
    }

    private func waitForOutgoingResponse(_ id: UUID) async throws -> OutgoingResponse {
        let deadline = Date().addingTimeInterval(30)
        while Date() < deadline {
            if let response = outgoingResponses.removeValue(forKey: id) {
                return response
            }
            try await Task.sleep(for: .milliseconds(150))
        }
        throw AppError.timeout
    }

    private func handleFileOffer(_ offer: FileOfferPayload) async throws {
        if offer.purpose == .clipboardImage {
            guard clipboardSyncEnabled, offer.files.count == 1 else {
                try? await sendFileResponse(
                    ControlEnvelope(payload: .fileReject(FileRejectPayload(
                        transferId: offer.transferId,
                        reason: .declined
                    ))),
                    transferId: offer.transferId
                )
                relayOfferedTransfers.remove(offer.transferId)
                return
            }
            let imageSize = offer.files[0].size
            guard imageSize <= Int64(ClipboardMonitor.maxClipboardImageBytes) else {
                try? await sendFileResponse(
                    ControlEnvelope(payload: .fileReject(FileRejectPayload(
                        transferId: offer.transferId,
                        reason: .tooLarge
                    ))),
                    transferId: offer.transferId
                )
                relayOfferedTransfers.remove(offer.transferId)
                return
            }
            clipboardImageTransferIds.insert(offer.transferId)
            pendingOffers[offer.transferId] = offer
            fileTransferService.registerOffer(offer)
            relayFileReceiver.registerOffer(offer)
            let isRelayOffer = relayOfferedTransfers.contains(offer.transferId)
            let accepted = offer.files.map { file in
                let token = fileTransferService.tokenStore.issue(transferId: offer.transferId, fileId: file.fileId)
                let offset: Int64 = isRelayOffer
                    ? relayFileReceiver.partialOffset(
                        transferId: offer.transferId,
                        fileId: file.fileId,
                        expectedSize: file.size,
                        in: clipboardCacheDirectory
                    )
                    : fileTransferService.partialOffset(
                        transferId: offer.transferId,
                        fileId: file.fileId,
                        expectedSize: file.size
                    )
                return AcceptedFile(
                    fileId: file.fileId,
                    transferToken: token.token,
                    resumeOffset: offset > 0 ? offset : nil
                )
            }
            do {
                try await sendFileResponse(
                    ControlEnvelope(payload: .fileAccept(FileAcceptPayload(
                        transferId: offer.transferId,
                        files: accepted
                    ))),
                    transferId: offer.transferId
                )
            } catch {
                clipboardImageTransferIds.remove(offer.transferId)
                pendingOffers[offer.transferId] = nil
                fileTransferService.tokenStore.revokeTransfer(offer.transferId)
                fileTransferService.unregisterOffer(transferId: offer.transferId)
                relayFileReceiver.unregisterOffer(transferId: offer.transferId)
                relayOfferedTransfers.remove(offer.transferId)
                throw error
            }
            return
        }

        if let destinationPath = offer.destinationPath {
            guard storageWriteEnabled,
                  let resolvedDir = try? makeStorageEngine().resolveWritableDirectory(
                      path: destinationPath
                  )
            else {
                try? await sendFileResponse(
                    ControlEnvelope(payload: .fileReject(FileRejectPayload(
                        transferId: offer.transferId,
                        reason: .declined
                    ))),
                    transferId: offer.transferId
                )
                relayOfferedTransfers.remove(offer.transferId)
                return
            }
            transferDestinationDirectories[offer.transferId] = resolvedDir
        }

        pendingOffers[offer.transferId] = offer
        fileTransferService.registerOffer(offer)
        relayFileReceiver.registerOffer(offer)

        let title = offer.files.count == 1 ? offer.files[0].name : "\(offer.files.count) files"
        let totalBytes = offer.files.reduce(Int64(0)) { $0 + $1.size }
        upsertTransfer(
            TransferItem(
                id: offer.transferId,
                direction: .incoming,
                title: title,
                state: .offered,
                filesTotal: offer.files.count,
                totalBytes: totalBytes,
                startedAt: Date()
            )
        )

        if autoAcceptTrustedFiles {
            try await acceptTransferTask(offer.transferId)
        }
    }

    func acceptTransfer(_ id: UUID) {
        Task {
            do {
                try await self.acceptTransferTask(id)
            } catch {
                self.updateTransfer(id) { $0.state = .failed(error.localizedDescription) }
                self.lastError = error.localizedDescription
            }
        }
    }

    private func acceptTransferTask(_ id: UUID) async throws {
        guard let offer = pendingOffers[id] else { return }
        let isRelay = relayOfferedTransfers.contains(id)
        lanIncomingBytes[id] = nil
        let accepted = offer.files.map { file in
            let token = fileTransferService.tokenStore.issue(transferId: id, fileId: file.fileId)
            let offset: Int64
            if isRelay {
                offset = relayFileReceiver.partialOffset(
                    transferId: id,
                    fileId: file.fileId,
                    expectedSize: file.size,
                    in: downloadsDirectory
                )
            } else {
                offset = fileTransferService.partialOffset(
                    transferId: id,
                    fileId: file.fileId,
                    expectedSize: file.size
                )
            }
            return AcceptedFile(
                fileId: file.fileId,
                transferToken: token.token,
                resumeOffset: offset > 0 ? offset : nil
            )
        }
        try await sendFileResponse(
            ControlEnvelope(payload: .fileAccept(FileAcceptPayload(transferId: id, files: accepted))),
            transferId: id
        )
        updateTransfer(id) {
            $0.state = .accepted
            $0.filesTotal = accepted.count
        }
    }

    /// Replies on the relay when the offer arrived there, otherwise on the preferred link.
    private func sendFileResponse(_ envelope: ControlEnvelope, transferId: UUID) async throws {
        if relayOfferedTransfers.contains(transferId),
           let relay = relayTransport,
           await relay.isConnected {
            try await relay.send(envelope)
        } else {
            try await send(envelope)
        }
    }

    func declineTransfer(_ id: UUID) {
        Task {
            try? await self.sendFileResponse(
                ControlEnvelope(payload: .fileReject(FileRejectPayload(
                    transferId: id,
                    reason: .declined
                ))),
                transferId: id
            )
            self.fileTransferService.tokenStore.revokeTransfer(id)
            if let offer = self.pendingOffers[id] {
                for file in offer.files {
                    self.fileTransferService.cleanupPartial(transferId: id, fileId: file.fileId)
                }
            }
            self.fileTransferService.unregisterOffer(transferId: id)
            self.relayFileReceiver.abort(transferId: id)
            self.relayOfferedTransfers.remove(id)
            self.pendingOffers[id] = nil
            self.transferDestinationDirectories[id] = nil
            self.relayIncomingBytes[id] = nil
            self.lanIncomingBytes[id] = nil
            self.lastProgressUpdateAt[id] = nil
            self.updateTransfer(id) {
                $0.state = .failed("Declined")
                $0.bytesPerSecond = 0
            }
            self.yieldRelayIfIdle()
        }
    }

    func cancelTransfer(_ id: UUID) {
        let wasRelayOffer = relayOfferedTransfers.contains(id)
        abortTransferLocally(id)
        let envelope = ControlEnvelope(
            payload: .fileCancel(FileCancelPayload(transferId: id, reason: "user_cancelled"))
        )
        Task {
            if wasRelayOffer, let relay = self.relayTransport, await relay.isConnected {
                try? await relay.send(envelope)
            } else {
                try? await self.send(envelope)
            }
        }
    }

    private func handleRemoteFileCancel(_ payload: FileCancelPayload) {
        abortTransferLocally(payload.transferId)
    }

    private func abortTransferLocally(_ id: UUID) {
        cancelledTransferIds.insert(id)
        activeTransferTasks.removeValue(forKey: id)?.cancel()
        if let connections = activeTransferConnections.removeValue(forKey: id) {
            for connection in connections.values {
                connection.close()
            }
        }
        outgoingResponses.removeValue(forKey: id)
        outgoingPendingFiles[id] = nil
        activeOutgoingRelayTransfers.remove(id)
        clipboardImageTransferIds.remove(id)
        outgoingClipboardImageTransfers.remove(id)
        relayOfferedTransfers.remove(id)
        if let offer = pendingOffers[id] {
            for file in offer.files {
                fileTransferService.cleanupPartial(transferId: id, fileId: file.fileId)
            }
        }
        pendingOffers[id] = nil
        transferDestinationDirectories[id] = nil
        relayIncomingBytes[id] = nil
        lanIncomingBytes[id] = nil
        lanOutgoingBytes[id] = nil
        lastProgressUpdateAt[id] = nil
        fileTransferService.tokenStore.revokeTransfer(id)
        fileTransferService.unregisterOffer(transferId: id)
        relayFileReceiver.abort(transferId: id)
        updateTransfer(id) {
            if $0.state != .completed {
                $0.state = .cancelled
                $0.bytesPerSecond = 0
            }
        }
        yieldRelayIfIdle()
    }

    private func handleBulkConnection(_ connection: TLSConnection) async {
        guard let presented = connection.peerCertificateFingerprint,
              (try? trustStore.isTrusted(certificateSha256: presented)) == true
        else {
            connection.close()
            return
        }
        let service = fileTransferService
        let connId = UUID()
        let trackedId = transfers.first(where: { $0.direction == .incoming && $0.isActive })?.id
        let trackedTotalBytes = trackedId.flatMap { id in
            transfers.first(where: { $0.id == id })?.totalBytes
        } ?? 0
        if let trackedId {
            var conns = activeTransferConnections[trackedId] ?? [:]
            conns[connId] = connection
            activeTransferConnections[trackedId] = conns
            updateTransfer(trackedId) { item in
                if item.state == .accepted {
                    item.state = .transferring
                    item.startedAt = Date()
                }
            }
        }
        let onProgress: (@Sendable (Int64) -> Void)?
        if let trackedId {
            onProgress = { [weak self] fileBytes in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    var perConn = self.lanIncomingBytes[trackedId] ?? [:]
                    perConn[connId] = fileBytes
                    self.lanIncomingBytes[trackedId] = perConn
                    let totalDone = perConn.values.reduce(Int64(0), +)
                    self.reportTransferProgress(
                        trackedId,
                        bytesTransferred: totalDone,
                        totalBytes: trackedTotalBytes
                    )
                }
            }
        } else {
            onProgress = nil
        }
        let receiveTask = Task.detached(priority: .userInitiated) {
            try await service.receiveFile(
                from: connection,
                preservePartialOnInterrupt: true,
                onProgress: onProgress
            )
        }
        defer {
            if let trackedId {
                activeTransferConnections[trackedId]?[connId] = nil
                if activeTransferConnections[trackedId]?.isEmpty == true {
                    activeTransferConnections[trackedId] = nil
                }
                activeTransferTasks[trackedId] = nil
                lastProgressUpdateAt[trackedId] = nil
            }
        }
        if let trackedId {
            activeTransferTasks[trackedId] = Task<Void, Never> {
                await withTaskCancellationHandler {
                    _ = try? await receiveTask.value
                } onCancel: {
                    receiveTask.cancel()
                }
            }
        }
        do {
            let received = try await receiveTask.value
            connection.close()

            guard !cancelledTransferIds.contains(received.transferId) else {
                return
            }

            if clipboardImageTransferIds.contains(received.transferId) {
                let cachedURL = moveOrCopyToClipboardCache(received.url, transferId: received.transferId)
                if let data = try? Data(contentsOf: cachedURL), !data.isEmpty {
                    clipboardMonitor.applyRemoteImage(data)
                    recordClipboardImage(url: cachedURL, direction: .incoming)
                }
                try? await send(.fileComplete(FileCompletePayload(
                    transferId: received.transferId,
                    fileId: received.fileId,
                    ok: true,
                    sha256: received.sha256
                )))
                pendingOffers[received.transferId] = nil
                fileTransferService.unregisterOffer(transferId: received.transferId)
                relayFileReceiver.unregisterOffer(transferId: received.transferId)
                relayOfferedTransfers.remove(received.transferId)
                clipboardImageTransferIds.remove(received.transferId)
                return
            }

            let offerTotalBytes = pendingOffers[received.transferId]?.files.reduce(Int64(0)) {
                $0 + $1.size
            } ?? trackedTotalBytes
            var perConn = lanIncomingBytes[received.transferId] ?? [:]
            perConn[connId] = received.size
            lanIncomingBytes[received.transferId] = perConn
            let cumulativeBytes = perConn.values.reduce(Int64(0), +)
            reportTransferProgress(
                received.transferId,
                bytesTransferred: cumulativeBytes,
                totalBytes: offerTotalBytes,
                force: true
            )

            let finalURL: URL
            if let destinationDirectory = transferDestinationDirectories[received.transferId] {
                let offeredName = pendingOffers[received.transferId]?.files
                    .first(where: { $0.fileId == received.fileId })?.name
                    ?? received.url.lastPathComponent
                finalURL = moveOrCopyToDestination(
                    received.url,
                    fileName: offeredName,
                    directory: destinationDirectory
                )
            } else {
                finalURL = received.url
            }

            var didComplete = false
            var completedTitle = ""
            updateTransfer(received.transferId) { item in
                item.filesDone += 1
                item.localURL = finalURL
                if item.filesDone >= item.filesTotal {
                    item.state = .completed
                    item.bytesTransferred = item.totalBytes > 0 ? item.totalBytes : cumulativeBytes
                    item.bytesPerSecond = 0
                    didComplete = true
                    completedTitle = item.title
                } else {
                    item.state = .transferring
                }
            }
            if didComplete {
                notificationBridge.postFileReceived(
                    transferId: received.transferId,
                    title: completedTitle,
                    fileURL: finalURL
                )
            }
            try? await send(.fileComplete(FileCompletePayload(
                transferId: received.transferId,
                fileId: received.fileId,
                ok: true,
                sha256: received.sha256
            )))

            if let offer = pendingOffers[received.transferId],
               (transfers.first(where: { $0.id == received.transferId })?.filesDone ?? 0)
                   >= offer.files.count {
                pendingOffers[received.transferId] = nil
                transferDestinationDirectories[received.transferId] = nil
                lanIncomingBytes[received.transferId] = nil
                fileTransferService.unregisterOffer(transferId: received.transferId)
                relayFileReceiver.unregisterOffer(transferId: received.transferId)
                relayOfferedTransfers.remove(received.transferId)
            }
        } catch is CancellationError {
            connection.close()
        } catch {
            connection.close()
            if let trackedId {
                lanIncomingBytes[trackedId]?[connId] = nil
                if cancelledTransferIds.contains(trackedId) {
                    return
                }
            }
            lastError = error.localizedDescription
            if let index = transfers.firstIndex(where: { $0.direction == .incoming && $0.isActive }) {
                transfers[index].state = .failed(error.localizedDescription)
                transfers[index].bytesPerSecond = 0
            }
        }
    }

    private func handleFileComplete(_ complete: FileCompletePayload) {
        if cancelledTransferIds.contains(complete.transferId) {
            return
        }
        if !complete.ok {
            outgoingPendingFiles[complete.transferId] = nil
            activeOutgoingRelayTransfers.remove(complete.transferId)
            if outgoingClipboardImageTransfers.remove(complete.transferId) != nil {
                clipboardImageTransferIds.remove(complete.transferId)
                yieldRelayIfIdle()
                return
            }
            updateTransfer(complete.transferId) {
                $0.state = .failed(complete.error ?? "Transfer failed")
                $0.bytesPerSecond = 0
            }
            yieldRelayIfIdle()
            return
        }

        guard var pending = outgoingPendingFiles[complete.transferId] else { return }
        pending.remove(complete.fileId)
        outgoingPendingFiles[complete.transferId] = pending
        if pending.isEmpty {
            activeOutgoingRelayTransfers.remove(complete.transferId)
            if outgoingClipboardImageTransfers.remove(complete.transferId) != nil {
                clipboardImageTransferIds.remove(complete.transferId)
                yieldRelayIfIdle()
                return
            }
            updateTransfer(complete.transferId) {
                $0.state = .completed
                if $0.totalBytes > 0 {
                    $0.bytesTransferred = $0.totalBytes
                }
                $0.bytesPerSecond = 0
            }
            yieldRelayIfIdle()
        }
    }

    func openTransfer(_ item: TransferItem) {
        guard let url = item.localURL else { return }
        NSWorkspace.shared.open(url)
    }

    func revealTransferInFinder(_ item: TransferItem) {
        guard let url = item.localURL else { return }
        NSWorkspace.shared.activateFileViewerSelecting([url])
    }

    func revealTransfer(_ item: TransferItem) {
        revealTransferInFinder(item)
    }

    private func reportTransferProgress(
        _ transferId: UUID,
        bytesTransferred: Int64,
        totalBytes: Int64,
        force: Bool = false
    ) {
        let now = Date()
        if !force,
           let last = lastProgressUpdateAt[transferId],
           now.timeIntervalSince(last) < progressThrottleInterval {
            return
        }
        lastProgressUpdateAt[transferId] = now
        updateTransfer(transferId) { item in
            guard item.state != .cancelled, item.state != .completed else { return }
            let clamped = totalBytes > 0 ? min(bytesTransferred, totalBytes) : max(0, bytesTransferred)
            item.bytesTransferred = clamped
            if totalBytes > 0 {
                item.totalBytes = totalBytes
            }
            let elapsed = now.timeIntervalSince(item.startedAt)
            if elapsed > 0.05 && clamped > 0 {
                item.bytesPerSecond = Int64(Double(clamped) / elapsed)
            }
        }
    }

    private func upsertTransfer(_ item: TransferItem) {
        if let index = transfers.firstIndex(where: { $0.id == item.id }) {
            transfers[index] = item
        } else {
            transfers.insert(item, at: 0)
            if transfers.count > 20 {
                transfers.removeLast(transfers.count - 20)
            }
        }
    }

    private func updateTransfer(_ id: UUID, _ mutate: (inout TransferItem) -> Void) {
        guard let index = transfers.firstIndex(where: { $0.id == id }) else { return }
        var item = transfers[index]
        mutate(&item)
        item.updatedAt = Date()
        transfers[index] = item
        maybeApplyPendingDownloadsDirectory()
    }

    private func applyDownloadsDirectory() {
        guard !transfers.contains(where: { $0.isActive }) else {
            pendingDownloadsDirectory = downloadsDirectory
            return
        }
        fileTransferService = FileTransferService(
            destinationDirectory: downloadsDirectory,
            tokenStore: fileTransferService.tokenStore
        )
        for offer in pendingOffers.values {
            fileTransferService.registerOffer(offer)
        }
        pendingDownloadsDirectory = nil
    }

    private func maybeApplyPendingDownloadsDirectory() {
        guard pendingDownloadsDirectory != nil,
              !transfers.contains(where: { $0.isActive })
        else { return }
        applyDownloadsDirectory()
    }

    func chooseDownloadsDirectory() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = true
        panel.directoryURL = downloadsDirectory
        panel.message = "Choose where received files are saved"
        panel.prompt = "Choose"
        if panel.runModal() == .OK, let url = panel.url {
            downloadsDirectory = url
        }
    }

    func addSearchableDirectory() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = false
        panel.allowsMultipleSelection = true
        panel.message = "Choose folders your phone can search"
        panel.prompt = "Add"
        if panel.runModal() == .OK {
            var seenPaths = Set(searchableDirectories.map { $0.standardizedFileURL.path })
            for url in panel.urls {
                let standardized = url.standardizedFileURL
                if seenPaths.insert(standardized.path).inserted {
                    searchableDirectories.append(standardized)
                }
            }
        }
    }

    func removeSearchableDirectory(_ url: URL) {
        let standardizedPath = url.standardizedFileURL.path
        searchableDirectories.removeAll {
            $0.standardizedFileURL.path == standardizedPath
        }
    }

    func resetSearchableDirectories() {
        searchableDirectories = Self.defaultSearchableDirectories()
    }

    // MARK: Keepalive

    private func startKeepalive() {
        keepaliveTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: TransportTiming.lanKeepaliveInterval)
                guard let self else { return }
                await self.keepaliveTick()
            }
        }
    }

    private func keepaliveTick() async {
        pruneClipboardHistory()
        let ping = ControlEnvelope(
            payload: .ping(PingPayload(nonce: SecureRandom.hexToken(byteCount: 4)))
        )
        if let session = activeControlSession {
            if Date().timeIntervalSince(session.lastActivity) > TransportTiming.lanInactivityTimeout {
                session.connection.close()
                return
            }
            do {
                try await session.connection.send(ping)
            } catch {
                session.connection.close()
            }
            return
        }
        // Keep BLE/relay sessions warm too; failures are handled by the transport.
        let now = Date()
        guard activeTransport != nil,
              now.timeIntervalSince(lastOffLanKeepalive) >= TransportTiming.offLanKeepaliveInterval
        else { return }
        lastOffLanKeepalive = now
        try? await sendOffLan(ping)
    }

    // MARK: Helpers

    private static func nowMillis() -> Int64 {
        Int64((Date().timeIntervalSince1970 * 1000).rounded(.down))
    }

    private static func defaultSearchableDirectories() -> [URL] {
        let fileManager = FileManager.default
        let home = fileManager.homeDirectoryForCurrentUser
        return [
            fileManager.urls(for: .desktopDirectory, in: .userDomainMask).first
                ?? home.appendingPathComponent("Desktop", isDirectory: true),
            fileManager.urls(for: .documentDirectory, in: .userDomainMask).first
                ?? home.appendingPathComponent("Documents", isDirectory: true),
            fileManager.urls(for: .downloadsDirectory, in: .userDomainMask).first
                ?? home.appendingPathComponent("Downloads", isDirectory: true)
        ]
    }

    private static func loadOrCreateIdentity(deviceName: String) -> DeviceIdentity {
        let store = IdentityStore()
        if let existing = try? store.load() {
            return existing
        }
        do {
            let created = try DeviceIdentity(commonName: deviceName)
            try? store.save(created)
            return created
        } catch {
            do {
                return try DeviceIdentity()
            } catch {
                fatalError("AirBridge could not create a device identity: \(error)")
            }
        }
    }
}
