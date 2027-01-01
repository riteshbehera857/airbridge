package dev.airbridge.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.security.MessageDigest
import java.util.UUID

// MARK: - Limits

object ProtocolLimits {
    /** Largest integer exactly representable in IEEE-754 double (2^53 - 1). */
    const val MAX_SAFE_INTEGER: Long = 9_007_199_254_740_991L
}

// MARK: - Errors

open class ProtocolException(message: String) : Exception(message)

class UnknownPacketTypeException(val packetType: String) :
    ProtocolException("unknown packet type $packetType")

// MARK: - Hex and hashing

object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            out.append(DIGITS[value ushr 4]).append(DIGITS[value and 0x0f])
        }
        return out.toString()
    }

    fun decode(value: String): ByteArray? {
        if (value.length % 2 != 0) return null
        val out = ByteArray(value.length / 2)
        for (index in out.indices) {
            val high = nibble(value[index * 2]) ?: return null
            val low = nibble(value[index * 2 + 1]) ?: return null
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    /** Protocol hex is lowercase only and exactly [count] characters. */
    fun isValid(value: String, count: Int): Boolean {
        if (value.length != count) return false
        return value.all { it in '0'..'9' || it in 'a'..'f' }
    }

    private fun nibble(char: Char): Int? = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> null
    }
}

object Sha256 {
    fun digest(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun hex(bytes: ByteArray): String = Hex.encode(digest(bytes))

    fun hex(text: String): String = hex(text.toByteArray(Charsets.UTF_8))

    fun newDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")
}

// MARK: - Validation

internal object ProtocolValidation {
    fun requireCanonicalUuid(value: String, field: String) {
        val uuid = try {
            UUID.fromString(value)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (uuid == null || uuid.toString() != value) {
            throw ProtocolException("invalid $field")
        }
    }

    fun requireLowercaseHex(value: String, count: Int, field: String) {
        if (!Hex.isValid(value, count)) throw ProtocolException("invalid $field")
    }

    fun requireByteLength(value: String, range: IntRange, field: String) {
        if (value.toByteArray(Charsets.UTF_8).size !in range) {
            throw ProtocolException("invalid $field")
        }
    }

    fun requireSafeInteger(value: Long, field: String, minimum: Long = 0) {
        if (value < minimum || value > ProtocolLimits.MAX_SAFE_INTEGER) {
            throw ProtocolException("invalid $field")
        }
    }
}

// MARK: - Canonical JSON (RFC 8785 JCS)

/**
 * RFC 8785-style canonical JSON for the ASCII, integer-only values used by AirBridge v1:
 * UTF-8, object keys sorted by UTF-16 code units, compact output, JCS string escaping.
 */
object CanonicalJson {
    fun encode(element: JsonElement): String = buildString { write(element, this) }

    fun encodeToBytes(element: JsonElement): ByteArray = encode(element).toByteArray(Charsets.UTF_8)

    fun encode(serializer: KSerializer<*>, value: Any?): String {
        @Suppress("UNCHECKED_CAST")
        val typed = serializer as KSerializer<Any?>
        return encode(Json.encodeToJsonElement(typed, value))
    }

    private fun write(element: JsonElement, out: StringBuilder) {
        when (element) {
            is JsonObject -> {
                out.append('{')
                var first = true
                for (key in element.keys.sorted()) {
                    if (!first) out.append(',')
                    first = false
                    appendString(key, out)
                    out.append(':')
                    write(element.getValue(key), out)
                }
                out.append('}')
            }

            is JsonArray -> {
                out.append('[')
                element.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    write(item, out)
                }
                out.append(']')
            }

            is JsonNull -> out.append("null")

            is JsonPrimitive -> {
                if (element.isString) {
                    appendString(element.content, out)
                } else {
                    out.append(element.content)
                }
            }
        }
    }

    private fun appendString(value: String, out: StringBuilder) {
        out.append('"')
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> when {
                    char < ' ' -> out.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                    char.isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate() -> {
                        out.append(char).append(value[index + 1])
                        index += 1
                    }
                    char.isSurrogate() -> out.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                    else -> out.append(char)
                }
            }
            index += 1
        }
        out.append('"')
    }
}

// MARK: - Shared enums

@Serializable
enum class DeviceOs(val wire: String) {
    @SerialName("macos")
    MACOS("macos"),

    @SerialName("android")
    ANDROID("android");

