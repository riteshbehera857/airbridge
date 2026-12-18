import Foundation

// MARK: - GATT UUIDs

/// BLE GATT identifiers (PROTOCOL §16.2). The Mac is the GATT server.
public enum BleUUIDs {
    public static let service = "7a4b0001-3e2d-4c8a-9f1b-a0b1c2d3e4f5"
    /// Mac -> Android notifications.
    public static let tx = "7a4b0002-3e2d-4c8a-9f1b-a0b1c2d3e4f5"
    /// Android -> Mac writes / writeWithoutResponse.
    public static let rx = "7a4b0003-3e2d-4c8a-9f1b-a0b1c2d3e4f5"
}

// MARK: - Errors

public enum BleChunkError: Error, Equatable, Sendable {
    case invalidMaxChunkBytes
    case payloadTooLarge(Int)
    case tooManyChunks
    case truncatedHeader(Int)
    case invalidTotalChunks
    case invalidChunkIndex(index: Int, total: Int)
    case inconsistentTotalChunks(expected: Int, actual: Int)
    case duplicateChunk(Int)
    case messageTooLarge(Int)
}

// MARK: - Chunking

/// Splits messages into BLE chunks and back (PROTOCOL §16.3).
///
/// Chunk layout: `[msgId: UInt16 BE][chunkIndex: UInt16 BE][totalChunks: UInt16 BE][bytes...]`.
public enum BleChunkCodec {
    public static let headerLength = 6
    public static let maxReassembledBytes = 65_536
    /// 176 payload bytes + 6 header bytes fit a 185-byte ATT MTU notification.
    public static let defaultMaxChunkBytes = 176

    public static func chunks(
        _ payload: Data,
        messageId: UInt16,
        maxChunkBytes: Int = defaultMaxChunkBytes
    ) throws -> [Data] {
        guard maxChunkBytes > 0, maxChunkBytes <= maxReassembledBytes else {
            throw BleChunkError.invalidMaxChunkBytes
        }
        let bytes = [UInt8](payload)
        guard bytes.count <= maxReassembledBytes else {
            throw BleChunkError.payloadTooLarge(bytes.count)
        }
        let totalChunks = max(1, (bytes.count + maxChunkBytes - 1) / maxChunkBytes)
        guard totalChunks <= Int(UInt16.max) else { throw BleChunkError.tooManyChunks }

        var out: [Data] = []
        out.reserveCapacity(totalChunks)
        for index in 0..<totalChunks {
            let start = index * maxChunkBytes
            let end = min(start + maxChunkBytes, bytes.count)
            var chunk = Data()
            chunk.append(contentsOf: bigEndian(UInt16(messageId)))
            chunk.append(contentsOf: bigEndian(UInt16(index)))
            chunk.append(contentsOf: bigEndian(UInt16(totalChunks)))
            chunk.append(contentsOf: bytes[start..<end])
            out.append(chunk)
        }
        return out
    }

    static func bigEndian(_ value: UInt16) -> [UInt8] {
        [UInt8((value >> 8) & 0xff), UInt8(value & 0xff)]
    }

    static func uint16(_ bytes: [UInt8], _ offset: Int) -> UInt16 {
        (UInt16(bytes[offset]) << 8) | UInt16(bytes[offset + 1])
    }
}

// MARK: - Reassembly

/// Reassembles BLE chunks with a 64 KiB cap and 10-second stale expiry.
public final class BleChunkReassembler: @unchecked Sendable {
    public static let staleInterval: TimeInterval = 10

    private struct Assembly {
        var totalChunks: Int
        var chunks: [Int: Data]
        var byteCount: Int
        var lastActivity: Date
    }

    private let lock = NSLock()
    private let clock: @Sendable () -> Date
    private var assemblies: [UInt16: Assembly] = [:]

    /// - Parameter clock: Injectable clock (seconds resolution is enough).
    public init(clock: @escaping @Sendable () -> Date = { Date() }) {
        self.clock = clock
    }

    public var pendingMessageIds: [UInt16] {
        lock.lock()
        defer { lock.unlock() }
        _ = purgeLocked()
        return assemblies.keys.sorted()
    }

    /// Feeds one chunk. Returns the complete message when the last missing chunk arrives.
    @discardableResult
    public func accept(_ chunk: Data) throws -> Data? {
        lock.lock()
        defer { lock.unlock() }
        _ = purgeLocked()

        let bytes = [UInt8](chunk)
        guard bytes.count >= BleChunkCodec.headerLength else {
            throw BleChunkError.truncatedHeader(bytes.count)
        }
        let messageId = BleChunkCodec.uint16(bytes, 0)
        let chunkIndex = Int(BleChunkCodec.uint16(bytes, 2))
        let totalChunks = Int(BleChunkCodec.uint16(bytes, 4))
        guard totalChunks >= 1 else { throw BleChunkError.invalidTotalChunks }
        guard chunkIndex < totalChunks else {
            throw BleChunkError.invalidChunkIndex(index: chunkIndex, total: totalChunks)
        }
        let payload = Data(bytes[BleChunkCodec.headerLength...])
        let now = clock()

        var assembly = assemblies[messageId] ?? Assembly(
            totalChunks: totalChunks,
            chunks: [:],
            byteCount: 0,
            lastActivity: now
        )
        guard assembly.totalChunks == totalChunks else {
            throw BleChunkError.inconsistentTotalChunks(
                expected: assembly.totalChunks,
                actual: totalChunks
            )
        }
        guard assembly.chunks[chunkIndex] == nil else {
            throw BleChunkError.duplicateChunk(chunkIndex)
        }
        assembly.chunks[chunkIndex] = payload
        assembly.byteCount += payload.count
        guard assembly.byteCount <= BleChunkCodec.maxReassembledBytes else {
            assemblies[messageId] = nil
            throw BleChunkError.messageTooLarge(assembly.byteCount)
        }
        assembly.lastActivity = now
        assemblies[messageId] = assembly

        guard assembly.chunks.count == totalChunks else { return nil }
        var message = Data()
        message.reserveCapacity(assembly.byteCount)
        for index in 0..<totalChunks {
            guard let part = assembly.chunks[index] else { return nil }
            message.append(part)
        }
        assemblies[messageId] = nil
        return message
    }

    /// Drops incomplete messages older than 10 seconds. Returns how many were dropped.
    @discardableResult
    public func purgeExpired() -> Int {
        lock.lock()
        defer { lock.unlock() }
        return purgeLocked()
    }

    private func purgeLocked() -> Int {
        let cutoff = clock().addingTimeInterval(-Self.staleInterval)
        let stale = assemblies.compactMap { entry in
            entry.value.lastActivity <= cutoff ? entry.key : nil
        }
        for key in stale { assemblies[key] = nil }
        return stale.count
    }
}
