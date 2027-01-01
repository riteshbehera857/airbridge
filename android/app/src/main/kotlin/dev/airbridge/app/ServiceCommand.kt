package dev.airbridge.app

import android.net.Uri
import dev.airbridge.core.PacketPayload
import dev.airbridge.core.RemoteInputPayload
import dev.airbridge.core.RemoteSystemCommand
import java.io.File

/** Work submitted by the UI, relays or share sheet and executed by [service.AirBridgeService]. */
sealed interface ServiceCommand {
    data class Send(val payload: PacketPayload) : ServiceCommand

    data class SendFiles(val uris: List<Uri>) : ServiceCommand

    data class SendClipboardImage(val uri: Uri) : ServiceCommand

    data class AcceptFileOffer(val transferId: String) : ServiceCommand

    data class DeclineFileOffer(val transferId: String) : ServiceCommand

    data class CancelTransfer(val transferId: String) : ServiceCommand

    data class Connect(val deviceId: String, val host: String, val port: Int) : ServiceCommand

    data class Disconnect(val deviceId: String) : ServiceCommand

    /** Re-evaluates the off-LAN transports after a preference or permission change. */
    data object RefreshTransports : ServiceCommand

    /** Switches the active transport routing mode. */
    data class SetTransportMode(val mode: TransportMode) : ServiceCommand

    /** Restarts mDNS, sends a fresh LAN hint over off-LAN links, and probes LAN immediately. */
    data object CheckLanNow : ServiceCommand

    /** Stops the Find-My-Phone alarm and notifies the Mac. */
    data object StopRinging : ServiceCommand

    /** Searches the paired Mac's allowed folders for a file. */
    data class SearchMacFiles(val query: String) : ServiceCommand

    /** Asks the Mac to send a previously found search result to this phone. */
    data class FetchMacFile(val resultId: String) : ServiceCommand

    /** Clears the Mac file-search state. */
    data object ClearMacFileSearch : ServiceCommand

    /** Lists a directory on the paired Mac (null path lists storage roots). */
    data class BrowseMacDirectory(
        val path: String? = null,
        val includeHidden: Boolean = false
    ) : ServiceCommand

    /** Fetches a file from Mac storage into Downloads/AirBridge (and optionally opens it). */
    data class DownloadMacFile(
        val path: String,
        val name: String,
        val openAfterDownload: Boolean = false
    ) : ServiceCommand

    /** Creates a new folder under a writable Mac virtual path. */
    data class CreateMacFolder(val parentPath: String, val name: String) : ServiceCommand

    /** Uploads picked documents directly into a writable Mac virtual folder. */
    data class UploadFilesToMacPath(val uris: List<Uri>, val destinationPath: String) : ServiceCommand

    /** Uploads a staged local file (e.g. from DocumentsProvider) into a writable Mac folder. */
    data class UploadStagedFileToMacPath(
        val file: File,
        val displayName: String,
        val destinationPath: String
    ) : ServiceCommand

    /** Requests the Mac's current Mac Remote capabilities and action list. */
    data object RequestMacRemoteCapabilities : ServiceCommand

    /** Sends a media, volume, brightness, lock, or sleep command to the Mac. */
    data class SendRemoteSystemControl(
        val command: RemoteSystemCommand,
        val label: String
    ) : ServiceCommand

    /** Sends a trackpad, mouse, text, or key event to the Mac. */
    data class SendRemoteInput(val payload: RemoteInputPayload) : ServiceCommand

    /** Runs a configured Mac action, voice query, or raw shell command. */
    data class RunRemoteAction(
        val label: String,
        val actionId: String? = null,
        val voiceQuery: String? = null,
        val rawCommand: String? = null
    ) : ServiceCommand

    /** Clears the most recent Mac Remote feedback card. */
    data object ClearRemoteFeedback : ServiceCommand
}
