package com.benton.izukijs.firmware.esp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EspSlipTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun encodeEscapesEndAndEsc() {
        assertArrayEquals(
            bytes(0xC0, 0x01, 0xDB, 0xDC, 0xDB, 0xDD, 0x02, 0xC0),
            EspSlip.encode(bytes(0x01, 0xC0, 0xDB, 0x02)),
        )
    }

    @Test
    fun decoderHandlesBytewiseFeedNoiseAndBackToBackFrames() {
        val decoder = EspSlipDecoder()
        val stream = "boot log\r\n".toByteArray() +
            EspSlip.encode(bytes(0xC0, 0xDB, 0x05)) +
            EspSlip.encode(bytes(0x07))
        val frames = stream.toList().mapNotNull { decoder.offer(it.toInt()) }
        assertEquals(2, frames.size)
        assertArrayEquals(bytes(0xC0, 0xDB, 0x05), frames[0])
        assertArrayEquals(bytes(0x07), frames[1])
    }

    @Test
    fun invalidEscapeDropsOnlyThatFrame() {
        val decoder = EspSlipDecoder()
        val stream = bytes(0xC0, 0x01, 0xDB, 0x11, 0x02, 0xC0) + EspSlip.encode(bytes(0x09))
        val frames = stream.toList().mapNotNull { decoder.offer(it.toInt()) }
        assertEquals(1, frames.size)
        assertArrayEquals(bytes(0x09), frames[0])
    }

    @Test
    fun oversizedFrameIsDropped() {
        val decoder = EspSlipDecoder(maxFrame = 4)
        val stream = EspSlip.encode(ByteArray(8)) + EspSlip.encode(bytes(1, 2))
        val frames = stream.toList().mapNotNull { decoder.offer(it.toInt()) }
        assertEquals(1, frames.size)
        assertArrayEquals(bytes(1, 2), frames[0])
    }
}

class EspRomPacketTest {
    @Test
    fun checksumIsSeedXorData() {
        assertEquals(0xEF, EspRom.checksum(ByteArray(0)))
        assertEquals(0xEF xor 0x01 xor 0xFF, EspRom.checksum(byteArrayOf(0x01, 0xFF.toByte())))
        // 0x400 个 0xFF 偶数次异或抵消。
        assertEquals(0xEF, EspRom.checksum(ByteArray(0x400) { 0xFF.toByte() }))
    }

    @Test
    fun syncPacketLayout() {
        val packet = EspRom.syncRequest()
        assertEquals(8 + 36, packet.size)
        assertEquals(0x00, packet[0].toInt())
        assertEquals(0x08, packet[1].toInt())
        assertEquals(36, EspRom.u16(packet, 2))
        assertEquals(0L, EspRom.u32(packet, 4))
        assertArrayEquals(byteArrayOf(0x07, 0x07, 0x12, 0x20), packet.copyOfRange(8, 12))
        assertTrue(packet.copyOfRange(12, 44).all { it == 0x55.toByte() })
    }

    @Test
    fun flashDataCarriesHeaderAndChecksum() {
        val block = ByteArray(EspRom.FLASH_WRITE_SIZE) { it.toByte() }
        val packet = EspRom.flashDataRequest(block, 7)
        assertEquals(EspRom.OP_FLASH_DATA, packet[1].toInt())
        assertEquals(16 + block.size, EspRom.u16(packet, 2))
        assertEquals(EspRom.checksum(block).toLong(), EspRom.u32(packet, 4))
        assertEquals(block.size.toLong(), EspRom.u32(packet, 8))
        assertEquals(7L, EspRom.u32(packet, 12))
        assertEquals(0L, EspRom.u32(packet, 16))
        assertEquals(0L, EspRom.u32(packet, 20))
        assertArrayEquals(block, packet.copyOfRange(24, packet.size))
    }

