package com.benton.izukijs.firmware.esp

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private fun image(size: Int = 5000, target: EspFlashTarget = EspFlashTarget.APP_AT_0X10000): EspFirmwareImage =
    (EspFirmwareImage.validate(s3Image(size), target) as EspFirmwareImage.Result.Ok).image

private inline fun expectKind(kind: EspFlashException.Kind, block: () -> Unit) {
    try {
        block()
        fail("expected $kind")
    } catch (error: EspFlashException) {
        assertEquals(kind, error.kind)
    }
}

class EspFlasherTest {
    @Test
    fun fullFlashWritesBytesAndVerifies() {
        val rom = FakeRom()
        val flasher = EspFlasher(rom)
        val image = image()
        flasher.connect()
        assertEquals(4, flasher.statusLength)
        val report = flasher.identify()
        assertEquals(EspChipDecision.Accepted(EspChip.ESP32S3), report.decision)
        val progress = mutableListOf<Long>()
        flasher.write(image, onProgress = { written, _ -> progress += written })
        assertEquals(image.md5, flasher.verify(image))
        assertArrayEquals(image.bytes, rom.flash.copyOfRange(0x10000, 0x10000 + image.bytes.size))
        assertEquals(4L * 1024 * 1024, rom.setParamsSize)
        assertEquals(image.size, rom.beginEraseSize)
        assertEquals(0x10000L, rom.beginOffset)
        assertEquals(0x400, rom.beginBlockSize)
        assertEquals(5, rom.beginBlocks)
        assertEquals(20, rom.beginPayloadSize)
        assertEquals(listOf(0, 1, 2, 3, 4), rom.writtenSequences)
        assertEquals(listOf(0L, 1024L, 2048L, 3072L, 4096L, 5000L), progress)
        // 最后一块之后的填充为 0xFF
        assertTrue(rom.flash.copyOfRange(0x10000 + 5000, 0x10000 + 5120).all { it == 0xFF.toByte() })
        // 首轮不复位
        assertTrue(rom.lines.isEmpty())
    }

    @Test
    fun partialReadsAndNoiseAreHandled() {
        val rom = FakeRom().apply {
            maxChunk = 1
            statusLength = 2
            noise("ESP-ROM:esp32s3-20210327\r\nwaiting for download\r\n")
        }
        val flasher = EspFlasher(rom)
        val image = image(3000)
        flasher.connect()
        assertEquals(2, flasher.statusLength)
        assertTrue(flasher.identify().decision is EspChipDecision.Accepted)
        flasher.write(image)
        assertEquals(image.md5, flasher.verify(image))
    }

    @Test
    fun syncRetriesThenResetsIntoBootloader() {
        val rom = FakeRom().apply { ignoreSyncs = EspRom.SYNC_TRIES_PER_ATTEMPT + 2 }
        val attempts = mutableListOf<Int>()
        EspFlasher(rom).connect { attempts += it }
        assertEquals(listOf(0, 1), attempts)
        // 第二轮前走 USB-Serial/JTAG 进下载模式时序，最后释放两线。
        assertEquals(
            listOf(false to false, true to false, true to true, false to true, false to false),
            rom.lines,
        )
    }

    @Test
    fun noSyncAfterAllAttempts() {
        val rom = FakeRom().apply { ignoreSyncs = Int.MAX_VALUE }
        expectKind(EspFlashException.Kind.NO_SYNC) { EspFlasher(rom).connect() }
        assertEquals(EspRom.CONNECT_ATTEMPTS * EspRom.SYNC_TRIES_PER_ATTEMPT, rom.commands.size)
    }

    @Test
    fun blockErrorIsRetried() {
        val rom = FakeRom().apply { failBlocks[2] = 2 }
        val flasher = EspFlasher(rom)
        val image = image()
        flasher.connect()
        flasher.write(image)
        assertEquals(image.md5, flasher.verify(image))
        assertEquals(7, rom.commands.count { it == EspRom.OP_FLASH_DATA })
    }

    @Test
    fun blockFailingThreeTimesAborts() {
        val rom = FakeRom().apply { silentBlocks[1] = 3 }
        val flasher = EspFlasher(rom)
        flasher.connect()
        expectKind(EspFlashException.Kind.TIMEOUT) { flasher.write(image()) }
        assertEquals(listOf(0), rom.writtenSequences)
    }

    @Test
    fun md5MismatchFails() {
        val rom = FakeRom().apply { corruptMd5 = true }
        val flasher = EspFlasher(rom)
        val image = image()
        flasher.connect()
        flasher.write(image)
        expectKind(EspFlashException.Kind.MD5_MISMATCH) { flasher.verify(image) }
    }

    @Test
    fun cancelStopsBetweenBlocks() {
        val rom = FakeRom()
        val flasher = EspFlasher(rom)
        flasher.connect()
        var calls = 0
        expectKind(EspFlashException.Kind.CANCELLED) { flasher.write(image(), cancelled = { ++calls > 2 }) }
        assertEquals(listOf(0, 1), rom.writtenSequences)
    }

