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
        assertEquals(38, file.vectors.size)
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
    fun fileOfferDestinationPathAndStorageFetchValidation() {
        val transferId = "6f9d2a4e-8b1c-4e7a-9d3f-2c5b8a1e4f60"
        val file = OfferedFile(
            fileId = "b2e4c6a8-1d3f-4b5a-8c7e-9f0a1b2c3d4e",
            name = "Report.pdf",
            size = 1024,
            sha256 = "58fcf806ef186ad5be047b0519b0561964141e1c3b385e7ef8aa5c52d0d19dac"
        )
        val filesJson = """[{"fileId":"${file.fileId}","name":"${file.name}","size":${file.size},"sha256":"${file.sha256}"}]"""

        val bareOffer = FileOfferPayload(transferId = transferId, files = listOf(file))
        val bareJson = Json.encodeToString(FileOfferPayload.serializer(), bareOffer)
        assertFalse(bareJson.contains("purpose"), "default purpose must be omitted: $bareJson")
        assertFalse(bareJson.contains("destinationPath"), "null destinationPath must be omitted: $bareJson")

        val storageFetch = FileOfferPayload(
            transferId = transferId,
            files = listOf(file),
            purpose = FileTransferPurpose.STORAGE_FETCH
        )
        val storageFetchJson = Json.encodeToString(FileOfferPayload.serializer(), storageFetch)
        assertTrue(storageFetchJson.contains(""""purpose":"storage_fetch""""))
        assertEquals(storageFetch, Json.decodeFromString(FileOfferPayload.serializer(), storageFetchJson))
        assertEquals(storageFetch, vectorJson.decodeFromString(FileOfferPayload.serializer(), storageFetchJson))

        val uploadOffer = FileOfferPayload(
            transferId = transferId,
            files = listOf(file),
            destinationPath = "home/Documents"
        )
        val uploadJson = Json.encodeToString(FileOfferPayload.serializer(), uploadOffer)
        assertTrue(uploadJson.contains(""""destinationPath":"home/Documents""""))
        assertFalse(uploadJson.contains("purpose"))
        assertEquals(uploadOffer, Json.decodeFromString(FileOfferPayload.serializer(), uploadJson))

        val boundary1024 = "a".repeat(1024)
        assertEquals(boundary1024, FileOfferPayload(transferId, listOf(file), destinationPath = boundary1024).destinationPath)

        val tooLong1025 = "a".repeat(1025)
        assertThrows<ProtocolException> { FileOfferPayload(transferId, listOf(file), destinationPath = tooLong1025) }
        val multiByte1025 = "\u00e9".repeat(512) + "a"
        assertEquals(1025, multiByte1025.toByteArray(Charsets.UTF_8).size)
        assertThrows<ProtocolException> { FileOfferPayload(transferId, listOf(file), destinationPath = multiByte1025) }
        assertThrows<ProtocolException> { FileOfferPayload(transferId, listOf(file), destinationPath = "") }

        val invalidOffers = listOf(
            """{"transferId":"$transferId","files":$filesJson,"destinationPath":null}""",
            """{"transferId":"$transferId","files":$filesJson,"destinationPath":""}""",
            """{"transferId":"$transferId","files":$filesJson,"destinationPath":123}""",
            """{"transferId":"$transferId","files":$filesJson,"purpose":"storage_fetch","extra":true}"""
        )
        for (raw in invalidOffers) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                Json.decodeFromString(FileOfferPayload.serializer(), raw)
            }
            assertThrows<ProtocolException>("expected reject with ignoreUnknownKeys for $raw") {
                vectorJson.decodeFromString(FileOfferPayload.serializer(), raw)
            }
        }
    }

    @Test
    fun fsStoragePayloadsValidation() {
        val requestId = "22222222-aaaa-4bbb-8ccc-333333333333"
        val uppercaseId = requestId.uppercase()
        val transferId = "33333333-aaaa-4bbb-8ccc-555555555555"

        // fs_list_request
        val listRoot = FsListRequestPayload(requestId = requestId)
        val listRootJson = Json.encodeToString(FsListRequestPayload.serializer(), listRoot)
        assertFalse(listRootJson.contains("path"))
        assertFalse(listRootJson.contains("includeHidden"))
        assertEquals(listRoot, Json.decodeFromString(FsListRequestPayload.serializer(), listRootJson))

        val listDir = FsListRequestPayload(requestId = requestId, path = "home/Documents", includeHidden = true)
        val listDirJson = Json.encodeToString(FsListRequestPayload.serializer(), listDir)
        assertEquals(listDir, Json.decodeFromString(FsListRequestPayload.serializer(), listDirJson))
        assertEquals(listDir, vectorJson.decodeFromString(FsListRequestPayload.serializer(), listDirJson))

        val invalidListRequests = listOf(
            """{"requestId":"$uppercaseId"}""",
            """{"requestId":"$requestId","path":null}""",
            """{"requestId":"$requestId","path":""}""",
            """{"requestId":"$requestId","includeHidden":null}""",
            """{"requestId":"$requestId","includeHidden":"true"}""",
            """{"requestId":"$requestId","extra":1}"""
        )
        for (raw in invalidListRequests) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                vectorJson.decodeFromString(FsListRequestPayload.serializer(), raw)
            }
        }

        // fs_list_response
        val entry = FsEntry(
            path = "home/Documents/Report.pdf",
            name = "Report.pdf",
            isDirectory = false,
            size = 102400,
            modifiedAt = 1797400000000,
            mime = "application/pdf",
            childCount = null
        )
        val bareEntry = FsEntry(
            path = "home/Documents",
            name = "Documents",
            isDirectory = true,
            size = 0,
            modifiedAt = 1797400000000,
            childCount = 12
        )
        val listResp = FsListResponsePayload(
            requestId = requestId,
            path = "home/Documents",
            entries = listOf(entry, bareEntry),
            writable = true
        )
        val listRespJson = Json.encodeToString(FsListResponsePayload.serializer(), listResp)
        assertFalse(listRespJson.contains("\"error\""))
        assertFalse(listRespJson.contains("\"childCount\":null"))
        assertFalse(listRespJson.contains("\"mime\":null"))
        assertEquals(listResp, Json.decodeFromString(FsListResponsePayload.serializer(), listRespJson))

        val rootResp = FsListResponsePayload(
            requestId = requestId,
            path = "",
            entries = emptyList(),
            writable = false,
            error = "offline"
        )
        val rootRespJson = Json.encodeToString(FsListResponsePayload.serializer(), rootResp)
        assertEquals(rootResp, Json.decodeFromString(FsListResponsePayload.serializer(), rootRespJson))

        assertThrows<ProtocolException> {
            FsListResponsePayload(requestId, "home", List(501) { entry }, true)
        }
        val invalidListResponses = listOf(
            """{"requestId":"$uppercaseId","path":"","entries":[],"writable":false}""",
            """{"requestId":"$requestId","path":"","entries":[],"writable":"true"}""",
            """{"requestId":"$requestId","path":"","entries":[],"writable":false,"error":null}""",
            """{"requestId":"$requestId","path":"","entries":[],"writable":false,"extra":true}""",
            """{"requestId":"$requestId","path":"","entries":[{"path":"home","name":"Home","isDirectory":true,"size":0,"modifiedAt":1,"mime":null}],"writable":false}""",
            """{"requestId":"$requestId","path":"","entries":[{"path":"home","name":"Home","isDirectory":true,"size":0,"modifiedAt":1,"childCount":null}],"writable":false}""",
            """{"requestId":"$requestId","path":"","entries":[{"path":"home","name":"Home","isDirectory":true,"size":0,"modifiedAt":1,"extra":1}],"writable":false}"""
        )
        for (raw in invalidListResponses) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                vectorJson.decodeFromString(FsListResponsePayload.serializer(), raw)
            }
        }

        // fs_read_request
        val readReq = FsReadRequestPayload(requestId, "home/Documents/Report.pdf", transferId)
        val readReqJson = Json.encodeToString(FsReadRequestPayload.serializer(), readReq)
        assertEquals(readReq, Json.decodeFromString(FsReadRequestPayload.serializer(), readReqJson))
        assertThrows<ProtocolException> { FsReadRequestPayload(uppercaseId, "home/a", transferId) }
        assertThrows<ProtocolException> { FsReadRequestPayload(requestId, "", transferId) }
        assertThrows<ProtocolException> { FsReadRequestPayload(requestId, "home/a", transferId.uppercase()) }
        assertThrows<ProtocolException> {
            vectorJson.decodeFromString(
                FsReadRequestPayload.serializer(),
                """{"requestId":"$requestId","path":"home/a","transferId":"$transferId","extra":1}"""
            )
        }

        // fs_mkdir_request
        val mkdirReq = FsMkdirRequestPayload(requestId, "home/Documents", "Receipts")
        val mkdirReqJson = Json.encodeToString(FsMkdirRequestPayload.serializer(), mkdirReq)
        assertEquals(mkdirReq, Json.decodeFromString(FsMkdirRequestPayload.serializer(), mkdirReqJson))
        assertThrows<ProtocolException> { FsMkdirRequestPayload(uppercaseId, "home/Documents", "Receipts") }
        assertThrows<ProtocolException> { FsMkdirRequestPayload(requestId, "", "Receipts") }
        assertThrows<ProtocolException> { FsMkdirRequestPayload(requestId, "home/Documents", "") }
        assertThrows<ProtocolException> {
            vectorJson.decodeFromString(
                FsMkdirRequestPayload.serializer(),
                """{"requestId":"$requestId","parentPath":"home/Documents","name":"Receipts","extra":1}"""
            )
        }

        // fs_op_response
        val opOk = FsOpResponsePayload(requestId = requestId, ok = true, entry = bareEntry)
        val opOkJson = Json.encodeToString(FsOpResponsePayload.serializer(), opOk)
        assertFalse(opOkJson.contains("\"error\""))
        assertEquals(opOk, Json.decodeFromString(FsOpResponsePayload.serializer(), opOkJson))

        val opErr = FsOpResponsePayload(requestId = requestId, ok = false, error = "permission_denied")
        val opErrJson = Json.encodeToString(FsOpResponsePayload.serializer(), opErr)
        assertFalse(opErrJson.contains("\"entry\""))
        assertEquals(opErr, Json.decodeFromString(FsOpResponsePayload.serializer(), opErrJson))

        val invalidOpResponses = listOf(
            """{"requestId":"$uppercaseId","ok":true}""",
            """{"requestId":"$requestId","ok":"true"}""",
            """{"requestId":"$requestId","ok":true,"entry":null}""",
            """{"requestId":"$requestId","ok":false,"error":null}""",
            """{"requestId":"$requestId","ok":true,"extra":1}"""
        )
        for (raw in invalidOpResponses) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                vectorJson.decodeFromString(FsOpResponsePayload.serializer(), raw)
            }
        }
    }


    @Test
    fun remoteCapabilitiesRequestPayloadValidation() {
        val encoded = Json.encodeToString(
            RemoteCapabilitiesRequestPayload.serializer(),
            RemoteCapabilitiesRequestPayload
        )
        assertEquals("{}", encoded)
        assertEquals(
            RemoteCapabilitiesRequestPayload,
            Json.decodeFromString(RemoteCapabilitiesRequestPayload.serializer(), encoded)
        )
        assertThrows<ProtocolException> {
            Json.decodeFromString(RemoteCapabilitiesRequestPayload.serializer(), """{"extra":true}""")
        }
        assertThrows<ProtocolException> {
            vectorJson.decodeFromString(
                ControlEnvelope.serializer(),
                """{"v":1,"id":"00000000-0000-4000-8000-000000000024","ts":1797465600024,"type":"remote_capabilities_request","payload":{"extra":true}}"""
            )
        }
    }

    @Test
    fun remoteCapabilitiesPayloadValidation() {
        val actionId = "22222222-3333-4444-8555-666666666666"
        val summary = RemoteActionSummary(
            actionId = actionId,
            name = "Focus Mode",
            kind = RemoteActionKind.SHORTCUT,
            requiresApproval = false,
            lanOnly = false
        )
        val payload = RemoteCapabilitiesPayload(
            enabled = true,
            accessibilityGranted = true,
            quickControlsEnabled = true,
            inputEnabled = true,
            inputLanOnly = false,
            actionsEnabled = true,
            rawShellEnabled = false,
            actions = listOf(summary)
        )
        val encoded = Json.encodeToString(RemoteCapabilitiesPayload.serializer(), payload)
        assertEquals(payload, Json.decodeFromString(RemoteCapabilitiesPayload.serializer(), encoded))

        val oneAction =
            """{"actionId":"$actionId","kind":"shortcut","lanOnly":false,"name":"A","requiresApproval":false}"""
        val fiftyOne = (1..51).joinToString(prefix = "[", postfix = "]") { oneAction }
        val tooMany =
            """{"accessibilityGranted":true,"actions":$fiftyOne,"actionsEnabled":true,"enabled":true,"inputEnabled":true,"inputLanOnly":false,"quickControlsEnabled":true,"rawShellEnabled":false}"""
        assertThrows<ProtocolException> {
            Json.decodeFromString(RemoteCapabilitiesPayload.serializer(), tooMany)
        }

        val invalidPayloads = listOf(
            """{"accessibilityGranted":true,"actions":[],"actionsEnabled":true,"enabled":true,"extra":1,"inputEnabled":true,"inputLanOnly":false,"quickControlsEnabled":true,"rawShellEnabled":false}""",
            """{"accessibilityGranted":"true","actions":[],"actionsEnabled":true,"enabled":true,"inputEnabled":true,"inputLanOnly":false,"quickControlsEnabled":true,"rawShellEnabled":false}""",
            """{"accessibilityGranted":true,"actions":[],"actionsEnabled":true,"enabled":null,"inputEnabled":true,"inputLanOnly":false,"quickControlsEnabled":true,"rawShellEnabled":false}""",
            """{"accessibilityGranted":true,"actions":[{"actionId":"22222222-3333-4444-8555-66666666666A","kind":"shortcut","lanOnly":false,"name":"A","requiresApproval":false}],"actionsEnabled":true,"enabled":true,"inputEnabled":true,"inputLanOnly":false,"quickControlsEnabled":true,"rawShellEnabled":false}""",
            """{"accessibilityGranted":true,"actions":[{"actionId":"$actionId","kind":"shortcut","lanOnly":false,"name":"","requiresApproval":false}],"actionsEnabled":true,"enabled":true,"inputEnabled":true,"inputLanOnly":false,"quickControlsEnabled":true,"rawShellEnabled":false}""",
            """{"accessibilityGranted":true,"actions":[{"actionId":"$actionId","kind":"shortcut","lanOnly":false,"name":"${"\u00e9".repeat(33)}","requiresApproval":false}],"actionsEnabled":true,"enabled":true,"inputEnabled":true,"inputLanOnly":false,"quickControlsEnabled":true,"rawShellEnabled":false}"""
        )
        for (raw in invalidPayloads) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                Json.decodeFromString(RemoteCapabilitiesPayload.serializer(), raw)
            }
        }
    }

    @Test
    fun remoteSystemControlPayloadValidation() {
        val requestId = "33333333-4444-4555-8666-777777777777"
        for (command in RemoteSystemCommand.entries) {
            val payload = RemoteSystemControlPayload(requestId = requestId, command = command)
            val encoded = Json.encodeToString(RemoteSystemControlPayload.serializer(), payload)
            assertEquals(payload, Json.decodeFromString(RemoteSystemControlPayload.serializer(), encoded))
        }

        val invalidPayloads = listOf(
            """{"command":"reboot","requestId":"$requestId"}""",
            """{"command":"play_pause","extra":true,"requestId":"$requestId"}""",
            """{"command":"play_pause","requestId":"33333333-4444-4555-8666-77777777777A"}""",
            """{"command":null,"requestId":"$requestId"}"""
        )
        for (raw in invalidPayloads) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                Json.decodeFromString(RemoteSystemControlPayload.serializer(), raw)
            }
        }
    }

    @Test
    fun remoteInputPayloadValidation() {
        val validPayloads = listOf(
            RemoteInputPayload(kind = RemoteInputKind.MOVE, dx = 4096, dy = -4096),
            RemoteInputPayload(kind = RemoteInputKind.SCROLL, dx = 0, dy = 12),
            RemoteInputPayload(kind = RemoteInputKind.CLICK),
            RemoteInputPayload(kind = RemoteInputKind.CLICK, button = RemoteMouseButton.RIGHT, count = 2),
            RemoteInputPayload(kind = RemoteInputKind.MOUSE_DOWN, button = RemoteMouseButton.LEFT),
            RemoteInputPayload(kind = RemoteInputKind.MOUSE_UP),
            RemoteInputPayload(kind = RemoteInputKind.TEXT, text = "hello world"),
            RemoteInputPayload(kind = RemoteInputKind.KEY, key = RemoteKey.RETURN),
            RemoteInputPayload(kind = RemoteInputKind.KEY, key = RemoteKey.C, modifiers = listOf(RemoteKeyModifier.CMD))
        )
        for (payload in validPayloads) {
            val encoded = Json.encodeToString(RemoteInputPayload.serializer(), payload)
            assertEquals(payload, Json.decodeFromString(RemoteInputPayload.serializer(), encoded))
        }

        val emptyModsEncoded = Json.encodeToString(
            RemoteInputPayload.serializer(),
            RemoteInputPayload(kind = RemoteInputKind.KEY, key = RemoteKey.A, modifiers = emptyList())
        )
        assertFalse(emptyModsEncoded.contains("modifiers"), "empty modifiers must be omitted: $emptyModsEncoded")

        val invalidPayloads = listOf(
            """{"kind":"move","dx":10}""",
            """{"kind":"move","dx":4097,"dy":0}""",
            """{"kind":"scroll","dx":0,"dy":-4097}""",
            """{"kind":"move","dx":1.5,"dy":0}""",
            """{"kind":"move","dx":"1","dy":0}""",
            """{"kind":"move","dx":1,"dy":2,"button":"left"}""",
            """{"kind":"scroll","dx":1,"dy":2,"text":"hi"}""",
            """{"kind":"click","dx":1,"dy":2}""",
            """{"kind":"click","button":null}""",
            """{"kind":"click","count":0}""",
            """{"kind":"click","count":4}""",
            """{"kind":"click","count":null}""",
            """{"kind":"mouse_down","count":1}""",
            """{"kind":"mouse_up","key":"a"}""",
            """{"kind":"text","text":""}""",
            """{"kind":"text","text":"${"\u00e9".repeat(257)}"}""",
            """{"kind":"text","text":"hi","modifiers":["cmd"]}""",
            """{"kind":"key","key":"c","modifiers":[]}""",
            """{"kind":"key","key":"c","modifiers":["cmd","cmd"]}""",
            """{"kind":"key","key":"c","modifiers":null}""",
            """{"kind":"key","key":"enter"}""",
            """{"kind":"key","key":"c","count":1}""",
            """{"kind":"move","dx":1,"dy":2,"extra":true}"""
        )
        for (raw in invalidPayloads) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                Json.decodeFromString(RemoteInputPayload.serializer(), raw)
            }
        }
    }

    @Test
    fun remoteActionRunPayloadValidation() {
        val requestId = "44444444-5555-4666-8777-888888888888"
        val actionId = "22222222-3333-4444-8555-666666666666"

        val validPayloads = listOf(
            RemoteActionRunPayload(requestId = requestId, actionId = actionId),
            RemoteActionRunPayload(requestId = requestId, voiceQuery = "focus mode"),
            RemoteActionRunPayload(requestId = requestId, rawCommand = "ls -la")
        )
        for (payload in validPayloads) {
            val encoded = Json.encodeToString(RemoteActionRunPayload.serializer(), payload)
            assertEquals(payload, Json.decodeFromString(RemoteActionRunPayload.serializer(), encoded))
        }

        val invalidPayloads = listOf(
            """{"requestId":"$requestId"}""",
            """{"requestId":"$requestId","actionId":"$actionId","voiceQuery":"hi"}""",
            """{"requestId":"$requestId","voiceQuery":"hi","rawCommand":"ls"}""",
            """{"requestId":"$requestId","actionId":null}""",
            """{"requestId":"$requestId","voiceQuery":null}""",
            """{"requestId":"$requestId","rawCommand":null}""",
            """{"requestId":"$requestId","voiceQuery":""}""",
            """{"requestId":"$requestId","voiceQuery":"${"v".repeat(257)}"}""",
            """{"requestId":"$requestId","rawCommand":""}""",
            """{"requestId":"$requestId","rawCommand":"${"r".repeat(513)}"}""",
            """{"requestId":"$requestId","voiceQuery":"hi","extra":true}""",
            """{"requestId":"44444444-5555-4666-8777-88888888888A","voiceQuery":"hi"}"""
        )
        for (raw in invalidPayloads) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                Json.decodeFromString(RemoteActionRunPayload.serializer(), raw)
            }
        }
    }

    @Test
    fun remoteResultPayloadValidation() {
        val requestId = "44444444-5555-4666-8777-888888888888"
        for (status in RemoteResultStatus.entries) {
            val payload = RemoteResultPayload(requestId = requestId, status = status)
            val encoded = Json.encodeToString(RemoteResultPayload.serializer(), payload)
            assertFalse(encoded.contains("output"), "null output must be omitted: $encoded")
            assertFalse(encoded.contains("exitCode"), "null exitCode must be omitted: $encoded")
            assertEquals(payload, Json.decodeFromString(RemoteResultPayload.serializer(), encoded))
        }

        val full = RemoteResultPayload(
            requestId = requestId,
            status = RemoteResultStatus.FAILED,
            output = "err",
            exitCode = -255
        )
        val fullJson = Json.encodeToString(RemoteResultPayload.serializer(), full)
        assertEquals(full, Json.decodeFromString(RemoteResultPayload.serializer(), fullJson))

        val invalidPayloads = listOf(
            """{"requestId":"$requestId","status":"unknown"}""",
            """{"requestId":"$requestId","status":"ok","output":null}""",
            """{"requestId":"$requestId","status":"ok","output":""}""",
            """{"requestId":"$requestId","status":"ok","output":"${"o".repeat(4097)}"}""",
            """{"requestId":"$requestId","status":"ok","exitCode":null}""",
            """{"requestId":"$requestId","status":"ok","exitCode":256}""",
            """{"requestId":"$requestId","status":"ok","exitCode":-256}""",
            """{"requestId":"$requestId","status":"ok","exitCode":1.5}""",
            """{"requestId":"$requestId","status":"ok","exitCode":"0"}""",
            """{"requestId":"$requestId","status":"ok","extra":true}"""
        )
        for (raw in invalidPayloads) {
            assertThrows<ProtocolException>("expected reject for $raw") {
                Json.decodeFromString(RemoteResultPayload.serializer(), raw)
            }
        }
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
