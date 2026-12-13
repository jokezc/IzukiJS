package com.benton.izukijs.firmware.esp

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ESP 芯片 ROM 下载模式的串口协议（依据 Espressif esptool 文档「Serial Protocol」自行实现）。
 *
 * 只覆盖刷写所需的 ROM 命令，不加载 stub；所有多字节字段为小端。
 * 请求：`00 | op | size(u16) | checksum(u32) | data`；
 * 响应：`01 | op | size(u16) | value(u32) | data`，data 末尾为状态字节。
 */
object EspRom {
    // ---- 命令码 ----
    const val OP_FLASH_BEGIN: Int = 0x02
    const val OP_FLASH_DATA: Int = 0x03
    const val OP_FLASH_END: Int = 0x04
    const val OP_SYNC: Int = 0x08
    const val OP_WRITE_REG: Int = 0x09
    const val OP_READ_REG: Int = 0x0A
    const val OP_SPI_SET_PARAMS: Int = 0x0B
    const val OP_SPI_ATTACH: Int = 0x0D
    const val OP_SPI_FLASH_MD5: Int = 0x13
    const val OP_GET_SECURITY_INFO: Int = 0x14

    const val DIRECTION_REQUEST: Int = 0x00
    const val DIRECTION_RESPONSE: Int = 0x01

    /** FLASH_DATA 校验和的种子：0xEF 与数据各字节逐个异或。 */
    const val CHECKSUM_SEED: Int = 0xEF

    /** ROM 加载器的单块写入大小（esptool 对 ROM 使用 0x400，stub 才用 0x4000）。 */
    const val FLASH_WRITE_SIZE: Int = 0x400
    const val FLASH_SECTOR_SIZE: Int = 0x1000
    const val FLASH_BLOCK_SIZE: Int = 0x10000
    const val FLASH_PAGE_SIZE: Int = 0x100

    /** 芯片识别魔数寄存器；ESP32-S3 读到 0x9。 */
    const val CHIP_DETECT_MAGIC_REG: Long = 0x40001000L

    /**
     * ESP32-S3 的 RTC_CNTL_OPTION1_REG，bit0 = FORCE_DOWNLOAD_BOOT。
     * 固件用 `usb_persist_restart(RESTART_BOOTLOADER)` 进下载模式时会置位，复位后仍保留；
     * 不清掉的话 RTS 复位后又回到下载模式（esptool 的 hard_reset 同样先清，见 arduino-esp32#6762）。
     */
    const val S3_RTC_CNTL_OPTION1_REG: Long = 0x6000812CL
    const val S3_FORCE_DOWNLOAD_BOOT_MASK: Long = 0x1L

    // ---- 超时（毫秒），与 esptool 默认值一致 ----
    const val DEFAULT_TIMEOUT_MS: Long = 3_000
    const val SYNC_TIMEOUT_MS: Long = 100
    const val ERASE_REGION_MS_PER_MB: Long = 30_000
    const val ERASE_WRITE_MS_PER_MB: Long = 40_000
    const val MD5_MS_PER_MB: Long = 8_000
    const val CONNECT_ATTEMPTS: Int = 7
    const val SYNC_TRIES_PER_ATTEMPT: Int = 5
    const val WRITE_BLOCK_ATTEMPTS: Int = 3

    /** esptool `timeout_per_mb`：按 10^6 字节计，结果不低于默认超时。 */
    fun timeoutPerMb(msPerMb: Long, sizeBytes: Long): Long =
        maxOf(DEFAULT_TIMEOUT_MS, msPerMb * sizeBytes / 1_000_000L)

    /** SYNC 数据：07 07 12 20 + 32 个 0x55。 */
    val SYNC_DATA: ByteArray = byteArrayOf(0x07, 0x07, 0x12, 0x20) + ByteArray(32) { 0x55 }

    fun checksum(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var value = CHECKSUM_SEED
        for (index in from until to) value = value xor (data[index].toInt() and 0xFF)
        return value
    }

    /** 组装未经 SLIP 编码的请求包。 */
    fun request(op: Int, data: ByteArray = ByteArray(0), checksum: Int = 0): ByteArray {
        require(data.size <= 0xFFFF) { "payload too large" }
        return le(8 + data.size)
            .put(DIRECTION_REQUEST.toByte())
            .put(op.toByte())
            .putShort(data.size.toShort())
            .putInt(checksum)
            .put(data)
            .array()
    }

    fun words(vararg values: Long): ByteArray {
        val buffer = le(values.size * 4)
        values.forEach { buffer.putInt(it.toInt()) }
        return buffer.array()
    }

    fun syncRequest(): ByteArray = request(OP_SYNC, SYNC_DATA)

    fun readRegRequest(address: Long): ByteArray = request(OP_READ_REG, words(address))

    /** WRITE_REG：地址、值、掩码、写后延时（微秒），各 u32。 */
    fun writeRegRequest(address: Long, value: Long, mask: Long = 0xFFFFFFFFL, delayUs: Long = 0): ByteArray =
        request(OP_WRITE_REG, words(address, value, mask, delayUs))

