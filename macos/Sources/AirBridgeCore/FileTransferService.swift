import CryptoKit
import Foundation

// MARK: - Bulk header / ack

/// JSON header that precedes the raw bytes on the 0x02 channel (PROTOCOL §3.4).
public struct BulkFileHeader: Equatable, Sendable {
    public var transferId: UUID
    public var fileId: UUID
    public var transferToken: String
    public var size: Int64
    public var sha256: String
    public var resumeOffset: Int64?

    public init(
        transferId: UUID,
        fileId: UUID,
        transferToken: String,
        size: Int64,
        sha256: String,
        resumeOffset: Int64? = nil
    ) {
        self.transferId = transferId
        self.fileId = fileId
        self.transferToken = transferToken
        self.size = size
        self.sha256 = sha256
        self.resumeOffset = resumeOffset
    }
}

extension BulkFileHeader: Codable {
    private enum CodingKeys: String, CodingKey {
        case transferId, fileId, transferToken, size, sha256, resumeOffset
    }

    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: ["transferId", "fileId", "transferToken", "size", "sha256", "resumeOffset"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        transferId = try container.decodeCanonicalUUID(forKey: .transferId)
        fileId = try container.decodeCanonicalUUID(forKey: .fileId)
        transferToken = try container.decode(String.self, forKey: .transferToken)
        size = try container.decode(Int64.self, forKey: .size)
        sha256 = try container.decode(String.self, forKey: .sha256)
        try ProtocolValidation.requireHex(transferToken, count: 32, field: "transferToken")
        try ProtocolValidation.requireHex(sha256, count: 64, field: "sha256")
        guard (0...ProtocolLimits.maxSafeInteger).contains(size) else {
            throw ProtocolError.invalidField("size")
        }
        if container.contains(.resumeOffset) {
            if try container.decodeNil(forKey: .resumeOffset) {
                throw ProtocolError.invalidField("resumeOffset")
            }
            let offset = try container.decode(Int64.self, forKey: .resumeOffset)
            guard (0...ProtocolLimits.maxSafeInteger).contains(offset) else {
                throw ProtocolError.invalidField("resumeOffset")
            }
            resumeOffset = offset > 0 ? offset : nil
        } else {
            resumeOffset = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(transferId, forKey: .transferId)
        try container.encodeCanonicalUUID(fileId, forKey: .fileId)
        try container.encode(transferToken, forKey: .transferToken)
        try container.encode(size, forKey: .size)
        try container.encode(sha256, forKey: .sha256)
        if let resumeOffset, resumeOffset > 0 {
            try container.encode(resumeOffset, forKey: .resumeOffset)
        }
    }
}

/// JSON acknowledgement sent by the receiver after the raw bytes.
public struct BulkAck: Equatable, Sendable {
    public var ok: Bool
    public var sha256: String?
    public var error: String?

    public init(ok: Bool, sha256: String? = nil, error: String? = nil) {
        self.ok = ok
        self.sha256 = sha256
        self.error = error
    }

    public static func success(sha256: String) -> BulkAck {
        BulkAck(ok: true, sha256: sha256, error: nil)
    }

