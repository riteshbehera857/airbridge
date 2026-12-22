package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NotificationProtocolKeyTest {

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
            NotificationProtocolKey.statusBarKeyToDismiss("com.example.mail|tag-42|42", showing)
        )
        assertEquals(
            "0|com.example.weather|1|null|10123",
            NotificationProtocolKey.statusBarKeyToDismiss("com.example.weather||1", showing)
        )
    }

    @Test
    fun `tag containing the separator still resolves`() {
        val showing = listOf(active("com.example.chat", "room|7", 3), active("com.example.chat", "room", 3))

        assertEquals(
            "0|com.example.chat|3|room|7|10123",
            NotificationProtocolKey.statusBarKeyToDismiss("com.example.chat|room|7|3", showing)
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
            NotificationProtocolKey.statusBarKeyToDismiss(key, showing)
        )
    }

    @Test
    fun `notification that is no longer showing resolves to nothing`() {
        val showing = listOf(active("com.example.mail", "tag-42", 42))

        assertNull(NotificationProtocolKey.statusBarKeyToDismiss("com.example.mail|tag-42|43", showing))
        assertNull(NotificationProtocolKey.statusBarKeyToDismiss("com.example.mail|tag-42|42", emptyList()))
    }

    @Test
    fun `key shared by two profiles resolves to the last one posted`() {
        val personal = active("com.example.mail", null, 1, user = 0, postTime = 1_000)
        val work = active("com.example.mail", null, 1, user = 10, postTime = 2_000)

        assertEquals(personal.protocolKey, work.protocolKey)
        for (showing in listOf(listOf(personal, work), listOf(work, personal))) {
            assertEquals(
                work.statusBarKey,
                NotificationProtocolKey.statusBarKeyToDismiss(work.protocolKey, showing)
            )
        }
    }
}
