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
        #expect(file.vectors.count == 18)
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
}
