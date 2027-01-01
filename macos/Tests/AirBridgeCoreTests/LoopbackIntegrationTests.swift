import Foundation
import Network
import Testing
@testable import AirBridgeCore

// MARK: - Server-side probe

actor ServerProbe {
    private(set) var channel: ChannelDiscriminator?
    private(set) var peerFingerprint: String?
    private(set) var received: [ControlEnvelope] = []
    private(set) var clipboardTexts: [String] = []
    private(set) var error: String?

    func setChannel(_ channel: ChannelDiscriminator) { self.channel = channel }
    func setPeerFingerprint(_ fingerprint: String?) { peerFingerprint = fingerprint }
    func append(_ envelope: ControlEnvelope) { received.append(envelope) }
    func appendClipboard(_ text: String) { clipboardTexts.append(text) }
    func setError(_ error: String) { self.error = error }
}

// MARK: - Loopback tests

@Suite("Loopback integration", .timeLimit(.minutes(2)))
struct LoopbackIntegrationTests {
    @Test("Pairing handshake, ping/pong and clipboard_set over real TLS")
    func pairingPingClipboard() async throws {
        let hostIdentity = try DeviceIdentity()
        let clientIdentity = try DeviceIdentity()
        let hostTLS = try hostIdentity.tlsIdentity()
        let clientTLS = try clientIdentity.tlsIdentity()

        let trustStore = InMemoryTrustStore()
        let session = PairingSession(deviceId: hostIdentity.deviceId)
        let probe = ServerProbe()

        let listener = try TLSListener(
            port: 0,
            identity: hostTLS,
            verification: .pairing(expectedFingerprint: nil),
            requiredLocalEndpoint: .hostPort(host: "127.0.0.1", port: .any)
        ) { connection in
            Task {
                do {
                    let channel = try await connection.receiveChannel()
                    await probe.setChannel(channel)
                    await probe.setPeerFingerprint(connection.peerCertificateFingerprint)

                    let requestEnvelope = try await connection.receiveEnvelope(timeout: 10)
                    guard case let .pairRequest(request) = requestEnvelope.payload else {
                        throw ProtocolError.invalidPayload("expected pair_request")
                    }
                    let presented = try #require(connection.peerCertificateFingerprint)
                    let peer = TrustedPeer(
                        deviceId: request.deviceId,
                        certificateSha256: request.fp,
                        name: request.name,
                        os: request.os,
                        pairedAt: 1,
                        lastSeenAt: 1
                    )
                    try session.completePairing(
                        peer: peer,
                        token: request.token,
                        claimedFingerprint: request.fp,
                        presentedFingerprint: presented,
                        trustStore: trustStore
                    )
                    try await connection.send(ControlEnvelope(
                        payload: .pairAccept(PairAcceptPayload(
                            deviceId: hostIdentity.deviceId,
                            name: "Test Host",
                            os: .macos,
                            fp: hostIdentity.fingerprint
                        ))
                    ))

                    while true {
                        let envelope = try await connection.receiveEnvelope()
                        await probe.append(envelope)
                        switch envelope.payload {
                        case .ping(let ping):
                            try await connection.send(ControlEnvelope(
                                payload: .pong(PongPayload(nonce: ping.nonce))
                            ))
                        case .clipboardSet(let clipboard):
                            guard clipboard.hasValidHash() else {
                                throw ProtocolError.invalidPayload("clipboard hash mismatch")
                            }
                            await probe.appendClipboard(clipboard.text)
                        default:
                            break
                        }
                    }
                } catch {
                    await probe.setError(String(describing: error))
                }
            }
        }

        let port = try await listener.start()
        defer { listener.stop() }

        let client = try await TLSClient.connect(
            host: "127.0.0.1",
            port: port,
            identity: clientTLS,
            verification: .pairing(expectedFingerprint: hostIdentity.fingerprint)
        )
        defer { client.close() }

        try await client.sendChannel(.control)
        try await client.send(ControlEnvelope(
            payload: .pairRequest(PairRequestPayload(
                deviceId: clientIdentity.deviceId,
                name: "Test Client",
                os: .android,
                fp: clientIdentity.fingerprint,
                token: session.token
            ))
        ))

        let accept = try await client.receiveEnvelope(timeout: 10)
        guard case let .pairAccept(accepted) = accept.payload else {
            Issue.record("expected pair_accept, got \(accept.payload)")
            return
        }
        #expect(accepted.deviceId == hostIdentity.deviceId)
        #expect(accepted.fp == hostIdentity.fingerprint)
        #expect(try trustStore.peer(deviceId: clientIdentity.deviceId)?.certificateSha256 == clientIdentity.fingerprint)

        let nonce = "loopback-nonce"
        try await client.send(ControlEnvelope(payload: .ping(PingPayload(nonce: nonce))))
        let pong = try await client.receiveEnvelope(timeout: 10)
        guard case let .pong(pongPayload) = pong.payload else {
            Issue.record("expected pong, got \(pong.payload)")
            return
        }
        #expect(pongPayload.nonce == nonce)

        let clipboardText = "clipboard from loopback"
        try await client.send(ControlEnvelope(
            payload: .clipboardSet(ClipboardSetPayload(text: clipboardText))
        ))
        // Round-trip a ping to know the server processed the clipboard frame.
        try await client.send(ControlEnvelope(payload: .ping(PingPayload(nonce: "sync"))))
        _ = try await client.receiveEnvelope(timeout: 10)

        let probeError = await probe.error
        #expect(probeError == nil, "server error: \(probeError ?? "")")
        #expect(await probe.channel == .control)
        #expect(await probe.peerFingerprint == clientIdentity.fingerprint)
        #expect(await probe.clipboardTexts == [clipboardText])
        #expect(await probe.received.count == 3)
    }

