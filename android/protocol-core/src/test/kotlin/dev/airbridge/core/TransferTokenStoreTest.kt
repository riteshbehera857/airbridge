package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class TransferTokenStoreTest {
    private val clock = ManualClock()
    private val store = TransferTokenStore { clock.now }
    private val transfer = UUID.randomUUID().toString()
    private val fileA = UUID.randomUUID().toString()
    private val fileB = UUID.randomUUID().toString()

    @Test
    fun `a token nobody uses expires 60 seconds after it is issued`() {
        val token = store.issue(transfer, fileA)
        clock.advance(60_000)
        assertFalse(store.consume(transfer, fileA, token.token))
    }

    @Test
    fun `activity keeps the transfer's other tokens valid, until it stops for 60 seconds`() {
        val tokenA = store.issue(transfer, fileA)
        val tokenB = store.issue(transfer, fileB)

        clock.advance(50_000)
        store.markActive(transfer.uppercase())
        clock.advance(50_000)
        assertTrue(store.consume(transfer, fileA, tokenA.token))
        assertFalse(store.consume(transfer, fileA, tokenA.token))

        // Using token A was activity too, so token B has 60 seconds from here.
        clock.advance(60_000)
        assertFalse(store.consume(transfer, fileB, tokenB.token))
    }

    @Test
    fun `activity on one transfer does not extend another's tokens`() {
        val other = UUID.randomUUID().toString()
        store.issue(transfer, fileA)
        val otherToken = store.issue(other, fileB)

        clock.advance(50_000)
        store.markActive(transfer)
        clock.advance(10_000)
        assertFalse(store.consume(other, fileB, otherToken.token))
    }

    @Test
    fun `a wrong token is refused without using up the real one`() {
        val token = store.issue(transfer, fileA)
        assertFalse(store.consume(transfer, fileA, "0".repeat(32)))
        assertTrue(store.consume(transfer, fileA, token.token))
    }
}
