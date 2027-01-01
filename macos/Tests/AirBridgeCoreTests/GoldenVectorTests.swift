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
        #expect(file.vectors.count == 38)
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

        // `.clipboardImage`, `.cameraCapture`, and `.storageFetch` encode and round-trip.
        for purpose in [FileTransferPurpose.clipboardImage, .cameraCapture, .storageFetch] {
            let offer = FileOfferPayload(transferId: transferId, files: [file], purpose: purpose)
            let json = try CanonicalJSON.string(offer)
            #expect(json.contains("\"purpose\":\"\(purpose.rawValue)\""))
            #expect(!json.contains("\"destinationPath\""))
            let decoded = try JSONDecoder().decode(FileOfferPayload.self, from: Data(json.utf8))
            #expect(decoded == offer)
            #expect(decoded.purpose == purpose)
            #expect(decoded.destinationPath == nil)
        }

        // `destinationPath` encodes when present, omits when nil, and validates byte length.
        let withDestination = FileOfferPayload(
            transferId: transferId,
            files: [file],
            destinationPath: "home/Documents/Uploads"
        )
        let withDestinationJSON = try CanonicalJSON.string(withDestination)
        #expect(withDestinationJSON.contains("\"destinationPath\":\"home/Documents/Uploads\""))
        #expect(!withDestinationJSON.contains("\"purpose\""))
        #expect(
            try JSONDecoder().decode(FileOfferPayload.self, from: Data(withDestinationJSON.utf8))
                == withDestination
        )
        #expect(!defaultJSON.contains("\"destinationPath\""))

        // Explicit `"purpose": "file"` decodes to `.file`, then omits it on re-encode.
        let explicitFileJSON = "{\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"sha256\":\"\(hash)\",\"size\":128}],\"purpose\":\"file\",\"transferId\":\"\(transferId.uuidString.lowercased())\"}"
        let decodedExplicitFile = try JSONDecoder().decode(
            FileOfferPayload.self,
            from: Data(explicitFileJSON.utf8)
        )
        #expect(decodedExplicitFile.purpose == .file)
        #expect(!(try CanonicalJSON.string(decodedExplicitFile)).contains("\"purpose\""))

        // Reject null, unknown strings, empty strings, oversized destinationPath, and unexpected fields.
        let tooLongDest = String(repeating: "d", count: 1025)
        let invalidPayloads = [
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"purpose\":null}",
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"purpose\":\"unknown\"}",
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"purpose\":\"\"}",
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"destinationPath\":null}",
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"destinationPath\":\"\"}",
            "{\"transferId\":\"\(transferId.uuidString.lowercased())\",\"files\":[{\"fileId\":\"\(fileId.uuidString.lowercased())\",\"name\":\"clip.png\",\"size\":128,\"sha256\":\"\(hash)\"}],\"destinationPath\":\"\(tooLongDest)\"}",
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

    @Test("FsListRequestPayload validation")
    func fsListRequestPayloadValidation() throws {
        let requestId = try #require(UUID(uuidString: "22222222-aaaa-4bbb-8ccc-333333333333"))
        let rootsReq = FsListRequestPayload(requestId: requestId)
        let rootsJSON = try CanonicalJSON.string(rootsReq)
        #expect(rootsJSON == "{\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\"}")
        #expect(try JSONDecoder().decode(FsListRequestPayload.self, from: Data(rootsJSON.utf8)) == rootsReq)

        let fullReq = FsListRequestPayload(requestId: requestId, path: "home/Documents", includeHidden: true)
        let fullJSON = try CanonicalJSON.string(fullReq)
        #expect(try JSONDecoder().decode(FsListRequestPayload.self, from: Data(fullJSON.utf8)) == fullReq)

        let invalid = [
            "{\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"path\":null}",
            "{\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"path\":\"\"}",
            "{\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"path\":\"\(String(repeating: "p", count: 1025))\"}",
            "{\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"includeHidden\":null}",
            "{\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"extra\":1}",
            "{\"requestId\":\"22222222-AAAA-4BBB-8CCC-333333333333\"}",
        ]
        for raw in invalid {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FsListRequestPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("FsListResponsePayload validation")
    func fsListResponsePayloadValidation() throws {
        let requestId = try #require(UUID(uuidString: "22222222-aaaa-4bbb-8ccc-333333333333"))
        let entry = FsEntry(
            path: "home/Documents/Report.pdf",
            name: "Report.pdf",
            isDirectory: false,
            size: 102400,
            modifiedAt: 1797400000000,
            mime: "application/pdf",
            childCount: nil
        )
        let response = FsListResponsePayload(
            requestId: requestId,
            path: "",
            entries: [entry],
            writable: true
        )
        let json = try CanonicalJSON.string(response)
        #expect(!json.contains("\"error\""))
        #expect(!json.contains("\"childCount\""))
        #expect(try JSONDecoder().decode(FsListResponsePayload.self, from: Data(json.utf8)) == response)

        let withError = FsListResponsePayload(
            requestId: requestId,
            path: "home/Documents",
            entries: [],
            writable: false,
            error: "Permission denied"
        )
        let errorJSON = try CanonicalJSON.string(withError)
        #expect(try JSONDecoder().decode(FsListResponsePayload.self, from: Data(errorJSON.utf8)) == withError)

        let validEntry = "{\"isDirectory\":false,\"modifiedAt\":1,\"name\":\"a\",\"path\":\"home/a\",\"size\":0}"
        let tooManyEntries = (0..<501).map { _ in validEntry }.joined(separator: ",")
        let invalid = [
            "{\"entries\":[\(tooManyEntries)],\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"writable\":false}",
            "{\"entries\":[],\"error\":null,\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"writable\":false}",
            "{\"entries\":[],\"error\":\"\",\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"writable\":false}",
            "{\"entries\":[{\"isDirectory\":false,\"mime\":null,\"modifiedAt\":1,\"name\":\"a\",\"path\":\"home/a\",\"size\":0}],\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"writable\":false}",
            "{\"entries\":[{\"childCount\":null,\"isDirectory\":false,\"modifiedAt\":1,\"name\":\"a\",\"path\":\"home/a\",\"size\":0}],\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"writable\":false}",
            "{\"entries\":[{\"childCount\":-1,\"isDirectory\":false,\"modifiedAt\":1,\"name\":\"a\",\"path\":\"home/a\",\"size\":0}],\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"writable\":false}",
            "{\"entries\":[{\"extra\":true,\"isDirectory\":false,\"modifiedAt\":1,\"name\":\"a\",\"path\":\"home/a\",\"size\":0}],\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"writable\":false}",
            "{\"entries\":[],\"extra\":true,\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-333333333333\",\"writable\":false}",
        ]
        for raw in invalid {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FsListResponsePayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("FsReadRequestPayload validation")
    func fsReadRequestPayloadValidation() throws {
        let requestId = try #require(UUID(uuidString: "22222222-aaaa-4bbb-8ccc-444444444444"))
        let transferId = try #require(UUID(uuidString: "33333333-aaaa-4bbb-8ccc-555555555555"))
        let req = FsReadRequestPayload(requestId: requestId, path: "home/Report.pdf", transferId: transferId)
        let data = try CanonicalJSON.encode(req)
        #expect(try JSONDecoder().decode(FsReadRequestPayload.self, from: data) == req)

        let invalid = [
            "{\"path\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-444444444444\",\"transferId\":\"33333333-aaaa-4bbb-8ccc-555555555555\"}",
            "{\"path\":\"home/a\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-444444444444\",\"transferId\":\"33333333-AAAA-4BBB-8CCC-555555555555\"}",
            "{\"extra\":1,\"path\":\"home/a\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-444444444444\",\"transferId\":\"33333333-aaaa-4bbb-8ccc-555555555555\"}",
        ]
        for raw in invalid {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FsReadRequestPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("FsMkdirRequestPayload validation")
    func fsMkdirRequestPayloadValidation() throws {
        let requestId = try #require(UUID(uuidString: "22222222-aaaa-4bbb-8ccc-666666666666"))
        let req = FsMkdirRequestPayload(requestId: requestId, parentPath: "home/Documents", name: "Receipts")
        let data = try CanonicalJSON.encode(req)
        #expect(try JSONDecoder().decode(FsMkdirRequestPayload.self, from: data) == req)

        let invalid = [
            "{\"name\":\"\",\"parentPath\":\"home/Documents\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-666666666666\"}",
            "{\"name\":\"Receipts\",\"parentPath\":\"\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-666666666666\"}",
            "{\"name\":\"\(String(repeating: "n", count: 256))\",\"parentPath\":\"home/Documents\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-666666666666\"}",
            "{\"extra\":true,\"name\":\"Receipts\",\"parentPath\":\"home/Documents\",\"requestId\":\"22222222-aaaa-4bbb-8ccc-666666666666\"}",
        ]
        for raw in invalid {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FsMkdirRequestPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("FsOpResponsePayload validation")
    func fsOpResponsePayloadValidation() throws {
        let requestId = try #require(UUID(uuidString: "22222222-aaaa-4bbb-8ccc-666666666666"))
        let entry = FsEntry(
            path: "home/Documents/Receipts",
            name: "Receipts",
            isDirectory: true,
            size: 0,
            modifiedAt: 1797400000000
        )
        let ok = FsOpResponsePayload(requestId: requestId, ok: true, entry: entry)
        let okJSON = try CanonicalJSON.string(ok)
        #expect(!okJSON.contains("\"error\""))
        #expect(try JSONDecoder().decode(FsOpResponsePayload.self, from: Data(okJSON.utf8)) == ok)

        let err = FsOpResponsePayload(requestId: requestId, ok: false, error: "Read only")
        let errJSON = try CanonicalJSON.string(err)
        #expect(!errJSON.contains("\"entry\""))
        #expect(try JSONDecoder().decode(FsOpResponsePayload.self, from: Data(errJSON.utf8)) == err)

        let invalid = [
            "{\"entry\":null,\"ok\":true,\"requestId\":\"22222222-aaaa-4bbb-8ccc-666666666666\"}",
            "{\"error\":null,\"ok\":false,\"requestId\":\"22222222-aaaa-4bbb-8ccc-666666666666\"}",
            "{\"error\":\"\",\"ok\":false,\"requestId\":\"22222222-aaaa-4bbb-8ccc-666666666666\"}",
            "{\"extra\":1,\"ok\":true,\"requestId\":\"22222222-aaaa-4bbb-8ccc-666666666666\"}",
        ]
        for raw in invalid {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(FsOpResponsePayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("RemoteCapabilitiesRequestPayload validation")
    func remoteCapabilitiesRequestPayloadValidation() throws {
        let empty = RemoteCapabilitiesRequestPayload()
        let json = try CanonicalJSON.string(empty)
        #expect(json == "{}")
        #expect(try JSONDecoder().decode(RemoteCapabilitiesRequestPayload.self, from: Data(json.utf8)) == empty)

        #expect(throws: (any Error).self) {
            try JSONDecoder().decode(RemoteCapabilitiesRequestPayload.self, from: Data("{\"extra\":true}".utf8))
        }
    }

    @Test("RemoteCapabilitiesPayload validation")
    func remoteCapabilitiesPayloadValidation() throws {
        let actionId = try #require(UUID(uuidString: "22222222-3333-4444-8555-666666666666"))
        let summary = RemoteActionSummary(
            actionId: actionId,
            name: "Focus Mode",
            kind: .shortcut,
            requiresApproval: false,
            lanOnly: false
        )
        let payload = RemoteCapabilitiesPayload(
            enabled: true,
            accessibilityGranted: true,
            quickControlsEnabled: true,
            inputEnabled: true,
            inputLanOnly: false,
            actionsEnabled: true,
            rawShellEnabled: false,
            actions: [summary]
        )
        let data = try CanonicalJSON.encode(payload)
        #expect(try JSONDecoder().decode(RemoteCapabilitiesPayload.self, from: data) == payload)

        // 51 actions rejected.
        let oneAction = "{\"actionId\":\"22222222-3333-4444-8555-666666666666\",\"kind\":\"shortcut\",\"lanOnly\":false,\"name\":\"A\",\"requiresApproval\":false}"
        let fiftyOne = Array(repeating: oneAction, count: 51).joined(separator: ",")
        let tooManyJSON = "{\"accessibilityGranted\":true,\"actions\":[\(fiftyOne)],\"actionsEnabled\":true,\"enabled\":true,\"inputEnabled\":true,\"inputLanOnly\":false,\"quickControlsEnabled\":true,\"rawShellEnabled\":false}"
        #expect(throws: (any Error).self) {
            try JSONDecoder().decode(RemoteCapabilitiesPayload.self, from: Data(tooManyJSON.utf8))
        }

        // Extra field, uppercase UUID, empty name, >64 byte name rejected.
        let invalidPayloads = [
            "{\"accessibilityGranted\":true,\"actions\":[],\"actionsEnabled\":true,\"enabled\":true,\"extra\":1,\"inputEnabled\":true,\"inputLanOnly\":false,\"quickControlsEnabled\":true,\"rawShellEnabled\":false}",
            "{\"accessibilityGranted\":true,\"actions\":[{\"actionId\":\"22222222-3333-4444-8555-66666666666A\",\"kind\":\"shortcut\",\"lanOnly\":false,\"name\":\"A\",\"requiresApproval\":false}],\"actionsEnabled\":true,\"enabled\":true,\"inputEnabled\":true,\"inputLanOnly\":false,\"quickControlsEnabled\":true,\"rawShellEnabled\":false}",
            "{\"accessibilityGranted\":true,\"actions\":[{\"actionId\":\"22222222-3333-4444-8555-666666666666\",\"kind\":\"shortcut\",\"lanOnly\":false,\"name\":\"\",\"requiresApproval\":false}],\"actionsEnabled\":true,\"enabled\":true,\"inputEnabled\":true,\"inputLanOnly\":false,\"quickControlsEnabled\":true,\"rawShellEnabled\":false}",
            "{\"accessibilityGranted\":true,\"actions\":[{\"actionId\":\"22222222-3333-4444-8555-666666666666\",\"kind\":\"shortcut\",\"lanOnly\":false,\"name\":\"\(String(repeating: "é", count: 33))\",\"requiresApproval\":false}],\"actionsEnabled\":true,\"enabled\":true,\"inputEnabled\":true,\"inputLanOnly\":false,\"quickControlsEnabled\":true,\"rawShellEnabled\":false}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(RemoteCapabilitiesPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("RemoteSystemControlPayload validation")
    func remoteSystemControlPayloadValidation() throws {
        let requestId = try #require(UUID(uuidString: "33333333-4444-4555-8666-777777777777"))
        for command in RemoteSystemCommand.allCases {
            let payload = RemoteSystemControlPayload(requestId: requestId, command: command)
            let data = try CanonicalJSON.encode(payload)
            #expect(try JSONDecoder().decode(RemoteSystemControlPayload.self, from: data) == payload)
        }

        let invalidPayloads = [
            "{\"command\":\"reboot\",\"requestId\":\"33333333-4444-4555-8666-777777777777\"}",
            "{\"command\":\"play_pause\",\"extra\":true,\"requestId\":\"33333333-4444-4555-8666-777777777777\"}",
            "{\"command\":\"play_pause\",\"requestId\":\"33333333-4444-4555-8666-77777777777A\"}",
            "{\"command\":null,\"requestId\":\"33333333-4444-4555-8666-777777777777\"}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(RemoteSystemControlPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("RemoteInputPayload validation")
    func remoteInputPayloadValidation() throws {
        let validPayloads: [RemoteInputPayload] = [
            RemoteInputPayload(kind: .move, dx: 4096, dy: -4096),
            RemoteInputPayload(kind: .scroll, dx: 0, dy: 12),
            RemoteInputPayload(kind: .click),
            RemoteInputPayload(kind: .click, button: .right, count: 2),
            RemoteInputPayload(kind: .mouseDown, button: .left),
            RemoteInputPayload(kind: .mouseUp),
            RemoteInputPayload(kind: .text, text: "hello world"),
            RemoteInputPayload(kind: .key, key: .return),
            RemoteInputPayload(kind: .key, key: .c, modifiers: [.cmd]),
        ]
        for payload in validPayloads {
            let data = try CanonicalJSON.encode(payload)
            #expect(try JSONDecoder().decode(RemoteInputPayload.self, from: data) == payload)
        }

        // Empty modifiers omitted on encode.
        let keyEmptyMods = RemoteInputPayload(kind: .key, key: .a, modifiers: [])
        let keyEmptyModsJSON = try CanonicalJSON.string(keyEmptyMods)
        #expect(!keyEmptyModsJSON.contains("modifiers"))

        let invalidPayloads = [
            // Missing dx/dy on move
            "{\"kind\":\"move\",\"dx\":10}",
            // Out of range dx/dy
            "{\"kind\":\"move\",\"dx\":4097,\"dy\":0}",
            "{\"kind\":\"scroll\",\"dx\":0,\"dy\":-4097}",
            // Float on integer field
            "{\"kind\":\"move\",\"dx\":1.5,\"dy\":0}",
            // Forbidden fields per kind
            "{\"kind\":\"move\",\"dx\":1,\"dy\":2,\"button\":\"left\"}",
            "{\"kind\":\"scroll\",\"dx\":1,\"dy\":2,\"text\":\"hi\"}",
            "{\"kind\":\"click\",\"dx\":1,\"dy\":2}",
            "{\"kind\":\"click\",\"button\":null}",
            "{\"kind\":\"click\",\"count\":0}",
            "{\"kind\":\"click\",\"count\":4}",
            "{\"kind\":\"click\",\"count\":null}",
            "{\"kind\":\"mouse_down\",\"count\":1}",
            "{\"kind\":\"mouse_up\",\"key\":\"a\"}",
            "{\"kind\":\"text\",\"text\":\"\"}",
            "{\"kind\":\"text\",\"text\":\"\(String(repeating: "é", count: 257))\"}",
            "{\"kind\":\"text\",\"text\":\"hi\",\"modifiers\":[\"cmd\"]}",
            "{\"kind\":\"key\",\"key\":\"c\",\"modifiers\":[]}",
            "{\"kind\":\"key\",\"key\":\"c\",\"modifiers\":[\"cmd\",\"cmd\"]}",
            "{\"kind\":\"key\",\"key\":\"c\",\"modifiers\":null}",
            "{\"kind\":\"key\",\"key\":\"enter\"}",
            "{\"kind\":\"key\",\"key\":\"c\",\"count\":1}",
            "{\"kind\":\"move\",\"dx\":1,\"dy\":2,\"extra\":true}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(RemoteInputPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("RemoteActionRunPayload validation")
    func remoteActionRunPayloadValidation() throws {
        let requestId = try #require(UUID(uuidString: "44444444-5555-4666-8777-888888888888"))
        let actionId = try #require(UUID(uuidString: "22222222-3333-4444-8555-666666666666"))

        let validPayloads: [RemoteActionRunPayload] = [
            RemoteActionRunPayload(requestId: requestId, actionId: actionId),
            RemoteActionRunPayload(requestId: requestId, voiceQuery: "focus mode"),
            RemoteActionRunPayload(requestId: requestId, rawCommand: "ls -la"),
        ]
        for payload in validPayloads {
            let data = try CanonicalJSON.encode(payload)
            #expect(try JSONDecoder().decode(RemoteActionRunPayload.self, from: data) == payload)
        }

        let invalidPayloads = [
            // Zero choices
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\"}",
            // More than one choice
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"actionId\":\"22222222-3333-4444-8555-666666666666\",\"voiceQuery\":\"hi\"}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"voiceQuery\":\"hi\",\"rawCommand\":\"ls\"}",
            // Explicit null
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"actionId\":null}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"voiceQuery\":null}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"rawCommand\":null}",
            // Bounds
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"voiceQuery\":\"\"}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"voiceQuery\":\"\(String(repeating: "v", count: 257))\"}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"rawCommand\":\"\"}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"rawCommand\":\"\(String(repeating: "r", count: 513))\"}",
            // Extra field and uppercase UUID
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"voiceQuery\":\"hi\",\"extra\":true}",
            "{\"requestId\":\"44444444-5555-4666-8777-88888888888A\",\"voiceQuery\":\"hi\"}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(RemoteActionRunPayload.self, from: Data(raw.utf8))
            }
        }
    }

    @Test("RemoteResultPayload validation")
    func remoteResultPayloadValidation() throws {
        let requestId = try #require(UUID(uuidString: "44444444-5555-4666-8777-888888888888"))
        for status in RemoteResultStatus.allCases {
            let payload = RemoteResultPayload(requestId: requestId, status: status)
            let json = try CanonicalJSON.string(payload)
            #expect(!json.contains("output"))
            #expect(!json.contains("exitCode"))
            #expect(try JSONDecoder().decode(RemoteResultPayload.self, from: Data(json.utf8)) == payload)
        }

        let full = RemoteResultPayload(requestId: requestId, status: .failed, output: "err", exitCode: -255)
        let fullData = try CanonicalJSON.encode(full)
        #expect(try JSONDecoder().decode(RemoteResultPayload.self, from: fullData) == full)

        let invalidPayloads = [
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"unknown\"}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"ok\",\"output\":null}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"ok\",\"output\":\"\"}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"ok\",\"output\":\"\(String(repeating: "o", count: 4097))\"}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"ok\",\"exitCode\":null}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"ok\",\"exitCode\":256}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"ok\",\"exitCode\":-256}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"ok\",\"exitCode\":1.5}",
            "{\"requestId\":\"44444444-5555-4666-8777-888888888888\",\"status\":\"ok\",\"extra\":true}",
        ]
        for raw in invalidPayloads {
            #expect(throws: (any Error).self, "expected rejection for \(raw)") {
                try JSONDecoder().decode(RemoteResultPayload.self, from: Data(raw.utf8))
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
