package dev.airbridge.app.service

import dev.airbridge.app.AirBridgeState
import dev.airbridge.app.ConnectionState
import dev.airbridge.app.RemoteFeedback
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.PacketPayload
import dev.airbridge.core.RemoteActionRunPayload
import dev.airbridge.core.RemoteCapabilitiesPayload
import dev.airbridge.core.RemoteCapabilitiesRequestPayload
import dev.airbridge.core.RemoteResultPayload
import dev.airbridge.core.RemoteResultStatus
import dev.airbridge.core.RemoteSystemCommand
import dev.airbridge.core.RemoteSystemControlPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles Mac Remote capabilities, command dispatch, result correlation, and timeout
 * tracking for [AirBridgeService].
 */
internal class MacRemoteHandler(
    private val scope: CoroutineScope,
    private val state: AirBridgeState,
    private val sendPayload: suspend (PacketPayload) -> Unit
) {
    private val remoteTimeouts = ConcurrentHashMap<String, Job>()

    fun handleCapabilities(payload: RemoteCapabilitiesPayload) {
        state.setMacRemoteCapabilities(payload)
    }

    suspend fun sendRemoteCapabilitiesRequest() {
        if (state.connection.value !is ConnectionState.Connected) return
        runCatching { sendPayload(RemoteCapabilitiesRequestPayload) }
    }

    suspend fun sendRemoteSystemControl(command: RemoteSystemCommand, label: String) {
        val requestId = UUID.randomUUID().toString()
        if (state.connection.value !is ConnectionState.Connected) {
            state.updateMacRemote { current ->
                current.copy(
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = label,
                        status = RemoteResultStatus.FAILED,
                        output = "Connect to your Mac first"
                    )
                )
            }
            return
        }
        val payload = RemoteSystemControlPayload(requestId = requestId, command = command)
        sendTrackedRemoteRequest(requestId = requestId, label = label, payload = payload)
    }

    suspend fun sendRemoteInput(payload: PacketPayload) {
        runCatching { sendPayload(payload) }
    }

    suspend fun runRemoteAction(command: ServiceCommand.RunRemoteAction) {
        val requestId = UUID.randomUUID().toString()
        if (state.connection.value !is ConnectionState.Connected) {
            state.updateMacRemote { current ->
                current.copy(
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = command.label,
                        status = RemoteResultStatus.FAILED,
                        output = "Connect to your Mac first"
                    )
                )
            }
            return
        }
        val trimmedVoice = command.voiceQuery?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { truncateUtf8(it, 256) }
        val trimmedRaw = command.rawCommand?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { truncateUtf8(it, 512) }
        val payload = runCatching {
            RemoteActionRunPayload(
                requestId = requestId,
                actionId = command.actionId,
                voiceQuery = trimmedVoice,
                rawCommand = trimmedRaw
            )
        }.getOrElse { error ->
            state.updateMacRemote { current ->
                current.copy(
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = command.label,
                        status = RemoteResultStatus.FAILED,
                        output = error.message ?: "Invalid action request"
                    )
                )
            }
            return
        }
        sendTrackedRemoteRequest(requestId = requestId, label = command.label, payload = payload)
    }

    fun handleRemoteResult(payload: RemoteResultPayload) {
        val requestId = payload.requestId
        if (payload.status == RemoteResultStatus.AWAITING_APPROVAL) {
            state.updateMacRemote { current ->
                current.copy(awaitingApprovalIds = current.awaitingApprovalIds + requestId)
            }
            scheduleRemoteTimeout(requestId, REMOTE_APPROVAL_TIMEOUT_MILLIS)
        } else {
            remoteTimeouts.remove(requestId)?.cancel()
            state.updateMacRemote { current ->
                val label = current.pendingLabels[requestId] ?: "Remote command"
                current.copy(
                    pendingLabels = current.pendingLabels - requestId,
                    awaitingApprovalIds = current.awaitingApprovalIds - requestId,
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = label,
                        status = payload.status,
                        output = payload.output,
                        exitCode = payload.exitCode
                    )
                )
            }
        }
    }

    fun cancelAllTimeouts() {
        remoteTimeouts.values.forEach { it.cancel() }
        remoteTimeouts.clear()
    }

    private suspend fun sendTrackedRemoteRequest(
        requestId: String,
        label: String,
        payload: PacketPayload
    ) {
        state.updateMacRemote { current ->
            current.copy(pendingLabels = current.pendingLabels + (requestId to label))
        }
        scheduleRemoteTimeout(requestId, REMOTE_INITIAL_TIMEOUT_MILLIS)
        try {
            sendPayload(payload)
        } catch (error: Exception) {
            remoteTimeouts.remove(requestId)?.cancel()
            if (error is CancellationException) throw error
            state.updateMacRemote { current ->
                current.copy(
                    pendingLabels = current.pendingLabels - requestId,
                    awaitingApprovalIds = current.awaitingApprovalIds - requestId,
                    lastFeedback = RemoteFeedback(
                        requestId = requestId,
                        label = label,
                        status = RemoteResultStatus.FAILED,
                        output = error.message ?: "Couldn't reach your Mac"
                    )
                )
            }
        }
    }

    private fun scheduleRemoteTimeout(requestId: String, delayMillis: Long) {
        val job = scope.launch {
            delay(delayMillis)
            currentCoroutineContext().ensureActive()
            val self = currentCoroutineContext()[Job]
            if (self != null && !remoteTimeouts.remove(requestId, self)) {
                return@launch
            }
            state.updateMacRemote { current ->
                if (requestId !in current.pendingLabels &&
                    requestId !in current.awaitingApprovalIds
                ) {
                    current
                } else {
                    val label = current.pendingLabels[requestId] ?: "Remote command"
                    current.copy(
                        pendingLabels = current.pendingLabels - requestId,
                        awaitingApprovalIds = current.awaitingApprovalIds - requestId,
                        lastFeedback = RemoteFeedback(
                            requestId = requestId,
                            label = label,
                            status = RemoteResultStatus.FAILED,
                            output = "Your Mac didn't answer"
                        )
                    )
                }
            }
        }
        remoteTimeouts.put(requestId, job)?.cancel()
    }

    companion object {
        private const val REMOTE_INITIAL_TIMEOUT_MILLIS = 20_000L
        private const val REMOTE_APPROVAL_TIMEOUT_MILLIS = 90_000L
    }
}
