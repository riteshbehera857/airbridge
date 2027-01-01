import Foundation
import Testing
@testable import AirBridgeCore

@Suite("Mac Remote Policy")
struct MacRemotePolicyTests {
    @Test("Default configuration disables master switch and raw shell")
    func defaultConfigIsSafe() {
        let config = MacRemotePolicyConfig()
        #expect(!config.enabled)
        #expect(config.quickControlsEnabled)
        #expect(config.inputEnabled)
        #expect(!config.inputLanOnly)
        #expect(config.actionsEnabled)
        #expect(config.sensitiveSystemActionsRequireApproval)
        #expect(config.sensitiveSystemActionsLanOnly)
        #expect(!config.rawShellEnabled)
        #expect(config.actions.isEmpty)

        let caps = config.capabilities(accessibilityGranted: false)
        #expect(!caps.enabled)
        #expect(!caps.rawShellEnabled)
        #expect(!caps.accessibilityGranted)
        #expect(caps.actions.isEmpty)

        // All entry points reject with .disabled while master switch is off.
        #expect(
            MacRemotePolicy.evaluateSystemControl(
                .volumeUp,
                config: config,
                isLan: true,
                accessibilityGranted: true
            ) == .reject(status: .disabled, message: "Mac Remote quick controls are disabled")
        )
        #expect(
            MacRemotePolicy.evaluateInput(
                RemoteInputPayload(kind: .click),
                config: config,
                isLan: true,
                accessibilityGranted: true
            ) == .disabled
        )
        #expect(
            MacRemotePolicy.evaluateActionRun(
                RemoteActionRunPayload(requestId: UUID(), rawCommand: "whoami"),
                config: config,
                isLan: true
            ).1 == .reject(status: .disabled, message: "Mac Remote actions are disabled")
        )
    }

    @Test("System control policy enforces Accessibility, LAN-only, and approval")
    func systemControlPolicy() {
        var config = MacRemotePolicyConfig(enabled: true)

        // Media and brightness require Accessibility.
        for cmd: RemoteSystemCommand in [.playPause, .nextTrack, .prevTrack, .brightnessUp, .brightnessDown] {
            let denied = MacRemotePolicy.evaluateSystemControl(
                cmd,
                config: config,
                isLan: true,
                accessibilityGranted: false
            )
            guard case .reject(let status, _) = denied else {
                Issue.record("expected permissionRequired for \(cmd)")
                continue
            }
            #expect(status == .permissionRequired)

            let allowed = MacRemotePolicy.evaluateSystemControl(
                cmd,
                config: config,
                isLan: false,
                accessibilityGranted: true
            )
            #expect(allowed == .allow)
        }

        // Volume works without Accessibility.
        for cmd: RemoteSystemCommand in [.volumeUp, .volumeDown, .muteToggle] {
            #expect(
                MacRemotePolicy.evaluateSystemControl(
                    cmd,
                    config: config,
                    isLan: false,
                    accessibilityGranted: false
                ) == .allow
            )
        }

        // Sleep requires LAN-only and approval by default.
        guard case .reject(let sleepLanStatus, _) = MacRemotePolicy.evaluateSystemControl(
            .sleepMac,
            config: config,
            isLan: false,
            accessibilityGranted: false
        ) else {
            Issue.record("expected lanRequired for sleepMac off LAN")
            return
        }
        #expect(sleepLanStatus == .lanRequired)

        guard case .requireApproval = MacRemotePolicy.evaluateSystemControl(
            .sleepMac,
            config: config,
            isLan: true,
            accessibilityGranted: false
        ) else {
            Issue.record("expected approval for sleepMac on LAN")
            return
        }

        // Lock screen requires approval when sensitiveSystemActionsRequireApproval is true.
        guard case .requireApproval = MacRemotePolicy.evaluateSystemControl(
            .lockScreen,
            config: config,
            isLan: false,
            accessibilityGranted: false
        ) else {
            Issue.record("expected approval for lockScreen")
            return
        }

        // Disabling approval & LAN-only allows both directly.
        config.sensitiveSystemActionsRequireApproval = false
        config.sensitiveSystemActionsLanOnly = false
        #expect(
            MacRemotePolicy.evaluateSystemControl(
                .sleepMac,
                config: config,
                isLan: false,
                accessibilityGranted: false
            ) == .allow
        )
        #expect(
            MacRemotePolicy.evaluateSystemControl(
                .lockScreen,
                config: config,
                isLan: false,
                accessibilityGranted: false
            ) == .allow
        )

        // Quick controls sub-toggle disables all commands.
        config.quickControlsEnabled = false
        guard case .reject(let disabledStatus, _) = MacRemotePolicy.evaluateSystemControl(
            .volumeUp,
            config: config,
            isLan: true,
            accessibilityGranted: true
        ) else {
            Issue.record("expected disabled when quickControlsEnabled is false")
            return
        }
        #expect(disabledStatus == .disabled)
    }

    @Test("Input policy enforces enabled, LAN-only, and Accessibility")
    func inputPolicy() {
        var config = MacRemotePolicyConfig(enabled: true, inputEnabled: true, inputLanOnly: true)
        let input = RemoteInputPayload(kind: .move, dx: 5, dy: -3)

        #expect(MacRemotePolicy.evaluateInput(input, config: config, isLan: false, accessibilityGranted: true) == .lanRequired)
        #expect(MacRemotePolicy.evaluateInput(input, config: config, isLan: true, accessibilityGranted: false) == .permissionRequired)
        #expect(MacRemotePolicy.evaluateInput(input, config: config, isLan: true, accessibilityGranted: true) == nil)

        config.inputLanOnly = false
        #expect(MacRemotePolicy.evaluateInput(input, config: config, isLan: false, accessibilityGranted: true) == nil)

        config.inputEnabled = false
        #expect(MacRemotePolicy.evaluateInput(input, config: config, isLan: true, accessibilityGranted: true) == .disabled)
    }

    @Test("Action run policy enforces lookup, LAN-only, approval, and raw shell rules")
    func actionRunPolicy() {
        let safeAction = MacRemoteActionConfig(
            id: UUID(uuidString: "11111111-1111-4111-8111-111111111111")!,
            name: "Focus Mode",
            kind: .shortcut,
            target: "Toggle Focus",
            requiresApproval: false,
            lanOnly: false
        )
        let guardedScript = MacRemoteActionConfig(
            id: UUID(uuidString: "22222222-2222-4222-8222-222222222222")!,
            name: "Restart Server",
            kind: .script,
            target: "/usr/local/bin/restart.sh",
            requiresApproval: true,
            lanOnly: true
        )
        var config = MacRemotePolicyConfig(enabled: true, actions: [safeAction, guardedScript])

        // Summary never leaks target path/command.
        let summary = guardedScript.summary
        #expect(summary.actionId == guardedScript.id)
        #expect(summary.name == "Restart Server")
        #expect(summary.kind == .script)
        #expect(summary.requiresApproval)
        #expect(summary.lanOnly)

        // Direct actionId allowed.
        let (resolvedSafe, decisionSafe) = MacRemotePolicy.evaluateActionRun(
            RemoteActionRunPayload(requestId: UUID(), actionId: safeAction.id),
            config: config,
            isLan: false
        )
        #expect(resolvedSafe == .shortcut(name: "Toggle Focus"))
        #expect(decisionSafe == .allow)

        // Unknown actionId -> notFound.
        let (resolvedMissing, decisionMissing) = MacRemotePolicy.evaluateActionRun(
            RemoteActionRunPayload(requestId: UUID(), actionId: UUID()),
            config: config,
            isLan: true
        )
        #expect(resolvedMissing == nil)
        guard case .reject(let missingStatus, _) = decisionMissing else {
            Issue.record("expected notFound")
            return
        }
        #expect(missingStatus == .notFound)

        // Guarded script off-LAN -> lanRequired.
        let (resolvedOffLan, decisionOffLan) = MacRemotePolicy.evaluateActionRun(
            RemoteActionRunPayload(requestId: UUID(), actionId: guardedScript.id),
            config: config,
            isLan: false
        )
        #expect(resolvedOffLan == nil)
        guard case .reject(let offLanStatus, _) = decisionOffLan else {
            Issue.record("expected lanRequired")
            return
        }
        #expect(offLanStatus == .lanRequired)

        // Guarded script on-LAN -> requireApproval.
        let (resolvedOnLan, decisionOnLan) = MacRemotePolicy.evaluateActionRun(
            RemoteActionRunPayload(requestId: UUID(), actionId: guardedScript.id),
            config: config,
            isLan: true
        )
        #expect(resolvedOnLan == .script(command: "/usr/local/bin/restart.sh"))
        guard case .requireApproval(let title, _) = decisionOnLan else {
            Issue.record("expected requireApproval")
            return
        }
        #expect(title == "Restart Server")

        // Raw shell off by default.
        let (rawDisabled, rawDisabledDecision) = MacRemotePolicy.evaluateActionRun(
            RemoteActionRunPayload(requestId: UUID(), rawCommand: "uptime"),
            config: config,
            isLan: true
        )
        #expect(rawDisabled == nil)
        guard case .reject(let rawDisabledStatus, _) = rawDisabledDecision else {
            Issue.record("expected disabled for raw shell")
            return
        }
        #expect(rawDisabledStatus == .disabled)

        // Raw shell enabled: LAN-only enforced and ALWAYS requires approval.
        config.rawShellEnabled = true
        let (rawOffLan, rawOffLanDecision) = MacRemotePolicy.evaluateActionRun(
            RemoteActionRunPayload(requestId: UUID(), rawCommand: "uptime"),
            config: config,
            isLan: false
        )
        #expect(rawOffLan == nil)
        guard case .reject(let rawLanStatus, _) = rawOffLanDecision else {
            Issue.record("expected lanRequired for raw shell off LAN")
            return
        }
        #expect(rawLanStatus == .lanRequired)

        let (rawOnLan, rawOnLanDecision) = MacRemotePolicy.evaluateActionRun(
            RemoteActionRunPayload(requestId: UUID(), rawCommand: "uptime"),
            config: config,
            isLan: true
        )
        #expect(rawOnLan == .rawShell(command: "uptime"))
        guard case .requireApproval(let rawTitle, let rawDetail) = rawOnLanDecision else {
            Issue.record("expected requireApproval for raw shell on LAN")
            return
        }
        #expect(rawTitle == "Run shell command")
        #expect(rawDetail == "uptime")
    }

    @Test("Voice matching prefers exact, then prefix, then token overlap >= 0.5")
    func voiceMatching() {
        let focus = MacRemoteActionConfig(name: "Focus", kind: .shortcut, target: "Focus")
        let focusMode = MacRemoteActionConfig(name: "Focus Mode", kind: .shortcut, target: "Focus Mode")
        let safari = MacRemoteActionConfig(name: "Open Safari", kind: .app, target: "Safari")
        let actions = [focusMode, focus, safari]

        #expect(MacRemotePolicy.matchVoiceAction(query: "  focus  ", actions: actions) == focus)
        #expect(MacRemotePolicy.matchVoiceAction(query: "focus mo", actions: actions) == focusMode)
        #expect(MacRemotePolicy.matchVoiceAction(query: "safari open", actions: actions) == safari)
        #expect(MacRemotePolicy.matchVoiceAction(query: "turn on focus mode", actions: actions) == focusMode)
        #expect(MacRemotePolicy.matchVoiceAction(query: "play jazz music tonight", actions: actions) == nil)
        #expect(MacRemotePolicy.matchVoiceAction(query: "one two three focus", actions: actions) == nil)
        #expect(MacRemotePolicy.matchVoiceAction(query: "   ", actions: actions) == nil)
    }

    @Test("Key map covers all RemoteKey cases with ANSI key codes")
    func keyMapCodes() {
        let expected: [RemoteKey: UInt16] = [
            .return: 36, .escape: 53, .tab: 48, .delete: 51, .space: 49,
            .up: 126, .down: 125, .left: 123, .right: 124,
            .a: 0, .c: 8, .f: 3, .l: 37, .q: 12, .r: 15,
            .s: 1, .t: 17, .v: 9, .w: 13, .x: 7, .z: 6,
        ]
        #expect(expected.count == RemoteKey.allCases.count)
        for (key, code) in expected {
            #expect(MacRemoteKeyMap.keyCode(for: key) == code)
        }
    }

    @Test("UTF-8 output truncation preserves multi-byte scalar boundaries")
    func utf8Truncation() {
        #expect(MacRemoteOutput.truncateUTF8("") == nil)
        #expect(MacRemoteOutput.truncateUTF8("ok") == "ok")
        #expect(MacRemoteOutput.truncateUTF8("hello", maxBytes: 0) == nil)

        // 'é' is 2 bytes in UTF-8; maxBytes = 5 fits "éé" (4 bytes), not 3.
        let accented = "éééé"
        let truncatedAccented = MacRemoteOutput.truncateUTF8(accented, maxBytes: 5)
        #expect(truncatedAccented == "éé")
        #expect(truncatedAccented!.utf8.count <= 5)

        // Emoji '🚀' is 4 bytes in UTF-8; maxBytes = 6 fits only one emoji.
        let emojis = "🚀🚀🚀"
        let truncatedEmojis = MacRemoteOutput.truncateUTF8(emojis, maxBytes: 6)
        #expect(truncatedEmojis == "🚀")
        #expect(truncatedEmojis!.utf8.count == 4)

        // Default maxBytes is 4096.
        let long = String(repeating: "a", count: 5000)
        #expect(MacRemoteOutput.truncateUTF8(long)?.utf8.count == 4096)

        // Single character larger than maxBytes returns nil cleanly.
        #expect(MacRemoteOutput.truncateUTF8("🚀", maxBytes: 3) == nil)
    }
}
