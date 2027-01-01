package dev.airbridge.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// MARK: - Trusted peer

/** One pinned peer, persisted as `deviceId -> certificate + metadata` (PROTOCOL §5.3). */
@Serializable
data class TrustedPeer(
    val deviceId: String,
    val certificateSha256: String,
    val name: String,
    val os: DeviceOs,
    val pairedAt: Long,
    val lastSeenAt: Long
) {
    init {
        ProtocolValidation.requireCanonicalUuid(deviceId, "deviceId")
        ProtocolValidation.requireLowercaseHex(certificateSha256, 64, "certificateSha256")
        ProtocolValidation.requireByteLength(name, 1..64, "name")
        if (pairedAt < 0 || lastSeenAt < 0) throw ProtocolException("invalid timestamps")
    }
}

// MARK: - Errors

sealed class TrustStoreException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    class CorruptedFile(val path: Path) :
        TrustStoreException("trust store file is corrupted: $path")

    class IoFailure(message: String, cause: Throwable? = null) :
        TrustStoreException("trust store I/O failure: $message", cause)
}

// MARK: - Protocol

interface TrustStore {
    fun allPeers(): List<TrustedPeer>
    fun peer(deviceId: String): TrustedPeer?
    fun save(peer: TrustedPeer)
    fun remove(deviceId: String)

    fun peerByCertificate(certificateSha256: String): TrustedPeer? =
        allPeers().firstOrNull { it.certificateSha256 == certificateSha256 }

    fun isTrusted(deviceId: String, certificateSha256: String): Boolean =
        peer(deviceId)?.certificateSha256 == certificateSha256

    fun isTrusted(certificateSha256: String): Boolean =
        peerByCertificate(certificateSha256) != null

    fun updateLastSeen(deviceId: String, at: Long) {
        val peer = peer(deviceId) ?: return
        save(peer.copy(lastSeenAt = maxOf(peer.lastSeenAt, at)))
    }
}

// MARK: - File trust store

/** JSON-backed trust store with atomic writes and owner-only (`0600`) permissions. */
class FileTrustStore(val file: Path) : TrustStore {
    @Serializable
    private data class FileContents(val version: Int, val peers: List<TrustedPeer>)

    private val lock = ReentrantLock()

    override fun allPeers(): List<TrustedPeer> = lock.withLock { loadLocked() }

    override fun peer(deviceId: String): TrustedPeer? =
        allPeers().firstOrNull { it.deviceId == deviceId }

    override fun save(peer: TrustedPeer) {
        lock.withLock {
            val peers = loadLocked().toMutableList()
            val index = peers.indexOfFirst { it.deviceId == peer.deviceId }
            if (index >= 0) peers[index] = peer else peers.add(peer)
            writeLocked(peers)
        }
    }

    override fun remove(deviceId: String) {
        lock.withLock {
            writeLocked(loadLocked().filterNot { it.deviceId == deviceId })
        }
    }

    private fun loadLocked(): List<TrustedPeer> {
        if (!Files.exists(file)) return emptyList()
        return try {
            val contents = Json.decodeFromString(
                FileContents.serializer(),
                Files.readAllBytes(file).decodeToString(throwOnInvalidSequence = true)
            )
            if (contents.version != FILE_VERSION) throw TrustStoreException.CorruptedFile(file)
            contents.peers
        } catch (error: TrustStoreException) {
            throw error
        } catch (error: Exception) {
            throw TrustStoreException.CorruptedFile(file)
        }
    }

    private fun writeLocked(peers: List<TrustedPeer>) {
        try {
            val parent = file.toAbsolutePath().parent
            if (parent != null) Files.createDirectories(parent)
            val contents = FileContents(FILE_VERSION, peers.sortedBy { it.deviceId })
            val bytes = CanonicalJson.encodeToBytes(
                Json.encodeToJsonElement(FileContents.serializer(), contents)
            )
            val temporary = Files.createTempFile(parent, ".truststore-", ".tmp")
            try {
                Files.write(temporary, bytes)
                try {
                    Files.move(
                        temporary,
                        file,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
                }
                setOwnerOnlyPermissions(file)
            } finally {
                Files.deleteIfExists(temporary)
            }
        } catch (error: Exception) {
            if (error is TrustStoreException) throw error
            throw TrustStoreException.IoFailure(error.message ?: "unknown", error)
        }
    }

    companion object {
        const val FILE_NAME = "truststore.json"
        private const val FILE_VERSION = 1

        fun inDirectory(directory: Path): FileTrustStore =
            FileTrustStore(directory.resolve(FILE_NAME))
    }
}

// MARK: - In-memory trust store

/** Thread-safe in-memory store used by tests and transient sessions. */
class InMemoryTrustStore(initialPeers: List<TrustedPeer> = emptyList()) : TrustStore {
    private val lock = ReentrantLock()
    private val peers = LinkedHashMap<String, TrustedPeer>()

    init {
        for (peer in initialPeers) peers[peer.deviceId] = peer
    }

    override fun allPeers(): List<TrustedPeer> = lock.withLock {
        peers.values.sortedBy { it.deviceId }
    }

    override fun peer(deviceId: String): TrustedPeer? = lock.withLock { peers[deviceId] }

    override fun save(peer: TrustedPeer) {
        lock.withLock { peers[peer.deviceId] = peer }
    }

    override fun remove(deviceId: String) {
        lock.withLock { peers.remove(deviceId) }
    }
}
