import Foundation
import Testing
@testable import AirBridgeCore

@Suite("Resumable transfers")
struct ResumableTransferTests {
    private func makeDirectory(prefix: String = "airbridge-resume") throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("\(prefix)-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    @Test("AcceptedFile resumeOffset round-trips and omits nil or zero")
    func acceptedFileResumeOffset() throws {
        let fileId = UUID()
        let token = String(repeating: "ab", count: 16)

        let withoutOffset = AcceptedFile(fileId: fileId, transferToken: token)
        let encodedNil = try CanonicalJSON.string(withoutOffset)
        #expect(!encodedNil.contains("resumeOffset"))
        #expect(try JSONDecoder().decode(AcceptedFile.self, from: Data(encodedNil.utf8)) == withoutOffset)

        let zeroOffset = AcceptedFile(fileId: fileId, transferToken: token, resumeOffset: 0)
        let encodedZero = try CanonicalJSON.string(zeroOffset)
        #expect(!encodedZero.contains("resumeOffset"))
        let decodedZero = try JSONDecoder().decode(
            AcceptedFile.self,
            from: Data("{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"resumeOffset\":0,\"transferToken\":\"\(token)\"}".utf8)
        )
        #expect(decodedZero.resumeOffset == nil)

        let withOffset = AcceptedFile(fileId: fileId, transferToken: token, resumeOffset: 65_536)
        let encodedOffset = try CanonicalJSON.string(withOffset)
        #expect(encodedOffset.contains("\"resumeOffset\":65536"))
        #expect(try JSONDecoder().decode(AcceptedFile.self, from: Data(encodedOffset.utf8)) == withOffset)

        let nullJSON = "{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"resumeOffset\":null,\"transferToken\":\"\(token)\"}"
        #expect(throws: (any Error).self) {
            _ = try JSONDecoder().decode(AcceptedFile.self, from: Data(nullJSON.utf8))
        }

        let negativeJSON = "{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"resumeOffset\":-1,\"transferToken\":\"\(token)\"}"
        #expect(throws: (any Error).self) {
            _ = try JSONDecoder().decode(AcceptedFile.self, from: Data(negativeJSON.utf8))
        }

