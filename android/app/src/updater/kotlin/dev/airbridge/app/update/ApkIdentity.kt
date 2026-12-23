@file:Suppress("DEPRECATION") // GET_SIGNATURES is the only way to read signers below Android 9.

package dev.airbridge.app.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import dev.airbridge.core.AppIdentity
import java.io.File
import java.security.MessageDigest

/** Reads who an APK file says it is, and who the installed app is, for [dev.airbridge.core.UpdateVerifier]. */
internal object ApkIdentity {
    fun installed(context: Context): AppIdentity =
        read { flags -> context.packageManager.getPackageInfo(context.packageName, flags) }
            ?: AppIdentity(context.packageName, Long.MAX_VALUE, emptySet())

    /** `null` when [apk] is not a readable Android app. */
    fun ofFile(context: Context, apk: File): AppIdentity? =
        read { flags -> context.packageManager.getPackageArchiveInfo(apk.path, flags) }

    private fun read(query: (Int) -> PackageInfo?): AppIdentity? {
        var identity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            identity(query(PackageManager.GET_SIGNING_CERTIFICATES)) { info ->
                info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }
            }
        } else {
            null
        }
        // Some Android versions leave signingInfo empty for a file; an unsigned result fails the check.
        if (identity == null || identity.signers.isEmpty()) {
            identity = identity(query(PackageManager.GET_SIGNATURES)) { info ->
                info.signatures?.map { it.toByteArray() }
            }
        }
        return identity
    }

    private fun identity(info: PackageInfo?, certificates: (PackageInfo) -> List<ByteArray>?): AppIdentity? {
        if (info == null) return null
        val signers = certificates(info).orEmpty().map { certificate ->
            MessageDigest.getInstance("SHA-256").digest(certificate)
                .joinToString("") { "%02x".format(it) }
        }
        return AppIdentity(info.packageName, PackageInfoCompat.getLongVersionCode(info), signers.toSet())
    }
}