    companion object {
        fun fromWire(wire: String): DeviceOs? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
enum class PairRejectReason(val wire: String) {
    @SerialName("declined")
    DECLINED("declined"),

    @SerialName("bad_token")
    BAD_TOKEN("bad_token"),

    @SerialName("busy")
    BUSY("busy"),

    @SerialName("timeout")
    TIMEOUT("timeout");

    companion object {
        fun fromWire(wire: String): PairRejectReason? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
enum class CallState(val wire: String) {
    @SerialName("ringing")
    RINGING("ringing"),

    @SerialName("active")
    ACTIVE("active"),

    @SerialName("ended")
    ENDED("ended");

    companion object {
        fun fromWire(wire: String): CallState? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
enum class CallAction(val wire: String) {
    @SerialName("silence")
    SILENCE("silence"),

    @SerialName("reject")
    REJECT("reject");

    companion object {
        fun fromWire(wire: String): CallAction? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
enum class FileRejectReason(val wire: String) {
    @SerialName("declined")
    DECLINED("declined"),

    @SerialName("busy")
    BUSY("busy"),

    @SerialName("too_large")
    TOO_LARGE("too_large"),

    @SerialName("error")
    ERROR("error");

    companion object {
        fun fromWire(wire: String): FileRejectReason? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
enum class FileTransferPurpose(val wire: String) {
    @SerialName("file")
    FILE("file"),

    @SerialName("clipboard_image")
    CLIPBOARD_IMAGE("clipboard_image"),

    @SerialName("camera_capture")
    CAMERA_CAPTURE("camera_capture"),

    @SerialName("storage_fetch")
    STORAGE_FETCH("storage_fetch");

    companion object {
        fun fromWire(wire: String): FileTransferPurpose? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
enum class RingAction(val wire: String) {
    @SerialName("start")
    START("start"),

    @SerialName("stop")
    STOP("stop");

    companion object {
        fun fromWire(wire: String): RingAction? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
enum class FileFetchStatus(val wire: String) {
    @SerialName("awaiting_approval")
    AWAITING_APPROVAL("awaiting_approval"),

    @SerialName("denied")
    DENIED("denied"),

    @SerialName("unavailable")
    UNAVAILABLE("unavailable");

    companion object {
        fun fromWire(wire: String): FileFetchStatus? = entries.firstOrNull { it.wire == wire }
    }
}

// MARK: - Packet type

@Serializable
enum class PacketType(val wire: String) {
    @SerialName("ping")
    PING("ping"),

    @SerialName("pong")
    PONG("pong"),

    @SerialName("pair_request")
    PAIR_REQUEST("pair_request"),

    @SerialName("pair_accept")
    PAIR_ACCEPT("pair_accept"),

    @SerialName("pair_reject")
    PAIR_REJECT("pair_reject"),

    @SerialName("device_status")
    DEVICE_STATUS("device_status"),

    @SerialName("clipboard_set")
    CLIPBOARD_SET("clipboard_set"),

    @SerialName("notification_post")
    NOTIFICATION_POST("notification_post"),

    @SerialName("notification_dismiss")
    NOTIFICATION_DISMISS("notification_dismiss"),

    @SerialName("notification_reply")
    NOTIFICATION_REPLY("notification_reply"),

    @SerialName("call_state")
    CALL_STATE("call_state"),

    @SerialName("call_action")
    CALL_ACTION("call_action"),

    @SerialName("file_offer")
    FILE_OFFER("file_offer"),

    @SerialName("file_accept")
    FILE_ACCEPT("file_accept"),

    @SerialName("file_reject")
    FILE_REJECT("file_reject"),

    @SerialName("file_complete")
    FILE_COMPLETE("file_complete"),

    @SerialName("open_url")
    OPEN_URL("open_url"),

    @SerialName("ring_device")
    RING_DEVICE("ring_device"),

    @SerialName("file_cancel")
    FILE_CANCEL("file_cancel"),

    @SerialName("file_search_request")
    FILE_SEARCH_REQUEST("file_search_request"),

    @SerialName("file_search_results")
    FILE_SEARCH_RESULTS("file_search_results"),

    @SerialName("file_fetch_request")
    FILE_FETCH_REQUEST("file_fetch_request"),

    @SerialName("file_fetch_status")
    FILE_FETCH_STATUS("file_fetch_status"),

    @SerialName("fs_list_request")
    FS_LIST_REQUEST("fs_list_request"),

    @SerialName("fs_list_response")
    FS_LIST_RESPONSE("fs_list_response"),

    @SerialName("fs_read_request")
    FS_READ_REQUEST("fs_read_request"),

    @SerialName("fs_mkdir_request")
    FS_MKDIR_REQUEST("fs_mkdir_request"),

    @SerialName("fs_op_response")
    FS_OP_RESPONSE("fs_op_response");

    companion object {
        fun fromWire(wire: String): PacketType? = entries.firstOrNull { it.wire == wire }
    }
}

// MARK: - Payload union

sealed interface PacketPayload {
    val type: PacketType
}

// MARK: - Payload: ping / pong

@Serializable
data class PingPayload(val nonce: String) : PacketPayload {
    init {
        ProtocolValidation.requireByteLength(nonce, 1..64, "nonce")
    }

    override val type: PacketType get() = PacketType.PING
}

@Serializable
data class PongPayload(val nonce: String) : PacketPayload {
    init {
        ProtocolValidation.requireByteLength(nonce, 1..64, "nonce")
    }

    override val type: PacketType get() = PacketType.PONG
}

// MARK: - Payload: pairing

@Serializable
data class PairRequestPayload(
    val deviceId: String,
    val name: String,
    val os: DeviceOs,
    val fp: String,
    val token: String
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(deviceId, "deviceId")
        ProtocolValidation.requireByteLength(name, 1..64, "name")
        ProtocolValidation.requireLowercaseHex(fp, 64, "fp")
        ProtocolValidation.requireLowercaseHex(token, 32, "token")
    }

    override val type: PacketType get() = PacketType.PAIR_REQUEST
}

@Serializable
data class PairAcceptPayload(
    val deviceId: String,
    val name: String,
    val os: DeviceOs,
    val fp: String
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(deviceId, "deviceId")
        ProtocolValidation.requireByteLength(name, 1..64, "name")
        ProtocolValidation.requireLowercaseHex(fp, 64, "fp")
    }

    override val type: PacketType get() = PacketType.PAIR_ACCEPT
}

@Serializable
data class PairRejectPayload(val reason: PairRejectReason) : PacketPayload {
    override val type: PacketType get() = PacketType.PAIR_REJECT
}

// MARK: - Payload: device status

@Serializable
data class BatteryStatus(val level: Int, val charging: Boolean) {
    init {
        if (level !in 0..100) throw ProtocolException("invalid battery.level")
    }
}

@Serializable
data class DeviceStatusPayload(
    val battery: BatteryStatus,
    val clipboardSync: Boolean,
    val notificationSync: Boolean
) : PacketPayload {
    override val type: PacketType get() = PacketType.DEVICE_STATUS
}

// MARK: - Payload: clipboard

@Serializable
data class ClipboardSetPayload(val text: String, val sha256: String) : PacketPayload {
    init {
        if (text.toByteArray(Charsets.UTF_8).size > FrameCodec.MAX_CONTROL_FRAME_SIZE) {
            throw ProtocolException("invalid text")
        }
        ProtocolValidation.requireLowercaseHex(sha256, 64, "sha256")
    }

    /** Creates a payload with the SHA-256 of the UTF-8 text filled in. */
    constructor(text: String) : this(text, Sha256.hex(text))

    fun hasValidHash(): Boolean = sha256 == Sha256.hex(text)

    override val type: PacketType get() = PacketType.CLIPBOARD_SET
}

// MARK: - Payload: notifications

@Serializable
data class NotificationPostPayload(
    val key: String,
    val app: String,
    val title: String,
    val text: String,
    val postedAt: Long,
    val replyable: Boolean
) : PacketPayload {
    init {
        ProtocolValidation.requireByteLength(key, 1..256, "key")
        ProtocolValidation.requireByteLength(app, 1..128, "app")
        ProtocolValidation.requireByteLength(title, 0..512, "title")
        ProtocolValidation.requireByteLength(text, 0..4096, "text")
        ProtocolValidation.requireSafeInteger(postedAt, "postedAt")
    }

    override val type: PacketType get() = PacketType.NOTIFICATION_POST
}

@Serializable
data class NotificationDismissPayload(val key: String) : PacketPayload {
    init {
        ProtocolValidation.requireByteLength(key, 1..256, "key")
    }

    override val type: PacketType get() = PacketType.NOTIFICATION_DISMISS
}

@Serializable
data class NotificationReplyPayload(val key: String, val text: String) : PacketPayload {
    init {
        ProtocolValidation.requireByteLength(key, 1..256, "key")
        ProtocolValidation.requireByteLength(text, 1..4096, "text")
    }

    override val type: PacketType get() = PacketType.NOTIFICATION_REPLY
}

// MARK: - Payload: calls

@Serializable
data class CallStatePayload(
    val state: CallState,
    val number: String? = null,
    val contact: String? = null
) : PacketPayload {
    init {
        if (number != null) ProtocolValidation.requireByteLength(number, 1..32, "number")
        if (contact != null) ProtocolValidation.requireByteLength(contact, 1..128, "contact")
    }

    override val type: PacketType get() = PacketType.CALL_STATE
}

@Serializable
data class CallActionPayload(val action: CallAction) : PacketPayload {
    override val type: PacketType get() = PacketType.CALL_ACTION
}

// MARK: - Payload: files

@Serializable
data class OfferedFile(
    val fileId: String,
    val name: String,
    val size: Long,
    val sha256: String
) {
    init {
        ProtocolValidation.requireCanonicalUuid(fileId, "fileId")
        ProtocolValidation.requireByteLength(name, 1..255, "name")
        ProtocolValidation.requireSafeInteger(size, "size")
        ProtocolValidation.requireLowercaseHex(sha256, 64, "sha256")
    }
}

@Serializable(with = FileOfferPayloadSerializer::class)
data class FileOfferPayload(
    val transferId: String,
    val files: List<OfferedFile>,
    val purpose: FileTransferPurpose = FileTransferPurpose.FILE,
    val destinationPath: String? = null
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
        if (files.size !in 1..256) throw ProtocolException("invalid files")
        if (files.map { it.fileId }.toSet().size != files.size) {
            throw ProtocolException("invalid files.fileId")
        }
        if (destinationPath != null) {
            ProtocolValidation.requireByteLength(destinationPath, 1..1024, "destinationPath")
        }
    }

    override val type: PacketType get() = PacketType.FILE_OFFER
}

internal object FileOfferPayloadSerializer : KSerializer<FileOfferPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FileOfferPayload")

    override fun serialize(encoder: Encoder, value: FileOfferPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FileOfferPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("transferId", value.transferId)
                put(
                    "files",
                    jsonEncoder.json.encodeToJsonElement(
                        ListSerializer(OfferedFile.serializer()),
                        value.files
                    )
                )
                if (value.purpose != FileTransferPurpose.FILE) {
                    put("purpose", value.purpose.wire)
                }
                if (value.destinationPath != null) {
                    put("destinationPath", value.destinationPath)
                }
            }
        )
    }

    override fun deserialize(decoder: Decoder): FileOfferPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FileOfferPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("file_offer payload must be a JSON object")

        val allowed = setOf("transferId", "files", "purpose", "destinationPath")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val transferId = (obj["transferId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field transferId")
        val filesElement = obj["files"] as? JsonArray
            ?: throw ProtocolException("invalid field files")
        val files = try {
            jsonDecoder.json.decodeFromJsonElement(
                ListSerializer(OfferedFile.serializer()),
                filesElement
            )
        } catch (error: ProtocolException) {
            throw error
        } catch (error: Exception) {
            throw ProtocolException("invalid field files: ${error.message}")
        }
        val purpose = if ("purpose" in obj) {
            val wirePurpose = (obj["purpose"] as? JsonPrimitive)?.asStringOrNull()
                ?: throw ProtocolException("invalid field purpose")
            FileTransferPurpose.fromWire(wirePurpose)
                ?: throw ProtocolException("invalid field purpose")
        } else {
            FileTransferPurpose.FILE
        }
        val destinationPath = if ("destinationPath" in obj) {
            (obj["destinationPath"] as? JsonPrimitive)?.asStringOrNull()
                ?: throw ProtocolException("invalid field destinationPath")
        } else {
            null
        }
        return FileOfferPayload(
            transferId = transferId,
            files = files,
            purpose = purpose,
            destinationPath = destinationPath
        )
    }
}

@Serializable(with = AcceptedFileSerializer::class)
data class AcceptedFile(
    val fileId: String,
    val transferToken: String,
    val resumeOffset: Long? = null
) {
    init {
        ProtocolValidation.requireCanonicalUuid(fileId, "fileId")
        ProtocolValidation.requireLowercaseHex(transferToken, 32, "transferToken")
        if (resumeOffset != null) {
            ProtocolValidation.requireSafeInteger(resumeOffset, "resumeOffset")
        }
    }
}

internal object AcceptedFileSerializer : KSerializer<AcceptedFile> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.AcceptedFile")

    override fun serialize(encoder: Encoder, value: AcceptedFile) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("AcceptedFile requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("fileId", value.fileId)
                put("transferToken", value.transferToken)
                val offset = value.resumeOffset
                if (offset != null && offset > 0L) {
                    put("resumeOffset", offset)
                }
            }
        )
    }

    override fun deserialize(decoder: Decoder): AcceptedFile {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("AcceptedFile requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("accepted file must be a JSON object")

        val allowed = setOf("fileId", "transferToken", "resumeOffset")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val fileId = (obj["fileId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field fileId")
        val transferToken = (obj["transferToken"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field transferToken")
        val resumeOffset = if ("resumeOffset" in obj) {
            val parsed = (obj["resumeOffset"] as? JsonPrimitive)?.asLongOrNull()
                ?: throw ProtocolException("invalid field resumeOffset")
            ProtocolValidation.requireSafeInteger(parsed, "resumeOffset")
            parsed.takeIf { it > 0L }
        } else {
            null
        }
        return AcceptedFile(
            fileId = fileId,
            transferToken = transferToken,
            resumeOffset = resumeOffset
        )
    }
}

@Serializable
data class FileAcceptPayload(
    val transferId: String,
    val files: List<AcceptedFile>
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
        if (files.size !in 1..256) throw ProtocolException("invalid files")
        if (files.map { it.fileId }.toSet().size != files.size) {
            throw ProtocolException("invalid files.fileId")
        }
    }

    override val type: PacketType get() = PacketType.FILE_ACCEPT
}

@Serializable
data class FileRejectPayload(
    val transferId: String,
    val reason: FileRejectReason
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
    }

    override val type: PacketType get() = PacketType.FILE_REJECT
}

@Serializable
data class FileCompletePayload(
    val transferId: String,
    val fileId: String,
    val ok: Boolean,
    val sha256: String? = null,
    val error: String? = null
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
        ProtocolValidation.requireCanonicalUuid(fileId, "fileId")
        if (sha256 != null) ProtocolValidation.requireLowercaseHex(sha256, 64, "sha256")
        if (error != null) ProtocolValidation.requireByteLength(error, 1..256, "error")
        if (ok) {
            if (sha256 == null) throw ProtocolException("file_complete ok requires sha256")
        } else {
            if (error == null) throw ProtocolException("file_complete failure requires error")
        }
    }

    override val type: PacketType get() = PacketType.FILE_COMPLETE
}

@Serializable(with = FileCancelPayloadSerializer::class)
data class FileCancelPayload(
    val transferId: String,
    val reason: String? = null
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
        if (reason != null) ProtocolValidation.requireByteLength(reason, 1..256, "reason")
    }

    override val type: PacketType get() = PacketType.FILE_CANCEL
}

internal object FileCancelPayloadSerializer : KSerializer<FileCancelPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FileCancelPayload")

    override fun serialize(encoder: Encoder, value: FileCancelPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FileCancelPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("transferId", value.transferId)
                if (value.reason != null) put("reason", value.reason)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FileCancelPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FileCancelPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("file_cancel payload must be a JSON object")

        val allowed = setOf("transferId", "reason")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val transferId = (obj["transferId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field transferId")
        val reason = if ("reason" in obj) {
            (obj["reason"] as? JsonPrimitive)?.asStringOrNull()
                ?: throw ProtocolException("invalid field reason")
        } else {
            null
        }
        return FileCancelPayload(transferId = transferId, reason = reason)
    }
}

// MARK: - Payload: file search

@Serializable(with = FileSearchRequestPayloadSerializer::class)
data class FileSearchRequestPayload(
    val requestId: String,
    val query: String,
    val limit: Int? = null
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(requestId, "requestId")
        ProtocolValidation.requireByteLength(query, 1..256, "query")
        if (limit != null && limit !in 1..25) throw ProtocolException("invalid limit")
    }

    override val type: PacketType get() = PacketType.FILE_SEARCH_REQUEST
}

internal object FileSearchRequestPayloadSerializer : KSerializer<FileSearchRequestPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FileSearchRequestPayload")

    override fun serialize(encoder: Encoder, value: FileSearchRequestPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FileSearchRequestPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("requestId", value.requestId)
                put("query", value.query)
                if (value.limit != null) put("limit", value.limit)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FileSearchRequestPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FileSearchRequestPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("file_search_request payload must be a JSON object")

        val allowed = setOf("requestId", "query", "limit")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val requestId = (obj["requestId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field requestId")
        val query = (obj["query"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field query")
        val limit = if ("limit" in obj) {
            (obj["limit"] as? JsonPrimitive)?.asIntegerOrNull()
                ?: throw ProtocolException("invalid field limit")
        } else {
            null
        }
        return FileSearchRequestPayload(requestId = requestId, query = query, limit = limit)
    }
}

data class FileSearchResult(
    val resultId: String,
    val name: String,
    val folder: String,
    val size: Long,
    val modifiedAt: Long,
    val mime: String? = null
) {
    init {
        ProtocolValidation.requireCanonicalUuid(resultId, "resultId")
        ProtocolValidation.requireByteLength(name, 1..255, "name")
        ProtocolValidation.requireByteLength(folder, 1..256, "folder")
        ProtocolValidation.requireSafeInteger(size, "size")
        ProtocolValidation.requireSafeInteger(modifiedAt, "modifiedAt")
        if (mime != null) ProtocolValidation.requireByteLength(mime, 1..128, "mime")
    }
}

@Serializable(with = FileSearchResultsPayloadSerializer::class)
data class FileSearchResultsPayload(
    val requestId: String,
    val results: List<FileSearchResult>,
    val error: String? = null
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(requestId, "requestId")
        if (results.size !in 0..25) throw ProtocolException("invalid results")
        if (error != null) ProtocolValidation.requireByteLength(error, 1..256, "error")
    }

    override val type: PacketType get() = PacketType.FILE_SEARCH_RESULTS
}

internal object FileSearchResultsPayloadSerializer : KSerializer<FileSearchResultsPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FileSearchResultsPayload")

    override fun serialize(encoder: Encoder, value: FileSearchResultsPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FileSearchResultsPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("requestId", value.requestId)
                put(
                    "results",
                    buildJsonArray {
                        for (result in value.results) {
                            add(fileSearchResultToJson(result))
                        }
                    }
                )
                if (value.error != null) put("error", value.error)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FileSearchResultsPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FileSearchResultsPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("file_search_results payload must be a JSON object")

        val allowed = setOf("requestId", "results", "error")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val requestId = (obj["requestId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field requestId")
        val resultsElement = obj["results"] as? JsonArray
            ?: throw ProtocolException("invalid field results")
        val results = resultsElement.map { fileSearchResultFromJson(it) }
        val error = if ("error" in obj) {
            (obj["error"] as? JsonPrimitive)?.asStringOrNull()
                ?: throw ProtocolException("invalid field error")
        } else {
            null
        }
        return FileSearchResultsPayload(requestId = requestId, results = results, error = error)
    }
}

private fun fileSearchResultToJson(result: FileSearchResult): JsonObject = buildJsonObject {
    put("resultId", result.resultId)
    put("name", result.name)
    put("folder", result.folder)
    put("size", result.size)
    put("modifiedAt", result.modifiedAt)
    if (result.mime != null) put("mime", result.mime)
}

private fun fileSearchResultFromJson(element: JsonElement): FileSearchResult {
    val obj = element as? JsonObject
        ?: throw ProtocolException("invalid field results")

    val allowed = setOf("resultId", "name", "folder", "size", "modifiedAt", "mime")
    val extra = obj.keys.firstOrNull { it !in allowed }
    if (extra != null) throw ProtocolException("unexpected field $extra")

    val resultId = (obj["resultId"] as? JsonPrimitive)?.asStringOrNull()
        ?: throw ProtocolException("invalid field resultId")
    val name = (obj["name"] as? JsonPrimitive)?.asStringOrNull()
        ?: throw ProtocolException("invalid field name")
    val folder = (obj["folder"] as? JsonPrimitive)?.asStringOrNull()
        ?: throw ProtocolException("invalid field folder")
    val size = (obj["size"] as? JsonPrimitive)?.asLongOrNull()
        ?: throw ProtocolException("invalid field size")
    val modifiedAt = (obj["modifiedAt"] as? JsonPrimitive)?.asLongOrNull()
        ?: throw ProtocolException("invalid field modifiedAt")
    val mime = if ("mime" in obj) {
        (obj["mime"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field mime")
    } else {
        null
    }
    return FileSearchResult(
        resultId = resultId,
        name = name,
        folder = folder,
        size = size,
        modifiedAt = modifiedAt,
        mime = mime
    )
}

@Serializable(with = FileFetchRequestPayloadSerializer::class)
data class FileFetchRequestPayload(val resultId: String) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(resultId, "resultId")
    }

    override val type: PacketType get() = PacketType.FILE_FETCH_REQUEST
}

internal object FileFetchRequestPayloadSerializer : KSerializer<FileFetchRequestPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FileFetchRequestPayload")

    override fun serialize(encoder: Encoder, value: FileFetchRequestPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FileFetchRequestPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("resultId", value.resultId)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FileFetchRequestPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FileFetchRequestPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("file_fetch_request payload must be a JSON object")

        val allowed = setOf("resultId")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val resultId = (obj["resultId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field resultId")
        return FileFetchRequestPayload(resultId = resultId)
    }
}

@Serializable(with = FileFetchStatusPayloadSerializer::class)
data class FileFetchStatusPayload(val resultId: String, val status: FileFetchStatus) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(resultId, "resultId")
    }

    override val type: PacketType get() = PacketType.FILE_FETCH_STATUS
}

internal object FileFetchStatusPayloadSerializer : KSerializer<FileFetchStatusPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FileFetchStatusPayload")

    override fun serialize(encoder: Encoder, value: FileFetchStatusPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FileFetchStatusPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("resultId", value.resultId)
                put("status", value.status.wire)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FileFetchStatusPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FileFetchStatusPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("file_fetch_status payload must be a JSON object")

        val allowed = setOf("resultId", "status")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")
        val missing = allowed.firstOrNull { it !in obj.keys }
        if (missing != null) throw ProtocolException("missing field $missing")

        val resultId = (obj["resultId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field resultId")
        val wireStatus = (obj["status"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field status")
        val status = FileFetchStatus.fromWire(wireStatus)
            ?: throw ProtocolException("invalid field status")
        return FileFetchStatusPayload(resultId = resultId, status = status)
    }
}

// MARK: - Payload: file storage access

@Serializable(with = FsEntrySerializer::class)
data class FsEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val mime: String? = null,
    val childCount: Long? = null
) {
    init {
        ProtocolValidation.requireByteLength(path, 1..1024, "path")
        ProtocolValidation.requireByteLength(name, 1..255, "name")
        ProtocolValidation.requireSafeInteger(size, "size")
        ProtocolValidation.requireSafeInteger(modifiedAt, "modifiedAt")
        if (mime != null) ProtocolValidation.requireByteLength(mime, 1..128, "mime")
        if (childCount != null) ProtocolValidation.requireSafeInteger(childCount, "childCount")
    }
}

internal object FsEntrySerializer : KSerializer<FsEntry> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FsEntry")

    override fun serialize(encoder: Encoder, value: FsEntry) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FsEntry requires a JSON encoder")
        jsonEncoder.encodeJsonElement(fsEntryToJson(value))
    }

    override fun deserialize(decoder: Decoder): FsEntry {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FsEntry requires a JSON decoder")
        return fsEntryFromJson(jsonDecoder.decodeJsonElement())
    }
}

private fun fsEntryToJson(entry: FsEntry): JsonObject = buildJsonObject {
    put("path", entry.path)
    put("name", entry.name)
    put("isDirectory", entry.isDirectory)
    put("size", entry.size)
    put("modifiedAt", entry.modifiedAt)
    if (entry.mime != null) put("mime", entry.mime)
    if (entry.childCount != null) put("childCount", entry.childCount)
}

private fun fsEntryFromJson(element: JsonElement): FsEntry {
    val obj = element as? JsonObject
        ?: throw ProtocolException("invalid field entry")

    val allowed = setOf("path", "name", "isDirectory", "size", "modifiedAt", "mime", "childCount")
    val extra = obj.keys.firstOrNull { it !in allowed }
    if (extra != null) throw ProtocolException("unexpected field $extra")

    val path = (obj["path"] as? JsonPrimitive)?.asStringOrNull()
        ?: throw ProtocolException("invalid field path")
    val name = (obj["name"] as? JsonPrimitive)?.asStringOrNull()
        ?: throw ProtocolException("invalid field name")
    val isDirectory = (obj["isDirectory"] as? JsonPrimitive)?.asBooleanOrNull()
        ?: throw ProtocolException("invalid field isDirectory")
    val size = (obj["size"] as? JsonPrimitive)?.asLongOrNull()
        ?: throw ProtocolException("invalid field size")
    val modifiedAt = (obj["modifiedAt"] as? JsonPrimitive)?.asLongOrNull()
        ?: throw ProtocolException("invalid field modifiedAt")
    val mime = if ("mime" in obj) {
        (obj["mime"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field mime")
    } else {
        null
    }
    val childCount = if ("childCount" in obj) {
        (obj["childCount"] as? JsonPrimitive)?.asLongOrNull()
            ?: throw ProtocolException("invalid field childCount")
    } else {
        null
    }
    return FsEntry(
        path = path,
        name = name,
        isDirectory = isDirectory,
        size = size,
        modifiedAt = modifiedAt,
        mime = mime,
        childCount = childCount
    )
}

@Serializable(with = FsListRequestPayloadSerializer::class)
data class FsListRequestPayload(
    val requestId: String,
    val path: String? = null,
    val includeHidden: Boolean? = null
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(requestId, "requestId")
        if (path != null) ProtocolValidation.requireByteLength(path, 1..1024, "path")
    }

    override val type: PacketType get() = PacketType.FS_LIST_REQUEST
}

internal object FsListRequestPayloadSerializer : KSerializer<FsListRequestPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FsListRequestPayload")

    override fun serialize(encoder: Encoder, value: FsListRequestPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FsListRequestPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("requestId", value.requestId)
                if (value.path != null) put("path", value.path)
                if (value.includeHidden != null) put("includeHidden", value.includeHidden)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FsListRequestPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FsListRequestPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("fs_list_request payload must be a JSON object")

        val allowed = setOf("requestId", "path", "includeHidden")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val requestId = (obj["requestId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field requestId")
        val path = if ("path" in obj) {
            (obj["path"] as? JsonPrimitive)?.asStringOrNull()
                ?: throw ProtocolException("invalid field path")
        } else {
            null
        }
        val includeHidden = if ("includeHidden" in obj) {
            (obj["includeHidden"] as? JsonPrimitive)?.asBooleanOrNull()
                ?: throw ProtocolException("invalid field includeHidden")
        } else {
            null
        }
        return FsListRequestPayload(
            requestId = requestId,
            path = path,
            includeHidden = includeHidden
        )
    }
}

@Serializable(with = FsListResponsePayloadSerializer::class)
data class FsListResponsePayload(
    val requestId: String,
    val path: String,
    val entries: List<FsEntry>,
    val writable: Boolean,
    val error: String? = null
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(requestId, "requestId")
        ProtocolValidation.requireByteLength(path, 0..1024, "path")
        if (entries.size !in 0..500) throw ProtocolException("invalid entries")
        if (error != null) ProtocolValidation.requireByteLength(error, 1..256, "error")
    }

    override val type: PacketType get() = PacketType.FS_LIST_RESPONSE
}

internal object FsListResponsePayloadSerializer : KSerializer<FsListResponsePayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FsListResponsePayload")

    override fun serialize(encoder: Encoder, value: FsListResponsePayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FsListResponsePayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("requestId", value.requestId)
                put("path", value.path)
                put(
                    "entries",
                    buildJsonArray {
                        for (entry in value.entries) {
                            add(fsEntryToJson(entry))
                        }
                    }
                )
                put("writable", value.writable)
                if (value.error != null) put("error", value.error)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FsListResponsePayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FsListResponsePayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("fs_list_response payload must be a JSON object")

        val allowed = setOf("requestId", "path", "entries", "writable", "error")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val requestId = (obj["requestId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field requestId")
        val path = (obj["path"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field path")
        val entriesElement = obj["entries"] as? JsonArray
            ?: throw ProtocolException("invalid field entries")
        val entries = entriesElement.map { fsEntryFromJson(it) }
        val writable = (obj["writable"] as? JsonPrimitive)?.asBooleanOrNull()
            ?: throw ProtocolException("invalid field writable")
        val error = if ("error" in obj) {
            (obj["error"] as? JsonPrimitive)?.asStringOrNull()
                ?: throw ProtocolException("invalid field error")
        } else {
            null
        }
        return FsListResponsePayload(
            requestId = requestId,
            path = path,
            entries = entries,
            writable = writable,
            error = error
        )
    }
}

@Serializable(with = FsReadRequestPayloadSerializer::class)
data class FsReadRequestPayload(
    val requestId: String,
    val path: String,
    val transferId: String
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(requestId, "requestId")
        ProtocolValidation.requireByteLength(path, 1..1024, "path")
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
    }

    override val type: PacketType get() = PacketType.FS_READ_REQUEST
}

internal object FsReadRequestPayloadSerializer : KSerializer<FsReadRequestPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FsReadRequestPayload")

    override fun serialize(encoder: Encoder, value: FsReadRequestPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FsReadRequestPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("requestId", value.requestId)
                put("path", value.path)
                put("transferId", value.transferId)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FsReadRequestPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FsReadRequestPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("fs_read_request payload must be a JSON object")

        val allowed = setOf("requestId", "path", "transferId")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val requestId = (obj["requestId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field requestId")
        val path = (obj["path"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field path")
        val transferId = (obj["transferId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field transferId")
        return FsReadRequestPayload(
            requestId = requestId,
            path = path,
            transferId = transferId
        )
    }
}

@Serializable(with = FsMkdirRequestPayloadSerializer::class)
data class FsMkdirRequestPayload(
    val requestId: String,
    val parentPath: String,
    val name: String
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(requestId, "requestId")
        ProtocolValidation.requireByteLength(parentPath, 1..1024, "parentPath")
        ProtocolValidation.requireByteLength(name, 1..255, "name")
    }

    override val type: PacketType get() = PacketType.FS_MKDIR_REQUEST
}

internal object FsMkdirRequestPayloadSerializer : KSerializer<FsMkdirRequestPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FsMkdirRequestPayload")

    override fun serialize(encoder: Encoder, value: FsMkdirRequestPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FsMkdirRequestPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("requestId", value.requestId)
                put("parentPath", value.parentPath)
                put("name", value.name)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FsMkdirRequestPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FsMkdirRequestPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("fs_mkdir_request payload must be a JSON object")

        val allowed = setOf("requestId", "parentPath", "name")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val requestId = (obj["requestId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field requestId")
        val parentPath = (obj["parentPath"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field parentPath")
        val name = (obj["name"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field name")
        return FsMkdirRequestPayload(
            requestId = requestId,
            parentPath = parentPath,
            name = name
        )
    }
}

@Serializable(with = FsOpResponsePayloadSerializer::class)
data class FsOpResponsePayload(
    val requestId: String,
    val ok: Boolean,
    val entry: FsEntry? = null,
    val error: String? = null
) : PacketPayload {
    init {
        ProtocolValidation.requireCanonicalUuid(requestId, "requestId")
        if (error != null) ProtocolValidation.requireByteLength(error, 1..256, "error")
    }

    override val type: PacketType get() = PacketType.FS_OP_RESPONSE
}

internal object FsOpResponsePayloadSerializer : KSerializer<FsOpResponsePayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.FsOpResponsePayload")

    override fun serialize(encoder: Encoder, value: FsOpResponsePayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("FsOpResponsePayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("requestId", value.requestId)
                put("ok", value.ok)
                if (value.entry != null) put("entry", fsEntryToJson(value.entry))
                if (value.error != null) put("error", value.error)
            }
        )
    }

    override fun deserialize(decoder: Decoder): FsOpResponsePayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("FsOpResponsePayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("fs_op_response payload must be a JSON object")

        val allowed = setOf("requestId", "ok", "entry", "error")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val requestId = (obj["requestId"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field requestId")
        val ok = (obj["ok"] as? JsonPrimitive)?.asBooleanOrNull()
            ?: throw ProtocolException("invalid field ok")
        val entry = if ("entry" in obj) {
            fsEntryFromJson(obj.getValue("entry"))
        } else {
            null
        }
        val error = if ("error" in obj) {
            (obj["error"] as? JsonPrimitive)?.asStringOrNull()
                ?: throw ProtocolException("invalid field error")
        } else {
            null
        }
        return FsOpResponsePayload(
            requestId = requestId,
            ok = ok,
            entry = entry,
            error = error
        )
    }
}

// MARK: - Payload: open URL / ring device

@Serializable(with = OpenUrlPayloadSerializer::class)
data class OpenUrlPayload(
    val url: String,
    val title: String? = null
) : PacketPayload {
    init {
        if (!isValidHttpUrl(url)) throw ProtocolException("invalid url")
        if (title != null) ProtocolValidation.requireByteLength(title, 1..MAX_TITLE_BYTES, "title")
    }

    override val type: PacketType get() = PacketType.OPEN_URL

    companion object {
        const val MAX_URL_BYTES = 2048
        const val MAX_TITLE_BYTES = 256

        private val HTTP_URL_REGEX = Regex("""https?://[^\s\u0000-\u001f\u007f]+""")
        private val TRAILING_PUNCTUATION = setOf('.', ',', ']', ';', ':', '!', '?')

        fun isValidHttpUrl(value: String): Boolean {
            if (value.isEmpty() || value.toByteArray(Charsets.UTF_8).size > MAX_URL_BYTES) {
                return false
            }
            if (value.any { it.isWhitespace() || it.code in 0x00..0x1f || it.code == 0x7f }) {
                return false
            }
            val uri = try {
                URI(value)
            } catch (_: Exception) {
                return false
            }
            val scheme = uri.scheme ?: return false
            if (scheme != "http" && scheme != "https") return false
            if (!value.startsWith("$scheme://")) return false
            return !uri.host.isNullOrEmpty()
        }

        fun extractHttpUrl(text: String): String? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            val matches = HTTP_URL_REGEX.findAll(trimmed).map { it.value }.toList()
            if (matches.size != 1) return null
            var candidate = matches.single()
            while (candidate.isNotEmpty()) {
                val last = candidate.last()
                val shouldTrim = when {
                    last == ')' -> candidate.count { it == ')' } > candidate.count { it == '(' }
                    last in TRAILING_PUNCTUATION -> true
                    else -> false
                }
                if (!shouldTrim) break
                candidate = candidate.dropLast(1)
            }
            return candidate.takeIf { isValidHttpUrl(it) }
        }
    }
}

@Serializable(with = RingDevicePayloadSerializer::class)
data class RingDevicePayload(val action: RingAction) : PacketPayload {
    override val type: PacketType get() = PacketType.RING_DEVICE
}

internal object OpenUrlPayloadSerializer : KSerializer<OpenUrlPayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.OpenUrlPayload")

    override fun serialize(encoder: Encoder, value: OpenUrlPayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("OpenUrlPayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("url", value.url)
                if (value.title != null) put("title", value.title)
            }
        )
    }

    override fun deserialize(decoder: Decoder): OpenUrlPayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("OpenUrlPayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("open_url payload must be a JSON object")

        val allowed = setOf("url", "title")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val url = (obj["url"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field url")
        val title = if ("title" in obj) {
            (obj["title"] as? JsonPrimitive)?.asStringOrNull()
                ?: throw ProtocolException("invalid field title")
        } else {
            null
        }
        return OpenUrlPayload(url = url, title = title)
    }
}

internal object RingDevicePayloadSerializer : KSerializer<RingDevicePayload> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.RingDevicePayload")

    override fun serialize(encoder: Encoder, value: RingDevicePayload) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("RingDevicePayload requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("action", value.action.wire)
            }
        )
    }

    override fun deserialize(decoder: Decoder): RingDevicePayload {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("RingDevicePayload requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("ring_device payload must be a JSON object")

        val allowed = setOf("action")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val wireAction = (obj["action"] as? JsonPrimitive)?.asStringOrNull()
            ?: throw ProtocolException("invalid field action")
        val action = RingAction.fromWire(wireAction)
            ?: throw ProtocolException("invalid field action")
        return RingDevicePayload(action)
    }
}

// MARK: - Envelope

@Serializable(with = ControlEnvelopeSerializer::class)
data class ControlEnvelope(
    val v: Int,
    val id: String,
    val ts: Long,
    val payload: PacketPayload
) {
    init {
        if (v != PROTOCOL_VERSION) throw ProtocolException("unsupported protocol version $v")
        ProtocolValidation.requireCanonicalUuid(id, "id")
        ProtocolValidation.requireSafeInteger(ts, "ts")
    }

    val type: PacketType get() = payload.type

    fun toJsonElement(): JsonObject = buildJsonObject {
        put("v", v)
        put("id", id)
        put("ts", ts)
        put("type", type.wire)
        put("payload", payloadToJson(payload))
    }

    fun canonicalJsonBytes(): ByteArray = CanonicalJson.encodeToBytes(toJsonElement())

    fun canonicalJsonString(): String = CanonicalJson.encode(toJsonElement())

    companion object {
        const val PROTOCOL_VERSION = 1

        fun create(
            payload: PacketPayload,
            id: String = UUID.randomUUID().toString(),
            ts: Long = System.currentTimeMillis()
        ): ControlEnvelope = ControlEnvelope(PROTOCOL_VERSION, id, ts, payload)

        fun decode(bytes: ByteArray): ControlEnvelope =
            Json.decodeFromString(serializer(), bytes.toString(Charsets.UTF_8))

        fun decode(text: String): ControlEnvelope = Json.decodeFromString(serializer(), text)

        /**
         * Decodes an envelope. Unknown packet types return `null` (forward compatibility,
         * PROTOCOL §4); a known type with an invalid payload still throws.
         */
        fun decodeIfKnown(bytes: ByteArray): ControlEnvelope? = try {
            decode(bytes)
        } catch (_: UnknownPacketTypeException) {
            null
        }

        internal fun payloadToJson(payload: PacketPayload): JsonObject {
            @Suppress("UNCHECKED_CAST")
            val serializer = serializerFor(payload.type) as KSerializer<PacketPayload>
            return Json.encodeToJsonElement(serializer, payload).jsonObject
        }
    }
}

internal fun serializerFor(type: PacketType): KSerializer<out PacketPayload> = when (type) {
    PacketType.PING -> PingPayload.serializer()
    PacketType.PONG -> PongPayload.serializer()
    PacketType.PAIR_REQUEST -> PairRequestPayload.serializer()
    PacketType.PAIR_ACCEPT -> PairAcceptPayload.serializer()
    PacketType.PAIR_REJECT -> PairRejectPayload.serializer()
    PacketType.DEVICE_STATUS -> DeviceStatusPayload.serializer()
    PacketType.CLIPBOARD_SET -> ClipboardSetPayload.serializer()
    PacketType.NOTIFICATION_POST -> NotificationPostPayload.serializer()
    PacketType.NOTIFICATION_DISMISS -> NotificationDismissPayload.serializer()
    PacketType.NOTIFICATION_REPLY -> NotificationReplyPayload.serializer()
    PacketType.CALL_STATE -> CallStatePayload.serializer()
    PacketType.CALL_ACTION -> CallActionPayload.serializer()
    PacketType.FILE_OFFER -> FileOfferPayload.serializer()
    PacketType.FILE_ACCEPT -> FileAcceptPayload.serializer()
    PacketType.FILE_REJECT -> FileRejectPayload.serializer()
    PacketType.FILE_COMPLETE -> FileCompletePayload.serializer()
    PacketType.OPEN_URL -> OpenUrlPayload.serializer()
    PacketType.RING_DEVICE -> RingDevicePayload.serializer()
    PacketType.FILE_CANCEL -> FileCancelPayload.serializer()
    PacketType.FILE_SEARCH_REQUEST -> FileSearchRequestPayload.serializer()
    PacketType.FILE_SEARCH_RESULTS -> FileSearchResultsPayload.serializer()
    PacketType.FILE_FETCH_REQUEST -> FileFetchRequestPayload.serializer()
    PacketType.FILE_FETCH_STATUS -> FileFetchStatusPayload.serializer()
    PacketType.FS_LIST_REQUEST -> FsListRequestPayload.serializer()
    PacketType.FS_LIST_RESPONSE -> FsListResponsePayload.serializer()
    PacketType.FS_READ_REQUEST -> FsReadRequestPayload.serializer()
    PacketType.FS_MKDIR_REQUEST -> FsMkdirRequestPayload.serializer()
    PacketType.FS_OP_RESPONSE -> FsOpResponsePayload.serializer()
}

internal object ControlEnvelopeSerializer : KSerializer<ControlEnvelope> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.ControlEnvelope")

    override fun serialize(encoder: Encoder, value: ControlEnvelope) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("ControlEnvelope requires a JSON encoder")
        jsonEncoder.encodeJsonElement(value.toJsonElement())
    }

    override fun deserialize(decoder: Decoder): ControlEnvelope {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("ControlEnvelope requires a JSON decoder")
        val element = jsonDecoder.decodeJsonElement()
        val obj = element as? JsonObject
            ?: throw ProtocolException("envelope must be a JSON object")

        val allowed = setOf("v", "id", "ts", "type", "payload")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")
        val missing = allowed.firstOrNull { it !in obj.keys }
        if (missing != null) throw ProtocolException("missing field $missing")

        val version = obj["v"]?.jsonPrimitive?.intOrNull
            ?: throw ProtocolException("invalid field v")
        if (version != ControlEnvelope.PROTOCOL_VERSION) {
            throw ProtocolException("unsupported protocol version $version")
        }

        val id = obj["id"]?.jsonPrimitive?.asStringOrNull()
            ?: throw ProtocolException("invalid field id")
        ProtocolValidation.requireCanonicalUuid(id, "id")

        val ts = obj["ts"]?.jsonPrimitive?.longOrNull
            ?: throw ProtocolException("invalid field ts")
        ProtocolValidation.requireSafeInteger(ts, "ts")

        val wireType = obj["type"]?.jsonPrimitive?.asStringOrNull()
            ?: throw ProtocolException("invalid field type")
        val type = PacketType.fromWire(wireType) ?: throw UnknownPacketTypeException(wireType)

        val payloadElement = obj["payload"] as? JsonObject
            ?: throw ProtocolException("invalid field payload")

        @Suppress("UNCHECKED_CAST")
        val serializer = serializerFor(type) as KSerializer<PacketPayload>
        val payload = jsonDecoder.json.decodeFromJsonElement(serializer, payloadElement)

        return ControlEnvelope(version, id, ts, payload)
    }
}

private fun JsonPrimitive.asStringOrNull(): String? = if (isString) content else null

private fun JsonPrimitive.asIntegerOrNull(): Int? = if (isString) null else intOrNull

private fun JsonPrimitive.asLongOrNull(): Long? = if (isString) null else longOrNull

private fun JsonPrimitive.asBooleanOrNull(): Boolean? = if (isString) null else booleanOrNull
