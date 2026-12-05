package com.example.ui.screens

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import android.view.MotionEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.engine.CameraLensRouter
import com.example.engine.CapturedLensMetadata
import com.example.engine.LensSwitchTopology
import com.example.engine.VolumeShutterController
import com.example.model.CameraAspectMode
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

private data class CameraSessionBindKey(
    val lensFacing: Int,
    val logicalCameraId: String,
    val physicalCameraId: String?,
    val preserveHalSatPipeline: Boolean
)

@SuppressLint("ClickableViewAccessibility")
@OptIn(ExperimentalCamera2Interop::class)
@Composable
fun LockedIspCameraScreen(
    internalSourceDna: SourceSensorDnaEntity?,
    targetProfiles: List<TargetCameraDnaEntity>,
    selectedTargetId: String,
    aspectMode: CameraAspectMode,
    isCalibrationMode: Boolean,
    isCapturing: Boolean,
    feedbackMessage: String?,
    onSelectTarget: (TargetCameraDnaEntity) -> Unit,
    onSelectAspect: (CameraAspectMode) -> Unit,
    onToggleCalibrationMode: () -> Unit,
    onPhotoCaptured: (Bitmap, CapturedLensMetadata) -> Unit,
    onOpenEditor: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    var selectedLensKey by remember { mutableStateOf("1x") }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var blockedPhysicalIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var observedPrimaryMinZoom by remember(lensFacing) { mutableStateOf<Float?>(null) }
    var localLensNotice by remember { mutableStateOf<String?>(null) }
    var focusTapPointPx by remember { mutableStateOf<Offset?>(null) }

    LaunchedEffect(focusTapPointPx) {
        if (focusTapPointPx != null) {
            delay(950)
            focusTapPointPx = null
        }
    }

    LaunchedEffect(localLensNotice) {
        if (localLensNotice != null) {
            delay(4200)
            localLensNotice = null
        }
    }

    val activeTarget = targetProfiles.firstOrNull { it.id == selectedTargetId } ?: targetProfiles.firstOrNull()

    if (!hasCameraPermission) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        Icons.Filled.CameraAlt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Izin Kamera Diperlukan untuk Locked-ISP Rangefinder",
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "G-ColorLab mengunci parameter post-processing sensor sesuai kapabilitas HAL perangkat agar kalibrasi dan pemotretan langsung berada di 1 database murni yang 100% identik.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Button(
                        onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("request_camera_permission_btn")
                    ) {
                        Text("Aktifkan Kamera")
                    }
                }
            }
        }
        return
    }

    // Acquire ProcessCameraProvider once permission is granted
    LaunchedEffect(hasCameraPermission) {
        if (!hasCameraPermission) return@LaunchedEffect
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                runCatching { future.get() }.getOrNull()?.let { provider ->
                    cameraProvider = provider
                }
            },
            ContextCompat.getMainExecutor(context)
        )
    }

    val lensRig = remember(lensFacing, cameraProvider, blockedPhysicalIds, observedPrimaryMinZoom) {
        CameraLensRouter.discoverRig(
            context = context,
            provider = cameraProvider,
            selectorLensFacing = lensFacing,
            blockedPhysicalIds = blockedPhysicalIds,
            overridePrimaryMinZoom = observedPrimaryMinZoom
        )
    }

    val activeOption = remember(lensRig, selectedLensKey) {
        lensRig.optionForKeyOrDefault(selectedLensKey)
    }

    val bindSessionKey = remember(
        lensFacing,
        activeOption.logicalCameraId,
        activeOption.physicalCameraId,
        activeOption.preserveHalSatPipeline
    ) {
        CameraSessionBindKey(
            lensFacing = lensFacing,
            logicalCameraId = activeOption.logicalCameraId,
            physicalCameraId = activeOption.physicalCameraId,
            preserveHalSatPipeline = activeOption.preserveHalSatPipeline
        )
    }

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    // Wire rangefinder tap-to-focus & auto-exposure metering (vital for fast f/1.59 sensors)
    DisposableEffect(previewView, boundCamera) {
        val cam = boundCamera
        if (cam != null) {
            previewView.setOnTouchListener { view, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    focusTapPointPx = Offset(event.x, event.y)
                    val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                    val action = FocusMeteringAction.Builder(
                        point,
                        FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                    )
                        .setAutoCancelDuration(3, TimeUnit.SECONDS)
                        .build()
                    cam.cameraControl.startFocusAndMetering(action)
                    view.performClick()
                }
                true
            }
        }
        onDispose {
            previewView.setOnTouchListener(null)
        }
    }

    val highestResSelector = remember {
        ResolutionSelector.Builder()
            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .build()
    }

    val imageCapture = remember(bindSessionKey) {
        val builder = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(highestResSelector)
        CameraLensRouter.applyCamera2Options(
            extendableBuilder = builder,
            option = activeOption,
            isStillCaptureStream = true
        )
        builder.build()
    }

    // Bind / rebind session ONLY when logicalCameraId, physicalCameraId, or lensFacing changes
    DisposableEffect(cameraProvider, bindSessionKey, lifecycleOwner) {
        val provider = cameraProvider
        if (provider != null) {
            try {
                val previewBuilder = Preview.Builder()
                CameraLensRouter.applyCamera2Options(
                    extendableBuilder = previewBuilder,
                    option = activeOption,
                    isStillCaptureStream = false
                )
                val preview = previewBuilder.build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val selector = CameraLensRouter.buildSelectorForOption(lensFacing, activeOption)

                provider.unbindAll()
                val cam = provider.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture)
                boundCamera = cam

                val liveZs = cam.cameraInfo.zoomState.value
                val minZ = liveZs?.minZoomRatio ?: 1.0f
                val maxZ = liveZs?.maxZoomRatio ?: 8.0f

                // If static CameraCharacteristics reported <0.88x logical zoom, yet the live bound session
                // clamps minZoomRatio >=0.92x, automatically promote 0.6x to standalone/physical sub-camera routing!
                if (activeOption.topology == LensSwitchTopology.LOGICAL_ZOOM_RATIO &&
                    activeOption.physicalCameraId == null &&
                    observedPrimaryMinZoom == null &&
                    kotlin.math.abs(minZ - (lensRig.options.minOfOrNull { it.targetZoomRatio } ?: 1f)) > 0.25f &&
                    minZ >= 0.92f
                ) {
                    observedPrimaryMinZoom = minZ
                }

                cam.cameraControl.setZoomRatio(activeOption.targetZoomRatio.coerceIn(minZ, maxZ))
            } catch (e: Exception) {
                Log.w("LockedIspCam", "CameraX bind error for ${activeOption.key} (${activeOption.topology})", e)
                val failedPhysId = activeOption.physicalCameraId
                if (activeOption.topology == LensSwitchTopology.PHYSICAL_SUB_CAMERA && failedPhysId != null) {
                    // Graceful fallback if vendor HAL restricts physical sub-camera stream binding
                    blockedPhysicalIds = blockedPhysicalIds + failedPhysId
                    selectedLensKey = "1x"
                    localLensNotice = "HAL sistem membatasi akses langsung sub-sensor fisik 0.6x untuk aplikasi pihak ke-3; dialihkan aman ke lensa utama."
                }
            }
        }

        onDispose {
            if (cameraProvider != null) {
                runCatching { cameraProvider?.unbindAll() }
            }
        }
    }

    // Instantaneous zoom transition when switching lenses that share the same bound CameraSessionBindKey
    LaunchedEffect(boundCamera, activeOption.key, activeOption.targetZoomRatio) {
        val cam = boundCamera ?: return@LaunchedEffect
        val liveZs = cam.cameraInfo.zoomState.value
        val minZ = liveZs?.minZoomRatio ?: 1.0f
        val maxZ = liveZs?.maxZoomRatio ?: 8.0f

        if (activeOption.key == "0.6x" &&
            activeOption.topology == LensSwitchTopology.LOGICAL_ZOOM_RATIO &&
            minZ >= 0.92f &&
            observedPrimaryMinZoom == null
        ) {
            // Live ZoomState revealed that logical zoom <1.0x is clamped; trigger re-discovery to standalone/physical UW!
            observedPrimaryMinZoom = minZ
            return@LaunchedEffect
        }

        cam.cameraControl.setZoomRatio(activeOption.targetZoomRatio.coerceIn(minZ, maxZ))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = if (isCalibrationMode) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.clickable { onToggleCalibrationMode() }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                if (isCalibrationMode) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.primary
                            )
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isCalibrationMode) {
                            "CALIBRATION • ${activeOption.opticalHudBadge}"
                        } else {
                            "${activeOption.opticalHudBadge} • DNA ${internalSourceDna?.maturityScore ?: 25}%"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CameraAspectMode.entries.forEach { mode ->
                    Surface(
                        color = if (aspectMode == mode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.clickable { onSelectAspect(mode) }
                    ) {
                        Text(
                            text = mode.label.substringBefore(" "),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
        ) {
            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )

            val previewTint = remember(activeTarget?.id) {
                when {
                    activeTarget == null -> Color.Transparent
                    activeTarget.isMonochrome -> Color(0x55121214)
                    activeTarget.id.contains("classic_neg") -> Color(0x1E224A44)
                    activeTarget.id.contains("positive") -> Color(0x1C3A2212)
                    activeTarget.id.contains("leica") -> Color(0x161B2832)
                    else -> Color(0x1228241C)
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(previewTint)
            )

            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val isPortraitView = h > w && aspectMode != CameraAspectMode.XPAN_65_24
                val targetRatio = if (isPortraitView) {
                    aspectMode.ratioHeight / aspectMode.ratioWidth
                } else {
                    aspectMode.ratioWidth / aspectMode.ratioHeight
                }

                val boxW: Float
                val boxH: Float
                if (w / h > targetRatio) {
                    boxH = h * 0.90f
                    boxW = boxH * targetRatio
                } else {
                    boxW = w * 0.92f
                    boxH = boxW / targetRatio
                }
                val left = (w - boxW) / 2f
                val top = (h - boxH) / 2f

                drawRect(
                    color = Color.Black.copy(alpha = 0.42f),
                    topLeft = Offset(0f, 0f),
                    size = Size(w, top)
                )
                drawRect(
                    color = Color.Black.copy(alpha = 0.42f),
                    topLeft = Offset(0f, top + boxH),
                    size = Size(w, h - (top + boxH))
                )

                drawRect(
                    color = Color.White.copy(alpha = 0.72f),
                    topLeft = Offset(left, top),
                    size = Size(boxW, boxH),
                    style = Stroke(width = 1.5.dp.toPx())
                )
                val patchW = 36.dp.toPx()
                val patchH = 24.dp.toPx()
                drawRect(
                    color = Color(0xFFD4AF6A).copy(alpha = 0.65f),
                    topLeft = Offset(w / 2f - patchW / 2f, h / 2f - patchH / 2f),
                    size = Size(patchW, patchH),
                    style = Stroke(width = 1.dp.toPx())
                )

                focusTapPointPx?.let { tap ->
                    val rBox = 28.dp.toPx()
                    drawRect(
                        color = Color(0xFFFFD54F),
                        topLeft = Offset(
                            (tap.x - rBox).coerceIn(8f, (w - 2f * rBox - 8f).coerceAtLeast(8f)),
                            (tap.y - rBox).coerceIn(8f, (h - 2f * rBox - 8f).coerceAtLeast(8f))
                        ),
                        size = Size(rBox * 2f, rBox * 2f),
                        style = Stroke(width = 1.8.dp.toPx())
                    )
                }
            }

            if (lensRig.options.size > 1) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.68f))
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    lensRig.options.forEach { opt ->
                        val selected = activeOption.key == opt.key
                        val tagSuffix = opt.key.replace(".", "_").replace("+", "plus")
                        Surface(
                            color = if (selected) MaterialTheme.colorScheme.secondary else Color.Transparent,
                            shape = CircleShape,
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 44.dp)
                                .clip(CircleShape)
                                .clickable { selectedLensKey = opt.key }
                                .testTag("camera_zoom_$tagSuffix")
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = opt.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) Color.Black else Color.White
                                )
                            }
                        }
                    }
                }
            }

            val bannerText = localLensNotice ?: feedbackMessage
            if (!bannerText.isNullOrBlank()) {
                Surface(
                    color = Color.Black.copy(alpha = 0.80f),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(12.dp)
                ) {
                    Text(
                        text = bannerText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(vertical = 10.dp)
        ) {
            if (!isCalibrationMode) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(targetProfiles, key = { it.id }) { tgt ->
                        FilterChip(
                            selected = tgt.id == selectedTargetId,
                            onClick = { onSelectTarget(tgt) },
                            label = {
                                Text(
                                    tgt.name,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onOpenEditor,
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .testTag("camera_open_darkroom_btn")
                ) {
                    Icon(
                        Icons.Filled.Tune,
                        contentDescription = "Buka Darkroom Editor",
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }

                val triggerCaptureAction: () -> Unit = {
                    if (!isCapturing) {
                        val captureMeta = CapturedLensMetadata(
                            subLensCategory = activeOption.subLensCategory,
                            focal35mm = activeOption.focal35mm,
                            rawFocalMm = activeOption.rawFocalMm,
                            fNumber = activeOption.fNumber,
                            zoomLabel = activeOption.label
                        )
                        val captureFacing = lensFacing
                        imageCapture.takePicture(
                            ContextCompat.getMainExecutor(context),
                            object : ImageCapture.OnImageCapturedCallback() {
                                override fun onCaptureSuccess(image: ImageProxy) {
                                    try {
                                        val rawBmp = image.toBitmap()
                                        val rot = image.imageInfo.rotationDegrees
                                        val isFront = captureFacing == CameraSelector.LENS_FACING_FRONT
                                        val oriented = if (rot != 0 || isFront) {
                                            val m = Matrix().apply {
                                                if (rot != 0) postRotate(rot.toFloat())
                                                if (isFront) postScale(-1f, 1f)
                                            }
                                            val transformed = Bitmap.createBitmap(
                                                rawBmp,
                                                0,
                                                0,
                                                rawBmp.width,
                                                rawBmp.height,
                                                m,
                                                true
                                            )
                                            if (transformed !== rawBmp) rawBmp.recycle()
                                            transformed
                                        } else {
                                            rawBmp
                                        }
                                        onPhotoCaptured(oriented, captureMeta)
                                    } catch (e: Exception) {
                                        Log.e("LockedIspCam", "Bitmap capture decode failed", e)
                                    } finally {
                                        image.close()
                                    }
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    Log.e("LockedIspCam", "Capture error", exception)
                                }
                            }
                        )
                    }
                }
                val latestShutterTrigger by rememberUpdatedState(triggerCaptureAction)
                DisposableEffect(hasCameraPermission) {
                    if (hasCameraPermission) {
                        VolumeShutterController.register { latestShutterTrigger() }
                    }
                    onDispose {
                        VolumeShutterController.unregister()
                    }
                }

                Box(
                    modifier = Modifier
                        .size(74.dp)
                        .clip(CircleShape)
                        .border(3.dp, MaterialTheme.colorScheme.onBackground, CircleShape)
                        .padding(6.dp)
                        .clip(CircleShape)
                        .background(
                            if (isCalibrationMode) MaterialTheme.colorScheme.secondary
                            else MaterialTheme.colorScheme.primary
                        )
                        .clickable(enabled = !isCapturing) { triggerCaptureAction() }
                        .testTag("camera_shutter_button"),
                    contentAlignment = Alignment.Center
                ) {
                    if (isCapturing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            color = Color.White,
                            strokeWidth = 2.5.dp
                        )
                    }
                }

                IconButton(
                    onClick = {
                        selectedLensKey = "1x"
                        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                            CameraSelector.LENS_FACING_FRONT
                        } else {
                            CameraSelector.LENS_FACING_BACK
                        }
                    },
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .testTag("camera_switch_lens_btn")
                ) {
                    Icon(
                        Icons.Filled.Cameraswitch,
                        contentDescription = stringResource(R.string.cd_switch_camera),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}
