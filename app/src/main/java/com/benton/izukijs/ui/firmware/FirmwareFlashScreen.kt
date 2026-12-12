package com.benton.izukijs.ui.firmware

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.benton.izukijs.R
import com.benton.izukijs.firmware.esp.EspChip
import com.benton.izukijs.firmware.esp.EspFirmwareImage
import com.benton.izukijs.firmware.esp.EspFlashError
import com.benton.izukijs.firmware.esp.EspFlashStage
import com.benton.izukijs.firmware.esp.EspFlashTarget
import com.benton.izukijs.firmware.esp.EspRom
import com.benton.izukijs.ui.appViewModel
import com.benton.izukijs.ui.common.ConfirmDialog
import com.benton.izukijs.ui.common.IzukiPageScaffold
import com.benton.izukijs.ui.common.LocalSnackbarController
import com.benton.izukijs.ui.common.PageColumn
import com.benton.izukijs.ui.common.SectionCard
import com.benton.izukijs.ui.common.SectionGap
import kotlinx.coroutines.launch

/**
 * 固件刷写（ESP32-S3，实验）。设备交互全部在 [FirmwareFlashViewModel] / EspFlashWorkflow，
 * 这里只渲染阶段并收集两步确认。
 */
@Composable
fun FirmwareFlashScreen(onBack: () -> Unit) {
    val viewModel: FirmwareFlashViewModel = appViewModel { FirmwareFlashViewModel(it.application) }
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val stage by viewModel.stage.collectAsStateWithLifecycle()
    val snackbar = LocalSnackbarController.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var showFinalConfirm by remember { mutableStateOf(false) }

    val busy = stage is EspFlashStage.Writing || stage is EspFlashStage.Verifying || stage is EspFlashStage.Resetting
    // 写入中离开页面会取消写入并留下半截固件，返回键只给提示。
    BackHandler(enabled = busy) {
        scope.launch { snackbar.show(resources.getString(R.string.firmware_flash_busy_back)) }
    }
    val view = LocalView.current
    DisposableEffect(busy) {
        view.keepScreenOn = busy
        onDispose { view.keepScreenOn = false }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.pickFile(uri)
    }

    IzukiPageScaffold(
        title = { Text(stringResource(R.string.firmware_flash_title)) },
        onBack = { if (!busy) onBack() },
    ) { padding ->
        PageColumn(
            modifier = Modifier
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            SectionCard(stringResource(R.string.firmware_flash_warning_title)) {
                Hint(stringResource(R.string.firmware_flash_warning_desc))
            }
            Spacer(Modifier.height(SectionGap))
            SectionCard(stringResource(R.string.firmware_flash_download_mode_title)) {
                Hint(stringResource(R.string.firmware_flash_download_mode_desc))
            }
            Spacer(Modifier.height(SectionGap))
            ImageCard(
                ui = ui,
                enabled = !busy,
                onPick = { picker.launch(arrayOf("application/octet-stream", "*/*")) },
                onTarget = viewModel::setTarget,
            )
            Spacer(Modifier.height(SectionGap))
            DeviceCard(
                stage = stage,
                imageReady = ui.file?.image != null,
                onConnect = viewModel::connect,
                onArm = {
                    if (!viewModel.arm()) {
                        scope.launch { snackbar.show(resources.getString(R.string.firmware_flash_need_image)) }
                    }
                },
                onFlash = { showFinalConfirm = true },
                onCancel = viewModel::cancel,
                onReset = viewModel::reset,
            )
            Spacer(Modifier.height(SectionGap))
        }
    }

    val image = ui.file?.image
    if (showFinalConfirm && image != null) {
        val range = EspRom.erasedRange(image.offset, image.size)
        ConfirmDialog(
            title = stringResource(R.string.firmware_flash_confirm_title),
            message = stringResource(
                R.string.firmware_flash_confirm_message,
                ui.file?.name.orEmpty(),
                hex(image.offset),
                image.size,
                image.sha256.take(16),
                hex(range.first),
                hex(range.last + 1),
            ),
            confirmLabel = stringResource(R.string.firmware_flash_confirm_go),
            destructive = true,
            onConfirm = {
                showFinalConfirm = false
                viewModel.flash()
            },
            onDismiss = { showFinalConfirm = false },
        )
    }
}

