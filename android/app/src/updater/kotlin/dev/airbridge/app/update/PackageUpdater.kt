package dev.airbridge.app.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.IntentCompat
import dev.airbridge.app.AirBridgeApplication
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.AvailableUpdate
import dev.airbridge.core.FileOfferPayload
import dev.airbridge.core.FileTransferService
import dev.airbridge.core.OfferClaim
import dev.airbridge.core.PacketPayload
import dev.airbridge.core.PhoneUpdateFlow
import dev.airbridge.core.UpdateFailure
import dev.airbridge.core.UpdateLimits
import dev.airbridge.core.UpdateOfferPayload
import dev.airbridge.core.UpdatePhase
import dev.airbridge.core.UpdateState
import dev.airbridge.core.UpdateStatusPayload
import dev.airbridge.core.UpdateStep
import dev.airbridge.core.UpdateVerifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Downloads, checks and installs an update the paired Mac offers. The rules live in
 * [PhoneUpdateFlow] and [UpdateVerifier]; this class connects them to Android.
 *
 * Every access to [flow] and the fields below it is made while holding [lock].
 */
internal class PackageUpdater(private val context: Context) : AppUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = UpdateStore(context)
    private val notifications = UpdateNotifications(context)
    private val installed = ApkIdentity.installed(context)
    private val installedVersionName = truncateUtf8(
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull().orEmpty(),
        UpdateLimits.MAX_VERSION_NAME_BYTES
    ).ifEmpty { "?" }

    /** Packets leave one at a time, in the order they were decided. */
    private val outbox = Channel<Pair<UpdateLink, PacketPayload>>(Channel.UNLIMITED)

    private val lock = Any()
    private val flow: PhoneUpdateFlow
    private val links = LinkedHashMap<Any, UpdateLink>()
    private var reported: UpdateStatusPayload? = null
    private var onScreen = false
    private var lastProgressAt = 0L
    private var shownBytes = 0L
    private var watchdog: Job? = null

    /** The session last committed; verdicts about older, abandoned ones are ignored. */
    private var committedSession = -1

    private val mutableState = MutableStateFlow(UpdateUiState())
    override val state: StateFlow<UpdateUiState> = mutableState.asStateFlow()

    init {
        flow = PhoneUpdateFlow(installed.versionCode, store.restore())
        if (flow.stagedBuild == null) {
            // Installed since, or a download that never finished.
            store.clear()
            notifications.cancel()
        }
        mutableState.value = snapshot()
        scope.launch {
            for ((link, payload) in outbox) runCatching { link.send(payload) }
        }
    }

    // MARK: What the service reports

    override fun onOffer(link: UpdateLink, offer: UpdateOfferPayload) {
        val step = synchronized(lock) {
            links.remove(link.key)
            links[link.key] = link
            val step = flow.offer(
                AvailableUpdate(link.peerId, offer.versionCode, offer.versionName, offer.size, offer.sha256),
                offer.requested
            )
            refresh()
            // Every offer is answered, changed or not.
            val status = status(flow.stateFor(offer.versionCode))
            reported = status
            outbox.trySend(link to status)
            step
        }
        when (step) {
            UpdateStep.DOWNLOAD -> download()
            // Started on the Mac: the phone may be out of sight and still need a tap.
            UpdateStep.INSTALL -> installOrAsk()
            UpdateStep.NONE -> if (!offer.requested) announce(offer.sha256)
        }
    }

    override fun onLinkLost(key: Any) {
        synchronized(lock) {
            if (links.remove(key) != null) publish()
        }
    }

    override fun claim(peerId: String, offer: FileOfferPayload): OfferClaim = synchronized(lock) {
        val claim = flow.claim(peerId, offer)
        if (claim != OfferClaim.NOT_AN_UPDATE) {
            lastProgressAt = SystemClock.elapsedRealtime()
            publish()
        }
        claim
    }

    override fun isDownload(transferId: String): Boolean = synchronized(lock) { flow.isDownload(transferId) }

    override fun onProgress(transferId: String, received: Long) {
        synchronized(lock) {
            if (!flow.isDownload(transferId)) return
            lastProgressAt = SystemClock.elapsedRealtime()
            val size = flow.update?.size ?: return
            // Chunks arrive far faster than the screen needs them: a percent at a time is enough.
            if (received - shownBytes < size / 100 && received < size) return
            shownBytes = received
            flow.progress(received)
            publish()
        }
    }

    override fun onDownloaded(transferId: String, file: File) {
        scope.launch {
            val update = synchronized(lock) {
                lastProgressAt = SystemClock.elapsedRealtime()
                flow.update.takeIf { flow.isDownload(transferId) }
            }
            if (update == null) {
                file.delete()
                return@launch
            }
            val failure = try {
                store.stage(file)
                verify(update)
            } catch (error: IOException) {
                Log.w(TAG, "could not stage the update", error)
                if (error.isOutOfSpace()) UpdateFailure.NO_SPACE else UpdateFailure.DOWNLOAD_FAILED
            }
            synchronized(lock) {
                if (!flow.isDownload(transferId)) return@launch
                flow.downloaded(failure)
                publish()
            }
            if (failure == null) installOrAsk()
        }
    }

    override fun onDownloadFailed(transferId: String) {
        synchronized(lock) {
            if ((flow.phase as? UpdatePhase.Downloading)?.transferId != transferId) return
            flow.downloadFailed(UpdateFailure.DOWNLOAD_FAILED)
            publish()
        }
    }

    override fun onTransferCancelled(transferId: String) {
        synchronized(lock) {
            if ((flow.phase as? UpdatePhase.Downloading)?.transferId != transferId) return
            flow.cancelDownload()
            publish()
        }
    }

    // MARK: What the user does

    override fun update() = download()

    override fun cancel() {
        val transferId = synchronized(lock) {
            val current = flow.phase as? UpdatePhase.Downloading ?: return
            flow.cancelDownload()
            publish()
            current.transferId
        }
        cancelTransfer(transferId)
    }

    override fun install() {
        if (!context.packageManager.canRequestPackageInstalls()) {
            synchronized(lock) { publish() }
            return
        }
        scope.launch { installStaged() }
    }

    override fun retry() {
        val step = synchronized(lock) {
            val failed = flow.phase as? UpdatePhase.Failed ?: return
            flow.offer(failed.update, requested = true).also { publish() }
        }
        when (step) {
            UpdateStep.DOWNLOAD -> download()
            UpdateStep.INSTALL -> install()
            UpdateStep.NONE -> Unit
        }
    }

    override fun dismiss() {
        synchronized(lock) {
            flow.dismiss()
            publish()
        }
    }

    override fun onScreen(visible: Boolean) {
        synchronized(lock) {
            onScreen = visible
            if (visible) publish()
        }
    }

    // MARK: Downloading

    private fun download() {
        synchronized(lock) {
            val update = flow.update ?: return
            val link = links.values.lastOrNull { it.peerId == update.peerId } ?: return
            val request = flow.beginDownload(UUID.randomUUID().toString()) ?: return
            store.clear()
            shownBytes = 0
            lastProgressAt = SystemClock.elapsedRealtime()
            outbox.trySend(link to request)
            publish()
            watch(request.transferId)
        }
        notifications.cancel()
    }

    /** Gives up on a download that stops moving, so the card never waits for ever. */
    private fun watch(transferId: String) {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (isActive) {
                delay(STALL_CHECK_MILLIS)
                synchronized(lock) {
                    if ((flow.phase as? UpdatePhase.Downloading)?.transferId != transferId) return@launch
                    if (SystemClock.elapsedRealtime() - lastProgressAt > STALL_MILLIS) {
                        flow.downloadFailed(UpdateFailure.DOWNLOAD_FAILED)
                        publish()
                        cancelTransfer(transferId)
                        return@launch
                    }
                }
            }
        }
    }

    private fun cancelTransfer(transferId: String) {
        (context as AirBridgeApplication).container.submit(ServiceCommand.CancelTransfer(transferId))
    }

    // MARK: Installing

    /** For an update already downloaded or just arrived: install at once if Android already allows it, otherwise ask. */
    private fun installOrAsk() {
        if (context.packageManager.canRequestPackageInstalls()) {
            install()
        } else if (!synchronized(lock) { onScreen }) {
            notifications.show("Update downloaded", "Open AirBridge to allow installing it.")
        }
    }

    private fun installStaged() {
        val update = synchronized(lock) { (flow.phase as? UpdatePhase.Ready)?.update } ?: return
        if (!store.apk.isFile) {
            synchronized(lock) {
                flow.installFailed(UpdateFailure.DOWNLOAD_FAILED)
                publish()
            }
            download()
            return
        }
        // Checked again here: what gets installed is what was just verified.
        val failure = verify(update)
        synchronized(lock) {
            if ((flow.phase as? UpdatePhase.Ready)?.update != update) return
            if (failure != null) flow.installFailed(failure) else flow.installing()
            publish()
        }
        if (failure != null) return
        notifications.cancel()
        try {
            commit()
        } catch (error: Exception) {
            Log.w(TAG, "could not install the update", error)
            synchronized(lock) {
                flow.installFailed(
                    if (error.isOutOfSpace()) UpdateFailure.NO_SPACE else UpdateFailure.INSTALL_FAILED
                )
                publish()
            }
            return
        }
        // With no verdict in two minutes, offer the button again rather than wait for ever.
        scope.launch {
            delay(VERDICT_TIMEOUT_MILLIS)
            synchronized(lock) {
                if (flow.phase == UpdatePhase.Installing(update)) {
                    flow.awaitingUser()
                    publish()
                }
            }
        }
    }

    private fun verify(update: AvailableUpdate): UpdateFailure? = UpdateVerifier.check(
        candidate = ApkIdentity.ofFile(context, store.apk),
        installed = installed,
        offeredSha256 = update.sha256,
        actualSha256 = FileTransferService.hashFile(store.apk.toPath())
    )

    private fun commit() {
        val installer = context.packageManager.packageInstaller
        synchronized(lock) { committedSession = -1 }
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }

        val apk = store.apk
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        synchronized(lock) { committedSession = sessionId }
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                // Mutable, because the installer adds its verdict to the intent.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val verdict = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    Intent(context, InstallStatusReceiver::class.java),
                    flags
                )
                session.commit(verdict.intentSender)
            }
        } catch (error: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw error
        }
    }

    override fun onInstallStatus(intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        Log.i(TAG, "install status $status: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        // A session replaced by a newer attempt reports being abandoned; that is not news.
        if (synchronized(lock) { committedSession != -1 && session != committedSession }) return

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Unit // The new build is what runs from here on.
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val visible = synchronized(lock) {
                    flow.awaitingUser()
                    publish()
                    onScreen
                }
                // Android only lets an app that is on screen open the prompt itself.
                if (!visible || runCatching { context.startActivity(confirm) }.isFailure) {
                    notifications.show("Update ready", "Tap to install it.", confirm)
                }
            }

            else -> synchronized(lock) {
                flow.installFailed(UpdateFailure.fromInstallerStatus(status))
                publish()
            }
        }
    }

    // MARK: Publishing

    /** Saves what must survive a restart and updates the screen. Call with [lock] held. */
    private fun refresh() {
        val staged = flow.stagedBuild
        if (staged != null) {
            store.save(staged)
        } else if (flow.phase !is UpdatePhase.Downloading) {
            store.clear()
        }
        mutableState.value = snapshot()
    }

    /** [refresh], then tells the Mac if what it should know has changed. Call with [lock] held. */
    private fun publish() {
        refresh()
        val update = flow.update ?: return
        val status = status(flow.stateFor(update.versionCode))
        if (status == reported) return
        val link = links.values.lastOrNull { it.peerId == update.peerId } ?: return
        reported = status
        outbox.trySend(link to status)
    }

    private fun snapshot(): UpdateUiState {
        val connected = flow.update?.let { update -> links.values.any { it.peerId == update.peerId } } == true
        return UpdateUiState(
            phase = flow.phase,
            needsPermission = !context.packageManager.canRequestPackageInstalls(),
            connected = connected,
            canRetry = connected || (flow.stagedBuild != null && store.apk.isFile)
        )
    }

    private fun status(state: UpdateState) = UpdateStatusPayload(
        versionCode = installed.versionCode.coerceIn(1, UpdateLimits.MAX_VERSION_CODE.toLong()).toInt(),
        versionName = installedVersionName,
        state = state,
        error = flow.errorCode
    )

    /** Notifies once per build. */
    private fun announce(sha256: String) {
        val update = synchronized(lock) { (flow.phase as? UpdatePhase.Available)?.update }
            ?.takeIf { it.sha256 == sha256 } ?: return
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (preferences.getString(KEY_ANNOUNCED, null) == sha256) return
        preferences.edit().putString(KEY_ANNOUNCED, sha256).apply()
        notifications.show("Update available", "AirBridge ${update.versionName} is on your Mac.")
    }

    private fun Exception.isOutOfSpace(): Boolean {
        val text = message ?: return false
        return "ENOSPC" in text || text.contains("space", ignoreCase = true)
    }

    private companion object {
        const val TAG = "PackageUpdater"
        const val PREFERENCES = "airbridge_updates"
        const val KEY_ANNOUNCED = "announced_sha256"
        const val STALL_CHECK_MILLIS = 5_000L
        const val STALL_MILLIS = 90_000L
        const val VERDICT_TIMEOUT_MILLIS = 120_000L
    }
}
