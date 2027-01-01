import AppKit
import Foundation
import AirBridgeCore

extension AppController {
    // MARK: Clipboard

    func configureCallbacks() {
        clipboardMonitor.onChange = { [weak self] text in
            guard let self, self.clipboardSyncEnabled else { return }
            self.recordClipboardText(text, direction: .outgoing)
            Task { try? await self.send(.clipboardSet(ClipboardSetPayload(text: text))) }
        }

        clipboardMonitor.onImageChange = { [weak self] data in
            guard let self, self.clipboardSyncEnabled else { return }
            self.sendClipboardImageData(data, cachedURL: nil, recordInHistory: true)
        }

        notificationBridge.onReply = { [weak self] key, text in
            guard let self else { return }
            Task {
                try? await self.send(.notificationReply(NotificationReplyPayload(key: key, text: text)))
            }
        }

        notificationBridge.onDismiss = { [weak self] key in
            guard let self else { return }
            self.notifications.dismiss(key: key)
            self.forwardDismiss(key: key)
        }

        notificationBridge.onOpenFile = { [weak self] url in
            _ = self
            NSWorkspace.shared.open(url)
        }

        notificationBridge.onRevealFile = { [weak self] url in
            _ = self
            NSWorkspace.shared.activateFileViewerSelecting([url])
        }
    }

    func handleRemoteClipboard(_ payload: ClipboardSetPayload) {
        guard clipboardSyncEnabled, payload.hasValidHash() else { return }
        clipboardMonitor.applyRemote(payload.text)
        recordClipboardText(payload.text, direction: .incoming)

        if autoCopyOtp, let otp = OtpExtractor.extract(from: payload.text) {
            let pasteboard = SystemClipboardPasteboard()
            pasteboard.writeString(otp)
            clipboardMonitor.echoGuard.record(otp)
        }
    }

    /// Sends whatever is on the clipboard now. Unlike automatic sync this includes private content,
    /// because the user asked for it, but private content stays out of the history.
    func sendClipboard() {
        let pasteboard = SystemClipboardPasteboard()
        let isPrivate = pasteboard.isPrivate
        if let text = pasteboard.readString(), !text.isEmpty {
            clipboardMonitor.echoGuard.record(text)
            if !isPrivate {
                recordClipboardText(text, direction: .outgoing)
            }
            Task { try? await self.send(.clipboardSet(ClipboardSetPayload(text: text))) }
            return
        }
        if let imageData = pasteboard.readImagePNG(), !imageData.isEmpty {
            guard imageData.count <= ClipboardMonitor.maxClipboardImageBytes else {
                lastError = "Clipboard image exceeds 10 MiB limit"
                return
            }
            clipboardMonitor.echoGuard.record(hash: SHA256Hash.hex(imageData))
            sendClipboardImageData(imageData, cachedURL: nil, recordInHistory: !isPrivate)
            return
        }
        lastError = "The clipboard is empty"
    }

    // MARK: Clipboard history & images

    func copyHistoryEntry(_ entry: ClipboardHistoryEntry) {
        pruneClipboardHistory()
        guard let current = clipboardHistory.first(where: { $0.id == entry.id }),
              !current.isExpired()
        else { return }
        switch current.kind {
        case .text, .otp:
            guard let text = current.text, !text.isEmpty else { return }
            clipboardMonitor.echoGuard.record(text)
            SystemClipboardPasteboard().writeString(text)
        case .image:
            guard let url = current.imageURL,
                  let data = try? Data(contentsOf: url),
                  !data.isEmpty
            else { return }
            clipboardMonitor.echoGuard.record(hash: SHA256Hash.hex(data))
            SystemClipboardPasteboard().writeImagePNG(data)
        }
    }