    public static func failure(_ code: BulkTransferErrorCode) -> BulkAck {
        BulkAck(ok: false, sha256: nil, error: code.rawValue)
    }
}

extension BulkAck: Codable {
    private enum CodingKeys: String, CodingKey {
        case ok, sha256, error
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["ok", "sha256", "error"])
        ok = try container.decode(Bool.self, forKey: .ok)
        sha256 = try container.decodeIfPresent(String.self, forKey: .sha256)
        error = try container.decodeIfPresent(String.self, forKey: .error)
        if let sha256 {
            try ProtocolValidation.requireHex(sha256, count: 64, field: "sha256")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(ok, forKey: .ok)
        if let sha256 {
            try container.encode(sha256, forKey: .sha256)
        } else {
            try container.encodeNil(forKey: .sha256)
        }
        if let error {
            try container.encode(error, forKey: .error)
        } else {
            try container.encodeNil(forKey: .error)
        }
    }
}

// MARK: - Errors

public enum BulkTransferErrorCode: String, Codable, Equatable, Sendable {
    case badToken = "bad_token"
    case sizeMismatch = "size_mismatch"
    case hashMismatch = "hash_mismatch"
    case ioError = "io_error"
    case timeout
}

public enum FileTransferError: Error, Equatable, Sendable {
    case invalidHeaderLength(Int)
    case invalidAckLength(Int)
    case unknownTransfer(UUID)
    case unknownFile(UUID)
    case badToken
    case expiredToken
    case sizeMismatch(expected: Int64, actual: Int64)
    case hashMismatch(expected: String, actual: String)
    case ioFailure(String)
    case peerRejected(String?)
    case noSpace
}

extension FileTransferError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .invalidHeaderLength(let length): return "invalid bulk header length \(length)"
        case .invalidAckLength(let length): return "invalid bulk ack length \(length)"
        case .unknownTransfer(let id): return "unknown transfer \(id)"
        case .unknownFile(let id): return "unknown file \(id)"
        case .badToken: return "bad transfer token"
        case .expiredToken: return "expired transfer token"
        case .sizeMismatch(let expected, let actual): return "size mismatch \(expected) != \(actual)"
        case .hashMismatch(let expected, let actual): return "hash mismatch \(expected) != \(actual)"
        case .ioFailure(let message): return "I/O failure: \(message)"
        case .peerRejected(let error): return "peer rejected transfer: \(error ?? "unknown")"
        case .noSpace: return "not enough space"
        }
    }

    public var errorCode: BulkTransferErrorCode {
        switch self {
        case .badToken, .unknownTransfer, .unknownFile: return .badToken
        case .expiredToken: return .badToken
        case .sizeMismatch: return .sizeMismatch
        case .hashMismatch: return .hashMismatch
        case .ioFailure, .noSpace: return .ioError
        case .peerRejected: return .ioError
        case .invalidHeaderLength, .invalidAckLength: return .ioError
        }
    }
}

// MARK: - Transfer tokens

public struct TransferToken: Equatable, Sendable {
    public var transferId: UUID
    public var fileId: UUID
    public var token: String
    public var issuedAt: Date
    public var lifetime: TimeInterval

    public init(
        transferId: UUID,
        fileId: UUID,
        token: String = SecureRandom.hexToken(),
        issuedAt: Date,
        lifetime: TimeInterval = 60
    ) {
        self.transferId = transferId
        self.fileId = fileId
        self.token = token
        self.issuedAt = issuedAt
        self.lifetime = lifetime
    }

    /// The lifetime runs from the later of `issuedAt` and the last activity on the transfer.
    public func isExpired(now: Date, lastActivity: Date = .distantPast) -> Bool {
        now.timeIntervalSince(max(issuedAt, lastActivity)) >= lifetime
    }
}

/// Single-use transfer tokens bound to one `(transferId, fileId)` pair.
///
/// `file_accept` issues every file's token at once, but only a few files arrive at a time, so
/// activity on a transfer keeps its remaining tokens alive (PROTOCOL §7).
public final class TransferTokenStore: @unchecked Sendable {
    private struct PendingTransfer {
        var tokens: [UUID: TransferToken] = [:]
        var lastActivity: Date = .distantPast
    }

    private let lock = NSLock()
    private var transfers: [UUID: PendingTransfer] = [:]
    private let clock: @Sendable () -> Date

    public init(clock: @escaping @Sendable () -> Date = { Date() }) {
        self.clock = clock
    }

    @discardableResult
    public func issue(
        transferId: UUID,
        fileId: UUID,
        token: String = SecureRandom.hexToken(),
        lifetime: TimeInterval = 60
    ) -> TransferToken {
        let value = TransferToken(
            transferId: transferId,
            fileId: fileId,
            token: token,
            issuedAt: clock(),
            lifetime: lifetime
        )
        lock.lock()
        transfers[transferId, default: PendingTransfer()].tokens[fileId] = value
        lock.unlock()
        return value
    }

