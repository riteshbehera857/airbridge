package dev.airbridge.app.storage

import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import dev.airbridge.app.AirBridgeApplication
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ConnectionState
import dev.airbridge.app.R
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.service.AirBridgeService
import dev.airbridge.app.service.FileExporter
import dev.airbridge.core.FilenameSanitizer
import dev.airbridge.core.FsEntry
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

/**
 * Exposes the paired Mac's virtual storage inside Android's system Files app and every app's
 * Storage Access Framework picker.
 */
class AirBridgeDocumentsProvider : DocumentsProvider() {
    private lateinit var handlerThread: HandlerThread
    private lateinit var writeHandler: Handler

    override fun onCreate(): Boolean {
        handlerThread = HandlerThread("AirBridgeDocProvider").apply { start() }
        writeHandler = Handler(handlerThread.looper)
        return true
    }

    override fun shutdown() {
        if (::handlerThread.isInitialized) {
            handlerThread.quitSafely()
        }
        super.shutdown()
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val container = appContainer() ?: return result
        val connection = container.state.connection.value
        val connected = connection is ConnectionState.Connected
        val summary = if (connected) {
            "Connected to ${connection.peerName}"
        } else {
            "Offline — connect your Mac"
        }
        var flags = Root.FLAG_SUPPORTS_IS_CHILD
        if (connected) {
            flags = flags or Root.FLAG_SUPPORTS_CREATE
        }
        result.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID)
            add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC_ID)
            add(Root.COLUMN_TITLE, ROOT_TITLE)
            add(Root.COLUMN_SUMMARY, summary)
            add(Root.COLUMN_FLAGS, flags)
            add(Root.COLUMN_MIME_TYPES, "*/*")
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val container = appContainer() ?: throw FileNotFoundException("AirBridge unavailable")

        if (documentId == ROOT_DOC_ID) {
            val connected = container.state.connection.value is ConnectionState.Connected
            result.newRow().apply {
                add(Document.COLUMN_DOCUMENT_ID, ROOT_DOC_ID)
                add(Document.COLUMN_DISPLAY_NAME, ROOT_TITLE)
                add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                add(Document.COLUMN_SIZE, 0L)
                add(Document.COLUMN_LAST_MODIFIED, null)
                add(
                    Document.COLUMN_FLAGS,
                    if (connected) Document.FLAG_DIR_SUPPORTS_CREATE else 0
                )
            }
            return result
        }

        ensureServiceRunning(container)
        val entry = container.storageBridge.getEntryBlocking(documentId, LIST_TIMEOUT_MILLIS)
            ?: throw FileNotFoundException("Document not found: $documentId")
        val writable = container.storageBridge.cachedIsWritable(documentId)
        addEntryRow(result, entry, writable)
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val container = appContainer() ?: return result
        ensureServiceRunning(container)

        val response = try {
            container.storageBridge.listDirectoryBlocking(
                path = parentDocumentId.ifEmpty { null },
                timeoutMillis = LIST_TIMEOUT_MILLIS
            )
        } catch (error: Exception) {
            result.extras = Bundle().apply {
                putString(DocumentsContract.EXTRA_ERROR, error.message ?: "Mac is unreachable")
            }
            return result
        }

        val error = response.error
        if (error != null) {
            result.extras = Bundle().apply {
                putString(DocumentsContract.EXTRA_ERROR, error)
            }
            return result
        }

        for (entry in response.entries) {
            addEntryRow(result, entry, response.writable)
        }
        return result
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        if (documentId == ROOT_DOC_ID) {
            throw FileNotFoundException("Cannot open root directory")
        }
        val container = appContainer() ?: throw FileNotFoundException("AirBridge unavailable")
        ensureServiceRunning(container)

        if (mode.contains('w')) {
            val ctx = context ?: throw FileNotFoundException("Context unavailable")
            val stagingDir = File(ctx.cacheDir, UPLOAD_STAGING_DIR).apply { mkdirs() }
            val parentPath = documentId.substringBeforeLast('/', "")
            if (parentPath.isEmpty()) {
                throw FileNotFoundException("Choose a folder inside your Mac first")
            }
            val fileName = FilenameSanitizer.sanitize(documentId.substringAfterLast('/'))
            val staged = File(stagingDir, "${UUID.randomUUID()}-$fileName")
            if (!staged.createNewFile()) {
                throw IOException("Could not create staging file")
            }
            return ParcelFileDescriptor.open(
                staged,
                ParcelFileDescriptor.MODE_WRITE_ONLY,
                writeHandler
            ) { err ->
                if (err == null) {
                    container.submit(
                        ServiceCommand.UploadStagedFileToMacPath(
                            file = staged,
                            displayName = fileName,
                            destinationPath = parentPath
                        )
                    )
                } else {
                    staged.delete()
                }
            }
        }

        val cached = container.storageBridge.cachedEntry(documentId)
        val file = try {
            container.storageBridge.fetchFileToCacheBlocking(
                path = documentId,
                expectedSize = cached?.size,
                expectedModifiedAt = cached?.modifiedAt,
                cancellationSignal = signal,
                timeoutMillis = READ_TIMEOUT_MILLIS
            )
        } catch (error: Exception) {
            throw FileNotFoundException(error.message ?: "Could not fetch $documentId")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String
    ): String {
        val container = appContainer() ?: throw FileNotFoundException("AirBridge unavailable")
        ensureServiceRunning(container)
        if (parentDocumentId.isEmpty()) {
            throw FileNotFoundException("Choose a folder inside your Mac first")
        }
        val safeName = FilenameSanitizer.sanitize(displayName)
        if (mimeType == Document.MIME_TYPE_DIR) {
            val response = try {
                container.storageBridge.createDirectoryBlocking(
                    parentPath = parentDocumentId,
                    name = safeName,
                    timeoutMillis = LIST_TIMEOUT_MILLIS
                )
            } catch (error: Exception) {
                throw FileNotFoundException(error.message ?: "Could not create folder")
            }
            if (!response.ok) {
                throw FileNotFoundException(response.error ?: "Could not create folder")
            }
            return response.entry?.path ?: "$parentDocumentId/$safeName"
        }
        return "$parentDocumentId/$safeName"
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        parentDocumentId.isEmpty() ||
            documentId == parentDocumentId ||
            documentId.startsWith("$parentDocumentId/")

    override fun getDocumentType(documentId: String): String {
        if (documentId == ROOT_DOC_ID) return Document.MIME_TYPE_DIR
        val container = appContainer() ?: return "application/octet-stream"
        val entry = container.storageBridge.cachedEntry(documentId)
            ?: return FileExporter.mimeTypeFor(documentId.substringAfterLast('/'))
        return if (entry.isDirectory) {
            Document.MIME_TYPE_DIR
        } else {
            entry.mime ?: FileExporter.mimeTypeFor(entry.name)
        }
    }

    private fun addEntryRow(cursor: MatrixCursor, entry: FsEntry, writable: Boolean) {
        val mime = if (entry.isDirectory) {
            Document.MIME_TYPE_DIR
        } else {
            entry.mime ?: "application/octet-stream"
        }
        val flags = when {
            entry.isDirectory && writable -> Document.FLAG_DIR_SUPPORTS_CREATE
            !entry.isDirectory && writable -> Document.FLAG_SUPPORTS_WRITE
            else -> 0
        }
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, entry.path)
            add(Document.COLUMN_DISPLAY_NAME, entry.name)
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_SIZE, entry.size)
            add(Document.COLUMN_LAST_MODIFIED, entry.modifiedAt)
            add(Document.COLUMN_FLAGS, flags)
        }
    }

    private fun ensureServiceRunning(container: AppContainer) {
        if (container.state.serviceRunning.value) return
        val ctx = context ?: return
        runCatching { AirBridgeService.start(ctx) }
    }

    private fun appContainer(): AppContainer? =
        (context?.applicationContext as? AirBridgeApplication)?.container

    companion object {
        const val ROOT_ID = "mac_root"
        const val ROOT_DOC_ID = ""
        private const val ROOT_TITLE = "AirBridge Mac"
        private const val UPLOAD_STAGING_DIR = "mac-storage-uploads"
        private const val LIST_TIMEOUT_MILLIS = 10_000L
        private const val READ_TIMEOUT_MILLIS = 120_000L

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_ICON
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS
        )
    }
}
