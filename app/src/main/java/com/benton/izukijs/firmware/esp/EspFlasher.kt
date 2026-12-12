package com.benton.izukijs.firmware.esp

import java.io.IOException

/**
 * 字节通道 + 时钟。Android 侧由 USB 批量传输实现，JVM 单测用假 ROM 实现。
 * 所有方法都在同一个工作线程上调用。
 */
interface EspTransport {
    /** 写出全部字节，失败抛 [IOException]。 */
    fun write(data: ByteArray)

    /** 最多等待 [timeoutMs]（≥ 1）读取；超时返回 0，断开抛 [IOException]。可能只返回部分数据。 */
    fun read(buffer: ByteArray, timeoutMs: Long): Int

    /** CDC SET_CONTROL_LINE_STATE。USB-Serial/JTAG 用 DTR/RTS 控制 GPIO0 与复位。 */
    fun setLines(dtr: Boolean, rts: Boolean)

    fun nowMs(): Long

    fun sleep(ms: Long)
}

class EspFlashException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind { NO_SYNC, TIMEOUT, ROM_ERROR, IO, MD5_MISMATCH, CANCELLED, PROTOCOL }
}

/** 识别结果：芯片判定 + 原始安全信息，供确认页展示。 */
data class EspChipReport(
    val decision: EspChipDecision,
    val security: EspSecurityInfo?,
    val magic: Long?,
)

/**
 * esptool ROM 协议的同步执行器（不加载 stub）。
 *
 * 顺序：[connect]（SYNC）→ [identify]（GET_SECURITY_INFO + READ_REG 魔数）→
 * [write]（SPI_ATTACH、SPI_SET_PARAMS、FLASH_BEGIN、FLASH_DATA…）→ [verify]（SPI_FLASH_MD5）→
 * [hardReset]。每一步失败抛 [EspFlashException]，调用方负责关闭传输。
 */
class EspFlasher(private val transport: EspTransport) {
    private val decoder = EspSlipDecoder()
    private val readBuffer = ByteArray(4096)
    private var pending = ByteArray(0)
    private var pendingAt = 0

    /** 状态字节长度，由首个 SYNC 响应确定；ESP32 系列 ROM 按文档默认 4。 */
    var statusLength: Int = 4
        private set

    /**
     * 与 esptool 默认行为一致：最多 [EspRom.CONNECT_ATTEMPTS] 轮，每轮发
     * [EspRom.SYNC_TRIES_PER_ATTEMPT] 次 SYNC、每次等 100 ms。首轮不复位（板子可能已由
     * `IZUKI-BOOTLOADER` 或 BOOT 键进入下载模式），之后每轮先用 DTR/RTS 走 USB-Serial/JTAG
     * 的进下载模式时序。
     */
    fun connect(onAttempt: (Int) -> Unit = {}) {
        for (attempt in 0 until EspRom.CONNECT_ATTEMPTS) {
            onAttempt(attempt)
            if (attempt > 0) resetIntoBootloader()
            repeat(EspRom.SYNC_TRIES_PER_ATTEMPT) {
                flushInput()
                send(EspRom.syncRequest())
                if (awaitSync(EspRom.SYNC_TIMEOUT_MS)) {
                    // ROM 对一次 SYNC 会回多帧，把剩余的读掉以免干扰下一条命令。
                    drain(EspRom.SYNC_TIMEOUT_MS)
                    return
                }
            }
        }
        throw EspFlashException(EspFlashException.Kind.NO_SYNC, "no SYNC response")
    }

    fun identify(): EspChipReport {
        val security = try {
            EspSecurityInfo.parse(command(EspRom.OP_GET_SECURITY_INFO, EspRom.securityInfoRequest()).data)
        } catch (error: EspFlashException) {
            if (error.kind == EspFlashException.Kind.IO) throw error
            null
        }
        // 安全下载模式下 READ_REG 会被 ROM 拒绝；失败即记为 null，由判定逻辑处理。
        val magic = try {
            command(EspRom.OP_READ_REG, EspRom.readRegRequest(EspRom.CHIP_DETECT_MAGIC_REG)).value
        } catch (error: EspFlashException) {
            if (error.kind == EspFlashException.Kind.IO) throw error
            null
        }
        return EspChipReport(EspChip.decide(security, magic), security, magic)
    }