    /// Restarts the lifetime of the transfer's remaining tokens. Called for every received chunk.
    public func markActive(transferId: UUID) {
        lock.lock()
        transfers[transferId]?.lastActivity = clock()
        lock.unlock()
    }

    /// Validates and consumes. Returns `false` for a wrong, reused, or expired token.
    public func consume(transferId: UUID, fileId: UUID, token: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard let transfer = transfers[transferId],
              let stored = transfer.tokens[fileId],
              SecureCompare.equals(stored.token, token)
        else { return false }
        removeToken(transferId: transferId, fileId: fileId)

        let now = clock()
        guard !stored.isExpired(now: now, lastActivity: transfer.lastActivity) else { return false }
        transfers[transferId]?.lastActivity = now
        return true
    }

    public func revoke(transferId: UUID, fileId: UUID) {
        lock.lock()
        removeToken(transferId: transferId, fileId: fileId)
        lock.unlock()
    }

    public func revokeTransfer(_ transferId: UUID) {
        lock.lock()
        transfers.removeValue(forKey: transferId)
        lock.unlock()
    }

    public func removeAll() {
        lock.lock()
        transfers.removeAll()
        lock.unlock()
    }

    /// Call with `lock` held.
    private func removeToken(transferId: UUID, fileId: UUID) {
        transfers[transferId]?.tokens.removeValue(forKey: fileId)
        if transfers[transferId]?.tokens.isEmpty == true {
            transfers.removeValue(forKey: transferId)
        }
    }
}

// MARK: - Received file

public struct ReceivedFile: Equatable, Sendable {
    public var transferId: UUID
    public var fileId: UUID
    public var url: URL
    public var size: Int64
    public var sha256: String
    public var ack: BulkAck
}

// MARK: - Service

/// Sender and receiver sides of the bulk 0x02 channel.
public final class FileTransferService: @unchecked Sendable {
    public let destinationDirectory: URL
    public let tokenStore: TransferTokenStore

    private let lock = NSLock()
    private var offers: [UUID: [UUID: OfferedFile]] = [:]
    private let chunkSize: Int

    public init(
        destinationDirectory: URL,
        tokenStore: TransferTokenStore = TransferTokenStore(),
        chunkSize: Int = 512 * 1024
    ) {
        self.destinationDirectory = destinationDirectory
        self.tokenStore = tokenStore
        self.chunkSize = max(1, chunkSize)
    }

    // MARK: Deterministic partial files

    public func partialURL(transferId: UUID, fileId: UUID) -> URL {
        RelayFileReceiver.partialURL(
            transferId: transferId,
            fileId: fileId,
            in: destinationDirectory
        )
    }

    /// Returns the existing `.part` file size when `0 < size < expectedSize`, else `0`.
    public func partialOffset(transferId: UUID, fileId: UUID, expectedSize: Int64) -> Int64 {
        guard expectedSize > 0 else { return 0 }
        let url = partialURL(transferId: transferId, fileId: fileId)
        return RelayFileReceiver.regularFileSize(at: url).flatMap { size in
            (size > 0 && size < expectedSize) ? size : nil
        } ?? 0
    }

    public func cleanupPartial(transferId: UUID, fileId: UUID) {
        try? FileManager.default.removeItem(at: partialURL(transferId: transferId, fileId: fileId))
    }

    public func pruneStalePartials(maxAge: TimeInterval = 900) {
        RelayFileReceiver.pruneStalePartials(in: destinationDirectory, maxAge: maxAge)
    }

    // MARK: Offers

    public func registerOffer(_ offer: FileOfferPayload) {
        lock.lock()
        defer { lock.unlock() }
        var files = offers[offer.transferId] ?? [:]
        for file in offer.files {
            files[file.fileId] = file
        }
        offers[offer.transferId] = files
    }

    public func unregisterOffer(transferId: UUID) {
        lock.lock()
        offers.removeValue(forKey: transferId)
        lock.unlock()
    }

