import CryptoKit
import Foundation

// MARK: - Errors

public enum RelayFileChunkError: Error, Equatable, Sendable, LocalizedError {
    case tooShort(Int)
    case invalidMagic(UInt8)
    case chunkTooLarge(Int)

    public var errorDescription: String? {
        switch self {
        case .tooShort(let length):
            return "relay file chunk is \(length) bytes; the header alone is \(RelayFileChunk.headerLength)"
        case .invalidMagic(let byte):
            return "relay file chunk magic is 0x\(String(byte, radix: 16)), expected 0x46"
        case .chunkTooLarge(let length):
            return "relay file chunk of \(length) bytes exceeds \(RelayFileChunk.maxChunkBytes)"
        }
    }
}

public enum RelayFileReceiverError: Error, Equatable, Sendable, LocalizedError {
    case unknownFile(UUID)
    case outOfOrderOffset(expected: UInt64, actual: UInt64)
    case sizeMismatch(expected: Int64, actual: Int64)
    case hashMismatch(expected: String, actual: String)
    case ioFailure(String)

    public var errorDescription: String? {
        switch self {
        case .unknownFile(let id): return "no file offer for \(id)"
        case .outOfOrderOffset(let expected, let actual):
            return "relay file chunk offset \(actual), expected \(expected)"
        case .sizeMismatch(let expected, let actual):
            return "relay file size mismatch \(expected) != \(actual)"
        case .hashMismatch(let expected, let actual):
            return "relay file hash mismatch \(expected) != \(actual)"
        case .ioFailure(let message): return "relay file I/O failure: \(message)"
        }
    }
}

// MARK: - Binary file chunk

/// One binary file chunk carried as E2EE plaintext inside a relay `DATA` record
/// (PROTOCOL §16.1). A plaintext starting with `0x46` is this format; a plaintext
/// starting with `0x7B` (`{`) is a JSON `ControlEnvelope`.
///
/// ```
/// [0x46][transferId: 16][fileId: 16][offset: 8 BE][flags: 1][chunk bytes: 0...983040]
/// ```
public struct RelayFileChunk: Equatable, Sendable {
    public static let magic: UInt8 = 0x46
    public static let headerLength = 42
    public static let maxChunkBytes = 983_040
    /// Receivers accept up to `maxChunkBytes` (960 KiB), while senders default to 768 KiB
    /// for backward compatibility with peers enforcing a 768 KiB decode ceiling.
    public static let sendChunkBytes = 786_432
    public static let lastChunkFlag: UInt8 = 0x01

    public var transferId: UUID
    public var fileId: UUID
    public var offset: UInt64
    public var isLastChunk: Bool
    public var data: Data

    public init(
        transferId: UUID,
        fileId: UUID,
        offset: UInt64,
        isLastChunk: Bool,
        data: Data
    ) throws {
        guard data.count <= Self.maxChunkBytes else {
            throw RelayFileChunkError.chunkTooLarge(data.count)
        }
        self.transferId = transferId
        self.fileId = fileId
        self.offset = offset
        self.isLastChunk = isLastChunk
        self.data = data
    }

    public func encode() -> Data {
        var out = Data(capacity: Self.headerLength + data.count)
        out.append(Self.magic)
        out.append(Self.uuidBytes(transferId))
        out.append(Self.uuidBytes(fileId))
        out.append(Self.bigEndianBytes(offset))
        out.append(isLastChunk ? Self.lastChunkFlag : 0x00)
        out.append(data)
        return out
    }

