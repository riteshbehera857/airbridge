import Foundation
import Testing
@testable import AirBridgeCore

struct PhoneDialableCase: Decodable { let name: String; let number: String; let dialable: Bool }
struct PhoneNormalizeCase: Decodable { let name: String; let input: String; let expected: String? }
struct PhoneNumberVectorFile: Decodable {
    let protocolVersion: Int
    let description: String
    let dialable: [PhoneDialableCase]
    let normalize: [PhoneNormalizeCase]
}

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
        #expect(file.vectors.count == 27)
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

    @Test("FileSearchRequestPayload validation")
    func fileSearchRequestPayloadValidation() throws {
        let file = try TestSupport.loadJSON(ControlVectorFile.self, named: "control_packets.json")
        let vector = try #require(file.vectors.first { $0.type == "file_search_request" })

        let requestId = try #require(UUID(uuidString: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"))
        guard case .fileSearchRequest(let decodedVector) = vector.envelope.payload else {
            Issue.record("expected file_search_request payload, got \(vector.envelope.payload)")
            return
        }
        #expect(decodedVector == FileSearchRequestPayload(
            requestId: requestId,
            query: "resume pdf from last week",
            limit: 10
        ))

        let withoutLimit = FileSearchRequestPayload(requestId: requestId, query: "resume")
        let withoutLimitString = try CanonicalJSON.string(withoutLimit)
        #expect(withoutLimitString == "{\"query\":\"resume\",\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}")
        #expect(!withoutLimitString.contains("\"limit\""))
        #expect(
            try JSONDecoder().decode(FileSearchRequestPayload.self, from: Data(withoutLimitString.utf8))
                == withoutLimit
        )

        let invalidPayloads = [
            "{\"limit\":null,\"query\":\"resume\",\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}",
            "{\"limit\":0,\"query\":\"resume\",\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}",
            "{\"limit\":26,\"query\":\"resume\",\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}",
            "{\"query\":\"\",\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}",
            "{\"query\":\"\(String(repeating: "q", count: 257))\",\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}",
            "{\"query\":\"resume\",\"requestId\":\"AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE\"}",
            "{\"query\":\"resume\",\"requestId\":\"not-a-uuid\"}",
            "{\"extra\":true,\"query\":\"resume\",\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FileSearchRequestPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("FileSearchResultsPayload validation")
    func fileSearchResultsPayloadValidation() throws {
        let file = try TestSupport.loadJSON(ControlVectorFile.self, named: "control_packets.json")
        let vector = try #require(file.vectors.first { $0.type == "file_search_results" })

        let requestId = try #require(UUID(uuidString: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"))
        let resultId = try #require(UUID(uuidString: "11111111-aaaa-4bbb-8ccc-222222222222"))
        guard case .fileSearchResults(let decodedVector) = vector.envelope.payload else {
            Issue.record("expected file_search_results payload, got \(vector.envelope.payload)")
            return
        }
        #expect(decodedVector == FileSearchResultsPayload(
            requestId: requestId,
            results: [FileSearchResult(
                resultId: resultId,
                name: "Resume_2026.pdf",
                folder: "Documents/Jobs",
                size: 245120,
                modifiedAt: 1797400000000,
                mime: "application/pdf"
            )]
        ))

        let withoutOptional = FileSearchResultsPayload(
            requestId: requestId,
            results: [FileSearchResult(
                resultId: resultId,
                name: "Resume_2026.pdf",
                folder: "Documents/Jobs",
                size: 245120,
                modifiedAt: 1797400000000
            )]
        )
        let withoutOptionalString = try CanonicalJSON.string(withoutOptional)
        #expect(!withoutOptionalString.contains("\"mime\""))
        #expect(!withoutOptionalString.contains("\"error\""))
        #expect(
            try JSONDecoder().decode(FileSearchResultsPayload.self, from: Data(withoutOptionalString.utf8))
                == withoutOptional
        )

        let validResult = "{\"folder\":\"Documents/Jobs\",\"mime\":\"application/pdf\",\"modifiedAt\":1797400000000,\"name\":\"Resume_2026.pdf\",\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\",\"size\":245120}"
        let twentySixResults = (0..<26).map { _ in validResult }.joined(separator: ",")
        let invalidPayloads = [
            "{\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"results\":[\(twentySixResults)]}",
            "{\"error\":null,\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"results\":[\(validResult)]}",
            "{\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"results\":[{\"folder\":\"Documents/Jobs\",\"mime\":null,\"modifiedAt\":1797400000000,\"name\":\"Resume_2026.pdf\",\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\",\"size\":245120}]}",
            "{\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"results\":[{\"extra\":true,\"folder\":\"Documents/Jobs\",\"mime\":\"application/pdf\",\"modifiedAt\":1797400000000,\"name\":\"Resume_2026.pdf\",\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\",\"size\":245120}]}",
            "{\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"results\":[{\"folder\":\"Documents/Jobs\",\"mime\":\"application/pdf\",\"modifiedAt\":1797400000000,\"name\":\"\",\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\",\"size\":245120}]}",
            "{\"requestId\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\",\"results\":[{\"folder\":\"Documents/Jobs\",\"mime\":\"application/pdf\",\"modifiedAt\":1797400000000,\"name\":\"Resume_2026.pdf\",\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\",\"size\":-1}]}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FileSearchResultsPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("FileFetchRequestPayload validation")
    func fileFetchRequestPayloadValidation() throws {
        let file = try TestSupport.loadJSON(ControlVectorFile.self, named: "control_packets.json")
        let vector = try #require(file.vectors.first { $0.type == "file_fetch_request" })

        let resultId = try #require(UUID(uuidString: "11111111-aaaa-4bbb-8ccc-222222222222"))
        guard case .fileFetchRequest(let decodedVector) = vector.envelope.payload else {
            Issue.record("expected file_fetch_request payload, got \(vector.envelope.payload)")
            return
        }
        #expect(decodedVector == FileFetchRequestPayload(resultId: resultId))

        let invalidPayloads = [
            "{\"extra\":true,\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\"}",
            "{\"resultId\":\"11111111-AAAA-4BBB-8CCC-222222222222\"}",
            "{\"resultId\":\"not-a-uuid\"}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FileFetchRequestPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("FileFetchStatusPayload validation")
    func fileFetchStatusPayloadValidation() throws {
        let file = try TestSupport.loadJSON(ControlVectorFile.self, named: "control_packets.json")
        let vector = try #require(file.vectors.first { $0.type == "file_fetch_status" })

        let resultId = try #require(UUID(uuidString: "11111111-aaaa-4bbb-8ccc-222222222222"))
        guard case .fileFetchStatus(let decodedVector) = vector.envelope.payload else {
            Issue.record("expected file_fetch_status payload, got \(vector.envelope.payload)")
            return
        }
        #expect(decodedVector == FileFetchStatusPayload(resultId: resultId, status: .awaitingApproval))
        #expect(try vector.envelope.canonicalJSONString() == vector.canonical)

        for status in FileFetchStatus.allCases {
            let payload = FileFetchStatusPayload(resultId: resultId, status: status)
            let data = try CanonicalJSON.encode(payload)
            #expect(try JSONDecoder().decode(FileFetchStatusPayload.self, from: data) == payload)
            let envelope = ControlEnvelope(payload: .fileFetchStatus(payload))
            #expect(try ControlEnvelope.decode(from: try envelope.canonicalJSON()) == envelope)
        }

        let invalidPayloads = [
            "{\"extra\":true,\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\",\"status\":\"awaiting_approval\"}",
            "{\"resultId\":\"11111111-AAAA-4BBB-8CCC-222222222222\",\"status\":\"awaiting_approval\"}",
            "{\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\",\"status\":null}",
            "{\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\"}",
            "{\"resultId\":\"11111111-aaaa-4bbb-8ccc-222222222222\",\"status\":\"approved\"}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FileFetchStatusPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("Phone number dialable vectors")
    func phoneNumberDialableVectors() throws {
        let file = try TestSupport.loadJSON(PhoneNumberVectorFile.self, named: "phone_numbers.json")
        #expect(file.protocolVersion == 1)
        #expect(!file.dialable.isEmpty)
        for testCase in file.dialable {
            #expect(PhoneNumberRules.isDialable(testCase.number) == testCase.dialable, "\(testCase.name)")
        }
    }

    @Test("MissedCallPayload omits absent optional fields")
    func missedCallOmitsAbsentOptionalFields() throws {
        let payload = MissedCallPayload(id: "7", at: 1_797_465_600_000)
        #expect(try CanonicalJSON.string(payload) == "{\"at\":1797465600000,\"id\":\"7\"}")
    }

    @Test("New call payloads reject invalid fields")
    func newCallPayloadsRejectInvalidFields() throws {
        let uuid = "11111111-2222-4333-8444-555555555555"
        func env(_ type: String, _ payload: String) -> Data {
            Data("{\"v\":1,\"id\":\"00000000-0000-4000-8000-000000000026\",\"ts\":1797465600026,\"type\":\"\(type)\",\"payload\":\(payload)}".utf8)
        }
        let bad: [Data] = [
            env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"\"}"),
            env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"+123456789012345678901234567890123\"}"),
            env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"555\\u00010199\"}"),
            env("call_dial", "{\"requestId\":\"not-a-uuid\",\"number\":\"+15550199\"}"),
            env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"+15550199\",\"extra\":1}"),
            env("call_dial_status", "{\"requestId\":\"\(uuid)\",\"status\":\"ringing\"}"),
            env("missed_calls_request", "{\"since\":-1}"),
            env("missed_calls_request", "{}"),
            env("missed_call", "{\"id\":\"\",\"at\":1}"),
            env("missed_call", "{\"id\":\"1\",\"at\":1,\"contact\":\"\"}"),
            env("missed_call", "{\"id\":\"1\",\"at\":1,\"number\":null}"),
        ]
        for data in bad {
            #expect(throws: (any Error).self) { _ = try ControlEnvelope.decode(from: data) }
        }
        _ = try ControlEnvelope.decode(from: env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"*67 555\"}"))
    }
}