    fun securityInfoRequest(): ByteArray = request(OP_GET_SECURITY_INFO)

    /** ROM 版 SPI_ATTACH：hspi_arg=0（默认 SPI 引脚）+ is_legacy=0，共 8 字节。 */
    fun spiAttachRequest(): ByteArray = request(OP_SPI_ATTACH, words(0, 0))

    fun spiSetParamsRequest(totalSize: Long): ByteArray = request(
        OP_SPI_SET_PARAMS,
        words(0, totalSize, FLASH_BLOCK_SIZE.toLong(), FLASH_SECTOR_SIZE.toLong(), FLASH_PAGE_SIZE.toLong(), 0xFFFF),
    )

    /**
     * FLASH_BEGIN。ESP32-S2 及以后的 ROM 多一个「加密写入」字，固定写 0（明文）。
     * 擦除大小见 [eraseSize]。
     */
    fun flashBeginRequest(eraseSize: Long, blocks: Int, blockSize: Int, offset: Long): ByteArray =
        request(OP_FLASH_BEGIN, words(eraseSize, blocks.toLong(), blockSize.toLong(), offset, 0))

    /** FLASH_DATA：16 字节头（长度、序号、0、0）+ 补齐到块大小的数据，校验和只算数据部分。 */
    fun flashDataRequest(block: ByteArray, sequence: Int): ByteArray {
        val payload = words(block.size.toLong(), sequence.toLong(), 0, 0) + block
        return request(OP_FLASH_DATA, payload, checksum(block))
    }

    /** FLASH_END：1 = 留在加载器（不重启），复位交给 RTS/DTR。 */
    fun flashEndRequest(stayInLoader: Boolean): ByteArray =
        request(OP_FLASH_END, words(if (stayInLoader) 1 else 0))

    fun md5Request(address: Long, size: Long): ByteArray =
        request(OP_SPI_FLASH_MD5, words(address, size, 0, 0))

    /**
     * ESP32 系列 ROM 会把起止地址自行扩到扇区边界，所以 FLASH_BEGIN 的擦除大小就是写入长度
     * （esptool 只对 ESP8266 ROM 做特殊换算）。
     */
    fun eraseSize(offset: Long, size: Long): Long {
        require(offset >= 0 && size >= 0)
        return size
    }

    /** 实际会被擦除的扇区对齐区间 [start, end)，用于确认页展示。 */
    fun erasedRange(offset: Long, size: Long): LongRange {
        val start = offset / FLASH_SECTOR_SIZE * FLASH_SECTOR_SIZE
        val end = (offset + size + FLASH_SECTOR_SIZE - 1) / FLASH_SECTOR_SIZE * FLASH_SECTOR_SIZE
        return start until end
    }

    fun blockCount(size: Long, blockSize: Int = FLASH_WRITE_SIZE): Int =
        ((size + blockSize - 1) / blockSize).toInt()