    @Test
    fun secureDownloadModeIsDetected() {
        val rom = FakeRom().apply {
            securityFlags = EspSecurityInfo.FLAG_SECURE_DOWNLOAD_ENABLE
            readRegFails = true
        }
        val flasher = EspFlasher(rom)
        flasher.connect()
        assertEquals(EspChipDecision.SecureDownload, flasher.identify().decision)
    }

    @Test
    fun missingSecurityInfoIsUnknown() {
        val rom = FakeRom().apply { securityFails = true }
        val flasher = EspFlasher(rom)
        flasher.connect()
        assertEquals(EspChipDecision.Unknown, flasher.identify().decision)
    }

    @Test
    fun disconnectSurfacesAsIo() {
        val rom = FakeRom()
        val flasher = EspFlasher(rom)
        flasher.connect()
        rom.disconnected = true
        expectKind(EspFlashException.Kind.IO) { flasher.identify() }
    }

    @Test
    fun clearsForceDownloadBootBeforeReset() {
        val rom = FakeRom()
        val flasher = EspFlasher(rom)
        flasher.connect()
        assertTrue(flasher.clearForceDownloadBoot())
        assertEquals(
            listOf(Triple(EspRom.S3_RTC_CNTL_OPTION1_REG, 0L, EspRom.S3_FORCE_DOWNLOAD_BOOT_MASK)),
            rom.writeRegs,
        )
    }

    @Test
    fun hardResetPulsesRtsWithDtrReleased() {
        val rom = FakeRom()
        EspFlasher(rom).hardReset()
        assertEquals(listOf(false to true, false to false), rom.lines)
    }
}

private class FakeGateway(private val rom: FakeRom) : EspDeviceGateway {
    var appearAfterPolls = 0
    var polls = 0
    var granted = false
    var grant = true
    var permissionRequests = 0
    var openFails = false
    var opens = 0
    var closes = 0

