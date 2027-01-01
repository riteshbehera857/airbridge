import AppKit
import Foundation
import AirBridgeCore

extension AppController {
    // MARK: Full Mac file storage access

    func openFullDiskAccessSettings() {
        if let url = URL(
            string: "x-apple.systempreferences:com.apple.preference.security?Privacy_AllFiles"
        ) {
            NSWorkspace.shared.open(url)
        }
    }

    func makeStorageEngine() -> MacStorageEngine {
        MacStorageEngine(
            fullStorageAccess: fullStorageAccessEnabled,
            homeDirectory: FileManager.default.homeDirectoryForCurrentUser,
            customDirectories: searchableDirectories,
            writable: storageWriteEnabled
        )
    }

    func handleFsListRequest(_ request: FsListRequestPayload) {
        if !fullStorageAccessEnabled && !remoteFileSearchEnabled {
            let response = FsListResponsePayload(
                requestId: request.requestId,
                path: request.path ?? "",
                entries: [],
                writable: false,
                error: "Mac storage access is disabled"
            )
            Task { [weak self] in
                try? await self?.send(.fsListResponse(response))
            }
            return
        }

        let engine = makeStorageEngine()
        let path = request.path
        let includeHidden = request.includeHidden ?? false
        let requestId = request.requestId
        Task { [weak self] in
            let response = await Task.detached(priority: .userInitiated) {
                do {
                    let listing = try engine.list(path: path, includeHidden: includeHidden)
                    return FsListResponsePayload(
                        requestId: requestId,
                        path: listing.path,
                        entries: listing.entries,
                        writable: listing.writable
                    )
                } catch {
                    return FsListResponsePayload(
                        requestId: requestId,
                        path: path ?? "",
                        entries: [],
                        writable: false,
                        error: Self.relayErrorText(error.localizedDescription)
                    )
                }
            }.value
            try? await self?.send(.fsListResponse(response))
        }
    }

    func handleFsReadRequest(
        _ request: FsReadRequestPayload,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        guard fullStorageAccessEnabled || remoteFileSearchEnabled else {
            try? await reply(ControlEnvelope(payload: .fsOpResponse(FsOpResponsePayload(
                requestId: request.requestId,
                ok: false,
                error: "Mac storage access is disabled"
            ))))
            return
        }

        let engine = makeStorageEngine()
        let fileURL: URL
        do {
            fileURL = try engine.resolveReadableFile(path: request.path)
        } catch {
            try? await reply(ControlEnvelope(payload: .fsOpResponse(FsOpResponsePayload(
                requestId: request.requestId,
                ok: false,
                error: Self.relayErrorText(error.localizedDescription)
            ))))
            return
        }

        sendFiles([fileURL], transferId: request.transferId, purpose: .storageFetch)
    }

    func handleFsMkdirRequest(
        _ request: FsMkdirRequestPayload,
        reply: (ControlEnvelope) async throws -> Void
    ) async {
        guard storageWriteEnabled else {
            try? await reply(ControlEnvelope(payload: .fsOpResponse(FsOpResponsePayload(
                requestId: request.requestId,
                ok: false,
                error: "Write access is disabled on this Mac"
            ))))
            return
        }
        guard fullStorageAccessEnabled || remoteFileSearchEnabled else {
            try? await reply(ControlEnvelope(payload: .fsOpResponse(FsOpResponsePayload(
                requestId: request.requestId,
                ok: false,
                error: "Mac storage access is disabled"
            ))))
            return
        }

        let engine = makeStorageEngine()
        let parentPath = request.parentPath
        let name = request.name
        let requestId = request.requestId
        let response = await Task.detached(priority: .userInitiated) {
            do {
                let entry = try engine.createDirectory(parentPath: parentPath, name: name)
                return FsOpResponsePayload(requestId: requestId, ok: true, entry: entry)
            } catch {
                return FsOpResponsePayload(
                    requestId: requestId,
                    ok: false,
                    error: Self.relayErrorText(error.localizedDescription)
                )
            }
        }.value
        try? await reply(ControlEnvelope(payload: .fsOpResponse(response)))
    }

    func moveOrCopyToDestination(
        _ sourceURL: URL,
        fileName: String,
        directory: URL
    ) -> URL {
        let sanitized = FilenameSanitizer.sanitize(fileName)
        let destination = FilenameSanitizer.availableURL(for: sanitized, in: directory)
        let fm = FileManager.default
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
}
