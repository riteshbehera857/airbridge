import AppKit
import Foundation
import UniformTypeIdentifiers
import AirBridgeCore

extension AppController {
    // MARK: Files

    func pickFilesToSend() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        panel.message = "Choose files to send to your phone"
        panel.prompt = "Send"
        if panel.runModal() == .OK {
            sendFiles(panel.urls)
        }
    }

    func handleDroppedFiles(_ providers: [NSItemProvider]) -> Bool {
        let fileProviders = providers.filter {
            $0.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
        }
        guard !fileProviders.isEmpty else { return false }

        let collector = DroppedURLCollector(expected: fileProviders.count) { [weak self] urls in
            Task { @MainActor in self?.sendFiles(urls) }
        }
        for provider in fileProviders {
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) {
                item, _ in
                collector.append(Self.fileURL(from: item))
            }
        }
        return true
    }

    nonisolated private static func fileURL(from item: NSSecureCoding?) -> URL? {
        if let url = item as? URL { return url }
        if let url = item as? NSURL { return url as URL }
        if let data = item as? Data {
            if let url = URL(dataRepresentation: data, relativeTo: nil) { return url }
            if let string = String(data: data, encoding: .utf8) { return URL(string: string) }
        }
        if let string = item as? String { return URL(string: string) }
        return nil
    }

    func sendFiles(
        _ urls: [URL],
        transferId: UUID = UUID(),
        purpose: FileTransferPurpose = .file
    ) {
        guard !urls.isEmpty else { return }
        Task { await self.sendFilesTask(urls, transferId: transferId, purpose: purpose) }
    }

    private func sendFilesTask(
        _ urls: [URL],
        transferId: UUID = UUID(),
        purpose: FileTransferPurpose = .file
    ) async {
        var files: [OfferedFile] = []
        var urlByFileId: [UUID: URL] = [:]

        for url in urls {
            guard let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
                  values.isRegularFile == true
            else { continue }
            let size = Int64(values.fileSize ?? 0)
            let hash = await Task.detached(priority: .userInitiated) {
                FileTransferService.hashFile(at: url)
            }.value
            guard !hash.isEmpty else { continue }
            let fileId = UUID()
            files.append(
                OfferedFile(fileId: fileId, name: url.lastPathComponent, size: size, sha256: hash)
            )
            urlByFileId[fileId] = url
        }

        guard !files.isEmpty else {
            lastError = "No readable files were selected"
            return
        }

        let title = files.count == 1 ? files[0].name : "\(files.count) files"
        let totalBytes = files.reduce(Int64(0)) { $0 + $1.size }
        upsertTransfer(
            TransferItem(
                id: transferId,
                direction: .outgoing,
                title: title,
                state: .accepted,
                filesTotal: files.count,
                totalBytes: totalBytes,
                startedAt: Date()
            )
        )

        let task = Task { [weak self] in
            guard let self else { return }
            defer {
                self.activeTransferTasks[transferId] = nil
                self.activeTransferConnections[transferId] = nil
                self.lastProgressUpdateAt[transferId] = nil
            }
            let maxRetries = Self.transferRetryDelays.count
            var attempt = 0
            while true {
                do {
                    try Task.checkCancellation()
                    if self.cancelledTransferIds.contains(transferId) {
                        throw CancellationError()
                    }
                    try await self.sendFilesAttempt(
                        transferId: transferId,
                        files: files,
                        urlByFileId: urlByFileId,
                        totalBytes: totalBytes,
                        purpose: purpose
                    )
                    return
                } catch is CancellationError {
                    self.cleanupCancelledOutgoing(transferId)
                    return
                } catch {
                    if self.cancelledTransferIds.contains(transferId) {
                        self.cleanupCancelledOutgoing(transferId)
                        return
                    }
                    self.outgoingResponses.removeValue(forKey: transferId)
                    self.outgoingPendingFiles[transferId] = nil
                    self.activeOutgoingRelayTransfers.remove(transferId)
                    self.activeTransferConnections.removeValue(forKey: transferId)?.values.forEach { $0.close() }

                    if self.isRetryableTransferError(error), attempt < maxRetries {
                        let delay = Self.transferRetryDelays[attempt]
                        attempt += 1
                        self.updateTransfer(transferId) {
                            $0.state = .reconnecting(attempt: attempt, maxAttempts: maxRetries)
                            $0.bytesPerSecond = 0
                        }
                        do {
                            try await Task.sleep(for: delay)
                            try Task.checkCancellation()
                            if self.cancelledTransferIds.contains(transferId) {
                                throw CancellationError()
                            }
                            continue
                        } catch is CancellationError {
                            self.cleanupCancelledOutgoing(transferId)
                            return
                        } catch {
                            self.cleanupCancelledOutgoing(transferId)
                            return
                        }
                    }

                    self.updateTransfer(transferId) {
                        $0.state = .failed(error.localizedDescription)
                        $0.bytesPerSecond = 0
                    }
                    self.lastError = error.localizedDescription
                    self.yieldRelayIfIdle()
                    return
                }
            }
        }
        activeTransferTasks[transferId] = task
    }

    private func sendFilesAttempt(
        transferId: UUID,
        files: [OfferedFile],
        urlByFileId: [UUID: URL],
        totalBytes: Int64,
        purpose: FileTransferPurpose = .file
    ) async throws {
        switch transportMode {
        case .auto:
            if let session = await preferredControlSession() {
                try await sendFilesOverLAN(
                    session,
                    transferId: transferId,
                    files: files,
                    urlByFileId: urlByFileId,
                    totalBytes: totalBytes,
                    purpose: purpose
                )
            } else if let relay = relayTransport, await relay.isConnected {
                try await sendFilesOverRelay(
                    relay,
                    transferId: transferId,
                    files: files,
                    urlByFileId: urlByFileId,
                    totalBytes: totalBytes,
                    purpose: purpose
                )
            } else if bleTransport?.isConnected == true {
                throw AppError.transferRejected("File transfer requires Wi-Fi or Relay")
            } else {
                throw AppError.notConnected
            }
        case .lan:
            guard let session = await preferredControlSession() else {
                throw AppError.notConnected
            }
            try await sendFilesOverLAN(
                session,
                transferId: transferId,
                files: files,
                urlByFileId: urlByFileId,
                totalBytes: totalBytes,
                purpose: purpose
            )
        case .relay:
            guard let relay = relayTransport, await relay.isConnected else {
                throw AppError.notConnected
            }
            try await sendFilesOverRelay(
                relay,
                transferId: transferId,
                files: files,
                urlByFileId: urlByFileId,
                totalBytes: totalBytes,
                purpose: purpose
            )
        case .bluetooth:
            if bleTransport?.isConnected == true {
                throw AppError.transferRejected("File transfer requires Wi-Fi or Relay")
            } else {
                throw AppError.notConnected
            }
        }
    }

    private func isRetryableTransferError(_ error: Error) -> Bool {
        if error is CancellationError { return false }
        if let appError = error as? AppError {
            switch appError {
            case .transferRejected, .untrustedPeer:
                return false
            case .notConnected, .peerUnavailable, .listenerUnavailable, .timeout, .notificationUnavailable:
                return true
            }
        }
        if let transferError = error as? FileTransferError {
            switch transferError {
            case .hashMismatch:
                return false
            case .peerRejected(let code):
                return code != BulkTransferErrorCode.hashMismatch.rawValue
            case .badToken, .expiredToken, .unknownTransfer, .unknownFile,
                 .invalidHeaderLength, .invalidAckLength, .noSpace:
                return false
            case .sizeMismatch, .ioFailure:
                return true
            }
        }
        return true
    }

    private func cleanupCancelledOutgoing(_ transferId: UUID) {
        outgoingResponses.removeValue(forKey: transferId)
        outgoingPendingFiles[transferId] = nil
        activeOutgoingRelayTransfers.remove(transferId)
        updateTransfer(transferId) {
            if $0.state != .completed {
                $0.state = .cancelled
                $0.bytesPerSecond = 0
            }
        }
        yieldRelayIfIdle()
    }

    /// The live LAN control session, opening one when a paired phone is discoverable.
    private func preferredControlSession() async -> ControlSession? {
        guard allowsLan else { return nil }
        if let existing = activeControlSession {
            return existing
        }
        return try? await ensureControlSession()
    }

    /// The direct LAN path: control offer/accept, then the bulk 0x02 mTLS channel.
    func sendFilesOverLAN(
        _ session: ControlSession,
        transferId: UUID,
        files: [OfferedFile],
        urlByFileId: [UUID: URL],
        totalBytes: Int64,
        purpose: FileTransferPurpose = .file
    ) async throws {
        let bulkEndpoint = try await endpoint(for: session.peer.deviceId)
        try Task.checkCancellation()
        try await session.connection.send(
            ControlEnvelope(payload: .fileOffer(FileOfferPayload(
                transferId: transferId,
                files: files,
                purpose: purpose
            )))
        )
        updateTransfer(transferId) { $0.state = .awaitingConfirmation }

        let response = try await waitForOutgoingResponse(transferId)
        try Task.checkCancellation()
        let accepted: FileAcceptPayload
        switch response {
        case .accepted(let payload):
            accepted = payload
        case .rejected(let payload):
            throw AppError.transferRejected(payload.reason.rawValue)
        }

        let offeredByFileId = Dictionary(uniqueKeysWithValues: files.map { ($0.fileId, $0) })
        let acceptedTotalBytes = accepted.files.reduce(Int64(0)) {
            $0 + (offeredByFileId[$1.fileId]?.size ?? 0)
        }
        let effectiveTotal = acceptedTotalBytes > 0 ? acceptedTotalBytes : totalBytes
        var initialPerFile: [UUID: Int64] = [:]
        for acceptedFile in accepted.files {
            let fileSize = offeredByFileId[acceptedFile.fileId]?.size ?? 0
            let resume = min(max(0, acceptedFile.resumeOffset ?? 0), fileSize)
            initialPerFile[acceptedFile.fileId] = resume
        }
        lanOutgoingBytes[transferId] = initialPerFile
        defer { lanOutgoingBytes[transferId] = nil }
        let initialBytes = initialPerFile.values.reduce(Int64(0), +)
        let startedAt = Date()

        updateTransfer(transferId) {
            $0.state = .transferring
            $0.filesTotal = accepted.files.count
            $0.filesDone = 0
            $0.bytesTransferred = initialBytes
            $0.totalBytes = effectiveTotal
            $0.bytesPerSecond = 0
            $0.startedAt = startedAt
        }
        outgoingPendingFiles[transferId] = Set(accepted.files.map(\.fileId))

        guard let tlsIdentity else { throw AppError.untrustedPeer }
        let service = fileTransferService
        let trustStore = self.trustStore
        let maxConcurrency = min(Self.maxConcurrentLanFiles, accepted.files.count)
        var nextIndex = 0

        try await withThrowingTaskGroup(of: (UUID, Int64).self) { group in
            func enqueueNext() -> Bool {
                while nextIndex < accepted.files.count {
                    let acceptedFile = accepted.files[nextIndex]
                    nextIndex += 1
                    guard let url = urlByFileId[acceptedFile.fileId],
                          let offered = offeredByFileId[acceptedFile.fileId]
                    else { continue }
                    let fileSize = offered.size
                    let resumeOffset = min(max(0, acceptedFile.resumeOffset ?? 0), fileSize)
                    let fileId = acceptedFile.fileId
                    let token = acceptedFile.transferToken
                    group.addTask { [weak self] in
                        try Task.checkCancellation()
                        let connection = try await TLSClient.connect(
                            host: bulkEndpoint.host,
                            port: bulkEndpoint.port,
                            identity: tlsIdentity,
                            verification: .trusted(trustStore)
                        )
                        let connId = UUID()
                        await MainActor.run { [weak self] in
                            var conns = self?.activeTransferConnections[transferId] ?? [:]
                            conns[connId] = connection
                            self?.activeTransferConnections[transferId] = conns
                        }
                        defer {
                            connection.close()
                            Task { @MainActor [weak self] in
                                self?.activeTransferConnections[transferId]?[connId] = nil
                            }
                        }
                        try await connection.sendChannel(.bulkFile)
                        let onProgress: @Sendable (Int64) -> Void = { [weak self] fileBytes in
                            Task { @MainActor [weak self] in
                                guard let self else { return }
                                var perFile = self.lanOutgoingBytes[transferId] ?? [:]
                                perFile[fileId] = fileBytes
                                self.lanOutgoingBytes[transferId] = perFile
                                let totalDone = perFile.values.reduce(Int64(0), +)
                                self.reportTransferProgress(
                                    transferId,
                                    bytesTransferred: totalDone,
                                    totalBytes: effectiveTotal
                                )
                            }
                        }
                        _ = try await service.sendFile(
                            at: url,
                            transferId: transferId,
                            fileId: fileId,
                            transferToken: token,
                            sha256: offered.sha256,
                            resumeOffset: resumeOffset,
                            over: connection,
                            onProgress: onProgress
                        )
                        return (fileId, fileSize)
                    }
                    return true
                }
                return false
            }

            for _ in 0..<maxConcurrency {
                if !enqueueNext() { break }
            }

            while let (finishedFileId, fileSize) = try await group.next() {
                try Task.checkCancellation()
                var perFile = lanOutgoingBytes[transferId] ?? [:]
                perFile[finishedFileId] = fileSize
                lanOutgoingBytes[transferId] = perFile
                let cumulativeBytes = perFile.values.reduce(Int64(0), +)
                reportTransferProgress(
                    transferId,
                    bytesTransferred: cumulativeBytes,
                    totalBytes: effectiveTotal,
                    force: true
                )
                updateTransfer(transferId) {
                    $0.filesDone += 1
                    if $0.filesDone >= $0.filesTotal, $0.state != .completed {
                        $0.state = .awaitingConfirmation
                        $0.bytesPerSecond = 0
                    }
                }
                _ = enqueueNext()
            }
        }
    }

    /// The relay path: offer/accept as control envelopes, then binary file chunks
    /// sealed into the same E2EE record stream.
    func sendFilesOverRelay(
        _ relay: RelayClientTransport,
        transferId: UUID,
        files: [OfferedFile],
        urlByFileId: [UUID: URL],
        totalBytes: Int64,
        purpose: FileTransferPurpose = .file
    ) async throws {
        activeOutgoingRelayTransfers.insert(transferId)
        try Task.checkCancellation()
        try await relay.send(
            ControlEnvelope(payload: .fileOffer(FileOfferPayload(
                transferId: transferId,
                files: files,
                purpose: purpose
            )))
        )
        updateTransfer(transferId) { $0.state = .awaitingConfirmation }

        let response = try await waitForOutgoingResponse(transferId)
        try Task.checkCancellation()
        let accepted: FileAcceptPayload
        switch response {
        case .accepted(let payload):
            accepted = payload
        case .rejected(let payload):
            throw AppError.transferRejected(payload.reason.rawValue)
        }

        let sizeByFileId = Dictionary(uniqueKeysWithValues: files.map { ($0.fileId, $0.size) })
        let acceptedTotalBytes = accepted.files.reduce(Int64(0)) {
            $0 + (sizeByFileId[$1.fileId] ?? 0)
        }
        let effectiveTotal = acceptedTotalBytes > 0 ? acceptedTotalBytes : totalBytes
        let initialResumedBytes = accepted.files.reduce(Int64(0)) { total, file in
            let fileSize = sizeByFileId[file.fileId] ?? 0
            let resume = min(max(0, file.resumeOffset ?? 0), fileSize)
            return total + resume
        }
        let startedAt = Date()

        updateTransfer(transferId) {
            $0.state = .transferring
            $0.filesTotal = accepted.files.count
            $0.filesDone = 0
            $0.bytesTransferred = initialResumedBytes
            $0.totalBytes = effectiveTotal
            $0.bytesPerSecond = 0
            $0.startedAt = startedAt
        }
        outgoingPendingFiles[transferId] = Set(accepted.files.map(\.fileId))

        var completedBytes: Int64 = 0
        for acceptedFile in accepted.files {
            try Task.checkCancellation()
            guard let url = urlByFileId[acceptedFile.fileId] else { continue }
            let fileSize = sizeByFileId[acceptedFile.fileId] ?? 0
            let resumeOffset = (acceptedFile.resumeOffset ?? 0)
            let safeResume = (resumeOffset > 0 && resumeOffset < fileSize) ? resumeOffset : 0
            try await sendRelayFile(
                at: url,
                transferId: transferId,
                fileId: acceptedFile.fileId,
                resumeOffset: safeResume,
                over: relay,
                baseBytes: completedBytes,
                totalBytes: effectiveTotal
            )
            completedBytes += fileSize
            updateTransfer(transferId) {
                $0.filesDone += 1
                if $0.filesDone >= $0.filesTotal, $0.state != .completed {
                    $0.state = .awaitingConfirmation
                    $0.bytesPerSecond = 0
                }
            }
        }
    }

    private func sendRelayFile(
        at url: URL,
        transferId: UUID,
        fileId: UUID,
        resumeOffset: Int64 = 0,
        over relay: RelayClientTransport,
        baseBytes: Int64,
        totalBytes: Int64
    ) async throws {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        let size = (attributes[.size] as? NSNumber)?.uint64Value ?? 0
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }

        var offset: UInt64 = 0
        if resumeOffset > 0, UInt64(resumeOffset) < size {
            try handle.seek(toOffset: UInt64(resumeOffset))
            offset = UInt64(resumeOffset)
        }

        var inFlightWindows: [(nonce: String, waiter: RelayPongWaiter)] = []
        var chunksSincePing = 0
        defer {
            for (nonce, waiter) in inFlightWindows {
                pendingRelayPongs.removeValue(forKey: nonce)
                waiter.resolve(with: .failure(CancellationError()))
            }
        }

        while true {
            try Task.checkCancellation()
            let data = try handle.read(upToCount: RelayFileChunk.sendChunkBytes) ?? Data()
            if data.isEmpty, offset < size {
                throw FileTransferError.sizeMismatch(
                    expected: Int64(size),
                    actual: Int64(offset)
                )
            }
            let isLast = offset + UInt64(data.count) >= size
            let chunk = try RelayFileChunk(
                transferId: transferId,
                fileId: fileId,
                offset: offset,
                isLastChunk: isLast,
                data: data
            )
            try await relay.sendRawPayload(chunk.encode())
            offset += UInt64(data.count)
            reportTransferProgress(
                transferId,
                bytesTransferred: baseBytes + Int64(offset),
                totalBytes: totalBytes,
                force: isLast
            )
            chunksSincePing += 1
            if !isLast, chunksSincePing >= Self.relayWindowChunks {
                chunksSincePing = 0
                relayWindowCounter &+= 1
                let nonce = "rw-\(relayWindowCounter)"
                let waiter = RelayPongWaiter()
                pendingRelayPongs[nonce] = waiter
                do {
                    try await relay.send(
                        ControlEnvelope(payload: .ping(PingPayload(nonce: nonce)))
                    )
                } catch {
                    pendingRelayPongs.removeValue(forKey: nonce)
                    waiter.resolve(with: .failure(error))
                    throw error
                }
                inFlightWindows.append((nonce: nonce, waiter: waiter))
                while inFlightWindows.count >= Self.relayMaxInFlightWindows {
                    try Task.checkCancellation()
                    let oldest = inFlightWindows.removeFirst()
                    try await awaitRelayPong(nonce: oldest.nonce, waiter: oldest.waiter)
                }
            }
            if isLast { break }
        }
        while !inFlightWindows.isEmpty {
            try Task.checkCancellation()
            let oldest = inFlightWindows.removeFirst()
            try await awaitRelayPong(nonce: oldest.nonce, waiter: oldest.waiter)
        }
    }

    private func awaitRelayPong(nonce: String, waiter: RelayPongWaiter) async throws {
        try Task.checkCancellation()
        if waiter.resolved {
            if let error = waiter.error { throw error }
            return
        }
        waiter.timeoutTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: Self.relayPongTimeout)
            guard !Task.isCancelled else { return }
            self?.pendingRelayPongs.removeValue(forKey: nonce)?.resolve(with: .failure(AppError.timeout))
        }
        defer {
            waiter.timeoutTask?.cancel()
            waiter.timeoutTask = nil
            pendingRelayPongs.removeValue(forKey: nonce)
        }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                if waiter.resolved {
                    if let error = waiter.error {
                        continuation.resume(throwing: error)
                    } else {
                        continuation.resume()
                    }
                } else if Task.isCancelled {
                    waiter.resolve(with: .failure(CancellationError()))
                    continuation.resume(throwing: CancellationError())
                } else {
                    waiter.continuation = continuation
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in
                self?.pendingRelayPongs.removeValue(forKey: nonce)?.resolve(with: .failure(CancellationError()))
            }
        }
    }

    func handleRelayBinaryPayload(_ data: Data, peer: TrustedPeer) async {
        let chunk: RelayFileChunk
        do {
            chunk = try RelayFileChunk.decode(data)
        } catch {
            lastError = error.localizedDescription
            return
        }
        if cancelledTransferIds.contains(chunk.transferId) {
            return
        }

        let isClipboardImage = clipboardImageTransferIds.contains(chunk.transferId)
        let targetDirectory = isClipboardImage ? clipboardCacheDirectory : downloadsDirectory

        do {
            let completed = try relayFileReceiver.ingest(
                chunk,
                destinationDirectory: targetDirectory
            )

            if isClipboardImage {
                guard let completed else { return }
                if let data = try? Data(contentsOf: completed.url), !data.isEmpty {
                    clipboardMonitor.applyRemoteImage(data)
                    recordClipboardImage(url: completed.url, direction: .incoming)
                }
                if let relay = relayTransport {
                    try await relay.send(
                        ControlEnvelope(payload: .fileComplete(FileCompletePayload(
                            transferId: completed.transferId,
                            fileId: completed.fileId,
                            ok: true,
                            sha256: completed.sha256
                        )))
                    )
                }
                pendingOffers[completed.transferId] = nil
                relayIncomingBytes[completed.transferId] = nil
                lastProgressUpdateAt[completed.transferId] = nil
                fileTransferService.unregisterOffer(transferId: completed.transferId)
                relayFileReceiver.unregisterOffer(transferId: completed.transferId)
                relayOfferedTransfers.remove(completed.transferId)
                clipboardImageTransferIds.remove(completed.transferId)
                yieldRelayIfIdle()
                return
            }

            var perFile = relayIncomingBytes[chunk.transferId] ?? [:]
            perFile[chunk.fileId] = Int64(chunk.offset) + Int64(chunk.data.count)
            relayIncomingBytes[chunk.transferId] = perFile
            let cumulativeBytes = perFile.values.reduce(Int64(0), +)
            let totalBytes = pendingOffers[chunk.transferId]?.files.reduce(Int64(0)) { $0 + $1.size }
                ?? transfers.first(where: { $0.id == chunk.transferId })?.totalBytes
                ?? 0
            updateTransfer(chunk.transferId) { item in
                if item.state == .accepted {
                    item.state = .transferring
                    item.startedAt = Date()
                }
            }
            reportTransferProgress(
                chunk.transferId,
                bytesTransferred: cumulativeBytes,
                totalBytes: totalBytes,
                force: chunk.isLastChunk
            )

            guard let completed else { return }

            let finalURL: URL
            if let destinationDirectory = transferDestinationDirectories[completed.transferId] {
                let offeredName = pendingOffers[completed.transferId]?.files
                    .first(where: { $0.fileId == completed.fileId })?.name
                    ?? completed.url.lastPathComponent
                finalURL = moveOrCopyToDestination(
                    completed.url,
                    fileName: offeredName,
                    directory: destinationDirectory
                )
            } else {
                finalURL = completed.url
            }

            var didComplete = false
            var completedTitle = ""
            updateTransfer(completed.transferId) { item in
                item.filesDone += 1
                item.localURL = finalURL
                if item.filesDone >= item.filesTotal {
                    item.state = .completed
                    item.bytesTransferred = item.totalBytes > 0 ? item.totalBytes : cumulativeBytes
                    item.bytesPerSecond = 0
                    didComplete = true
                    completedTitle = item.title
                } else {
                    item.state = .transferring
                }
            }
            if didComplete {
                notificationBridge.postFileReceived(
                    transferId: completed.transferId,
                    title: completedTitle,
                    fileURL: finalURL
                )
            }
            if let relay = relayTransport {
                try await relay.send(
                    ControlEnvelope(payload: .fileComplete(FileCompletePayload(
                        transferId: completed.transferId,
                        fileId: completed.fileId,
                        ok: true,
                        sha256: completed.sha256
                    )))
                )
            }
            finishRelayTransferIfComplete(completed.transferId)
        } catch {
            let message = error.localizedDescription
            lastError = message
            updateTransfer(chunk.transferId) {
                $0.state = .failed(message)
                $0.bytesPerSecond = 0
            }
            if let relay = relayTransport {
                try? await relay.send(
                    ControlEnvelope(payload: .fileComplete(FileCompletePayload(
                        transferId: chunk.transferId,
                        fileId: chunk.fileId,
                        ok: false,
                        error: Self.relayErrorText(message)
                    )))
                )
            }
            pendingOffers[chunk.transferId] = nil
            transferDestinationDirectories[chunk.transferId] = nil
            relayIncomingBytes[chunk.transferId] = nil
            lastProgressUpdateAt[chunk.transferId] = nil
            relayFileReceiver.unregisterOffer(transferId: chunk.transferId)
            relayOfferedTransfers.remove(chunk.transferId)
            clipboardImageTransferIds.remove(chunk.transferId)
            yieldRelayIfIdle()
        }
    }

    private func finishRelayTransferIfComplete(_ transferId: UUID) {
        guard let offer = pendingOffers[transferId],
              let item = transfers.first(where: { $0.id == transferId }),
              item.filesDone >= offer.files.count
        else { return }
        pendingOffers[transferId] = nil
        transferDestinationDirectories[transferId] = nil
        relayIncomingBytes[transferId] = nil
        lastProgressUpdateAt[transferId] = nil
        fileTransferService.unregisterOffer(transferId: transferId)
        relayFileReceiver.unregisterOffer(transferId: transferId)
        relayOfferedTransfers.remove(transferId)
        yieldRelayIfIdle()
    }

    /// `file_complete.error` is capped at 256 UTF-8 bytes by the protocol.
    nonisolated static func relayErrorText(_ text: String) -> String {
        let maxBytes = 256
        var result = ""
        var used = 0
        for scalar in text.unicodeScalars {
            let width = String(scalar).utf8.count
            if used + width > maxBytes { break }
            result.unicodeScalars.append(scalar)
            used += width
        }
        return result.isEmpty ? "error" : result
    }

    private func waitForOutgoingResponse(_ id: UUID) async throws -> OutgoingResponse {
        let deadline = Date().addingTimeInterval(30)
        while Date() < deadline {
            if let response = outgoingResponses.removeValue(forKey: id) {
                return response
            }
            try await Task.sleep(for: .milliseconds(150))
        }
        throw AppError.timeout
    }

    func handleFileOffer(_ offer: FileOfferPayload) async throws {
        if offer.purpose == .clipboardImage {
            guard clipboardSyncEnabled, offer.files.count == 1 else {
                try? await sendFileResponse(
                    ControlEnvelope(payload: .fileReject(FileRejectPayload(
                        transferId: offer.transferId,
                        reason: .declined
                    ))),
                    transferId: offer.transferId
                )
                relayOfferedTransfers.remove(offer.transferId)
                return
            }
            let imageSize = offer.files[0].size
            guard imageSize <= Int64(ClipboardMonitor.maxClipboardImageBytes) else {
                try? await sendFileResponse(
                    ControlEnvelope(payload: .fileReject(FileRejectPayload(
                        transferId: offer.transferId,
                        reason: .tooLarge
                    ))),
                    transferId: offer.transferId
                )
                relayOfferedTransfers.remove(offer.transferId)
                return
            }
            clipboardImageTransferIds.insert(offer.transferId)
            pendingOffers[offer.transferId] = offer
            fileTransferService.registerOffer(offer)
            relayFileReceiver.registerOffer(offer)
            let isRelayOffer = relayOfferedTransfers.contains(offer.transferId)
            let accepted = offer.files.map { file in
                let token = fileTransferService.tokenStore.issue(transferId: offer.transferId, fileId: file.fileId)
                let offset: Int64 = isRelayOffer
                    ? relayFileReceiver.partialOffset(
                        transferId: offer.transferId,
                        fileId: file.fileId,
                        expectedSize: file.size,
                        in: clipboardCacheDirectory
                    )
                    : fileTransferService.partialOffset(
                        transferId: offer.transferId,
                        fileId: file.fileId,
                        expectedSize: file.size
                    )
                return AcceptedFile(
                    fileId: file.fileId,
                    transferToken: token.token,
                    resumeOffset: offset > 0 ? offset : nil
                )
            }
            do {
                try await sendFileResponse(
                    ControlEnvelope(payload: .fileAccept(FileAcceptPayload(
                        transferId: offer.transferId,
                        files: accepted
                    ))),
                    transferId: offer.transferId
                )
            } catch {
                clipboardImageTransferIds.remove(offer.transferId)
                pendingOffers[offer.transferId] = nil
                fileTransferService.tokenStore.revokeTransfer(offer.transferId)
                fileTransferService.unregisterOffer(transferId: offer.transferId)
                relayFileReceiver.unregisterOffer(transferId: offer.transferId)
                relayOfferedTransfers.remove(offer.transferId)
                throw error
            }
            return
        }

        if let destinationPath = offer.destinationPath {
            guard storageWriteEnabled,
                  let resolvedDir = try? makeStorageEngine().resolveWritableDirectory(
                      path: destinationPath
                  )
            else {
                try? await sendFileResponse(
                    ControlEnvelope(payload: .fileReject(FileRejectPayload(
                        transferId: offer.transferId,
                        reason: .declined
                    ))),
                    transferId: offer.transferId
                )
                relayOfferedTransfers.remove(offer.transferId)
                return
            }
            transferDestinationDirectories[offer.transferId] = resolvedDir
        }

        pendingOffers[offer.transferId] = offer
        fileTransferService.registerOffer(offer)
        relayFileReceiver.registerOffer(offer)

        let title = offer.files.count == 1 ? offer.files[0].name : "\(offer.files.count) files"
        let totalBytes = offer.files.reduce(Int64(0)) { $0 + $1.size }
        upsertTransfer(
            TransferItem(
                id: offer.transferId,
                direction: .incoming,
                title: title,
                state: .offered,
                filesTotal: offer.files.count,
                totalBytes: totalBytes,
                startedAt: Date()
            )
        )

        if autoAcceptTrustedFiles {
            try await acceptTransferTask(offer.transferId)
        }
    }

    func acceptTransfer(_ id: UUID) {
        Task {
            do {
                try await self.acceptTransferTask(id)
            } catch {
                self.updateTransfer(id) { $0.state = .failed(error.localizedDescription) }
                self.lastError = error.localizedDescription
            }
        }
    }

    private func acceptTransferTask(_ id: UUID) async throws {
        guard let offer = pendingOffers[id] else { return }
        let isRelay = relayOfferedTransfers.contains(id)
        lanIncomingBytes[id] = nil
        let accepted = offer.files.map { file in
            let token = fileTransferService.tokenStore.issue(transferId: id, fileId: file.fileId)
            let offset: Int64
            if isRelay {
                offset = relayFileReceiver.partialOffset(
                    transferId: id,
                    fileId: file.fileId,
                    expectedSize: file.size,
                    in: downloadsDirectory
                )
            } else {
                offset = fileTransferService.partialOffset(
                    transferId: id,
                    fileId: file.fileId,
                    expectedSize: file.size
                )
            }
            return AcceptedFile(
                fileId: file.fileId,
                transferToken: token.token,
                resumeOffset: offset > 0 ? offset : nil
            )
        }
        try await sendFileResponse(
            ControlEnvelope(payload: .fileAccept(FileAcceptPayload(transferId: id, files: accepted))),
            transferId: id
        )
        updateTransfer(id) {
            $0.state = .accepted
            $0.filesTotal = accepted.count
        }
    }

    /// Replies on the relay when the offer arrived there, otherwise on the preferred link.
    private func sendFileResponse(_ envelope: ControlEnvelope, transferId: UUID) async throws {
        if relayOfferedTransfers.contains(transferId),
           let relay = relayTransport,
           await relay.isConnected {
            try await relay.send(envelope)
        } else {
            try await send(envelope)
        }
    }

    func declineTransfer(_ id: UUID) {
        Task {
            try? await self.sendFileResponse(
                ControlEnvelope(payload: .fileReject(FileRejectPayload(
                    transferId: id,
                    reason: .declined
                ))),
                transferId: id
            )
            self.fileTransferService.tokenStore.revokeTransfer(id)
            if let offer = self.pendingOffers[id] {
                for file in offer.files {
                    self.fileTransferService.cleanupPartial(transferId: id, fileId: file.fileId)
                }
            }
            self.fileTransferService.unregisterOffer(transferId: id)
            self.relayFileReceiver.abort(transferId: id)
            self.relayOfferedTransfers.remove(id)
            self.pendingOffers[id] = nil
            self.transferDestinationDirectories[id] = nil
            self.relayIncomingBytes[id] = nil
            self.lanIncomingBytes[id] = nil
            self.lastProgressUpdateAt[id] = nil
            self.updateTransfer(id) {
                $0.state = .failed("Declined")
                $0.bytesPerSecond = 0
            }
            self.yieldRelayIfIdle()
        }
    }

    func cancelTransfer(_ id: UUID) {
        let wasRelayOffer = relayOfferedTransfers.contains(id)
        abortTransferLocally(id)
        let envelope = ControlEnvelope(
            payload: .fileCancel(FileCancelPayload(transferId: id, reason: "user_cancelled"))
        )
        Task {
            if wasRelayOffer, let relay = self.relayTransport, await relay.isConnected {
                try? await relay.send(envelope)
            } else {
                try? await self.send(envelope)
            }
        }
    }

    func handleRemoteFileCancel(_ payload: FileCancelPayload) {
        abortTransferLocally(payload.transferId)
    }

    private func abortTransferLocally(_ id: UUID) {
        cancelledTransferIds.insert(id)
        activeTransferTasks.removeValue(forKey: id)?.cancel()
        if let connections = activeTransferConnections.removeValue(forKey: id) {
            for connection in connections.values {
                connection.close()
            }
        }
        outgoingResponses.removeValue(forKey: id)
        outgoingPendingFiles[id] = nil
        activeOutgoingRelayTransfers.remove(id)
        clipboardImageTransferIds.remove(id)
        outgoingClipboardImageTransfers.remove(id)
        relayOfferedTransfers.remove(id)
        if let offer = pendingOffers[id] {
            for file in offer.files {
                fileTransferService.cleanupPartial(transferId: id, fileId: file.fileId)
            }
        }
        pendingOffers[id] = nil
        transferDestinationDirectories[id] = nil
        relayIncomingBytes[id] = nil
        lanIncomingBytes[id] = nil
        lanOutgoingBytes[id] = nil
        lastProgressUpdateAt[id] = nil
        fileTransferService.tokenStore.revokeTransfer(id)
        fileTransferService.unregisterOffer(transferId: id)
        relayFileReceiver.abort(transferId: id)
        updateTransfer(id) {
            if $0.state != .completed {
                $0.state = .cancelled
                $0.bytesPerSecond = 0
            }
        }
        yieldRelayIfIdle()
    }

    func handleBulkConnection(_ connection: TLSConnection) async {
        guard let presented = connection.peerCertificateFingerprint,
              (try? trustStore.isTrusted(certificateSha256: presented)) == true
        else {
            connection.close()
            return
        }
        let service = fileTransferService
        let connId = UUID()
        let trackedId = transfers.first(where: { $0.direction == .incoming && $0.isActive })?.id
        let trackedTotalBytes = trackedId.flatMap { id in
            transfers.first(where: { $0.id == id })?.totalBytes
        } ?? 0
        if let trackedId {
            var conns = activeTransferConnections[trackedId] ?? [:]
            conns[connId] = connection
            activeTransferConnections[trackedId] = conns
            updateTransfer(trackedId) { item in
                if item.state == .accepted {
                    item.state = .transferring
                    item.startedAt = Date()
                }
            }
        }
        let onProgress: (@Sendable (Int64) -> Void)?
        if let trackedId {
            onProgress = { [weak self] fileBytes in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    var perConn = self.lanIncomingBytes[trackedId] ?? [:]
                    perConn[connId] = fileBytes
                    self.lanIncomingBytes[trackedId] = perConn
                    let totalDone = perConn.values.reduce(Int64(0), +)
                    self.reportTransferProgress(
                        trackedId,
                        bytesTransferred: totalDone,
                        totalBytes: trackedTotalBytes
                    )
                }
            }
        } else {
            onProgress = nil
        }
        let receiveTask = Task.detached(priority: .userInitiated) {
            try await service.receiveFile(
                from: connection,
                preservePartialOnInterrupt: true,
                onProgress: onProgress
            )
        }
        defer {
            if let trackedId {
                activeTransferConnections[trackedId]?[connId] = nil
                if activeTransferConnections[trackedId]?.isEmpty == true {
                    activeTransferConnections[trackedId] = nil
                }
                activeTransferTasks[trackedId] = nil
                lastProgressUpdateAt[trackedId] = nil
            }
        }
        if let trackedId {
            activeTransferTasks[trackedId] = Task<Void, Never> {
                await withTaskCancellationHandler {
                    _ = try? await receiveTask.value
                } onCancel: {
                    receiveTask.cancel()
                }
            }
        }
        do {
            let received = try await receiveTask.value
            connection.close()

            guard !cancelledTransferIds.contains(received.transferId) else {
                return
            }

            if clipboardImageTransferIds.contains(received.transferId) {
                let cachedURL = moveOrCopyToClipboardCache(received.url, transferId: received.transferId)
                if let data = try? Data(contentsOf: cachedURL), !data.isEmpty {
                    clipboardMonitor.applyRemoteImage(data)
                    recordClipboardImage(url: cachedURL, direction: .incoming)
                }
                try? await send(.fileComplete(FileCompletePayload(
                    transferId: received.transferId,
                    fileId: received.fileId,
                    ok: true,
                    sha256: received.sha256
                )))
                pendingOffers[received.transferId] = nil
                fileTransferService.unregisterOffer(transferId: received.transferId)
                relayFileReceiver.unregisterOffer(transferId: received.transferId)
                relayOfferedTransfers.remove(received.transferId)
                clipboardImageTransferIds.remove(received.transferId)
                return
            }

            let offerTotalBytes = pendingOffers[received.transferId]?.files.reduce(Int64(0)) {
                $0 + $1.size
            } ?? trackedTotalBytes
            var perConn = lanIncomingBytes[received.transferId] ?? [:]
            perConn[connId] = received.size
            lanIncomingBytes[received.transferId] = perConn
            let cumulativeBytes = perConn.values.reduce(Int64(0), +)
            reportTransferProgress(
                received.transferId,
                bytesTransferred: cumulativeBytes,
                totalBytes: offerTotalBytes,
                force: true
            )

            let finalURL: URL
            if let destinationDirectory = transferDestinationDirectories[received.transferId] {
                let offeredName = pendingOffers[received.transferId]?.files
                    .first(where: { $0.fileId == received.fileId })?.name
                    ?? received.url.lastPathComponent
                finalURL = moveOrCopyToDestination(
                    received.url,
                    fileName: offeredName,
                    directory: destinationDirectory
                )
            } else {
                finalURL = received.url
            }

            var didComplete = false
            var completedTitle = ""
            updateTransfer(received.transferId) { item in
                item.filesDone += 1
                item.localURL = finalURL
                if item.filesDone >= item.filesTotal {
                    item.state = .completed
                    item.bytesTransferred = item.totalBytes > 0 ? item.totalBytes : cumulativeBytes
                    item.bytesPerSecond = 0
                    didComplete = true
                    completedTitle = item.title
                } else {
                    item.state = .transferring
                }
            }
            if didComplete {
                notificationBridge.postFileReceived(
                    transferId: received.transferId,
                    title: completedTitle,
                    fileURL: finalURL
                )
            }
            try? await send(.fileComplete(FileCompletePayload(
                transferId: received.transferId,
                fileId: received.fileId,
                ok: true,
                sha256: received.sha256
            )))

            if let offer = pendingOffers[received.transferId],
               (transfers.first(where: { $0.id == received.transferId })?.filesDone ?? 0)
                   >= offer.files.count {
                pendingOffers[received.transferId] = nil
                transferDestinationDirectories[received.transferId] = nil
                lanIncomingBytes[received.transferId] = nil
                fileTransferService.unregisterOffer(transferId: received.transferId)
                relayFileReceiver.unregisterOffer(transferId: received.transferId)
                relayOfferedTransfers.remove(received.transferId)
            }
        } catch is CancellationError {
            connection.close()
        } catch {
            connection.close()
            if let trackedId {
                lanIncomingBytes[trackedId]?[connId] = nil
                if cancelledTransferIds.contains(trackedId) {
                    return
                }
            }
            lastError = error.localizedDescription
            if let index = transfers.firstIndex(where: { $0.direction == .incoming && $0.isActive }) {
                transfers[index].state = .failed(error.localizedDescription)
                transfers[index].bytesPerSecond = 0
            }
        }
    }

    func handleFileComplete(_ complete: FileCompletePayload) {
        if cancelledTransferIds.contains(complete.transferId) {
            return
        }
        if !complete.ok {
            outgoingPendingFiles[complete.transferId] = nil
            activeOutgoingRelayTransfers.remove(complete.transferId)
            if outgoingClipboardImageTransfers.remove(complete.transferId) != nil {
                clipboardImageTransferIds.remove(complete.transferId)
                yieldRelayIfIdle()
                return
            }
            updateTransfer(complete.transferId) {
                $0.state = .failed(complete.error ?? "Transfer failed")
                $0.bytesPerSecond = 0
            }
            yieldRelayIfIdle()
            return
        }

        guard var pending = outgoingPendingFiles[complete.transferId] else { return }
        pending.remove(complete.fileId)
        outgoingPendingFiles[complete.transferId] = pending
        if pending.isEmpty {
            activeOutgoingRelayTransfers.remove(complete.transferId)
            if outgoingClipboardImageTransfers.remove(complete.transferId) != nil {
                clipboardImageTransferIds.remove(complete.transferId)
                yieldRelayIfIdle()
                return
            }
            updateTransfer(complete.transferId) {
                $0.state = .completed
                if $0.totalBytes > 0 {
                    $0.bytesTransferred = $0.totalBytes
                }
                $0.bytesPerSecond = 0
            }
            yieldRelayIfIdle()
        }
    }

    func openTransfer(_ item: TransferItem) {
        guard let url = item.localURL else { return }
        NSWorkspace.shared.open(url)
    }

    func revealTransferInFinder(_ item: TransferItem) {
        guard let url = item.localURL else { return }
        NSWorkspace.shared.activateFileViewerSelecting([url])
    }

    func revealTransfer(_ item: TransferItem) {
        revealTransferInFinder(item)
    }

    private func reportTransferProgress(
        _ transferId: UUID,
        bytesTransferred: Int64,
        totalBytes: Int64,
        force: Bool = false
    ) {
        let now = Date()
        if !force,
           let last = lastProgressUpdateAt[transferId],
           now.timeIntervalSince(last) < progressThrottleInterval {
            return
        }
        lastProgressUpdateAt[transferId] = now
        updateTransfer(transferId) { item in
            guard item.state != .cancelled, item.state != .completed else { return }
            let clamped = totalBytes > 0 ? min(bytesTransferred, totalBytes) : max(0, bytesTransferred)
            item.bytesTransferred = clamped
            if totalBytes > 0 {
                item.totalBytes = totalBytes
            }
            let elapsed = now.timeIntervalSince(item.startedAt)
            if elapsed > 0.05 && clamped > 0 {
                item.bytesPerSecond = Int64(Double(clamped) / elapsed)
            }
        }
    }

    private func upsertTransfer(_ item: TransferItem) {
        if let index = transfers.firstIndex(where: { $0.id == item.id }) {
            transfers[index] = item
        } else {
            transfers.insert(item, at: 0)
            if transfers.count > 20 {
                transfers.removeLast(transfers.count - 20)
            }
        }
    }

    private func updateTransfer(_ id: UUID, _ mutate: (inout TransferItem) -> Void) {
        guard let index = transfers.firstIndex(where: { $0.id == id }) else { return }
        var item = transfers[index]
        mutate(&item)
        item.updatedAt = Date()
        transfers[index] = item
        maybeApplyPendingDownloadsDirectory()
    }

    func applyDownloadsDirectory() {
        guard !transfers.contains(where: { $0.isActive }) else {
            pendingDownloadsDirectory = downloadsDirectory
            return
        }
        fileTransferService = FileTransferService(
            destinationDirectory: downloadsDirectory,
            tokenStore: fileTransferService.tokenStore
        )
        for offer in pendingOffers.values {
            fileTransferService.registerOffer(offer)
        }
        pendingDownloadsDirectory = nil
    }

    private func maybeApplyPendingDownloadsDirectory() {
        guard pendingDownloadsDirectory != nil,
              !transfers.contains(where: { $0.isActive })
        else { return }
        applyDownloadsDirectory()
    }

    func chooseDownloadsDirectory() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = true
        panel.directoryURL = downloadsDirectory
        panel.message = "Choose where received files are saved"
        panel.prompt = "Choose"
        if panel.runModal() == .OK, let url = panel.url {
            downloadsDirectory = url
        }
    }

    func addSearchableDirectory() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = false
        panel.allowsMultipleSelection = true
        panel.message = "Choose folders your phone can search"
        panel.prompt = "Add"
        if panel.runModal() == .OK {
            var seenPaths = Set(searchableDirectories.map { $0.standardizedFileURL.path })
            for url in panel.urls {
                let standardized = url.standardizedFileURL
                if seenPaths.insert(standardized.path).inserted {
                    searchableDirectories.append(standardized)
                }
            }
        }
    }

    func removeSearchableDirectory(_ url: URL) {
        let standardizedPath = url.standardizedFileURL.path
        searchableDirectories.removeAll {
            $0.standardizedFileURL.path == standardizedPath
        }
    }

    func resetSearchableDirectories() {
        searchableDirectories = Self.defaultSearchableDirectories()
    }
}