    public func offeredFile(transferId: UUID, fileId: UUID) -> OfferedFile? {
        lock.lock()
        defer { lock.unlock() }
        return offers[transferId]?[fileId]
    }

    // MARK: Sender

    /// Streams one file over an already-open 0x02 connection and returns the peer ack.
    ///
    /// `sha256` is the hash announced in `file_offer`. It is required because hashing here would
    /// run while the receiver waits for the header, which it does for only 10 seconds.
    public func sendFile(
        at fileURL: URL,
        transferId: UUID,
        fileId: UUID,
        transferToken: String,
        sha256: String,
        resumeOffset: Int64 = 0,
        over connection: TLSConnection,
        headerTimeout: TimeInterval = 10,
        ackTimeout: TimeInterval = 30,
        onProgress: (@Sendable (Int64) -> Void)? = nil
    ) async throws -> BulkAck {
        let attributes = try FileManager.default.attributesOfItem(atPath: fileURL.path)
        let fileSize = (attributes[.size] as? NSNumber)?.int64Value ?? 0
        guard resumeOffset >= 0, resumeOffset <= fileSize else {
            throw FileTransferError.sizeMismatch(expected: fileSize, actual: resumeOffset)
        }

        let header = BulkFileHeader(
            transferId: transferId,
            fileId: fileId,
            transferToken: transferToken,
            size: fileSize,
            sha256: sha256,
            resumeOffset: resumeOffset > 0 ? resumeOffset : nil
        )
        let headerData = try CanonicalJSON.encode(header)
        guard headerData.count <= FrameCodec.maxBulkHeaderSize else {
            throw FileTransferError.invalidHeaderLength(headerData.count)
        }
        try await connection.send(FrameCodec.encodeLengthPrefix(headerData.count) + headerData)

        let handle = try FileHandle(forReadingFrom: fileURL)
        defer { try? handle.close() }
        if resumeOffset > 0 {
            try handle.seek(toOffset: UInt64(resumeOffset))
        }
        var sentThisPass: Int64 = 0
        var remaining = fileSize - resumeOffset
        while remaining > 0 {
            try Task.checkCancellation()
            let chunk = try handle.read(upToCount: Int(min(Int64(chunkSize), remaining))) ?? Data()
            guard !chunk.isEmpty else {
                throw FileTransferError.sizeMismatch(expected: fileSize, actual: resumeOffset + sentThisPass)
            }
            try await connection.send(chunk)
            sentThisPass += Int64(chunk.count)
            remaining -= Int64(chunk.count)
            onProgress?(resumeOffset + sentThisPass)
        }

        let ackLengthData = try await connection.receiveExactly(
            FrameCodec.lengthPrefixSize,
            timeout: ackTimeout
        )
        let ackLength = try FrameCodec.decodeLengthPrefix(ackLengthData)
        try FrameCodec.validateLength(ackLength, maxSize: FrameCodec.maxBulkAckSize)
        let ackData = try await connection.receiveExactly(ackLength, timeout: ackTimeout)
        let ack = try JSONDecoder().decode(BulkAck.self, from: ackData)
        if !ack.ok {
            throw FileTransferError.peerRejected(ack.error)
        }
        return ack
    }

    // MARK: Receiver

