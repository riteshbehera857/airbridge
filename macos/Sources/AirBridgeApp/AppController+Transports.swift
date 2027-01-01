import Foundation
import AirBridgeCore

extension AppController {
    // MARK: Off-LAN continuity transports

    var relayURLValue: URL? {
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
    func updateOffLanTransports() {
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

    func stopRelay() {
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

    var hasActiveRelayTransfer: Bool {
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

    func yieldRelayIfIdle() {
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

    func sendLanEndpointHintToOffLanTransports() async {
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

    func startLanUpgradeChecks() {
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

    func attemptLanUpgrade(ignoreCooldown: Bool = false) async {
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

    func attemptLanUpgrade(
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
}
