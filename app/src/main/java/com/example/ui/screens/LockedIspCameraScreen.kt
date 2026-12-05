package com.example.ui.screens

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.engine.CapturedLensMetadata
import com.example.engine.DirectCamera2Controller
import com.example.engine.DirectCamera2Math
import com.example.engine.VolumeShutterController
import com.example.model.CameraAspectMode
import com.example.model.CameraFlashMode
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

@SuppressLint("ClickableViewAccessibility")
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

    var lensFacing by remember { mutableIntStateOf(DirectCamera2Math.FACING_BACK) }
    var selectedLensKey by remember { mutableStateOf("1x") }
    var blockedCameraIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var localLensNotice by remember { mutableStateOf<String?>(null) }
    var focusTapPointPx by remember { mutableStateOf<Offset?>(null) }
    var evStops by remember { mutableFloatStateOf(0f) }
    var flashMode by remember { mutableStateOf(CameraFlashMode.OFF) }
    var localCaptureBusy by remember { mutableStateOf(false) }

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
                        text = "G-ColorLab menggunakan native Camera2 untuk membuka seluruh lensa optik perangkat (0.6x, 1x, 2x) dan mengunci post-processing sensor secara presisi.",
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

    val camera2Rig = remember(blockedCameraIds) {
        DirectCamera2Controller.discoverRig(
            context = context,
            blockedCameraIds = blockedCameraIds
        )
    }

    val activeFacingOptions = remember(camera2Rig, lensFacing) {
        camera2Rig.optionsForFacing(lensFacing)
    }

    val activeOption = remember(camera2Rig, lensFacing, selectedLensKey) {
        camera2Rig.resolveOption(lensFacing, selectedLensKey)
    }

    val cameraController = remember {
        DirectCamera2Controller(
            context = context,
            onStatusNotice = { msg -> localLensNotice = msg },
            onLensFallbackToMain = { blockedId, reason ->
                blockedCameraIds = blockedCameraIds + blockedId
                selectedLensKey = "1x"
                localLensNotice = reason
            }
        )
    }

    val textureView = remember {
        TextureView(context).apply {
            isOpaque = true
            cameraController.attachTextureView(this)
        }
    }

    // Bind native Camera2 session & lifecycle observer cleanly
    LaunchedEffect(activeOption) {
        val clampedEv = evStops.coerceIn(
            activeOption.minEvStops.coerceAtMost(-0.5f),
            activeOption.maxEvStops.coerceAtLeast(0.5f)
        )
        if (abs(clampedEv - evStops) > 0.01f) {
            evStops = clampedEv
        }
        if (!activeOption.hasFlash && flashMode != CameraFlashMode.OFF) {
            flashMode = CameraFlashMode.OFF
        }
        cameraController.setEvStops(clampedEv)
        cameraController.setFlashMode(if (activeOption.hasFlash) flashMode else CameraFlashMode.OFF)
        cameraController.bindLensOption(activeOption)
    }

    DisposableEffect(lifecycleOwner, cameraController) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> cameraController.resumeSessionIfReady()
                Lifecycle.Event.ON_PAUSE -> cameraController.pauseSession()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraController.release()
        }
    }

    // Wire rangefinder tap-to-focus & AE metering on TextureView
    DisposableEffect(textureView, cameraController) {
        textureView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                focusTapPointPx = Offset(event.x, event.y)
                cameraController.triggerTapToFocus(
                    tapX = event.x,
                    tapY = event.y,
                    viewWidth = view.width,
                    viewHeight = view.height
                )
                view.performClick()
            }
            true
        }
        onDispose {
            textureView.setOnTouchListener(null)
        }
    }

    val effectiveCapturing = isCapturing || localCaptureBusy

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // Top Rangefinder HUD Bar: Optical Telemetry + Flash + Aspect Ratio
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = if (isCalibrationMode) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clickable { onToggleCalibrationMode() }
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
                            "CALIB • ${activeOption.opticalHudBadge}"
                        } else {
                            "${activeOption.opticalHudBadge} • DNA ${internalSourceDna?.maturityScore ?: 25}%"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (activeOption.hasFlash) {
                    Surface(
                        color = if (flashMode != CameraFlashMode.OFF) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 32.dp)
                            .clickable {
                                val next = flashMode.next()
                                flashMode = next
                                cameraController.setFlashMode(next)
                            }
                            .testTag("camera_flash_toggle_btn")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = when (flashMode) {
                                    CameraFlashMode.OFF -> Icons.Filled.FlashOff
                                    CameraFlashMode.AUTO -> Icons.Filled.FlashAuto
                                    CameraFlashMode.ON -> Icons.Filled.FlashOn
                                },
                                contentDescription = "Mode Flash ${flashMode.label}",
                                tint = if (flashMode != CameraFlashMode.OFF) {
                                    MaterialTheme.colorScheme.secondary
                                } else {
                                    Color.White
                                },
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = flashMode.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (flashMode != CameraFlashMode.OFF) {
                                    MaterialTheme.colorScheme.secondary
                                } else {
                                    Color.White
                                }
                            )
                        }
                    }
                }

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
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }

        // Main Live Viewfinder Canvas
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
        ) {
            AndroidView(
                factory = { textureView },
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

            // Bottom Viewfinder Stack: EV Compensation Dial + Optical Lens Switcher (0.6x / 1x / 2x)
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val minEv = activeOption.minEvStops.coerceIn(-3.0f, -0.5f)
                val maxEv = activeOption.maxEvStops.coerceIn(0.5f, 3.0f)
                if (maxEv - minEv >= 0.5f) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth(0.78f)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.Black.copy(alpha = 0.60f))
                            .padding(horizontal = 12.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = String.format(Locale.US, "%+.1f EV", evStops),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (abs(evStops) > 0.05f) MaterialTheme.colorScheme.secondary else Color.White,
                            modifier = Modifier
                                .width(52.dp)
                                .clickable {
                                    evStops = 0f
                                    cameraController.setEvStops(0f)
                                }
                        )
                        Slider(
                            value = evStops.coerceIn(minEv, maxEv),
                            onValueChange = { v ->
                                evStops = v
                                cameraController.setEvStops(v)
                            },
                            valueRange = minEv..maxEv,
                            colors = SliderDefaults.colors(
                                thumbColor = MaterialTheme.colorScheme.secondary,
                                activeTrackColor = MaterialTheme.colorScheme.secondary,
                                inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(28.dp)
                                .testTag("camera_ev_slider")
                        )
                    }
                }

                if (activeFacingOptions.size > 1) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.68f))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        activeFacingOptions.forEach { opt ->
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
                    if (!effectiveCapturing) {
                        localCaptureBusy = true
                        val rotDeg = readSurfaceRotationDegrees(context, textureView)
                        cameraController.captureStillPhoto(
                            surfaceRotationDegrees = rotDeg,
                            onCaptured = { orientedBmp, captureMeta ->
                                localCaptureBusy = false
                                onPhotoCaptured(orientedBmp, captureMeta)
                            },
                            onCaptureFailed = { errMsg ->
                                localCaptureBusy = false
                                localLensNotice = errMsg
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
                        .clickable(enabled = !effectiveCapturing) { triggerCaptureAction() }
                        .testTag("camera_shutter_button"),
                    contentAlignment = Alignment.Center
                ) {
                    if (effectiveCapturing) {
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
                        evStops = 0f
                        lensFacing = if (lensFacing == DirectCamera2Math.FACING_BACK) {
                            DirectCamera2Math.FACING_FRONT
                        } else {
                            DirectCamera2Math.FACING_BACK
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

private fun readSurfaceRotationDegrees(context: Context, view: TextureView): Int {
    val rotEnum = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                ?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        }
    } catch (_: Throwable) {
        Surface.ROTATION_0
    }
    return when (rotEnum) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
}
