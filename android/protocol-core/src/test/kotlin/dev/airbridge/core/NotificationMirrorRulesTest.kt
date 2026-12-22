package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NotificationMirrorRulesTest {
    private fun mirrors(
        isOngoing: Boolean = false,
        isCall: Boolean = false,
        hasActiveProgress: Boolean = false
    ) = NotificationMirrorRules.shouldMirror(isOngoing, isCall, hasActiveProgress)

    @Test
    fun `only ongoing and in-progress notifications are skipped, and never calls`() {
        assertTrue(mirrors())
        assertFalse(mirrors(isOngoing = true))
        assertFalse(mirrors(hasActiveProgress = true))
        assertTrue(mirrors(isOngoing = true, isCall = true))
        assertTrue(mirrors(isOngoing = true, isCall = true, hasActiveProgress = true))
    }

    @Test
    fun `progress is active until the bar is full`() {
        assertTrue(NotificationMirrorRules.hasActiveProgress(progress = 0, max = 100, indeterminate = false))
        assertTrue(NotificationMirrorRules.hasActiveProgress(progress = 99, max = 100, indeterminate = false))
        assertTrue(NotificationMirrorRules.hasActiveProgress(progress = 0, max = 0, indeterminate = true))
        assertFalse(NotificationMirrorRules.hasActiveProgress(progress = 100, max = 100, indeterminate = false))
        assertFalse(NotificationMirrorRules.hasActiveProgress(progress = 0, max = 0, indeterminate = false))
    }
}
