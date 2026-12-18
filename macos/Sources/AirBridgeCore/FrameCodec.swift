import Foundation

// MARK: - Channel discriminator

/// The single byte the initiator sends immediately after the TLS handshake (PROTOCOL §3.2).
public enum ChannelDiscriminator: UInt8, CaseIterable, Sendable {
    case control = 0x01
    case bulkFile = 0x02
}

// MARK: - Errors

public enum FrameCodecError: Error, Equatable, Sendable {
    case zeroLength
    case frameTooLarge(Int)
    case truncated(expected: Int, actual: Int)
    case invalidChannel(UInt8)

    public var message: String {
        switch self {
        case .zeroLength:
            return "frame length must be at least 1"
        case .frameTooLarge(let length):
            return "frame length \(length) exceeds the maximum"
        case .truncated(let expected, let actual):
            return "truncated frame: expected \(expected) bytes, got \(actual)"
        case .invalidChannel(let value):
            return "invalid channel discriminator 0x\(String(value, radix: 16))"
        }
    }
}

extension FrameCodecError: LocalizedError {
    public var errorDescription: String? { message }
}

// MARK: - Framing

/// Big-endian UInt32 length-prefixed framing shared by the control channel and the bulk channel.
public enum FrameCodec {
    public static let lengthPrefixSize = 4
    public static let maxControlFrameSize = 1_048_576
    public static let maxBulkHeaderSize = 65_536
    public static let maxBulkAckSize = 65_536

    // MARK: Length prefix

    public static func encodeLengthPrefix(_ length: Int) -> Data {
        let value = UInt32(truncatingIfNeeded: length)
        return Data([
            UInt8((value >> 24) & 0xff),
            UInt8((value >> 16) & 0xff),
            UInt8((value >> 8) & 0xff),
            UInt8(value & 0xff)
        ])
    }

    public static func decodeLengthPrefix(_ data: Data) throws -> Int {
        guard data.count >= lengthPrefixSize else {
            throw FrameCodecError.truncated(expected: lengthPrefixSize, actual: data.count)
        }
        let prefix = [UInt8](data.prefix(lengthPrefixSize))
        let value = (UInt32(prefix[0]) << 24)
            | (UInt32(prefix[1]) << 16)
            | (UInt32(prefix[2]) << 8)
            | UInt32(prefix[3])
        return Int(value)
    }

    /// Validates a declared length against the protocol range `1 ... maxSize`.
    public static func validateLength(_ length: Int, maxSize: Int = maxControlFrameSize) throws {
        if length == 0 {
            throw FrameCodecError.zeroLength
        }
        if length > maxSize {
            throw FrameCodecError.frameTooLarge(length)
        }
    }

    // MARK: Control frames

    public static func encodeFrame(_ payload: Data) throws -> Data {
        try validateLength(payload.count)
        return encodeLengthPrefix(payload.count) + payload
    }

    public static func encodeFrame(_ payload: String) throws -> Data {
        try encodeFrame(Data(payload.utf8))
    }

    /// Splits one complete frame off the front of `data`.
    /// - Returns: the payload and the unconsumed remainder.
    public static func decodeFrame(_ data: Data) throws -> (payload: Data, remainder: Data) {
        let length = try decodeLengthPrefix(data)
        try validateLength(length)
        let total = lengthPrefixSize + length
        guard data.count >= total else {
            throw FrameCodecError.truncated(expected: total, actual: data.count)
        }
        let start = data.startIndex + lengthPrefixSize
        let end = data.startIndex + total
        return (Data(data[start..<end]), Data(data[end...]))
    }

    /// Decodes every complete frame in `data`; trailing partial bytes are an error.
    public static func decodeFrames(_ data: Data) throws -> [Data] {
        var remainder = data
        var frames: [Data] = []
        while !remainder.isEmpty {
            let (payload, rest) = try decodeFrame(remainder)
            frames.append(payload)
            remainder = rest
        }
        return frames
    }

    // MARK: Bulk helpers

    public static func encodeLengthPrefixed(_ payload: Data, maxSize: Int) throws -> Data {
        try validateLength(payload.count, maxSize: maxSize)
        return encodeLengthPrefix(payload.count) + payload
    }

    public static func decodeLengthPrefixed(
        from buffer: Data,
        maxSize: Int
    ) throws -> (payload: Data, remainder: Data) {
        let length = try decodeLengthPrefix(buffer)
        try validateLength(length, maxSize: maxSize)
        let total = lengthPrefixSize + length
        guard buffer.count >= total else {
            throw FrameCodecError.truncated(expected: total, actual: buffer.count)
        }
        let start = buffer.startIndex + lengthPrefixSize
        let end = buffer.startIndex + total
        return (Data(buffer[start..<end]), Data(buffer[end...]))
    }
}

// MARK: - Incremental decoder

/// Accumulates bytes from a stream and yields complete length-prefixed frames.
public struct FrameDecoder: Sendable {
    private var buffer = Data()

    public init() {}

    public var bufferedByteCount: Int { buffer.count }

    public mutating func append(_ data: Data) {
        buffer.append(data)
    }

    /// Returns the next complete frame, or `nil` when more bytes are needed.
    public mutating func nextFrame() throws -> Data? {
        guard buffer.count >= FrameCodec.lengthPrefixSize else { return nil }
        let length = try FrameCodec.decodeLengthPrefix(buffer)
        try FrameCodec.validateLength(length)
        let total = FrameCodec.lengthPrefixSize + length
        guard buffer.count >= total else { return nil }
        let start = buffer.startIndex + FrameCodec.lengthPrefixSize
        let end = buffer.startIndex + total
        let payload = Data(buffer[start..<end])
        buffer = Data(buffer[end...])
        return payload
    }

    /// Call at end of stream. Throws if a partial frame is buffered.
    public func finish() throws {
        guard buffer.isEmpty else {
            if buffer.count < FrameCodec.lengthPrefixSize {
                throw FrameCodecError.truncated(
                    expected: FrameCodec.lengthPrefixSize,
                    actual: buffer.count
                )
            }
            let length = try FrameCodec.decodeLengthPrefix(buffer)
            try FrameCodec.validateLength(length)
            throw FrameCodecError.truncated(
                expected: FrameCodec.lengthPrefixSize + length,
                actual: buffer.count
            )
        }
    }

    public mutating func reset() {
        buffer.removeAll(keepingCapacity: false)
    }
}