    @Test
    fun flashBeginHasEncryptedWordForS3Rom() {
        val packet = EspRom.flashBeginRequest(5000, 5, 0x400, 0x10000)
        assertEquals(20, EspRom.u16(packet, 2))
        assertEquals(5000L, EspRom.u32(packet, 8))
        assertEquals(5L, EspRom.u32(packet, 12))
        assertEquals(0x400L, EspRom.u32(packet, 16))
        assertEquals(0x10000L, EspRom.u32(packet, 20))
        assertEquals(0L, EspRom.u32(packet, 24))
    }

    @Test
    fun eraseSizeAndRangeAndBlocks() {
        assertEquals(5000L, EspRom.eraseSize(0x10000, 5000))
        assertEquals(0x10000L until 0x12000L, EspRom.erasedRange(0x10000, 5000))
        assertEquals(0L until 0x1000L, EspRom.erasedRange(0, 0x1000))
        assertEquals(5, EspRom.blockCount(5000))
        assertEquals(4, EspRom.blockCount(4096))
    }

    @Test
    fun timeoutsFollowEsptoolDefaults() {
        assertEquals(3_000L, EspRom.timeoutPerMb(EspRom.ERASE_WRITE_MS_PER_MB, 0x400))
        assertEquals(120_000L, EspRom.timeoutPerMb(EspRom.ERASE_REGION_MS_PER_MB, 4_000_000))
        assertEquals(32_000L, EspRom.timeoutPerMb(EspRom.MD5_MS_PER_MB, 4_000_000))
    }

    private fun response(op: Int, value: Long, payload: ByteArray, status: ByteArray): ByteArray {
        val body = payload + status
        return byteArrayOf(1, op.toByte(), body.size.toByte(), (body.size shr 8).toByte()) + EspRom.words(value) + body
    }

    @Test
    fun responseParsingWithTwoAndFourStatusBytes() {
        val four = EspResponse.parse(response(0x0A, 9, ByteArray(0), byteArrayOf(0, 0, 0, 0)), 4)!!
        assertTrue(four.ok)
        assertEquals(9L, four.value)
        assertEquals(0, four.data.size)
        val failed = EspResponse.parse(response(0x03, 0, ByteArray(0), byteArrayOf(1, 7)), 2)!!
        assertFalse(failed.ok)
        assertEquals(0x07, failed.error)
        val md5 = EspResponse.parse(response(0x13, 0, ByteArray(32) { 'a'.code.toByte() }, byteArrayOf(0, 0, 0, 0)), 4)!!
        assertEquals(32, md5.data.size)
    }

    @Test
    fun malformedResponsesAreRejected() {
        assertNull(EspResponse.parse(byteArrayOf(1, 8, 2), 2))
        // 请求方向
        assertNull(EspResponse.parse(byteArrayOf(0, 8, 2, 0, 0, 0, 0, 0, 0, 0), 2))
        // size 与实际长度不符
        assertNull(EspResponse.parse(byteArrayOf(1, 8, 4, 0, 0, 0, 0, 0, 0, 0), 2))
        // 数据比状态字节短
        assertNull(EspResponse.parse(byteArrayOf(1, 8, 2, 0, 0, 0, 0, 0, 0, 0), 4))
    }

    @Test
    fun statusLengthIsLearnedFromSync() {
        assertEquals(4, EspResponse.statusLengthFromSync(response(8, 0, ByteArray(0), ByteArray(4))))
        assertEquals(2, EspResponse.statusLengthFromSync(response(8, 0, ByteArray(0), ByteArray(2))))
        assertNull(EspResponse.statusLengthFromSync(response(8, 0, ByteArray(0), ByteArray(3))))
        assertNull(EspResponse.statusLengthFromSync(response(0x0A, 0, ByteArray(0), ByteArray(4))))
    }

    @Test
    fun md5PayloadParsing() {
        val hex = "0123456789abcdef0123456789abcdef"
        assertEquals(hex, EspFlasher.parseMd5(hex.uppercase().toByteArray()))
        assertEquals("00".repeat(16), EspFlasher.parseMd5(ByteArray(16)))
        assertNull(EspFlasher.parseMd5("zz".repeat(16).toByteArray()))
        assertNull(EspFlasher.parseMd5(ByteArray(20)))
    }
}

