import Foundation

// MARK: - Policy configuration

public struct MacRemoteActionConfig: Codable, Equatable, Identifiable, Sendable {
    public var id: UUID
    public var name: String
    public var kind: RemoteActionKind
    public var target: String
    public var requiresApproval: Bool
    public var lanOnly: Bool

    public init(
        id: UUID = UUID(),
        name: String,
        kind: RemoteActionKind,
        target: String,
        requiresApproval: Bool = false,
        lanOnly: Bool = false
    ) {
        self.id = id
        self.name = name
        self.kind = kind
        self.target = target
        self.requiresApproval = requiresApproval
        self.lanOnly = lanOnly
    }

    public var summary: RemoteActionSummary {
        RemoteActionSummary(
            actionId: id,
            name: name,
            kind: kind,
            requiresApproval: requiresApproval,
            lanOnly: lanOnly
        )
    }

    var resolvedAction: ResolvedRemoteAction {
        switch kind {
        case .shortcut:
            return .shortcut(name: target)
        case .app:
            return .app(target: target)
        case .script:
            return .script(command: target)
        }
    }
}

public struct MacRemotePolicyConfig: Codable, Equatable, Sendable {
    public var enabled: Bool
    public var quickControlsEnabled: Bool
    public var inputEnabled: Bool
    public var inputLanOnly: Bool
    public var actionsEnabled: Bool
    public var sensitiveSystemActionsRequireApproval: Bool
    public var sensitiveSystemActionsLanOnly: Bool
    public var rawShellEnabled: Bool
    public var actions: [MacRemoteActionConfig]

    public init(
        enabled: Bool = false,
        quickControlsEnabled: Bool = true,
        inputEnabled: Bool = true,
        inputLanOnly: Bool = false,
        actionsEnabled: Bool = true,
        sensitiveSystemActionsRequireApproval: Bool = true,
        sensitiveSystemActionsLanOnly: Bool = true,
        rawShellEnabled: Bool = false,
        actions: [MacRemoteActionConfig] = []
    ) {
        self.enabled = enabled
        self.quickControlsEnabled = quickControlsEnabled
        self.inputEnabled = inputEnabled
        self.inputLanOnly = inputLanOnly
        self.actionsEnabled = actionsEnabled
        self.sensitiveSystemActionsRequireApproval = sensitiveSystemActionsRequireApproval
        self.sensitiveSystemActionsLanOnly = sensitiveSystemActionsLanOnly
        self.rawShellEnabled = rawShellEnabled
        self.actions = actions
    }

    public func capabilities(accessibilityGranted: Bool) -> RemoteCapabilitiesPayload {
        RemoteCapabilitiesPayload(
            enabled: enabled,
            accessibilityGranted: accessibilityGranted,
            quickControlsEnabled: quickControlsEnabled,
            inputEnabled: inputEnabled,
            inputLanOnly: inputLanOnly,
            actionsEnabled: actionsEnabled,
            rawShellEnabled: rawShellEnabled,
            actions: Array(actions.prefix(50)).map(\.summary)
        )
    }
}

// MARK: - Decisions

public enum ResolvedRemoteAction: Equatable, Sendable {
    case shortcut(name: String)
    case app(target: String)
    case script(command: String)
    case rawShell(command: String)
}

public enum MacRemoteDecision: Equatable, Sendable {
    case allow
    case requireApproval(title: String, detail: String)
    case reject(status: RemoteResultStatus, message: String)
}

// MARK: - Policy evaluator

public enum MacRemotePolicy {
    public static func evaluateSystemControl(
        _ command: RemoteSystemCommand,
        config: MacRemotePolicyConfig,
        isLan: Bool,
        accessibilityGranted: Bool
    ) -> MacRemoteDecision {
        guard config.enabled, config.quickControlsEnabled else {
            return .reject(status: .disabled, message: "Mac Remote quick controls are disabled")
        }

        if command == .sleepMac, config.sensitiveSystemActionsLanOnly, !isLan {
            return .reject(status: .lanRequired, message: "Sleep Mac requires a direct LAN connection")
        }

        switch command {
        case .playPause, .nextTrack, .prevTrack, .brightnessUp, .brightnessDown:
            if !accessibilityGranted {
                return .reject(
                    status: .permissionRequired,
                    message: "Accessibility permission is required for media and brightness controls"
                )
            }
        case .volumeUp, .volumeDown, .muteToggle, .lockScreen, .sleepMac:
            break
        }

        switch command {
        case .sleepMac:
            if config.sensitiveSystemActionsRequireApproval {
                return .requireApproval(
                    title: "Sleep Mac",
                    detail: "Put this Mac to sleep?"
                )
            }
        case .lockScreen:
            if config.sensitiveSystemActionsRequireApproval {
                return .requireApproval(
                    title: "Lock Screen",
                    detail: "Lock this Mac's screen?"
                )
            }
        default:
            break
        }

        return .allow
    }

    public static func evaluateInput(
        _ input: RemoteInputPayload,
        config: MacRemotePolicyConfig,
        isLan: Bool,
        accessibilityGranted: Bool
    ) -> RemoteResultStatus? {
        guard config.enabled, config.inputEnabled else {
            return .disabled
        }
        if config.inputLanOnly, !isLan {
            return .lanRequired
        }
        if !accessibilityGranted {
            return .permissionRequired
        }
        return nil
    }