    /// Receives one bulk file. The 0x02 channel byte must already have been consumed.
    /// Writes to a temporary file, verifies size and SHA-256, then atomically moves the
    /// sanitized, collision-free destination name into place.
    public func receiveFile(
        from connection: TLSConnection,
        maximumFileSize: Int64 = ProtocolLimits.maxSafeInteger,
        headerTimeout: TimeInterval = 10,
        idleTimeout: TimeInterval = 30,
        ackTimeout: TimeInterval = 30,
        preservePartialOnInterrupt: Bool = false,
        onProgress: (@Sendable (Int64) -> Void)? = nil
    ) async throws -> ReceivedFile {
        let headerLengthData = try await connection.receiveExactly(
            FrameCodec.lengthPrefixSize,
            timeout: headerTimeout
        )
        let headerLength = try FrameCodec.decodeLengthPrefix(headerLengthData)
        guard (1...FrameCodec.maxBulkHeaderSize).contains(headerLength) else {
            throw FileTransferError.invalidHeaderLength(headerLength)
        }
        let headerData = try await connection.receiveExactly(headerLength, timeout: headerTimeout)
        let header = try JSONDecoder().decode(BulkFileHeader.self, from: headerData)

        guard header.size <= maximumFileSize else {
            try await sendAck(.failure(.sizeMismatch), over: connection, timeout: ackTimeout)
            throw FileTransferError.sizeMismatch(expected: maximumFileSize, actual: header.size)
        }

        guard let offered = offeredFile(transferId: header.transferId, fileId: header.fileId) else {
            try await sendAck(.failure(.badToken), over: connection, timeout: ackTimeout)
            throw FileTransferError.unknownFile(header.fileId)
        }
        guard offered.size == header.size else {
            try await sendAck(.failure(.sizeMismatch), over: connection, timeout: ackTimeout)
            throw FileTransferError.sizeMismatch(expected: offered.size, actual: header.size)
        }
        guard offered.sha256 == header.sha256 else {
            try await sendAck(.failure(.hashMismatch), over: connection, timeout: ackTimeout)
            throw FileTransferError.hashMismatch(expected: offered.sha256, actual: header.sha256)
        }
        guard tokenStore.consume(
            transferId: header.transferId,
            fileId: header.fileId,
            token: header.transferToken
        ) else {
            try await sendAck(.failure(.badToken), over: connection, timeout: ackTimeout)
            throw FileTransferError.badToken
        }

        try FileManager.default.createDirectory(
            at: destinationDirectory,
            withIntermediateDirectories: true
        )
        let temporaryURL = partialURL(transferId: header.transferId, fileId: header.fileId)

        var handle: FileHandle
        var hasher: SHA256
        var written: Int64
        if let resumeOffset = header.resumeOffset, resumeOffset > 0 {
            guard resumeOffset < header.size else {
                try await sendAck(.failure(.sizeMismatch), over: connection, timeout: ackTimeout)
                throw FileTransferError.sizeMismatch(expected: header.size, actual: resumeOffset)
            }
            guard let existingSize = RelayFileReceiver.regularFileSize(at: temporaryURL),
                  existingSize == resumeOffset
            else {
                let actual = RelayFileReceiver.regularFileSize(at: temporaryURL) ?? 0
                try await sendAck(.failure(.sizeMismatch), over: connection, timeout: ackTimeout)
                throw FileTransferError.sizeMismatch(expected: resumeOffset, actual: actual)
            }
            do {
                let existingHandle = try FileHandle(forUpdating: temporaryURL)
                do {
                    hasher = try Self.hashPrefix(of: existingHandle, byteCount: resumeOffset)
                    try existingHandle.seekToEnd()
                } catch {
                    try? existingHandle.close()
                    throw error
                }
                handle = existingHandle
                written = resumeOffset
            } catch {
                try await sendAck(.failure(.ioError), over: connection, timeout: ackTimeout)
                throw FileTransferError.ioFailure(error.localizedDescription)
            }
        } else {
            guard FileManager.default.createFile(atPath: temporaryURL.path, contents: nil) else {
                throw FileTransferError.ioFailure("could not create temporary file")
            }
            do {
                handle = try FileHandle(forWritingTo: temporaryURL)
            } catch {
                try? FileManager.default.removeItem(at: temporaryURL)
                throw FileTransferError.ioFailure(error.localizedDescription)
            }
            hasher = SHA256()
            written = 0
        }

        var cleanedUp = false
        defer {
            if !cleanedUp {
                try? FileManager.default.removeItem(at: temporaryURL)
            }
        }

        do {
            while written < header.size {
                try Task.checkCancellation()
                let want = Int(min(Int64(chunkSize), header.size - written))
                let chunk = try await connection.receive(
                    maxLength: want,
                    timeout: idleTimeout
                )
                guard !chunk.isEmpty else {
                    throw FileTransferError.sizeMismatch(expected: header.size, actual: written)
                }
                hasher.update(data: chunk)
                try handle.write(contentsOf: chunk)
                written += Int64(chunk.count)
                tokenStore.markActive(transferId: header.transferId)
                onProgress?(written)
            }
            try handle.close()
        } catch is CancellationError {
            try? handle.close()
            throw CancellationError()
        } catch {
            try? handle.close()
            let isTransientEOF: Bool
            let mapped: FileTransferError
            if let transferError = error as? FileTransferError {
                mapped = transferError
                if case .sizeMismatch = transferError {
                    isTransientEOF = true
                } else {
                    isTransientEOF = false
                }
            } else if error is TLSTransportError {
                mapped = .sizeMismatch(expected: header.size, actual: written)
                isTransientEOF = true
            } else {
                mapped = .ioFailure(error.localizedDescription)
                isTransientEOF = false
            }
            if preservePartialOnInterrupt, isTransientEOF, written > 0 {
                cleanedUp = true
            }
            try? await sendAck(.failure(mapped.errorCode), over: connection, timeout: ackTimeout)
            throw mapped
        }

        let actualHash = SHA256Hash.hex(digest: hasher.finalize())
        guard written == header.size else {
            try await sendAck(.failure(.sizeMismatch), over: connection, timeout: ackTimeout)
            throw FileTransferError.sizeMismatch(expected: header.size, actual: written)
        }
        guard actualHash == header.sha256 else {
            try await sendAck(.failure(.hashMismatch), over: connection, timeout: ackTimeout)
            throw FileTransferError.hashMismatch(expected: header.sha256, actual: actualHash)
        }

        let destination = FilenameSanitizer.availableURL(
            for: FilenameSanitizer.sanitize(offered.name),
            in: destinationDirectory
        )
        do {
            try FileManager.default.moveItem(at: temporaryURL, to: destination)
        } catch {
            try await sendAck(.failure(.ioError), over: connection, timeout: ackTimeout)
            throw FileTransferError.ioFailure(error.localizedDescription)
        }
        cleanedUp = true

        let ack = BulkAck.success(sha256: actualHash)
        try await sendAck(ack, over: connection, timeout: ackTimeout)

        return ReceivedFile(
            transferId: header.transferId,
            fileId: header.fileId,
            url: destination,
            size: written,
            sha256: actualHash,
            ack: ack
        )
    }

