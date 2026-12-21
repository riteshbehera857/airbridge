package dev.airbridge.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path

/** Runs the normative vectors in `protocol/schemas/vectors/`. */
class GoldenVectorTest {
    @Serializable
    data class PairingExpected(
        val v: Int,
        val id: String,
        val name: String,
        val host: String,
        val port: Int,
        val fp: String,
        val token: String
    )

    @Serializable
    data class PairingVector(
        val name: String,
        val uri: String,
        val valid: Boolean,
        val expected: PairingExpected? = null,
        val error: String? = null
    )

    @Serializable
    data class PairingVectorFile(val protocolVersion: Int, val vectors: List<PairingVector>)

    @Serializable
    data class ControlVector(
        val name: String,
        val type: String,
        val envelope: ControlEnvelope,
        val canonical: String
    )

    @Serializable
    data class ControlVectorFile(val protocolVersion: Int, val vectors: List<ControlVector>)

    @Serializable
    data class OtpCase(val name: String, val text: String, val expected: String? = null)

    @Serializable
    data class OtpVectorFile(val protocolVersion: Int, val cases: List<OtpCase>)

    @Serializable
    private data class PhoneDialableCase(val name: String, val number: String, val dialable: Boolean)

    @Serializable
    private data class PhoneNormalizeCase(val name: String, val input: String, val expected: String? = null)

    @Serializable
    private data class PhoneNumberVectorFile(
        val protocolVersion: Int,
        val description: String,
        val dialable: List<PhoneDialableCase>,
        val normalize: List<PhoneNormalizeCase>
    )

    @Test
    fun pairingQrVectors() {
        val file = load(PairingVectorFile.serializer(), "pairing_qr.json")
        assertEquals(1, file.protocolVersion)
        assertTrue(file.vectors.isNotEmpty())

        for (vector in file.vectors) {
            if (vector.valid) {
                val expected = vector.expected ?: error("${vector.name}: expected payload")
                val uri = PairingUri.parse(vector.uri)
                assertEquals(expected.v, uri.v, "${vector.name}: v")
                assertEquals(expected.id, uri.id, "${vector.name}: id")
                assertEquals(expected.name, uri.name, "${vector.name}: name")
                assertEquals(expected.host, uri.host, "${vector.name}: host")
                assertEquals(expected.port, uri.port, "${vector.name}: port")
                assertEquals(expected.fp, uri.fp, "${vector.name}: fp")
                assertEquals(expected.token, uri.token, "${vector.name}: token")
                // Canonical re-encoding reproduces the vector URI exactly.
                assertEquals(vector.uri, uri.encode(), "${vector.name}: re-encoded URI")
            } else {
                val expectedLabel = vector.error ?: error("${vector.name}: error label")
                val error = assertThrows<PairingUriException>("${vector.name}: expected $expectedLabel") {
                    PairingUri.parse(vector.uri)
                }
                assertEquals(expectedLabel, error.label, "${vector.name}: error label")
            }
        }
    }

    @Test
    fun controlPacketVectors() {
        val file = load(ControlVectorFile.serializer(), "control_packets.json")
        assertEquals(1, file.protocolVersion)
        assertEquals(27, file.vectors.size)
        assertEquals(
            PacketType.entries.toSet(),
            file.vectors.map { it.envelope.type }.toSet(),
            "one vector per packet type"
        )

        for (vector in file.vectors) {
            assertEquals(vector.type, vector.envelope.type.wire, "${vector.name}: type")

            val canonical = vector.envelope.canonicalJsonString()
            assertEquals(vector.canonical, canonical, "${vector.name}: canonical JSON")

            // Round-trip through the canonical form.
            val decoded = ControlEnvelope.decode(vector.canonical)
            assertEquals(vector.envelope, decoded, "${vector.name}: round-trip equality")
            assertEquals(vector.canonical, decoded.canonicalJsonString(), "${vector.name}: stable")
        }
    }

