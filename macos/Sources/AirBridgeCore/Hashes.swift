import CryptoKit
import Foundation
import Security

// MARK: - Hex

public enum Hex {
    public static func encode(_ data: Data) -> String {
        let digits: [Character] = Array("0123456789abcdef")
        var out = String()
        out.reserveCapacity(data.count * 2)
        for byte in data {
            out.append(digits[Int(byte >> 4)])
            out.append(digits[Int(byte & 0x0f)])
        }
        return out
    }

    public static func decode(_ string: String) -> Data? {
        let scalars = Array(string.unicodeScalars)
        guard scalars.count % 2 == 0 else { return nil }
        var data = Data(capacity: scalars.count / 2)
        var index = 0
        while index < scalars.count {
            guard let high = nibble(scalars[index]), let low = nibble(scalars[index + 1]) else {
                return nil
            }
            data.append((high << 4) | low)
            index += 2
        }
        return data
    }

    public static func isValid(_ string: String, count: Int) -> Bool {
        guard string.utf8.count == count else { return false }
        for scalar in string.unicodeScalars {
            guard nibble(scalar) != nil else { return false }
            // Protocol hex is lowercase only.
            switch scalar.value {
            case 0x30...0x39, 0x61...0x66:
                continue
            default:
                return false
            }
        }
        return true
    }

    private static func nibble(_ scalar: Unicode.Scalar) -> UInt8? {
        switch scalar.value {
        case 0x30...0x39: return UInt8(scalar.value - 0x30)
        case 0x41...0x46: return UInt8(scalar.value - 0x41 + 10)
        case 0x61...0x66: return UInt8(scalar.value - 0x61 + 10)
        default: return nil
        }
    }
}

// MARK: - SHA-256

public enum SHA256Hash {
    public static func digest(_ data: Data) -> SHA256.Digest {
        SHA256.hash(data: data)
    }

    public static func data(_ data: Data) -> Data {
        Data(SHA256.hash(data: data))
    }

    public static func hex(_ data: Data) -> String {
        hex(digest: digest(data))
    }

    public static func hex(_ string: String) -> String {
        hex(Data(string.utf8))
    }

    public static func hex(digest: SHA256.Digest) -> String {
        Hex.encode(Data(digest))
    }
}

// MARK: - Randomness

public enum SecureRandom {
    public static func bytes(count: Int) -> Data {
        var bytes = [UInt8](repeating: 0, count: count)
        let status = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
        if status != errSecSuccess {
            for index in 0..<count {
                bytes[index] = UInt8.random(in: 0...255)
            }
        }
        return Data(bytes)
    }

    public static func hexToken(byteCount: Int = 16) -> String {
        Hex.encode(bytes(count: byteCount))
    }
}

// MARK: - Constant-time comparison

public enum SecureCompare {
    /// Compares two UTF-8 strings without short-circuiting on the first differing byte.
    public static func equals(_ lhs: String, _ rhs: String) -> Bool {
        let a = Array(lhs.utf8)
        let b = Array(rhs.utf8)
        var difference = UInt8(truncatingIfNeeded: a.count ^ b.count)
        let count = max(a.count, b.count)
        for index in 0..<count {
            let x = index < a.count ? a[index] : 0
            let y = index < b.count ? b[index] : 0
            difference |= x ^ y
        }
        return difference == 0
    }
}