class EspChipDecisionTest {
    private fun info(flags: Long = 0, crypt: Int = 0, chipId: Long? = 9) = EspSecurityInfo(flags, crypt, List(7) { 0 }, chipId, 1)

    @Test
    fun securityInfoParsing() {
        val short = EspRom.words(0x4).copyOf(12).also { it[4] = 1 }
        val parsed = EspSecurityInfo.parse(short)!!
        assertTrue(parsed.secureDownloadEnabled)
        assertTrue(parsed.flashEncryptionEnabled)
        assertNull(parsed.chipId)
        val long = EspSecurityInfo.parse(EspRom.words(0).copyOf(12) + EspRom.words(9, 2))!!
        assertEquals(9L, long.chipId)
        assertEquals(2L, long.apiVersion)
        assertNull(EspSecurityInfo.parse(ByteArray(13)))
    }

    @Test
    fun acceptsOnlyCleanEsp32S3() {
        assertEquals(EspChipDecision.Accepted(EspChip.ESP32S3), EspChip.decide(info(), 0x9))
        // 旧 ROM 不返回 chip id 时靠魔数
        assertEquals(EspChipDecision.Accepted(EspChip.ESP32S3), EspChip.decide(info(chipId = null), 0x9))
        // 有 chip id 但 READ_REG 不可用
        assertEquals(EspChipDecision.Accepted(EspChip.ESP32S3), EspChip.decide(info(), null))
    }

    @Test
    fun rejectsOtherChipsAndUnknowns() {
        assertEquals(EspChipDecision.UnsupportedChip("ESP32-C3"), EspChip.decide(info(chipId = 5), 0x1B31506F))
        assertEquals(EspChipDecision.UnsupportedChip("ESP32"), EspChip.decide(info(chipId = null), 0x00F01D83))
        assertTrue(EspChip.decide(info(chipId = null), 0x12345678) is EspChipDecision.UnsupportedChip)
        assertTrue(EspChip.decide(info(chipId = 99), 0x9) is EspChipDecision.UnsupportedChip)
        // chip id 与魔数矛盾
        assertEquals(EspChipDecision.Unknown, EspChip.decide(info(chipId = 9), 0x000007C6))
        assertEquals(EspChipDecision.Unknown, EspChip.decide(info(chipId = null), null))
        assertEquals(EspChipDecision.Unknown, EspChip.decide(null, 0x9))
    }

    @Test
    fun securityFeaturesAreRefused() {
        assertEquals(EspChipDecision.SecureDownload, EspChip.decide(info(flags = 0x4), null))
        assertEquals(EspChipDecision.FlashEncryption, EspChip.decide(info(crypt = 0b001), 0x9))
        assertEquals(EspChipDecision.FlashEncryption, EspChip.decide(info(crypt = 0b111), 0x9))
        // 偶数次置位 = 已关闭加密
        assertEquals(EspChipDecision.Accepted(EspChip.ESP32S3), EspChip.decide(info(crypt = 0b011), 0x9))
        assertEquals(EspChipDecision.SecureBoot, EspChip.decide(info(flags = 0x1), 0x9))
    }
}

class EspFirmwareImageTest {
    @Test
    fun validMergedImage() {
        val raw = s3Image(0x10000 + 100)
        // 0x8000 处放分区表魔数、0x10000 处放应用镜像头
        raw[0x8000] = 0xAA.toByte(); raw[0x8001] = 0x50
        s3Image(24).copyInto(raw, 0x10000)
        val result = EspFirmwareImage.validate(raw, EspFlashTarget.MERGED_AT_ZERO) as EspFirmwareImage.Result.Ok
        val image = result.image
        assertEquals(0L, image.offset)
        assertEquals(4L * 1024 * 1024, image.flashSizeBytes)
        assertEquals(0x10000L + 100, image.size)
        assertTrue(image.hasAppAt0x10000)
        assertEquals(64, image.sha256.length)
    }

