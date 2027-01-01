package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NotificationProtocolKeyTest {

    /** 3 UTF-8 bytes per character, so a key with it is under 256 characters but over 256 bytes. */
    private val longNonAsciiTag = "\u754C".repeat(100)

    private fun active(
        packageName: String,
        tag: String?,
        id: Int,
        user: Int = 0,
        postTime: Long = 1_000
    ) = NotificationProtocolKey.Active(
        protocolKey = NotificationProtocolKey.of(packageName, tag, id),
        // Same layout as StatusBarNotification.getKey(): user|package|id|tag|uid.
        statusBarKey = "$user|$packageName|$id|$tag|${user * 100_000 + 10_123}",
        postTime = postTime
    )

    @Test
    fun `key is package, tag and id`() {
        assertEquals("com.example.mail|tag-42|42", NotificationProtocolKey.of("com.example.mail", "tag-42", 42))
        assertEquals("com.example.mail||-7", NotificationProtocolKey.of("com.example.mail", null, -7))
        assertEquals("com.example.mail||-7", NotificationProtocolKey.of("com.example.mail", "", -7))
    }

    @Test
    fun `dismissal resolves to the Android key, not the protocol key`() {
        val showing = listOf(
            active("com.example.mail", "tag-42", 42),
            active("com.example.mail", "tag-43", 42),
            active("com.example.weather", null, 1)
        )

        assertEquals(
            "0|com.example.mail|42|tag-42|10123",
            NotificationProtocolKey.statusBarKeyToDismiss("com.example.mail|tag-42|42", showing, null)
        )
        assertEquals(
            "0|com.example.weather|1|null|10123",
            NotificationProtocolKey.statusBarKeyToDismiss("com.example.weather||1", showing, null)
        )
    }

    @Test
    fun `tag containing the separator still resolves`() {
        val showing = listOf(active("com.example.chat", "room|7", 3), active("com.example.chat", "room", 3))

        assertEquals(
            "0|com.example.chat|3|room|7|10123",
            NotificationProtocolKey.statusBarKeyToDismiss("com.example.chat|room|7|3", showing, null)
        )
    }

    @Test
    fun `key cut at the protocol limit still resolves`() {
        val longTag = "t".repeat(400)
        val showing = listOf(active("com.example.chat", longTag, 3))
        val key = NotificationProtocolKey.of("com.example.chat", longTag, 3)

        assertEquals(256, key.length)
        assertEquals(
            showing.single().statusBarKey,
            NotificationProtocolKey.statusBarKeyToDismiss(key, showing, null)
        )
    }

    @Test
    fun `notification with a long non-ASCII tag can be posted`() {
        val key = NotificationProtocolKey.of("com.example.chat", longNonAsciiTag, 3)

        assertEquals(key, NotificationPostPayload(key, "Chat", "", "", 0, false).key)
    }

    @Test
    fun `notification with a long non-ASCII tag can be dismissed`() {
        val key = NotificationProtocolKey.of("com.example.chat", longNonAsciiTag, 3)

        assertEquals(key, NotificationDismissPayload(key).key)
    }

    @Test
    fun `cutting a key does not split a character`() {
        // 4 UTF-8 bytes and a surrogate pair each. 59 end at byte 253, so a 60th would not fit.
        val emoji = "\uD83D\uDE00"

        assertEquals(
            "com.example.chat|" + emoji.repeat(59),
            NotificationProtocolKey.of("com.example.chat", emoji.repeat(100), 3)
        )
    }

    @Test
    fun `key of exactly 256 bytes is not cut`() {
        val tag = "\u754C".repeat(79)
        val key = NotificationProtocolKey.of("com.example.chat", tag, 3)

        assertEquals("com.example.chat|$tag|3", key)
        assertEquals(256, key.toByteArray().size)
    }

    @Test
    fun `notification that is no longer showing resolves to nothing`() {
        val showing = listOf(active("com.example.mail", "tag-42", 42))

        assertNull(NotificationProtocolKey.statusBarKeyToDismiss("com.example.mail|tag-42|43", showing, null))
        assertNull(NotificationProtocolKey.statusBarKeyToDismiss("com.example.mail|tag-42|42", emptyList(), null))
    }

    @Test
    fun `key shared by two profiles resolves to the one mirrored last`() {
        val personal = active("com.example.mail", null, 1, user = 0)
        val work = active("com.example.mail", null, 1, user = 10)
        val key = personal.protocolKey

        assertEquals(key, work.protocolKey)
        // Posted in the same millisecond, so only lastMirrored can tell them apart.
        for (showing in listOf(listOf(personal, work), listOf(work, personal))) {
            for (last in showing) {
                assertEquals(
                    last.statusBarKey,
                    NotificationProtocolKey.statusBarKeyToDismiss(key, showing, last.statusBarKey)
                )
            }
        }
    }

    @Test
    fun `other profile is left alone once the mirrored notification is gone`() {
        val personal = active("com.example.mail", null, 1, user = 0)
        val work = active("com.example.mail", null, 1, user = 10)

        assertNull(
            NotificationProtocolKey.statusBarKeyToDismiss(
                work.protocolKey,
                listOf(personal),
                work.statusBarKey
            )
        )
    }

    @Test
    fun `key shared by two profiles falls back to the last one posted`() {
        val personal = active("com.example.mail", null, 1, user = 0, postTime = 1_000)
        val work = active("com.example.mail", null, 1, user = 10, postTime = 2_000)

        for (showing in listOf(listOf(personal, work), listOf(work, personal))) {
            assertEquals(
                work.statusBarKey,
                NotificationProtocolKey.statusBarKeyToDismiss(work.protocolKey, showing, null)
            )
        }
    }
}
