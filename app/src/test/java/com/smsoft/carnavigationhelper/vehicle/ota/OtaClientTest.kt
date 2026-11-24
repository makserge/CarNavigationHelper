package com.smsoft.carnavigationhelper.vehicle.ota

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The OTA session against the fake adapter of the contract (OtaTestSupport.kt). Real time with tiny timeouts
class OtaClientTest {
    private val timeouts = OtaTimeouts(
        beginMs = 400, finishMs = 400, shortMs = 150, ackStallMs = 60, totalMs = 6_000, resumeWindowMs = 800,
        retryDelayMs = 5, bootWaitMs = 1_500, confirmMs = 600, pollMs = 5, nakQuietMs = 30, maxStalls = 6,
        connectRetryDelayMs = 5, settleMs = 1_000, finishRetryDelayMs = 20,
    )

    private fun client(fake: FakeOtaAdapter, t: OtaTimeouts = timeouts) = OtaClient(fake, t)

    private fun run(fake: FakeOtaAdapter, pkg: OtaPackage, t: OtaTimeouts = timeouts): OtaOutcome =
        runBlocking { client(fake, t).run(pkg) }

    private fun failed(o: OtaOutcome): OtaOutcome.Failed = o as OtaOutcome.Failed

    @Test
    fun happyPathInstallsConfirmsAndReportsUpdated() {
        val pkg = PackageBuilder.pkg(imageLen = 10_000)
        val fake = FakeOtaAdapter()
        val c = client(fake)
        val outcome = runBlocking { c.run(pkg) }
        assertEquals(OtaOutcome.Updated(2, "0.2.0-test"), outcome)
        assertArrayEquals(pkg.image, fake.flashed)
        assertTrue(fake.finished)
        assertEquals(1, fake.rebootCount)
        assertEquals(2L, fake.running)
        assertFalse(fake.pending)
        assertFalse(fake.linkUp)
        val p = c.progress.value
        assertEquals(OtaPhase.DONE, p.phase)
        assertEquals(10_000L, p.ackedBytes)
        assertEquals(100, p.percent)
        assertEquals(outcomeOf(p), outcome)
    }

    private fun outcomeOf(p: OtaProgress) = p.outcome

    @Test
    fun contractVectorPackageGoesThrough() {
        val pkg = (OtaPackageParser.parse(PackageBuilder.CONTRACT_VECTOR) as OtaParse.Ok).pkg
        val fake = FakeOtaAdapter()
        assertEquals(OtaOutcome.Updated(2, "0.2.0-test"), run(fake, pkg))
        assertArrayEquals(pkg.image, fake.flashed)
        assertEquals(1, fake.chunksAccepted) // 64 bytes: one chunk
    }

    @Test
    fun seqNumbersCountChunksFromZero() {
        // 5 full chunks + a partial one: 234 * 5 + 30
        val pkg = PackageBuilder.pkg(imageLen = 234 * 5 + 30)
        val fake = FakeOtaAdapter()
        var seqAtFinish = -1
        fake.onFinish = { seqAtFinish = fake.nextSeq }
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertEquals(6, fake.chunksAccepted)
        assertEquals(6, seqAtFinish)
    }

    @Test
    fun smallerMtuUsesSmallerChunks() {
        val pkg = PackageBuilder.pkg(imageLen = 2_000)
        val fake = FakeOtaAdapter(mtu = 200)
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertEquals((2_000 + 186) / 187, fake.chunksAccepted) // chunk_max = 200 - 3 - 10
    }

    @Test
    fun mtuBelowTheBeginSizeIsRefused() {
        val fake = FakeOtaAdapter(mtu = 150)
        val o = failed(run(fake, PackageBuilder.pkg()))
        assertEquals(OtaProblem.MTU_TOO_SMALL, o.problem)
        assertEquals(0, fake.beginCount)
    }

    @Test
    fun resumesAfterDisconnectAtSeveralOffsets() {
        val len = 20_000
        // inside a chunk run, on an ACK step, right after the first chunk, in the last chunk, at the very end
        for (cut in listOf(1L, 234L, 4096L, 8192L, 9_999L, 19_900L, 20_000L)) {
            val pkg = PackageBuilder.pkg(imageLen = len)
            val fake = FakeOtaAdapter()
            fake.cutLinkAfterOffset += cut
            val c = client(fake)
            val outcome = runBlocking { c.run(pkg) }
            assertEquals("cut at $cut", OtaOutcome.Updated(2, "0.2.0-test"), outcome)
            assertArrayEquals("cut at $cut", pkg.image, fake.flashed)
            assertTrue("cut at $cut: second BEGIN is the resume", fake.beginCount >= 2)
            assertTrue("cut at $cut: counted", c.progress.value.resumes >= 1)
        }
    }

