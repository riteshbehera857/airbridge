package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val MAC = "00000000-0000-4000-8000-00000000000a"
private const val OTHER_MAC = "00000000-0000-4000-8000-00000000000b"
private const val TRANSFER = "9c1f3e7a-2b4d-4c6e-8a1b-3d5f7a9c1e2b"
private val SHA = "a".repeat(64)
private val OTHER_SHA = "b".repeat(64)

private fun build(
    versionCode: Int = 200,
    sha256: String = SHA,
    peerId: String = MAC,
    size: Long = 1_000
) = AvailableUpdate(peerId, versionCode, "0.1.0-$versionCode", size, sha256)

private fun fileOffer(
    transferId: String = TRANSFER,
    size: Long = 1_000,
    sha256: String = SHA,
    files: Int = 1,
    purpose: FileTransferPurpose = FileTransferPurpose.FILE
) = FileOfferPayload(
    transferId,
    List(files) {
        OfferedFile("1111111$it-2222-4333-8444-555555555555", "AirBridgePhone.apk", size, sha256)
    },
    purpose
)

private fun downloading(): PhoneUpdateFlow = PhoneUpdateFlow(installedVersionCode = 100).also {
    it.offer(build(), requested = false)
    it.beginDownload(TRANSFER)
}

class UpdateVerifierTest {
    private val installed = AppIdentity("dev.airbridge.app", 100, setOf("key-a"))
    private val newer = AppIdentity("dev.airbridge.app", 200, setOf("key-a"))

    private fun check(candidate: AppIdentity?, actualSha: String = SHA): UpdateFailure? =
        UpdateVerifier.check(candidate, installed, offeredSha256 = SHA, actualSha256 = actualSha)

    @Test
    fun aNewerBuildSignedWithTheSameKeyPasses() {
        assertNull(check(newer))
    }

    @Test
    fun aDamagedFileFails() {
        assertEquals(UpdateFailure.HASH_MISMATCH, check(newer, actualSha = OTHER_SHA))
    }

    @Test
    fun aFileThatIsNotAnApkFails() {
        assertEquals(UpdateFailure.INVALID_APK, check(null))
    }

    @Test
    fun anotherAppFails() {
        assertEquals(UpdateFailure.PACKAGE_MISMATCH, check(newer.copy(packageName = "com.example.other")))
    }

    @Test
    fun aDifferentSigningKeyFails() {
        assertEquals(UpdateFailure.SIGNATURE_MISMATCH, check(newer.copy(signers = setOf("key-b"))))
        assertEquals(UpdateFailure.SIGNATURE_MISMATCH, check(newer.copy(signers = setOf("key-a", "key-b"))))
    }

    @Test
    fun anUnreadableSignatureFailsEvenWhenBothSidesAreEmpty() {
        assertEquals(UpdateFailure.SIGNATURE_MISMATCH, check(newer.copy(signers = emptySet())))
        assertEquals(
            UpdateFailure.SIGNATURE_MISMATCH,
            UpdateVerifier.check(
                newer.copy(signers = emptySet()),
                installed.copy(signers = emptySet()),
                SHA,
                SHA
            )
        )
    }

    @Test
    fun theSameOrAnOlderVersionFails() {
        assertEquals(UpdateFailure.NOT_NEWER, check(newer.copy(versionCode = 100)))
        assertEquals(UpdateFailure.NOT_NEWER, check(newer.copy(versionCode = 99)))
    }

    @Test
    fun everyFailureHasItsOwnCodeAndMessage() {
        val codes = UpdateFailure.entries.map { it.wire }
        val messages = UpdateFailure.entries.map { it.message }
        assertEquals(codes.size, codes.toSet().size)
        assertEquals(messages.size, messages.toSet().size)
        assertTrue(codes.all { it.toByteArray().size in 1..64 })
    }

    @Test
    fun installerStatusCodesMapToFailures() {
        // android.content.pm.PackageInstaller.STATUS_FAILURE_* values.
        assertEquals(UpdateFailure.INSTALL_FAILED, UpdateFailure.fromInstallerStatus(1))
        assertEquals(UpdateFailure.INSTALL_BLOCKED, UpdateFailure.fromInstallerStatus(2))
        assertEquals(UpdateFailure.INSTALL_CANCELLED, UpdateFailure.fromInstallerStatus(3))
        assertEquals(UpdateFailure.INVALID_APK, UpdateFailure.fromInstallerStatus(4))
        assertEquals(UpdateFailure.INSTALL_FAILED, UpdateFailure.fromInstallerStatus(5))
        assertEquals(UpdateFailure.NO_SPACE, UpdateFailure.fromInstallerStatus(6))
        assertEquals(UpdateFailure.INCOMPATIBLE, UpdateFailure.fromInstallerStatus(7))
        assertEquals(UpdateFailure.INSTALL_FAILED, UpdateFailure.fromInstallerStatus(8))
    }
}