    // MARK: Helpers

    func sendAck(_ ack: BulkAck, over connection: TLSConnection, timeout: TimeInterval) async throws {
        let data = try CanonicalJSON.encode(ack)
        guard data.count <= FrameCodec.maxBulkAckSize else {
            throw FileTransferError.invalidAckLength(data.count)
        }
        try await connection.send(
            FrameCodec.encodeLengthPrefix(data.count) + data,
            timeout: timeout
        )
    }

    static func hashPrefix(of handle: FileHandle, byteCount: Int64) throws -> SHA256 {
        try handle.seek(toOffset: 0)
        var hasher = SHA256()
        var remaining = byteCount
        while remaining > 0 {
            let toRead = Int(min(Int64(64 * 1024), remaining))
            guard let chunk = try handle.read(upToCount: toRead), !chunk.isEmpty else {
                throw FileTransferError.sizeMismatch(expected: byteCount, actual: byteCount - remaining)
            }
            hasher.update(data: chunk)
            remaining -= Int64(chunk.count)
        }
        return hasher
    }

    public static func hashFile(at url: URL) -> String {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return "" }
        defer { try? handle.close() }
        var hasher = SHA256()
        while true {
            let chunk = (try? handle.read(upToCount: 512 * 1024)) ?? nil
            guard let chunk, !chunk.isEmpty else { break }
            hasher.update(data: chunk)
        }
        return SHA256Hash.hex(digest: hasher.finalize())
    }
}