    @Test
    fun otpVectors() {
        val file = load(OtpVectorFile.serializer(), "otp_cases.json")
        assertEquals(1, file.protocolVersion)
        assertTrue(file.cases.isNotEmpty())

        for (case in file.cases) {
            assertEquals(case.expected, OtpExtractor.extract(case.text), "${case.name}: ${case.text}")
        }
    }

    @Test
    fun openUrlPayloadValidation() {
        val withTitle = OpenUrlPayload(url = "https://airbridge.dev/docs", title = "Docs")
        val withTitleJson = Json.encodeToString(OpenUrlPayload.serializer(), withTitle)
        assertEquals(withTitle, Json.decodeFromString(OpenUrlPayload.serializer(), withTitleJson))

        val withoutTitle = OpenUrlPayload(url = "http://example.com/path?a=1")
        val withoutTitleJson = Json.encodeToString(OpenUrlPayload.serializer(), withoutTitle)
        assertFalse(withoutTitleJson.contains("title"), "null title must be omitted: $withoutTitleJson")
        assertEquals(withoutTitle, Json.decodeFromString(OpenUrlPayload.serializer(), withoutTitleJson))

        assertTrue(OpenUrlPayload.isValidHttpUrl("https://airbridge.dev/" + "a".repeat(2026)))
        assertEquals(2048, ("https://airbridge.dev/" + "a".repeat(2026)).toByteArray(Charsets.UTF_8).size)

        val invalidUrls = listOf(
            "",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "tel:+15550199",
            "intent://scan/#Intent;scheme=zxing;end",
            "HTTP://EXAMPLE.COM",
            "https://example.com/with space",
            "https://example.com/with\nnewline",
            "https://example.com/with\u0007bell",
            "https://",
            "https://airbridge.dev/" + "a".repeat(2027)
        )
        for (raw in invalidUrls) {
            assertFalse(OpenUrlPayload.isValidHttpUrl(raw), "expected invalid URL: $raw")
            assertThrows<ProtocolException>("expected constructor reject: $raw") {
                OpenUrlPayload(url = raw)
            }
        }

        val extraField =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000017","ts":1797465600017,"type":"open_url","payload":{"url":"https://airbridge.dev","extra":true}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(extraField) }
        assertThrows<ProtocolException> { vectorJson.decodeFromString(ControlEnvelope.serializer(), extraField) }

        val emptyTitle =
            """{"url":"https://airbridge.dev","title":""}"""
        assertThrows<ProtocolException> { Json.decodeFromString(OpenUrlPayload.serializer(), emptyTitle) }

        val nullTitle =
            """{"url":"https://airbridge.dev","title":null}"""
        assertThrows<ProtocolException> { Json.decodeFromString(OpenUrlPayload.serializer(), nullTitle) }

        val tooLongTitle = "a".repeat(257)
        assertThrows<ProtocolException> { OpenUrlPayload(url = "https://airbridge.dev", title = tooLongTitle) }
    }

    @Test
    fun extractHttpUrlCases() {
        assertEquals("https://airbridge.dev/docs", OpenUrlPayload.extractHttpUrl("https://airbridge.dev/docs"))
        assertEquals("https://airbridge.dev/docs", OpenUrlPayload.extractHttpUrl("  https://airbridge.dev/docs  "))
        assertEquals(
            "https://airbridge.dev/docs",
            OpenUrlPayload.extractHttpUrl("Check this out: https://airbridge.dev/docs).")
        )
        assertEquals(
            "https://airbridge.dev/docs",
            OpenUrlPayload.extractHttpUrl("See (https://airbridge.dev/docs), really good!")
        )
        assertEquals(
            "https://airbridge.dev/docs",
            OpenUrlPayload.extractHttpUrl("Ref [https://airbridge.dev/docs]")
        )
        assertEquals(
            "https://en.wikipedia.org/wiki/Kotlin_(programming_language)",
            OpenUrlPayload.extractHttpUrl("Read https://en.wikipedia.org/wiki/Kotlin_(programming_language).")
        )
        assertNull(OpenUrlPayload.extractHttpUrl("Two links https://a.com and https://b.com"))
        assertNull(OpenUrlPayload.extractHttpUrl("javascript:alert(1)"))
        assertNull(OpenUrlPayload.extractHttpUrl("plain text without a link"))
        assertNull(OpenUrlPayload.extractHttpUrl("   "))
    }

