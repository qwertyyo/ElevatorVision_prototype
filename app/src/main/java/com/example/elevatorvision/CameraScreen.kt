package com.example.elevatorvision

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Observer
import com.example.elevatorvision.ui.theme.LocalElevatorColors
import com.example.elevatorvision.kijun.KijunClassMap
import com.example.elevatorvision.ui.BackCircleButton
import com.example.elevatorvision.ui.BoundingBoxOverlay
import com.example.elevatorvision.ui.InfoChip
import com.example.elevatorvision.ui.KijunSheet
import com.example.elevatorvision.ui.PillChip
import com.example.elevatorvision.ui.ShutterButton
import com.example.elevatorvision.ui.theme.DetectionAccent
import com.example.elevatorvision.ui.theme.DetectionLabelBackground
import com.example.elevatorvision.yolo.DetectionResult
import com.example.elevatorvision.yolo.YoloDetector
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.Locale

// 한 프레임의 사진·인식 결과·크롭 정보를 한 덩어리로 묶어 둔다. 셔터는 항상 같은 프레임의 세 값을 함께 가져간다.
private data class LiveResult(
    val frame: Bitmap,
    val detections: List<DetectionResult>,
    val cropInfo: CenterCropInfo
)

/** Measures completed detection frames, including camera wait time between callbacks. */
private class DetectionPerformanceLogger(private val inputSize: Int) {
    private var warmupFrames = 3
    private var windowStart = 0L
    private var frames = 0
    private var convertNs = 0L
    private var prepareNs = 0L
    private var detectNs = 0L

    fun record(start: Long, converted: Long, prepared: Long, finished: Long) {
        if (warmupFrames > 0) {
            warmupFrames--
            return
        }
        if (windowStart == 0L) windowStart = start
        frames++
        convertNs += converted - start
        prepareNs += prepared - converted
        detectNs += finished - prepared
        val elapsed = finished - windowStart
        if (elapsed < 2_000_000_000L) return
        val divisor = frames * 1_000_000.0
        Log.i("DetectionPerformance", String.format(
            Locale.US,
            "backend=CPU input=%d fps=%.2f convert_ms=%.1f prepare_ms=%.1f detect_ms=%.1f",
            inputSize, frames * 1_000_000_000.0 / elapsed,
            convertNs / divisor, prepareNs / divisor, detectNs / divisor
        ))
        windowStart = 0L
        frames = 0
        convertNs = 0L
        prepareNs = 0L
        detectNs = 0L
    }
}

// "지금 보이는 부품" 칩: 프레임마다 순서가 바뀌면 누르기 어려워서 처음 보인 순서를 유지하고,
// 이 시간 동안 안 보이면 뺀다.
private const val PART_CHIP_HOLD_MS = 2500L

private val ZOOM_PRESETS = listOf(1f, 2f, 5f)

