package com.benton.izukijs.firmware.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.benton.izukijs.firmware.esp.EspDeviceGateway
import com.benton.izukijs.firmware.esp.EspTransport
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume

/**
 * ESP32-S3 ROM 下载模式经原生 USB 枚举为 USB-Serial/JTAG（303a:1001）：
 * 一个 CDC-ACM 通信接口 + 一个 CDC 数据接口（批量 IN/OUT）+ 一个 JTAG 厂商接口。
 * 这里只认这对 VID/PID，不碰其他 USB 设备（例如运行中的 Izuki OTG 固件 303a:4003）。
 */
class UsbEspGateway(context: Context) : EspDeviceGateway {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(UsbManager::class.java)

    override fun find(): Any? = manager?.deviceList?.values?.firstOrNull { isRomDownload(it) }

    override fun hasPermission(device: Any): Boolean =
        manager?.hasPermission(device as UsbDevice) == true

    override suspend fun requestPermission(device: Any): Boolean {
        val usb = device as UsbDevice
        val usbManager = manager ?: return false
        return suspendCancellableCoroutine { continuation ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != ACTION_PERMISSION) return
                    runCatching { appContext.unregisterReceiver(this) }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (continuation.isActive) continuation.resume(granted && usbManager.hasPermission(usb))
                }
            }
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(ACTION_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            continuation.invokeOnCancellation { runCatching { appContext.unregisterReceiver(receiver) } }
            // 系统要往 Intent 里塞 EXTRA_PERMISSION_GRANTED，所以必须 MUTABLE；Android 14 起可变
            // PendingIntent 必须是显式的，故指定本包名。
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val intent = Intent(ACTION_PERMISSION).setPackage(appContext.packageName)
            val pending = PendingIntent.getBroadcast(appContext, 0, intent, flags or PendingIntent.FLAG_UPDATE_CURRENT)
            usbManager.requestPermission(usb, pending)
        }
    }

    override fun open(device: Any): EspTransport? {
        val usb = device as UsbDevice
        val usbManager = manager ?: return null
        var control: UsbInterface? = null
        var data: UsbInterface? = null
        var input: UsbEndpoint? = null
        var output: UsbEndpoint? = null
        for (index in 0 until usb.interfaceCount) {
            val candidate = usb.getInterface(index)
            when (candidate.interfaceClass) {
                UsbConstants.USB_CLASS_COMM -> if (control == null) control = candidate
                UsbConstants.USB_CLASS_CDC_DATA -> if (data == null) {
                    var bulkIn: UsbEndpoint? = null
                    var bulkOut: UsbEndpoint? = null
                    for (e in 0 until candidate.endpointCount) {
                        val endpoint = candidate.getEndpoint(e)
                        if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                        if (endpoint.direction == UsbConstants.USB_DIR_IN) bulkIn = endpoint else bulkOut = endpoint
                    }
                    if (bulkIn != null && bulkOut != null) {
                        data = candidate
                        input = bulkIn
                        output = bulkOut
                    }
                }
            }
        }
        if (data == null || input == null || output == null) return null
        val connection = usbManager.openDevice(usb) ?: return null
        // force=true：内核 cdc_acm 驱动可能已绑定该接口，需要强制接管。
        val claimed = (control == null || connection.claimInterface(control, true)) &&
            connection.claimInterface(data, true)
        if (!claimed) {
            connection.close()
            return null
        }
        return UsbSerialJtagTransport(connection, control ?: data, input, output)
    }

    override fun close(transport: EspTransport) {
        (transport as? UsbSerialJtagTransport)?.close()
    }

    companion object {
        const val ESPRESSIF_VID: Int = 0x303A
        const val USB_SERIAL_JTAG_PID: Int = 0x1001
        private const val ACTION_PERMISSION = "com.benton.izukijs.firmware.USB_PERMISSION"

        fun isRomDownload(device: UsbDevice): Boolean =
            device.vendorId == ESPRESSIF_VID && device.productId == USB_SERIAL_JTAG_PID
    }
}

/** 基于 [UsbDeviceConnection.bulkTransfer] 的阻塞通道；线路状态走 CDC SET_CONTROL_LINE_STATE。 */
internal class UsbSerialJtagTransport(
    private val connection: UsbDeviceConnection,
    private val controlInterface: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) : EspTransport {
    @Volatile
    private var closed = false

    override fun write(data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            if (closed) throw IOException("closed")
            val length = minOf(WRITE_CHUNK, data.size - offset)
            val sent = connection.bulkTransfer(output, data, offset, length, WRITE_TIMEOUT_MS)
            if (sent <= 0) throw IOException("bulk OUT failed ($sent)")
            offset += sent
        }
    }

    override fun read(buffer: ByteArray, timeoutMs: Long): Int {
        if (closed) throw IOException("closed")
        // bulkTransfer 的 timeout 为 0 表示无限等待，这里至少 1 ms。
        val timeout = timeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        val length = buffer.size - buffer.size % input.maxPacketSize.coerceAtLeast(1)
        val started = SystemClock.elapsedRealtime()
        val count = connection.bulkTransfer(input, buffer, length, timeout)
        if (count >= 0) return count
        // -1 同时代表超时和错误：远早于超时就返回说明设备已断开，避免在截止时间前空转。
        if (timeout >= 20 && SystemClock.elapsedRealtime() - started < timeout / 2) {
            throw IOException("bulk IN failed")
        }
        return 0
    }

    override fun setLines(dtr: Boolean, rts: Boolean) {
        if (closed) throw IOException("closed")
        val value = (if (dtr) 1 else 0) or (if (rts) 2 else 0)
        val result = connection.controlTransfer(
            REQUEST_TYPE_CLASS_INTERFACE_OUT,
            SET_CONTROL_LINE_STATE,
            value,
            controlInterface.id,
            null,
            0,
            WRITE_TIMEOUT_MS,
        )
        if (result < 0) throw IOException("SET_CONTROL_LINE_STATE failed")
    }

    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    override fun sleep(ms: Long) = Thread.sleep(ms)

    fun close() {
        if (closed) return
        closed = true
        runCatching { connection.close() }
    }

    private companion object {
        const val WRITE_CHUNK = 16 * 1024
        const val WRITE_TIMEOUT_MS = 2_000
        const val REQUEST_TYPE_CLASS_INTERFACE_OUT = 0x21
        const val SET_CONTROL_LINE_STATE = 0x22
    }
}
