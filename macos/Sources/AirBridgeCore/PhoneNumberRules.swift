import Foundation

public enum PhoneNumberRules {
    public static let maxBytes = 32

    public static func isDialable(_ number: String) -> Bool {
        guard (1...maxBytes).contains(number.utf8.count) else { return false }
        let scalars = Array(number.unicodeScalars)
        guard !scalars.isEmpty else { return false }
        func isDigit(_ value: UInt32) -> Bool {
            (0x30...0x39).contains(value)
        }
        var index = 0
        if scalars[0].value == 0x2B {
            guard scalars.count >= 2, isDigit(scalars[1].value) else { return false }
            index = 1
        } else if !isDigit(scalars[0].value) {
            return false
        }
        while index < scalars.count {
            let value = scalars[index].value
            guard isDigit(value) || value == 0x2C || value == 0x3B else { return false }
            index += 1
        }
        return true
    }
}
