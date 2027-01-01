import Foundation
import AirBridgeCore

extension AppController {
    // MARK: Mac Remote

    func refreshAccessibilityStatus() {
        let granted = remoteExecutor.isAccessibilityGranted()
        if accessibilityGranted != granted {
            accessibilityGranted = granted
            pushRemoteCapabilitiesIfConnected()
        }
    }

    func requestAccessibilityPermission() {
        remoteExecutor.promptForAccessibility()
        refreshAccessibilityStatus()
    }

    func addRemoteAction(_ action: MacRemoteActionConfig) {
        macRemotePolicy.actions.append(action)
    }

    func removeRemoteAction(id: UUID) {
        macRemotePolicy.actions.removeAll { $0.id == id }
    }

    func updateRemoteAction(_ action: MacRemoteActionConfig) {
        guard let index = macRemotePolicy.actions.firstIndex(where: { $0.id == action.id }) else {
            return
        }
        macRemotePolicy.actions[index] = action
    }

    func persistMacRemotePolicy() {
        guard let data = try? JSONEncoder().encode(macRemotePolicy) else { return }
        defaults.set(data, forKey: PreferenceKey.macRemotePolicy)
    }

    func pushRemoteCapabilitiesIfConnected() {
        guard activeControlSession != nil || relayPeer != nil || blePeer != nil else { return }
        let payload = macRemotePolicy.capabilities(accessibilityGranted: accessibilityGranted)
        Task { [weak self] in
            try? await self?.send(.remoteCapabilities(payload))
        }
    }

    func pushRemoteCapabilities(via transport: ActiveTransport) {
        let granted = remoteExecutor.isAccessibilityGranted()
        if accessibilityGranted != granted {
            accessibilityGranted = granted
        }
        let payload = macRemotePolicy.capabilities(accessibilityGranted: granted)
        let envelope = ControlEnvelope(payload: .remoteCapabilities(payload))
        Task { [weak self] in
            guard let self else { return }
            switch transport {
            case .lan:
                try? await self.activeControlSession?.connection.send(envelope)
            case .relay:
                if let relay = self.relayTransport, await relay.isConnected {
                    try? await relay.send(envelope)
                }
            case .bluetooth:
                if let ble = self.bleTransport, ble.isConnected {
                    try? await ble.send(envelope)
                }
            }
        }
    }