@Composable
private fun ImageCard(
    ui: FirmwareFlashUiState,
    enabled: Boolean,
    onPick: () -> Unit,
    onTarget: (EspFlashTarget) -> Unit,
) {
    SectionCard(stringResource(R.string.firmware_flash_image_title)) {
        EspFlashTarget.entries.forEach { target ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = ui.target == target,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onTarget(target) },
                    ),
            ) {
                RadioButton(selected = ui.target == target, onClick = null, enabled = enabled)
                Text(
                    stringResource(
                        when (target) {
                            EspFlashTarget.MERGED_AT_ZERO -> R.string.firmware_flash_target_merged
                            EspFlashTarget.APP_AT_0X10000 -> R.string.firmware_flash_target_app
                        },
                    ),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onPick, enabled = enabled && !ui.loading, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.firmware_flash_pick))
        }
        val file = ui.file ?: return@SectionCard
        Spacer(Modifier.height(8.dp))
        Hint(stringResource(R.string.firmware_flash_file_name, file.name))
        if (file.readError) {
            ErrorText(stringResource(R.string.firmware_flash_read_failed))
            return@SectionCard
        }
        when (val result = file.result) {
            is EspFirmwareImage.Result.Ok -> {
                val image = result.image
                Hint(stringResource(R.string.firmware_flash_file_size, image.size))
                Hint(stringResource(R.string.firmware_flash_file_sha256, image.sha256))
                Hint(stringResource(R.string.firmware_flash_file_flash_size, image.flashSizeBytes / (1024 * 1024)))
            }
            is EspFirmwareImage.Result.Invalid -> ErrorText(invalidText(result))
            null -> Unit
        }
    }
}

@Composable
private fun DeviceCard(
    stage: EspFlashStage,
    imageReady: Boolean,
    onConnect: () -> Unit,
    onArm: () -> Unit,
    onFlash: () -> Unit,
    onCancel: () -> Unit,
    onReset: () -> Unit,
) {
    SectionCard(stringResource(R.string.firmware_flash_device_title)) {
        Text(stageText(stage), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(8.dp))
        when (stage) {
            EspFlashStage.Idle -> Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.firmware_flash_connect))
            }
            EspFlashStage.Detecting, EspFlashStage.AwaitingPermission, is EspFlashStage.Syncing,
            EspFlashStage.Identifying,
            -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
            is EspFlashStage.ReadyToConfirm -> {
                val security = stage.report.security
                Hint(stringResource(R.string.firmware_flash_chip, EspChip.ESP32S3.displayName))
                if (security != null) {
                    Hint(
                        stringResource(
                            R.string.firmware_flash_security,
                            "0x%08x".format(security.flags),
                            security.flashCryptCount,
                        ),
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (!stage.armed) {
                    Button(onClick = onArm, enabled = imageReady, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.firmware_flash_step1))
                    }
                } else {
                    Button(
                        onClick = onFlash,
                        enabled = imageReady,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.firmware_flash_step2))
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
            is EspFlashStage.Writing -> {
                val fraction = if (stage.total > 0) stage.written.toFloat() / stage.total else 0f
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.firmware_flash_stop))
                }
            }
            EspFlashStage.Verifying, EspFlashStage.Resetting ->
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            is EspFlashStage.Done -> {
                Hint(stringResource(R.string.firmware_flash_done_md5, stage.md5))
                if (!stage.resetSent) Hint(stringResource(R.string.firmware_flash_done_manual_reset))
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onReset, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.firmware_flash_again))
                }
            }
            is EspFlashStage.Failed -> {
                ErrorText(errorText(stage.error))
                if (stage.detail.isNotBlank()) Hint(stage.detail)
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onReset, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.firmware_flash_again))
                }
            }
        }
    }
}

