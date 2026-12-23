package dev.airbridge.core

// The phone's rules for updates delivered by the Mac (PROTOCOL §8.6). No Android APIs here, so
// every decision can be tested on a JVM; the app does the downloading and installing.

/** Why an update was not installed. [wire] goes to the Mac, [message] is shown on the phone. */
enum class UpdateFailure(val wire: String, val message: String) {
    SIGNATURE_MISMATCH(
        "signature_mismatch",
        "This update is signed with a different key than the installed app, so Android will not " +
            "install it. Build the APK on the computer that built the installed one."
    ),
    PACKAGE_MISMATCH("package_mismatch", "The file is not the AirBridge app."),
    NOT_NEWER("not_newer", "This phone already has this version or a newer one."),
    HASH_MISMATCH("hash_mismatch", "The update arrived damaged. Try again."),
    INVALID_APK("invalid_apk", "The update file is not a readable Android app."),
    DOWNLOAD_FAILED(
        "download_failed",
        "The update did not arrive. Check the connection to your Mac and try again."
    ),
    NO_SPACE("no_space", "There is not enough free space to install the update."),
    INSTALL_CANCELLED("install_cancelled", "The install was cancelled."),
    INSTALL_BLOCKED("install_blocked", "Android blocked the install. Check Play Protect and try again."),
    INCOMPATIBLE("incompatible", "This version does not run on this phone."),
    INSTALL_FAILED("install_failed", "Android could not install the update.");

    companion object {
        /** Maps `PackageInstaller.STATUS_FAILURE_*` to a failure. */
        fun fromInstallerStatus(status: Int): UpdateFailure = when (status) {
            2 -> INSTALL_BLOCKED
            3 -> INSTALL_CANCELLED
            4 -> INVALID_APK
            6 -> NO_SPACE
            7 -> INCOMPATIBLE
            else -> INSTALL_FAILED
        }
    }
}

/** Facts read from an APK file or from the installed app. [signers] are certificate SHA-256s. */
data class AppIdentity(val packageName: String, val versionCode: Long, val signers: Set<String>)

object UpdateVerifier {
    /** Every check a staged APK must pass before Install is offered. `null` means it passes. */
    fun check(
        candidate: AppIdentity?,
        installed: AppIdentity,
        offeredSha256: String,
        actualSha256: String
    ): UpdateFailure? = when {
        actualSha256 != offeredSha256 -> UpdateFailure.HASH_MISMATCH
        candidate == null -> UpdateFailure.INVALID_APK
        candidate.packageName != installed.packageName -> UpdateFailure.PACKAGE_MISMATCH
        candidate.signers.isEmpty() || candidate.signers != installed.signers ->
            UpdateFailure.SIGNATURE_MISMATCH

        candidate.versionCode <= installed.versionCode -> UpdateFailure.NOT_NEWER
        else -> null
    }
}

/** A newer build that the paired Mac [peerId] said it carries. */
data class AvailableUpdate(
    val peerId: String,
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val sha256: String
)

sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data class Available(val update: AvailableUpdate) : UpdatePhase
    data class Downloading(
        val update: AvailableUpdate,
        val transferId: String,
        val received: Long = 0,
        /** True once the Mac's `file_offer` for [transferId] matched. */
        val accepted: Boolean = false
    ) : UpdatePhase

    /** Downloaded and checked. [note] says why the last install attempt did not finish. */
    data class Ready(val update: AvailableUpdate, val note: UpdateFailure? = null) : UpdatePhase
    data class Installing(val update: AvailableUpdate) : UpdatePhase
    data class Failed(val update: AvailableUpdate, val failure: UpdateFailure) : UpdatePhase
}

/** What the app should do after an offer. */
enum class UpdateStep { NONE, DOWNLOAD, INSTALL }

/** Whether an incoming `file_offer` is the update this phone asked for. */
enum class OfferClaim { NOT_AN_UPDATE, ACCEPT, REJECT }

/**
 * Where one update is, from offer to install. Not thread-safe; the caller serializes access.
 *
 * [staged] is a build that was downloaded and checked before the app restarted.
 */