@OptIn(ExperimentalCamera2Interop::class)
@Composable
fun CameraScreen(
    onBack: () -> Unit,
    onOpenStorage: () -> Unit
) {
    val colors = LocalElevatorColors.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    /* ---------- Permission ---------- */
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            hasPermission = it
        }

    LaunchedEffect(Unit) {
        if (!hasPermission) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    /* ---------- YOLO ---------- */
    val yoloDetector = remember { YoloDetector(context) }

    /* ---------- 카메라 컨트롤 (손전등, 줌, 포커스용) ---------- */
    var camera by remember { mutableStateOf<Camera?>(null) }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }
    var separateWideLenses by remember { mutableStateOf(emptyList<RearLens>()) }
    val separateWideLens = separateWideLenses.firstOrNull()
    var flashOn by remember { mutableStateOf(false) }
    var zoomRatio by remember { mutableStateOf(1f) }
    var minZoomRatio by remember { mutableStateOf(1f) }
    var maxZoomRatio by remember { mutableStateOf(1f) }
    val selectedLens = separateWideLens?.takeIf { zoomRatio < 1f }
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    var focusMarker by remember { mutableStateOf<Offset?>(null) }
    var liveTopBarHeight by remember { mutableIntStateOf(0) }
    var liveControlsHeight by remember { mutableIntStateOf(0) }
    val coroutineScope = rememberCoroutineScope()

    // YOLO 추론은 무거운 작업이라 메인 스레드에서 돌리면 화면 렌더링 자체가 끊긴다.
    // 전용 백그라운드 스레드에서 실행해서 메인 스레드(=Compose 렌더링, 제스처 처리)를 막지 않게 한다.
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose {
            // 카메라 화면에 들어올 때마다 모델을 새로 로드하므로, 떠날 때 닫지 않으면 네이티브
            // 메모리가 계속 쌓인다. 진행 중인 추론이 끝난 뒤 닫히도록 같은 분석 스레드에 넣는다.
            analysisExecutor.execute { yoloDetector.close() }
            analysisExecutor.shutdown()
        }
    }

    // 화면(UI)은 세로로 완전히 고정한다(매니페스트 screenOrientation="portrait").
    // 폰의 물리적 회전은 모델 입력과 라벨 방향에만 적용한다.
    var physicalRotation by remember { mutableStateOf(Surface.ROTATION_0) }
    DisposableEffect(Unit) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                physicalRotation = when (orientation) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
            }
        }
        if (listener.canDetectOrientation()) listener.enable()
        onDispose { listener.disable() }
    }

    /* ---------- LIVE ---------- */
    var liveResult by remember { mutableStateOf<LiveResult?>(null) }
    val liveDetections = remember(liveResult) {
        liveResult?.detections?.sortedByDescending { it.confidence } ?: emptyList()
    }
    var visibleParts by remember { mutableStateOf(listOf<Pair<String, Long>>()) }
    LaunchedEffect(liveResult) {
        val now = System.currentTimeMillis()
        val seen = liveDetections.mapNotNull { it.className }.toSet()
        val kept = visibleParts
            .map { (name, t) -> if (name in seen) name to now else name to t }
            .filter { (_, t) -> now - t < PART_CHIP_HOLD_MS }
        val known = kept.map { it.first }.toSet()
        visibleParts = kept + seen.filter { it !in known }.map { it to now }
    }
    var liveSheetClass by remember { mutableStateOf<String?>(null) }

    /* ---------- CAPTURED ---------- */
    var captured by remember { mutableStateOf<LiveResult?>(null) }

    BackHandler(enabled = captured != null) {
        captured = null
    }

    /* ======================= UI ======================= */

    Box(
        Modifier
            .fillMaxSize()
            .background(if (hasPermission) colors.cameraBackdrop else if (colors.light) colors.background else Color.Black)
    ) {

        if (!hasPermission) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("부품을 인식하려면 카메라 권한이 필요합니다.", color = colors.textPrimary, fontSize = 15.sp)
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accentCard)
                ) {
                    Text("카메라 권한 요청")
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onBack) { Text("첫 화면으로", color = colors.textSecondary) }
            }
            return@Box
        }

        val shot = captured

        /* ---------- LIVE ---------- */
        if (shot == null) {
            val density = LocalDensity.current
            val liveFrameArea = Modifier.fillMaxSize().padding(
                top = with(density) { liveTopBarHeight.toDp() },
                bottom = with(density) { liveControlsHeight.toDp() }
            )

            AndroidView(
                modifier = liveFrameArea,
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FIT_CENTER
                        previewViewRef = this
                    }
                },
                onRelease = { if (previewViewRef === it) previewViewRef = null }
            )

            DisposableEffect(Unit) {
                var active = true
                if (cameraProvider == null) {
                    val future = ProcessCameraProvider.getInstance(context)
                    future.addListener({
                        if (active) {
                            val provider = future.get()
                            val primary = CameraSelector.DEFAULT_BACK_CAMERA
                                .filter(provider.availableCameraInfos).firstOrNull()
                            val zoom = primary?.zoomState?.value
                            val nativeMinZoom = zoom?.minZoomRatio ?: 1f
                            separateWideLenses = if (primary != null && nativeMinZoom >= 1f) {
                                findSeparateWideLenses(context, provider, primary)
                            } else emptyList()
                            minZoomRatio = separateWideLenses.firstOrNull()?.ratio ?: nativeMinZoom
                            maxZoomRatio = zoom?.maxZoomRatio ?: 1f
                            zoomRatio = minZoomRatio
                            cameraProvider = provider
                        }
                    }, mainExecutor)
                }
                onDispose { active = false }
            }

            val provider = cameraProvider
            val view = previewViewRef
            if (provider != null && view != null) {
                DisposableEffect(provider, view, lifecycleOwner, selectedLens) {
                    var active = true
                    val previewBuilder = Preview.Builder().setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .build()
                    )
                    val analysisBuilder = ImageAnalysis.Builder()
                        .setResolutionSelector(
                            ResolutionSelector.Builder()
                                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                                .setResolutionStrategy(
                                    ResolutionStrategy(
                                        Size(1280, 960),
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                                    )
                                )
                                .build()
                        )
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    selectedLens?.physicalId?.let { id ->
                        Camera2Interop.Extender(previewBuilder).setPhysicalCameraId(id)
                        Camera2Interop.Extender(analysisBuilder).setPhysicalCameraId(id)
                    }
                    val preview = previewBuilder.build().also { it.setSurfaceProvider(view.surfaceProvider) }
                    val analysis = analysisBuilder.build()
                    // FIT uses the largest sensor area shared by both streams, independent of screen shape.
                    val group = UseCaseGroup.Builder()
                        .setViewPort(ViewPort.Builder(Rational(3, 4), Surface.ROTATION_0)
                            .setScaleType(ViewPort.FIT)
                            .build())
                        .addUseCase(preview)
                        .addUseCase(analysis)
                        .build()
                    fun tryNextLens() {
                        separateWideLenses = separateWideLenses.drop(1)
                        minZoomRatio = separateWideLenses.firstOrNull()?.ratio ?: 1f
                        zoomRatio = minZoomRatio
                    }
                    val boundCamera = try {
                        provider.bindToLifecycle(
                            lifecycleOwner, selectedLens?.selector ?: CameraSelector.DEFAULT_BACK_CAMERA, group
                        )
                    } catch (e: IllegalArgumentException) {
                        if (selectedLens == null) throw e
                        Log.w("CameraScreen", "Wide camera rejected preview and analysis", e)
                        tryNextLens()
                        null
                    }
                    if (boundCamera == null) {
                        onDispose { provider.unbind(preview, analysis) }
                    } else {
                        camera = boundCamera
                        val stateObserver = Observer<CameraState> { state ->
                            val error = state.error?.code
                            if (active && selectedLens != null &&
                                (error == CameraState.ERROR_STREAM_CONFIG || error == CameraState.ERROR_CAMERA_FATAL_ERROR)
                            ) {
                                active = false
                                tryNextLens()
                            }
                        }
                        if (selectedLens != null) boundCamera.cameraInfo.cameraState.observe(lifecycleOwner, stateObserver)
                        if (flashOn && boundCamera.cameraInfo.hasFlashUnit()) {
                            boundCamera.cameraControl.enableTorch(true)
                        }
                        val performance = DetectionPerformanceLogger(yoloDetector.inputSize)
                        analysis.setAnalyzer(analysisExecutor) { image ->
                            try {
                                val started = SystemClock.elapsedRealtimeNanos()
                                val bmp = ImageUtils.imageProxyToBitmap(image)
                                val converted = SystemClock.elapsedRealtimeNanos()
                                val crop = image.cropRect
                                val sharedFrame = Bitmap.createBitmap(bmp, crop.left, crop.top, crop.width(), crop.height())
                                if (sharedFrame !== bmp) bmp.recycle()
                                val baseRotationDegrees = image.imageInfo.rotationDegrees
                                val frame = ImageUtils.rotateBitmap(sharedFrame, baseRotationDegrees)
                                if (frame !== sharedFrame) sharedFrame.recycle()

                                val sensorRotation = boundCamera.cameraInfo.getSensorRotationDegrees(physicalRotation)
                                val rotation = (sensorRotation - baseRotationDegrees + 360) % 360
                                val prep = ImageUtils.prepareModelInputFullFrame(frame, yoloDetector.inputSize, rotation)
                                val prepared = SystemClock.elapsedRealtimeNanos()
                                val detections = try {
                                    val bounds = prep.cropInfo.modelContentBounds(rotated = true)
                                    yoloDetector.detect(prep.input).mapNotNull { detection ->
                                        val box = RectF(detection.left, detection.top, detection.right, detection.bottom)
                                        if (!box.intersect(bounds)) return@mapNotNull null
                                        detection.copy(
                                            left = box.left, top = box.top, right = box.right, bottom = box.bottom
                                        )
                                    }
                                } finally {
                                    prep.input.recycle()
                                }

                                // Publish the image and its detections together, only while this lens is active.
                                mainExecutor.execute {
                                    if (active) liveResult = LiveResult(frame, detections, prep.cropInfo)
                                    else frame.recycle()
                                }
                                performance.record(started, converted, prepared, SystemClock.elapsedRealtimeNanos())
                            } finally {
                                image.close()
                            }
                        }

                        onDispose {
                            active = false
                            boundCamera.cameraInfo.cameraState.removeObserver(stateObserver)
                            analysis.clearAnalyzer()
                            provider.unbind(preview, analysis)
                            camera = null
                            liveResult = null
                            visibleParts = emptyList()
                        }
                    }
                }
            }

            LaunchedEffect(camera, zoomRatio, selectedLens) {
                val boundCamera = camera ?: return@LaunchedEffect
                boundCamera.cameraInfo.zoomState.value?.let { state ->
                    val ratio = zoomRatio / (selectedLens?.ratio ?: 1f)
                    boundCamera.cameraControl.setZoomRatio(ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio))
                }
            }

            // 핀치 줌(2손가락) + 탭 포커스 제스처 레이어 — 카메라 프리뷰 위, 인식 박스 아래
            Box(
                modifier = liveFrameArea
                    .pointerInput(camera) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            do {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.size >= 2) {
                                    val zoomChange = event.calculateZoom()
                                    if (zoomChange != 1f) {
                                        val newRatio = (zoomRatio * zoomChange)
                                            .coerceIn(minZoomRatio, maxZoomRatio)
                                        zoomRatio = newRatio
                                    }
                                    event.changes.forEach { it.consume() }
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    }
                    .pointerInput(camera, previewViewRef) {
                        detectTapGestures { offset ->
                            val pv = previewViewRef ?: return@detectTapGestures
                            val frame = liveResult?.frame ?: return@detectTapGestures
                            val scale = minOf(size.width.toFloat() / frame.width, size.height.toFloat() / frame.height)
                            val left = (size.width - frame.width * scale) / 2f
                            val top = (size.height - frame.height * scale) / 2f
                            if (offset.x < left || offset.x >= size.width - left ||
                                offset.y < top || offset.y >= size.height - top
                            ) return@detectTapGestures
                            val point = pv.meteringPointFactory.createPoint(offset.x, offset.y)
                            val action = FocusMeteringAction.Builder(
                                point,
                                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                            ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                            camera?.cameraControl?.startFocusAndMetering(action)

                            focusMarker = offset
                            coroutineScope.launch {
                                delay(700)
                                focusMarker = null
                            }
                        }
                    }
            ) {
                val marker = focusMarker
                if (marker != null) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawCircle(
                            color = DetectionAccent,
                            radius = 38f,
                            center = marker,
                            style = Stroke(width = 3f)
                        )
                    }
                }
            }

            BoundingBoxOverlay(
                modifier = liveFrameArea,
                detections = liveDetections,
                cropInfo = liveResult?.cropInfo,
                fitFrame = true,
                onBoxClick = { i -> liveSheetClass = liveDetections.getOrNull(i)?.className }
            )

            // 상단 바: 뒤로 + 인식 상태 + 부품 수
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { liveTopBarHeight = it.height }
                    .background(colors.cameraBar)
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BackCircleButton(
                    contentDescription = "첫 화면으로",
                    background = colors.cameraButton,
                    onClick = onBack
                )
                Spacer(Modifier.width(12.dp))
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(colors.green)
                )
                Spacer(Modifier.width(7.dp))
                Text("AI 인식 중", color = colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text("부품 ${liveDetections.size}개", color = colors.textMuted, fontSize = 13.sp)
            }

            // 하단 패널: 지금 보이는 부품 칩 + 줌 + 저장소/셔터/손전등
            // 검사기준 시트가 떠 있는 동안은 겹치지 않게 숨긴다.
            if (liveSheetClass == null) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .onSizeChanged { liveControlsHeight = it.height }
                        .background(colors.cameraControls)
                        .navigationBarsPadding()
                        .padding(top = 14.dp, bottom = 22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("지금 보이는 부품 · 누르면 검사기준", color = colors.textMuted, fontSize = 12.sp)
                        if (visibleParts.isEmpty()) {
                            Text(
                                "부품을 화면 가운데에 오도록 비춰 보세요",
                                color = colors.textSecondary,
                                fontSize = 14.sp,
                                modifier = Modifier.height(40.dp).wrapContentHeight(Alignment.CenterVertically)
                            )
                        } else {
                            Row(
                                modifier = Modifier.heightIn(min = 40.dp).horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                visibleParts.forEach { (name, _) ->
                                    PillChip(KijunClassMap.fullName(name), onClick = { liveSheetClass = name })
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                    ) {
                        val widePreset = minZoomRatio.takeIf { it < 1f }
                        val presets = listOfNotNull(widePreset) +
                            ZOOM_PRESETS.filter { it in minZoomRatio..(maxZoomRatio + 0.01f) }
                        val closestPreset = presets.minByOrNull { kotlin.math.abs(zoomRatio - it) }
                        presets.forEach { z ->
                            val selected = z == closestPreset && kotlin.math.abs(zoomRatio - z) < 0.05f
                            Box(
                                modifier = Modifier
                                    .height(32.dp)
                                    .widthIn(min = 44.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (selected) colors.selectedBg else colors.cameraButton)
                                    .clickable {
                                        zoomRatio = z.coerceIn(minZoomRatio, maxZoomRatio)
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    when {
                                        z == widePreset && separateWideLens != null -> "광각"
                                        z == widePreset -> String.format(Locale.US, "%.2f", z).trimEnd('0').trimEnd('.') + "×"
                                        else -> "${z.toInt()}×"
                                    },
                                    color = if (selected) colors.selectedFg else colors.textPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 28.dp)
                    ) {
                        TileButton(
                            icon = Icons.Filled.PhotoLibrary,
                            label = "저장소",
                            modifier = Modifier.align(Alignment.CenterStart),
                            onClick = onOpenStorage
                        )
                        ShutterButton(
                            modifier = Modifier.align(Alignment.Center),
                            onClick = { liveResult?.let { captured = it } }
                        )
                        TileButton(
                            icon = Icons.Filled.FlashOn,
                            label = if (flashOn) "손전등 끔" else "손전등 켬",
                            tint = colors.orange,
                            active = flashOn,
                            modifier = Modifier.align(Alignment.CenterEnd),
                            onClick = {
                                flashOn = !flashOn
                                camera?.cameraControl?.enableTorch(flashOn)
                            }
                        )
                    }
                }
            }

            liveSheetClass?.let { name ->
                KijunSheet(className = name, onDismiss = { liveSheetClass = null })
            }
            // 시트는 직접 그린 오버레이라 뒤로가기를 스스로 소비하지 않는다. 화면 전환 BackHandler보다
            // 나중에 등록해야 먼저 받는다.
            BackHandler(enabled = liveSheetClass != null) { liveSheetClass = null }
        }

        /* ---------- CAPTURED ---------- */
        else {
            CapturedView(
                bitmap = shot.frame,
                detections = shot.detections,
                cropInfo = shot.cropInfo,
                topBar = {
                    Row(
                        modifier = Modifier
                            .height(44.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(colors.cameraButton)
                            .clickable { captured = null }
                            .padding(start = 10.dp, end = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = null, tint = if (colors.light) colors.textPrimary else Color.White)
                        Spacer(Modifier.width(4.dp))
                        Text("다시 촬영", color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                    Spacer(Modifier.weight(1f))
                    InfoChip("정지 화면", background = colors.freezeBg, color = colors.freezeFg, bold = true)
                },
                actions = {
                    OutlinedButton(
                        onClick = onOpenStorage,
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = colors.surface,
                            contentColor = colors.textPrimary
                        ),
                        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline)
                    ) {
                        Text("저장소 보기", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    }
                    Button(
                        onClick = {
                            val ok = SessionStore.save(context, shot.frame, shot.detections, shot.cropInfo)
                            Toast.makeText(context, if (ok) "저장했습니다" else "저장하지 못했습니다", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accentCard, contentColor = Color.White)
                    ) {
                        Text("이 사진 저장", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
    }
}

/** 카메라·사진 화면 위쪽 반투명 바 높이 (상태바 + 위 8dp + 버튼 44dp + 아래 14dp) */
@Composable
private fun topBarHeight(): Dp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 66.dp

/** 라이브 화면 하단의 네모 아이콘 버튼 + 아래 글자 (저장소, 손전등) */
@Composable
private fun TileButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    tint: Color = LocalElevatorColors.current.textPrimary,
    active: Boolean = false,
    onClick: () -> Unit
) {
    val colors = LocalElevatorColors.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(if (active) tint.copy(alpha = 0.22f) else colors.surfaceVariant)
                .border(1.dp, if (active) tint else colors.outline, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        }
        Text(label, color = colors.textMuted, fontSize = 12.sp)
    }
}

/**
 * 촬영한 사진(또는 저장한 기록) 화면: 위에 사진 + 번호 박스, 아래에 인식된 부품 목록.
 * 박스나 목록을 누르면 그 부품의 검사기준 시트가 뜨고, 시트 안에서 이 사진의 다른 부품으로 바꿀 수 있다.
 */
@Composable
fun CapturedView(
    bitmap: Bitmap,
    detections: List<DetectionResult>,
    cropInfo: CenterCropInfo?,
    topBar: @Composable RowScope.() -> Unit,
    actions: (@Composable RowScope.() -> Unit)? = null
) {
    val colors = LocalElevatorColors.current
    val ordered = remember(detections) { detections.sortedByDescending { it.confidence }.take(20) }
    var selected by remember { mutableStateOf(-1) }
    val density = LocalDensity.current
    val overlapPx = with(density) { 22.dp.roundToPx() }

    Box(
        Modifier
            .fillMaxSize()
            .background(colors.cameraBackdrop)
    ) {
        // 사진은 아래 목록 패널의 둥근 모서리 밑까지(22dp) 이어지게 깐다
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                Box {
                    val fitFrame = cropInfo?.fullFrame == true
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = if (fitFrame) ContentScale.Fit else ContentScale.Crop
                    )
                    BoundingBoxOverlay(
                        modifier = Modifier.fillMaxSize(),
                        detections = ordered,
                        cropInfo = cropInfo,
                        numbered = true,
                        fitFrame = fitFrame,
                        labelTopInset = topBarHeight(),
                        onBoxClick = { selected = it }
                    )
                }
                CapturedPartsPanel(ordered, actions, onSelect = { selected = it })
            }
        ) { measurables, constraints ->
            val w = constraints.maxWidth
            val h = constraints.maxHeight
            val panel = measurables[1].measure(Constraints(minWidth = w, maxWidth = w, maxHeight = (h * 0.5f).toInt()))
            val photoH = (h - panel.height + overlapPx).coerceIn(0, h)
            val photo = measurables[0].measure(Constraints.fixed(w, photoH))
            layout(w, h) {
                photo.place(0, 0)
                panel.place(0, h - panel.height)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.cameraBar)
                .statusBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = topBar
        )

        val current = ordered.getOrNull(selected)
        if (current != null) {
            KijunSheet(
                className = current.className ?: "Unknown",
                onDismiss = { selected = -1 },
                siblings = ordered.mapIndexed { i, d -> "${i + 1} ${KijunClassMap.shortName(d.className ?: "Unknown")}" },
                selectedSibling = selected,
                onSelectSibling = { selected = it }
            )
        }
        BackHandler(enabled = current != null) { selected = -1 }
    }
}

@Composable
private fun CapturedPartsPanel(
    ordered: List<DetectionResult>,
    actions: (@Composable RowScope.() -> Unit)?,
    onSelect: (Int) -> Unit
) {
    val colors = LocalElevatorColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
            .background(colors.sheet)
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier
                .align(Alignment.CenterHorizontally)
                .size(width = 40.dp, height = 4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(colors.sheetHandle)
        )
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                "인식된 부품 ${ordered.size}개",
                color = colors.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            if (ordered.isNotEmpty()) Text("눌러서 검사기준 보기", color = colors.textSecondary, fontSize = 12.sp)
        }
        if (ordered.isEmpty()) {
            Text(
                "이 사진에서는 부품을 찾지 못했습니다. 부품이 화면 가운데에 오게 다시 찍어 보세요.",
                color = colors.textSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                itemsIndexed(ordered) { i, d ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceVariant)
                            .clickable { onSelect(i) }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(DetectionAccent),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("${i + 1}", color = DetectionLabelBackground, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            KijunClassMap.fullName(d.className ?: "Unknown"),
                            color = colors.textPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )
                        Text("${(d.confidence * 100).toInt()}%", color = colors.textSecondary, fontSize = 13.sp)
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        if (actions != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                content = actions
            )
        }
    }
}
