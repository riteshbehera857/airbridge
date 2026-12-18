package dev.airbridge.app.transport

import dev.airbridge.core.ControlEnvelope
import dev.airbridge.core.TrustedPeer

/**
 * One off-LAN continuity link carrying E2EE [ControlEnvelope]s (PROTOCOL §15/§16).
 *
 * Implementations run the E2EE handshake themselves and deliver decoded envelopes
 * through their callbacks. [send] must preserve AEAD counter order.
 */
interface ContinuityTransport {
    /** True once the E2EE handshake completed and records can be exchanged. */
    val isConnected: Boolean

    /** The pinned peer of the established session, if any. */
    val activePeer: TrustedPeer?

    fun start()

    fun stop()

    /** Seals one control envelope and writes it to the link. Throws when not connected. */
    suspend fun send(envelope: ControlEnvelope)
}
