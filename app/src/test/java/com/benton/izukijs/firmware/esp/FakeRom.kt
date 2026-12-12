package com.benton.izukijs.firmware.esp

import java.io.IOException
import java.security.MessageDigest

/**
 * 按 esptool 协议文档模拟的 ESP32-S3 ROM 下载模式，带可注入故障：
 * 分片读取、丢弃 SYNC、块写入出错 / 无响应、MD5 不符、安全标志等。时间由读超时推进。
 */
class FakeRom(flashSize: Int = 4 * 1024 * 1024) : EspTransport {
    var time = 0L
    val flash = ByteArray(flashSize) { 0xFF.toByte() }

    var statusLength = 4
    var maxChunk = Int.MAX_VALUE
    var ignoreSyncs = 0
    var syncResponses = 4
    var magic = 0x9L
    var securityFlags = 0L
    var cryptCount = 0
    var securityChipId: Long? = 9
    var securityFails = false
    var readRegFails = false
    val writeRegs = mutableListOf<Triple<Long, Long, Long>>()
    var corruptMd5 = false
    var disconnected = false
    /** 序号 → 剩余回错误状态的次数。 */
    val failBlocks = mutableMapOf<Int, Int>()
    /** 序号 → 剩余不回应的次数。 */
    val silentBlocks = mutableMapOf<Int, Int>()

    val commands = mutableListOf<Int>()
    val lines = mutableListOf<Pair<Boolean, Boolean>>()
    var setParamsSize = -1L
    var beginEraseSize = -1L
    var beginOffset = -1L
    var beginBlockSize = -1
    var beginBlocks = -1
    var beginPayloadSize = -1
    val writtenSequences = mutableListOf<Int>()

    private val decoder = EspSlipDecoder()
    private val output = ArrayDeque<Byte>()

    override fun write(data: ByteArray) {
        if (disconnected) throw IOException("gone")
        for (byte in data) decoder.offer(byte.toInt())?.let(::handle)
    }

    override fun read(buffer: ByteArray, timeoutMs: Long): Int {
        if (disconnected) throw IOException("gone")
        if (output.isEmpty()) {
            time += timeoutMs
            return 0
        }
        val count = minOf(buffer.size, maxChunk, output.size)
        repeat(count) { buffer[it] = output.removeFirst() }
        time += 1
        return count
    }

    override fun setLines(dtr: Boolean, rts: Boolean) {
        if (disconnected) throw IOException("gone")
        lines += dtr to rts
    }

    override fun nowMs(): Long = time

    override fun sleep(ms: Long) {
        time += ms
    }

    /** 往输出里塞一段杂散字节（模拟 ROM 启动日志）。 */
    fun noise(text: String) = text.toByteArray().forEach { output.addLast(it) }