    /** 写入镜像。[onProgress] 参数为已写字节与总字节；[cancelled] 在块之间检查。 */
    fun write(
        image: EspFirmwareImage,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ) {
        val total = image.size
        command(EspRom.OP_SPI_ATTACH, EspRom.spiAttachRequest())
        command(EspRom.OP_SPI_SET_PARAMS, EspRom.spiSetParamsRequest(image.flashSizeBytes))
        val blockSize = EspRom.FLASH_WRITE_SIZE
        val blocks = EspRom.blockCount(total, blockSize)
        // FLASH_BEGIN 会先擦除整段，耗时与大小成正比。
        command(
            EspRom.OP_FLASH_BEGIN,
            EspRom.flashBeginRequest(EspRom.eraseSize(image.offset, total), blocks, blockSize, image.offset),
            EspRom.timeoutPerMb(EspRom.ERASE_REGION_MS_PER_MB, total),
        )
        onProgress(0, total)
        for (sequence in 0 until blocks) {
            if (cancelled()) throw EspFlashException(EspFlashException.Kind.CANCELLED, "cancelled")
            val from = sequence * blockSize
            val to = minOf(from + blockSize, total.toInt())
            val block = ByteArray(blockSize) { 0xFF.toByte() }
            System.arraycopy(image.bytes, from, block, 0, to - from)
            writeBlock(block, sequence)
            onProgress(to.toLong(), total)
        }
    }

    private fun writeBlock(block: ByteArray, sequence: Int) {
        val timeout = EspRom.timeoutPerMb(EspRom.ERASE_WRITE_MS_PER_MB, block.size.toLong())
        var last: EspFlashException? = null
        repeat(EspRom.WRITE_BLOCK_ATTEMPTS) {
            try {
                command(EspRom.OP_FLASH_DATA, EspRom.flashDataRequest(block, sequence), timeout)
                return
            } catch (error: EspFlashException) {
                if (error.kind == EspFlashException.Kind.IO) throw error
                last = error
            }
        }
        throw last ?: EspFlashException(EspFlashException.Kind.TIMEOUT, "block $sequence")
    }

    /** 读回 flash MD5 与镜像比对；返回芯片报告的 MD5（小写十六进制）。 */
    fun verify(image: EspFirmwareImage): String {
        val response = command(
            EspRom.OP_SPI_FLASH_MD5,
            EspRom.md5Request(image.offset, image.size),
            EspRom.timeoutPerMb(EspRom.MD5_MS_PER_MB, image.size),
        )
        val actual = parseMd5(response.data)
            ?: throw EspFlashException(EspFlashException.Kind.PROTOCOL, "bad MD5 payload size ${response.data.size}")
        if (actual != image.md5) {
            throw EspFlashException(EspFlashException.Kind.MD5_MISMATCH, "expected ${image.md5}, flash $actual")
        }
        return actual
    }

    /**
     * 复位回应用：RTS 拉低 EN 再释放，DTR 保持释放（否则 GPIO0 被拉低又进下载模式）。
     * 设备随即断开，这里的 IO 错误不算失败，由调用方忽略。
     */
    /**
     * 复位前清掉 FORCE_DOWNLOAD_BOOT，否则经固件 `IZUKI-BOOTLOADER` 进入下载模式的板子
     * 复位后仍停在 ROM。尽力而为：失败（旧 ROM、已断开）不影响已校验的写入结果。
     */
    fun clearForceDownloadBoot(): Boolean = try {
        command(
            EspRom.OP_WRITE_REG,
            EspRom.writeRegRequest(EspRom.S3_RTC_CNTL_OPTION1_REG, 0, EspRom.S3_FORCE_DOWNLOAD_BOOT_MASK),
        )
        true
    } catch (_: EspFlashException) {
        false
    }