    public static func decode(_ data: Data) throws -> RelayFileChunk {
        guard data.count >= headerLength else {
            throw RelayFileChunkError.tooShort(data.count)
        }
        let payloadLength = data.count - headerLength
        let header: (transferId: UUID, fileId: UUID, offset: UInt64, flags: UInt8) =
            try data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
                guard raw[0] == magic else {
                    throw RelayFileChunkError.invalidMagic(raw[0])
                }
                guard payloadLength <= maxChunkBytes else {
                    throw RelayFileChunkError.chunkTooLarge(payloadLength)
                }
                let transferId = UUID(uuid: (
                    raw[1], raw[2], raw[3], raw[4],
                    raw[5], raw[6], raw[7], raw[8],
                    raw[9], raw[10], raw[11], raw[12],
                    raw[13], raw[14], raw[15], raw[16]
                ))
                let fileId = UUID(uuid: (
                    raw[17], raw[18], raw[19], raw[20],
                    raw[21], raw[22], raw[23], raw[24],
                    raw[25], raw[26], raw[27], raw[28],
                    raw[29], raw[30], raw[31], raw[32]
                ))
                var offset: UInt64 = 0
                for index in 33..<41 {
                    offset = (offset << 8) | UInt64(raw[index])
                }
                return (transferId, fileId, offset, raw[41])
            }
        let payloadStart = data.index(data.startIndex, offsetBy: headerLength)
        return try RelayFileChunk(
            transferId: header.transferId,
            fileId: header.fileId,
            offset: header.offset,
            isLastChunk: header.flags & lastChunkFlag != 0,
            data: Data(data[payloadStart...])
        )
    }

    // MARK: Helpers

    static func uuidBytes(_ uuid: UUID) -> Data {
        var value = uuid.uuid
        return withUnsafeBytes(of: &value) { Data($0) }
    }

    static func uuid(from data: Data) -> UUID {
        let bytes = [UInt8](data)
        return UUID(uuid: (
            bytes[0], bytes[1], bytes[2], bytes[3],
            bytes[4], bytes[5], bytes[6], bytes[7],
            bytes[8], bytes[9], bytes[10], bytes[11],
            bytes[12], bytes[13], bytes[14], bytes[15]
        ))
    }

    static func bigEndianBytes(_ value: UInt64) -> Data {
        Data([
            UInt8((value >> 56) & 0xff),
            UInt8((value >> 48) & 0xff),
            UInt8((value >> 40) & 0xff),
            UInt8((value >> 32) & 0xff),
            UInt8((value >> 24) & 0xff),
            UInt8((value >> 16) & 0xff),
            UInt8((value >> 8) & 0xff),
            UInt8(value & 0xff)
        ])
    }

    static func uint64(_ data: Data) -> UInt64 {
        data.reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
    }
}

// MARK: - Completed file

public struct CompletedRelayFile: Equatable, Sendable {
    public var transferId: UUID
    public var fileId: UUID
    public var url: URL
    public var size: Int64
    public var sha256: String

    public init(transferId: UUID, fileId: UUID, url: URL, size: Int64, sha256: String) {
        self.transferId = transferId
        self.fileId = fileId
        self.url = url
        self.size = size
        self.sha256 = sha256
    }
}

// MARK: - Receiver

/// Reassembles `RelayFileChunk` streams for offered files.
///
/// Chunks are streamed sequentially into a temporary file while an incremental
/// SHA-256 runs. Offsets must be contiguous, the total must never exceed the
/// offered size, and the last chunk must match both the offered size and hash.
/// The sanitized, collision-free destination is only moved into place after
/// verification; the temporary file is deleted on every error.
public final class RelayFileReceiver: @unchecked Sendable {
    private struct Key: Hashable {
        let transferId: UUID
        let fileId: UUID
    }

    private struct Partial {
        let temporaryURL: URL
        let handle: FileHandle
        var hasher: SHA256
        var written: Int64
    }

    private let lock = NSLock()
    private var offers: [Key: OfferedFile] = [:]
    private var partials: [Key: Partial] = [:]
    private var suspendedURLs: [Key: URL] = [:]

    public init() {}

    // MARK: Deterministic partial paths

    public static func partialURL(
        transferId: UUID,
        fileId: UUID,
        in destinationDirectory: URL
    ) -> URL {
        destinationDirectory.appendingPathComponent(
            ".airbridge-part-\(transferId.uuidString.lowercased())-\(fileId.uuidString.lowercased()).part"
        )
    }

    /// Returns the existing `.part` file size when `0 < size < expectedSize`, else `0`.
    public func partialOffset(
        transferId: UUID,
        fileId: UUID,
        expectedSize: Int64,
        in destinationDirectory: URL
    ) -> Int64 {
        guard expectedSize > 0 else { return 0 }
        let url = Self.partialURL(
            transferId: transferId,
            fileId: fileId,
            in: destinationDirectory
        )
        return Self.regularFileSize(at: url).flatMap { size in
            (size > 0 && size < expectedSize) ? size : nil
        } ?? 0
    }

