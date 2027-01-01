package dev.airbridge.app.storage

import android.content.Context
import android.os.CancellationSignal
import dev.airbridge.app.ServiceCommand
import dev.airbridge.core.FilenameSanitizer
import dev.airbridge.core.FsEntry
import dev.airbridge.core.FsListRequestPayload
import dev.airbridge.core.FsListResponsePayload
import dev.airbridge.core.FsMkdirRequestPayload
import dev.airbridge.core.FsOpResponsePayload
import dev.airbridge.core.FsReadRequestPayload
import dev.airbridge.core.Sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe bridge shared by [dev.airbridge.app.service.AirBridgeService] and
 * [AirBridgeDocumentsProvider]. Coordinates request/response deferreds, caches fetched files
 * on disk (LRU ~200 MiB), and caches recent directory listings in memory (60s TTL).
 */
class MacStorageBridge(
    appContext: Context,
    private val submitCommand: (ServiceCommand) -> Unit
) {
    val cacheDir: File = File(appContext.cacheDir, "mac-storage").apply { mkdirs() }

    private val listWaiters = ConcurrentHashMap<String, CompletableDeferred<FsListResponsePayload>>()
    private val opWaiters = ConcurrentHashMap<String, CompletableDeferred<FsOpResponsePayload>>()
    private val fetchWaitersByTransferId = ConcurrentHashMap<String, FetchWaiter>()
    private val transferIdByRequestId = ConcurrentHashMap<String, String>()

    private val cacheLock = Any()
    private val entriesByPath = HashMap<String, CachedEntry>()
    private val listingsByPath = HashMap<String, CachedListing>()

    data class FetchWaiter(
        val requestId: String,
        val path: String,
        val expectedSize: Long?,
        val expectedModifiedAt: Long?,
        val deferred: CompletableDeferred<File>
    )

    private data class CachedEntry(
        val entry: FsEntry,
        val writable: Boolean,
        val cachedAt: Long
    )

    private data class CachedListing(
        val response: FsListResponsePayload,
        val cachedAt: Long
    )

    // MARK: Responses from AirBridgeService

    fun onListResponse(payload: FsListResponsePayload) {
        if (payload.error == null) {
            val now = System.currentTimeMillis()
            synchronized(cacheLock) {
                listingsByPath[payload.path] = CachedListing(payload, now)
                for (entry in payload.entries) {
                    entriesByPath[entry.path] = CachedEntry(entry, payload.writable, now)
                }
            }
        }
        listWaiters.remove(payload.requestId)?.complete(payload)
    }

    fun onOpResponse(payload: FsOpResponsePayload) {
        val created = payload.entry
        if (payload.ok && created != null) {
            val now = System.currentTimeMillis()
            synchronized(cacheLock) {
                entriesByPath[created.path] = CachedEntry(created, writable = true, cachedAt = now)
                val parentPath = parentOf(created.path)
                listingsByPath.remove(parentPath)
            }
        }
        opWaiters.remove(payload.requestId)?.complete(payload)
        if (!payload.ok) {
            val transferId = transferIdByRequestId.remove(payload.requestId)
            if (transferId != null) {
                fetchWaitersByTransferId.remove(transferId)?.deferred?.completeExceptionally(
                    IOException(payload.error ?: "Mac declined file read")
                )
            }
        }
    }

    // MARK: In-memory metadata cache (60s TTL)

    fun cachedEntry(path: String): FsEntry? {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val cached = entriesByPath[path] ?: return null
            if (now - cached.cachedAt > METADATA_TTL_MILLIS) {
                entriesByPath.remove(path)
                return null
            }
            return cached.entry
        }
    }

    fun cachedIsWritable(path: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val cached = entriesByPath[path]
            if (cached != null && now - cached.cachedAt <= METADATA_TTL_MILLIS) {
                return cached.writable
            }
            val parent = listingsByPath[parentOf(path)]
            if (parent != null && now - parent.cachedAt <= METADATA_TTL_MILLIS) {
                return parent.response.writable
            }
            return false
        }
    }

    fun cachedListing(path: String?): FsListResponsePayload? {
        val key = path.orEmpty()
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val cached = listingsByPath[key] ?: return null
            if (now - cached.cachedAt > METADATA_TTL_MILLIS) {
                listingsByPath.remove(key)
                return null
            }
            return cached.response
        }
    }

    fun invalidateDirectory(path: String?) {
        val key = path.orEmpty()
        synchronized(cacheLock) {
            listingsByPath.remove(key)
        }
    }

    fun clearMemoryCache() {
        synchronized(cacheLock) {
            entriesByPath.clear()
            listingsByPath.clear()
        }
    }

    // MARK: Directory operations

    suspend fun listDirectory(
        path: String?,
        includeHidden: Boolean = false,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS
    ): FsListResponsePayload {
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<FsListResponsePayload>()
        listWaiters[requestId] = deferred
        try {
            submitCommand(
                ServiceCommand.Send(
                    FsListRequestPayload(
                        requestId = requestId,
                        path = path?.takeIf { it.isNotEmpty() },
                        includeHidden = if (includeHidden) true else null
                    )
                )
            )
            return withTimeoutOrNull(timeoutMillis) { deferred.await() }
                ?: throw IOException("Timed out waiting for Mac directory listing")
        } finally {
            listWaiters.remove(requestId, deferred)
        }
    }

    fun listDirectoryBlocking(
        path: String?,
        includeHidden: Boolean = false,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS
    ): FsListResponsePayload = runBlocking {
        listDirectory(path, includeHidden, timeoutMillis)
    }

    fun getEntryBlocking(
        path: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS
    ): FsEntry? {
        cachedEntry(path)?.let { return it }
        val parentPath = parentOf(path).ifEmpty { null }
        val response = runCatching {
            listDirectoryBlocking(parentPath, timeoutMillis = timeoutMillis)
        }.getOrNull() ?: return null
        return response.entries.firstOrNull { it.path == path }
    }

    suspend fun createDirectory(
        parentPath: String,
        name: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS
    ): FsOpResponsePayload {
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<FsOpResponsePayload>()
        opWaiters[requestId] = deferred
        try {
            submitCommand(
                ServiceCommand.Send(
                    FsMkdirRequestPayload(
                        requestId = requestId,
                        parentPath = parentPath,
                        name = name
                    )
                )
            )
            return withTimeoutOrNull(timeoutMillis) { deferred.await() }
                ?: throw IOException("Timed out creating folder on Mac")
        } finally {
            opWaiters.remove(requestId, deferred)
        }
    }

    fun createDirectoryBlocking(
        parentPath: String,
        name: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS
    ): FsOpResponsePayload = runBlocking {
        createDirectory(parentPath, name, timeoutMillis)
    }

    // MARK: File fetch waiters & disk cache

    fun registerFetchWaiter(
        transferId: String,
        requestId: String,
        path: String,
        expectedSize: Long? = null,
        expectedModifiedAt: Long? = null
    ): FetchWaiter {
        val waiter = FetchWaiter(
            requestId = requestId,
            path = path,
            expectedSize = expectedSize,
            expectedModifiedAt = expectedModifiedAt,
            deferred = CompletableDeferred()
        )
        fetchWaitersByTransferId[transferId] = waiter
        transferIdByRequestId[requestId] = transferId
        return waiter
    }

    fun hasFetchWaiter(transferId: String): Boolean =
        fetchWaitersByTransferId.containsKey(transferId)

    fun fetchWaiter(transferId: String): FetchWaiter? =
        fetchWaitersByTransferId[transferId]

    fun completeFetchWaiter(transferId: String, file: File) {
        val waiter = fetchWaitersByTransferId.remove(transferId) ?: return
        transferIdByRequestId.remove(waiter.requestId, transferId)
        waiter.deferred.complete(file)
    }

    fun failFetchWaiter(transferId: String, error: Throwable) {
        val waiter = fetchWaitersByTransferId.remove(transferId) ?: return
        transferIdByRequestId.remove(waiter.requestId, transferId)
        waiter.deferred.completeExceptionally(error)
    }

    fun unregisterFetchWaiter(transferId: String) {
        val waiter = fetchWaitersByTransferId.remove(transferId) ?: return
        transferIdByRequestId.remove(waiter.requestId, transferId)
    }

    fun findCachedFile(
        path: String,
        expectedSize: Long?,
        expectedModifiedAt: Long?
    ): File? {
        val dataFile = cacheFileFor(path)
        val metaFile = metaFileFor(path)
        if (!dataFile.isFile || !metaFile.isFile) return null
        val meta = readMeta(metaFile) ?: return null
        if (expectedSize != null && (meta.first != expectedSize || dataFile.length() != expectedSize)) {
            return null
        }
        if (expectedModifiedAt != null && meta.second != expectedModifiedAt) {
            return null
        }
        if (expectedSize == null && meta.first != dataFile.length()) {
            return null
        }
        runCatching { dataFile.setLastModified(System.currentTimeMillis()) }
        return dataFile
    }

    fun storeInCache(
        path: String,
        size: Long?,
        modifiedAt: Long?,
        source: File
    ): File {
        cacheDir.mkdirs()
        val target = cacheFileFor(path)
        val meta = metaFileFor(path)
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            source.copyTo(target, overwrite = true)
            runCatching { source.delete() }
        }
        val actualSize = size ?: target.length()
        val stamp = modifiedAt ?: 0L
        runCatching { meta.writeText("$actualSize\n$stamp") }
        runCatching { target.setLastModified(System.currentTimeMillis()) }
        pruneDiskCache()
        return target
    }

    fun fetchFileToCacheBlocking(
        path: String,
        expectedSize: Long? = null,
        expectedModifiedAt: Long? = null,
        cancellationSignal: CancellationSignal? = null,
        timeoutMillis: Long = DEFAULT_FETCH_TIMEOUT_MILLIS
    ): File {
        cancellationSignal?.throwIfCanceled()
        val cachedEntry = cachedEntry(path)
        val size = expectedSize ?: cachedEntry?.size
        val modifiedAt = expectedModifiedAt ?: cachedEntry?.modifiedAt
        findCachedFile(path, size, modifiedAt)?.let { return it }

        val requestId = UUID.randomUUID().toString()
        val transferId = UUID.randomUUID().toString()
        val waiter = registerFetchWaiter(
            transferId = transferId,
            requestId = requestId,
            path = path,
            expectedSize = size,
            expectedModifiedAt = modifiedAt
        )
        cancellationSignal?.setOnCancelListener {
            failFetchWaiter(transferId, CancellationException("Cancelled"))
            submitCommand(ServiceCommand.CancelTransfer(transferId))
        }
        try {
            submitCommand(
                ServiceCommand.Send(
                    FsReadRequestPayload(
                        requestId = requestId,
                        path = path,
                        transferId = transferId
                    )
                )
            )
            val file = runBlocking {
                withTimeoutOrNull(timeoutMillis) { waiter.deferred.await() }
            } ?: throw IOException("Timed out reading file from Mac")
            return file
        } finally {
            cancellationSignal?.setOnCancelListener(null)
            unregisterFetchWaiter(transferId)
        }
    }

    private fun pruneDiskCache() {
        val dataFiles = cacheDir.listFiles()?.filter { it.isFile && !it.name.endsWith(META_SUFFIX) }
            ?: return
        var total = dataFiles.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        val oldestFirst = dataFiles.sortedBy { it.lastModified() }
        for (file in oldestFirst) {
            if (total <= MAX_CACHE_BYTES) break
            val size = file.length()
            if (file.delete()) {
                total -= size
                runCatching { File(cacheDir, file.name + META_SUFFIX).delete() }
            }
        }
    }

    private fun cacheFileFor(path: String): File {
        val hash = Sha256.hex(path)
        val rawName = path.substringAfterLast('/')
        val ext = FilenameSanitizer.sanitize(rawName)
            .substringAfterLast('.', "")
            .takeIf { it.isNotEmpty() && it.length <= 12 && it.all(Char::isLetterOrDigit) }
        val fileName = if (ext != null) "$hash.$ext" else hash
        return File(cacheDir, fileName)
    }

    private fun metaFileFor(path: String): File = File(cacheDir, cacheFileFor(path).name + META_SUFFIX)

    private fun readMeta(file: File): Pair<Long, Long>? = runCatching {
        val lines = file.readLines()
        if (lines.size < 2) return null
        lines[0].toLong() to lines[1].toLong()
    }.getOrNull()

    private fun parentOf(path: String): String =
        path.substringBeforeLast('/', "")

    companion object {
        const val METADATA_TTL_MILLIS = 60_000L
        const val MAX_CACHE_BYTES = 200L * 1024L * 1024L
        const val DEFAULT_TIMEOUT_MILLIS = 10_000L
        const val DEFAULT_FETCH_TIMEOUT_MILLIS = 120_000L
        private const val META_SUFFIX = ".meta"
    }
}
