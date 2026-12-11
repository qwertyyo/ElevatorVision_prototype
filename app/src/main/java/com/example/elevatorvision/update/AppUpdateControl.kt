package com.example.elevatorvision.update

import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.elevatorvision.BuildConfig
import com.example.elevatorvision.ui.theme.LocalElevatorColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal enum class UpdatePhase { CHECKING, DOWNLOADING, INSTALLING }

internal data class AppUpdateUiState(
    val available: AppRelease? = null,
    val phase: UpdatePhase? = null,
    val progress: Float = 0f
)

internal class AppUpdateController(
    private val uiStateProvider: () -> AppUpdateUiState,
    private val startupDialogProvider: () -> AppRelease?,
    val startUpdate: (AppRelease?) -> Unit,
    val dismissStartupDialog: (AppRelease) -> Unit
) {
    val uiState: AppUpdateUiState get() = uiStateProvider()
    val startupDialogRelease: AppRelease? get() = startupDialogProvider()
}

internal fun shouldShowStartupUpdateDialog(
    release: AppRelease?,
    promptedVersionCode: Long?,
    isBusy: Boolean
): Boolean = release != null && !isBusy && promptedVersionCode != release.versionCode

internal fun nextPromptedVersionCodeOnStart(
    dialogRelease: AppRelease?,
    existingRelease: AppRelease?,
    currentPrompted: Long?
): Long? = dialogRelease?.versionCode ?: existingRelease?.versionCode ?: currentPrompted

/**
 * Activity(AppRoot) 범위에서 앱 업데이트 상태·다운로드·설치 결과를 관리한다.
 * 홈 화면을 벗어나도 진행 중인 APK 다운로드와 시스템 설치 확인 화면이 유지된다.
 */
@Composable
internal fun rememberAppUpdateController(): AppUpdateController {
    val context = LocalContext.current
    val updater = remember(context) { GitHubAppUpdate(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var available by remember { mutableStateOf<AppRelease?>(null) }
    var startupDialogRelease by remember { mutableStateOf<AppRelease?>(null) }
    var promptedVersionCode by rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingInstallRelease by remember { mutableStateOf<AppRelease?>(null) }
    var phase by remember { mutableStateOf<UpdatePhase?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    val outcome by updateInstallOutcome.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)

    fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    suspend fun update(existingRelease: AppRelease?, requestPermission: () -> Unit) {
        if (phase != null) return
        promptedVersionCode = nextPromptedVersionCodeOnStart(
            dialogRelease = startupDialogRelease,
            existingRelease = existingRelease,
            currentPrompted = promptedVersionCode
        )
        startupDialogRelease = null
        phase = UpdatePhase.CHECKING
        var submitted = false
        try {
            val release = existingRelease ?: updater.check()
            available = release
            if (release == null) {
                message("현재 앱은 최신 버전이에요.")
                return
            }
            if (!context.packageManager.canRequestPackageInstalls()) {
                pendingInstallRelease = release
                requestPermission()
                return
            }
            pendingInstallRelease = null
            progress = 0f
            phase = UpdatePhase.DOWNLOADING
            updater.install(release) {
                progress = it
                if (it == 1f) phase = UpdatePhase.INSTALLING
            }
            submitted = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AppUpdate", "Update failed", e)
            message("앱 업데이트를 완료하지 못했어요. 인터넷 연결과 저장 공간을 확인한 뒤 다시 시도해 주세요.")
        } finally {
            if (!submitted) phase = null
        }
    }

    val installerPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val resumeRelease = pendingInstallRelease
        pendingInstallRelease = null
        if (context.packageManager.canRequestPackageInstalls()) {
            scope.launch { update(resumeRelease) { message("앱 설치 권한이 필요해요.") } }
        } else {
            message("앱 설치 권한을 허용하면 업데이트할 수 있어요.")
        }
    }

    fun startUpdate(existingRelease: AppRelease? = null) {
        scope.launch {
            update(existingRelease) {
                installerPermission.launch(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                )
            }
        }
    }

    fun dismissStartupDialog(release: AppRelease) {
        promptedVersionCode = release.versionCode
        startupDialogRelease = null
    }

    // 앱 시작 시 1회만 최신 버전 여부를 확인한다.
    LaunchedEffect(updater) {
        try {
            val release = updater.check()
            if (phase == null) {
                available = release
                if (shouldShowStartupUpdateDialog(release, promptedVersionCode, isBusy = false)) {
                    startupDialogRelease = release
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("AppUpdate", "Automatic version check unavailable", e)
        }
    }

    LaunchedEffect(outcome) {
        val result = outcome ?: return@LaunchedEffect
        updateInstallOutcome.compareAndSet(result, null)
        when (result.status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmation = result.confirmation
                // 시스템 설치 확인 화면으로 제어권이 넘어가므로 버튼이 영구 비활성화되지 않도록 상태를 해제한다.
                phase = null
                if (confirmation == null || runCatching { context.startActivity(confirmation) }.isFailure) {
                    message("설치 확인 화면을 열지 못했어요. 앱 업데이트를 다시 눌러 주세요.")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> phase = null
            else -> {
                phase = null
                val reason = when (result.status) {
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "휴대폰 보안 설정 또는 기기 정책이 설치를 차단했어요."
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "휴대폰 저장 공간이 부족해요."
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "앱 업데이트가 취소됐어요."
                    else -> "안드로이드가 업데이트를 설치하지 못했어요."
                }
                message(reason)
            }
        }
    }

    return remember {
        AppUpdateController(
            uiStateProvider = { AppUpdateUiState(available = available, phase = phase, progress = progress) },
            startupDialogProvider = { startupDialogRelease },
            startUpdate = ::startUpdate,
            dismissStartupDialog = ::dismissStartupDialog
        )
    }
}

@Composable
internal fun AppUpdateFooter(
    state: AppUpdateUiState,
    onUpdateClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalElevatorColors.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                state.available?.notes.orEmpty(),
                color = colors.textSecondary,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                enabled = state.phase == null,
                onClick = onUpdateClick
            ) {
                val label = when (state.phase) {
                    UpdatePhase.CHECKING -> "버전 확인 중"
                    UpdatePhase.DOWNLOADING -> "다운로드 ${(state.progress * 100).toInt()}%"
                    UpdatePhase.INSTALLING -> "설치 준비 중"
                    null -> if (state.available == null) "앱 업데이트" else "새 버전 설치"
                }
                Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }
        if (state.phase == UpdatePhase.DOWNLOADING) {
            LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
internal fun AppUpdateDialog(
    release: AppRelease?,
    onConfirm: (AppRelease) -> Unit,
    onDismiss: (AppRelease) -> Unit
) {
    if (release == null) return
    val colors = LocalElevatorColors.current
    val body = buildString {
        append("현재 앱은 최신 버전이 아닙니다.\n")
        append("현재 빌드 ${BuildConfig.VERSION_CODE} → 최신 빌드 ${release.versionCode}")
        if (release.notes.isNotBlank()) {
            append("\n\n변경 내용: ${release.notes}")
        }
    }
    AlertDialog(
        onDismissRequest = { onDismiss(release) },
        title = { Text("새 버전이 있습니다") },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = { onConfirm(release) }) {
                Text("지금 업데이트", color = colors.blueText, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss(release) }) {
                Text("나중에")
            }
        }
    )
}