        let tooLargeJSON = "{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"resumeOffset\":\(ProtocolLimits.maxSafeInteger + 1),\"transferToken\":\"\(token)\"}"
        #expect(throws: (any Error).self) {
            _ = try JSONDecoder().decode(AcceptedFile.self, from: Data(tooLargeJSON.utf8))
        }
    }

    @Test("BulkFileHeader resumeOffset round-trips and omits nil or zero")
    func bulkFileHeaderResumeOffset() throws {
        let transferId = UUID()
        let fileId = UUID()
        let token = String(repeating: "cd", count: 16)
        let sha = String(repeating: "ef", count: 32)

        let base = BulkFileHeader(
            transferId: transferId,
            fileId: fileId,
            transferToken: token,
            size: 1024,
            sha256: sha
        )
        let encodedBase = try CanonicalJSON.string(base)
        #expect(!encodedBase.contains("resumeOffset"))
        #expect(try JSONDecoder().decode(BulkFileHeader.self, from: Data(encodedBase.utf8)) == base)

        let zero = BulkFileHeader(
            transferId: transferId,
            fileId: fileId,
            transferToken: token,
            size: 1024,
            sha256: sha,
            resumeOffset: 0
        )
        #expect(!(try CanonicalJSON.string(zero)).contains("resumeOffset"))

        let resumed = BulkFileHeader(
            transferId: transferId,
            fileId: fileId,
            transferToken: token,
            size: 1024,
            sha256: sha,
            resumeOffset: 512
        )
        let encodedResumed = try CanonicalJSON.string(resumed)
        #expect(encodedResumed.contains("\"resumeOffset\":512"))
        #expect(try JSONDecoder().decode(BulkFileHeader.self, from: Data(encodedResumed.utf8)) == resumed)

        let nullJSON = "{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"resumeOffset\":null,\"sha256\":\"\(sha)\",\"size\":1024,\"transferId\":\"\(transferId.uuidString.lowercased())\",\"transferToken\":\"\(token)\"}"
        #expect(throws: (any Error).self) {
            _ = try JSONDecoder().decode(BulkFileHeader.self, from: Data(nullJSON.utf8))
        }

        let negativeJSON = "{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"resumeOffset\":-5,\"sha256\":\"\(sha)\",\"size\":1024,\"transferId\":\"\(transferId.uuidString.lowercased())\",\"transferToken\":\"\(token)\"}"
        #expect(throws: (any Error).self) {
            _ = try JSONDecoder().decode(BulkFileHeader.self, from: Data(negativeJSON.utf8))
        }
    }

    @Test("LAN FileTransferService preserves partial on EOF and resumes to full SHA-256")
    func lanInterruptAndResume() async throws {
        let hostIdentity = try DeviceIdentity()
        let clientIdentity = try DeviceIdentity()
        let hostTLS = try hostIdentity.tlsIdentity()
        let clientTLS = try clientIdentity.tlsIdentity()

        let destination = try makeDirectory(prefix: "airbridge-lan-resume")
        defer { try? FileManager.default.removeItem(at: destination) }

        let fullData = Data((0..<(256 * 1024)).map { UInt8(($0 * 31) & 0xff) })
        let fullHash = SHA256Hash.hex(fullData)
        let firstHalfCount = 100 * 1024

        let sourceURL = destination.appendingPathComponent("source.bin")
        try fullData.write(to: sourceURL)

        let transferId = UUID()
        let fileId = UUID()
        let offered = OfferedFile(
            fileId: fileId,
            name: "resumed.bin",
            size: Int64(fullData.count),
            sha256: fullHash
        )
        let service = FileTransferService(destinationDirectory: destination)
        service.registerOffer(FileOfferPayload(transferId: transferId, files: [offered]))
        let firstToken = service.tokenStore.issue(transferId: transferId, fileId: fileId)

        let firstGate = AsyncGate<Void>()
        let secondGate = AsyncGate<ReceivedFile>()
        let attemptCounter = AttemptBox()

        let listener = try TLSListener(
            port: 0,
            identity: hostTLS,
            verification: .pairing(expectedFingerprint: clientIdentity.fingerprint),
            requiredLocalEndpoint: .hostPort(host: "127.0.0.1", port: .any)
        ) { connection in
            let attempt = attemptCounter.next()
            Task {
                defer { connection.close() }
                do {
                    _ = try await connection.receiveChannel()
                    if attempt == 1 {
                        _ = try await service.receiveFile(
                            from: connection,
                            preservePartialOnInterrupt: true
                        )
                        firstGate.resolve(.failure(FileTransferError.ioFailure("expected interruption")))
                    } else {
                        let received = try await service.receiveFile(
                            from: connection,
                            preservePartialOnInterrupt: true
                        )
                        secondGate.resolve(.success(received))
                    }
                } catch {
                    if attempt == 1 {
                        firstGate.resolve(.success(()))
                    } else {
                        secondGate.resolve(.failure(error))
                    }
                }
            }
        }

        let port = try await listener.start()
        defer { listener.stop() }

        // Attempt 1: send header + first half, then close connection abruptly.
        let client1 = try await TLSClient.connect(
            host: "127.0.0.1",
            port: port,
            identity: clientTLS,
            verification: .pairing(expectedFingerprint: hostIdentity.fingerprint)
        )
        try await client1.sendChannel(.bulkFile)
        let header1 = BulkFileHeader(
            transferId: transferId,
            fileId: fileId,
            transferToken: firstToken.token,
            size: Int64(fullData.count),
            sha256: fullHash
        )
        let header1Data = try CanonicalJSON.encode(header1)
        try await client1.send(FrameCodec.encodeLengthPrefix(header1Data.count) + header1Data)
        try await client1.send(fullData.prefix(firstHalfCount))
        // Wait briefly so bytes flush before closing socket.
        try await Task.sleep(for: .milliseconds(100))
        client1.close()

        try await firstGate.wait(timeout: 10)

        let offset = service.partialOffset(
            transferId: transferId,
            fileId: fileId,
            expectedSize: Int64(fullData.count)
        )
        #expect(offset == Int64(firstHalfCount))

        // Attempt 2: resume from partialOffset.
        let secondToken = service.tokenStore.issue(transferId: transferId, fileId: fileId)
        let client2 = try await TLSClient.connect(
            host: "127.0.0.1",
            port: port,
            identity: clientTLS,
            verification: .pairing(expectedFingerprint: hostIdentity.fingerprint)
        )
        defer { client2.close() }
        try await client2.sendChannel(.bulkFile)

        let progressBox = ProgressBox()
        let ack = try await service.sendFile(
            at: sourceURL,
            transferId: transferId,
            fileId: fileId,
            transferToken: secondToken.token,
            sha256: fullHash,
            resumeOffset: offset,
            over: client2,
            onProgress: { value in progressBox.set(value) }
        )
        #expect(ack.ok)
        #expect(ack.sha256 == fullHash)
        #expect(progressBox.get() == Int64(fullData.count))

        let received = try await secondGate.wait(timeout: 10)
        #expect(received.size == Int64(fullData.count))
        #expect(received.sha256 == fullHash)
        #expect(try Data(contentsOf: received.url) == fullData)
        #expect(service.partialOffset(transferId: transferId, fileId: fileId, expectedSize: Int64(fullData.count)) == 0)
    }

    @Test("LAN FileTransferService deletes partial on hash mismatch even when preservePartialOnInterrupt is true")
    func lanHashMismatchDeletesPartialEvenWithPreserve() async throws {
        let hostIdentity = try DeviceIdentity()
        let clientIdentity = try DeviceIdentity()
        let hostTLS = try hostIdentity.tlsIdentity()
        let clientTLS = try clientIdentity.tlsIdentity()

        let destination = try makeDirectory(prefix: "airbridge-lan-badhash")
        defer { try? FileManager.default.removeItem(at: destination) }

        let expectedData = Data(repeating: 0xAA, count: 4096)
        let corruptedData = Data(repeating: 0xBB, count: 4096)
        let expectedHash = SHA256Hash.hex(expectedData)

        let transferId = UUID()
        let fileId = UUID()
        let offered = OfferedFile(
            fileId: fileId,
            name: "corrupt.bin",
            size: Int64(expectedData.count),
            sha256: expectedHash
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
                    let received = try await service.receiveFile(
                        from: connection,
                        preservePartialOnInterrupt: true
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

        // Send valid header hash matching offer, but corrupted raw bytes.
        let header = BulkFileHeader(
            transferId: transferId,
            fileId: fileId,
            transferToken: token.token,
            size: Int64(expectedData.count),
            sha256: expectedHash
        )
        let headerData = try CanonicalJSON.encode(header)
        try await client.send(FrameCodec.encodeLengthPrefix(headerData.count) + headerData)
        try await client.send(corruptedData)

        do {
            _ = try await gate.wait(timeout: 10)
            Issue.record("expected hashMismatch")
        } catch let error as FileTransferError {
            if case .hashMismatch = error {
                // expected
            } else {
                Issue.record("expected hashMismatch, got \(error)")
            }
        }

        let leftovers = try FileManager.default.contentsOfDirectory(atPath: destination.path)
            .filter { $0.hasSuffix(".part") }
        #expect(leftovers.isEmpty)
    }

    @Test("RelayFileReceiver suspends, reports partialOffset, and resumes from offset")
    func relaySuspendAndResume() throws {
        let directory = try makeDirectory(prefix: "airbridge-relay-resume")
        defer { try? FileManager.default.removeItem(at: directory) }

        let contents = Data((0..<(RelayFileChunk.maxChunkBytes + 50_000)).map { UInt8(($0 * 17) & 0xff) })
        let hash = SHA256Hash.hex(contents)
        let transferId = UUID()
        let fileId = UUID()
        let offer = FileOfferPayload(
            transferId: transferId,
            files: [OfferedFile(fileId: fileId, name: "video.mp4", size: Int64(contents.count), sha256: hash)]
        )

        let firstSize = RelayFileChunk.maxChunkBytes
        let firstChunk = try RelayFileChunk(
            transferId: transferId,
            fileId: fileId,
            offset: 0,
            isLastChunk: false,
            data: contents.prefix(firstSize)
        )
        let receiver1 = RelayFileReceiver()
        receiver1.registerOffer(offer)
        #expect(try receiver1.ingest(firstChunk, destinationDirectory: directory) == nil)
        receiver1.suspend(transferId: transferId)

        let partURL = RelayFileReceiver.partialURL(
            transferId: transferId,
            fileId: fileId,
            in: directory
        )
        #expect(FileManager.default.fileExists(atPath: partURL.path))

        // Simulate reconnect with a brand-new RelayFileReceiver instance.
        let receiver2 = RelayFileReceiver()
        receiver2.registerOffer(offer)
        let offset = receiver2.partialOffset(
            transferId: transferId,
            fileId: fileId,
            expectedSize: Int64(contents.count),
            in: directory
        )
        #expect(offset == Int64(firstSize))

        let remainingChunk = try RelayFileChunk(
            transferId: transferId,
            fileId: fileId,
            offset: UInt64(offset),
            isLastChunk: true,
            data: contents.suffix(contents.count - Int(offset))
        )
        let completed = try #require(
            try receiver2.ingest(remainingChunk, destinationDirectory: directory)
        )
        #expect(completed.size == Int64(contents.count))
        #expect(completed.sha256 == hash)
        #expect(try Data(contentsOf: completed.url) == contents)
        #expect(!FileManager.default.fileExists(atPath: partURL.path))
    }

    @Test("RelayFileReceiver abort deletes suspended partial and pruneStalePartials removes old files")
    func abortSuspendedAndPruneStale() throws {
        let directory = try makeDirectory(prefix: "airbridge-prune")
        defer { try? FileManager.default.removeItem(at: directory) }

        let transferId = UUID()
        let fileId = UUID()
        let payload = Data(repeating: 0x55, count: 512)
        let offer = FileOfferPayload(
            transferId: transferId,
            files: [OfferedFile(fileId: fileId, name: "doc.bin", size: 1024, sha256: SHA256Hash.hex(payload + payload))]
        )
        let receiver = RelayFileReceiver()
        receiver.registerOffer(offer)
        _ = try receiver.ingest(
            try RelayFileChunk(transferId: transferId, fileId: fileId, offset: 0, isLastChunk: false, data: payload),
            destinationDirectory: directory
        )
        receiver.suspendAll()

        let partURL = RelayFileReceiver.partialURL(transferId: transferId, fileId: fileId, in: directory)
        #expect(FileManager.default.fileExists(atPath: partURL.path))

        receiver.abort(transferId: transferId)
        #expect(!FileManager.default.fileExists(atPath: partURL.path))

        // Test pruneStalePartials.
        let staleURL = RelayFileReceiver.partialURL(transferId: UUID(), fileId: UUID(), in: directory)
        let freshURL = RelayFileReceiver.partialURL(transferId: UUID(), fileId: UUID(), in: directory)
        try Data("stale".utf8).write(to: staleURL)
        try Data("fresh".utf8).write(to: freshURL)
        try FileManager.default.setAttributes(
            [.modificationDate: Date().addingTimeInterval(-1000)],
            ofItemAtPath: staleURL.path
        )

        RelayFileReceiver.pruneStalePartials(in: directory, maxAge: 900)
        #expect(!FileManager.default.fileExists(atPath: staleURL.path))
        #expect(FileManager.default.fileExists(atPath: freshURL.path))
    }
}

private final class AttemptBox: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0

    func next() -> Int {
        lock.lock()
        defer { lock.unlock() }
        count += 1
        return count
    }
}

private final class ProgressBox: @unchecked Sendable {
    private let lock = NSLock()
    private var latest: Int64 = 0

    func set(_ value: Int64) {
        lock.lock()
        latest = value
        lock.unlock()
    }

    func get() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        return latest
    }
}
