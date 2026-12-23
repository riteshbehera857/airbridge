import Foundation
import Testing

@testable import AirBridgeCore

/// Payload rules for `update_offer`, `update_request` and `update_status` (PROTOCOL §6.35–6.37).
@Suite("Update payloads")
struct UpdatePayloadTests {
    private let sha = String(repeating: "a", count: 64)
    private let transferId = "9c1f3e7a-2b4d-4c6e-8a1b-3d5f7a9c1e2b"

    private func envelope(_ type: String, _ payload: String) -> Data {
        Data(
            "{\"v\":1,\"id\":\"00000000-0000-4000-8000-000000000035\",\"ts\":1,\"type\":\"\(type)\",\"payload\":\(payload)}"
                .utf8
        )
    }

    private func offer(
        versionCode: String = "7",
        versionName: String = "\"0.1.0\"",
        size: String = "10",
        hash: String? = nil,
        requested: String = "false",
        extra: String = ""
    ) -> Data {
        let hash = hash ?? "\"\(sha)\""
        return envelope(
            "update_offer",
            "{\"versionCode\":\(versionCode),\"versionName\":\(versionName),\"size\":\(size),"
                + "\"sha256\":\(hash),\"requested\":\(requested)\(extra)}"
        )
    }

    private func rejects(_ data: Data, sourceLocation: SourceLocation = #_sourceLocation) {
        #expect(throws: (any Error).self, sourceLocation: sourceLocation) {
            try ControlEnvelope.decode(from: data)
        }
    }

    @Test("An offer decodes")
    func offerDecodes() throws {
        let decoded = try ControlEnvelope.decode(from: offer())
        #expect(
            decoded.payload
                == .updateOffer(UpdateOfferPayload(
                    versionCode: 7, versionName: "0.1.0", size: 10, sha256: sha, requested: false
                ))
        )
    }

    @Test("An offer rejects bad fields")
    func offerRejectsBadFields() {
        rejects(offer(versionCode: "0"))
        rejects(offer(versionCode: "2100000001"))
        rejects(offer(versionCode: "\"7\""))
        rejects(offer(versionName: "\"\""))
        rejects(offer(versionName: "\"\(String(repeating: "v", count: 65))\""))
        rejects(offer(size: "0"))
        rejects(offer(size: "1073741825"))
        rejects(offer(hash: "\"\(String(repeating: "a", count: 63))\""))
        rejects(offer(requested: "\"false\""))
        rejects(offer(extra: ",\"url\":\"https://example.com\""))
        rejects(envelope(
            "update_offer",
            "{\"versionCode\":7,\"versionName\":\"0.1.0\",\"size\":10,\"sha256\":\"\(sha)\"}"
        ))
    }

    @Test("A request decodes and rejects bad fields")
    func request() throws {
        let good = envelope("update_request", "{\"transferId\":\"\(transferId)\",\"sha256\":\"\(sha)\"}")
        #expect(
            try ControlEnvelope.decode(from: good).payload
                == .updateRequest(UpdateRequestPayload(
                    transferId: try #require(UUID(uuidString: transferId)), sha256: sha
                ))
        )

        rejects(envelope(
            "update_request", "{\"transferId\":\"\(transferId.uppercased())\",\"sha256\":\"\(sha)\"}"
        ))
        rejects(envelope("update_request", "{\"transferId\":\"\(transferId)\",\"sha256\":\"abc\"}"))
        rejects(envelope("update_request", "{\"transferId\":\"\(transferId)\"}"))
        rejects(envelope(
            "update_request",
            "{\"transferId\":\"\(transferId)\",\"sha256\":\"\(sha)\",\"path\":\"/x\"}"
        ))
    }

    @Test("A status omits an absent error")
    func statusOmitsAbsentError() throws {
        let envelope = ControlEnvelope(payload: .updateStatus(UpdateStatusPayload(
            versionCode: 7, versionName: "0.1.0", state: .current
        )))
        let json = try envelope.canonicalJSONString()
        #expect(!json.contains("error"))
        #expect(try ControlEnvelope.decode(from: Data(json.utf8)) == envelope)
    }

    @Test("A status keeps an unknown error code")
    func statusKeepsUnknownErrorCode() throws {
        let data = envelope(
            "update_status",
            "{\"versionCode\":7,\"versionName\":\"0.1.0\",\"state\":\"failed\",\"error\":\"a_code_added_later\"}"
        )
        guard case .updateStatus(let status) = try ControlEnvelope.decode(from: data).payload else {
            Issue.record("not an update_status")
            return
        }
        #expect(status.error == "a_code_added_later")
    }

    @Test("A status rejects bad fields")
    func statusRejectsBadFields() {
        let start = "{\"versionCode\":7,\"versionName\":\"0.1.0\","
        rejects(envelope("update_status", start + "\"state\":\"rebooting\"}"))
        rejects(envelope("update_status", start + "\"state\":\"failed\",\"error\":null}"))
        rejects(envelope("update_status", start + "\"state\":\"failed\",\"error\":\"\"}"))
        rejects(envelope(
            "update_status", "{\"versionCode\":\"7\",\"versionName\":\"0.1.0\",\"state\":\"current\"}"
        ))
        rejects(envelope("update_status", start + "\"state\":\"current\",\"extra\":1}"))
    }
}