    @Test("Bulk 0x02 file transfer streams, verifies SHA-256 and sanitizes the name")
    func bulkFileTransfer() async throws {
        let hostIdentity = try DeviceIdentity()
        let clientIdentity = try DeviceIdentity()
        let hostTLS = try hostIdentity.tlsIdentity()
        let clientTLS = try clientIdentity.tlsIdentity()

        let destination = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-bulk-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: destination) }

        let source = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-source-\(UUID().uuidString).bin")
        let contents = Data((0..<300_000).map { UInt8($0 % 251) })
        try contents.write(to: source)
        defer { try? FileManager.default.removeItem(at: source) }
        let sourceHash = SHA256Hash.hex(contents)

        // An existing file forces the collision suffix.
        try Data("existing".utf8).write(to: destination.appendingPathComponent("My File.txt"))

        let transferId = UUID()
        let fileId = UUID()
        let offered = OfferedFile(
            fileId: fileId,
            name: "../../My File.txt",
            size: Int64(contents.count),
            sha256: sourceHash
        )
        let service = FileTransferService(destinationDirectory: destination)
        service.registerOffer(FileOfferPayload(transferId: transferId, files: [offered]))
        let token = service.tokenStore.issue(transferId: transferId, fileId: fileId)

        let gate = AsyncGate<ReceivedFile>()
        let listener = try TLSListener(
            port: 0,
            identity: hostTLS,
            verification: .pairing(expectedFingerprint: clientIdentity.fingerprint),
            requiredLocalEndpoint: .hostPort(host: "127.0.0.1", port: .any)
        ) { connection in
            Task {
                defer { connection.close() }
                do {
                    let channel = try await connection.receiveChannel()
                    guard channel == .bulkFile else {
                        throw TLSTransportError.invalidChannel(channel.rawValue)
                    }
                    let received = try await service.receiveFile(from: connection)
                    gate.resolve(.success(received))
                } catch {
                    gate.resolve(.failure(error))
                }
            }
        }

        let port = try await listener.start()
        defer { listener.stop() }

        let client = try await TLSClient.connect(
            host: "127.0.0.1",
            port: port,
            identity: clientTLS,
            verification: .pairing(expectedFingerprint: hostIdentity.fingerprint)
        )
        defer { client.close() }

        try await client.sendChannel(.bulkFile)
        let ack = try await service.sendFile(
            at: source,
            transferId: transferId,
            fileId: fileId,
            transferToken: token.token,
            sha256: sourceHash,
            over: client
        )
        #expect(ack.ok)
        #expect(ack.sha256 == sourceHash)

        let received = try await gate.wait(timeout: 30)
        #expect(received.sha256 == sourceHash)
        #expect(received.size == Int64(contents.count))
        #expect(received.url.lastPathComponent == "My File (1).txt")
        #expect(received.url.deletingLastPathComponent().path == destination.path)
        #expect(try Data(contentsOf: received.url) == contents)

        let leftovers = try FileManager.default.contentsOfDirectory(atPath: destination.path)
            .filter { $0.hasSuffix(".part") }
        #expect(leftovers.isEmpty)
    }

    @Test("A second file is still accepted when the first took longer than a token lifetime")
    func bulkSecondFileAfterSlowFirstFile() async throws {
        let hostIdentity = try DeviceIdentity()
        let clientIdentity = try DeviceIdentity()
        let hostTLS = try hostIdentity.tlsIdentity()
        let clientTLS = try clientIdentity.tlsIdentity()

        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-two-files-\(UUID().uuidString)")
        let destination = root.appendingPathComponent("received")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let contents = ["slow.bin": Data(repeating: 0xA5, count: 200_000), "next.bin": Data("next".utf8)]
        let files = ["slow.bin", "next.bin"].map { name in
            OfferedFile(
                fileId: UUID(),
                name: name,
                size: Int64(contents[name]!.count),
                sha256: SHA256Hash.hex(contents[name]!)
            )
        }
        for (name, data) in contents {
            try data.write(to: root.appendingPathComponent(name))
        }

        let clock = ManualClock()
        let service = FileTransferService(
            destinationDirectory: destination,
            tokenStore: TransferTokenStore(clock: { clock.now }),
            chunkSize: 64 * 1024
        )
        let transferId = UUID()
        service.registerOffer(FileOfferPayload(transferId: transferId, files: files))
        let issuedAt = clock.now
        let tokens = files.map { service.tokenStore.issue(transferId: transferId, fileId: $0.fileId) }

        let listener = try TLSListener(
            port: 0,
            identity: hostTLS,
            verification: .pairing(expectedFingerprint: clientIdentity.fingerprint),
            requiredLocalEndpoint: .hostPort(host: "127.0.0.1", port: .any)
        ) { connection in
            Task {
                defer { connection.close() }
                _ = try? await connection.receiveChannel()
                // The first file needs at least four 64 KiB chunks, so it takes 80 s or more.
                _ = try? await service.receiveFile(
                    from: connection,
                    onProgress: { _ in clock.advance(by: 20) }
                )
            }
        }
        let port = try await listener.start()
        defer { listener.stop() }

        for (file, token) in zip(files, tokens) {
            if file.name == "next.bin" {
                #expect(clock.now.timeIntervalSince(issuedAt) > 60)
            }
            let client = try await TLSClient.connect(
                host: "127.0.0.1",
                port: port,
                identity: clientTLS,
                verification: .pairing(expectedFingerprint: hostIdentity.fingerprint)
            )
            defer { client.close() }
            try await client.sendChannel(.bulkFile)
            let ack = try await service.sendFile(
                at: root.appendingPathComponent(file.name),
                transferId: transferId,
                fileId: file.fileId,
                transferToken: token.token,
                sha256: file.sha256,
                over: client
            )
            #expect(ack.ok)
            let received = try Data(contentsOf: destination.appendingPathComponent(file.name))
            #expect(received == contents[file.name])
        }
    }

    @Test("Bulk transfer with a mismatched hash deletes the partial file")
    func bulkHashMismatch() async throws {
        let hostIdentity = try DeviceIdentity()
        let clientIdentity = try DeviceIdentity()
        let hostTLS = try hostIdentity.tlsIdentity()
        let clientTLS = try clientIdentity.tlsIdentity()

        let destination = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-bulk-bad-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: destination) }

        let source = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-source-bad-\(UUID().uuidString).bin")
        let contents = Data("hash mismatch contents".utf8)
        try contents.write(to: source)
        defer { try? FileManager.default.removeItem(at: source) }

        let transferId = UUID()
        let fileId = UUID()
        let offered = OfferedFile(
            fileId: fileId,
            name: "bad.bin",
            size: Int64(contents.count),
            sha256: SHA256Hash.hex(contents)
        )
        let service = FileTransferService(destinationDirectory: destination)
        service.registerOffer(FileOfferPayload(transferId: transferId, files: [offered]))
        let token = service.tokenStore.issue(transferId: transferId, fileId: fileId)

        let gate = AsyncGate<ReceivedFile>()
        let listener = try TLSListener(
            port: 0,
            identity: hostTLS,
            verification: .pairing(expectedFingerprint: clientIdentity.fingerprint),
            requiredLocalEndpoint: .hostPort(host: "127.0.0.1", port: .any)
        ) { connection in
            Task {
                defer { connection.close() }
                do {
                    _ = try await connection.receiveChannel()
                    let received = try await service.receiveFile(from: connection)
                    gate.resolve(.success(received))
                } catch {
                    gate.resolve(.failure(error))
                }
            }
        }

        let port = try await listener.start()
        defer { listener.stop() }

        let client = try await TLSClient.connect(
            host: "127.0.0.1",
            port: port,
            identity: clientTLS,
            verification: .pairing(expectedFingerprint: hostIdentity.fingerprint)
        )
        defer { client.close() }

        try await client.sendChannel(.bulkFile)
        do {
            _ = try await service.sendFile(
                at: source,
                transferId: transferId,
                fileId: fileId,
                transferToken: token.token,
                sha256: String(repeating: "00", count: 32),
                over: client
            )
            Issue.record("expected the sender to observe the rejection")
        } catch {
            // Expected: the peer ack reports the hash mismatch.
        }

        // The receiver rejects the header hash against the offer and writes nothing.
        do {
            _ = try await gate.wait(timeout: 30)
            Issue.record("expected the receiver to fail")
        } catch {
            #expect(error is FileTransferError)
        }
        let files = try FileManager.default.contentsOfDirectory(atPath: destination.path)
        #expect(files.isEmpty, "partial files must be deleted, found \(files)")
    }

    @Test("Bulk transfer reports cumulative progress and revokeTransfer clears only target tokens")
    func bulkProgressAndRevokeTransfer() async throws {
        let store = TransferTokenStore()
        let cancelledTransfer = UUID()
        let otherTransfer = UUID()
        let fileA = UUID()
        let fileB = UUID()
        let fileOther = UUID()

        let tokenA = store.issue(transferId: cancelledTransfer, fileId: fileA)
        let tokenB = store.issue(transferId: cancelledTransfer, fileId: fileB)
        let tokenOther = store.issue(transferId: otherTransfer, fileId: fileOther)

        store.revokeTransfer(cancelledTransfer)
        #expect(!store.consume(transferId: cancelledTransfer, fileId: fileA, token: tokenA.token))
        #expect(!store.consume(transferId: cancelledTransfer, fileId: fileB, token: tokenB.token))
        #expect(store.consume(transferId: otherTransfer, fileId: fileOther, token: tokenOther.token))

        let hostIdentity = try DeviceIdentity()
        let clientIdentity = try DeviceIdentity()
        let hostTLS = try hostIdentity.tlsIdentity()
        let clientTLS = try clientIdentity.tlsIdentity()

        let destination = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-progress-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: destination) }

        let source = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-progress-src-\(UUID().uuidString).bin")
        let contents = Data((0..<200_000).map { UInt8($0 % 253) })
        try contents.write(to: source)
        defer { try? FileManager.default.removeItem(at: source) }
        let sourceHash = SHA256Hash.hex(contents)

        let transferId = UUID()
        let fileId = UUID()
        let offered = OfferedFile(
            fileId: fileId,
            name: "progress.bin",
            size: Int64(contents.count),
            sha256: sourceHash
        )
        let service = FileTransferService(destinationDirectory: destination)
        service.registerOffer(FileOfferPayload(transferId: transferId, files: [offered]))
        let token = service.tokenStore.issue(transferId: transferId, fileId: fileId)

        let progressLock = NSLock()
        nonisolated(unsafe) var sentProgress: [Int64] = []
        nonisolated(unsafe) var receivedProgress: [Int64] = []

        let gate = AsyncGate<ReceivedFile>()
        let listener = try TLSListener(
            port: 0,
            identity: hostTLS,
            verification: .pairing(expectedFingerprint: clientIdentity.fingerprint),
            requiredLocalEndpoint: .hostPort(host: "127.0.0.1", port: .any)
        ) { connection in
            Task {
                defer { connection.close() }
                do {
                    _ = try await connection.receiveChannel()
                    let received = try await service.receiveFile(
                        from: connection,
                        onProgress: { bytes in
                            progressLock.withLock {
                                receivedProgress.append(bytes)
                            }
                        }
                    )
                    gate.resolve(.success(received))
                } catch {
                    gate.resolve(.failure(error))
                }
            }
        }

        let port = try await listener.start()
        defer { listener.stop() }

        let client = try await TLSClient.connect(
            host: "127.0.0.1",
            port: port,
            identity: clientTLS,
            verification: .pairing(expectedFingerprint: hostIdentity.fingerprint)
        )
        defer { client.close() }

        try await client.sendChannel(.bulkFile)
        _ = try await service.sendFile(
            at: source,
            transferId: transferId,
            fileId: fileId,
            transferToken: token.token,
            sha256: sourceHash,
            over: client,
            onProgress: { bytes in
                progressLock.withLock {
                    sentProgress.append(bytes)
                }
            }
        )
        _ = try await gate.wait(timeout: 30)

        let (finalSent, finalReceived) = progressLock.withLock {
            (sentProgress, receivedProgress)
        }

        #expect(!finalSent.isEmpty)
        #expect(finalSent.last == Int64(contents.count))
        #expect(zip(finalSent, finalSent.dropFirst()).allSatisfy { $0 <= $1 })

        #expect(!finalReceived.isEmpty)
        #expect(finalReceived.last == Int64(contents.count))
        #expect(zip(finalReceived, finalReceived.dropFirst()).allSatisfy { $0 <= $1 })
    }

    @Test("receiveEnvelope skips envelopes with an unknown type")
    func receiveEnvelopeSkipsUnknownType() async throws {
        let hostIdentity = try DeviceIdentity()
        let clientIdentity = try DeviceIdentity()
        let hostTLS = try hostIdentity.tlsIdentity()
        let clientTLS = try clientIdentity.tlsIdentity()

        let gate = AsyncGate<ControlEnvelope>()
        let listener = try TLSListener(
            port: 0,
            identity: hostTLS,
            verification: .pairing(expectedFingerprint: clientIdentity.fingerprint),
            requiredLocalEndpoint: .hostPort(host: "127.0.0.1", port: .any)
        ) { connection in
            Task {
                defer { connection.close() }
                do {
                    _ = try await connection.receiveChannel()
                    let envelope = try await connection.receiveEnvelope(timeout: 10)
                    gate.resolve(.success(envelope))
                } catch {
                    gate.resolve(.failure(error))
                }
            }
        }

        let port = try await listener.start()
        defer { listener.stop() }

        let client = try await TLSClient.connect(
            host: "127.0.0.1",
            port: port,
            identity: clientTLS,
            verification: .pairing(expectedFingerprint: hostIdentity.fingerprint)
        )
        defer { client.close() }

        try await client.sendChannel(.control)
        let unknown = "{\"v\":1,\"id\":\"00000000-0000-4000-8000-000000000099\",\"ts\":1797465600099,\"type\":\"future_packet\",\"payload\":{}}"
        try await client.sendControl(Data(unknown.utf8))
        try await client.send(ControlEnvelope(payload: .ping(PingPayload(nonce: "after-unknown"))))

        let received = try await gate.wait(timeout: 10)
        guard case let .ping(ping) = received.payload else {
            Issue.record("expected ping after unknown type, got \(received.payload)")
            return
        }
        #expect(ping.nonce == "after-unknown")
    }

    @Test("RelayFileReceiver abort deletes partial temp file and unregisters offer")
    func relayAbortDeletesPartial() throws {
        let destination = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-relay-abort-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: destination) }

        let transferId = UUID()
        let fileId = UUID()
        let payload = Data(repeating: 0xAB, count: 128)
        let offer = FileOfferPayload(
            transferId: transferId,
            files: [OfferedFile(
                fileId: fileId,
                name: "aborted.bin",
                size: 256,
                sha256: SHA256Hash.hex(payload + payload)
            )]
        )
        let receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        let chunk = try RelayFileChunk(
            transferId: transferId,
            fileId: fileId,
            offset: 0,
            isLastChunk: false,
            data: payload
        )
        _ = try receiver.ingest(chunk, destinationDirectory: destination)

        let beforeAbort = try FileManager.default.contentsOfDirectory(atPath: destination.path)
            .filter { $0.hasSuffix(".part") }
        #expect(beforeAbort.count == 1)

        receiver.abort(transferId: transferId)

        let afterAbort = try FileManager.default.contentsOfDirectory(atPath: destination.path)
            .filter { $0.hasSuffix(".part") }
        #expect(afterAbort.isEmpty)

        #expect(throws: RelayFileReceiverError.unknownFile(fileId)) {
            _ = try receiver.ingest(
                try RelayFileChunk(
                    transferId: transferId,
                    fileId: fileId,
                    offset: UInt64(payload.count),
                    isLastChunk: true,
                    data: payload
                ),
                destinationDirectory: destination
            )
        }
    }
}