class PhoneUpdateFlowTest {
    @Test
    fun aNewerBuildIsShownAsAvailable() {
        val flow = PhoneUpdateFlow(installedVersionCode = 100)
        assertEquals(UpdateStep.NONE, flow.offer(build(), requested = false))
        assertEquals(UpdatePhase.Available(build()), flow.phase)
        assertEquals(UpdateState.AVAILABLE, flow.stateFor(200))
    }

    @Test
    fun theSameBuildIsCurrent() {
        val flow = PhoneUpdateFlow(installedVersionCode = 200)
        assertEquals(UpdateStep.NONE, flow.offer(build(), requested = true))
        assertEquals(UpdatePhase.Idle, flow.phase)
        assertEquals(UpdateState.CURRENT, flow.stateFor(200))
    }

    @Test
    fun aRequestFromTheMacStartsTheDownload() {
        val flow = PhoneUpdateFlow(installedVersionCode = 100)
        assertEquals(UpdateStep.DOWNLOAD, flow.offer(build(), requested = true))
    }

    @Test
    fun downloadingAsksWithTheIdThePhoneChose() {
        val flow = PhoneUpdateFlow(installedVersionCode = 100)
        flow.offer(build(), requested = false)
        assertEquals(UpdateRequestPayload(TRANSFER, SHA), flow.beginDownload(TRANSFER))
        assertEquals(UpdateState.DOWNLOADING, flow.stateFor(200))
    }

    @Test
    fun nothingCanBeDownloadedBeforeAnOffer() {
        assertNull(PhoneUpdateFlow(installedVersionCode = 100).beginDownload(TRANSFER))
    }

    @Test
    fun onlyTheRequestedTransferFromThatMacIsAnUpdate() {
        val flow = downloading()
        assertEquals(OfferClaim.ACCEPT, flow.claim(MAC, fileOffer()))
        assertTrue(flow.isDownload(TRANSFER))
    }

    @Test
    fun anOrdinaryApkIsNotAnUpdate() {
        val flow = downloading()
        val ordinary = fileOffer(transferId = "22222222-2222-4333-8444-555555555555")
        assertEquals(OfferClaim.NOT_AN_UPDATE, flow.claim(MAC, ordinary))
        assertEquals(OfferClaim.NOT_AN_UPDATE, flow.claim(OTHER_MAC, fileOffer()))
        assertEquals(false, flow.isDownload(ordinary.transferId))
        // Nothing was asked for yet.
        val idle = PhoneUpdateFlow(installedVersionCode = 100)
        assertEquals(OfferClaim.NOT_AN_UPDATE, idle.claim(MAC, fileOffer()))
    }

    @Test
    fun aDifferentFileUnderTheRequestedIdIsRefused() {
        for (wrong in listOf(
            fileOffer(sha256 = OTHER_SHA),
            fileOffer(size = 999),
            fileOffer(files = 2),
            fileOffer(purpose = FileTransferPurpose.CAMERA_CAPTURE)
        )) {
            val flow = downloading()
            assertEquals(OfferClaim.REJECT, flow.claim(MAC, wrong))
            assertEquals(UpdatePhase.Failed(build(), UpdateFailure.HASH_MISMATCH), flow.phase)
        }
    }

    @Test
    fun aLateOfferForAnAbandonedDownloadIsRefusedNotSaved() {
        val cancelled = downloading()
        cancelled.cancelDownload()
        assertEquals(OfferClaim.REJECT, cancelled.claim(MAC, fileOffer()))
        assertEquals(UpdatePhase.Available(build()), cancelled.phase)

        val gaveUp = downloading()
        gaveUp.downloadFailed(UpdateFailure.DOWNLOAD_FAILED)
        assertEquals(OfferClaim.REJECT, gaveUp.claim(MAC, fileOffer()))
        assertEquals("download_failed", gaveUp.errorCode)

        // Another Mac's file with that ID was never an update.
        assertEquals(OfferClaim.NOT_AN_UPDATE, cancelled.claim(OTHER_MAC, fileOffer()))
    }

    @Test
    fun aVerifiedDownloadIsReadyAndAFailedOneSaysWhy() {
        val ready = downloading()
        ready.downloaded(null)
        assertEquals(UpdatePhase.Ready(build()), ready.phase)
        assertEquals(UpdateState.READY, ready.stateFor(200))

        val bad = downloading()
        bad.downloaded(UpdateFailure.SIGNATURE_MISMATCH)
        assertEquals(UpdateState.FAILED, bad.stateFor(200))
        assertEquals("signature_mismatch", bad.errorCode)
    }

    @Test
    fun aFailureStaysShownUntilTheUserRetries() {
        val flow = downloading()
        flow.downloaded(UpdateFailure.SIGNATURE_MISMATCH)

        assertEquals(UpdateStep.NONE, flow.offer(build(), requested = false))
        assertTrue(flow.phase is UpdatePhase.Failed)

        assertEquals(UpdateStep.DOWNLOAD, flow.offer(build(), requested = true))
        assertEquals(UpdatePhase.Available(build()), flow.phase)
    }

