package com.example.elevatorvision

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import com.example.elevatorvision.kijun.KijunClassMap
import com.example.elevatorvision.kijun.KijunDownloadProgress
import com.example.elevatorvision.kijun.KijunSiteCache
import com.example.elevatorvision.ui.KijunWebViewPool
import com.example.elevatorvision.ui.LocalKijunWebViewPool
import com.example.elevatorvision.ui.theme.ElevatorVisionTheme
import com.example.elevatorvision.ui.theme.LocalElevatorColors
import com.example.elevatorvision.update.AppUpdateDialog
import com.example.elevatorvision.update.AppUpdateFooter
import com.example.elevatorvision.update.rememberAppUpdateController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch


class MainActivity : ComponentActivity() {
    private lateinit var kijunWebViewPool: KijunWebViewPool

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kijunWebViewPool = KijunWebViewPool(this)

        val preferences = getPreferences(MODE_PRIVATE)
        val systemBars = WindowCompat.getInsetsController(window, window.decorView)
        // 카메라 프리뷰 등 콘텐츠가 상태바/내비게이션바 뒤까지 완전히 채워지도록 엣지투엣지 활성화
        WindowCompat.setDecorFitsSystemWindows(window, false)

        setContent {
            var lightTheme by remember { mutableStateOf(preferences.getBoolean("light_theme", false)) }
            SideEffect {
                systemBars.isAppearanceLightStatusBars = lightTheme
                systemBars.isAppearanceLightNavigationBars = lightTheme
            }
            ElevatorVisionTheme(light = lightTheme) {
                CompositionLocalProvider(LocalKijunWebViewPool provides kijunWebViewPool) {
                    val scheme = MaterialTheme.colorScheme
                    Surface(Modifier.fillMaxSize(), color = if (lightTheme) scheme.background else scheme.surface) {
                        AppRoot(onToggleTheme = {
                            lightTheme = !lightTheme
                            preferences.edit().putBoolean("light_theme", lightTheme).apply()
                        })
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::kijunWebViewPool.isInitialized) {
            kijunWebViewPool.onHostResume()
        }
    }

    override fun onPause() {
        if (::kijunWebViewPool.isInitialized) {
            kijunWebViewPool.onHostPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::kijunWebViewPool.isInitialized) {
            kijunWebViewPool.destroy()
        }
        super.onDestroy()
    }
}

/* ======================= Simple Nav ======================= */

private sealed class Screen {
    object Home : Screen()
    object Camera : Screen()
    object Search : Screen()
    object Storage : Screen()
    data class StorageDetail(val sessionId: String) : Screen()
}

private val ScreenStackSaver = listSaver<List<Screen>, String>(
    save = { stack ->
        stack.map { screen ->
            when (screen) {
                Screen.Home -> "home"
                Screen.Camera -> "camera"
                Screen.Search -> "search"
                Screen.Storage -> "storage"
                is Screen.StorageDetail -> "detail:${screen.sessionId}"
            }
        }
    },
    restore = { saved ->
        saved.mapNotNull { token ->
            when {
                token == "home" -> Screen.Home
                token == "camera" -> Screen.Camera
                token == "search" -> Screen.Search
                token == "storage" -> Screen.Storage
                token.startsWith("detail:") -> Screen.StorageDetail(token.removePrefix("detail:"))
                else -> null
            }
        }.ifEmpty { listOf(Screen.Home) }
    }
)

@Composable
private fun AppRoot(onToggleTheme: () -> Unit) {
    // 저장소는 첫 화면에서도, 촬영 화면에서도 들어가므로 뒤로가기는 들어온 순서대로 되돌린다
    var stack by rememberSaveable(stateSaver = ScreenStackSaver) { mutableStateOf(listOf<Screen>(Screen.Home)) }
    fun push(s: Screen) { stack = stack + s }
    fun pop() { if (stack.size > 1) stack = stack.dropLast(1) }

    val appContext = LocalContext.current.applicationContext
    remember { KijunClassMap.load(appContext) }

    val cache = remember { KijunSiteCache(appContext) }
    val webViewPool = LocalKijunWebViewPool.current
    val colors = LocalElevatorColors.current
    val scope = rememberCoroutineScope()
    val updateController = rememberAppUpdateController()

    fun idleKijunStatus(): KijunStatus = when {
        cache.hasCompleteOfflineCopy() -> KijunStatus.SAVED
        cache.hasIndex() -> KijunStatus.PARTIAL
        else -> KijunStatus.NONE
    }
    var kijunStatus by remember { mutableStateOf(idleKijunStatus()) }
    val progressFlow = remember { MutableStateFlow<KijunDownloadProgress?>(null) }
    val kijunProgress by progressFlow.collectAsState()

    suspend fun updateOfflineCopy(manual: Boolean) {
        if (kijunStatus == KijunStatus.UPDATING) return
        if (!cache.isOnline()) {
            if (manual) Toast.makeText(appContext, "인터넷 연결 후 다시 시도해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        kijunStatus = KijunStatus.UPDATING
        progressFlow.value = null
        var completedNormally = false
        val fresh = try {
            cache.prefetchAll(manual) { progressFlow.value = it }.also {
                completedNormally = true
            }
        } finally {
            progressFlow.value = null
            if (!completedNormally) {
                kijunStatus = idleKijunStatus()
            }
        }
        kijunStatus = if (fresh) KijunStatus.LATEST else idleKijunStatus()
        if (manual) {
            val message = if (fresh) "오프라인 검사기준과 그림을 모두 저장했습니다."
            else "오프라인 저장본을 다 받지 못했습니다. 다시 시도해 주세요."
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(cache) {
        if (cache.canAutoUpdate()) updateOfflineCopy(manual = false)
    }

    val onHome = stack.last() == Screen.Home

    LaunchedEffect(onHome) {
        if (onHome && kijunStatus == KijunStatus.NONE) {
            kijunStatus = idleKijunStatus()
        }
    }

    // 로컬 저장본이 준비돼 있고 첫 화면에 머무를 때만 WebView를 미리 파싱해 두어 진입 지연을 없앤다.
    LaunchedEffect(onHome, kijunStatus, colors.light) {
        if (onHome && kijunStatus != KijunStatus.UPDATING && cache.hasIndex()) {
            webViewPool?.warmUp(cache, colors)
        }
    }

    BackHandler(enabled = stack.size > 1) { pop() }

    when (val s = stack.last()) {
        Screen.Home -> HomeScreen(
            kijunStatus = kijunStatus,
            kijunProgress = kijunProgress,
            onToggleTheme = onToggleTheme,
            onUpdateKijun = { scope.launch { updateOfflineCopy(manual = true) } },
            onStartLive = { push(Screen.Camera) },
            onOpenSearch = { push(Screen.Search) },
            onOpenStorage = { push(Screen.Storage) },
            onOpenSession = { id -> push(Screen.StorageDetail(id)) },
            updateControl = { modifier ->
                AppUpdateFooter(
                    state = updateController.uiState,
                    onUpdateClick = { updateController.startUpdate(null) },
                    modifier = modifier
                )
            }
        )
        Screen.Camera -> CameraScreen(
            onBack = { pop() },
            onOpenStorage = { push(Screen.Storage) }
        )
        Screen.Search -> SearchScreen(onBack = { pop() })
        Screen.Storage -> StorageScreen(
            onBack = { pop() },
            onOpenDetail = { id -> push(Screen.StorageDetail(id)) }
        )
        is Screen.StorageDetail -> StorageDetailScreen(
            sessionId = s.sessionId,
            onBack = { pop() }
        )
    }

    if (onHome) {
        AppUpdateDialog(
            release = updateController.startupDialogRelease,
            onConfirm = { release -> updateController.startUpdate(release) },
            onDismiss = { release -> updateController.dismissStartupDialog(release) }
        )
    }
}