    public static func evaluateActionRun(
        _ request: RemoteActionRunPayload,
        config: MacRemotePolicyConfig,
        isLan: Bool
    ) -> (ResolvedRemoteAction?, MacRemoteDecision) {
        guard config.enabled, config.actionsEnabled else {
            return (nil, .reject(status: .disabled, message: "Mac Remote actions are disabled"))
        }

        if let actionId = request.actionId {
            guard let action = config.actions.first(where: { $0.id == actionId }) else {
                return (nil, .reject(status: .notFound, message: "Action not found"))
            }
            return decision(for: action, isLan: isLan)
        }

        if let voiceQuery = request.voiceQuery {
            guard let action = matchVoiceAction(query: voiceQuery, actions: config.actions) else {
                return (nil, .reject(status: .notFound, message: "No matching action found"))
            }
            return decision(for: action, isLan: isLan)
        }

        if let rawCommand = request.rawCommand {
            guard config.rawShellEnabled else {
                return (nil, .reject(status: .disabled, message: "Raw shell commands are disabled"))
            }
            if config.sensitiveSystemActionsLanOnly, !isLan {
                return (nil, .reject(status: .lanRequired, message: "Raw shell requires a direct LAN connection"))
            }
            return (
                .rawShell(command: rawCommand),
                .requireApproval(title: "Run shell command", detail: rawCommand)
            )
        }

        return (nil, .reject(status: .notFound, message: "Action not specified"))
    }

    public static func matchVoiceAction(
        query: String,
        actions: [MacRemoteActionConfig]
    ) -> MacRemoteActionConfig? {
        let normalizedQuery = normalizePhrase(query)
        guard !normalizedQuery.isEmpty, !actions.isEmpty else { return nil }

        // 1. Exact case-insensitive match.
        if let exact = actions.first(where: { normalizePhrase($0.name) == normalizedQuery }) {
            return exact
        }

        // 2. Prefix match (preferring the closest length match).
        let prefixCandidates = actions.compactMap { action -> (MacRemoteActionConfig, Int)? in
            let normalizedName = normalizePhrase(action.name)
            guard !normalizedName.isEmpty else { return nil }
            if normalizedName.hasPrefix(normalizedQuery) {
                return (action, normalizedName.count - normalizedQuery.count)
            }
            return nil
        }
        if let bestPrefix = prefixCandidates.min(by: { $0.1 < $1.1 }) {
            return bestPrefix.0
        }

        // 3. Token overlap with threshold >= 0.5.
        let queryTokens = Set(normalizedQuery.split(separator: " ").map(String.init))
        guard !queryTokens.isEmpty else { return nil }

        var bestMatch: (action: MacRemoteActionConfig, score: Double)?
        for action in actions {
            let nameTokens = Set(normalizePhrase(action.name).split(separator: " ").map(String.init))
            guard !nameTokens.isEmpty else { continue }
            let overlap = queryTokens.intersection(nameTokens).count
            guard overlap > 0 else { continue }
            let score = Double(overlap) / Double(max(queryTokens.count, nameTokens.count))
            guard score >= 0.5 else { continue }
            if let current = bestMatch {
                if score > current.score {
                    bestMatch = (action, score)
                }
            } else {
                bestMatch = (action, score)
            }
        }
        return bestMatch?.action
    }

    private static func decision(
        for action: MacRemoteActionConfig,
        isLan: Bool
    ) -> (ResolvedRemoteAction?, MacRemoteDecision) {
        if action.lanOnly, !isLan {
            return (nil, .reject(status: .lanRequired, message: "\(action.name) requires a direct LAN connection"))
        }
        let resolved = action.resolvedAction
        if action.requiresApproval {
            return (
                resolved,
                .requireApproval(
                    title: action.name,
                    detail: "Run \(action.kind.rawValue) \"\(action.name)\"?"
                )
            )
        }
        return (resolved, .allow)
    }

    private static func normalizePhrase(_ value: String) -> String {
        let lowercased = value.lowercased()
        let cleaned = lowercased.unicodeScalars.map { scalar -> Character in
            if CharacterSet.alphanumerics.contains(scalar) {
                return Character(scalar)
            }
            return " "
        }
        return String(cleaned)
            .split(separator: " ", omittingEmptySubsequences: true)
            .joined(separator: " ")
    }
}

// MARK: - Key code mapping

public enum MacRemoteKeyMap {
    public static func keyCode(for key: RemoteKey) -> UInt16 {
        switch key {
        case .return: return 36
        case .escape: return 53
        case .tab: return 48
        case .delete: return 51
        case .space: return 49
        case .up: return 126
        case .down: return 125
        case .left: return 123
        case .right: return 124
        case .a: return 0
        case .c: return 8
        case .f: return 3
        case .l: return 37
        case .q: return 12
        case .r: return 15
        case .s: return 1
        case .t: return 17
        case .v: return 9
        case .w: return 13
        case .x: return 7
        case .z: return 6
        }
    }
}

// MARK: - Output helper

public enum MacRemoteOutput {
    public static func truncateUTF8(_ raw: String, maxBytes: Int = 4096) -> String? {
        guard maxBytes > 0, !raw.isEmpty else { return nil }
        if raw.utf8.count <= maxBytes {
            return raw
        }
        var result = ""
        var byteCount = 0
        for character in raw {
            let charBytes = String(character).utf8.count
            if byteCount + charBytes > maxBytes {
                break
            }
            result.append(character)
            byteCount += charBytes
        }
        return result.isEmpty ? nil : result
    }
}
