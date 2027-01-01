package dev.airbridge.core

/**
 * The notification key used on the wire (PROTOCOL §8.3) and the way back from it to the key
 * Android uses for the same notification.
 */
object NotificationProtocolKey {
    private const val MAX_BYTES = 256

    /** A notification showing on the phone. */
    data class Active(val protocolKey: String, val statusBarKey: String, val postTime: Long)

    /**
     * The key for a notification, cut to the 256 UTF-8 bytes the payloads accept. The id is at
     * the end, so cutting can drop it, and an app's notifications with long tags can share a key.
     */
    fun of(packageName: String, tag: String?, id: Int): String =
        truncateUtf8("$packageName|${tag.orEmpty()}|$id", MAX_BYTES)

    /**
     * The Android key to cancel when the peer dismisses [protocolKey], or null when that
     * notification is no longer showing.
     *
     * The protocol key has no user in it, so the same app in a personal and a work profile can
     * have two notifications with one key. On the peer the last one mirrored replaced the other,
     * so only that one is dismissed and the other stays on the phone. [lastMirrored] is its
     * Android key; when it isn't known, after a restart, the last one posted is used.
     */
    fun statusBarKeyToDismiss(
        protocolKey: String,
        active: List<Active>,
        lastMirrored: String?
    ): String? {
        val showing = active.filter { it.protocolKey == protocolKey }
        val target = if (lastMirrored != null) {
            showing.firstOrNull { it.statusBarKey == lastMirrored }
        } else {
            showing.maxByOrNull { it.postTime }
        }
        return target?.statusBarKey
    }
}