    @Test
    fun aRebuiltMacReplacesAnOldFailure() {
        val flow = downloading()
        flow.downloaded(UpdateFailure.SIGNATURE_MISMATCH)
        flow.offer(build(versionCode = 201, sha256 = OTHER_SHA), requested = false)
        assertEquals(UpdatePhase.Available(build(versionCode = 201, sha256 = OTHER_SHA)), flow.phase)
    }

    @Test
    fun aRepeatedOfferDoesNotRestartADownload() {
        val flow = downloading()
        assertEquals(UpdateStep.NONE, flow.offer(build(), requested = true))
        assertTrue(flow.phase is UpdatePhase.Downloading)
    }

    @Test
    fun aRepeatedRequestForAReadyBuildInstallsIt() {
        val flow = downloading()
        flow.downloaded(null)
        assertEquals(UpdateStep.NONE, flow.offer(build(), requested = false))
        assertEquals(UpdateStep.INSTALL, flow.offer(build(), requested = true))
    }

    @Test
    fun anOlderMacDoesNotReplaceANewerOffer() {
        val flow = PhoneUpdateFlow(installedVersionCode = 100)
        flow.offer(build(versionCode = 300), requested = false)

        flow.offer(build(versionCode = 200, sha256 = OTHER_SHA, peerId = OTHER_MAC), requested = false)
        assertEquals(UpdatePhase.Available(build(versionCode = 300)), flow.phase)

        flow.offer(build(versionCode = 50, sha256 = OTHER_SHA, peerId = OTHER_MAC), requested = false)
        assertEquals(UpdatePhase.Available(build(versionCode = 300)), flow.phase)
    }

    @Test
    fun theOfferingMacGoingBackToAnOlderBuildWithdrawsTheOffer() {
        val flow = PhoneUpdateFlow(installedVersionCode = 100)
        flow.offer(build(), requested = false)
        flow.offer(build(versionCode = 100, sha256 = OTHER_SHA), requested = false)
        assertEquals(UpdatePhase.Idle, flow.phase)
    }

    @Test
    fun cancellingOrLosingTheDownload() {
        val cancelled = downloading()
        cancelled.cancelDownload()
        assertEquals(UpdatePhase.Available(build()), cancelled.phase)
        assertEquals(false, cancelled.isDownload(TRANSFER))

        val lost = downloading()
        lost.downloadFailed(UpdateFailure.DOWNLOAD_FAILED)
        assertEquals(UpdatePhase.Failed(build(), UpdateFailure.DOWNLOAD_FAILED), lost.phase)
    }

    @Test
    fun progressIsKeptForTheScreen() {
        val flow = downloading()
        flow.progress(400)
        assertEquals(400L, (flow.phase as UpdatePhase.Downloading).received)
    }

    @Test
    fun cancellingTheSystemPromptKeepsTheFile() {
        val flow = downloading()
        flow.downloaded(null)
        flow.installing()
        assertEquals(UpdateState.INSTALLING, flow.stateFor(200))

        flow.installFailed(UpdateFailure.INSTALL_CANCELLED)
        assertEquals(UpdatePhase.Ready(build(), UpdateFailure.INSTALL_CANCELLED), flow.phase)
        assertEquals("install_cancelled", flow.errorCode)

        flow.installing()
        flow.installFailed(UpdateFailure.NO_SPACE)
        assertEquals(UpdatePhase.Failed(build(), UpdateFailure.NO_SPACE), flow.phase)
    }

    @Test
    fun aSystemPromptLeavesTheUpdateReady() {
        val flow = downloading()
        flow.downloaded(null)
        flow.installing()
        flow.awaitingUser()
        assertEquals(UpdatePhase.Ready(build()), flow.phase)
    }

    @Test
    fun dismissingHidesAFailureUntilTheNextOffer() {
        val flow = downloading()
        flow.downloaded(UpdateFailure.PACKAGE_MISMATCH)
        flow.dismiss()
        assertEquals(UpdatePhase.Idle, flow.phase)
        flow.offer(build(), requested = false)
        assertEquals(UpdatePhase.Available(build()), flow.phase)
    }

    @Test
    fun aStagedFileSurvivesARestartOnlyWhileItIsNewer() {
        assertEquals(
            UpdatePhase.Ready(build()),
            PhoneUpdateFlow(installedVersionCode = 100, staged = build()).phase
        )
        assertEquals(UpdatePhase.Idle, PhoneUpdateFlow(installedVersionCode = 200, staged = build()).phase)
    }

    @Test
    fun theStagedBuildIsTheOneStillWanted() {
        val flow = downloading()
        assertNull(flow.stagedBuild)
        flow.downloaded(null)
        assertEquals(build(), flow.stagedBuild)
        flow.installing()
        assertEquals(build(), flow.stagedBuild)
        flow.installFailed(UpdateFailure.NO_SPACE)
        assertEquals(build(), flow.stagedBuild)
        flow.offer(build(versionCode = 201, sha256 = OTHER_SHA), requested = false)
        assertNull(flow.stagedBuild)
    }
}