    @Test
    fun resumeNeedsSeveralReconnectsWhenTheLinkIsSlowToReturn() {
        val pkg = PackageBuilder.pkg(imageLen = 9_000)
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterOffset += 4_500L
        // the link comes back only after four failed attempts
        fake.onLinkDropped = { fake.connectFailures = 4 }
        val outcome = run(fake, pkg)
        assertTrue(outcome is OtaOutcome.Updated)
        assertTrue(fake.connectCount >= 6)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun twoDisconnectsInOneTransfer() {
        val pkg = PackageBuilder.pkg(imageLen = 15_000)
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterOffset += setOf(3_000L, 11_000L)
        val c = client(fake)
        assertTrue(runBlocking { c.run(pkg) } is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
        assertEquals(2, c.progress.value.resumes)
    }

    @Test
    fun resumeFailsWhenTheDeviceSessionExpired() {
        val pkg = PackageBuilder.pkg(imageLen = 9_000)
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterOffset += 2_000L
        // the device idle timeout kills the paused session; the window is closed by then as well
        fake.onLinkDropped = {
            fake.expireSession()
            fake.windowOpen = false
        }
        val outcome = run(fake, pkg)
        assertEquals(OtaProblem.WINDOW_CLOSED, failed(outcome).problem)
    }

    @Test
    fun giveUpWhenTheLinkNeverReturns() {
        val pkg = PackageBuilder.pkg(imageLen = 9_000)
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterOffset += 2_000L
        fake.onLinkDropped = { fake.connectFailures = 1_000_000 }
        val outcome = run(fake, pkg)
        assertEquals(OtaProblem.LINK_LOST, failed(outcome).problem)
    }

    @Test
    fun droppedChunkIsResentAfterTheGapNak() {
        val pkg = PackageBuilder.pkg(imageLen = 6_000)
        val fake = FakeOtaAdapter()
        fake.dropOffsets += 468L // the third chunk
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun droppedLastChunkIsFoundByTheStatusProbe() {
        val len = 234 * 3
        val pkg = PackageBuilder.pkg(imageLen = len)
        val fake = FakeOtaAdapter()
        fake.dropOffsets += 468L // nothing follows it: no gap NAK, no ACK
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun lostAckIsCoveredByTheProbe() {
        val pkg = PackageBuilder.pkg(imageLen = 9_000)
        val fake = FakeOtaAdapter()
        fake.dropAckAt += setOf(4_212L, 9_000L) // the ACK of the 4096 crossing and the final one
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun duplicatedChunkIsIgnored() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.dupOffsets += 234L
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
        assertEquals((3_000 + 233) / 234, fake.chunksAccepted)
    }

    @Test
    fun outOfOrderChunksAreRecovered() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.swapOffsets += 234L // arrives after the next one: a gap, then a duplicate
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun corruptedChunkIsResentAfterTheCrcNak() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.corruptOffsets += 702L
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun manyFaultsAtOnce() {
        val pkg = PackageBuilder.pkg(imageLen = 30_000)
        val fake = FakeOtaAdapter()
        fake.dropOffsets += setOf(234L * 7, 234L * 50)
        fake.corruptOffsets += 234L * 20
        fake.dupOffsets += 234L * 30
        fake.swapOffsets += 234L * 40
        fake.cutLinkAfterOffset += 15_000L
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun rejectedSignatureFailsCleanly() {
        val pkg = PackageBuilder.pkg()
        val fake = FakeOtaAdapter()
        fake.verifySignature = { false }
        val o = failed(run(fake, pkg))
        assertEquals(OtaProblem.SIGNATURE, o.problem)
        assertEquals(OtaErr.SIGNATURE, o.code)
        assertEquals(0, fake.chunksAccepted)
        assertEquals(0, fake.rebootCount)
        assertFalse(fake.linkUp)
        assertFalse(o.newImageMayRun)
    }

    @Test
    fun unknownKeyAndOtherHeaderRefusals() {
        val fake = FakeOtaAdapter()
        fake.trustedKeys = setOf(0xF2)
        assertEquals(OtaProblem.KEY_UNKNOWN, failed(run(fake, PackageBuilder.pkg(keyId = 0xF1))).problem)
    }

    @Test
    fun deviceRefusalCodesAreMappedAndNothingIsSent() {
        val table = mapOf(
            OtaErr.BUS_ACTIVE to OtaProblem.BUS_ACTIVE,
            OtaErr.V12_RUNNING to OtaProblem.V12_RUNNING,
            OtaErr.V12_LOW to OtaProblem.V12_LOW,
            OtaErr.LINK_NOT_SECURE to OtaProblem.LINK_NOT_SECURE,
            OtaErr.BUSY to OtaProblem.BUSY,
            OtaErr.NO_KEYS to OtaProblem.NO_KEYS,
            OtaErr.FLASH to OtaProblem.FLASH,
            OtaErr.TX_ENABLED to OtaProblem.TX_ENABLED,
            OtaErr.MOCK_MISMATCH to OtaProblem.MOCK_MISMATCH,
        )
        for ((code, problem) in table) {
            val fake = FakeOtaAdapter()
            fake.beginError = code
            val o = failed(run(fake, PackageBuilder.pkg()))
            assertEquals("0x" + code.toString(16), problem, o.problem)
            assertEquals(code, o.code)
            assertEquals(0, fake.chunksAccepted)
        }
    }

    @Test
    fun preflightRefusalsNeverTouchTheAdapter() {
        val closed = FakeOtaAdapter(windowOpen = false).also { it.state = OtaState.DISABLED }
        assertEquals(OtaProblem.WINDOW_CLOSED, failed(run(closed, PackageBuilder.pkg())).problem)
        assertEquals(0, closed.beginCount)
        assertEquals(OtaProblem.NOT_NEWER, failed(run(FakeOtaAdapter(running = 5), PackageBuilder.pkg(version = 4))).problem)
        assertEquals(OtaProblem.NOT_NEWER, failed(run(FakeOtaAdapter(minVersion = 9), PackageBuilder.pkg(version = 9))).problem)
        assertEquals(OtaProblem.BOARD_MISMATCH, failed(run(FakeOtaAdapter(board = 2), PackageBuilder.pkg(board = 1))).problem)
        assertEquals(OtaProblem.NO_KEYS, failed(run(FakeOtaAdapter(keys = false), PackageBuilder.pkg())).problem)
        assertEquals(OtaProblem.INTERLOCK, failed(run(FakeOtaAdapter(interlockOk = false), PackageBuilder.pkg())).problem)
    }

    @Test
    fun connectProblemsAreReported() {
        for (p in listOf(OtaProblem.NOT_PAIRED, OtaProblem.BLUETOOTH_OFF, OtaProblem.PERMISSION_MISSING, OtaProblem.SERVICE_MISSING, OtaProblem.LINK_NOT_SECURE)) {
            val fake = FakeOtaAdapter()
            fake.refuseConnectProblem = p
            assertEquals(p, failed(run(fake, PackageBuilder.pkg())).problem)
        }
    }

    @Test
    fun rollbackAtBootIsDetected() {
        val pkg = PackageBuilder.pkg(imageLen = 2_000, version = 7)
        val fake = FakeOtaAdapter(running = 3)
        fake.bootOutcome = BootOutcome.ROLLBACK_AT_BOOT
        val o = run(fake, pkg)
        assertEquals(OtaOutcome.RolledBack(3), o)
        assertEquals(3L, fake.running)
    }

    @Test
    fun rollbackWhileOnTrialIsDetected() {
        val pkg = PackageBuilder.pkg(imageLen = 2_000, version = 7)
        val fake = FakeOtaAdapter(running = 3)
        fake.bootOutcome = BootOutcome.ROLLBACK_WHILE_PENDING
        fake.infoReadsToConfirm = 3
        assertEquals(OtaOutcome.RolledBack(3), run(fake, pkg))
    }

    @Test
    fun newImageThatNeverConfirmsIsReportedUnconfirmed() {
        val pkg = PackageBuilder.pkg(imageLen = 2_000, version = 7)
        val fake = FakeOtaAdapter(running = 3)
        fake.bootOutcome = BootOutcome.NEVER_CONFIRMS
        assertEquals(OtaOutcome.Unconfirmed(7), run(fake, pkg))
    }

    @Test
    fun adapterThatNeverComesBackIsNotConfirmed() {
        val pkg = PackageBuilder.pkg(imageLen = 2_000)
        val fake = FakeOtaAdapter()
        fake.connectFailuresAfterReboot = 1_000_000
        val o = failed(run(fake, pkg, timeouts.copy(bootWaitMs = 200)))
        assertEquals(OtaProblem.NOT_CONFIRMED, o.problem)
        assertTrue(o.newImageMayRun)
    }

    @Test
    fun slowRebootIsWaitedFor() {
        val pkg = PackageBuilder.pkg(imageLen = 2_000)
        val fake = FakeOtaAdapter()
        fake.connectFailuresAfterReboot = 30
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
    }

    @Test
    fun linkLostWhileFinishingStillCompletes() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterFinishProcessed = true // FINISH ran, the RESP and the link are lost
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun noAnswerToBeginIsAnError() {
        val fake = FakeOtaAdapter()
        fake.muteBegin = true
        assertEquals(OtaProblem.NO_RESPONSE, failed(run(fake, PackageBuilder.pkg(), timeouts.copy(beginMs = 80))).problem)
    }

    @Test
    fun busActivityDuringTheTransferStopsIt() {
        val pkg = PackageBuilder.pkg(imageLen = 9_000)
        val fake = FakeOtaAdapter()
        fake.busActiveAtOffset = 3_000L
        val o = failed(run(fake, pkg))
        assertEquals(OtaProblem.BUS_ACTIVE, o.problem)
        assertEquals(0, fake.rebootCount)
        assertFalse(fake.finished)
    }

    @Test
    fun totalTimeoutStopsAStalledTransfer() {
        val pkg = PackageBuilder.pkg(imageLen = 9_000)
        val fake = FakeOtaAdapter()
        fake.dropAllData = true // every chunk vanishes without a NAK: the probe never helps
        val o = failed(run(fake, pkg, timeouts.copy(totalMs = 300, maxStalls = 1_000)))
        assertEquals(OtaProblem.TIMEOUT_TOTAL, o.problem)
    }

    @Test
    fun stalledTransferGivesUpAfterTheProbesAndResumes() {
        val fake = FakeOtaAdapter()
        fake.dropAllData = true
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 9_000), timeouts.copy(maxStalls = 2, resumeWindowMs = 200)))
        assertTrue(o.problem == OtaProblem.LINK_LOST || o.problem == OtaProblem.DEVICE_ABORTED)
        assertFalse(fake.linkUp)
    }

    @Test
    fun abortSendsAbortAndLeavesTheOldImage() {
        val pkg = PackageBuilder.pkg(imageLen = 200_000)
        val fake = FakeOtaAdapter()
        val c = client(fake)
        runBlocking {
            val job = launch { c.run(pkg) }
            fake.onChunk = { if (it >= 5_000) job.cancel() }
            job.join()
        }
        assertTrue(fake.aborted)
        assertFalse(fake.finished)
        assertEquals(0, fake.rebootCount)
        assertEquals(1L, fake.running)
        assertFalse(fake.linkUp)
        assertEquals(OtaOutcome.Aborted, c.progress.value.outcome)
        assertEquals(OtaPhase.DONE, c.progress.value.phase)
    }

    @Test
    fun abortWhileWaitingForBegin() {
        val fake = FakeOtaAdapter()
        fake.muteBegin = true
        val c = client(fake)
        runBlocking {
            val job = launch { c.run(PackageBuilder.pkg()) }
            fake.onBegin = { job.cancel() }
            job.join()
        }
        assertFalse(fake.linkUp)
        assertEquals(OtaOutcome.Aborted, c.progress.value.outcome)
        // L8: the BEGIN may have been processed although its RESP never came: ABORT is sent anyway
        assertEquals(1, fake.abortCount)
    }

    @Test
    fun probeReadsInfoAndCloses() {
        val fake = FakeOtaAdapter(running = 4)
        val r = runBlocking { client(fake).probe() }
        assertEquals(4L, (r as OtaProbe.Ok).info.runningVersion)
        assertFalse(fake.linkUp)
        val bad = FakeOtaAdapter().also { it.refuseConnectProblem = OtaProblem.NOT_PAIRED }
        assertEquals(OtaProbe.Failed(OtaProblem.NOT_PAIRED), runBlocking { client(bad).probe() })
    }

    @Test
    fun progressEndsAtTheFullSizeWithTheOutcome() {
        val pkg = PackageBuilder.pkg(imageLen = 60_000)
        val fake = FakeOtaAdapter()
        val c = client(fake)
        val outcome = runBlocking { c.run(pkg) }
        val p = c.progress.value
        assertEquals(OtaPhase.DONE, p.phase)
        assertEquals(60_000L, p.ackedBytes)
        assertEquals(60_000L, p.totalBytes)
        assertEquals(outcome, p.outcome)
        assertFalse(p.active)
    }

    // ---- H1: honest outcomes once FINISH has been sent ----

    @Test
    fun lostFinishAnswerIsSettledByInfoAndTheUpdateGoesOn() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.muteFinish = true // processed (READY), the RESP never comes, the link stays up
        assertEquals(OtaOutcome.Updated(2, "0.2.0-test"), run(fake, pkg))
        assertEquals(1, fake.rebootCount)
    }

    @Test
    fun finishThatFailedWithALostAnswerKeepsTheOldFirmware() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.finishHashFails = true
        fake.muteFinish = true
        val o = failed(run(fake, pkg))
        assertEquals(OtaProblem.HASH, o.problem) // from Info last_err
        assertFalse(o.newImageMayRun)
        assertEquals(0, fake.rebootCount)
    }