class PhoneUpdateFlow(private val installedVersionCode: Long, staged: AvailableUpdate? = null) {
    var phase: UpdatePhase =
        if (staged != null && staged.versionCode > installedVersionCode) {
            UpdatePhase.Ready(staged)
        } else {
            UpdatePhase.Idle
        }
        private set

    /** Downloads that were given up, by transfer ID, with the Mac that was asked. */
    private val abandoned = mutableMapOf<String, String>()

    /** The build the phase is about, if any. */
    val update: AvailableUpdate?
        get() = when (val current = phase) {
            UpdatePhase.Idle -> null
            is UpdatePhase.Available -> current.update
            is UpdatePhase.Downloading -> current.update
            is UpdatePhase.Ready -> current.update
            is UpdatePhase.Installing -> current.update
            is UpdatePhase.Failed -> current.update
        }

    /** The build whose downloaded file is still wanted on disk. */
    val stagedBuild: AvailableUpdate?
        get() = when (val current = phase) {
            is UpdatePhase.Ready -> current.update
            is UpdatePhase.Installing -> current.update
            // A failed install keeps the file, so a retry need not download it again.
            is UpdatePhase.Failed -> current.update.takeIf { current.failure.keepsTheFile }
            else -> null
        }

    /** The failure to report to the Mac, if any. */
    val errorCode: String?
        get() = when (val current = phase) {
            is UpdatePhase.Failed -> current.failure.wire
            is UpdatePhase.Ready -> current.note?.wire
            else -> null
        }

    /** A Mac described the build it carries; [requested] means its user asked to update. */
    fun offer(offered: AvailableUpdate, requested: Boolean): UpdateStep {
        val current = update
        if (offered.versionCode <= installedVersionCode) {
            if (current?.peerId == offered.peerId &&
                phase !is UpdatePhase.Downloading && phase !is UpdatePhase.Installing
            ) {
                phase = UpdatePhase.Idle
            }
            return UpdateStep.NONE
        }
        if (current != null && current.peerId != offered.peerId &&
            offered.versionCode <= current.versionCode && offered.sha256 != current.sha256
        ) {
            return UpdateStep.NONE
        }
        val sameBuild = current?.sha256 == offered.sha256
        return when (val now = phase) {
            is UpdatePhase.Installing -> UpdateStep.NONE
            is UpdatePhase.Downloading ->
                if (sameBuild) UpdateStep.NONE else available(offered, UpdateStep.DOWNLOAD)

            is UpdatePhase.Ready -> when {
                !sameBuild -> available(offered, downloadIf(requested))
                requested -> UpdateStep.INSTALL
                else -> UpdateStep.NONE
            }

            is UpdatePhase.Failed -> when {
                !sameBuild -> available(offered, downloadIf(requested))
                !requested -> UpdateStep.NONE
                now.failure.keepsTheFile -> {
                    phase = UpdatePhase.Ready(now.update)
                    UpdateStep.INSTALL
                }

                else -> available(offered, UpdateStep.DOWNLOAD)
            }

            UpdatePhase.Idle, is UpdatePhase.Available -> available(offered, downloadIf(requested))
        }
    }

    private fun downloadIf(requested: Boolean) = if (requested) UpdateStep.DOWNLOAD else UpdateStep.NONE

    private fun available(offered: AvailableUpdate, step: UpdateStep): UpdateStep {
        phase = UpdatePhase.Available(offered)
        return step
    }

    /** Starts (or retries) the download. Returns the request to send to the offering Mac. */
    fun beginDownload(transferId: String): UpdateRequestPayload? {
        val wanted = when (val current = phase) {
            is UpdatePhase.Available -> current.update
            is UpdatePhase.Failed -> current.update
            else -> return null
        }
        phase = UpdatePhase.Downloading(wanted, transferId)
        return UpdateRequestPayload(transferId, wanted.sha256)
    }

