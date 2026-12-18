import Foundation

/// Minimal ASN.1 DER encoding primitives, sufficient for X.509 v3 certificates and PKCS structures.
public enum DER {
    // MARK: Low-level TLV

    public static func tlv(tag: UInt8, content: Data) -> Data {
        var out = Data([tag])
        out.append(length(content.count))
        out.append(content)
        return out
    }

    public static func length(_ count: Int) -> Data {
        precondition(count >= 0)
        if count < 0x80 {
            return Data([UInt8(count)])
        }
        var value = count
        var bytes: [UInt8] = []
        while value > 0 {
            bytes.insert(UInt8(value & 0xff), at: 0)
            value >>= 8
        }
        return Data([0x80 | UInt8(bytes.count)] + bytes)
    }

    // MARK: Universal types

    public static func sequence(_ items: [Data]) -> Data {
        tlv(tag: 0x30, content: items.reduce(into: Data()) { $0.append($1) })
    }

    public static func sequence(_ items: Data...) -> Data {
        sequence(items)
    }

    public static func set(_ items: [Data]) -> Data {
        tlv(tag: 0x31, content: items.reduce(into: Data()) { $0.append($1) })
    }

    public static func boolean(_ value: Bool) -> Data {
        tlv(tag: 0x01, content: Data([value ? 0xff : 0x00]))
    }

    public static func integer(_ value: Int) -> Data {
        precondition(value >= 0)
        var bytes: [UInt8] = []
        var remaining = value
        repeat {
            bytes.insert(UInt8(remaining & 0xff), at: 0)
            remaining >>= 8
        } while remaining > 0
        if bytes[0] & 0x80 != 0 {
            bytes.insert(0, at: 0)
        }
        return tlv(tag: 0x02, content: Data(bytes))
    }

    /// Positive INTEGER from raw big-endian magnitude bytes.
    public static func integer(magnitude: Data) -> Data {
        var bytes = [UInt8](magnitude)
        while bytes.count > 1 && bytes[0] == 0 {
            bytes.removeFirst()
        }
        if bytes.isEmpty {
            bytes = [0]
        }
        if bytes[0] & 0x80 != 0 {
            bytes.insert(0, at: 0)
        }
        return tlv(tag: 0x02, content: Data(bytes))
    }

    public static func octetString(_ data: Data) -> Data {
        tlv(tag: 0x04, content: data)
    }

    public static func bitString(_ data: Data, unusedBits: UInt8 = 0) -> Data {
        var content = Data([unusedBits])
        content.append(data)
        return tlv(tag: 0x03, content: content)
    }

    public static func null() -> Data {
        tlv(tag: 0x05, content: Data())
    }

    public static func oid(_ dotted: String) -> Data {
        let arcs = dotted.split(separator: ".").compactMap { UInt64($0) }
        precondition(arcs.count >= 2)
        var content = Data()
        appendBase128(arcs[0] * 40 + arcs[1], to: &content)
        for arc in arcs.dropFirst(2) {
            appendBase128(arc, to: &content)
        }
        return tlv(tag: 0x06, content: content)
    }

    public static func utf8String(_ string: String) -> Data {
        tlv(tag: 0x0c, content: Data(string.utf8))
    }

    public static func utcTime(_ date: Date) -> Data {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "yyMMddHHmmss'Z'"
        return tlv(tag: 0x17, content: Data(formatter.string(from: date).utf8))
    }

    public static func generalizedTime(_ date: Date) -> Data {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "yyyyMMddHHmmss'Z'"
        return tlv(tag: 0x18, content: Data(formatter.string(from: date).utf8))
    }

    /// Context-specific tag. `constructed` selects 0xA0-style (true) or 0x80-style (false) tagging.
    public static func context(_ number: UInt8, _ content: Data, constructed: Bool = true) -> Data {
        let tag: UInt8 = (constructed ? 0xa0 : 0x80) | number
        return tlv(tag: tag, content: content)
    }

    private static func appendBase128(_ value: UInt64, to data: inout Data) {
        var stack: [UInt8] = [UInt8(value & 0x7f)]
        var remaining = value >> 7
        while remaining > 0 {
            stack.insert(UInt8((remaining & 0x7f) | 0x80), at: 0)
            remaining >>= 7
        }
        data.append(contentsOf: stack)
    }
}
