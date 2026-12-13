package com.benton.izukijs.firmware.esp

import java.io.ByteArrayOutputStream

/**
 * esptool 串口协议使用的 SLIP 帧（RFC 1055 变体）：每帧以 0xC0 开头和结尾，
 * 帧内 0xC0 → 0xDB 0xDC，0xDB → 0xDB 0xDD。
 */
object EspSlip {
    const val END: Int = 0xC0
    const val ESC: Int = 0xDB
    const val ESC_END: Int = 0xDC
    const val ESC_ESC: Int = 0xDD

    fun encode(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 8)
        out.write(END)
        for (byte in payload) {
            when (byte.toInt() and 0xFF) {
                END -> { out.write(ESC); out.write(ESC_END) }
                ESC -> { out.write(ESC); out.write(ESC_ESC) }
                else -> out.write(byte.toInt())
            }
        }
        out.write(END)
        return out.toByteArray()
    }
}

/**
 * 流式 SLIP 解码器：USB 读到的字节可能在任意位置被截断，逐字节喂入，
 * 凑满一帧才返回。帧外的杂散字节（例如 ROM 启动日志）直接丢弃；
 * 非法转义让整帧作废，等待下一个 0xC0 重新同步。
 */
class EspSlipDecoder(private val maxFrame: Int = 64 * 1024) {
    private val buffer = ByteArrayOutputStream()
    private var inFrame = false
    private var escaped = false
    private var broken = false

    /** 喂入一个字节，凑满一帧时返回帧内容（不含 0xC0），否则返回 null。 */
    fun offer(value: Int): ByteArray? {
        val byte = value and 0xFF
        if (!inFrame) {
            if (byte == EspSlip.END) startFrame()
            return null
        }
        if (byte == EspSlip.END) {
            // 连续的 0xC0 视为空帧分隔符：保持在帧内，等待真正的内容。
            if (buffer.size() == 0 && !escaped && !broken) return null
            val frame = if (broken || escaped) null else buffer.toByteArray()
            startFrame()
            return frame
        }
        if (broken) return null
        if (escaped) {
            escaped = false
            when (byte) {
                EspSlip.ESC_END -> append(EspSlip.END)
                EspSlip.ESC_ESC -> append(EspSlip.ESC)
                else -> broken = true
            }
            return null
        }
        if (byte == EspSlip.ESC) escaped = true else append(byte)
        return null
    }

    fun reset() {
        inFrame = false
        escaped = false
        broken = false
        buffer.reset()
    }

    private fun startFrame() {
        inFrame = true
        escaped = false
        broken = false
        buffer.reset()
    }

    private fun append(byte: Int) {
        if (buffer.size() >= maxFrame) broken = true else buffer.write(byte)
    }
}
