package dev.airbridge.core

/**
 * The notification key used on the wire (PROTOCOL §8.3) and the way back from it to the key
 * Android uses for the same notification.
 */
object NotificationProtocolKey {
    private const val MAX_LENGTH = 256

    /** A notification showing on the phone. */
    data class Active(val protocolKey: String, val statusBarKey: String, val postTime: Long)

    fun of(packageName: String, tag: String?, id: Int): String =
        "$packageName|${tag.orEmpty()}|$id".take(MAX_LENGTH)

    /**
     * The Android key to cancel when the peer dismisses [protocolKey], or null when no such
     * notification is showing.
     *
     * The protocol key has no user in it, so the same app in a personal and a work profile can
     * have two notifications with one key. On the peer the last one posted replaced the other, so
     * only that one is dismissed and the other stays on the phone.
     */
    fun statusBarKeyToDismiss(protocolKey: String, active: List<Active>): String? =
        active.filter { it.protocolKey == protocolKey }.maxByOrNull { it.postTime }?.statusBarKey
}
