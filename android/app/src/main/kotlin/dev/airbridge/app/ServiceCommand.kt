package dev.airbridge.app

import android.net.Uri
import dev.airbridge.core.PacketPayload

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
}