    override fun find(): Any? = if (polls++ >= appearAfterPolls) "esp" else null
    override fun hasPermission(device: Any): Boolean = granted
    override suspend fun requestPermission(device: Any): Boolean {
        permissionRequests++
        granted = grant
        return grant
    }
    override fun open(device: Any): EspTransport? {
        opens++
        return if (openFails) null else rom
    }
    override fun close(transport: EspTransport) {
        closes++
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class EspFlashWorkflowTest {
    @Test
    fun fullSequenceVisitsEveryStage() = runTest {
        val rom = FakeRom()
        val gateway = FakeGateway(rom).apply { appearAfterPolls = 3 }
        val workflow = EspFlashWorkflow(gateway, StandardTestDispatcher(testScheduler))
        val seen = mutableListOf<EspFlashStage>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { workflow.stage.collect { seen += it } }
        val image = image()

        assertTrue(workflow.connect())
        assertEquals(1, gateway.permissionRequests)
        assertTrue(workflow.stage.value is EspFlashStage.ReadyToConfirm)
        // 未完成第一步确认时不写入
        assertFalse(workflow.flash(image))
        assertTrue(rom.writtenSequences.isEmpty())
        assertTrue(workflow.arm())
        assertTrue(workflow.flash(image))
        val done = workflow.stage.value as EspFlashStage.Done
        assertEquals(image.md5, done.md5)
        assertTrue(done.resetSent)
        assertEquals(1, gateway.closes)

        val kinds = seen.map { it::class }.distinct()
        assertEquals(
            listOf(
                EspFlashStage.Idle::class,
                EspFlashStage.Detecting::class,
                EspFlashStage.AwaitingPermission::class,
                EspFlashStage.Syncing::class,
                EspFlashStage.Identifying::class,
                EspFlashStage.ReadyToConfirm::class,
                EspFlashStage.Writing::class,
                EspFlashStage.Verifying::class,
                EspFlashStage.Resetting::class,
                EspFlashStage.Done::class,
            ),
            kinds,
        )
        val writes = seen.filterIsInstance<EspFlashStage.Writing>()
        assertEquals(image.size, writes.last().written)
        assertEquals(listOf(false to true, false to false), rom.lines)
    }

    @Test
    fun noDeviceTimesOut() = runTest {
        val gateway = FakeGateway(FakeRom()).apply { appearAfterPolls = Int.MAX_VALUE }
        val workflow = EspFlashWorkflow(gateway, StandardTestDispatcher(testScheduler), detectTimeoutMs = 2_000)
        assertFalse(workflow.connect())
        assertEquals(EspFlashStage.Failed(EspFlashError.NO_DEVICE), workflow.stage.value)
        assertEquals(4, gateway.polls)
    }

    @Test
    fun permissionDeniedAndOpenFailure() = runTest {
        val denied = FakeGateway(FakeRom()).apply { grant = false }
        val first = EspFlashWorkflow(denied, StandardTestDispatcher(testScheduler))
        assertFalse(first.connect())
        assertEquals(EspFlashStage.Failed(EspFlashError.PERMISSION_DENIED), first.stage.value)
        assertEquals(0, denied.opens)

        val broken = FakeGateway(FakeRom()).apply { granted = true; openFails = true }
        val second = EspFlashWorkflow(broken, StandardTestDispatcher(testScheduler))
        assertFalse(second.connect())
        assertEquals(EspFlashStage.Failed(EspFlashError.OPEN_FAILED), second.stage.value)
    }

    @Test
    fun rejectedChipNeverReachesConfirm() = runTest {
        val rom = FakeRom().apply { securityChipId = 5; magic = 0x1B31506F }
        val gateway = FakeGateway(rom).apply { granted = true }
        val workflow = EspFlashWorkflow(gateway, StandardTestDispatcher(testScheduler))
        assertFalse(workflow.connect())
        assertEquals(EspFlashStage.Failed(EspFlashError.CHIP_UNSUPPORTED, "ESP32-C3"), workflow.stage.value)
        assertFalse(workflow.arm())
        assertEquals(1, gateway.closes)

        val encrypted = FakeGateway(FakeRom().apply { cryptCount = 1 }).apply { granted = true }
        val second = EspFlashWorkflow(encrypted, StandardTestDispatcher(testScheduler))
        assertFalse(second.connect())
        assertEquals(EspFlashStage.Failed(EspFlashError.FLASH_ENCRYPTION), second.stage.value)
    }

    @Test
    fun md5MismatchEndsInFailure() = runTest {
        val rom = FakeRom().apply { corruptMd5 = true }
        val gateway = FakeGateway(rom).apply { granted = true }
        val workflow = EspFlashWorkflow(gateway, StandardTestDispatcher(testScheduler))
        assertTrue(workflow.connect())
        workflow.arm()
        assertFalse(workflow.flash(image()))
        val failed = workflow.stage.value as EspFlashStage.Failed
        assertEquals(EspFlashError.MD5_MISMATCH, failed.error)
        // 校验失败不复位，板子留在下载模式便于重刷
        assertTrue(rom.lines.isEmpty())
        assertEquals(1, gateway.closes)
    }

    @Test
    fun syncTimeoutAndUnplugMapToErrors() = runTest {
        val silent = FakeGateway(FakeRom().apply { ignoreSyncs = Int.MAX_VALUE }).apply { granted = true }
        val first = EspFlashWorkflow(silent, StandardTestDispatcher(testScheduler))
        assertFalse(first.connect())
        assertEquals(EspFlashError.NO_SYNC, (first.stage.value as EspFlashStage.Failed).error)

        val rom = FakeRom()
        val gateway = FakeGateway(rom).apply { granted = true }
        val second = EspFlashWorkflow(gateway, StandardTestDispatcher(testScheduler))
        assertTrue(second.connect())
        second.arm()
        rom.disconnected = true
        assertFalse(second.flash(image()))
        assertEquals(EspFlashError.IO, (second.stage.value as EspFlashStage.Failed).error)
    }

    @Test
    fun cancelWhileDetectingAndWhileReady() = runTest {
        val gateway = FakeGateway(FakeRom()).apply { appearAfterPolls = Int.MAX_VALUE }
        val workflow = EspFlashWorkflow(gateway, StandardTestDispatcher(testScheduler))
        val job = launch { workflow.connect() }
        testScheduler.advanceTimeBy(1_200)
        workflow.cancel()
        advanceUntilIdle()
        job.join()
        assertEquals(EspFlashStage.Failed(EspFlashError.CANCELLED), workflow.stage.value)

        val ready = FakeGateway(FakeRom()).apply { granted = true }
        val second = EspFlashWorkflow(ready, StandardTestDispatcher(testScheduler))
        assertTrue(second.connect())
        second.cancel()
        assertEquals(EspFlashStage.Failed(EspFlashError.CANCELLED), second.stage.value)
        assertFalse(second.flash(image()))
        assertEquals(1, ready.closes)
    }

    @Test
    fun cancelledCoroutineStillClosesTransport() = runTest {
        // 页面销毁时 viewModelScope 被取消：必须关闭 USB 通道，而不是只抛出 CancellationException。
        val gateway = FakeGateway(FakeRom()).apply { granted = true }
        val workflow = EspFlashWorkflow(gateway, StandardTestDispatcher(testScheduler))
        assertTrue(workflow.connect())
        workflow.arm()
        // UNDISPATCHED：同步跑到 withContext(io) 挂起处，此时取消即「写入途中页面销毁」。
        val job = launch(start = CoroutineStart.UNDISPATCHED) { workflow.flash(image()) }
        assertTrue(workflow.stage.value is EspFlashStage.Writing)
        job.cancel()
        advanceUntilIdle()
        assertTrue(job.isCancelled)
        assertEquals(1, gateway.closes)
        assertEquals(EspFlashStage.Failed(EspFlashError.CANCELLED), workflow.stage.value)
    }

    @Test
    fun disarmRequiresFreshFirstStep() = runTest {
        val gateway = FakeGateway(FakeRom()).apply { granted = true }
        val workflow = EspFlashWorkflow(gateway, StandardTestDispatcher(testScheduler))
        assertTrue(workflow.connect())
        workflow.arm()
        workflow.disarm()
        assertFalse(workflow.flash(image()))
        assertEquals(false, (workflow.stage.value as EspFlashStage.ReadyToConfirm).armed)
    }
}