@Composable
private fun stageText(stage: EspFlashStage): String = when (stage) {
    EspFlashStage.Idle -> stringResource(R.string.firmware_flash_stage_idle)
    EspFlashStage.Detecting -> stringResource(R.string.firmware_flash_stage_detecting)
    EspFlashStage.AwaitingPermission -> stringResource(R.string.firmware_flash_stage_permission)
    is EspFlashStage.Syncing -> stringResource(R.string.firmware_flash_stage_syncing, stage.attempt + 1)
    EspFlashStage.Identifying -> stringResource(R.string.firmware_flash_stage_identifying)
    is EspFlashStage.ReadyToConfirm -> stringResource(
        if (stage.armed) R.string.firmware_flash_stage_armed else R.string.firmware_flash_stage_ready,
    )
    is EspFlashStage.Writing -> stringResource(R.string.firmware_flash_stage_writing, stage.written, stage.total)
    EspFlashStage.Verifying -> stringResource(R.string.firmware_flash_stage_verifying)
    EspFlashStage.Resetting -> stringResource(R.string.firmware_flash_stage_resetting)
    is EspFlashStage.Done -> stringResource(R.string.firmware_flash_stage_done)
    is EspFlashStage.Failed -> stringResource(R.string.firmware_flash_stage_failed)
}

@Composable
private fun errorText(error: EspFlashError): String = stringResource(
    when (error) {
        EspFlashError.NO_DEVICE -> R.string.firmware_flash_err_no_device
        EspFlashError.PERMISSION_DENIED -> R.string.firmware_flash_err_permission
        EspFlashError.OPEN_FAILED -> R.string.firmware_flash_err_open
        EspFlashError.NO_SYNC -> R.string.firmware_flash_err_no_sync
        EspFlashError.CHIP_UNSUPPORTED -> R.string.firmware_flash_err_chip
        EspFlashError.SECURE_DOWNLOAD -> R.string.firmware_flash_err_secure_download
        EspFlashError.FLASH_ENCRYPTION -> R.string.firmware_flash_err_encryption
        EspFlashError.SECURE_BOOT -> R.string.firmware_flash_err_secure_boot
        EspFlashError.CHIP_UNKNOWN -> R.string.firmware_flash_err_chip_unknown
        EspFlashError.TIMEOUT -> R.string.firmware_flash_err_timeout
        EspFlashError.ROM_ERROR -> R.string.firmware_flash_err_rom
        EspFlashError.IO -> R.string.firmware_flash_err_io
        EspFlashError.MD5_MISMATCH -> R.string.firmware_flash_err_md5
        EspFlashError.CANCELLED -> R.string.firmware_flash_err_cancelled
        EspFlashError.PROTOCOL -> R.string.firmware_flash_err_protocol
    },
)

@Composable
private fun invalidText(result: EspFirmwareImage.Result.Invalid): String = when (result.reason) {
    EspFirmwareImage.Reason.EMPTY -> stringResource(R.string.firmware_flash_bad_empty)
    EspFirmwareImage.Reason.TOO_LARGE -> stringResource(R.string.firmware_flash_bad_too_large)
    EspFirmwareImage.Reason.BAD_MAGIC -> stringResource(R.string.firmware_flash_bad_magic, result.detail)
    EspFirmwareImage.Reason.HEADER_TOO_SHORT -> stringResource(R.string.firmware_flash_bad_header)
    EspFirmwareImage.Reason.WRONG_CHIP -> stringResource(R.string.firmware_flash_bad_chip, result.detail)
    EspFirmwareImage.Reason.BAD_FLASH_SIZE -> stringResource(R.string.firmware_flash_bad_flash_size)
    EspFirmwareImage.Reason.EXCEEDS_FLASH -> stringResource(R.string.firmware_flash_bad_exceeds, result.detail)
    EspFirmwareImage.Reason.NOT_MERGED -> stringResource(R.string.firmware_flash_bad_not_merged)
    EspFirmwareImage.Reason.MERGED_AS_APP -> stringResource(R.string.firmware_flash_bad_merged_as_app)
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ErrorText(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

private fun hex(value: Long): String = "0x%x".format(value)