    /**
     * Decides what an incoming `file_offer` from [peerId] is. Only the transfer ID this phone
     * chose, from the Mac it asked, can be an update; anything else is an ordinary file.
     */
    fun claim(peerId: String, offer: FileOfferPayload): OfferClaim {
        // The Mac may answer after the phone gave up; its file is still not one to keep.
        if (abandoned[offer.transferId] == peerId) return OfferClaim.REJECT
        val current = phase as? UpdatePhase.Downloading ?: return OfferClaim.NOT_AN_UPDATE
        if (offer.transferId != current.transferId || peerId != current.update.peerId) {
            return OfferClaim.NOT_AN_UPDATE
        }
        val file = offer.files.singleOrNull()
        if (offer.purpose != FileTransferPurpose.FILE || file == null ||
            file.size != current.update.size || file.sha256 != current.update.sha256
        ) {
            phase = UpdatePhase.Failed(current.update, UpdateFailure.HASH_MISMATCH)
            return OfferClaim.REJECT
        }
        phase = current.copy(accepted = true)
        return OfferClaim.ACCEPT
    }

    /** True while [transferId] is an accepted update download. */
    fun isDownload(transferId: String): Boolean {
        val current = phase as? UpdatePhase.Downloading ?: return false
        return current.accepted && current.transferId == transferId
    }

    fun progress(received: Long) {
        val current = phase as? UpdatePhase.Downloading ?: return
        phase = current.copy(received = received.coerceIn(0, current.update.size))
    }

    /** The file arrived and was checked. */
    fun downloaded(failure: UpdateFailure?) {
        val current = phase as? UpdatePhase.Downloading ?: return
        phase = if (failure == null) {
            UpdatePhase.Ready(current.update)
        } else {
            UpdatePhase.Failed(current.update, failure)
        }
    }

    fun downloadFailed(failure: UpdateFailure) {
        val current = phase as? UpdatePhase.Downloading ?: return
        abandoned[current.transferId] = current.update.peerId
        phase = UpdatePhase.Failed(current.update, failure)
    }

    fun cancelDownload() {
        val current = phase as? UpdatePhase.Downloading ?: return
        abandoned[current.transferId] = current.update.peerId
        phase = UpdatePhase.Available(current.update)
    }

    /** An install session is being committed. */
    fun installing() {
        val current = phase as? UpdatePhase.Ready ?: return
        phase = UpdatePhase.Installing(current.update)
    }

    /** Android wants the user to confirm. */
    fun awaitingUser() {
        val current = phase as? UpdatePhase.Installing ?: return
        phase = UpdatePhase.Ready(current.update)
    }

    fun installFailed(failure: UpdateFailure) {
        val wanted = when (val current = phase) {
            is UpdatePhase.Installing -> current.update
            is UpdatePhase.Ready -> current.update
            else -> return
        }
        phase = if (failure == UpdateFailure.INSTALL_CANCELLED) {
            UpdatePhase.Ready(wanted, failure)
        } else {
            UpdatePhase.Failed(wanted, failure)
        }
    }

    /** Hides a failure. The next offer shows the update again. */
    fun dismiss() {
        if (phase is UpdatePhase.Failed) phase = UpdatePhase.Idle
    }

    /** What to tell the Mac that offered [offeredVersionCode]. */
    fun stateFor(offeredVersionCode: Int): UpdateState {
        if (offeredVersionCode <= installedVersionCode) return UpdateState.CURRENT
        return when (phase) {
            UpdatePhase.Idle -> UpdateState.CURRENT
            is UpdatePhase.Available -> UpdateState.AVAILABLE
            is UpdatePhase.Downloading -> UpdateState.DOWNLOADING
            is UpdatePhase.Ready -> UpdateState.READY
            is UpdatePhase.Installing -> UpdateState.INSTALLING
            is UpdatePhase.Failed -> UpdateState.FAILED
        }
    }
}

/** Failures that say nothing against the downloaded file itself. */
private val UpdateFailure.keepsTheFile: Boolean
    get() = this == UpdateFailure.NO_SPACE || this == UpdateFailure.INSTALL_BLOCKED ||
        this == UpdateFailure.INSTALL_FAILED