    @Test
    fun finishRefusalKeepsTheOldFirmware() {
        val fake = FakeOtaAdapter()
        fake.finishHashFails = true
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
        assertEquals(OtaProblem.HASH, o.problem)
        assertEquals(OtaPhase.FINISHING, o.phase)
        assertFalse(o.newImageMayRun)
    }

    @Test
    fun failureAfterFinishSaysTheNewImageMayRun() {
        // FINISHING itself counts: the adapter may have activated the image
        assertTrue(OtaOutcome.Failed(OtaProblem.NO_RESPONSE, 0, OtaPhase.FINISHING).newImageMayRun)
        assertFalse(OtaOutcome.Failed(OtaProblem.NO_RESPONSE, 0, OtaPhase.STREAMING).newImageMayRun)
        // the link is lost during FINISH and never comes back
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterFinishProcessed = true
        fake.onLinkDropped = { fake.connectFailures = 1_000_000 }
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
        assertEquals(OtaProblem.LINK_LOST, o.problem)
        assertTrue(o.newImageMayRun)
    }

    @Test
    fun cancelAfterTheAdapterActivatedTheImageReportsActivated() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.muteFinish = true
        val c = client(fake)
        var cancelOfferedAtFinish: Boolean? = null
        runBlocking {
            val job = launch { c.run(pkg) }
            fake.onFinish = {
                cancelOfferedAtFinish = c.progress.value.cancelAllowed
                job.cancel()
            }
            job.join()
        }
        assertEquals(false, cancelOfferedAtFinish)
        assertTrue(c.progress.value.activationPossible)
        // ABORT in READY is refused (0x0151): the image stays activated and starts at the next reset
        assertEquals(1, fake.abortCount)
        assertEquals(OtaState.READY, fake.state)
        assertEquals(OtaOutcome.Activated(2), c.progress.value.outcome)
        assertFalse(fake.linkUp)
    }

    @Test
    fun cancelWhileTheAdapterRefusedTheImageReportsTheOldFirmware() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.muteFinish = true
        fake.finishHashFails = true
        val c = client(fake)
        runBlocking {
            val job = launch { c.run(pkg) }
            fake.onFinish = { job.cancel() }
            job.join()
        }
        assertEquals(OtaOutcome.Aborted, c.progress.value.outcome)
        assertEquals(1L, fake.running)
    }

    @Test
    fun cancelAfterFinishWithoutAnyAnswerIsNotReportedAsOldFirmware() {
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterFinishProcessed = true
        val c = client(fake)
        runBlocking {
            val job = launch { c.run(pkg) }
            fake.onLinkDropped = {
                fake.connectFailures = 1_000_000 // the adapter can not be read any more
                job.cancel()
            }
            job.join()
        }
        val o = c.progress.value.outcome as OtaOutcome.Failed
        assertEquals(OtaProblem.CANCELLED, o.problem)
        assertTrue(o.newImageMayRun)
    }

    @Test
    fun cancelIsOfferedOnlyBeforeFinish() {
        assertTrue(OtaProgress().cancelAllowed)
        assertTrue(OtaProgress(phase = OtaPhase.STREAMING).cancelAllowed)
        assertTrue(OtaProgress(phase = OtaPhase.RESUMING).cancelAllowed)
        assertTrue(OtaProgress(phase = OtaPhase.FINISH_WAIT).cancelAllowed) // v3: FINISH refused, nothing activated
        assertFalse(OtaProgress(phase = OtaPhase.RESUMING, activationPossible = true).cancelAllowed)
        for (p in listOf(OtaPhase.FINISHING, OtaPhase.REBOOTING, OtaPhase.RECONNECTING, OtaPhase.CONFIRMING, OtaPhase.DONE)) {
            assertFalse(p.name, OtaProgress(phase = p).cancelAllowed)
        }
    }

    @Test
    fun activatedImageThatIsNeverRestartedIsReportedActivated() {
        val fake = FakeOtaAdapter()
        fake.ignoreReboot = true
        val o = run(fake, PackageBuilder.pkg(imageLen = 2_000), timeouts.copy(bootWaitMs = 300))
        assertEquals(OtaOutcome.Activated(2), o)
        assertEquals(OtaState.READY, fake.state)
        assertEquals(1L, fake.running)
    }

    // ---- M1: chunk size from the MTU, the firmware reports 234 whatever it is ----

    @Test
    fun chunkIsClampedToTheMtuAlthoughTheDeviceReports234() {
        for (mtu in listOf(196, 200, 230, 246)) {
            val pkg = PackageBuilder.pkg(imageLen = 3_000)
            val fake = FakeOtaAdapter(mtu = mtu)
            fake.reportChunkMax = 234 // a v2 device: the constant whatever the MTU
            assertEquals("mtu $mtu", OtaOutcome.Updated(2, "0.2.0-test"), run(fake, pkg))
            assertEquals("mtu $mtu", 0, fake.writesCutByMtu)
            val chunk = mtu - 3 - 10
            assertEquals("mtu $mtu", (3_000 + chunk - 1) / chunk, fake.chunksAccepted)
        }
    }

    @Test
    fun mtuRefusalOfBeginShowsTheMtuNotTheCode() {
        val fake = FakeOtaAdapter()
        fake.beginError = OtaErr.BAD_LENGTH
        val o = failed(run(fake, PackageBuilder.pkg()))
        assertEquals(OtaProblem.MTU_TOO_SMALL, o.problem)
        assertEquals(247, o.code)
    }

    // ---- M2: STATUS carries next_seq (v2); BEGIN only after a real reconnect ----

    @Test
    fun statusProbeContinuesWithoutBeginOnAV2Device() {
        val len = 234 * 3
        val pkg = PackageBuilder.pkg(imageLen = len)
        val fake = FakeOtaAdapter()
        fake.dropOffsets += 468L // the last chunk: nothing follows, only the STATUS probe finds it
        fake.onChunk = { fake.interlockOk = false } // from now on a BEGIN would be refused (bus not quiet for 30 s)
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertEquals(1, fake.beginCount)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun v1DeviceWithoutNextSeqStillRecovers() {
        val pkg = PackageBuilder.pkg(imageLen = 9_000)
        val fake = FakeOtaAdapter()
        fake.v1Info = true
        fake.dropAckAt += setOf(4_212L, 9_000L)
        fake.dropOffsets += 234L * 30
        assertTrue(run(fake, pkg) is OtaOutcome.Updated)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    // ---- L2: an IDLE STATUS tells why the session ended ----

    @Test
    fun sessionEndedByTheIdleTimeoutIsNamed() {
        val pkg = PackageBuilder.pkg(imageLen = 9_000)
        val fake = FakeOtaAdapter()
        fake.onChunk = {
            if (it >= 3_000 && !fake.dropAllData) {
                fake.dropAllData = true
                fake.expireSession(OtaErr.TIMEOUT_IDLE)
            }
        }
        val o = failed(run(fake, pkg))
        assertEquals(OtaProblem.TIMEOUT_IDLE, o.problem)
        assertEquals(OtaErr.TIMEOUT_IDLE, o.code)
        assertFalse(o.newImageMayRun)
    }

    // ---- M4: the first connection is tried again ----

    @Test
    fun firstConnectionIsRetriedOnPlainFailures() {
        val fake = FakeOtaAdapter()
        fake.connectFailures = 2
        assertTrue(run(fake, PackageBuilder.pkg(imageLen = 2_000)) is OtaOutcome.Updated)
        val gone = FakeOtaAdapter()
        gone.connectFailures = 3
        assertEquals(OtaProblem.CONNECT_FAILED, failed(run(gone, PackageBuilder.pkg(imageLen = 2_000))).problem)
        assertEquals(3, gone.connectCount)
    }

    @Test
    fun probeRetriesALinkThatDropsAtOnce() {
        val fake = FakeOtaAdapter(running = 4)
        fake.connectFailures = 1
        fake.infoReadFailures = 1
        val r = runBlocking { client(fake).probe() }
        assertEquals(4L, (r as OtaProbe.Ok).info.runningVersion)
        assertEquals(3, fake.connectCount)
        // pairing problems are not retried
        val unpaired = FakeOtaAdapter().also { it.refuseConnectProblem = OtaProblem.LINK_NOT_SECURE }
        assertEquals(OtaProbe.Failed(OtaProblem.LINK_NOT_SECURE), runBlocking { client(unpaired).probe() })
        assertEquals(1, unpaired.connectCount)
    }

    // ---- L4: the phone's own busy is kept apart from the adapter's codes ----

    @Test
    fun localBusyWritesAreRetried() {
        val fake = FakeOtaAdapter()
        fake.localBusyWrites = 3
        assertTrue(run(fake, PackageBuilder.pkg(imageLen = 2_000)) is OtaOutcome.Updated)
    }

    // ---- CONTRACT v3: FINISH refused by an interlock ----

    @Test
    fun finishRefusedByBusActivityIsAcceptedOnRetry() {
        val fake = FakeOtaAdapter()
        fake.finishInterlock = OtaErr.BUS_ACTIVE
        fake.finishInterlockTimes = 1 // transient: gone at the next try
        val pkg = PackageBuilder.pkg(imageLen = 3_000)
        assertEquals(OtaOutcome.Updated(2, "0.2.0-test"), run(fake, pkg))
        assertEquals(1, fake.finishRefusals)
        assertEquals(1, fake.rebootCount)
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun finishRefusedPersistentlyFailsClearlyWithTheOldFirmware() {
        val fake = FakeOtaAdapter()
        fake.finishInterlock = OtaErr.V12_RUNNING // refused each time, no EVENT (the tick happens to pass)
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
        assertEquals(OtaProblem.V12_RUNNING, o.problem)
        assertEquals(OtaErr.V12_RUNNING, o.code)
        assertFalse(o.newImageMayRun) // nothing was finalised or activated
        assertEquals(1 + OtaTimeouts().finishRetries, fake.finishRefusals)
        assertEquals(1, fake.abortCount) // the kept session is aborted
        assertFalse(fake.finished)
        assertEquals(0, fake.rebootCount)
    }

    @Test
    fun sessionEndedByAnEventAfterTheFinishRefusal() {
        for (code in listOf(OtaErr.BUS_ACTIVE, OtaErr.V12_LOW, OtaErr.WINDOW_CLOSED, OtaErr.V12_RUNNING)) {
            val fake = FakeOtaAdapter()
            fake.finishInterlock = code
            fake.interlockPersists = true // the next tick ends the session with EVENT(code)
            val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
            assertEquals("0x" + code.toString(16), OtaProblem.fromCode(code), o.problem)
            assertEquals(code, o.code)
            assertFalse(o.newImageMayRun)
            assertEquals(1, fake.finishRefusals)
            assertFalse(fake.finished)
        }
    }

    @Test
    fun cancelWhileFinishIsRefusedKeepsTheOldFirmware() {
        val fake = FakeOtaAdapter()
        fake.finishInterlock = OtaErr.BUS_ACTIVE
        val c = client(fake, timeouts.copy(finishRetryDelayMs = 5_000))
        var during: OtaProgress? = null
        runBlocking {
            val job = launch { c.run(PackageBuilder.pkg(imageLen = 3_000)) }
            while (fake.finishRefusals == 0) kotlinx.coroutines.delay(5)
            kotlinx.coroutines.delay(20)
            during = c.progress.value
            job.cancel()
            job.join()
        }
        assertEquals(OtaPhase.FINISH_WAIT, during!!.phase)
        assertEquals(OtaProblem.BUS_ACTIVE, during!!.blocker)
        assertTrue(during!!.cancelAllowed) // Cancel is offered again: nothing is activated
        assertEquals(OtaOutcome.Aborted, c.progress.value.outcome)
        assertTrue(fake.aborted)
        assertFalse(fake.finished)
    }

    // ---- CONTRACT v3: REBOOT refused or cancelled ----

    @Test
    fun rebootRefusedByAnInterlockIsReportedActivated() {
        val fake = FakeOtaAdapter()
        fake.rebootInterlock = OtaErr.BUS_ACTIVE
        val o = run(fake, PackageBuilder.pkg(imageLen = 2_000))
        assertEquals(OtaOutcome.Activated(2, OtaProblem.BUS_ACTIVE, OtaErr.BUS_ACTIVE), o)
        assertEquals(OtaState.READY, fake.state)
        assertEquals(1L, fake.running)
        assertEquals(0, fake.rebootCount)
    }

    @Test
    fun rebootCancelledByAnEventIsReportedActivated() {
        val fake = FakeOtaAdapter()
        fake.rebootCancelCode = OtaErr.V12_RUNNING
        val o = run(fake, PackageBuilder.pkg(imageLen = 2_000))
        assertEquals(OtaOutcome.Activated(2, OtaProblem.V12_RUNNING, OtaErr.V12_RUNNING), o)
        assertEquals(OtaState.READY, fake.state)
        assertEquals(0, fake.rebootCount)
    }

    // ---- CONTRACT v3: chunk_max follows the MTU, NAK 0x0124 ----

    @Test
    fun v3DeviceReportsTheMtuChunkAndTheClientUsesIt() {
        val fake = FakeOtaAdapter(mtu = 200)
        assertTrue(run(fake, PackageBuilder.pkg(imageLen = 2_000)) is OtaOutcome.Updated)
        assertEquals((2_000 + 186) / 187, fake.chunksAccepted)
    }

    @Test
    fun tooLongChunksAreMadeSmallerOnce() {
        val fake = FakeOtaAdapter()
        fake.reportChunkMax = 234
        fake.enforceChunkMax = 150 // the device enforces less than it said: NAK 0x0124
        val pkg = PackageBuilder.pkg(imageLen = 5_000)
        assertEquals(OtaOutcome.Updated(2, "0.2.0-test"), run(fake, pkg))
        assertArrayEquals(pkg.image, fake.flashed)
    }

    @Test
    fun tooLongChunksTwiceFailClearly() {
        val fake = FakeOtaAdapter()
        fake.reportChunkMax = 234
        fake.enforceChunkMax = 50 // half of 234 is still too long
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 5_000)))
        assertEquals(OtaProblem.CHUNK_SIZE, o.problem)
        assertEquals(OtaErr.CHUNK_LEN, o.code)
        assertFalse(o.newImageMayRun)
    }

    // ---- CONTRACT v3: STATUS at an MTU below 32 ----

    @Test
    fun statusRefusedForTheMtuIsShownAsMtuTooSmall() {
        val fake = FakeOtaAdapter()
        fake.statusMtu = 23
        fake.dropOffsets += 468L // the last chunk is lost: only a STATUS can find it
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 234 * 3)))
        assertEquals(OtaProblem.MTU_TOO_SMALL, o.problem)
        assertEquals(247, o.code)
        assertEquals(0, fake.lastErr) // not an OTA error on the device
    }

    // ---- CONTRACT v3: self-test >= 60 s, rollback at 180 s; the client waits 240 s (virtual time) ----

    private class VirtualTime {
        var t = 0L
    }

    private fun runVirtual(fake: FakeOtaAdapter, pkg: OtaPackage, vt: VirtualTime): OtaOutcome {
        fake.clock = { vt.t }
        val t = OtaTimeouts(retryDelayMs = 1_000, pollMs = 3_000, connectRetryDelayMs = 1_500)
        val c = OtaClient(fake, t, now = { vt.t }, sleep = { ms ->
            vt.t += ms
            kotlinx.coroutines.yield()
        })
        return runBlocking { c.run(pkg) }
    }

    @Test
    fun longSelfTestConfirmingAt170sIsUpdated() {
        val vt = VirtualTime()
        val fake = FakeOtaAdapter(running = 3)
        fake.confirmAfterMs = 170_000
        assertEquals(OtaOutcome.Updated(7, "0.2.0-test"), runVirtual(fake, PackageBuilder.pkg(imageLen = 2_000, version = 7), vt))
        assertTrue(vt.t >= 170_000)
        assertFalse(fake.pending)
    }

    @Test
    fun rollbackAtTheSelfTestDeadlineIsDetected() {
        val vt = VirtualTime()
        val fake = FakeOtaAdapter(running = 3)
        fake.bootOutcome = BootOutcome.ROLLBACK_WHILE_PENDING
        fake.rollbackAfterMs = 180_000
        assertEquals(OtaOutcome.RolledBack(3), runVirtual(fake, PackageBuilder.pkg(imageLen = 2_000, version = 7), vt))
        assertTrue(vt.t >= 180_000)
    }

    @Test
    fun unconfirmedOnlyAfterTheWholeSelfTestWindow() {
        val vt = VirtualTime()
        val fake = FakeOtaAdapter(running = 3)
        fake.bootOutcome = BootOutcome.NEVER_CONFIRMS
        assertEquals(OtaOutcome.Unconfirmed(7), runVirtual(fake, PackageBuilder.pkg(imageLen = 2_000, version = 7), vt))
        assertTrue(vt.t > 240_000)
    }

    // ---- one rule after FINISH: never "old firmware" unless the adapter proves it (second review, H1) ----

    @Test
    fun finishActivatedThenTheAdapterRestartsIntoTheNewImage() {
        for ((boot, expected) in listOf(
            BootOutcome.NEW_CONFIRMS to OtaOutcome.Updated(2, "0.2.0-test"),
            BootOutcome.NEVER_CONFIRMS to OtaOutcome.Unconfirmed(2),
        )) {
            val fake = FakeOtaAdapter()
            fake.bootOutcome = boot
            fake.connectFailuresAfterReboot = 0
            fake.cutLinkAfterFinishProcessed = true // READY, the RESP is lost with the link ...
            fake.onLinkDropped = {
                fake.onLinkDropped = null
                fake.resetAdapter() // ... and the adapter restarts by itself: state DISABLED, last_err 0, new image on trial
            }
            assertEquals(boot.name, expected, run(fake, PackageBuilder.pkg(imageLen = 3_000)))
            assertEquals(2L, fake.running)
        }
    }

    @Test
    fun aThirdVersionAfterFinishIsNeverCalledOldOrRolledBack() {
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterFinishProcessed = true
        fake.onLinkDropped = {
            fake.onLinkDropped = null
            fake.state = OtaState.DISABLED
            fake.running = 9
        }
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
        assertEquals(OtaProblem.OTHER_VERSION, o.problem)
        assertEquals(9, o.code)
        assertTrue(o.newImageMayRun)
    }

    @Test
    fun oldVersionAfterAProvenRefusalKeepsTheOldFirmware() {
        val fake = FakeOtaAdapter()
        fake.finishInterlock = OtaErr.BUS_ACTIVE
        fake.onFinishRefused = {
            fake.onFinishRefused = null
            fake.expireSession(OtaErr.BUS_ACTIVE) // the tick ended the session ...
            fake.dropLink() // ... and the EVENT was lost with the link
        }
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
        assertEquals(OtaProblem.BUS_ACTIVE, o.problem)
        assertFalse(o.newImageMayRun)
        assertFalse(fake.finished)
    }

    @Test
    fun oldVersionWithoutAnyProofAfterFinishMayStillRun() {
        // FINISH failed and the adapter restarted before the phone saw it: old version, DISABLED, last_err 0. That is
        // indistinguishable from "activated, restarted, rolled back": the client must not claim the old firmware
        val fake = FakeOtaAdapter()
        fake.finishHashFails = true
        fake.muteFinish = true
        fake.connectFailuresAfterReboot = 0
        fake.onFinish = { fake.resetAdapter() }
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
        assertTrue(o.newImageMayRun)
        assertEquals(1L, fake.running)
    }

    @Test
    fun eventWhileFinishIsOutstandingIsJudgedFromInfo() {
        val fake = FakeOtaAdapter()
        fake.eventBeforeFinish = OtaErr.BUS_ACTIVE // the session ends right before FINISH is taken
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
        assertEquals(OtaProblem.BUS_ACTIVE, o.problem)
        assertFalse(o.newImageMayRun) // Info: old version, the adapter ended the session with 0x0103
        assertFalse(fake.finished)
    }

    @Test
    fun cancelAfterTheAdapterRestartedIntoTheNewImageIsNotOldFirmware() {
        val fake = FakeOtaAdapter()
        fake.muteFinish = true
        fake.connectFailuresAfterReboot = 0
        val c = client(fake)
        runBlocking {
            val job = launch { c.run(PackageBuilder.pkg(imageLen = 3_000)) }
            fake.onFinish = {
                job.cancel()
                fake.resetAdapter() // activated, then restarted: the new image runs on trial
            }
            job.join()
        }
        assertEquals(OtaOutcome.Unconfirmed(2), c.progress.value.outcome)
    }

    @Test
    fun interruptedRunNeverClaimsTheOldFirmware() {
        assertEquals(OtaProblem.INTERRUPTED, OtaInterrupted.outcome.problem)
        assertTrue(OtaInterrupted.outcome.newImageMayRun)
    }

    // ---- v3.1: 12 V floor 12.2 V for BEGIN / FINISH / REBOOT, a session ends below 12.0 V ----

    @Test
    fun beginBelow12_2VIsRefused() {
        val fake = FakeOtaAdapter()
        fake.v12mV = 12_100
        val o = failed(run(fake, PackageBuilder.pkg()))
        assertEquals(OtaProblem.V12_LOW, o.problem)
        assertEquals(0, fake.chunksAccepted)
    }

    @Test
    fun finishRefusedBetween12_0And12_2VWaitsAndFinishesWhenTheVoltageRecovers() {
        val len = 3_000
        val fake = FakeOtaAdapter()
        fake.v12mV = 12_400
        fake.onChunk = { if (it >= len) fake.v12mV = 12_100 } // the session continues at 12.1 V, FINISH waits
        fake.onFinishRefused = { fake.v12mV = 12_400 }
        assertEquals(OtaOutcome.Updated(2, "0.2.0-test"), run(fake, PackageBuilder.pkg(imageLen = len)))
        assertEquals(1, fake.finishRefusals)
    }

    @Test
    fun finishRefusedAt12_1VPersistentlyKeepsTheOldFirmware() {
        val len = 3_000
        val fake = FakeOtaAdapter()
        fake.v12mV = 12_400
        fake.onChunk = { if (it >= len) fake.v12mV = 12_100 }
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = len)))
        assertEquals(OtaProblem.V12_LOW, o.problem)
        assertFalse(o.newImageMayRun)
        assertEquals(1 + OtaTimeouts().finishRetries, fake.finishRefusals)
        assertFalse(fake.finished)
    }

    @Test
    fun sessionEndsBelow12_0V() {
        val fake = FakeOtaAdapter()
        fake.v12mV = 12_400
        fake.onChunk = { if (it >= 1_500) fake.v12mV = 11_900 }
        val o = failed(run(fake, PackageBuilder.pkg(imageLen = 3_000)))
        assertEquals(OtaProblem.V12_LOW, o.problem)
        assertEquals(OtaErr.V12_LOW, o.code)
        assertFalse(o.newImageMayRun)
    }

    @Test
    fun rebootRefusedBelow12_2VIsActivated() {
        val fake = FakeOtaAdapter()
        fake.v12mV = 12_400
        fake.onFinish = { fake.v12mV = 12_150 }
        assertEquals(OtaOutcome.Activated(2, OtaProblem.V12_LOW, OtaErr.V12_LOW), run(fake, PackageBuilder.pkg(imageLen = 2_000)))
        assertEquals(OtaState.READY, fake.state)
    }

    @Test
    fun rebootCancelledWhenTheVoltageDropsBeforeItRuns() {
        val fake = FakeOtaAdapter()
        fake.v12mV = 12_400
        fake.v12AtRebootExecution = 12_100
        assertEquals(OtaOutcome.Activated(2, OtaProblem.V12_LOW, OtaErr.V12_LOW), run(fake, PackageBuilder.pkg(imageLen = 2_000)))
        assertEquals(OtaState.READY, fake.state)
        assertEquals(1L, fake.running)
    }

    @Test
    fun readyWithoutSessionAfterAReconnectIsActivated() {
        // FINISH ok, the RESP is lost with the link; after the reconnect Info shows READY with the SESSION bit clear
        val fake = FakeOtaAdapter()
        fake.cutLinkAfterFinishProcessed = true
        fake.rebootInterlock = OtaErr.BUS_ACTIVE
        var seen: OtaInfo? = null
        fake.onLinkDropped = { seen = fake.info() }
        assertEquals(OtaOutcome.Activated(2, OtaProblem.BUS_ACTIVE, OtaErr.BUS_ACTIVE), run(fake, PackageBuilder.pkg(imageLen = 2_000)))
        assertEquals(OtaState.READY, seen!!.state)
        assertFalse(seen!!.session)
    }
}