    fun hardReset() {
        transport.setLines(dtr = false, rts = true)
        transport.sleep(100)
        transport.setLines(dtr = false, rts = false)
    }

    /** esptool USBJTAGSerialReset：经 (1,1) 而不是 (0,0) 过渡，保证复位时 GPIO0 为低。 */
    fun resetIntoBootloader() {
        transport.setLines(dtr = false, rts = false)
        transport.sleep(100)
        transport.setLines(dtr = true, rts = false)
        transport.sleep(100)
        transport.setLines(dtr = true, rts = true)
        transport.setLines(dtr = false, rts = true)
        transport.sleep(100)
        transport.setLines(dtr = false, rts = false)
    }

    /** 发送命令并等待同 op 的响应；非 0 状态抛 ROM_ERROR，超时抛 TIMEOUT。 */
    fun command(op: Int, packet: ByteArray, timeoutMs: Long = EspRom.DEFAULT_TIMEOUT_MS): EspResponse {
        send(packet)
        val deadline = transport.nowMs() + timeoutMs
        while (true) {
            val frame = readFrame(deadline)
                ?: throw EspFlashException(EspFlashException.Kind.TIMEOUT, "op 0x%02x timed out".format(op))
            val response = EspResponse.parse(frame, statusLength) ?: continue
            // 迟到的旧响应（例如多余的 SYNC 回包）跳过，与 esptool 一致。
            if (response.op != op) continue
            if (!response.ok) {
                throw EspFlashException(
                    EspFlashException.Kind.ROM_ERROR,
                    "op 0x%02x failed: %s".format(op, EspRom.errorName(response.error)),
                )
            }
            return response
        }
    }

    private fun awaitSync(timeoutMs: Long): Boolean {
        val deadline = transport.nowMs() + timeoutMs
        while (true) {
            val frame = readFrame(deadline) ?: return false
            val length = EspResponse.statusLengthFromSync(frame) ?: continue
            val response = EspResponse.parse(frame, length) ?: continue
            if (response.ok) {
                statusLength = length
                return true
            }
        }
    }

    private fun send(packet: ByteArray) {
        try {
            transport.write(EspSlip.encode(packet))
        } catch (error: IOException) {
            throw EspFlashException(EspFlashException.Kind.IO, error.message ?: "write failed")
        }
    }

    private fun readFrame(deadline: Long): ByteArray? {
        while (true) {
            while (pendingAt < pending.size) {
                decoder.offer(pending[pendingAt++].toInt())?.let { return it }
            }
            val remaining = deadline - transport.nowMs()
            if (remaining <= 0) return null
            val count = try {
                transport.read(readBuffer, remaining)
            } catch (error: IOException) {
                throw EspFlashException(EspFlashException.Kind.IO, error.message ?: "read failed")
            }
            if (count > 0) {
                pending = readBuffer.copyOf(count)
                pendingAt = 0
            }
        }
    }

    private fun drain(timeoutMs: Long) {
        val deadline = transport.nowMs() + timeoutMs
        while (readFrame(deadline) != null) Unit
    }

    private fun flushInput() {
        pending = ByteArray(0)
        pendingAt = 0
        decoder.reset()
        repeat(16) {
            val count = try {
                transport.read(readBuffer, 1)
            } catch (error: IOException) {
                throw EspFlashException(EspFlashException.Kind.IO, error.message ?: "read failed")
            }
            if (count <= 0) return
        }
    }

    companion object {
        /** ROM 返回 32 字节 ASCII 十六进制；stub 返回 16 字节原始值。 */
        fun parseMd5(data: ByteArray): String? = when (data.size) {
            32 -> String(data, Charsets.US_ASCII).lowercase().takeIf { text -> text.all { it in "0123456789abcdef" } }
            16 -> EspFirmwareImage.hex(data)
            else -> null
        }
    }
}
