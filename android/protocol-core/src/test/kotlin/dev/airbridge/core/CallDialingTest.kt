package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CallDialingTest {
    @Test
    fun `decide checks number, switch, permission, busy in order`() {
        assertEquals(CallDialStatus.INVALID_NUMBER, CallDialing.decide("*67", false, false, true))
        assertEquals(CallDialStatus.DISABLED, CallDialing.decide("+15550199", false, false, true))
        assertEquals(CallDialStatus.NO_PERMISSION, CallDialing.decide("+15550199", true, false, true))
        assertEquals(CallDialStatus.BUSY, CallDialing.decide("+15550199", true, true, true))
        assertEquals(CallDialStatus.DIALING, CallDialing.decide("+15550199", true, true, false))
    }

    private val now = 1_797_465_600_000L
    private fun row(id: Long, minutesAgo: Long, type: Int = MissedCallSelection.MISSED_TYPE,
                    number: String? = "+15550$id", name: String? = null,
                    presentation: Int = MissedCallSelection.PRESENTATION_ALLOWED) =
        CallLogRow(id, number, name, now - minutesAgo * 60_000, type, presentation)

    @Test
    fun `select keeps missed calls inside the window, newest ten, oldest first`() {
        val rows = (1L..15L).map { row(it, minutesAgo = 100 - it) } +
            row(99, minutesAgo = 25 * 60) +                 // older than 24 h
            row(50, minutesAgo = 1, type = 2) +             // outgoing
            row(51, minutesAgo = 1, type = 5)               // rejected
        val selected = MissedCallSelection.select(rows, since = 0, now = now)
        assertEquals((6L..15L).map { it.toString() }, selected.map { it.id })
        assertEquals(selected.sortedBy { it.at }, selected)
    }

    @Test
    fun `select honours since and already sent ids`() {
        val rows = listOf(row(1, 30), row(2, 20), row(3, 10))
        val since = now - 25 * 60_000
        assertEquals(listOf("2", "3"), MissedCallSelection.select(rows, since, now).map { it.id })
        assertEquals(listOf("3"), MissedCallSelection.select(rows, since, now, setOf("2")).map { it.id })
    }

    @Test
    fun `select drops hidden numbers and blank names and truncates`() {
        val longName = "é".repeat(100)   // 200 bytes
        val rows = listOf(
            row(1, 5, presentation = 2, name = "  "),
            row(2, 4, number = " ", name = longName),
            row(3, 3, number = "+1".padEnd(40, '5'))
        )
        val selected = MissedCallSelection.select(rows, since = 0, now = now)
        assertNull(selected[0].number)
        assertNull(selected[0].contact)
        assertNull(selected[1].number)
        assertEquals(128, selected[1].contact!!.toByteArray(Charsets.UTF_8).size)
        assertEquals(32, selected[2].number!!.toByteArray(Charsets.UTF_8).size)
    }
}
