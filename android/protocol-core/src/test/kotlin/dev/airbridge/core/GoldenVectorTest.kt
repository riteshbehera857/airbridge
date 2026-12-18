package dev.airbridge.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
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
        assertEquals(16, file.vectors.size)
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
