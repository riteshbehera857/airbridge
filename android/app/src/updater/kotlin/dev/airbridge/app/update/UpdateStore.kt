package dev.airbridge.app.update

import android.content.Context
import dev.airbridge.core.AvailableUpdate
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * The downloaded APK and what it was offered as, so an update waiting for a tap survives a restart.
 * Kept in private storage that is not backed up.
 */
internal class UpdateStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "updates")
    private val record = File(directory, "update.json")

    val apk = File(directory, "update.apk")

    /** The staged update, if both its file and its description are there. */
    fun restore(): AvailableUpdate? {
        if (!apk.isFile) return null
        return runCatching {
            val json = JSONObject(record.readText())
            AvailableUpdate(
                peerId = json.getString("peerId"),
                versionCode = json.getInt("versionCode"),
                versionName = json.getString("versionName"),
                size = json.getLong("size"),
                sha256 = json.getString("sha256")
            )
        }.getOrNull()
    }

    fun save(update: AvailableUpdate) {
        if (!apk.isFile) return
        val json = JSONObject()
            .put("peerId", update.peerId)
            .put("versionCode", update.versionCode)
            .put("versionName", update.versionName)
            .put("size", update.size)
            .put("sha256", update.sha256)
        runCatching { record.writeText(json.toString()) }
    }

    /** Moves a received file into private storage. */
    fun stage(file: File) {
        directory.mkdirs()
        clear()
        try {
            file.copyTo(apk, overwrite = true)
        } catch (error: IOException) {
            apk.delete() // Half a copy must never pass for the download.
            throw error
        } finally {
            file.delete()
        }
    }

    fun clear() {
        record.delete()
        apk.delete()
    }
}