    @Test
    fun ringDevicePayloadRoundTrip() {
        for (action in RingAction.entries) {
            val payload = RingDevicePayload(action)
            val envelope = ControlEnvelope.create(payload)
            val encoded = envelope.canonicalJsonString()
            val decoded = ControlEnvelope.decode(encoded)
            assertEquals(envelope, decoded)
            assertEquals(action, (decoded.payload as RingDevicePayload).action)
        }

        val badAction =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000018","ts":1797465600018,"type":"ring_device","payload":{"action":"vibrate"}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(badAction) }

        val extraField =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000018","ts":1797465600018,"type":"ring_device","payload":{"action":"start","extra":1}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(extraField) }
        assertThrows<ProtocolException> { vectorJson.decodeFromString(ControlEnvelope.serializer(), extraField) }
    }

    @Test
    fun `call action payloads round-trip for every action`() {
        val expectedPayloads = mapOf(
            CallAction.SILENCE to """{"action":"silence"}""",
            CallAction.REJECT to """{"action":"reject"}""",
            CallAction.ANSWER to """{"action":"answer"}""",
            CallAction.HANG_UP to """{"action":"hang_up"}"""
        )
        assertEquals(CallAction.entries.toSet(), expectedPayloads.keys)

        for (action in CallAction.entries) {
            val envelope = ControlEnvelope.create(
                payload = CallActionPayload(action),
                id = "00000000-0000-4000-8000-000000000112",
                ts = 1797465600112
            )
            val canonical = envelope.canonicalJsonString()
            val payloadJson = CanonicalJson.encode(envelope.toJsonElement()["payload"]!!)
            assertEquals(expectedPayloads.getValue(action), payloadJson, "payload for $action")
            assertEquals(envelope, ControlEnvelope.decode(canonical), "round-trip for $action")
        }

        val badAction =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000112","ts":1797465600112,"type":"call_action","payload":{"action":"mute"}}"""
        assertThrows<SerializationException> { ControlEnvelope.decode(badAction) }
    }

