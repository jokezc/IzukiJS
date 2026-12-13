package com.benton.izukijs.firmware.esp

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** 刷写流程的阶段。UI 只渲染它，不自行推断。 */
sealed interface EspFlashStage {
    data object Idle : EspFlashStage
    /** 正在等待 303a:1001（ROM 下载模式）出现。 */
    data object Detecting : EspFlashStage
    data object AwaitingPermission : EspFlashStage
    data class Syncing(val attempt: Int) : EspFlashStage
    data object Identifying : EspFlashStage
    /** 已识别为允许写入的 ESP32-S3，等待两步确认；[armed] 表示第一步已确认。 */
    data class ReadyToConfirm(val report: EspChipReport, val armed: Boolean) : EspFlashStage
    data class Writing(val written: Long, val total: Long) : EspFlashStage
    data object Verifying : EspFlashStage
    data object Resetting : EspFlashStage
    data class Done(val md5: String, val resetSent: Boolean) : EspFlashStage
    data class Failed(val error: EspFlashError, val detail: String = "") : EspFlashStage
}

enum class EspFlashError {
    NO_DEVICE,
    PERMISSION_DENIED,
    OPEN_FAILED,
    NO_SYNC,
    CHIP_UNSUPPORTED,
    SECURE_DOWNLOAD,
    FLASH_ENCRYPTION,
    SECURE_BOOT,
    CHIP_UNKNOWN,
    TIMEOUT,
    ROM_ERROR,
    IO,
    MD5_MISMATCH,
    CANCELLED,
    PROTOCOL,
}

/** Android USB 层的抽象：查找下载模式设备、申请权限、打开通道。 */
interface EspDeviceGateway {
    /** 当前插着的 ROM 下载模式设备，没有返回 null。 */
    fun find(): Any?

    fun hasPermission(device: Any): Boolean

    /** 弹出系统授权框并挂起等待结果。 */
    suspend fun requestPermission(device: Any): Boolean

    fun open(device: Any): EspTransport?

    fun close(transport: EspTransport)
}

/**
 * 刷写状态机：检测 → 权限 → 同步 → 识别 → 两步确认 → 擦写（进度）→ MD5 校验 → 复位。
 *
 * 只有 [EspFlashStage.ReadyToConfirm] 且已 [arm] 时 [flash] 才会动 flash；任何失败都进入
 * [EspFlashStage.Failed] 并关闭通道，需要重新 [connect]。阻塞 IO 在 [io] 上执行。
 */
