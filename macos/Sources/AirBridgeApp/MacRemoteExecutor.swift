import AppKit
import ApplicationServices
import CoreGraphics
import Foundation
import AirBridgeCore

/// Executes approved Mac Remote commands, trackpad/keyboard input, and actions.
@MainActor
final class MacRemoteExecutor {
    nonisolated private static let processTimeout: TimeInterval = 30
    nonisolated private static let maxCapturedOutputBytes = 64 * 1024

    private static let nxKeyTypePlay: Int = 16
    private static let nxKeyTypeNext: Int = 17
    private static let nxKeyTypePrevious: Int = 18
    private static let nxKeyTypeBrightnessUp: Int = 2
    private static let nxKeyTypeBrightnessDown: Int = 3

    private var isPrimaryButtonDown = false

    // MARK: - Accessibility

    func isAccessibilityGranted() -> Bool {
        AXIsProcessTrusted()
    }

    func promptForAccessibility() {
        let options = ["AXTrustedCheckOptionPrompt" as CFString: true] as CFDictionary
        _ = AXIsProcessTrustedWithOptions(options)
        if let url = URL(
            string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility"
        ) {
            NSWorkspace.shared.open(url)
        }
    }

    // MARK: - System controls

    func executeSystemControl(
        _ command: RemoteSystemCommand
    ) async -> (status: RemoteResultStatus, output: String?, exitCode: Int?) {
        switch command {
        case .volumeUp:
            return await Self.runProcess(
                executableURL: URL(fileURLWithPath: "/usr/bin/osascript"),
                arguments: [
                    "-e",
                    """
                    set v to output volume of (get volume settings)
                    if v + 6 > 100 then
                        set volume output volume 100
                    else
                        set volume output volume (v + 6)
                    end if
                    """
                ]
            )
        case .volumeDown:
            return await Self.runProcess(
                executableURL: URL(fileURLWithPath: "/usr/bin/osascript"),
                arguments: [
                    "-e",
                    """
                    set v to output volume of (get volume settings)
                    if v - 6 < 0 then
                        set volume output volume 0
                    else
                        set volume output volume (v - 6)
                    end if
                    """
                ]
            )
        case .muteToggle:
            return await Self.runProcess(
                executableURL: URL(fileURLWithPath: "/usr/bin/osascript"),
                arguments: [
                    "-e",
                    "set volume output muted (not (output muted of (get volume settings)))"
                ]
            )
        case .playPause:
            return postMediaKey(Self.nxKeyTypePlay)
        case .nextTrack:
            return postMediaKey(Self.nxKeyTypeNext)
        case .prevTrack:
            return postMediaKey(Self.nxKeyTypePrevious)
        case .brightnessUp:
            return postMediaKey(Self.nxKeyTypeBrightnessUp)
        case .brightnessDown:
            return postMediaKey(Self.nxKeyTypeBrightnessDown)
        case .lockScreen:
            if isAccessibilityGranted() {
                return postKeyCombo(keyCode: 12, flags: [.maskControl, .maskCommand])
            }
            return await Self.runProcess(
                executableURL: URL(fileURLWithPath: "/usr/bin/pmset"),
                arguments: ["displaysleepnow"]
            )
        case .sleepMac:
            return await Self.runProcess(
                executableURL: URL(fileURLWithPath: "/usr/bin/pmset"),
                arguments: ["sleepnow"]
            )
        }
    }

    private func postMediaKey(
        _ keyType: Int
    ) -> (status: RemoteResultStatus, output: String?, exitCode: Int?) {
        let downEvent = makeMediaKeyEvent(keyType: keyType, isKeyDown: true)
        let upEvent = makeMediaKeyEvent(keyType: keyType, isKeyDown: false)
        guard let downCG = downEvent?.cgEvent, let upCG = upEvent?.cgEvent else {
            return (.failed, "Failed to create media key event", nil)
        }
        downCG.post(tap: .cghidEventTap)
        upCG.post(tap: .cghidEventTap)
        return (.ok, nil, nil)
    }