    /// Removes `.airbridge-part-*.part` files older than `maxAge` seconds (default 15 minutes).
    public static func pruneStalePartials(
        in destinationDirectory: URL,
        maxAge: TimeInterval = 900
    ) {
        let fm = FileManager.default
        guard let entries = try? fm.contentsOfDirectory(
            at: destinationDirectory,
            includingPropertiesForKeys: [.isRegularFileKey, .contentModificationDateKey],
            options: []
        ) else { return }
        let now = Date()
        for url in entries {
            let name = url.lastPathComponent
            guard name.hasPrefix(".airbridge-part-"), name.hasSuffix(".part") else { continue }
            guard let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .contentModificationDateKey]),
                  values.isRegularFile == true,
                  let modified = values.contentModificationDate
            else { continue }
            if now.timeIntervalSince(modified) > maxAge {
                try? fm.removeItem(at: url)
            }
        }
    }

    static func regularFileSize(at url: URL) -> Int64? {
        guard let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
              values.isRegularFile == true,
              let fileSize = values.fileSize
        else { return nil }
        return Int64(fileSize)
    }

    // MARK: Offers

    public func registerOffer(_ offer: FileOfferPayload) {
        lock.lock()
        defer { lock.unlock() }
        for file in offer.files {
            offers[Key(transferId: offer.transferId, fileId: file.fileId)] = file
        }
    }

    public func unregisterOffer(transferId: UUID) {
        lock.lock()
        defer { lock.unlock() }
        for key in offers.keys where key.transferId == transferId {
            offers.removeValue(forKey: key)
        }
    }

    /// Closes open file handles for `transferId` without deleting `.part` files so retries can resume.
    public func suspend(transferId: UUID) {
        lock.lock()
        defer { lock.unlock() }
        let partialKeys = partials.keys.filter { $0.transferId == transferId }
        for key in partialKeys {
            if let partial = partials.removeValue(forKey: key) {
                try? partial.handle.close()
                suspendedURLs[key] = partial.temporaryURL
            }
        }
    }

    /// Closes all open file handles without deleting `.part` files so retries can resume after disconnect.
    public func suspendAll() {
        lock.lock()
        defer { lock.unlock() }
        for (key, partial) in partials {
            try? partial.handle.close()
            suspendedURLs[key] = partial.temporaryURL
        }
        partials.removeAll()
    }

    /// Discards any in-progress or suspended temporary files and registered offers for `transferId`.
    public func abort(transferId: UUID) {
        lock.lock()
        defer { lock.unlock() }
        let partialKeys = partials.keys.filter { $0.transferId == transferId }
        for key in partialKeys {
            if let partial = partials[key] {
                discard(key: key, partial: partial)
            }
        }
        let suspendedKeys = suspendedURLs.keys.filter { $0.transferId == transferId }
        for key in suspendedKeys {
            if let url = suspendedURLs.removeValue(forKey: key) {
                try? FileManager.default.removeItem(at: url)
            }
        }
        for key in Array(offers.keys) where key.transferId == transferId {
            offers.removeValue(forKey: key)
        }
    }

    // MARK: Ingestion

    /// Accepts the next chunk. Returns the finished file when `isLastChunk` arrives.
    @discardableResult
    public func ingest(
        _ chunk: RelayFileChunk,
        destinationDirectory: URL
    ) throws -> CompletedRelayFile? {
        lock.lock()
        defer { lock.unlock() }

        let key = Key(transferId: chunk.transferId, fileId: chunk.fileId)
        guard let offer = offers[key] else {
            throw RelayFileReceiverError.unknownFile(chunk.fileId)
        }

        var partial: Partial
        if let existing = partials[key] {
            partial = existing
        } else if chunk.offset == 0 {
            partial = try makePartial(for: key, in: destinationDirectory)
        } else {
            let expectedOffset = Int64(chunk.offset)
            let url = Self.partialURL(
                transferId: key.transferId,
                fileId: key.fileId,
                in: destinationDirectory
            )
            guard expectedOffset < offer.size,
                  Self.regularFileSize(at: url) == expectedOffset
            else {
                throw RelayFileReceiverError.outOfOrderOffset(
                    expected: 0,
                    actual: chunk.offset
                )
            }
            partial = try resumePartial(for: key, at: url, offset: expectedOffset)
        }

        guard chunk.offset == UInt64(partial.written) else {
            discard(key: key, partial: partial)
            throw RelayFileReceiverError.outOfOrderOffset(
                expected: UInt64(partial.written),
                actual: chunk.offset
            )
        }
        let newSize = partial.written + Int64(chunk.data.count)
        guard newSize <= offer.size else {
            discard(key: key, partial: partial)
            throw RelayFileReceiverError.sizeMismatch(expected: offer.size, actual: newSize)
        }

        do {
            if !chunk.data.isEmpty {
                try partial.handle.write(contentsOf: chunk.data)
            }
        } catch {
            discard(key: key, partial: partial)
            throw RelayFileReceiverError.ioFailure(error.localizedDescription)
        }
        partial.hasher.update(data: chunk.data)
        partial.written = newSize

        guard chunk.isLastChunk else {
            partials[key] = partial
            return nil
        }
        return try finish(
            key: key,
            offer: offer,
            partial: partial,
            destinationDirectory: destinationDirectory
        )
    }

    // MARK: Streaming helpers

    private func makePartial(for key: Key, in directory: URL) throws -> Partial {
        do {
            try FileManager.default.createDirectory(
                at: directory,
                withIntermediateDirectories: true
            )
            let temporaryURL = Self.partialURL(
                transferId: key.transferId,
                fileId: key.fileId,
                in: directory
            )
            guard FileManager.default.createFile(atPath: temporaryURL.path, contents: nil) else {
                throw RelayFileReceiverError.ioFailure("could not create temporary file")
            }
            suspendedURLs[key] = nil
            do {
                let handle = try FileHandle(forWritingTo: temporaryURL)
                return Partial(
                    temporaryURL: temporaryURL,
                    handle: handle,
                    hasher: SHA256(),
                    written: 0
                )
            } catch {
                try? FileManager.default.removeItem(at: temporaryURL)
                throw RelayFileReceiverError.ioFailure(error.localizedDescription)
            }
        } catch let error as RelayFileReceiverError {
            throw error
        } catch {
            throw RelayFileReceiverError.ioFailure(error.localizedDescription)
        }
    }

    private func resumePartial(for key: Key, at temporaryURL: URL, offset: Int64) throws -> Partial {
        do {
            let handle = try FileHandle(forUpdating: temporaryURL)
            do {
                let hasher = try FileTransferService.hashPrefix(of: handle, byteCount: offset)
                try handle.seekToEnd()
                suspendedURLs[key] = nil
                return Partial(
                    temporaryURL: temporaryURL,
                    handle: handle,
                    hasher: hasher,
                    written: offset
                )
            } catch {
                try? handle.close()
                throw error
            }
        } catch let error as RelayFileReceiverError {
            throw error
        } catch {
            throw RelayFileReceiverError.ioFailure(error.localizedDescription)
        }
    }

    private func discard(key: Key, partial: Partial) {
        try? partial.handle.close()
        try? FileManager.default.removeItem(at: partial.temporaryURL)
        partials[key] = nil
        suspendedURLs[key] = nil
    }

    private func finish(
        key: Key,
        offer: OfferedFile,
        partial: Partial,
        destinationDirectory: URL
    ) throws -> CompletedRelayFile {
        let actualHash = SHA256Hash.hex(digest: partial.hasher.finalize())
        try? partial.handle.close()

        guard partial.written == offer.size else {
            try? FileManager.default.removeItem(at: partial.temporaryURL)
            partials[key] = nil
            suspendedURLs[key] = nil
            throw RelayFileReceiverError.sizeMismatch(
                expected: offer.size,
                actual: partial.written
            )
        }
        guard actualHash == offer.sha256 else {
            try? FileManager.default.removeItem(at: partial.temporaryURL)
            partials[key] = nil
            suspendedURLs[key] = nil
            throw RelayFileReceiverError.hashMismatch(
                expected: offer.sha256,
                actual: actualHash
            )
        }

        let destination = FilenameSanitizer.availableURL(
            for: FilenameSanitizer.sanitize(offer.name),
            in: destinationDirectory
        )
        do {
            try FileManager.default.moveItem(at: partial.temporaryURL, to: destination)
        } catch {
            try? FileManager.default.removeItem(at: partial.temporaryURL)
            partials[key] = nil
            suspendedURLs[key] = nil
            throw RelayFileReceiverError.ioFailure(error.localizedDescription)
        }

        partials[key] = nil
        suspendedURLs[key] = nil
        offers.removeValue(forKey: key)
        return CompletedRelayFile(
            transferId: key.transferId,
            fileId: key.fileId,
            url: destination,
            size: partial.written,
            sha256: actualHash
        )
    }
}
