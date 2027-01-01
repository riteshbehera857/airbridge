import AppKit
import Combine
import Foundation
import Network
import ServiceManagement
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

    enum PreferenceKey {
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

    static let missingRelayURLError = "Set a Relay URL in Settings first"
    static let maxClipboardHistoryItems = 15
    static let otpExpirySeconds: TimeInterval = 180
    static let maxClipboardCacheImages = 25
    // With 768 KiB default send chunks: 4 chunks per window (3 MiB), 3 windows in flight (9 MiB).
    static let relayWindowChunks = 4
    static let relayMaxInFlightWindows = 3
    static let transferRetryDelays: [Duration] = [
        .milliseconds(1500),
        .seconds(3),
        .seconds(5)
    ]
    static let maxConcurrentLanFiles = 2
    static let relayPongTimeout: Duration = .seconds(45)
    private static let fetchApprovalTimeout: TimeInterval = 60
    static let remoteApprovalTimeout: TimeInterval = 60

    final class RelayPongWaiter {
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

    enum TransportTiming {
        static let lanKeepaliveInterval: Duration = .seconds(10)
        static let lanInactivityTimeout: TimeInterval = 25
        static let lanReceiveTimeout: TimeInterval = 30
        static let offLanKeepaliveInterval: TimeInterval = 30
        static let lanUpgradeCheckInterval: Duration = .seconds(15)
        static let lanUpgradeCooldown: TimeInterval = 8
        static let lanProbeTimeout: TimeInterval = 2.0
        static let pathChangePingTimeout: Duration = .seconds(3)
        static let pathChangeUpgradeDebounce: Duration = .seconds(1)
    }

    enum OutgoingResponse {
        case accepted(FileAcceptPayload)
        case rejected(FileRejectPayload)
    }

    private struct PendingFetchApproval {
        let resultId: UUID
        let url: URL
        let fileName: String
        let detail: String
    }

    enum PendingRemoteOperation {
        case systemControl(RemoteSystemCommand)
        case action(ResolvedRemoteAction)
    }

    struct PendingRemoteApproval {
        let requestId: UUID
        let title: String
        let detail: String
        let operation: PendingRemoteOperation
    }

    // MARK: Published state

    @Published private(set) var status: ConnectionStatus = .stopped
    @Published private(set) var peerName: String?
    @Published private(set) var deviceStatus = DeviceStatusState()
    @Published var notifications = NotificationRelayState()
    @Published var callState = CallRelayState()
    @Published var transfers: [TransferItem] = []
    @Published var clipboardHistory: [ClipboardHistoryEntry] = []
    @Published private(set) var trustedPeers: [TrustedPeer] = []
    @Published private(set) var discoveredDevices: [DiscoveredService] = []
    @Published private(set) var pairingURI: String?
    @Published private(set) var pairingExpiresAt: Date?
    @Published private(set) var pendingPairRequest: PendingPairRequest?
    @Published var lastError: String?
    @Published var isRingingPeer: Bool = false
    @Published private(set) var launchAtLogin: Bool = false
    @Published var isPairingSheetPresented = false

    var canConfigureLaunchAtLogin: Bool {
        MacNotificationBridge.isRunningInAppBundle
    }

    /// The link currently carrying traffic (in Auto mode: LAN first, then relay, then BLE).
    @Published private(set) var activeTransport: ActiveTransport?
    /// Last reported CoreBluetooth state, for the settings screen.
    @Published var bluetoothState: BluetoothState = .unknown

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

    @Published var accessibilityGranted: Bool = false

    // MARK: Fixed dependencies

    let identity: DeviceIdentity
    let deviceName: String
    let supportDirectory: URL

    let clipboardCacheDirectory: URL
    let tlsIdentity: TLSIdentity?
    let trustStore: FileTrustStore
    private var browser: BonjourBrowser
    let clipboardMonitor: ClipboardMonitor
    let notificationBridge: MacNotificationBridge
    let callHUD: IncomingCallHUD
    var callHUDSilenced = false
    var callHUDAnswering = false
    var callHUDDismissed = false
    var callActiveSince: Date?
    var callAnswerTimeout: Task<Void, Never>?
    var callDial = CallDialCoordinator()
    var callDialTimeout: Task<Void, Never>?
    var dialedNumberExpiry: Task<Void, Never>?
    var callHUDFailureDismiss: Task<Void, Never>?
    var callHUDOutgoing: CallHUDMode?
    @Published var dialInput = ""
    @Published var telHandlerName: String?
    @Published var airBridgeHandlesPhoneLinks = false
    private let fetchApprovalHUD = FetchApprovalHUD()
    private var pendingFetchApprovals: [PendingFetchApproval] = []
    private var fetchApprovalTimeouts: [UUID: Task<Void, Never>] = [:]
    let remoteExecutor = MacRemoteExecutor()
    let remoteApprovalHUD = RemoteApprovalHUD()
    var pendingRemoteApprovals: [PendingRemoteApproval] = []
    var remoteApprovalTimeouts: [UUID: Task<Void, Never>] = [:]
    let defaults: UserDefaults
    private let searchResultCache = SearchResultCache()
    /// One per phone: call log IDs and times mean nothing across phones.
    var missedCallTrackers: [UUID: MissedCallTracker] = [:]

    // MARK: Mutable session state

    var fileTransferService: FileTransferService
    let relayFileReceiver = RelayFileReceiver()
    private var listener: TLSListener?
    var listenerPort: UInt16?
    var activeControlSession: ControlSession?
    private var pairingSession: PairingSession?
    private var pendingPairConnection: TLSConnection?
    private var pendingPairToken: String?
    var pendingOffers: [UUID: FileOfferPayload] = [:]
    var transferDestinationDirectories: [UUID: URL] = [:]
    var outgoingResponses: [UUID: OutgoingResponse] = [:]
    var outgoingPendingFiles: [UUID: Set<UUID>] = [:]
    var relayOfferedTransfers: Set<UUID> = []
    var activeOutgoingRelayTransfers: Set<UUID> = []
    var clipboardImageTransferIds: Set<UUID> = []
    var outgoingClipboardImageTransfers: Set<UUID> = []
    var activeTransferTasks: [UUID: Task<Void, Never>] = [:]
    var activeTransferConnections: [UUID: [UUID: TLSConnection]] = [:]
    var cancelledTransferIds: Set<UUID> = []
    var lastProgressUpdateAt: [UUID: Date] = [:]
    var relayIncomingBytes: [UUID: [UUID: Int64]] = [:]
    var lanIncomingBytes: [UUID: [UUID: Int64]] = [:]
    var lanOutgoingBytes: [UUID: [UUID: Int64]] = [:]
    let progressThrottleInterval: TimeInterval = 0.15
    private var seenEnvelopeIds: Set<UUID> = []
    var resolvedEndpoints: [UUID: ServiceResolver.Endpoint] = [:]
    private var keepaliveTask: Task<Void, Never>?
    private var fileSearchTask: Task<Void, Never>?
    var ringResetTask: Task<Void, Never>?
    private var lastOffLanKeepalive = Date.distantPast
    var pendingDownloadsDirectory: URL?
    private var started = false

    // Off-LAN continuity transports.
    var bleTransport: BlePeripheralTransport?
    var blePeer: TrustedPeer?
    var relayTransport: RelayClientTransport?
    var relayPeer: TrustedPeer?
    var relayTransportURL: String?
    var relayTargetPeerId: UUID?
    var updatingOffLanTransports = false
    var relayBinaryContinuation: AsyncStream<(Data, TrustedPeer)>.Continuation?
    var relayBinaryConsumerTask: Task<Void, Never>?
    var pendingRelayPongs: [String: RelayPongWaiter] = [:]
    var relayWindowCounter: UInt64 = 0

    // Intelligent transport switching: LAN discovery, hints and upgrades.
    private var pathMonitor: NWPathMonitor?
    private var lastLanIPv4s: [String] = []
    private var lastPathSatisfied = false
    private var pathLanUpgradeTask: Task<Void, Never>?
    var lanHints: [UUID: LanEndpointHint] = [:]
    var lastLanUpgradeAttempt: [UUID: Date] = [:]
    var lanUpgradeInFlight: Set<UUID> = []
    var lanUpgradeCheckTask: Task<Void, Never>?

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
        pathLanUpgradeTask?.cancel()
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

    func restartBrowser() {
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
        let previousSatisfied = lastPathSatisfied
        let ipsChanged = currentIPv4s != previousIPv4s
        let lanAppeared = previousIPv4s.isEmpty && !currentIPv4s.isEmpty
        let pathBecameSatisfied = !previousSatisfied && pathSatisfied
        lastLanIPv4s = currentIPv4s
        lastPathSatisfied = pathSatisfied

        if let session = activeControlSession {
            pathLanUpgradeTask?.cancel()
            pathLanUpgradeTask = nil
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
            pathLanUpgradeTask?.cancel()
            pathLanUpgradeTask = nil
            if ipsChanged {
                resolvedEndpoints.removeAll()
            }
            return
        }

        guard allowsLan, lanAppeared || ipsChanged || pathBecameSatisfied else { return }
        scheduleDebouncedPathLanUpgrade()
    }

    private func scheduleDebouncedPathLanUpgrade() {
        pathLanUpgradeTask?.cancel()
        pathLanUpgradeTask = Task { @MainActor [weak self] in
            do {
                try await Task.sleep(for: TransportTiming.pathChangeUpgradeDebounce)
            } catch {
                return
            }
            guard !Task.isCancelled, let self else { return }
            self.pathLanUpgradeTask = nil
            guard self.allowsLan,
                  self.activeControlSession == nil,
                  !LocalNetworkAddress.allPrivateIPv4s().isEmpty
            else { return }
            self.restartBrowser()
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

    func endpoint(for deviceId: UUID) async throws -> ServiceResolver.Endpoint {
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
    func install(_ candidate: ControlSession) -> ControlSession {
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

    var allowsLan: Bool {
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
    func refreshActiveTransport() {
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

    func runControlLoop(_ session: ControlSession) async {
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

    func ensureControlSession() async throws -> ControlSession {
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
    func dispatch(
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

    static func nowMillis() -> Int64 {
        Int64((Date().timeIntervalSince1970 * 1000).rounded(.down))
    }

    static func defaultSearchableDirectories() -> [URL] {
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
