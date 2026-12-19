import Foundation
import Testing
@testable import AirBridgeCore

@Suite("Golden vectors")
struct GoldenVectorTests {
    @Test("Pairing QR vectors")
    func pairingQRVectors() throws {
        let file = try TestSupport.loadJSON(PairingVectorFile.self, named: "pairing_qr.json")
        #expect(file.protocolVersion == 1)
        #expect(!file.vectors.isEmpty)

        for vector in file.vectors {
            if vector.valid {
                let expected = try #require(vector.expected, "\(vector.name): expected payload")
                let uri = try PairingURI(string: vector.uri)
                #expect(uri.v == expected.v, "\(vector.name): v")
                #expect(uri.id.uuidString.lowercased() == expected.id, "\(vector.name): id")
                #expect(uri.name == expected.name, "\(vector.name): name")
                #expect(uri.host == expected.host, "\(vector.name): host")
                #expect(uri.port == UInt16(expected.port), "\(vector.name): port")
                #expect(uri.fp == expected.fp, "\(vector.name): fp")
                #expect(uri.token == expected.token, "\(vector.name): token")
                // Canonical re-encoding reproduces the vector URI exactly.
                #expect(uri.string == vector.uri, "\(vector.name): re-encoded URI")
            } else {
                let expectedLabel = try #require(vector.error, "\(vector.name): error label")
                do {
                    _ = try PairingURI(string: vector.uri)
                    Issue.record("\(vector.name): expected \(expectedLabel), but parsing succeeded")
                } catch let error as PairingURIError {
                    #expect(error.label == expectedLabel, "\(vector.name): error label")
                } catch {
                    Issue.record("\(vector.name): unexpected error \(error)")
                }
            }
        }
    }

    @Test("Control packet vectors")
    func controlPacketVectors() throws {
        let file = try TestSupport.loadJSON(ControlVectorFile.self, named: "control_packets.json")
        #expect(file.protocolVersion == 1)
        #expect(file.vectors.count == 19)
        #expect(PacketType.allCases.count == file.vectors.count)

        for vector in file.vectors {
            #expect(vector.envelope.type.rawValue == vector.type, "\(vector.name): type")

            let canonical = try vector.envelope.canonicalJSONString()
            #expect(canonical == vector.canonical, "\(vector.name): canonical JSON")

            // Round-trip through the canonical form.
            let decoded = try ControlEnvelope.decode(from: Data(vector.canonical.utf8))
            #expect(decoded == vector.envelope, "\(vector.name): round-trip equality")
            #expect(try decoded.canonicalJSONString() == vector.canonical, "\(vector.name): stable")
        }
    }

    @Test("OTP vectors")
    func otpVectors() throws {
        let file = try TestSupport.loadJSON(OtpVectorFile.self, named: "otp_cases.json")
        #expect(file.protocolVersion == 1)
        #expect(!file.cases.isEmpty)

        for testCase in file.cases {
            let extracted = OtpExtractor.extract(from: testCase.text)
            #expect(extracted == testCase.expected, "\(testCase.name): \(testCase.text)")
        }
    }

    @Test("OpenUrlPayload validation")
    func openUrlPayloadValidation() throws {
        let withTitle = OpenUrlPayload(url: "https://airbridge.dev/docs", title: "Docs")
        let withTitleData = try CanonicalJSON.encode(withTitle)
        #expect(try JSONDecoder().decode(OpenUrlPayload.self, from: withTitleData) == withTitle)

        let httpWithoutTitle = OpenUrlPayload(url: "http://example.com/path?a=1")
        let withoutTitleString = try CanonicalJSON.string(httpWithoutTitle)
        #expect(withoutTitleString == "{\"url\":\"http://example.com/path?a=1\"}")
        #expect(
            try JSONDecoder().decode(OpenUrlPayload.self, from: Data(withoutTitleString.utf8))
                == httpWithoutTitle
        )

        #expect(OpenUrlPayload.isValidHttpUrl("HTTP://EXAMPLE.COM"))
        #expect(OpenUrlPayload.isValidHttpUrl("https://airbridge.dev/" + String(repeating: "a", count: 2026)))

