package dev.airbridge.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

// Phone updates delivered by the Mac (PROTOCOL §6.35–6.37, §8.6).

object UpdateLimits {
    /** The largest `versionCode` Android accepts. */
    const val MAX_VERSION_CODE = 2_100_000_000

    /** 1 GiB, far above any build of this app. */
    const val MAX_APK_BYTES = 1_073_741_824L
    const val MAX_VERSION_NAME_BYTES = 64
    const val MAX_ERROR_BYTES = 64
}

@Serializable
enum class UpdateState(val wire: String) {
    @SerialName("current")
    CURRENT("current"),

    @SerialName("available")
    AVAILABLE("available"),

    @SerialName("downloading")
    DOWNLOADING("downloading"),

    @SerialName("ready")
    READY("ready"),

    @SerialName("installing")
    INSTALLING("installing"),

    @SerialName("failed")
    FAILED("failed");

    companion object {
        fun fromWire(wire: String): UpdateState? = entries.firstOrNull { it.wire == wire }
    }
}

private fun requireVersion(versionCode: Int, versionName: String) {
    if (versionCode !in 1..UpdateLimits.MAX_VERSION_CODE) {
        throw ProtocolException("invalid versionCode")
    }
    ProtocolValidation.requireByteLength(
        versionName,
        1..UpdateLimits.MAX_VERSION_NAME_BYTES,
        "versionName"
    )
}

@Serializable(with = UpdateOfferPayloadSerializer::class)
data class UpdateOfferPayload(
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val sha256: String,
    /** True when the user started the update on the Mac. */
    val requested: Boolean
) : PacketPayload {
    init {
        requireVersion(versionCode, versionName)
        if (size !in 1..UpdateLimits.MAX_APK_BYTES) throw ProtocolException("invalid size")
        ProtocolValidation.requireLowercaseHex(sha256, 64, "sha256")
    }

    override val type: PacketType get() = PacketType.UPDATE_OFFER
}

@Serializable(with = UpdateRequestPayloadSerializer::class)
data class UpdateRequestPayload(val transferId: String, val sha256: String) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
        ProtocolValidation.requireLowercaseHex(sha256, 64, "sha256")
    }

    override val type: PacketType get() = PacketType.UPDATE_REQUEST
}

@Serializable(with = UpdateStatusPayloadSerializer::class)
data class UpdateStatusPayload(
    val versionCode: Int,
    val versionName: String,
    val state: UpdateState,
    val error: String? = null
) : PacketPayload {
    init {
        requireVersion(versionCode, versionName)
        if (error != null) {
            ProtocolValidation.requireByteLength(error, 1..UpdateLimits.MAX_ERROR_BYTES, "error")
        }
    }

    override val type: PacketType get() = PacketType.UPDATE_STATUS
}

// MARK: - Strict serializers

/** A payload object with exactly [required] members, plus any of [optional]. */
private class StrictObject(
    decoder: Decoder,
    private val name: String,
    required: Set<String>,
    optional: Set<String> = emptySet()
) {
    private val obj: JsonObject

    init {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("$name requires a JSON decoder")
        obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("$name payload must be a JSON object")
        obj.keys.firstOrNull { it !in required && it !in optional }
            ?.let { throw ProtocolException("unexpected field $it") }
        required.firstOrNull { it !in obj.keys }
            ?.let { throw ProtocolException("missing field $it") }
    }

    private fun primitive(field: String): JsonPrimitive =
        obj[field] as? JsonPrimitive ?: throw ProtocolException("invalid field $field")

    fun string(field: String): String = primitive(field).takeIf { it.isString }?.content
        ?: throw ProtocolException("invalid field $field")

    fun optionalString(field: String): String? = if (field in obj.keys) string(field) else null

    fun long(field: String): Long = primitive(field).takeIf { !it.isString }?.longOrNull
        ?: throw ProtocolException("invalid field $field")

    fun int(field: String): Int = long(field).takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        ?: throw ProtocolException("invalid field $field")

    fun boolean(field: String): Boolean = primitive(field).takeIf { !it.isString }?.booleanOrNull
        ?: throw ProtocolException("invalid field $field")
}

private fun Encoder.encodeObject(value: JsonObject) {
    val jsonEncoder = this as? JsonEncoder ?: throw ProtocolException("payload requires a JSON encoder")
    jsonEncoder.encodeJsonElement(value)
}

internal object UpdateOfferPayloadSerializer : KSerializer<UpdateOfferPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.UpdateOfferPayload")

    override fun serialize(encoder: Encoder, value: UpdateOfferPayload) {
        encoder.encodeObject(
            buildJsonObject {
                put("versionCode", value.versionCode)
                put("versionName", value.versionName)
                put("size", value.size)
                put("sha256", value.sha256)
                put("requested", value.requested)
            }
        )
    }

    override fun deserialize(decoder: Decoder): UpdateOfferPayload {
        val obj = StrictObject(
            decoder,
            "update_offer",
            setOf("versionCode", "versionName", "size", "sha256", "requested")
        )
        return UpdateOfferPayload(
            versionCode = obj.int("versionCode"),
            versionName = obj.string("versionName"),
            size = obj.long("size"),
            sha256 = obj.string("sha256"),
            requested = obj.boolean("requested")
        )
    }
}

internal object UpdateRequestPayloadSerializer : KSerializer<UpdateRequestPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.UpdateRequestPayload")

    override fun serialize(encoder: Encoder, value: UpdateRequestPayload) {
        encoder.encodeObject(
            buildJsonObject {
                put("transferId", value.transferId)
                put("sha256", value.sha256)
            }
        )
    }

    override fun deserialize(decoder: Decoder): UpdateRequestPayload {
        val obj = StrictObject(decoder, "update_request", setOf("transferId", "sha256"))
        return UpdateRequestPayload(obj.string("transferId"), obj.string("sha256"))
    }
}

internal object UpdateStatusPayloadSerializer : KSerializer<UpdateStatusPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.UpdateStatusPayload")

    override fun serialize(encoder: Encoder, value: UpdateStatusPayload) {
        encoder.encodeObject(
            buildJsonObject {
                put("versionCode", value.versionCode)
                put("versionName", value.versionName)
                put("state", value.state.wire)
                if (value.error != null) put("error", value.error)
            }
        )
    }

    override fun deserialize(decoder: Decoder): UpdateStatusPayload {
        val obj = StrictObject(
            decoder,
            "update_status",
            required = setOf("versionCode", "versionName", "state"),
            optional = setOf("error")
        )
        return UpdateStatusPayload(
            versionCode = obj.int("versionCode"),
            versionName = obj.string("versionName"),
            state = UpdateState.fromWire(obj.string("state"))
                ?: throw ProtocolException("invalid field state"),
            error = obj.optionalString("error")
        )
    }
}