    private func makeMediaKeyEvent(keyType: Int, isKeyDown: Bool) -> NSEvent? {
        let flag = isKeyDown ? 0x0A : 0x0B
        let modifierFlags = NSEvent.ModifierFlags(rawValue: UInt(flag << 8))
        let data1 = (keyType << 16) | (flag << 8)
        return NSEvent.otherEvent(
            with: .systemDefined,
            location: .zero,
            modifierFlags: modifierFlags,
            timestamp: 0,
            windowNumber: 0,
            context: nil,
            subtype: 8,
            data1: data1,
            data2: -1
        )
    }

    private func postKeyCombo(
        keyCode: CGKeyCode,
        flags: CGEventFlags
    ) -> (status: RemoteResultStatus, output: String?, exitCode: Int?) {
        guard let keyDown = CGEvent(keyboardEventSource: nil, virtualKey: keyCode, keyDown: true),
              let keyUp = CGEvent(keyboardEventSource: nil, virtualKey: keyCode, keyDown: false)
        else {
            return (.failed, "Failed to create keyboard event", nil)
        }
        if !flags.isEmpty {
            keyDown.flags = flags
            keyUp.flags = flags
        }
        keyDown.post(tap: .cghidEventTap)
        keyUp.post(tap: .cghidEventTap)
        return (.ok, nil, nil)
    }

    // MARK: - Input (trackpad & keyboard)

    func executeInput(_ input: RemoteInputPayload) {
        switch input.kind {
        case .move:
            let current = CGEvent(source: nil)?.location ?? .zero
            let target = clampToActiveDisplays(
                CGPoint(
                    x: current.x + CGFloat(input.dx ?? 0),
                    y: current.y + CGFloat(input.dy ?? 0)
                )
            )
            let type: CGEventType = isPrimaryButtonDown ? .leftMouseDragged : .mouseMoved
            CGEvent(
                mouseEventSource: nil,
                mouseType: type,
                mouseCursorPosition: target,
                mouseButton: .left
            )?.post(tap: .cghidEventTap)

        case .click:
            let location = CGEvent(source: nil)?.location ?? .zero
            let button = input.button ?? .left
            let (downType, upType, cgButton) = mouseEventTypes(for: button)
            let count = max(1, min(3, input.count ?? 1))
            for clickIndex in 1...count {
                if let down = CGEvent(
                    mouseEventSource: nil,
                    mouseType: downType,
                    mouseCursorPosition: location,
                    mouseButton: cgButton
                ) {
                    down.setIntegerValueField(.mouseEventClickState, value: Int64(clickIndex))
                    down.post(tap: .cghidEventTap)
                }
                if let up = CGEvent(
                    mouseEventSource: nil,
                    mouseType: upType,
                    mouseCursorPosition: location,
                    mouseButton: cgButton
                ) {
                    up.setIntegerValueField(.mouseEventClickState, value: Int64(clickIndex))
                    up.post(tap: .cghidEventTap)
                }
            }

        case .mouseDown:
            let location = CGEvent(source: nil)?.location ?? .zero
            let button = input.button ?? .left
            if button == .left {
                isPrimaryButtonDown = true
            }
            let (downType, _, cgButton) = mouseEventTypes(for: button)
            CGEvent(
                mouseEventSource: nil,
                mouseType: downType,
                mouseCursorPosition: location,
                mouseButton: cgButton
            )?.post(tap: .cghidEventTap)

        case .mouseUp:
            let location = CGEvent(source: nil)?.location ?? .zero
            let button = input.button ?? .left
            if button == .left {
                isPrimaryButtonDown = false
            }
            let (_, upType, cgButton) = mouseEventTypes(for: button)
            CGEvent(
                mouseEventSource: nil,
                mouseType: upType,
                mouseCursorPosition: location,
                mouseButton: cgButton
            )?.post(tap: .cghidEventTap)

        case .scroll:
            let dx = Int32(clamping: input.dx ?? 0)
            let dy = Int32(clamping: input.dy ?? 0)
            CGEvent(
                scrollWheelEvent2Source: nil,
                units: .pixel,
                wheelCount: 2,
                wheel1: dy,
                wheel2: dx,
                wheel3: 0
            )?.post(tap: .cghidEventTap)

        case .text:
            guard let text = input.text, !text.isEmpty else { return }
            let units = Array(text.utf16)
            var index = 0
            while index < units.count {
                var end = min(index + 16, units.count)
                // Avoid splitting a UTF-16 surrogate pair across events.
                if end < units.count, end > index + 1,
                   (0xD800...0xDBFF).contains(units[end - 1]) {
                    end -= 1
                }
                let slice = Array(units[index..<end])
                slice.withUnsafeBufferPointer { buffer in
                    guard let pointer = buffer.baseAddress else { return }
                    if let keyDown = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: true) {
                        keyDown.keyboardSetUnicodeString(
                            stringLength: buffer.count,
                            unicodeString: pointer
                        )
                        keyDown.post(tap: .cghidEventTap)
                    }
                    if let keyUp = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: false) {
                        keyUp.keyboardSetUnicodeString(
                            stringLength: buffer.count,
                            unicodeString: pointer
                        )
                        keyUp.post(tap: .cghidEventTap)
                    }
                }
                index = end
            }