    func handleRemoteSystemControl(
        _ payload: RemoteSystemControlPayload,
        sourceIsLan: Bool,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        let granted = remoteExecutor.isAccessibilityGranted()
        if accessibilityGranted != granted {
            accessibilityGranted = granted
            pushRemoteCapabilitiesIfConnected()
        }
        let decision = MacRemotePolicy.evaluateSystemControl(
            payload.command,
            config: macRemotePolicy,
            isLan: sourceIsLan,
            accessibilityGranted: granted
        )
        switch decision {
        case .allow:
            let requestId = payload.requestId
            let command = payload.command
            Task { [weak self] in
                guard let self else { return }
                let result = await self.remoteExecutor.executeSystemControl(command)
                try? await self.send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: result.status,
                    output: result.output,
                    exitCode: result.exitCode
                )))
            }
        case .reject(let status, let message):
            try? await reply(ControlEnvelope(payload: .remoteResult(RemoteResultPayload(
                requestId: payload.requestId,
                status: status,
                output: MacRemoteOutput.truncateUTF8(message)
            ))))
        case .requireApproval(let title, let detail):
            await enqueueRemoteApproval(
                requestId: payload.requestId,
                title: title,
                detail: detail,
                operation: .systemControl(payload.command),
                reply: reply
            )
        }
    }

    func handleRemoteInput(_ payload: RemoteInputPayload, sourceIsLan: Bool) {
        if let rejection = MacRemotePolicy.evaluateInput(
            payload,
            config: macRemotePolicy,
            isLan: sourceIsLan,
            accessibilityGranted: accessibilityGranted
        ) {
            if rejection == .permissionRequired {
                refreshAccessibilityStatus()
            }
            return
        }
        remoteExecutor.executeInput(payload)
    }

    func handleRemoteActionRun(
        _ payload: RemoteActionRunPayload,
        sourceIsLan: Bool,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        let (resolved, decision) = MacRemotePolicy.evaluateActionRun(
            payload,
            config: macRemotePolicy,
            isLan: sourceIsLan
        )
        switch decision {
        case .allow:
            guard let resolved else { return }
            let requestId = payload.requestId
            Task { [weak self] in
                guard let self else { return }
                let result = await self.remoteExecutor.executeAction(resolved)
                try? await self.send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: result.status,
                    output: result.output,
                    exitCode: result.exitCode
                )))
            }
        case .reject(let status, let message):
            try? await reply(ControlEnvelope(payload: .remoteResult(RemoteResultPayload(
                requestId: payload.requestId,
                status: status,
                output: MacRemoteOutput.truncateUTF8(message)
            ))))
        case .requireApproval(let title, let detail):
            guard let resolved else { return }
            await enqueueRemoteApproval(
                requestId: payload.requestId,
                title: title,
                detail: detail,
                operation: .action(resolved),
                reply: reply
            )
        }
    }

    private func enqueueRemoteApproval(
        requestId: UUID,
        title: String,
        detail: String,
        operation: PendingRemoteOperation,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        guard !pendingRemoteApprovals.contains(where: { $0.requestId == requestId }) else {
            try? await reply(ControlEnvelope(payload: .remoteResult(RemoteResultPayload(
                requestId: requestId,
                status: .awaitingApproval
            ))))
            return
        }

        let entry = PendingRemoteApproval(
            requestId: requestId,
            title: title,
            detail: detail,
            operation: operation
        )
        pendingRemoteApprovals.append(entry)
        try? await reply(ControlEnvelope(payload: .remoteResult(RemoteResultPayload(
            requestId: requestId,
            status: .awaitingApproval
        ))))
        guard pendingRemoteApprovals.contains(where: { $0.requestId == requestId }) else { return }
        let timeoutTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(Self.remoteApprovalTimeout))
            guard !Task.isCancelled, let self else { return }
            self.remoteApprovalTimeouts[requestId] = nil
            await self.resolveRemoteApproval(requestId, allowed: false)
        }
        remoteApprovalTimeouts[requestId] = timeoutTask
        showNextRemoteApproval()
    }

    private func showNextRemoteApproval() {
        guard let head = pendingRemoteApprovals.first else {
            remoteApprovalHUD.hide()
            return
        }
        remoteApprovalHUD.show(
            phoneName: peerName ?? "Your phone",
            title: head.title,
            detail: head.detail,
            onAllow: { [weak self] in
                Task { await self?.resolveRemoteApproval(head.requestId, allowed: true) }
            },
            onDeny: { [weak self] in
                Task { await self?.resolveRemoteApproval(head.requestId, allowed: false) }
            }
        )
    }

    private func resolveRemoteApproval(_ requestId: UUID, allowed: Bool) async {
        guard let index = pendingRemoteApprovals.firstIndex(where: { $0.requestId == requestId }) else {
            return
        }
        let entry = pendingRemoteApprovals.remove(at: index)
        remoteApprovalTimeouts.removeValue(forKey: requestId)?.cancel()
        showNextRemoteApproval()

        guard allowed else {
            try? await send(.remoteResult(RemoteResultPayload(
                requestId: requestId,
                status: .denied,
                output: "Denied on Mac"
            )))
            return
        }

        let result: (status: RemoteResultStatus, output: String?, exitCode: Int?)
        switch entry.operation {
        case .systemControl(let command):
            guard macRemotePolicy.enabled, macRemotePolicy.quickControlsEnabled else {
                try? await send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: .disabled,
                    output: "Mac Remote quick controls are disabled"
                )))
                return
            }
            result = await remoteExecutor.executeSystemControl(command)
        case .action(let resolved):
            guard macRemotePolicy.enabled, macRemotePolicy.actionsEnabled else {
                try? await send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: .disabled,
                    output: "Mac Remote actions are disabled"
                )))
                return
            }
            if case .rawShell = resolved, !macRemotePolicy.rawShellEnabled {
                try? await send(.remoteResult(RemoteResultPayload(
                    requestId: requestId,
                    status: .disabled,
                    output: "Raw shell commands are disabled"
                )))
                return
            }
            result = await remoteExecutor.executeAction(resolved)
        }

        try? await send(.remoteResult(RemoteResultPayload(
            requestId: requestId,
            status: result.status,
            output: result.output,
            exitCode: result.exitCode
        )))
    }

    func clearRemoteApprovals() {
        for task in remoteApprovalTimeouts.values {
            task.cancel()
        }
        remoteApprovalTimeouts.removeAll()
        pendingRemoteApprovals.removeAll()
        remoteApprovalHUD.hide()
    }

    func send(_ payload: PacketPayload) async throws {
        try await send(ControlEnvelope(payload: payload))
    }

    /// Routes an envelope according to `transportMode`.
    /// In `.auto` mode, priority is LAN mTLS > Relay > Bluetooth.
    func send(_ envelope: ControlEnvelope) async throws {
        switch transportMode {
        case .auto:
            if let session = activeControlSession {
                try await session.connection.send(envelope)
                return
            }
            try await sendOffLan(envelope)
        case .lan:
            guard let session = activeControlSession else {
                throw AppError.notConnected
            }
            try await session.connection.send(envelope)
        case .relay:
            guard let relay = relayTransport, await relay.isConnected else {
                throw AppError.notConnected
            }
            try await relay.send(envelope)
        case .bluetooth:
            guard let ble = bleTransport, ble.isConnected else {
                throw AppError.notConnected
            }
            try await ble.send(envelope)
        }
    }

    /// Sends over the blind relay or nearby Bluetooth session (no LAN), honoring `transportMode`.
    func sendOffLan(_ envelope: ControlEnvelope) async throws {
        switch transportMode {
        case .auto:
            if let relay = relayTransport, await relay.isConnected {
                try await relay.send(envelope)
                return
            }
            if let ble = bleTransport, ble.isConnected {
                try await ble.send(envelope)
                return
            }
        case .relay:
            if let relay = relayTransport, await relay.isConnected {
                try await relay.send(envelope)
                return
            }
        case .bluetooth:
            if let ble = bleTransport, ble.isConnected {
                try await ble.send(envelope)
                return
            }
        case .lan:
            break
        }
        throw AppError.notConnected
    }
}