class EspFlashWorkflow(
    private val gateway: EspDeviceGateway,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val detectTimeoutMs: Long = 60_000,
    private val detectPollMs: Long = 500,
) {
    private val _stage = MutableStateFlow<EspFlashStage>(EspFlashStage.Idle)
    val stage: StateFlow<EspFlashStage> = _stage.asStateFlow()

    private var transport: EspTransport? = null
    private var flasher: EspFlasher? = null
    private val cancelRequested = AtomicBoolean(false)

    /** 检测并连接到 ROM，识别芯片后停在 ReadyToConfirm；返回是否可以写入。 */
    suspend fun connect(): Boolean = guarded { connectInner() }

    private suspend fun connectInner(): Boolean {
        closeTransport()
        cancelRequested.set(false)
        _stage.value = EspFlashStage.Detecting
        var device: Any? = null
        val polls = (detectTimeoutMs / detectPollMs).coerceAtLeast(1)
        for (poll in 0 until polls) {
            device = gateway.find()
            if (device != null || cancelRequested.get()) break
            delay(detectPollMs)
        }
        if (cancelRequested.get()) return fail(EspFlashError.CANCELLED)
        if (device == null) return fail(EspFlashError.NO_DEVICE)

        if (!gateway.hasPermission(device)) {
            _stage.value = EspFlashStage.AwaitingPermission
            if (!gateway.requestPermission(device)) return fail(EspFlashError.PERMISSION_DENIED)
        }
        val opened = gateway.open(device) ?: return fail(EspFlashError.OPEN_FAILED)
        transport = opened
        val esp = EspFlasher(opened)
        flasher = esp

        return try {
            val report = withContext(io) {
                esp.connect { attempt -> _stage.value = EspFlashStage.Syncing(attempt) }
                _stage.value = EspFlashStage.Identifying
                esp.identify()
            }
            when (val decision = report.decision) {
                is EspChipDecision.Accepted -> {
                    _stage.value = EspFlashStage.ReadyToConfirm(report, armed = false)
                    true
                }
                is EspChipDecision.UnsupportedChip -> fail(EspFlashError.CHIP_UNSUPPORTED, decision.name)
                EspChipDecision.SecureDownload -> fail(EspFlashError.SECURE_DOWNLOAD)
                EspChipDecision.FlashEncryption -> fail(EspFlashError.FLASH_ENCRYPTION)
                EspChipDecision.SecureBoot -> fail(EspFlashError.SECURE_BOOT)
                EspChipDecision.Unknown -> fail(EspFlashError.CHIP_UNKNOWN)
            }
        } catch (error: EspFlashException) {
            fail(error)
        }
    }

    /** 第一步确认。只在识别通过后有效。 */
    fun arm(): Boolean {
        val current = _stage.value as? EspFlashStage.ReadyToConfirm ?: return false
        _stage.value = current.copy(armed = true)
        return true
    }

    /** 撤销第一步确认（例如更换了镜像或偏移）。 */
    fun disarm() {
        val current = _stage.value as? EspFlashStage.ReadyToConfirm ?: return
        _stage.value = current.copy(armed = false)
    }

    /** 第二步确认后写入；未就绪或未 arm 时直接返回 false，不触碰设备。 */
    suspend fun flash(image: EspFirmwareImage): Boolean = guarded { flashInner(image) }

    private suspend fun flashInner(image: EspFirmwareImage): Boolean {
        val ready = _stage.value as? EspFlashStage.ReadyToConfirm ?: return false
        if (!ready.armed) return false
        val esp = flasher ?: return fail(EspFlashError.IO, "not connected")
        cancelRequested.set(false)
        _stage.value = EspFlashStage.Writing(0, image.size)
        return try {
            val md5 = withContext(io) {
                esp.write(
                    image,
                    onProgress = { written, total -> _stage.value = EspFlashStage.Writing(written, total) },
                    cancelled = { cancelRequested.get() },
                )
                _stage.value = EspFlashStage.Verifying
                esp.verify(image)
            }
            _stage.value = EspFlashStage.Resetting
            val resetSent = withContext(io) {
                try {
                    esp.clearForceDownloadBoot()
                    esp.hardReset()
                    true
                } catch (_: Exception) {
                    // 复位后设备立即断开，控制传输报错属预期；结果已由 MD5 确认。
                    false
                }
            }
            closeTransport()
            _stage.value = EspFlashStage.Done(md5, resetSent)
            true
        } catch (error: EspFlashException) {
            fail(error)
        }
    }

    /**
     * 统一收尾：协程被取消（如页面销毁）时也要关闭 USB 通道，否则连接泄漏、设备一直被占用；
     * 其他意外异常按 IO 失败处理。`withContext(io)` 会等阻塞块返回后才抛出取消，
     * 所以这里关闭通道时不会与 IO 线程上的 bulkTransfer 并发。
     */
    private suspend fun guarded(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (error: CancellationException) {
        closeTransport()
        _stage.value = EspFlashStage.Failed(EspFlashError.CANCELLED)
        throw error
    } catch (error: EspFlashException) {
        fail(error)
    } catch (error: Exception) {
        fail(EspFlashError.IO, error.message.orEmpty())
    }

    /** 请求取消：检测阶段立即停止，写入阶段在下一块之前停止。 */
    fun cancel() {
        cancelRequested.set(true)
        if (_stage.value is EspFlashStage.ReadyToConfirm) fail(EspFlashError.CANCELLED)
    }

    fun reset() {
        closeTransport()
        _stage.value = EspFlashStage.Idle
    }

    private fun fail(error: EspFlashException): Boolean = fail(
        when (error.kind) {
            EspFlashException.Kind.NO_SYNC -> EspFlashError.NO_SYNC
            EspFlashException.Kind.TIMEOUT -> EspFlashError.TIMEOUT
            EspFlashException.Kind.ROM_ERROR -> EspFlashError.ROM_ERROR
            EspFlashException.Kind.IO -> EspFlashError.IO
            EspFlashException.Kind.MD5_MISMATCH -> EspFlashError.MD5_MISMATCH
            EspFlashException.Kind.CANCELLED -> EspFlashError.CANCELLED
            EspFlashException.Kind.PROTOCOL -> EspFlashError.PROTOCOL
        },
        error.message.orEmpty(),
    )

    private fun fail(error: EspFlashError, detail: String = ""): Boolean {
        closeTransport()
        _stage.value = EspFlashStage.Failed(error, detail)
        return false
    }

    private fun closeTransport() {
        val current = transport ?: return
        transport = null
        flasher = null
        try {
            gateway.close(current)
        } catch (_: Exception) {
            // 关闭失败不影响状态：设备多半已经断开。
        }
    }
}