    @Test
    fun appImageIsPaddedToFourBytes() {
        val raw = s3Image(1001)
        val image = (EspFirmwareImage.validate(raw, EspFlashTarget.APP_AT_0X10000) as EspFirmwareImage.Result.Ok).image
        assertEquals(0x10000L, image.offset)
        assertEquals(1004L, image.size)
        assertTrue(image.bytes.copyOfRange(1001, 1004).all { it == 0xFF.toByte() })
        assertFalse(image.hasAppAt0x10000)
        val md5 = java.security.MessageDigest.getInstance("MD5").digest(image.bytes)
        assertEquals(EspFirmwareImage.hex(md5), image.md5)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(raw)
        assertEquals(EspFirmwareImage.hex(sha), image.sha256)
    }

    @Test
    fun rejectsImagesWhoseLayoutDoesNotMatchTarget() {
        // 单独的应用镜像选了「合并 @0x0」：会覆盖引导程序，必须拒绝。
        assertEquals(EspFirmwareImage.Reason.NOT_MERGED, reason(s3Image(0x20000), EspFlashTarget.MERGED_AT_ZERO))
        // 有分区表但 0x10000 没有应用（例如只合并了引导程序 + 分区表）。
        val noApp = s3Image(0x10000 + 100).also { it[0x8000] = 0xAA.toByte(); it[0x8001] = 0x50 }
        assertEquals(EspFirmwareImage.Reason.NOT_MERGED, reason(noApp, EspFlashTarget.MERGED_AT_ZERO))
        // 合并镜像选了「应用 @0x10000」。
        val merged = s3Image(0x10000 + 100).also {
            it[0x8000] = 0xAA.toByte(); it[0x8001] = 0x50
            s3Image(24).copyInto(it, 0x10000)
        }
        assertEquals(EspFirmwareImage.Reason.MERGED_AS_APP, reason(merged, EspFlashTarget.APP_AT_0X10000))
    }

    private fun reason(raw: ByteArray, target: EspFlashTarget = EspFlashTarget.MERGED_AT_ZERO) =
        (EspFirmwareImage.validate(raw, target) as EspFirmwareImage.Result.Invalid).reason

    @Test
    fun rejectsBadImages() {
        assertEquals(EspFirmwareImage.Reason.EMPTY, reason(ByteArray(0)))
        assertEquals(EspFirmwareImage.Reason.BAD_MAGIC, reason(ByteArray(100)))
        assertEquals(EspFirmwareImage.Reason.HEADER_TOO_SHORT, reason(byteArrayOf(0xE9.toByte(), 1, 2)))
        assertEquals(EspFirmwareImage.Reason.WRONG_CHIP, reason(s3Image(100, chipId = 0)))
        assertEquals(EspFirmwareImage.Reason.WRONG_CHIP, reason(s3Image(100, chipId = 5)))
        assertEquals(EspFirmwareImage.Reason.BAD_FLASH_SIZE, reason(s3Image(100, flashSizeCode = 0xF)))
        // 1 MB flash，写到 0x10000 后超出
        assertEquals(
            EspFirmwareImage.Reason.EXCEEDS_FLASH,
            reason(s3Image(1024 * 1024 - 0x8000, flashSizeCode = 0), EspFlashTarget.APP_AT_0X10000),
        )
        assertEquals(
            EspFirmwareImage.Reason.TOO_LARGE,
            reason(ByteArray(EspFirmwareImage.MAX_IMAGE_BYTES.toInt() + 1).also { it[0] = 0xE9.toByte() }),
        )
    }

    @Test
    fun wrongChipDetailNamesTheChip() {
        val invalid = EspFirmwareImage.validate(s3Image(100, chipId = 2), EspFlashTarget.MERGED_AT_ZERO)
            as EspFirmwareImage.Result.Invalid
        assertEquals("ESP32-S2", invalid.detail)
    }
}