    @Test
    fun fileCancelPayloadValidation() {
        val transferId = "11111111-2222-4333-8444-555555555555"

        val withReason = FileCancelPayload(transferId = transferId, reason = "user_cancelled")
        val withReasonJson = Json.encodeToString(FileCancelPayload.serializer(), withReason)
        assertEquals(withReason, Json.decodeFromString(FileCancelPayload.serializer(), withReasonJson))

        val withoutReason = FileCancelPayload(transferId = transferId)
        val withoutReasonJson = Json.encodeToString(FileCancelPayload.serializer(), withoutReason)
        assertFalse(withoutReasonJson.contains("reason"), "null reason must be omitted: $withoutReasonJson")
        assertEquals(withoutReason, Json.decodeFromString(FileCancelPayload.serializer(), withoutReasonJson))

        val boundary256 = "r".repeat(256)
        assertEquals(boundary256, FileCancelPayload(transferId = transferId, reason = boundary256).reason)

        val tooLong257 = "r".repeat(257)
        assertThrows<ProtocolException> { FileCancelPayload(transferId = transferId, reason = tooLong257) }
        val multiByte257 = "\u00e9".repeat(128) + "a"
        assertEquals(257, multiByte257.toByteArray(Charsets.UTF_8).size)
        assertThrows<ProtocolException> { FileCancelPayload(transferId = transferId, reason = multiByte257) }

        assertThrows<ProtocolException> { FileCancelPayload(transferId = transferId, reason = "") }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileCancelPayload.serializer(),
                """{"transferId":"$transferId","reason":""}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileCancelPayload.serializer(),
                """{"transferId":"$transferId","reason":null}"""
            )
        }

        assertThrows<ProtocolException> { FileCancelPayload(transferId = "not-a-uuid") }
        assertThrows<ProtocolException> { FileCancelPayload(transferId = "6F9D2A4E-8B1C-4E7A-9D3F-2C5B8A1E4F60") }

        val extraField =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000019","ts":1797465600019,"type":"file_cancel","payload":{"transferId":"$transferId","reason":"user_cancelled","extra":true}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(extraField) }
        assertThrows<ProtocolException> { vectorJson.decodeFromString(ControlEnvelope.serializer(), extraField) }
    }

    @Test
    fun fileSearchRequestPayloadValidation() {
        val requestId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        val uppercaseRequestId = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"

        val withLimit = FileSearchRequestPayload(requestId = requestId, query = "resume pdf", limit = 10)
        val withLimitJson = Json.encodeToString(FileSearchRequestPayload.serializer(), withLimit)
        assertEquals(withLimit, Json.decodeFromString(FileSearchRequestPayload.serializer(), withLimitJson))
        assertEquals(1, FileSearchRequestPayload(requestId = requestId, query = "resume pdf", limit = 1).limit)
        assertEquals(25, FileSearchRequestPayload(requestId = requestId, query = "resume pdf", limit = 25).limit)

        val withoutLimit = FileSearchRequestPayload(requestId = requestId, query = "resume pdf")
        val withoutLimitJson = Json.encodeToString(FileSearchRequestPayload.serializer(), withoutLimit)
        assertFalse(withoutLimitJson.contains("limit"), "null limit must be omitted: $withoutLimitJson")
        assertEquals(withoutLimit, Json.decodeFromString(FileSearchRequestPayload.serializer(), withoutLimitJson))

        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchRequestPayload.serializer(),
                """{"requestId":"$requestId","query":"resume pdf","limit":null}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchRequestPayload.serializer(),
                """{"requestId":"$requestId","query":"resume pdf","limit":0}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchRequestPayload.serializer(),
                """{"requestId":"$requestId","query":"resume pdf","limit":26}"""
            )
        }
        assertThrows<ProtocolException> { FileSearchRequestPayload(requestId = requestId, query = "resume pdf", limit = 0) }
        assertThrows<ProtocolException> { FileSearchRequestPayload(requestId = requestId, query = "resume pdf", limit = 26) }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchRequestPayload.serializer(),
                """{"requestId":"$requestId","query":"resume pdf","limit":10.5}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchRequestPayload.serializer(),
                """{"requestId":"$requestId","query":"resume pdf","limit":"10"}"""
            )
        }

        assertThrows<ProtocolException> { FileSearchRequestPayload(requestId = requestId, query = "") }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchRequestPayload.serializer(),
                """{"requestId":"$requestId","query":""}"""
            )
        }

        val query257 = "q".repeat(257)
        assertEquals(257, query257.toByteArray(Charsets.UTF_8).size)
        assertThrows<ProtocolException> { FileSearchRequestPayload(requestId = requestId, query = query257) }
        val multiByte257 = "\u00e9".repeat(128) + "a"
        assertEquals(257, multiByte257.toByteArray(Charsets.UTF_8).size)
        assertThrows<ProtocolException> { FileSearchRequestPayload(requestId = requestId, query = multiByte257) }

        assertThrows<ProtocolException> { FileSearchRequestPayload(requestId = uppercaseRequestId, query = "resume pdf") }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchRequestPayload.serializer(),
                """{"requestId":"$uppercaseRequestId","query":"resume pdf"}"""
            )
        }

        val extraField =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000020","ts":1797465600020,"type":"file_search_request","payload":{"requestId":"$requestId","query":"resume pdf","limit":10,"extra":true}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(extraField) }
        assertThrows<ProtocolException> { vectorJson.decodeFromString(ControlEnvelope.serializer(), extraField) }
    }

    @Test
    fun fileSearchResultsPayloadValidation() {
        val requestId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        val resultId = "11111111-aaaa-4bbb-8ccc-222222222222"
        val result = FileSearchResult(
            resultId = resultId,
            name = "Resume_2026.pdf",
            folder = "Documents/Jobs",
            size = 245120,
            modifiedAt = 1797400000000,
            mime = "application/pdf"
        )
        val resultJson =
            """{"resultId":"$resultId","name":"Resume_2026.pdf","folder":"Documents/Jobs","size":245120,"modifiedAt":1797400000000,"mime":"application/pdf"}"""

        val withError = FileSearchResultsPayload(requestId = requestId, results = listOf(result), error = "partial")
        val withErrorJson = Json.encodeToString(FileSearchResultsPayload.serializer(), withError)
        assertEquals(withError, Json.decodeFromString(FileSearchResultsPayload.serializer(), withErrorJson))

        val bareResult = FileSearchResult(
            resultId = resultId,
            name = "Resume_2026.pdf",
            folder = "Documents/Jobs",
            size = 245120,
            modifiedAt = 1797400000000
        )
        val withoutOptionals = FileSearchResultsPayload(requestId = requestId, results = listOf(bareResult))
        val withoutOptionalsJson = Json.encodeToString(FileSearchResultsPayload.serializer(), withoutOptionals)
        assertFalse(withoutOptionalsJson.contains("\"error\""), "null error must be omitted: $withoutOptionalsJson")
        assertFalse(withoutOptionalsJson.contains("\"mime\""), "null mime must be omitted: $withoutOptionalsJson")
        assertEquals(
            withoutOptionals,
            Json.decodeFromString(FileSearchResultsPayload.serializer(), withoutOptionalsJson)
        )

        val emptyResults = FileSearchResultsPayload(requestId = requestId, results = emptyList())
        assertEquals(emptyResults, Json.decodeFromString(
            FileSearchResultsPayload.serializer(),
            Json.encodeToString(FileSearchResultsPayload.serializer(), emptyResults)
        ))

        val results26Json = (1..26).joinToString(prefix = "[", postfix = "]") { resultJson }
        assertThrows<ProtocolException> {
            FileSearchResultsPayload(requestId = requestId, results = List(26) { result })
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchResultsPayload.serializer(),
                """{"requestId":"$requestId","results":$results26Json}"""
            )
        }

        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchResultsPayload.serializer(),
                """{"requestId":"$requestId","results":[],"error":null}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchResultsPayload.serializer(),
                """{"requestId":"$requestId","results":[{"resultId":"$resultId","name":"Resume_2026.pdf","folder":"Documents/Jobs","size":245120,"modifiedAt":1797400000000,"mime":null}]}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchResultsPayload.serializer(),
                """{"requestId":"$requestId","results":[{"resultId":"$resultId","name":"Resume_2026.pdf","folder":"Documents/Jobs","size":245120,"modifiedAt":1797400000000,"mime":"application/pdf","extra":true}]}"""
            )
        }

        assertThrows<ProtocolException> {
            FileSearchResult(
                resultId = resultId,
                name = "",
                folder = "Documents/Jobs",
                size = 245120,
                modifiedAt = 1797400000000
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchResultsPayload.serializer(),
                """{"requestId":"$requestId","results":[{"resultId":"$resultId","name":"","folder":"Documents/Jobs","size":245120,"modifiedAt":1797400000000}]}"""
            )
        }

        assertThrows<ProtocolException> {
            FileSearchResult(
                resultId = resultId,
                name = "Resume_2026.pdf",
                folder = "Documents/Jobs",
                size = -1,
                modifiedAt = 1797400000000
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileSearchResultsPayload.serializer(),
                """{"requestId":"$requestId","results":[{"resultId":"$resultId","name":"Resume_2026.pdf","folder":"Documents/Jobs","size":-1,"modifiedAt":1797400000000}]}"""
            )
        }

        val extraField =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000021","ts":1797465600021,"type":"file_search_results","payload":{"requestId":"$requestId","results":[$resultJson],"extra":true}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(extraField) }
        assertThrows<ProtocolException> { vectorJson.decodeFromString(ControlEnvelope.serializer(), extraField) }
    }

    @Test
    fun fileFetchRequestPayloadValidation() {
        val resultId = "11111111-aaaa-4bbb-8ccc-222222222222"

        val payload = FileFetchRequestPayload(resultId = resultId)
        val payloadJson = Json.encodeToString(FileFetchRequestPayload.serializer(), payload)
        assertEquals(payload, Json.decodeFromString(FileFetchRequestPayload.serializer(), payloadJson))

        assertThrows<ProtocolException> { FileFetchRequestPayload(resultId = "not-a-uuid") }
        assertThrows<ProtocolException> { FileFetchRequestPayload(resultId = "11111111-AAAA-4BBB-8CCC-222222222222") }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                FileFetchRequestPayload.serializer(),
                """{"resultId":"not-a-uuid"}"""
            )
        }

        val extraField =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000022","ts":1797465600022,"type":"file_fetch_request","payload":{"resultId":"$resultId","extra":true}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(extraField) }
        assertThrows<ProtocolException> { vectorJson.decodeFromString(ControlEnvelope.serializer(), extraField) }
    }

    @Test
    fun fileFetchStatusPayloadValidation() {
        val resultId = "11111111-aaaa-4bbb-8ccc-222222222222"

        val file = load(ControlVectorFile.serializer(), "control_packets.json")
        val vector = file.vectors.first { it.type == "file_fetch_status" }
        assertEquals(
            FileFetchStatusPayload(resultId = resultId, status = FileFetchStatus.AWAITING_APPROVAL),
            vector.envelope.payload
        )
        assertEquals(vector.canonical, vector.envelope.canonicalJsonString())

        for (status in FileFetchStatus.entries) {
            val payload = FileFetchStatusPayload(resultId = resultId, status = status)
            val payloadJson = Json.encodeToString(FileFetchStatusPayload.serializer(), payload)
            assertEquals(payload, Json.decodeFromString(FileFetchStatusPayload.serializer(), payloadJson))
            val envelope = ControlEnvelope.create(payload)
            assertEquals(envelope, ControlEnvelope.decode(envelope.canonicalJsonString()))
        }

        assertThrows<ProtocolException> { FileFetchStatusPayload(resultId = "not-a-uuid", status = FileFetchStatus.DENIED) }
        assertThrows<ProtocolException> {
            FileFetchStatusPayload(resultId = "11111111-AAAA-4BBB-8CCC-222222222222", status = FileFetchStatus.DENIED)
        }

        val invalidPayloads = listOf(
            """{"resultId":"$resultId","status":"awaiting_approval","extra":true}""",
            """{"resultId":"11111111-AAAA-4BBB-8CCC-222222222222","status":"awaiting_approval"}""",
            """{"resultId":"$resultId","status":null}""",
            """{"resultId":"$resultId"}""",
            """{"resultId":"$resultId","status":"approved"}"""
        )
        for (raw in invalidPayloads) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                Json.decodeFromString(FileFetchStatusPayload.serializer(), raw)
            }
        }

        val extraField =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000023","ts":1797465600023,"type":"file_fetch_status","payload":{"resultId":"$resultId","status":"awaiting_approval","extra":true}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(extraField) }
        assertThrows<ProtocolException> { vectorJson.decodeFromString(ControlEnvelope.serializer(), extraField) }
    }

    @Test
    fun fileOfferPurposeValidation() {
        val transferId = "6f9d2a4e-8b1c-4e7a-9d3f-2c5b8a1e4f60"
        val file = OfferedFile(
            fileId = "b2e4c6a8-1d3f-4b5a-8c7e-9f0a1b2c3d4e",
            name = "clip.png",
            size = 1024,
            sha256 = "58fcf806ef186ad5be047b0519b0561964141e1c3b385e7ef8aa5c52d0d19dac"
        )
        val filesJson = """[{"fileId":"${file.fileId}","name":"${file.name}","size":${file.size},"sha256":"${file.sha256}"}]"""

        val defaultOffer = FileOfferPayload(transferId = transferId, files = listOf(file))
        assertEquals(FileTransferPurpose.FILE, defaultOffer.purpose)
        val defaultJson = Json.encodeToString(FileOfferPayload.serializer(), defaultOffer)
        assertFalse(defaultJson.contains("purpose"), "default file purpose must be omitted: $defaultJson")
        assertEquals(defaultOffer, Json.decodeFromString(FileOfferPayload.serializer(), defaultJson))
        assertEquals(defaultOffer, vectorJson.decodeFromString(FileOfferPayload.serializer(), defaultJson))

        val explicitFileJson = """{"transferId":"$transferId","files":$filesJson,"purpose":"file"}"""
        val decodedExplicitFile = Json.decodeFromString(FileOfferPayload.serializer(), explicitFileJson)
        assertEquals(FileTransferPurpose.FILE, decodedExplicitFile.purpose)
        val reencodedExplicitFile = Json.encodeToString(FileOfferPayload.serializer(), decodedExplicitFile)
        assertFalse(reencodedExplicitFile.contains("purpose"), "file purpose must be omitted: $reencodedExplicitFile")

        for (purpose in listOf(FileTransferPurpose.CLIPBOARD_IMAGE, FileTransferPurpose.CAMERA_CAPTURE)) {
            val offer = FileOfferPayload(transferId = transferId, files = listOf(file), purpose = purpose)
            val encoded = Json.encodeToString(FileOfferPayload.serializer(), offer)
            assertTrue(encoded.contains(""""purpose":"${purpose.wire}""""), "missing purpose in $encoded")
            assertEquals(offer, Json.decodeFromString(FileOfferPayload.serializer(), encoded))

            val envelope = ControlEnvelope.create(offer)
            val canonical = envelope.canonicalJsonString()
            val decoded = ControlEnvelope.decode(canonical)
            assertEquals(envelope, decoded)
            assertEquals(purpose, (decoded.payload as FileOfferPayload).purpose)
        }

        val invalidPurposes = listOf(
            """{"transferId":"$transferId","files":$filesJson,"purpose":null}""",
            """{"transferId":"$transferId","files":$filesJson,"purpose":""}""",
            """{"transferId":"$transferId","files":$filesJson,"purpose":"unknown"}""",
            """{"transferId":"$transferId","files":$filesJson,"purpose":123}"""
        )
        for (raw in invalidPurposes) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                Json.decodeFromString(FileOfferPayload.serializer(), raw)
            }
            assertThrows<ProtocolException>("expected reject with ignoreUnknownKeys for $raw") {
                vectorJson.decodeFromString(FileOfferPayload.serializer(), raw)
            }
        }

        val extraField =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000013","ts":1797465600013,"type":"file_offer","payload":{"transferId":"$transferId","files":$filesJson,"purpose":"clipboard_image","extra":true}}"""
        assertThrows<ProtocolException> { ControlEnvelope.decode(extraField) }
        assertThrows<ProtocolException> { vectorJson.decodeFromString(ControlEnvelope.serializer(), extraField) }
    }

    @Test
    fun transferTokenStoreRevokeTransfer() {
        val store = TransferTokenStore()
        val t1 = "6f9d2a4e-8b1c-4e7a-9d3f-2c5b8a1e4f60"
        val t2 = "66666666-7777-4888-8999-000000000000"
        val f1 = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val f2 = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

        val tok1 = store.issue(t1, f1)
        val tok2 = store.issue(t1, f2)
        val tokOther = store.issue(t2, f1)

        store.revokeTransfer(t1.uppercase())

        assertFalse(store.consume(t1, f1, tok1.token))
        assertFalse(store.consume(t1, f2, tok2.token))
        assertTrue(store.consume(t2, f1, tokOther.token))
    }

    @Test
    fun phoneNumberDialableVectors() {
        val file = load(PhoneNumberVectorFile.serializer(), "phone_numbers.json")
        assertEquals(1, file.protocolVersion)
        assertTrue(file.dialable.isNotEmpty())
        for (case in file.dialable) {
            assertEquals(case.dialable, PhoneNumberRules.isDialable(case.number), case.name)
        }
    }

    @Test
    fun missedCallOmitsAbsentOptionalFields() {
        val payload = MissedCallPayload(id = "7", at = 1797465600000)
        val envelope = ControlEnvelope.create(payload, id = "00000000-0000-4000-8000-000000000029", ts = 1797465600029)
        val json = CanonicalJson.encode(envelope.toJsonElement()["payload"]!!)
        assertEquals("""{"at":1797465600000,"id":"7"}""", json)
        assertEquals(envelope, ControlEnvelope.decode(envelope.canonicalJsonString()))
    }

    @Test
    fun newCallPayloadsRejectInvalidFields() {
        fun env(type: String, payload: String) =
            """{"v":1,"id":"00000000-0000-4000-8000-000000000026","ts":1797465600026,"type":"$type","payload":$payload}"""
        val uuid = "11111111-2222-4333-8444-555555555555"
        val bad = listOf(
            env("call_dial", """{"requestId":"$uuid","number":""}"""),
            env("call_dial", """{"requestId":"$uuid","number":"+123456789012345678901234567890123"}"""),
            env("call_dial", """{"requestId":"$uuid","number":"555\u00010199"}"""),
            env("call_dial", """{"requestId":"not-a-uuid","number":"+15550199"}"""),
            env("call_dial", """{"requestId":"$uuid","number":"+15550199","extra":1}"""),
            env("call_dial_status", """{"requestId":"$uuid","status":"ringing"}"""),
            env("missed_calls_request", """{"since":-1}"""),
            env("missed_calls_request", """{}"""),
            env("missed_call", """{"id":"","at":1}"""),
            env("missed_call", """{"id":"1","at":1,"contact":""}"""),
            env("missed_call", """{"id":"1","at":1,"number":null}""")
        )
        for (text in bad) {
            assertThrows<Exception>(text) { ControlEnvelope.decode(text) }
        }
        // A number that fails isDialable is still a valid payload (the phone replies invalid_number).
        ControlEnvelope.decode(env("call_dial", """{"requestId":"$uuid","number":"*67 555"}"""))
    }

    private fun <T> load(serializer: kotlinx.serialization.KSerializer<T>, name: String): T =
        vectorJson.decodeFromString(
            serializer,
            Files.readString(vectorsDirectory().resolve(name))
        )

    private companion object {
        val vectorJson = Json { ignoreUnknownKeys = true }
    }

    private fun vectorsDirectory(): Path {
        val candidates = listOf(
            Path.of("../protocol/schemas/vectors"), // when the working directory is android/
            Path.of("../../protocol/schemas/vectors"), // when it is android/protocol-core/
            Path.of("protocol/schemas/vectors")
        )
        for (candidate in candidates) {
            if (Files.isDirectory(candidate)) return candidate.toAbsolutePath().normalize()
        }
        var current: Path? = Path.of("").toAbsolutePath()
        while (current != null) {
            val candidate = current.resolve("protocol/schemas/vectors")
            if (Files.isDirectory(candidate)) return candidate
            current = current.parent
        }
        error("could not locate protocol/schemas/vectors from ${Path.of("").toAbsolutePath()}")
    }
}
