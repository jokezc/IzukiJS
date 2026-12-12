package com.benton.izukijs.firmware.esp

import java.security.MessageDigest

/** 写入位置预设：合并镜像写到 0x0（默认），应用镜像写到 0x10000。 */
enum class EspFlashTarget(val offset: Long) {
    MERGED_AT_ZERO(0x0L),
    APP_AT_0X10000(0x10000L),
}

/**
 * 待写入的固件镜像。按 ESP 镜像头校验：首字节 0xE9、扩展头芯片 ID 必须是 ESP32-S3。
 * 写入数据按 esptool 习惯补齐到 4 字节（0xFF），MD5 也按补齐后的长度计算。
 */
class EspFirmwareImage private constructor(
    val bytes: ByteArray,
    val target: EspFlashTarget,
    val flashSizeBytes: Long,
    val sha256: String,
    val md5: String,
    /** 合并镜像在 0x10000 处是否带 ESP32-S3 应用镜像头（仅提示用）。 */
    val hasAppAt0x10000: Boolean,
) {
    val offset: Long get() = target.offset
    val size: Long get() = bytes.size.toLong()

    sealed interface Result {
        data class Ok(val image: EspFirmwareImage) : Result
        data class Invalid(val reason: Reason, val detail: String = "") : Result
    }

    enum class Reason {
        EMPTY, TOO_LARGE, BAD_MAGIC, HEADER_TOO_SHORT, WRONG_CHIP, BAD_FLASH_SIZE, EXCEEDS_FLASH,
        /** 选了「合并镜像 @0x0」，但 0x8000 没有分区表或 0x10000 没有应用：多半是单独的应用 / 引导程序。 */
        NOT_MERGED,
        /** 选了「应用 @0x10000」，但文件在 0x8000 带分区表：这是合并镜像，写到 0x10000 会损坏后续分区。 */
        MERGED_AS_APP,
    }

    companion object {
        const val MAGIC: Int = 0xE9
        /** 公共头 8 字节 + 扩展头 16 字节。 */
        const val HEADER_SIZE: Int = 24
        const val CHIP_ID_OFFSET: Int = 12
        const val FLASH_SIZE_OFFSET: Int = 3
        /** 合并镜像中分区表与应用的固定位置（ESP32-S3 默认布局）。 */
        const val PARTITION_TABLE_OFFSET: Int = 0x8000
        const val APP_OFFSET: Int = 0x10000

        /** 分区表首个条目的魔数 `AA 50`。 */
        fun hasPartitionTableAt(bytes: ByteArray, at: Int = PARTITION_TABLE_OFFSET): Boolean =
            bytes.size >= at + 2 && (bytes[at].toInt() and 0xFF) == 0xAA && (bytes[at + 1].toInt() and 0xFF) == 0x50
        /** 应用最大 16 MiB，读入内存前先按此上限拒绝。 */
        const val MAX_IMAGE_BYTES: Long = 16L * 1024 * 1024

        /** 头部第 3 字节高 4 位编码的 flash 容量。 */
        fun flashSizeFromHeader(code: Int): Long? = when (code) {
            0 -> 1L shl 20
            1 -> 2L shl 20
            2 -> 4L shl 20
            3 -> 8L shl 20
            4 -> 16L shl 20
            5 -> 32L shl 20
            6 -> 64L shl 20
            7 -> 128L shl 20
            else -> null
        }

        fun headerChipId(bytes: ByteArray, at: Int = 0): Int? {
            if (bytes.size < at + HEADER_SIZE || (bytes[at].toInt() and 0xFF) != MAGIC) return null
            return EspRom.u16(bytes, at + CHIP_ID_OFFSET)
        }

        fun validate(raw: ByteArray, target: EspFlashTarget): Result {
            if (raw.isEmpty()) return Result.Invalid(Reason.EMPTY)
            if (raw.size > MAX_IMAGE_BYTES) return Result.Invalid(Reason.TOO_LARGE, raw.size.toString())
            if ((raw[0].toInt() and 0xFF) != MAGIC) {
                return Result.Invalid(Reason.BAD_MAGIC, "0x%02x".format(raw[0].toInt() and 0xFF))
            }
            if (raw.size < HEADER_SIZE) return Result.Invalid(Reason.HEADER_TOO_SHORT)
            val chipId = EspRom.u16(raw, CHIP_ID_OFFSET)
            if (chipId != EspChip.ESP32S3.imageChipId) {
                val name = EspChip.byImageChipId(chipId.toLong())?.displayName ?: "id $chipId"
                return Result.Invalid(Reason.WRONG_CHIP, name)
            }
            val flashSize = flashSizeFromHeader((raw[FLASH_SIZE_OFFSET].toInt() and 0xF0) shr 4)
                ?: return Result.Invalid(Reason.BAD_FLASH_SIZE)
            val padded = pad4(raw)
            if (target.offset + padded.size > flashSize) {
                return Result.Invalid(Reason.EXCEEDS_FLASH, "${target.offset + padded.size} > $flashSize")
            }
            // 引导程序、应用和合并镜像都以 0xE9 + S3 芯片 ID 开头，必须再看布局才能区分，
            // 否则把单独的应用写到 0x0 会覆盖引导程序，板子要按 BOOT 键才能救回。
            val hasPartitionTable = hasPartitionTableAt(raw)
            val hasApp = target == EspFlashTarget.MERGED_AT_ZERO && headerChipId(raw, APP_OFFSET) == EspChip.ESP32S3.imageChipId
            when (target) {
                EspFlashTarget.MERGED_AT_ZERO -> if (!hasPartitionTable || !hasApp) {
                    return Result.Invalid(Reason.NOT_MERGED)
                }
                EspFlashTarget.APP_AT_0X10000 -> if (hasPartitionTable) {
                    return Result.Invalid(Reason.MERGED_AS_APP)
                }
            }
            return Result.Ok(
                EspFirmwareImage(
                    bytes = padded,
                    target = target,
                    flashSizeBytes = flashSize,
                    sha256 = hex(MessageDigest.getInstance("SHA-256").digest(raw)),
                    md5 = hex(MessageDigest.getInstance("MD5").digest(padded)),
                    hasAppAt0x10000 = hasApp,
                ),
            )
        }

        private fun pad4(raw: ByteArray): ByteArray {
            val extra = (4 - raw.size % 4) % 4
            return if (extra == 0) raw else raw + ByteArray(extra) { 0xFF.toByte() }
        }

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