        case .key:
            guard let key = input.key else { return }
            let keyCode = MacRemoteKeyMap.keyCode(for: key)
            var flags: CGEventFlags = []
            for modifier in input.modifiers ?? [] {
                switch modifier {
                case .cmd: flags.insert(.maskCommand)
                case .shift: flags.insert(.maskShift)
                case .opt: flags.insert(.maskAlternate)
                case .ctrl: flags.insert(.maskControl)
                }
            }
            _ = postKeyCombo(keyCode: keyCode, flags: flags)
        }
    }

    private func mouseEventTypes(
        for button: RemoteMouseButton
    ) -> (CGEventType, CGEventType, CGMouseButton) {
        switch button {
        case .left:
            return (.leftMouseDown, .leftMouseUp, .left)
        case .right:
            return (.rightMouseDown, .rightMouseUp, .right)
        }
    }

    private func clampToActiveDisplays(_ point: CGPoint) -> CGPoint {
        var displayCount: UInt32 = 0
        CGGetActiveDisplayList(0, nil, &displayCount)
        guard displayCount > 0 else { return point }
        var displays = [CGDirectDisplayID](repeating: 0, count: Int(displayCount))
        CGGetActiveDisplayList(displayCount, &displays, &displayCount)
        var union = CGRect.null
        for display in displays.prefix(Int(displayCount)) {
            union = union.union(CGDisplayBounds(display))
        }
        guard !union.isNull else { return point }
        let maxX = max(union.minX, union.maxX - 1)
        let maxY = max(union.minY, union.maxY - 1)
        return CGPoint(
            x: min(max(point.x, union.minX), maxX),
            y: min(max(point.y, union.minY), maxY)
        )
    }

    // MARK: - Actions

    func executeAction(
        _ action: ResolvedRemoteAction
    ) async -> (status: RemoteResultStatus, output: String?, exitCode: Int?) {
        switch action {
        case .shortcut(let name):
            return await Self.runProcess(
                executableURL: URL(fileURLWithPath: "/usr/bin/shortcuts"),
                arguments: ["run", name]
            )
        case .app(let target):
            return await Self.runProcess(
                executableURL: URL(fileURLWithPath: "/usr/bin/open"),
                arguments: ["-a", target]
            )
        case .script(let command), .rawShell(let command):
            return await Self.runProcess(
                executableURL: URL(fileURLWithPath: "/bin/zsh"),
                arguments: ["-c", command]
            )
        }
    }

    // MARK: - Process runner

    nonisolated private static func runProcess(
        executableURL: URL,
        arguments: [String],
        timeout: TimeInterval = MacRemoteExecutor.processTimeout
    ) async -> (status: RemoteResultStatus, output: String?, exitCode: Int?) {
        await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let process = Process()
                process.executableURL = executableURL
                process.arguments = arguments

                let pipe = Pipe()
                process.standardOutput = pipe
                process.standardError = pipe
                process.standardInput = FileHandle.nullDevice

                let state = ProcessRunState()
                let readerGroup = DispatchGroup()
                readerGroup.enter()

                let readHandle = pipe.fileHandleForReading
                DispatchQueue.global(qos: .utility).async {
                    var buffer = Data()
                    while true {
                        let chunk = readHandle.availableData
                        if chunk.isEmpty { break }
                        if buffer.count < maxCapturedOutputBytes {
                            let remaining = maxCapturedOutputBytes - buffer.count
                            buffer.append(chunk.prefix(remaining))
                        }
                    }
                    state.setOutput(buffer)
                    readerGroup.leave()
                }

                let timeoutItem = DispatchWorkItem {
                    state.markTimedOut()
                    if process.isRunning {
                        process.terminate()
                        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 1.0) {
                            if process.isRunning {
                                kill(process.processIdentifier, SIGKILL)
                            }
                        }
                    }
                }
                state.setTimeoutItem(timeoutItem)

                process.terminationHandler = { terminated in
                    state.cancelTimeout()
                    readerGroup.wait()
                    try? readHandle.close()

                    if state.didTimeOut {
                        state.resumeOnce(
                            continuation,
                            value: (.failed, "Timed out after 30 seconds", nil)
                        )
                        return
                    }

                    let rawOutput = String(decoding: state.capturedOutput, as: UTF8.self)
                    let truncated = MacRemoteOutput.truncateUTF8(rawOutput, maxBytes: 4096)
                    let exitCodeValue = Int(terminated.terminationStatus)
                    let clampedExitCode = (-255...255).contains(exitCodeValue) ? exitCodeValue : nil
                    let status: RemoteResultStatus =
                        (terminated.terminationReason == .exit && terminated.terminationStatus == 0)
                        ? .ok
                        : .failed
                    state.resumeOnce(
                        continuation,
                        value: (status, truncated, clampedExitCode)
                    )
                }

                do {
                    try process.run()
                    try? pipe.fileHandleForWriting.close()
                    DispatchQueue.global(qos: .utility).asyncAfter(
                        deadline: .now() + timeout,
                        execute: timeoutItem
                    )
                } catch {
                    state.cancelTimeout()
                    try? pipe.fileHandleForWriting.close()
                    try? readHandle.close()
                    readerGroup.wait()
                    state.resumeOnce(
                        continuation,
                        value: (.failed, MacRemoteOutput.truncateUTF8(error.localizedDescription), nil)
                    )
                }
            }
        }
    }
}

private final class ProcessRunState: @unchecked Sendable {
    private let lock = NSLock()
    private var output = Data()
    private var timedOut = false
    private var resumed = false
    private var timeoutItem: DispatchWorkItem?

    var didTimeOut: Bool {
        lock.withLock { timedOut }
    }

    var capturedOutput: Data {
        lock.withLock { output }
    }

    func setOutput(_ data: Data) {
        lock.withLock { output = data }
    }

    func markTimedOut() {
        lock.withLock { timedOut = true }
    }

    func setTimeoutItem(_ item: DispatchWorkItem) {
        lock.withLock { timeoutItem = item }
    }

    func cancelTimeout() {
        let item = lock.withLock { () -> DispatchWorkItem? in
            let current = timeoutItem
            timeoutItem = nil
            return current
        }
        item?.cancel()
    }

    func resumeOnce(
        _ continuation: CheckedContinuation<(status: RemoteResultStatus, output: String?, exitCode: Int?), Never>,
        value: (status: RemoteResultStatus, output: String?, exitCode: Int?)
    ) {
        let shouldResume = lock.withLock { () -> Bool in
            guard !resumed else { return false }
            resumed = true
            return true
        }
        if shouldResume {
            continuation.resume(returning: value)
        }
    }
}