    func sendHistoryEntry(_ entry: ClipboardHistoryEntry) {
        pruneClipboardHistory()
        guard let current = clipboardHistory.first(where: { $0.id == entry.id }),
              !current.isExpired()
        else { return }
        switch current.kind {
        case .text, .otp:
            guard let text = current.text, !text.isEmpty else { return }
            clipboardMonitor.echoGuard.record(text)
            Task { try? await self.send(.clipboardSet(ClipboardSetPayload(text: text))) }
        case .image:
            guard let url = current.imageURL,
                  let data = try? Data(contentsOf: url),
                  !data.isEmpty
            else { return }
            sendClipboardImageData(data, cachedURL: url, recordInHistory: false)
        }
    }

    func togglePinHistoryEntry(_ entry: ClipboardHistoryEntry) {
        pruneClipboardHistory()
        guard let index = clipboardHistory.firstIndex(where: { $0.id == entry.id }) else { return }
        clipboardHistory[index].pinned.toggle()
    }

    func clearClipboardHistory() {
        clipboardHistory.removeAll()
        pruneClipboardCache()
    }

    func pruneClipboardHistory(now: Date = Date()) {
        let before = clipboardHistory.count
        clipboardHistory.removeAll { $0.isExpired(now: now) }
        if clipboardHistory.count != before {
            pruneClipboardCache()
        }
    }

    private func recordClipboardText(_ text: String, direction: ClipboardHistoryEntry.Direction) {
        let now = Date()
        pruneClipboardHistory(now: now)
        let otp = OtpExtractor.extract(from: text)
        let kind: ClipboardHistoryEntry.Kind = otp != nil ? .otp : .text
        let storedText = otp ?? text
        let expiresAt = otp != nil ? now.addingTimeInterval(Self.otpExpirySeconds) : nil

        var preservedPin = false
        if let existingIndex = clipboardHistory.firstIndex(where: {
            $0.kind == kind && $0.text == storedText
        }) {
            preservedPin = clipboardHistory[existingIndex].pinned
            clipboardHistory.remove(at: existingIndex)
        }

        let entry = ClipboardHistoryEntry(
            kind: kind,
            direction: direction,
            text: storedText,
            createdAt: now,
            expiresAt: expiresAt,
            pinned: preservedPin
        )
        insertClipboardHistoryEntry(entry)
    }

    func recordClipboardImage(url: URL, direction: ClipboardHistoryEntry.Direction) {
        let now = Date()
        pruneClipboardHistory(now: now)
        let entry = ClipboardHistoryEntry(
            kind: .image,
            direction: direction,
            imageURL: url,
            createdAt: now
        )
        insertClipboardHistoryEntry(entry)
        pruneClipboardCache()
    }

    private func insertClipboardHistoryEntry(_ entry: ClipboardHistoryEntry) {
        clipboardHistory.insert(entry, at: 0)
        while clipboardHistory.count > Self.maxClipboardHistoryItems {
            if let evictIndex = clipboardHistory.lastIndex(where: { !$0.pinned }) {
                clipboardHistory.remove(at: evictIndex)
            } else {
                clipboardHistory.removeLast()
            }
        }
    }

    private func writeClipboardImageToCache(_ data: Data, prefix: String = "clip") -> URL? {
        try? FileManager.default.createDirectory(
            at: clipboardCacheDirectory,
            withIntermediateDirectories: true
        )
        let filename = "\(prefix)-\(Self.nowMillis())-\(UUID().uuidString.prefix(8).lowercased()).png"
        let url = clipboardCacheDirectory.appendingPathComponent(filename)
        do {
            try data.write(to: url, options: .atomic)
            return url
        } catch {
            return nil
        }
    }

    func moveOrCopyToClipboardCache(_ sourceURL: URL, transferId: UUID) -> URL {
        try? FileManager.default.createDirectory(
            at: clipboardCacheDirectory,
            withIntermediateDirectories: true
        )
        let destination = clipboardCacheDirectory
            .appendingPathComponent("clip-\(transferId.uuidString.lowercased()).png")
        let fm = FileManager.default
        if fm.fileExists(atPath: destination.path) {
            try? fm.removeItem(at: destination)
        }
        do {
            try fm.moveItem(at: sourceURL, to: destination)
            return destination
        } catch {
            if (try? fm.copyItem(at: sourceURL, to: destination)) != nil {
                try? fm.removeItem(at: sourceURL)
                return destination
            }
            return sourceURL
        }
    }

