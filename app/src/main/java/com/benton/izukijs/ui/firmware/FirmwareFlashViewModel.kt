package com.benton.izukijs.ui.firmware

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.benton.izukijs.firmware.esp.EspFirmwareImage
import com.benton.izukijs.firmware.esp.EspFlashStage
import com.benton.izukijs.firmware.esp.EspFlashTarget
import com.benton.izukijs.firmware.esp.EspFlashWorkflow
import com.benton.izukijs.firmware.usb.UsbEspGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 所选文件与校验结果。[raw] 保留原始字节，切换写入位置时重新校验。 */
data class FirmwareFileState(
    val name: String,
    val raw: ByteArray?,
    val result: EspFirmwareImage.Result?,
    val readError: Boolean = false,
) {
    val image: EspFirmwareImage? get() = (result as? EspFirmwareImage.Result.Ok)?.image
}

data class FirmwareFlashUiState(
    val target: EspFlashTarget = EspFlashTarget.MERGED_AT_ZERO,
    val file: FirmwareFileState? = null,
    val loading: Boolean = false,
)

/**
 * 固件刷写页的状态：镜像选择与校验在这里，设备交互全部交给 [EspFlashWorkflow]。
 * 页面销毁时请求取消，写入会在下一块之前停下（板子仍在下载模式，可重新刷写）。
 */
class FirmwareFlashViewModel(private val application: Application) : ViewModel() {
    private val workflow = EspFlashWorkflow(UsbEspGateway(application))
    val stage: StateFlow<EspFlashStage> = workflow.stage

    private val _ui = MutableStateFlow(FirmwareFlashUiState())
    val ui: StateFlow<FirmwareFlashUiState> = _ui.asStateFlow()

    private var job: Job? = null

    fun pickFile(uri: Uri) {
        workflow.disarm()
        // 读新文件期间清掉旧镜像，避免旧文件仍可被确认并写入。
        _ui.update { it.copy(loading = true, file = null) }
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { displayName(uri) } ?: uri.lastPathSegment.orEmpty()
            val raw = withContext(Dispatchers.IO) { readCapped(uri) }
            _ui.update { state ->
                state.copy(
                    loading = false,
                    file = FirmwareFileState(
                        name = name,
                        raw = raw,
                        result = raw?.let { EspFirmwareImage.validate(it, state.target) },
                        readError = raw == null,
                    ),
                )
            }
        }
    }

    fun setTarget(target: EspFlashTarget) {
        workflow.disarm()
        _ui.update { state ->
            val file = state.file
            state.copy(
                target = target,
                file = file?.copy(result = file.raw?.let { EspFirmwareImage.validate(it, target) }),
            )
        }
    }

    fun connect() {
        if (job?.isActive == true) return
        job = viewModelScope.launch { workflow.connect() }
    }

    fun arm(): Boolean = !_ui.value.loading && _ui.value.file?.image != null && workflow.arm()

    fun flash() {
        if (_ui.value.loading) return
        val image = _ui.value.file?.image ?: return
        if (job?.isActive == true) return
        job = viewModelScope.launch { workflow.flash(image) }
    }

    fun cancel() = workflow.cancel()

    fun reset() {
        if (job?.isActive == true) return
        workflow.reset()
    }

    override fun onCleared() {
        workflow.cancel()
        // 有任务在 IO 线程上读写时不能在这里关闭连接（会与 bulkTransfer 并发）；
        // viewModelScope 随后被取消，由 workflow 在阻塞调用返回后自行关闭。
        if (job?.isActive != true) workflow.reset()
    }

    private fun displayName(uri: Uri): String? = runCatching {
        application.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    /** 超过上限时只读到上限 + 1 字节，交给校验报 TOO_LARGE，避免把大文件整份读入内存。 */
    private fun readCapped(uri: Uri): ByteArray? = runCatching {
        application.contentResolver.openInputStream(uri)?.use { input ->
            val limit = EspFirmwareImage.MAX_IMAGE_BYTES.toInt() + 1
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (out.size() < limit) {
                val count = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
                if (count < 0) break
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
    }.getOrNull()
}
