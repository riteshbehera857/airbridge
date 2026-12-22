import Foundation

// MARK: - Phone number normalization

public enum PhoneNumberNormalizer {
    public static func normalize(_ input: String) -> String? {
        var working = input.trimmingCharacters(in: .whitespacesAndNewlines)

        if working.lowercased().hasPrefix("tel:") {
            working = String(working.dropFirst(4))
            while working.hasPrefix("//") {
                working = String(working.dropFirst(2))
            }
            guard let decoded = working.removingPercentEncoding else { return nil }
            let parts = decoded.components(separatedBy: ";")
            working = parts.first ?? ""
            for part in parts.dropFirst() where part.hasPrefix("ext=") {
                let digits = String(part.dropFirst(4))
                guard !digits.isEmpty,
                      digits.unicodeScalars.allSatisfy({ (0x30...0x39).contains($0.value) })
                else { continue }
                working += "," + digits
            }
        }

        // "+44 (0)20 ...": the (0) is only dialed without the country code.
        if working.hasPrefix("+") {
            working = working.replacingOccurrences(of: "(0)", with: "")
        }

        var result = ""
        for scalar in working.unicodeScalars {
            if CharacterSet.whitespacesAndNewlines.contains(scalar) {
                continue
            }
            switch scalar.value {
            case 0x2D, 0x2E, 0x28, 0x29, 0x2212, 0x2010...0x2015:
                continue
            default:
                result.unicodeScalars.append(scalar)
            }
        }
        return PhoneNumberRules.isDialable(result) ? result : nil
    }
}

// MARK: - Dial coordinator

public struct PendingDial: Equatable, Sendable {
    public let requestId: UUID
    public let number: String

    public init(requestId: UUID, number: String) {
        self.requestId = requestId
        self.number = number
    }
}

public struct CallDialCoordinator: Equatable, Sendable {
    public enum Outcome: Equatable, Sendable {
        case dialing(number: String)
        case refused(CallDialStatus)
        case noResponse
    }

    public private(set) var pending: PendingDial?
    public private(set) var dialedNumber: String?

    public init() {
        pending = nil
        dialedNumber = nil
    }

    public mutating func begin(number: String, requestId: UUID = UUID()) -> CallDialPayload {
        pending = PendingDial(requestId: requestId, number: number)
        dialedNumber = nil
        return CallDialPayload(requestId: requestId, number: number)
    }

    public mutating func handle(_ status: CallDialStatusPayload) -> Outcome? {
        guard let pending, pending.requestId == status.requestId else { return nil }
        self.pending = nil
        if status.status == .dialing {
            dialedNumber = pending.number
            return .dialing(number: pending.number)
        }
        return .refused(status.status)
    }

    public mutating func timeoutElapsed(requestId: UUID) -> Outcome? {
        guard let pending, pending.requestId == requestId else { return nil }
        self.pending = nil
        return .noResponse
    }

    public mutating func callStateChanged(_ state: CallState) {
        // A ringing call is someone else's, so the dialed number no longer describes it.
        if state == .ended || state == .ringing {
            dialedNumber = nil
        }
    }

    public mutating func clearDialedNumber() {
        dialedNumber = nil
    }
}

// MARK: - Missed-call tracker

public struct MissedCallTracker: Codable, Equatable, Sendable {
    public static let maxIds = 50

    public private(set) var newestShownAt: Int64
    public private(set) var shownIds: [String]

    public init(newestShownAt: Int64 = 0, shownIds: [String] = []) {
        self.newestShownAt = newestShownAt
        self.shownIds = shownIds
    }

    public func request() -> MissedCallsRequestPayload {
        MissedCallsRequestPayload(since: newestShownAt)
    }

    public mutating func accept(_ missed: MissedCallPayload) -> Bool {
        guard !shownIds.contains(missed.id) else { return false }
        shownIds.append(missed.id)
        if shownIds.count > Self.maxIds {
            shownIds.removeFirst(shownIds.count - Self.maxIds)
        }
        newestShownAt = max(newestShownAt, missed.at)
        return true
    }

    private enum CodingKeys: String, CodingKey {
        case newestShownAt, shownIds
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        newestShownAt = try container.decode(Int64.self, forKey: .newestShownAt)
        shownIds = try container.decode([String].self, forKey: .shownIds)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(newestShownAt, forKey: .newestShownAt)
        try container.encode(shownIds, forKey: .shownIds)
    }
}
