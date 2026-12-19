package dev.airbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

// MARK: - Defaults

object AirBridgeDefaults {
    /** The stable TCP port devices try to bind for LAN connections (PROTOCOL §16.1). */
    const val DEFAULT_PORT: Int = 47821
}

// MARK: - Errors

sealed class LanEndpointHintException(message: String) : Exception(message) {
    class Empty : LanEndpointHintException("LAN endpoint hint is empty")

    class InvalidMagic(val value: Byte) : LanEndpointHintException(
        "LAN endpoint hint magic is 0x${(value.toInt() and 0xff).toString(16)}, expected 0x4c"
    )

    class MalformedPayload :
        LanEndpointHintException("LAN endpoint hint payload is not valid JSON")

    class TooManyHosts(val count: Int) : LanEndpointHintException(
        "LAN endpoint hint has $count hosts; at most ${LanEndpointHint.MAX_HOSTS} are allowed"
    )

    class InvalidHost(val host: String) :
        LanEndpointHintException("LAN endpoint hint host $host is not a private IPv4 address")

    class InvalidPort(val port: Int) :
        LanEndpointHintException("LAN endpoint hint port $port is outside 1...65535")
}

// MARK: - Hint

/**
 * Encrypted LAN reachability hint carried as E2EE plaintext (PROTOCOL §16.1).
 *
 * ```
 * [0x4C][UTF-8 JSON {"hosts":["192.168.1.7"],"port":47821}]
 * ```
 *
 * `hosts` lists up to eight private RFC 1918 IPv4 addresses the sender is
 * reachable on; `port` is the sender's LAN listener port (1...65535). The hint
 * is advisory: a receiver still verifies the address and probes the endpoint.
 */
class LanEndpointHint(hosts: List<String>, port: Int) {
    val hosts: List<String> = hosts.toList()
    val port: Int = port

    init {
        if (this.port !in 1..65535) throw LanEndpointHintException.InvalidPort(this.port)
        if (this.hosts.size > MAX_HOSTS) {
            throw LanEndpointHintException.TooManyHosts(this.hosts.size)
        }
        for (host in this.hosts) {
            if (!LanAddressMatcher.isPrivateIPv4(host)) {
                throw LanEndpointHintException.InvalidHost(host)
            }
        }
    }

    /**
     * `[0x4C]` followed by compact UTF-8 JSON with the fixed key order
     * `hosts`, `port`. The encoding is byte-for-byte identical on macOS.
     */
    fun encode(): ByteArray {
        val hostsJson = hosts.joinToString(",") { "\"$it\"" }
        val json = "{\"hosts\":[$hostsJson],\"port\":$port}"
        return byteArrayOf(MAGIC) + json.toByteArray(Charsets.UTF_8)
    }

    override fun equals(other: Any?): Boolean =
        other is LanEndpointHint && hosts == other.hosts && port == other.port

    override fun hashCode(): Int = 31 * hosts.hashCode() + port

    override fun toString(): String = "LanEndpointHint(hosts=$hosts, port=$port)"

    companion object {
        const val MAGIC: Byte = 0x4C
        const val MAX_HOSTS = 8

        fun decode(bytes: ByteArray): LanEndpointHint {
            if (bytes.isEmpty()) throw LanEndpointHintException.Empty()
            if (bytes[0] != MAGIC) throw LanEndpointHintException.InvalidMagic(bytes[0])

            val body = bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)
            val element = try {
                Json.parseToJsonElement(body)
            } catch (_: Exception) {
                throw LanEndpointHintException.MalformedPayload()
            }
            val obj = element as? JsonObject
                ?: throw LanEndpointHintException.MalformedPayload()
            val hostsArray = obj["hosts"] as? JsonArray
                ?: throw LanEndpointHintException.MalformedPayload()
            val hosts = hostsArray.map { item ->
                val primitive = item as? JsonPrimitive
                if (primitive == null || !primitive.isString) {
                    throw LanEndpointHintException.MalformedPayload()
                }
                primitive.content
            }
            val portPrimitive = obj["port"] as? JsonPrimitive
            if (portPrimitive == null || portPrimitive.isString) {
                throw LanEndpointHintException.MalformedPayload()
            }
            val port = portPrimitive.intOrNull
                ?: throw LanEndpointHintException.MalformedPayload()
            if (port !in 1..65535) throw LanEndpointHintException.InvalidPort(port)
            return LanEndpointHint(hosts, port)
        }
    }
}

// MARK: - Address matching

object LanAddressMatcher {
    /**
     * True for a canonical dotted-quad IPv4 address in RFC 1918 space:
     * 10.0.0.0/8, 172.16.0.0/12 or 192.168.0.0/16. Loopback, link-local,
     * public addresses and IPv6 are all rejected.
     */
    fun isPrivateIPv4(value: String): Boolean {
        val octets = parseIPv4(value) ?: return false
        return when (octets[0]) {
            10 -> true
            172 -> octets[1] in 16..31
            192 -> octets[1] == 168
            else -> false
        }
    }

    /** True when both addresses are valid IPv4 addresses in the same /24. */
    fun sharesSlash24(a: String, b: String): Boolean {
        val left = parseIPv4(a) ?: return false
        val right = parseIPv4(b) ?: return false
        return left[0] == right[0] && left[1] == right[1] && left[2] == right[2]
    }

    /**
     * Orders the peer's advertised hosts for probing.
     *
     * Returns `[]` when the local machine has no private IPv4 address: without
     * one no LAN path can exist, so no probe should be attempted. Otherwise
     * remote hosts sharing a /24 with a local address come first (they are the
     * most likely to be directly reachable), followed by the remaining private
     * remote hosts, deduplicated in their original order.
     */
    fun prioritizeCandidates(
        remoteHosts: List<String>,
        localHosts: List<String>
    ): List<String> {
        val localSubnets = localHosts
            .filter(::isPrivateIPv4)
            .mapNotNull { parseIPv4(it)?.take(3) }
            .toSet()
        if (localSubnets.isEmpty()) return emptyList()

        val remote = remoteHosts.filter(::isPrivateIPv4).distinct()
        val (sameSubnet, rest) = remote.partition { host ->
            parseIPv4(host)?.take(3) in localSubnets
        }
        return sameSubnet + rest
    }

    /** Strict dotted-quad parser. Rejects IPv6, shorthand forms and leading zeros. */
    internal fun parseIPv4(value: String): IntArray? {
        val parts = value.split(".")
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val number = part.toIntOrNull() ?: return null
            if (number !in 0..255) return null
            octets[index] = number
        }
        return octets
    }
}
