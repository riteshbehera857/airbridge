package dev.airbridge.app.update

import android.content.Context
import android.content.Intent
import dev.airbridge.core.FileOfferPayload
import dev.airbridge.core.OfferClaim
import dev.airbridge.core.PacketPayload
import dev.airbridge.core.UpdateOfferPayload
import dev.airbridge.core.UpdatePhase
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** What the update card shows. */
data class UpdateUiState(
    val phase: UpdatePhase = UpdatePhase.Idle,
    /** Android has not yet been told that AirBridge may install apps. */
    val needsPermission: Boolean = false,
    /** The Mac that offered the update can be reached. */
    val connected: Boolean = false,
    /** Trying again can do something now. */
    val canRetry: Boolean = false
)

/**
 * A link on which a Mac sent `update_offer`; update packets may only go out on such a link.
 * [key] identifies it, so the service can say when it is gone.
 */
class UpdateLink(val key: Any, val peerId: String, val send: suspend (PacketPayload) -> Unit)

/**
 * Installs updates the paired Mac delivers (PROTOCOL §8.6). The service feeds it what arrives;
 * the home screen shows [state] and calls the actions.
 */
interface AppUpdater {
    val state: StateFlow<UpdateUiState>

    fun onOffer(link: UpdateLink, offer: UpdateOfferPayload)

    fun onLinkLost(key: Any)

    /** Whether this `file_offer` is the download that was asked for, and if so whether to take it. */
    fun claim(peerId: String, offer: FileOfferPayload): OfferClaim

    /** True while [transferId] is the update being received. */
    fun isDownload(transferId: String): Boolean

    fun onProgress(transferId: String, received: Long)

    fun onDownloaded(transferId: String, file: File)

    fun onDownloadFailed(transferId: String)

    fun onTransferCancelled(transferId: String)

    fun update()

    fun cancel()

    fun install()

    fun retry()

    fun dismiss()

    /** The home screen came to the front or left it; also re-reads the install permission. */
    fun onScreen(visible: Boolean)

    /** What `PackageInstaller` reported about a commit. */
    fun onInstallStatus(intent: Intent)
}

/** The one updater of this process, or `null` in a build without one. */
object Updates {
    private var created = false
    private var updater: AppUpdater? = null

    @Synchronized
    fun get(context: Context): AppUpdater? {
        if (!created) {
            updater = createUpdater(context.applicationContext)
            created = true
        }
        return updater
    }
}
