package dev.airbridge.core

/**
 * Bounded, time-limited set of clipboard hashes used to suppress echo loops
 * (PROTOCOL §8.1). The clock is injectable so the TTL window is deterministic in tests.
 *
 * The default TTL is 120 seconds, the retention the protocol requires.
 */
class ClipboardEchoGuard(
    val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    capacity: Int = DEFAULT_CAPACITY,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    val capacity: Int = capacity.coerceAtLeast(1)

    private data class Entry(val hash: String, val recordedAt: Long)

    private val lock = Any()
    private val entries = ArrayList<Entry>()

    val count: Int
        get() = synchronized(lock) {
            pruneLocked(clock())
            entries.size
        }

    /** Records clipboard text that was just written locally or remotely. */
    fun record(text: String): String {
        val hash = Sha256.hex(text)
        recordHash(hash)
        return hash
    }

    fun recordHash(hash: String) {
        synchronized(lock) {
            val now = clock()
            pruneLocked(now)
            entries.removeAll { it.hash == hash }
            entries.add(Entry(hash, now))
            if (entries.size > capacity) {
                entries.subList(0, entries.size - capacity).clear()
            }
        }
    }

    /** True when this text was written by the peer within the TTL window and must not be re-sent. */
    fun shouldSuppress(text: String): Boolean = shouldSuppressHash(Sha256.hex(text))

    fun shouldSuppressHash(hash: String): Boolean = synchronized(lock) {
        pruneLocked(clock())
        entries.any { it.hash == hash }
    }

    fun contains(hash: String): Boolean = shouldSuppressHash(hash)

    fun prune() {
        synchronized(lock) { pruneLocked(clock()) }
    }

    fun reset() {
        synchronized(lock) { entries.clear() }
    }

    private fun pruneLocked(now: Long) {
        val cutoff = now - ttlMillis
        entries.removeAll { it.recordedAt <= cutoff }
    }

    companion object {
        const val DEFAULT_TTL_MILLIS: Long = 120_000
        const val DEFAULT_CAPACITY: Int = 64
    }
}