        let invalidURLs = [
            "",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "tel:123",
            "intent://example.com",
            "airbridge://pair",
            "https://",
            "https:///path",
            "https://example.com/with space",
            " https://example.com",
            "https://example.com/\nline",
            "https://example.com/\tpath",
            "https://example.com/" + String(repeating: "a", count: 2029),
        ]
        for raw in invalidURLs {
            #expect(!OpenUrlPayload.isValidHttpUrl(raw), "expected invalid URL: \(raw)")
            let json = try JSONEncoder().encode(["url": raw])
            #expect(throws: (any Error).self) {
                try JSONDecoder().decode(OpenUrlPayload.self, from: json)
            }
        }

        let extraField = Data("{\"url\":\"https://airbridge.dev\",\"extra\":1}".utf8)
        #expect(throws: ProtocolError.self) {
            try JSONDecoder().decode(OpenUrlPayload.self, from: extraField)
        }
        let emptyTitle = Data("{\"url\":\"https://airbridge.dev\",\"title\":\"\"}".utf8)
        #expect(throws: ProtocolError.self) {
            try JSONDecoder().decode(OpenUrlPayload.self, from: emptyTitle)
        }
    }

    @Test("RingDevicePayload round-trip")
    func ringDevicePayloadRoundTrip() throws {
        for action in [RingAction.start, .stop] {
            let payload = RingDevicePayload(action: action)
            let data = try CanonicalJSON.encode(payload)
            let decoded = try JSONDecoder().decode(RingDevicePayload.self, from: data)
            #expect(decoded == payload)
        }
        #expect(throws: (any Error).self) {
            try JSONDecoder().decode(RingDevicePayload.self, from: Data("{\"action\":\"vibrate\"}".utf8))
        }
        #expect(throws: ProtocolError.self) {
            try JSONDecoder().decode(
                RingDevicePayload.self,
                from: Data("{\"action\":\"start\",\"extra\":true}".utf8)
            )
        }
    }

    @Test("FileCancelPayload validation")
    func fileCancelPayloadValidation() throws {
        let transferId = try #require(UUID(uuidString: "11111111-2222-4333-8444-555555555555"))

        let withReason = FileCancelPayload(transferId: transferId, reason: "user_cancelled")
        let withReasonData = try CanonicalJSON.encode(withReason)
        #expect(try JSONDecoder().decode(FileCancelPayload.self, from: withReasonData) == withReason)

        let withoutReason = FileCancelPayload(transferId: transferId)
        let withoutReasonString = try CanonicalJSON.string(withoutReason)
        #expect(withoutReasonString == "{\"transferId\":\"11111111-2222-4333-8444-555555555555\"}")
        #expect(
            try JSONDecoder().decode(FileCancelPayload.self, from: Data(withoutReasonString.utf8))
                == withoutReason
        )

        let maxReason = String(repeating: "r", count: 256)
        let atBoundary = FileCancelPayload(transferId: transferId, reason: maxReason)
        let atBoundaryData = try CanonicalJSON.encode(atBoundary)
        #expect(try JSONDecoder().decode(FileCancelPayload.self, from: atBoundaryData) == atBoundary)

        let invalidPayloads = [
            "{\"transferId\":\"11111111-2222-4333-8444-555555555555\",\"reason\":\"\"}",
            "{\"transferId\":\"11111111-2222-4333-8444-555555555555\",\"reason\":null}",
            "{\"transferId\":\"11111111-2222-4333-8444-555555555555\",\"reason\":\"\(String(repeating: "x", count: 257))\"}",
            "{\"transferId\":\"11111111-2222-4333-8444-555555555555\",\"extra\":true}",
            "{\"transferId\":\"11111111-2222-4333-8444-55555555555A\"}",
            "{\"transferId\":\"not-a-uuid\"}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FileCancelPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("FileOfferPayload purpose validation")
    func fileOfferPurposeValidation() throws {
        let transferId = try #require(UUID(uuidString: "6f9d2a4e-8b1c-4e7a-9d3f-2c5b8a1e4f60"))
        let fileId = try #require(UUID(uuidString: "b2e4c6a8-1d3f-4b5a-8c7e-9f0a1b2c3d4e"))
        let hash = String(repeating: "a", count: 64)
        let file = OfferedFile(fileId: fileId, name: "clip.png", size: 128, sha256: hash)

        // Default `.file` omits `purpose` from canonical JSON.
        let defaultOffer = FileOfferPayload(transferId: transferId, files: [file])
        #expect(defaultOffer.purpose == .file)
        let defaultJSON = try CanonicalJSON.string(defaultOffer)
        #expect(!defaultJSON.contains("\"purpose\""))
        let decodedDefault = try JSONDecoder().decode(
            FileOfferPayload.self,
            from: Data(defaultJSON.utf8)
        )
        #expect(decodedDefault == defaultOffer)
        #expect(decodedDefault.purpose == .file)

        // `.clipboardImage` and `.cameraCapture` encode and round-trip.
        for purpose in [FileTransferPurpose.clipboardImage, .cameraCapture] {
            let offer = FileOfferPayload(transferId: transferId, files: [file], purpose: purpose)
            let json = try CanonicalJSON.string(offer)
            #expect(json.contains("\"purpose\":\"\(purpose.rawValue)\""))
            let decoded = try JSONDecoder().decode(FileOfferPayload.self, from: Data(json.utf8))
            #expect(decoded == offer)
            #expect(decoded.purpose == purpose)
        }

        // Explicit `"purpose": "file"` decodes to `.file`, then omits it on re-encode.
        let explicitFileJSON = "{\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"sha256\":\"\(hash)\",\"size\":128}],\"purpose\":\"file\",\"transferId\":\"\(transferId.uuidString.lowercased())\"}"
        let decodedExplicitFile = try JSONDecoder().decode(
            FileOfferPayload.self,
            from: Data(explicitFileJSON.utf8)
        )
        #expect(decodedExplicitFile.purpose == .file)
        #expect(!(try CanonicalJSON.string(decodedExplicitFile)).contains("\"purpose\""))

        // Reject null, unknown strings, empty strings, and unexpected fields.
        let invalidPayloads = [
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"purpose\":null}",
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"purpose\":\"unknown\"}",
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"purpose\":\"\"}",
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"purpose\":\"clipboard_image\",\"extra\":true}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FileOfferPayload.self, from: Data(raw.utf8))
            }
        }
    }
}