    private fun handle(frame: ByteArray) {
        check(frame[0].toInt() == 0)
        val op = frame[1].toInt() and 0xFF
        val size = EspRom.u16(frame, 2)
        check(frame.size == 8 + size)
        val checksum = EspRom.u32(frame, 4).toInt()
        val data = frame.copyOfRange(8, frame.size)
        commands += op
        when (op) {
            EspRom.OP_SYNC -> {
                check(data.contentEquals(EspRom.SYNC_DATA))
                if (ignoreSyncs > 0) {
                    ignoreSyncs--
                    return
                }
                repeat(syncResponses) { respond(op) }
            }
            EspRom.OP_GET_SECURITY_INFO -> {
                if (securityFails) return respond(op, status = 1, error = 0x05)
                val payload = EspRom.words(securityFlags).copyOf(12)
                payload[4] = cryptCount.toByte()
                respond(op, data = securityChipId?.let { payload + EspRom.words(it, 1) } ?: payload)
            }
            EspRom.OP_READ_REG -> {
                if (readRegFails) return respond(op, status = 1, error = 0x05)
                check(EspRom.u32(data, 0) == EspRom.CHIP_DETECT_MAGIC_REG)
                respond(op, value = magic)
            }
            EspRom.OP_WRITE_REG -> {
                check(data.size == 16)
                writeRegs += Triple(EspRom.u32(data, 0), EspRom.u32(data, 4), EspRom.u32(data, 8))
                respond(op)
            }
            EspRom.OP_SPI_ATTACH -> {
                check(data.size == 8)
                respond(op)
            }
            EspRom.OP_SPI_SET_PARAMS -> {
                check(data.size == 24)
                setParamsSize = EspRom.u32(data, 4)
                respond(op)
            }
            EspRom.OP_FLASH_BEGIN -> {
                beginPayloadSize = data.size
                beginEraseSize = EspRom.u32(data, 0)
                beginBlocks = EspRom.u32(data, 4).toInt()
                beginBlockSize = EspRom.u32(data, 8).toInt()
                beginOffset = EspRom.u32(data, 12)
                val range = EspRom.erasedRange(beginOffset, beginEraseSize)
                for (address in range) flash[address.toInt()] = 0xFF.toByte()
                respond(op)
            }
            EspRom.OP_FLASH_DATA -> {
                val length = EspRom.u32(data, 0).toInt()
                val sequence = EspRom.u32(data, 4).toInt()
                val block = data.copyOfRange(16, data.size)
                check(block.size == length)
                silentBlocks[sequence]?.let { left ->
                    if (left > 0) {
                        silentBlocks[sequence] = left - 1
                        return
                    }
                }
                failBlocks[sequence]?.let { left ->
                    if (left > 0) {
                        failBlocks[sequence] = left - 1
                        return respond(op, status = 1, error = 0x08)
                    }
                }
                if (checksum != EspRom.checksum(block)) return respond(op, status = 1, error = 0x07)
                val at = (beginOffset + sequence.toLong() * beginBlockSize).toInt()
                System.arraycopy(block, 0, flash, at, block.size)
                writtenSequences += sequence
                respond(op)
            }
            EspRom.OP_SPI_FLASH_MD5 -> {
                val address = EspRom.u32(data, 0).toInt()
                val length = EspRom.u32(data, 4).toInt()
                val digest = MessageDigest.getInstance("MD5").digest(flash.copyOfRange(address, address + length))
                if (corruptMd5) digest[0] = (digest[0].toInt() xor 0xFF).toByte()
                respond(op, data = EspFirmwareImage.hex(digest).toByteArray(Charsets.US_ASCII))
            }
            else -> respond(op, status = 1, error = 0x05)
        }
    }

    private fun respond(op: Int, value: Long = 0, data: ByteArray = ByteArray(0), status: Int = 0, error: Int = 0) {
        val statusBytes = ByteArray(statusLength).also {
            it[0] = status.toByte()
            it[1] = error.toByte()
        }
        val body = data + statusBytes
        val header = byteArrayOf(1, op.toByte(), body.size.toByte(), (body.size shr 8).toByte()) + EspRom.words(value)
        EspSlip.encode(header + body).forEach { output.addLast(it) }
    }
}

/** 生成一个合法的 ESP32-S3 镜像：头部 + 若干随机字节。 */
fun s3Image(size: Int, chipId: Int = 9, flashSizeCode: Int = 2, seed: Int = 1): ByteArray {
    val random = java.util.Random(seed.toLong())
    val bytes = ByteArray(size).also { random.nextBytes(it) }
    bytes[0] = 0xE9.toByte()
    bytes[3] = (flashSizeCode shl 4).toByte()
    bytes[12] = chipId.toByte()
    bytes[13] = (chipId shr 8).toByte()
    // 帧内放几个需要转义的字节，覆盖 SLIP 路径。
    if (size > 40) {
        bytes[30] = 0xC0.toByte()
        bytes[31] = 0xDB.toByte()
    }
    return bytes
}
