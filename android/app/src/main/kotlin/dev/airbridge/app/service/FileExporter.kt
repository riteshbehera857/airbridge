package dev.airbridge.app.service

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import dev.airbridge.core.FilenameSanitizer
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Copies a received bulk file into the user-visible Downloads/AirBridge folder. */
object FileExporter {
    fun export(context: Context, source: File, displayName: String): Uri? = try {
        val safeName = FilenameSanitizer.sanitize(displayName)
        if (Build.VERSION.SDK_INT >= 29) {
            exportWithMediaStore(context, source, safeName)
        } else {
            exportLegacy(context, source, safeName)
        }
    } catch (_: Exception) {
        null
    }

    @RequiresApi(29)
    private fun exportWithMediaStore(context: Context, source: File, name: String): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mimeTypeFor(name))
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + File.separator + FOLDER
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            } ?: throw IllegalStateException("could not open $uri")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(context: Context, source: File, name: String): Uri {
        val downloads = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        )
        val directory = File(downloads, FOLDER).apply { mkdirs() }
        val target = FilenameSanitizer.availablePath(name, directory.toPath())
        Files.copy(source.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
        val targetFile = target.toFile()
        return try {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                targetFile
            )
        } catch (_: IllegalArgumentException) {
            Uri.fromFile(targetFile)
        }
    }

    fun mimeTypeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        "txt", "md" -> "text/plain"
        "json" -> "application/json"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

    private const val FOLDER = "AirBridge"
}