    private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    fun u32(data: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL

    fun u16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    /** ROM 错误码（状态字节第二个）的含义，见 esptool 文档。 */
    fun errorName(code: Int): String = when (code) {
        0x05 -> "invalid message"
        0x06 -> "failed to act on message"
        0x07 -> "invalid CRC"
        0x08 -> "flash write error"
        0x09 -> "flash read error"
        0x0A -> "flash read length error"
        0x0B -> "deflate error"
        else -> "error 0x%02x".format(code)
    }
}

/** 解析后的响应包。[data] 已去掉末尾的状态字节。 */
class EspResponse(
    val op: Int,
    val value: Long,
    val data: ByteArray,
    val status: Int,
    val error: Int,
) {
    val ok: Boolean get() = status == 0

    companion object {
        /**
         * 解析一帧响应；方向位或长度不符返回 null（调用方当作噪声跳过）。
         * [statusLength] 为 2 或 4：ESP32 系列 ROM 文档写 4 字节，stub 为 2 字节；
         * 实际长度由首个 SYNC 响应确定（见 [EspFlasher]）。
         */
        fun parse(frame: ByteArray, statusLength: Int): EspResponse? {
            if (frame.size < 8 || (frame[0].toInt() and 0xFF) != EspRom.DIRECTION_RESPONSE) return null
            val size = EspRom.u16(frame, 2)
            if (frame.size != 8 + size || size < statusLength) return null
            val data = frame.copyOfRange(8, 8 + size - statusLength)
            val statusAt = 8 + size - statusLength
            return EspResponse(
                op = frame[1].toInt() and 0xFF,
                value = EspRom.u32(frame, 4),
                data = data,
                status = frame[statusAt].toInt() and 0xFF,
                error = frame[statusAt + 1].toInt() and 0xFF,
            )
        }

        /** SYNC 响应只有状态字节，据此推断本 ROM 的状态字节长度（2 或 4），其余返回 null。 */
        fun statusLengthFromSync(frame: ByteArray): Int? {
            if (frame.size < 8 || (frame[0].toInt() and 0xFF) != EspRom.DIRECTION_RESPONSE) return null
            if ((frame[1].toInt() and 0xFF) != EspRom.OP_SYNC) return null
            val size = EspRom.u16(frame, 2)
            return if (frame.size == 8 + size && (size == 2 || size == 4)) size else null
        }
    }
}

/** GET_SECURITY_INFO 的结果。 */
data class EspSecurityInfo(
    val flags: Long,
    val flashCryptCount: Int,
    val keyPurposes: List<Int>,
    /** 较新 ROM 才返回芯片 ID 与 API 版本；旧 ROM 为 null。 */
    val chipId: Long?,
    val apiVersion: Long?,
) {
    val secureBootEnabled: Boolean get() = flags and FLAG_SECURE_BOOT_EN != 0L
    val secureDownloadEnabled: Boolean get() = flags and FLAG_SECURE_DOWNLOAD_ENABLE != 0L

    /** SPI_BOOT_CRYPT_CNT 置位数为奇数表示 flash 加密已启用（与 esptool 判定一致）。 */
    val flashEncryptionEnabled: Boolean get() = Integer.bitCount(flashCryptCount) % 2 == 1

    companion object {
        const val FLAG_SECURE_BOOT_EN: Long = 1L shl 0
        const val FLAG_SECURE_BOOT_AGGRESSIVE_REVOKE: Long = 1L shl 1
        const val FLAG_SECURE_DOWNLOAD_ENABLE: Long = 1L shl 2

        /** 12 字节（flags + crypt_cnt + 7 个 key purpose）或 20 字节（再加 chip_id、api_version）。 */
        fun parse(data: ByteArray): EspSecurityInfo? {
            if (data.size != 12 && data.size != 20) return null
            return EspSecurityInfo(
                flags = EspRom.u32(data, 0),
                flashCryptCount = data[4].toInt() and 0xFF,
                keyPurposes = (5 until 12).map { data[it].toInt() and 0xFF },
                chipId = if (data.size == 20) EspRom.u32(data, 12) else null,
                apiVersion = if (data.size == 20) EspRom.u32(data, 16) else null,
            )
        }
    }
}

/** 芯片识别与安全检查的结论。只有 [Accepted] 才允许进入写入。 */
sealed interface EspChipDecision {
    data class Accepted(val chip: EspChip) : EspChipDecision
    data class UnsupportedChip(val name: String) : EspChipDecision
    data object SecureDownload : EspChipDecision
    data object FlashEncryption : EspChipDecision
    data object SecureBoot : EspChipDecision
    data object Unknown : EspChipDecision
}

enum class EspChip(val displayName: String, val imageChipId: Int, val magic: Set<Long>) {
    ESP8266("ESP8266", -1, setOf(0xFFF0C101L)),
    ESP32("ESP32", 0, setOf(0x00F01D83L)),
    ESP32S2("ESP32-S2", 2, setOf(0x000007C6L)),
    ESP32S3("ESP32-S3", 9, setOf(0x9L)),
    ESP32C3("ESP32-C3", 5, setOf(0x6921506FL, 0x1B31506FL, 0x4881606FL, 0x4361606FL)),
    ESP32C2("ESP32-C2", 12, setOf(0x6F51306FL, 0x7C41A06FL)),
    ESP32C6("ESP32-C6", 13, setOf(0x2CE0806FL)),
    ESP32H2("ESP32-H2", 16, setOf(0xD7B73E80L)),
    ;

    companion object {
        fun byMagic(value: Long): EspChip? = entries.firstOrNull { value in it.magic }
        fun byImageChipId(id: Long): EspChip? = entries.firstOrNull { it.imageChipId.toLong() == id }

        /**
         * 只接受 ESP32-S3，且必须没有开启安全下载、flash 加密或安全启动：
         * 这三种情况下明文写入要么被 ROM 拒绝，要么写进去也无法启动。
         * [security] 为 null 表示 ROM 不支持该命令，按未知处理（拒绝）。
         * [magic] 为 null 表示 READ_REG 失败（安全下载模式下不可用）。
         */
        fun decide(security: EspSecurityInfo?, magic: Long?): EspChipDecision {
            if (security == null) return EspChipDecision.Unknown
            if (security.secureDownloadEnabled) return EspChipDecision.SecureDownload
            if (security.flashEncryptionEnabled) return EspChipDecision.FlashEncryption
            if (security.secureBootEnabled) return EspChipDecision.SecureBoot
            val byId = security.chipId?.let { byImageChipId(it) ?: return EspChipDecision.UnsupportedChip("chip id $it") }
            val byMagic = magic?.let { byMagic(it) }
            if (magic != null && byMagic == null) return EspChipDecision.UnsupportedChip("magic 0x%08x".format(magic))
            val chip = byId ?: byMagic ?: return EspChipDecision.Unknown
            if (byMagic != null && byMagic != chip) return EspChipDecision.Unknown
            return if (chip == ESP32S3) EspChipDecision.Accepted(chip) else EspChipDecision.UnsupportedChip(chip.displayName)
        }
    }
}