    private func pruneClipboardCache() {
        let fm = FileManager.default
        let referenced = Set(clipboardHistory.compactMap { $0.imageURL?.standardizedFileURL.path })
        guard let urls = try? fm.contentsOfDirectory(
            at: clipboardCacheDirectory,
            includingPropertiesForKeys: [.contentModificationDateKey],
            options: [.skipsHiddenFiles]
        ) else { return }

        let unreferenced = urls
            .filter { !referenced.contains($0.standardizedFileURL.path) }
            .sorted { lhs, rhs in
                let lDate = (try? lhs.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                let rDate = (try? rhs.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                return lDate > rDate
            }

        let allowedUnreferenced = max(0, Self.maxClipboardCacheImages - referenced.count)
        if unreferenced.count > allowedUnreferenced {
            for url in unreferenced.dropFirst(allowedUnreferenced) {
                try? fm.removeItem(at: url)
            }
        }
    }

    private func sendClipboardImageData(
        _ data: Data,
        cachedURL: URL?,
        recordInHistory: Bool
    ) {
        guard !data.isEmpty, data.count <= ClipboardMonitor.maxClipboardImageBytes else { return }
        Task { [weak self] in
            guard let self else { return }
            let lanSession: ControlSession?
            let relaySession: RelayClientTransport?
            switch self.transportMode {
            case .auto:
                lanSession = self.activeControlSession
                if lanSession == nil, let relay = self.relayTransport, await relay.isConnected {
                    relaySession = relay
                } else {
                    relaySession = nil
                }
            case .lan:
                lanSession = self.activeControlSession
                relaySession = nil
            case .relay:
                lanSession = nil
                if let relay = self.relayTransport, await relay.isConnected {
                    relaySession = relay
                } else {
                    relaySession = nil
                }
            case .bluetooth:
                lanSession = nil
                relaySession = nil
            }

            // Image clipboard is LAN/Relay only; skip silently on BLE-only or offline.
            guard lanSession != nil || relaySession != nil else { return }

            let fileURL: URL
            if let cachedURL, FileManager.default.fileExists(atPath: cachedURL.path) {
                fileURL = cachedURL
            } else if let written = self.writeClipboardImageToCache(data, prefix: "clip-out") {
                fileURL = written
            } else {
                return
            }

            if recordInHistory {
                self.recordClipboardImage(url: fileURL, direction: .outgoing)
            }

            let sha256 = SHA256Hash.hex(data)
            let transferId = UUID()
            let fileId = UUID()
            let offered = OfferedFile(
                fileId: fileId,
                name: fileURL.lastPathComponent,
                size: Int64(data.count),
                sha256: sha256
            )
            let urlByFileId = [fileId: fileURL]
            self.clipboardImageTransferIds.insert(transferId)
            self.outgoingClipboardImageTransfers.insert(transferId)

            do {
                if let lanSession {
                    try await self.sendFilesOverLAN(
                        lanSession,
                        transferId: transferId,
                        files: [offered],
                        urlByFileId: urlByFileId,
                        totalBytes: offered.size,
                        purpose: .clipboardImage
                    )
                } else if let relaySession {
                    try await self.sendFilesOverRelay(
                        relaySession,
                        transferId: transferId,
                        files: [offered],
                        urlByFileId: urlByFileId,
                        totalBytes: offered.size,
                        purpose: .clipboardImage
                    )
                }
            } catch {
                self.outgoingPendingFiles[transferId] = nil
                self.activeOutgoingRelayTransfers.remove(transferId)
                self.clipboardImageTransferIds.remove(transferId)
                self.outgoingClipboardImageTransfers.remove(transferId)
                self.yieldRelayIfIdle()
            }
        }
    }

    // MARK: Notifications

    func handleRemoteDismiss(key: String) {
        notifications.dismiss(key: key)
        notificationBridge.removeDelivered(key: key)
    }

    func dismissNotification(_ notification: MirroredNotification) {
        notifications.dismiss(key: notification.key)
        notificationBridge.removeDelivered(key: notification.key)
        forwardDismiss(key: notification.key)
    }

    private func forwardDismiss(key: String) {
        Task { try? await self.send(.notificationDismiss(NotificationDismissPayload(key: key))) }
    }

    func reply(to notification: MirroredNotification, text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, notification.replyable else { return }
        Task {
            try? await self.send(
                .notificationReply(NotificationReplyPayload(key: notification.key, text: trimmed))
            )
        }
    }

    // MARK: Calls

    func handleCallState(_ payload: CallStatePayload) {
        callState.apply(payload)
        switch callState.state {
        case .ringing:
            renderCallHUD()
        case .active:
            callAnswerTimeout?.cancel()
            callAnswerTimeout = nil
            if callActiveSince == nil {
                callActiveSince = Date()
            }
            callHUDSilenced = false
            callHUDAnswering = false
            renderCallHUD()
        case .ended, .none:
            callAnswerTimeout?.cancel()
            callAnswerTimeout = nil
            callHUD.hide()
            callHUDSilenced = false
            callHUDAnswering = false
            callHUDDismissed = false
            callActiveSince = nil
        }
    }

    private func renderCallHUD() {
        let onAction: @MainActor (CallAction) -> Void = { [weak self] action in
            self?.sendCallAction(action)
        }
        let onDismiss: @MainActor () -> Void = { [weak self] in
            self?.callHUDDismissed = true
            self?.callHUD.hide()
        }
        switch callState.state {
        case .ringing:
            callHUD.show(
                callerName: callState.displayName ?? "Unknown caller",
                number: callState.number,
                mode: .ringing(silenced: callHUDSilenced, answering: callHUDAnswering),
                onAction: onAction,
                onDismiss: onDismiss
            )
        case .active:
            guard !callHUDDismissed else {
                callHUD.hide()
                return
            }
            if callActiveSince == nil {
                callActiveSince = Date()
            }
            guard let since = callActiveSince else { return }
            callHUD.show(
                callerName: callState.displayName ?? "Unknown caller",
                number: callState.number,
                mode: .active(since: since),
                onAction: onAction,
                onDismiss: onDismiss
            )
        case .ended, .none:
            callHUD.hide()
        }
    }

    func sendCallAction(_ action: CallAction) {
        guard let payload = callState.action(action) else {
            renderCallHUD()
            return
        }
        switch action {
        case .silence:
            callHUDSilenced = true
            renderCallHUD()
        case .answer:
            callHUDAnswering = true
            renderCallHUD()
            callAnswerTimeout?.cancel()
            callAnswerTimeout = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(8))
                guard !Task.isCancelled, let self else { return }
                guard callState.state == .ringing, callHUDAnswering else { return }
                callHUDAnswering = false
                renderCallHUD()
            }
        case .reject, .hangUp:
            callHUD.hide()
        }
        Task { try? await self.send(.callAction(payload)) }
    }

    // MARK: Quick actions

    var clipboardHttpUrl: String? {
        guard let raw = NSPasteboard.general.string(forType: .string)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
            OpenUrlPayload.isValidHttpUrl(raw)
        else { return nil }
        return raw
    }

    func toggleRingPhone() {
        if isRingingPeer {
            stopRingingPeerState()
            Task { try? await self.send(.ringDevice(RingDevicePayload(action: .stop))) }
            return
        }
        guard status.isConnected else { return }
        isRingingPeer = true
        ringResetTask?.cancel()
        ringResetTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(60))
            guard !Task.isCancelled else { return }
            self?.isRingingPeer = false
            self?.ringResetTask = nil
        }
        Task { [weak self] in
            do {
                try await self?.send(.ringDevice(RingDevicePayload(action: .start)))
            } catch {
                self?.stopRingingPeerState()
                self?.lastError = error.localizedDescription
            }
        }
    }

    func stopRingingPeerState() {
        ringResetTask?.cancel()
        ringResetTask = nil
        if isRingingPeer {
            isRingingPeer = false
        }
    }

    func dismissLastError() {
        lastError = nil
    }
}
