package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import com.example.data.ExifAndVaultManager
import com.example.model.CameraFlashMode
import com.example.model.SubLensCategory
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val TAG = "DirectCamera2Ctrl"

/**
 * Pure JVM-testable optical discovery, 35mm focal-length equivalence, standard binned JPEG
 * resolution selection, crop-region math, and JPEG orientation solver for [DirectCamera2Controller].
 */
object DirectCamera2Math {

    const val FULL_FRAME_DIAGONAL_MM = 43.2666f
    const val MAX_PROBING_CAMERA_ID = 15
    const val MAX_AUTO_BINNED_JPEG_EDGE_PX = 4656
    const val MAX_PREVIEW_STREAM_EDGE_PX = 1920

    const val FACING_FRONT = 0
    const val FACING_BACK = 1
    const val FACING_EXTERNAL = 2

    data class PixelSize(val width: Int, val height: Int) {
        val pixels: Long get() = width.toLong() * height.toLong()
        val longestEdge: Int get() = max(width, height)
        val shortestEdge: Int get() = min(width, height).coerceAtLeast(1)
        val normalizedAspect: Float get() = longestEdge.toFloat() / shortestEdge.toFloat()
        val megapixels: Float get() = pixels / 1_000_000f
    }

    data class CropRectSpec(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    data class NativeCamera2SensorSpec(
        val cameraId: String,
        val fallbackParentLogicalId: String? = null,
        val isTopLevelQueryable: Boolean = true,
        val lensFacing: Int = FACING_BACK,
        val focalMm: Float,
        val eq35mm: Float,
        val fNumber: Float,
        val sensorWidthMm: Float,
        val sensorHeightMm: Float,
        val activeArrayLeft: Int = 0,
        val activeArrayTop: Int = 0,
        val activeArrayWidthPx: Int = 4096,
        val activeArrayHeightPx: Int = 3072,
        val sensorOrientationDeg: Int = 90,
        val hasFlash: Boolean = false,
        val minZoomRatio: Float = 1.0f,
        val maxZoomRatio: Float = 8.0f,
        val supportsControlZoomRatio: Boolean = true,
        val aeCompMinIndex: Int = -12,
        val aeCompMaxIndex: Int = 12,
        val aeCompStepEv: Float = 1f / 6f,
        val maxRegionsAf: Int = 1,
        val maxRegionsAe: Int = 1,
        val minimumFocusDistanceDiopters: Float = 10.0f,
        val supportsMovableAf: Boolean = true,
        val preferredContinuousAfMode: Int = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
        val ispLockConfig: SafeCamera2IspLockConfig = SafeCamera2IspLockConfig(null, null, null),
        val standardJpegSizes: List<PixelSize> = emptyList(),
        val previewSizes: List<PixelSize> = emptyList()
    ) {
        val sensorDiagMm: Float
            get() = hypot(sensorWidthMm.coerceAtLeast(0f), sensorHeightMm.coerceAtLeast(0f))

        val selectedCaptureSize: PixelSize
            get() = selectOptimalStandardJpegSize(
                standardSizes = standardJpegSizes,
                activeArrayWidth = activeArrayWidthPx,
                activeArrayHeight = activeArrayHeightPx,
                maxEdgePx = MAX_AUTO_BINNED_JPEG_EDGE_PX
            )

        val selectedPreviewSize: PixelSize
            get() = selectOptimalPreviewSize(
                previewSizes = previewSizes,
                targetNormalizedAspect = selectedCaptureSize.normalizedAspect,
                maxEdgePx = MAX_PREVIEW_STREAM_EDGE_PX
            )
    }

    data class DirectCamera2LensOption(
        val key: String, // "0.6x", "1x", "2x", "3x", "5x"
        val label: String,
        val lensFacing: Int,
        val subLensCategory: SubLensCategory,
        val targetCameraId: String,
        val fallbackParentLogicalId: String?,
        val zoomRatio: Float,
        val eq35mm: Float,
        val focal35mmRounded: Int,
        val rawFocalMm: Float,
        val fNumber: Float,
        val captureSize: PixelSize,
        val previewSize: PixelSize,
        val hasFlash: Boolean,
        val minEvStops: Float,
        val maxEvStops: Float,
        val sensorSpec: NativeCamera2SensorSpec
    ) {
        val opticalHudBadge: String
            get() = String.format(
                Locale.US,
                "%dmm f/%.2f • %.1fMP %s",
                focal35mmRounded,
                fNumber,
                captureSize.megapixels,
                when {
                    lensFacing == FACING_FRONT -> "FRONT"
                    subLensCategory == SubLensCategory.ULTRA_WIDE -> "UW"
                    subLensCategory == SubLensCategory.MAIN_WIDE -> "MAIN"
                    subLensCategory == SubLensCategory.INSENSOR_CROP_2X -> "2X CROP"
                    else -> "TELE"
                }
            )
    }

    data class DirectCamera2Rig(
        val backOptions: List<DirectCamera2LensOption>,
        val frontOption: DirectCamera2LensOption?
    ) {
        fun optionsForFacing(facing: Int): List<DirectCamera2LensOption> {
            return if (facing == FACING_FRONT) {
                listOfNotNull(frontOption)
            } else {
                backOptions
            }
        }

        fun resolveOption(facing: Int, requestedKey: String): DirectCamera2LensOption {
            val list = optionsForFacing(facing)
            if (list.isEmpty()) {
                return createFallbackOption(facing)
            }
            return list.firstOrNull { it.key == requestedKey }
                ?: list.firstOrNull { it.key == "1x" }
                ?: list.first()
        }
    }

    /**
     * Exact 35mm full-frame equivalent focal length using `focalMm * 43.2666f / hypot(sensorW, sensorH)`.
     */
    fun computeExact35mmEquivalent(
        focalMm: Float,
        sensorW: Float,
        sensorH: Float
    ): Float {
        if (focalMm <= 0f) return 26.0f
        val diag = hypot(sensorW.coerceAtLeast(0f), sensorH.coerceAtLeast(0f))
        if (diag in 1.8f..45.0f) {
            val eq = focalMm * FULL_FRAME_DIAGONAL_MM / diag
            if (eq in 8.0f..400.0f) {
                return eq
            }
        }
        return when {
            focalMm < 2.85f -> 16.0f
            focalMm < 8.4f -> 26.0f
            focalMm < 14.0f -> 52.0f
            else -> 75.0f
        }
    }

    /**
     * Automatically selects the optimal standard (`SENSOR_PIXEL_MODE = DEFAULT` pixel-binned)
     * JPEG capture resolution matching the sensor's native aspect ratio with longest side `<= 4656px`.
     * Never enables slow 50MP remosaic, yielding `4096x3072` (12.6MP) on 1x, `3280x2464` (8.1MP) on 0.6x,
     * and `2592x1944` (5.0MP) on front sensors.
     */
    fun selectOptimalStandardJpegSize(
        standardSizes: List<PixelSize>,
        activeArrayWidth: Int,
        activeArrayHeight: Int,
        maxEdgePx: Int = MAX_AUTO_BINNED_JPEG_EDGE_PX
    ): PixelSize {
        if (standardSizes.isEmpty()) {
            val w = activeArrayWidth.coerceIn(640, maxEdgePx)
            val h = activeArrayHeight.coerceIn(480, maxEdgePx)
            return PixelSize(max(w, h), min(w, h))
        }

        val nativeAspect = if (activeArrayWidth > 0 && activeArrayHeight > 0) {
            max(activeArrayWidth, activeArrayHeight).toFloat() /
                min(activeArrayWidth, activeArrayHeight).coerceAtLeast(1).toFloat()
        } else {
            standardSizes.maxByOrNull { it.pixels }?.normalizedAspect ?: (4f / 3f)
        }

        val withinCeiling = standardSizes.filter { it.longestEdge <= maxEdgePx }
        val aspectMatchedWithinCeiling = withinCeiling.filter {
            abs(it.normalizedAspect - nativeAspect) <= 0.045f
        }
        if (aspectMatchedWithinCeiling.isNotEmpty()) {
            return aspectMatchedWithinCeiling.maxBy { it.pixels }
        }
        if (withinCeiling.isNotEmpty()) {
            return withinCeiling.maxBy { it.pixels }
        }
        return standardSizes.minByOrNull { it.longestEdge } ?: standardSizes.first()
    }

    fun selectOptimalPreviewSize(
        previewSizes: List<PixelSize>,
        targetNormalizedAspect: Float,
        maxEdgePx: Int = MAX_PREVIEW_STREAM_EDGE_PX
    ): PixelSize {
        if (previewSizes.isEmpty()) {
            return PixelSize(1440, 1080)
        }
        val capped = previewSizes.filter { it.longestEdge in 640..maxEdgePx }
        val pool = capped.ifEmpty { previewSizes.filter { it.longestEdge <= maxEdgePx }.ifEmpty { previewSizes } }
        val aspectMatched = pool.filter { abs(it.normalizedAspect - targetNormalizedAspect) <= 0.06f }
        if (aspectMatched.isNotEmpty()) {
            return aspectMatched.maxBy { it.pixels }
        }
        return pool.minBy {
            abs(it.normalizedAspect - targetNormalizedAspect) * 10f - (it.longestEdge / 1920f)
        }
    }

    /**
     * Pure center-crop calculator for `< API 30` `SCALER_CROP_REGION` (e.g. `2.0f` -> exact 50% center window).
     */
    fun computeCenterCropRegion(
        activeLeft: Int,
        activeTop: Int,
        activeWidth: Int,
        activeHeight: Int,
        zoomRatio: Float
    ): CropRectSpec {
        val safeW = activeWidth.coerceAtLeast(64)
        val safeH = activeHeight.coerceAtLeast(64)
        val z = zoomRatio.coerceIn(1.0f, 10.0f)
        if (z <= 1.001f) {
            return CropRectSpec(activeLeft, activeTop, activeLeft + safeW, activeTop + safeH)
        }
        val cropW = ((safeW / z).roundToInt() and -2).coerceIn(32, safeW)
        val cropH = ((safeH / z).roundToInt() and -2).coerceIn(32, safeH)
        val dx = (safeW - cropW) / 2
        val dy = (safeH - cropH) / 2
        return CropRectSpec(
            left = activeLeft + dx,
            top = activeTop + dy,
            right = activeLeft + dx + cropW,
            bottom = activeTop + dy + cropH
        )
    }

    /**
     * Determines whether a sensor has a physically movable autofocus actuator.
     * Fixed-focus sensors (such as OEM device `ID = "2"` 0.6x IMX355 and `ID = "1"` OV20B front camera)
     * report `minimumFocusDistanceDiopters <= 0f` or lack movable AF modes (`AUTO`, `CONTINUOUS_PICTURE`, `MACRO`).
     */
    fun shouldTriggerAfOnTap(
        minimumFocusDistanceDiopters: Float,
        availableAfModes: IntArray
    ): Boolean {
        if (!minimumFocusDistanceDiopters.isFinite() || minimumFocusDistanceDiopters <= 0.0001f) {
            return false
        }
        return CaptureRequest.CONTROL_AF_MODE_AUTO in availableAfModes ||
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in availableAfModes ||
            CaptureRequest.CONTROL_AF_MODE_MACRO in availableAfModes
    }

    fun resolvePreferredPreviewAfMode(
        minimumFocusDistanceDiopters: Float,
        availableAfModes: IntArray
    ): Int {
        if (shouldTriggerAfOnTap(minimumFocusDistanceDiopters, availableAfModes)) {
            if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in availableAfModes) {
                return CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            if (CaptureRequest.CONTROL_AF_MODE_AUTO in availableAfModes) {
                return CaptureRequest.CONTROL_AF_MODE_AUTO
            }
        }
        return if (CaptureRequest.CONTROL_AF_MODE_OFF in availableAfModes) {
            CaptureRequest.CONTROL_AF_MODE_OFF
        } else {
            availableAfModes.firstOrNull() ?: CaptureRequest.CONTROL_AF_MODE_OFF
        }
    }

    fun quantizeDeviceGravityDegrees(rawOrientationDegrees: Int): Int? {
        if (rawOrientationDegrees < 0) return null // OrientationEventListener.ORIENTATION_UNKNOWN
        val norm = ((rawOrientationDegrees % 360) + 360) % 360
        return (((norm + 45) / 90) * 90) % 360
    }

    /**
     * Computes `CaptureRequest.JPEG_ORIENTATION` (0, 90, 180, 270) from physical gravity orientation
     * degrees (`0` upright portrait, `90` clockwise / reverse-landscape, `180` upside-down, `270` landscape)
     * so landscape/upside-down captures orient accurately even when the UI window stays Portrait (`ROTATION_0`).
     */
    fun computeJpegOrientationFromDeviceGravity(
        sensorOrientationDeg: Int,
        isFrontFacing: Boolean,
        deviceGravityDegrees: Int
    ): Int {
        val normSensor = ((sensorOrientationDeg % 360) + 360) % 360
        val normGravity = (((deviceGravityDegrees % 360) + 360) / 90 * 90) % 360
        return if (isFrontFacing) {
            (normSensor - normGravity + 360) % 360
        } else {
            (normSensor + normGravity) % 360
        }
    }

    /**
     * Computes exact `CaptureRequest.JPEG_ORIENTATION` (0, 90, 180, 270) from sensor orientation
     * and display rotation degrees (0 for ROTATION_0, 90 for ROTATION_90, 180 for ROTATION_180, 270 for ROTATION_270).
     */
    fun computeJpegOrientation(
        sensorOrientationDeg: Int,
        isFrontFacing: Boolean,
        surfaceRotationDegrees: Int
    ): Int {
        val normSensor = ((sensorOrientationDeg % 360) + 360) % 360
        val normSurface = ((surfaceRotationDegrees % 360) + 360) % 360
        return if (isFrontFacing) {
            (normSensor + normSurface) % 360
        } else {
            (normSensor - normSurface + 360) % 360
        }
    }

    /**
     * Builds the complete multi-lens rig (`0.6x` Ultra-Wide, `1x` Main Wide, `2x` Tele/In-Sensor Crop,
     * optional `3x+` Tele, plus Front Camera) purely from hardware optical geometry (Zero OEM Hardcoding).
     */
    fun buildDirectCamera2Rig(
        specs: List<NativeCamera2SensorSpec>,
        blockedCameraIds: Set<String> = emptySet()
    ): DirectCamera2Rig {
        val available = specs.filter { it.cameraId !in blockedCameraIds }

        // 1. Front Camera (LENS_FACING_FRONT, e.g. ID "1")
        val frontCandidates = available.filter { it.lensFacing == FACING_FRONT }
        val primaryFront = frontCandidates
            .sortedWith(
                compareByDescending<NativeCamera2SensorSpec> { it.isTopLevelQueryable }
                    .thenByDescending { it.sensorDiagMm }
                    .thenBy { it.cameraId.toIntOrNull() ?: 999 }
            )
            .firstOrNull()

        val frontOption = primaryFront?.let { fSpec ->
            val minEv = fSpec.aeCompMinIndex * fSpec.aeCompStepEv
            val maxEv = fSpec.aeCompMaxIndex * fSpec.aeCompStepEv
            DirectCamera2LensOption(
                key = "1x",
                label = "1x",
                lensFacing = FACING_FRONT,
                subLensCategory = SubLensCategory.MAIN_WIDE,
                targetCameraId = fSpec.cameraId,
                fallbackParentLogicalId = fSpec.fallbackParentLogicalId,
                zoomRatio = 1.0f,
                eq35mm = fSpec.eq35mm,
                focal35mmRounded = fSpec.eq35mm.roundToInt().coerceIn(18, 35),
                rawFocalMm = fSpec.focalMm,
                fNumber = fSpec.fNumber,
                captureSize = fSpec.selectedCaptureSize,
                previewSize = fSpec.selectedPreviewSize,
                hasFlash = fSpec.hasFlash,
                minEvStops = minEv,
                maxEvStops = maxEv,
                sensorSpec = fSpec
            )
        }

        // 2. Back Cameras (LENS_FACING_BACK)
        val backCandidates = available.filter { it.lensFacing == FACING_BACK }
        if (backCandidates.isEmpty()) {
            return DirectCamera2Rig(
                backOptions = listOf(createFallbackOption(FACING_BACK)),
                frontOption = frontOption
            )
        }

        // 2a. Main 1x (`eq35mm` in `22f..35f` with largest physical sensor diagonal, fallback `21f..41f`)
        val mainPoolStrict = backCandidates.filter { it.eq35mm in 22.0f..35.0f }
        val mainPoolRelaxed = mainPoolStrict.ifEmpty { backCandidates.filter { it.eq35mm in 21.0f..41.0f } }
        val mainSpec = (mainPoolRelaxed.ifEmpty { backCandidates })
            .sortedWith(
                compareByDescending<NativeCamera2SensorSpec> {
                    // Quantize sensor diagonal to 0.05mm so top-level logical wrapper ("0") wins ties over duplicate sub-ID
                    (it.sensorDiagMm * 20f).roundToInt()
                }
                    .thenByDescending { it.isTopLevelQueryable }
                    .thenBy { it.cameraId.toIntOrNull() ?: 999 }
            )
            .first()

        val mainMinEv = mainSpec.aeCompMinIndex * mainSpec.aeCompStepEv
        val mainMaxEv = mainSpec.aeCompMaxIndex * mainSpec.aeCompStepEv
        val mainRounded35 = mainSpec.eq35mm.roundToInt().coerceIn(21, 38)

        val mainOption = DirectCamera2LensOption(
            key = "1x",
            label = "1x",
            lensFacing = FACING_BACK,
            subLensCategory = SubLensCategory.MAIN_WIDE,
            targetCameraId = mainSpec.cameraId,
            fallbackParentLogicalId = mainSpec.fallbackParentLogicalId,
            zoomRatio = 1.0f,
            eq35mm = mainSpec.eq35mm,
            focal35mmRounded = mainRounded35,
            rawFocalMm = mainSpec.focalMm,
            fNumber = mainSpec.fNumber,
            captureSize = mainSpec.selectedCaptureSize,
            previewSize = mainSpec.selectedPreviewSize,
            hasFlash = mainSpec.hasFlash,
            minEvStops = mainMinEv,
            maxEvStops = mainMaxEv,
            sensorSpec = mainSpec
        )

        // 2b. Ultra-Wide 0.6x (`eq35mm < 21.0f`, e.g. hidden System ID "2" 1.65mm f/2.2 3280x2464 -> ~16mm)
        val uwSpec = backCandidates
            .filter { it.cameraId != mainSpec.cameraId && it.eq35mm < 21.0f }
            .sortedWith(
                compareByDescending<NativeCamera2SensorSpec> { it.isTopLevelQueryable }
                    .thenBy { it.eq35mm }
                    .thenBy { it.cameraId.toIntOrNull() ?: 999 }
            )
            .firstOrNull()

        val uwOption = uwSpec?.let { uw ->
            DirectCamera2LensOption(
                key = "0.6x",
                label = "0.6x",
                lensFacing = FACING_BACK,
                subLensCategory = SubLensCategory.ULTRA_WIDE,
                targetCameraId = uw.cameraId,
                fallbackParentLogicalId = uw.fallbackParentLogicalId ?: mainSpec.cameraId,
                zoomRatio = 1.0f,
                eq35mm = uw.eq35mm,
                focal35mmRounded = uw.eq35mm.roundToInt().coerceIn(11, 20),
                rawFocalMm = uw.focalMm,
                fNumber = uw.fNumber,
                captureSize = uw.selectedCaptureSize,
                previewSize = uw.selectedPreviewSize,
                hasFlash = uw.hasFlash,
                minEvStops = uw.aeCompMinIndex * uw.aeCompStepEv,
                maxEvStops = uw.aeCompMaxIndex * uw.aeCompStepEv,
                sensorSpec = uw
            )
        }

        // 2c. 2x (~52mm): Dedicated Optical Telephoto (`eq35mm >= 42f`) OR 2x In-Sensor Crop from MAIN_WIDE
        val teleCandidates = backCandidates.filter {
            it.cameraId != mainSpec.cameraId &&
                it.eq35mm >= 42.0f &&
                abs(it.focalMm - mainSpec.focalMm) > 0.6f
        }
        val dedicated2xTele = teleCandidates
            .filter { it.eq35mm in 42.0f..66.0f }
            .sortedWith(compareByDescending<NativeCamera2SensorSpec> { it.isTopLevelQueryable }.thenBy { it.eq35mm })
            .firstOrNull()

        val twoXOption = if (dedicated2xTele != null) {
            DirectCamera2LensOption(
                key = "2x",
                label = "2x",
                lensFacing = FACING_BACK,
                subLensCategory = SubLensCategory.OPTICAL_TELEPHOTO,
                targetCameraId = dedicated2xTele.cameraId,
                fallbackParentLogicalId = dedicated2xTele.fallbackParentLogicalId ?: mainSpec.cameraId,
                zoomRatio = 1.0f,
                eq35mm = dedicated2xTele.eq35mm,
                focal35mmRounded = dedicated2xTele.eq35mm.roundToInt(),
                rawFocalMm = dedicated2xTele.focalMm,
                fNumber = dedicated2xTele.fNumber,
                captureSize = dedicated2xTele.selectedCaptureSize,
                previewSize = dedicated2xTele.selectedPreviewSize,
                hasFlash = dedicated2xTele.hasFlash,
                minEvStops = dedicated2xTele.aeCompMinIndex * dedicated2xTele.aeCompStepEv,
                maxEvStops = dedicated2xTele.aeCompMaxIndex * dedicated2xTele.aeCompStepEv,
                sensorSpec = dedicated2xTele
            )
        } else {
            val cropZoom = 2.0f.coerceAtMost(mainSpec.maxZoomRatio.coerceAtLeast(2.0f))
            DirectCamera2LensOption(
                key = "2x",
                label = "2x",
                lensFacing = FACING_BACK,
                subLensCategory = SubLensCategory.INSENSOR_CROP_2X,
                targetCameraId = mainSpec.cameraId,
                fallbackParentLogicalId = mainSpec.fallbackParentLogicalId,
                zoomRatio = cropZoom,
                eq35mm = mainSpec.eq35mm * 2.0f,
                focal35mmRounded = (mainSpec.eq35mm * 2.0f).roundToInt(),
                rawFocalMm = mainSpec.focalMm,
                fNumber = mainSpec.fNumber,
                captureSize = mainSpec.selectedCaptureSize,
                previewSize = mainSpec.selectedPreviewSize,
                hasFlash = mainSpec.hasFlash,
                minEvStops = mainMinEv,
                maxEvStops = mainMaxEv,
                sensorSpec = mainSpec
            )
        }

        // 2d. Optional long optical telephoto (`eq35mm >= 67f`, e.g. 3x / 5x periscope)
        val dedicatedLongTele = teleCandidates
            .filter { it.eq35mm >= 67.0f }
            .maxByOrNull { it.eq35mm }

        val longTeleOption = dedicatedLongTele?.let { tele ->
            val mag = (tele.eq35mm / mainSpec.eq35mm.coerceAtLeast(22f)).roundToInt().coerceIn(3, 10)
            val key = "${mag}x"
            DirectCamera2LensOption(
                key = key,
                label = key,
                lensFacing = FACING_BACK,
                subLensCategory = SubLensCategory.OPTICAL_TELEPHOTO,
                targetCameraId = tele.cameraId,
                fallbackParentLogicalId = tele.fallbackParentLogicalId ?: mainSpec.cameraId,
                zoomRatio = 1.0f,
                eq35mm = tele.eq35mm,
                focal35mmRounded = tele.eq35mm.roundToInt(),
                rawFocalMm = tele.focalMm,
                fNumber = tele.fNumber,
                captureSize = tele.selectedCaptureSize,
                previewSize = tele.selectedPreviewSize,
                hasFlash = tele.hasFlash,
                minEvStops = tele.aeCompMinIndex * tele.aeCompStepEv,
                maxEvStops = tele.aeCompMaxIndex * tele.aeCompStepEv,
                sensorSpec = tele
            )
        }

        val orderedBack = buildList {
            if (uwOption != null) add(uwOption)
            add(mainOption)
            add(twoXOption)
            if (longTeleOption != null) add(longTeleOption)
        }

        return DirectCamera2Rig(
            backOptions = orderedBack,
            frontOption = frontOption
        )
    }

    private fun createFallbackOption(facing: Int): DirectCamera2LensOption {
        val id = if (facing == FACING_FRONT) "1" else "0"
        val spec = NativeCamera2SensorSpec(
            cameraId = id,
            lensFacing = facing,
            focalMm = 4.94f,
            eq35mm = 26.0f,
            fNumber = 1.8f,
            sensorWidthMm = 6.4f,
            sensorHeightMm = 4.8f
        )
        return DirectCamera2LensOption(
            key = "1x",
            label = "1x",
            lensFacing = facing,
            subLensCategory = SubLensCategory.MAIN_WIDE,
            targetCameraId = id,
            fallbackParentLogicalId = null,
            zoomRatio = 1.0f,
            eq35mm = 26.0f,
            focal35mmRounded = 26,
            rawFocalMm = 4.94f,
            fNumber = 1.8f,
            captureSize = PixelSize(4096, 3072),
            previewSize = PixelSize(1440, 1080),
            hasFlash = facing == FACING_BACK,
            minEvStops = -2.0f,
            maxEvStops = 2.0f,
            sensorSpec = spec
        )
    }
}

/**
 * Production Native `android.hardware.camera2` Controller (`API 24–36`):
 * - Explicitly probes camera IDs `0..15` (`getCameraCharacteristics("0").."15"`) + `cameraIdList` + `physicalCameraIds`
 *   to unlock hidden OEM auxiliary sensors (such as OEM device `System ID = "2"` `0.6x` Ultra-Wide) directly.
 * - Runs all camera state & `ImageReader` operations on a dedicated `HandlerThread("GColorLabCam2")`.
 * - Uses automatic `SENSOR_PIXEL_MODE = DEFAULT` pixel-binned JPEG sizes (`<= 4656px`, no 50MP toggle).
 * - Supports safe Locked-ISP (`EDGE_MODE_OFF` + `NOISE_REDUCTION_MODE_MINIMAL`/`FAST`), live `2x` in-sensor crop,
 *   EV exposure compensation, tap-to-focus (`AF` + `AE` metering), Flash (`OFF`/`AUTO`/`ON`), accurate
 *   `JPEG_ORIENTATION`, and automatic `OutputConfiguration.setPhysicalCameraId` fallback if direct open is restricted.
 */
class DirectCamera2Controller(
    context: Context,
    private val onStatusNotice: (String) -> Unit = {},
    private val onLensFallbackToMain: (blockedCameraId: String, reason: String) -> Unit = { _, _ -> }
) {
    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val cameraThread = HandlerThread("GColorLabCam2").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraExecutor = Executor { command ->
        if (!isReleased.get()) {
            cameraHandler.post(command)
        }
    }

    private val isReleased = AtomicBoolean(false)
    private val isCaptureInFlight = AtomicBoolean(false)
    private val cameraLifecycleLock = Any()

    // Guarded by cameraLifecycleLock & confined to cameraHandler to prevent CAMERA_IN_USE races
    private var openSessionGeneration: Long = 0L

    private var activeOption: DirectCamera2Math.DirectCamera2LensOption? = null
    private var boundOpenCameraId: String? = null
    private var boundPhysicalSubId: String? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var previewSurface: Surface? = null

    @Volatile
    private var attachedTextureView: TextureView? = null

    @Volatile
    private var currentEvStops: Float = 0f

    @Volatile
    private var currentFlashMode: CameraFlashMode = CameraFlashMode.OFF

    @Volatile
    private var currentAeAwbLocked: Boolean = false

    @Volatile
    private var activeFocusRect: MeteringRectangle? = null

    @Volatile
    private var physicalGravityDegrees: Int? = null

    private val orientationEventListener = object : OrientationEventListener(appContext) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            DirectCamera2Math.quantizeDeviceGravityDegrees(orientation)?.let { quantized ->
                physicalGravityDegrees = quantized
            }
        }
    }

    private var cancelFocusRunnable: Runnable? = null
    private var pendingRetryOpenRunnable: Runnable? = null
    private var pendingCaptureCallback: ((Bitmap, CapturedLensMetadata) -> Unit)? = null
    private var pendingCaptureRotationDeg: Int = 0
    private var precaptureTimeoutRunnable: Runnable? = null

    init {
        enableOrientationTrackingSafely()
    }

    private fun enableOrientationTrackingSafely() {
        runCatching {
            if (orientationEventListener.canDetectOrientation()) {
                orientationEventListener.enable()
            }
        }
    }

    private fun disableOrientationTrackingSafely() {
        runCatching {
            orientationEventListener.disable()
        }
    }

    companion object {
        /**
         * Probes camera IDs `0..15`, `getCameraIdList()`, and API 28+ `physicalCameraIds` at runtime.
         */
        fun discoverRig(
            context: Context,
            blockedCameraIds: Set<String> = emptySet()
        ): DirectCamera2Math.DirectCamera2Rig {
            return try {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                    ?: return DirectCamera2Math.buildDirectCamera2Rig(emptyList(), blockedCameraIds)

                val topLevelIds = LinkedHashSet<String>()
                // Explicitly scan Camera IDs 0..15 so hidden OEM sensors (e.g. HyperOS ID "2" Ultra-Wide) are discovered!
                for (idInt in 0..DirectCamera2Math.MAX_PROBING_CAMERA_ID) {
                    topLevelIds.add(idInt.toString())
                }
                runCatching { cm.cameraIdList }.getOrNull()?.forEach { topLevelIds.add(it) }

                val physicalParentMap = HashMap<String, String>()
                val discoveredChars = LinkedHashMap<String, CameraCharacteristics>()

                for (id in topLevelIds) {
                    val chars = try {
                        cm.getCameraCharacteristics(id)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    discoveredChars[id] = chars

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val physSet = Api28Camera2Helper.getPhysicalCameraIds(chars)
                        for (pid in physSet) {
                            if (pid != id && !physicalParentMap.containsKey(pid)) {
                                physicalParentMap[pid] = id
                            }
                        }
                    }
                }

                // Also inspect any physicalCameraIds outside 0..15 (e.g. "20", "21")
                val extraPhysicalSpecs = ArrayList<DirectCamera2Math.NativeCamera2SensorSpec>()
                for ((physId, parentId) in physicalParentMap) {
                    if (discoveredChars.containsKey(physId)) continue
                    val pChars = try {
                        cm.getCameraCharacteristics(physId)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    parseSensorSpec(
                        cameraId = physId,
                        fallbackParentId = parentId,
                        isTopLevelQueryable = false,
                        chars = pChars
                    )?.let { extraPhysicalSpecs.add(it) }
                }

                val allSpecs = ArrayList<DirectCamera2Math.NativeCamera2SensorSpec>(
                    discoveredChars.size + extraPhysicalSpecs.size
                )
                for ((id, chars) in discoveredChars) {
                    parseSensorSpec(
                        cameraId = id,
                        fallbackParentId = physicalParentMap[id],
                        isTopLevelQueryable = true,
                        chars = chars
                    )?.let { allSpecs.add(it) }
                }
                allSpecs.addAll(extraPhysicalSpecs)

                DirectCamera2Math.buildDirectCamera2Rig(allSpecs, blockedCameraIds)
            } catch (t: Throwable) {
                Log.w(TAG, "Camera2 hardware probe fallback", t)
                DirectCamera2Math.buildDirectCamera2Rig(emptyList(), blockedCameraIds)
            }
        }

        private fun parseSensorSpec(
            cameraId: String,
            fallbackParentId: String?,
            isTopLevelQueryable: Boolean,
            chars: CameraCharacteristics
        ): DirectCamera2Math.NativeCamera2SensorSpec? {
            val rawFacing = chars.get(CameraCharacteristics.LENS_FACING) ?: return null
            val mappedFacing = when (rawFacing) {
                CameraCharacteristics.LENS_FACING_FRONT -> DirectCamera2Math.FACING_FRONT
                CameraCharacteristics.LENS_FACING_BACK -> DirectCamera2Math.FACING_BACK
                else -> DirectCamera2Math.FACING_EXTERNAL
            }

            // Verify stream configuration map has standard JPEG & SurfaceTexture outputs
            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val jpegSizes = runCatching {
                streamMap.getOutputSizes(ImageFormat.JPEG)
                    ?.map { DirectCamera2Math.PixelSize(it.width, it.height) }
                    .orEmpty()
            }.getOrDefault(emptyList())
            if (jpegSizes.isEmpty()) return null

            val previewSizes = runCatching {
                streamMap.getOutputSizes(SurfaceTexture::class.java)
                    ?.map { DirectCamera2Math.PixelSize(it.width, it.height) }
                    .orEmpty()
            }.getOrDefault(emptyList())

            val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val rawFocal = focals?.firstOrNull { it > 0f } ?: 4.94f
            val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            val fNum = apertures?.firstOrNull { it > 0f } ?: 1.8f
            val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val sensorW = physSize?.width ?: 0f
            val sensorH = physSize?.height ?: 0f

            val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val actL = activeRect?.left ?: 0
            val actT = activeRect?.top ?: 0
            val actW = activeRect?.width() ?: jpegSizes.maxBy { it.pixels }.width
            val actH = activeRect?.height() ?: jpegSizes.maxBy { it.pixels }.height

            val eq35 = DirectCamera2Math.computeExact35mmEquivalent(rawFocal, sensorW, sensorH)
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

            var minZoom = 1.0f
            var maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                ?.coerceAtLeast(1.0f) ?: 8.0f
            var supportsControlZoom = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Api30ZoomHelper.readZoomRange(chars)?.let { (lo, hi) ->
                    minZoom = lo
                    maxZoom = hi
                    supportsControlZoom = true
                }
            }

            val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val aeMin = aeRange?.lower ?: 0
            val aeMax = aeRange?.upper ?: 0
            val aeStepRational = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            val aeStep = if (aeStepRational != null && aeStepRational.denominator != 0) {
                (aeStepRational.numerator.toFloat() / aeStepRational.denominator.toFloat()).takeIf { it > 0f } ?: (1f / 6f)
            } else {
                1f / 6f
            }

            val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?: intArrayOf(CaptureRequest.CONTROL_AF_MODE_OFF)
            val supportsMovableAf = DirectCamera2Math.shouldTriggerAfOnTap(minFocusDist, afModes)
            val preferredPreviewAfMode = DirectCamera2Math.resolvePreferredPreviewAfMode(minFocusDist, afModes)

            val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
            val isLegacy = hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

            val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
            val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            val abModes = chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: intArrayOf()

            val safeEdge = when {
                !isLegacy && CaptureRequest.EDGE_MODE_OFF in edgeModes -> CaptureRequest.EDGE_MODE_OFF
                CaptureRequest.EDGE_MODE_FAST in edgeModes -> CaptureRequest.EDGE_MODE_FAST
                else -> null
            }
            val safeNr = when {
                !isLegacy && CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in nrModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                CaptureRequest.NOISE_REDUCTION_MODE_FAST in nrModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                else -> null
            }
            val safeAb = when {
                !isLegacy && CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY in abModes ->
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST in abModes ->
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST
                else -> null
            }

            return DirectCamera2Math.NativeCamera2SensorSpec(
                cameraId = cameraId,
                fallbackParentLogicalId = fallbackParentId,
                isTopLevelQueryable = isTopLevelQueryable,
                lensFacing = mappedFacing,
                focalMm = rawFocal,
                eq35mm = eq35,
                fNumber = fNum,
                sensorWidthMm = sensorW,
                sensorHeightMm = sensorH,
                activeArrayLeft = actL,
                activeArrayTop = actT,
                activeArrayWidthPx = actW,
                activeArrayHeightPx = actH,
                sensorOrientationDeg = sensorOrientation,
                hasFlash = hasFlash,
                minZoomRatio = minZoom,
                maxZoomRatio = maxZoom,
                supportsControlZoomRatio = supportsControlZoom,
                aeCompMinIndex = aeMin,
                aeCompMaxIndex = aeMax,
                aeCompStepEv = aeStep,
                maxRegionsAf = maxAf,
                maxRegionsAe = maxAe,
                minimumFocusDistanceDiopters = minFocusDist,
                supportsMovableAf = supportsMovableAf,
                preferredContinuousAfMode = preferredPreviewAfMode,
                ispLockConfig = SafeCamera2IspLockConfig(safeEdge, safeNr, safeAb),
                standardJpegSizes = jpegSizes,
                previewSizes = previewSizes
            )
        }
    }

    fun attachTextureView(textureView: TextureView) {
        attachedTextureView = textureView
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                val opt = activeOption ?: return
                updateTextureViewTransformOnMain(textureView, width, height, opt)
                cameraHandler.post { openOrUpdateInternal(opt) }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                val opt = activeOption ?: return
                updateTextureViewTransformOnMain(textureView, width, height, opt)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                cameraHandler.post { closeSessionAndDeviceInternal() }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    fun bindLensOption(option: DirectCamera2Math.DirectCamera2LensOption) {
        if (isReleased.get()) return
        val tv = attachedTextureView
        if (tv != null && tv.width > 0 && tv.height > 0) {
            updateTextureViewTransformOnMain(tv, tv.width, tv.height, option)
        }
        cameraHandler.post {
            val prev = activeOption
            activeOption = option
            activeFocusRect = null

            // Fast in-session zoom transition when switching 1x <-> 2x in-sensor crop on the exact same camera ID!
            if (prev != null &&
                cameraDevice != null &&
                captureSession != null &&
                boundOpenCameraId == option.targetCameraId &&
                boundPhysicalSubId == null &&
                prev.captureSize == option.captureSize
            ) {
                updateRepeatingPreviewInternal()
                return@post
            }

            openOrUpdateInternal(option)
        }
    }

    fun setEvStops(evStops: Float) {
        currentEvStops = evStops.coerceIn(-3.0f, 3.0f)
        cameraHandler.post { updateRepeatingPreviewInternal() }
    }

    fun setFlashMode(mode: CameraFlashMode) {
        currentFlashMode = mode
        cameraHandler.post { updateRepeatingPreviewInternal() }
    }

    fun setAeAwbLock(locked: Boolean) {
        currentAeAwbLocked = locked
        cameraHandler.post {
            if (locked) {
                cancelFocusRunnable?.let { cameraHandler.removeCallbacks(it) }
            }
            updateRepeatingPreviewInternal()
        }
    }

    fun triggerTapToFocus(tapX: Float, tapY: Float, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0 || isReleased.get()) return
        cameraHandler.post {
            val opt = activeOption ?: return@post
            val spec = opt.sensorSpec
            if (spec.maxRegionsAf <= 0 && spec.maxRegionsAe <= 0) return@post
            val dev = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val pSurface = previewSurface ?: return@post

            val normX = (tapX / viewWidth.toFloat()).coerceIn(0.05f, 0.95f)
            val normY = (tapY / viewHeight.toFloat()).coerceIn(0.05f, 0.95f)

            val crop = DirectCamera2Math.computeCenterCropRegion(
                activeLeft = spec.activeArrayLeft,
                activeTop = spec.activeArrayTop,
                activeWidth = spec.activeArrayWidthPx,
                activeHeight = spec.activeArrayHeightPx,
                zoomRatio = opt.zoomRatio
            )

            // Map upright screen touch into sensor orientation coordinates
            val isFront = opt.lensFacing == DirectCamera2Math.FACING_FRONT
            val adjX = if (isFront) (1f - normX) else normX
            val (sensorNormX, sensorNormY) = when (((spec.sensorOrientationDeg % 360) + 360) % 360) {
                90 -> normY to (1f - adjX)
                270 -> (1f - normY) to adjX
                180 -> (1f - adjX) to (1f - normY)
                else -> adjX to normY
            }

            val boxW = (crop.width * 0.14f).roundToInt().coerceAtLeast(32)
            val boxH = (crop.height * 0.14f).roundToInt().coerceAtLeast(32)
            val cx = (crop.left + sensorNormX * crop.width).roundToInt()
            val cy = (crop.top + sensorNormY * crop.height).roundToInt()

            val left = (cx - boxW / 2).coerceIn(crop.left, (crop.right - boxW).coerceAtLeast(crop.left))
            val top = (cy - boxH / 2).coerceIn(crop.top, (crop.bottom - boxH).coerceAtLeast(crop.top))
            val rect = MeteringRectangle(Rect(left, top, left + boxW, top + boxH), MeteringRectangle.METERING_WEIGHT_MAX - 1)
            activeFocusRect = rect

            try {
                if (!spec.supportsMovableAf || spec.maxRegionsAf <= 0) {
                    // Fixed-focus lens (e.g. OEM device 0.6x IMX355 / Front OV20B):
                    // Apply Tap-to-Expose (CONTROL_AE_REGIONS) ONLY; NEVER send CONTROL_AF_TRIGGER_START or AF_MODE_AUTO!
                    if (spec.maxRegionsAe > 0) {
                        updateRepeatingPreviewInternal()
                    } else {
                        activeFocusRect = null
                        return@post
                    }
                } else {
                    val focusBuilder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(pSurface)
                        applyCommonControls(this, opt, isStillCapture = false, overrideAfMode = CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    }
                    val repeatFocusBuilder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(pSurface)
                        applyCommonControls(this, opt, isStillCapture = false, overrideAfMode = CaptureRequest.CONTROL_AF_MODE_AUTO)
                    }
                    session.setRepeatingRequest(repeatFocusBuilder.build(), null, cameraHandler)
                    session.capture(focusBuilder.build(), null, cameraHandler)
                }

                cancelFocusRunnable?.let { cameraHandler.removeCallbacks(it) }
                if (!currentAeAwbLocked) {
                    val resetTask = Runnable {
                        activeFocusRect = null
                        updateRepeatingPreviewInternal()
                    }
                    cancelFocusRunnable = resetTask
                    cameraHandler.postDelayed(resetTask, 3200L)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Tap-to-focus/AE request ignored by HAL", t)
            }
        }
    }

    fun captureStillPhoto(
        surfaceRotationDegrees: Int,
        onCaptured: (Bitmap, CapturedLensMetadata) -> Unit,
        onCaptureFailed: (String) -> Unit
    ) {
        if (isReleased.get()) return
        if (!isCaptureInFlight.compareAndSet(false, true)) return

        cameraHandler.post {
            val opt = activeOption
            val dev = cameraDevice
            val session = captureSession
            val reader = jpegReader
            val pSurface = previewSurface
            if (opt == null || dev == null || session == null || reader == null || pSurface == null) {
                isCaptureInFlight.set(false)
                mainHandler.post { onCaptureFailed("Sesi kamera sedang bersiap, coba sesaat lagi.") }
                return@post
            }

            pendingCaptureCallback = onCaptured
            pendingCaptureRotationDeg = surfaceRotationDegrees

            val useFlashPrecapture = opt.hasFlash && currentFlashMode != CameraFlashMode.OFF
            if (!useFlashPrecapture) {
                executeStillCaptureRequestInternal(dev, session, pSurface, reader.surface, opt, onCaptureFailed)
                return@post
            }

            // Trigger AE Precapture sequence for AUTO / ON Flash with safe 650ms timeout guard
            val firedCapture = AtomicBoolean(false)
            val fireOnce = {
                if (firedCapture.compareAndSet(false, true)) {
                    precaptureTimeoutRunnable?.let { cameraHandler.removeCallbacks(it) }
                    precaptureTimeoutRunnable = null
                    executeStillCaptureRequestInternal(dev, session, pSurface, reader.surface, opt, onCaptureFailed)
                }
            }

            val timeoutTask = Runnable { fireOnce() }
            precaptureTimeoutRunnable = timeoutTask
            cameraHandler.postDelayed(timeoutTask, 650L)

            try {
                val precaptureReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(pSurface)
                    applyCommonControls(this, opt, isStillCapture = false)
                    set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                }
                session.capture(
                    precaptureReq.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            s: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                            if (aeState == null ||
                                aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                                aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                            ) {
                                fireOnce()
                            }
                        }

                        override fun onCaptureFailed(
                            s: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure
                        ) {
                            fireOnce()
                        }
                    },
                    cameraHandler
                )
            } catch (_: Throwable) {
                fireOnce()
            }
        }
    }

    fun pauseSession() {
        disableOrientationTrackingSafely()
        cameraHandler.post { closeSessionAndDeviceInternal() }
    }

    fun resumeSessionIfReady() {
        enableOrientationTrackingSafely()
        cameraHandler.post {
            val opt = activeOption ?: return@post
            if (cameraDevice == null) {
                openOrUpdateInternal(opt)
            }
        }
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        disableOrientationTrackingSafely()
        cameraHandler.post {
            closeSessionAndDeviceInternal()
            runCatching { cameraThread.quitSafely() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openOrUpdateInternal(
        option: DirectCamera2Math.DirectCamera2LensOption,
        usePhysicalParentFallback: Boolean = false,
        inUseRetryAttempted: Boolean = false
    ) {
        if (isReleased.get()) return
        val tv = attachedTextureView ?: return
        val surfaceTex = tv.surfaceTexture ?: return

        synchronized(cameraLifecycleLock) {
            closeSessionAndDeviceInternal()
            val expectedGeneration = ++openSessionGeneration

            val openId = if (usePhysicalParentFallback && !option.fallbackParentLogicalId.isNullOrBlank()) {
                option.fallbackParentLogicalId
            } else {
                option.targetCameraId
            }
            val physicalSubId = if (usePhysicalParentFallback && openId != option.targetCameraId) {
                option.targetCameraId
            } else {
                null
            }

            // Configure SurfaceTexture buffer & automatic binned JPEG ImageReader
            surfaceTex.setDefaultBufferSize(option.previewSize.width, option.previewSize.height)
            val pSurface = Surface(surfaceTex)
            previewSurface = pSurface

            val reader = ImageReader.newInstance(
                option.captureSize.width,
                option.captureSize.height,
                ImageFormat.JPEG,
                2
            )
            reader.setOnImageAvailableListener(
                { ir -> handleCapturedJpegImage(ir, option) },
                cameraHandler
            )
            jpegReader = reader

            boundOpenCameraId = openId
            boundPhysicalSubId = physicalSubId

            try {
                cameraManager.openCamera(
                    openId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            synchronized(cameraLifecycleLock) {
                                if (isReleased.get() || expectedGeneration != openSessionGeneration) {
                                    runCatching { camera.close() }
                                    return
                                }
                                cameraDevice = camera
                                createCaptureSessionInternal(
                                    device = camera,
                                    pSurface = pSurface,
                                    jSurface = reader.surface,
                                    option = option,
                                    physicalSubId = physicalSubId,
                                    expectedGeneration = expectedGeneration
                                )
                            }
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            synchronized(cameraLifecycleLock) {
                                runCatching { camera.close() }
                                if (cameraDevice === camera) cameraDevice = null
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            synchronized(cameraLifecycleLock) {
                                runCatching { camera.close() }
                                if (cameraDevice === camera) cameraDevice = null
                                if (expectedGeneration != openSessionGeneration || isReleased.get()) return
                            }
                            if ((error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) && !inUseRetryAttempted) {
                                scheduleInUseRetry(option, usePhysicalParentFallback)
                                return
                            }
                            handleOpenOrSessionFailure(option, usePhysicalParentFallback, "Kode HAL $error")
                        }
                    },
                    cameraHandler
                )
            } catch (cae: android.hardware.camera2.CameraAccessException) {
                Log.w(TAG, "Direct openCamera($openId) CameraAccessException(${cae.reason}): ${cae.message}")
                if ((cae.reason == android.hardware.camera2.CameraAccessException.CAMERA_IN_USE ||
                        cae.reason == android.hardware.camera2.CameraAccessException.MAX_CAMERAS_IN_USE) &&
                    !inUseRetryAttempted
                ) {
                    scheduleInUseRetry(option, usePhysicalParentFallback)
                    return
                }
                handleOpenOrSessionFailure(option, usePhysicalParentFallback, cae.localizedMessage ?: "Akses kamera ditolak HAL")
            } catch (t: Throwable) {
                Log.w(TAG, "Direct openCamera($openId) threw ${t.javaClass.simpleName}: ${t.message}")
                handleOpenOrSessionFailure(option, usePhysicalParentFallback, t.localizedMessage ?: "Akses kamera ditolak HAL")
            }
        }
    }

    private fun scheduleInUseRetry(
        option: DirectCamera2Math.DirectCamera2LensOption,
        usePhysicalParentFallback: Boolean
    ) {
        pendingRetryOpenRunnable?.let { cameraHandler.removeCallbacks(it) }
        val retryTask = Runnable {
            pendingRetryOpenRunnable = null
            if (!isReleased.get() && activeOption?.key == option.key) {
                openOrUpdateInternal(
                    option = option,
                    usePhysicalParentFallback = usePhysicalParentFallback,
                    inUseRetryAttempted = true
                )
            }
        }
        pendingRetryOpenRunnable = retryTask
        cameraHandler.postDelayed(retryTask, 120L)
    }

    private fun handleOpenOrSessionFailure(
        option: DirectCamera2Math.DirectCamera2LensOption,
        alreadyTriedPhysicalFallback: Boolean,
        detail: String
    ) {
        if (!alreadyTriedPhysicalFallback &&
            !option.fallbackParentLogicalId.isNullOrBlank() &&
            option.fallbackParentLogicalId != option.targetCameraId &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            Log.i(TAG, "Falling back to OutputConfiguration.setPhysicalCameraId(${option.targetCameraId}) via parent ${option.fallbackParentLogicalId}")
            openOrUpdateInternal(option, usePhysicalParentFallback = true)
            return
        }

        if (option.key != "1x") {
            mainHandler.post {
                onLensFallbackToMain(
                    option.targetCameraId,
                    "Sensor ${option.label} (ID ${option.targetCameraId}) dibatasi oleh firmware ($detail); dialihkan aman ke 1x."
                )
            }
        } else {
            mainHandler.post {
                onStatusNotice("Tidak dapat membuka sensor kamera ($detail).")
            }
        }
    }

    private fun createCaptureSessionInternal(
        device: CameraDevice,
        pSurface: Surface,
        jSurface: Surface,
        option: DirectCamera2Math.DirectCamera2LensOption,
        physicalSubId: String?,
        expectedGeneration: Long
    ) {
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                synchronized(cameraLifecycleLock) {
                    if (isReleased.get() || cameraDevice !== device || expectedGeneration != openSessionGeneration) {
                        runCatching { session.close() }
                        return
                    }
                    captureSession = session
                }
                updateRepeatingPreviewInternal()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                synchronized(cameraLifecycleLock) {
                    if (expectedGeneration != openSessionGeneration || isReleased.get()) return
                }
                Log.w(TAG, "CaptureSession configure failed for ${option.key} (open=$boundOpenCameraId, phys=$physicalSubId)")
                handleOpenOrSessionFailure(
                    option = option,
                    alreadyTriedPhysicalFallback = physicalSubId != null,
                    detail = "Konfigurasi stream gagal"
                )
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Api28Camera2Helper.createSession(
                    device = device,
                    surfaces = listOf(pSurface, jSurface),
                    physicalCameraId = physicalSubId,
                    executor = cameraExecutor,
                    callback = stateCallback
                )
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(pSurface, jSurface), stateCallback, cameraHandler)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "createCaptureSession failed", t)
            handleOpenOrSessionFailure(
                option = option,
                alreadyTriedPhysicalFallback = physicalSubId != null,
                detail = t.localizedMessage ?: "Session error"
            )
        }
    }

    private fun updateRepeatingPreviewInternal() {
        val dev = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return
        val opt = activeOption ?: return
        try {
            val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                applyCommonControls(this, opt, isStillCapture = false)
            }
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "setRepeatingRequest warning", t)
        }
    }

    private fun executeStillCaptureRequestInternal(
        dev: CameraDevice,
        session: CameraCaptureSession,
        pSurface: Surface,
        jSurface: Surface,
        opt: DirectCamera2Math.DirectCamera2LensOption,
        onCaptureFailed: (String) -> Unit
    ) {
        try {
            val isFront = opt.lensFacing == DirectCamera2Math.FACING_FRONT
            val gravityDeg = physicalGravityDegrees
            val jpegOrientation = if (gravityDeg != null) {
                DirectCamera2Math.computeJpegOrientationFromDeviceGravity(
                    sensorOrientationDeg = opt.sensorSpec.sensorOrientationDeg,
                    isFrontFacing = isFront,
                    deviceGravityDegrees = gravityDeg
                )
            } else {
                DirectCamera2Math.computeJpegOrientation(
                    sensorOrientationDeg = opt.sensorSpec.sensorOrientationDeg,
                    isFrontFacing = isFront,
                    surfaceRotationDegrees = pendingCaptureRotationDeg
                )
            }

            val captureBuilder = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jSurface)
                applyCommonControls(this, opt, isStillCapture = true)
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            }

            session.capture(
                captureBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        isCaptureInFlight.set(false)
                        pendingCaptureCallback = null
                        updateRepeatingPreviewInternal()
                        mainHandler.post { onCaptureFailed("Gagal mengambil gambar dari sensor.") }
                    }

                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        updateRepeatingPreviewInternal()
                    }
                },
                cameraHandler
            )
        } catch (t: Throwable) {
            isCaptureInFlight.set(false)
            pendingCaptureCallback = null
            mainHandler.post { onCaptureFailed(t.localizedMessage ?: "Gagal memicu rana kamera.") }
        }
    }

    private fun applyCommonControls(
        builder: CaptureRequest.Builder,
        option: DirectCamera2Math.DirectCamera2LensOption,
        isStillCapture: Boolean,
        overrideAfMode: Int? = null
    ) {
        val spec = option.sensorSpec
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        val safeAfMode = (if (spec.supportsMovableAf) overrideAfMode else null)
            ?: spec.preferredContinuousAfMode
        builder.set(CaptureRequest.CONTROL_AF_MODE, safeAfMode)

        // Keep standard pixel-binned sensor mode explicitly on API 31+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Api31SensorPixelModeHelper.applyDefaultPixelModeSafely(builder)
        }

        // Flash & AE Mode
        if (option.hasFlash) {
            when (currentFlashMode) {
                CameraFlashMode.OFF -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
                CameraFlashMode.AUTO -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
                CameraFlashMode.ON -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        // EV Exposure Compensation & Manual Rangefinder AE/AWB Lock
        if (spec.aeCompMinIndex < spec.aeCompMaxIndex && spec.aeCompStepEv > 0f) {
            val compIdx = (currentEvStops / spec.aeCompStepEv).roundToInt()
                .coerceIn(spec.aeCompMinIndex, spec.aeCompMaxIndex)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compIdx)
        }
        runCatching { builder.set(CaptureRequest.CONTROL_AE_LOCK, currentAeAwbLocked) }
        runCatching { builder.set(CaptureRequest.CONTROL_AWB_LOCK, currentAeAwbLocked) }

        // 2x In-Sensor Crop / Zoom (`CONTROL_ZOOM_RATIO` on API 30+, `SCALER_CROP_REGION` below API 30)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && spec.supportsControlZoomRatio) {
            val clampedZoom = option.zoomRatio.coerceIn(spec.minZoomRatio, spec.maxZoomRatio)
            Api30ZoomHelper.applyControlZoomRatio(builder, clampedZoom)
        } else if (option.zoomRatio > 1.001f) {
            val c = DirectCamera2Math.computeCenterCropRegion(
                activeLeft = spec.activeArrayLeft,
                activeTop = spec.activeArrayTop,
                activeWidth = spec.activeArrayWidthPx,
                activeHeight = spec.activeArrayHeightPx,
                zoomRatio = option.zoomRatio
            )
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(c.left, c.top, c.right, c.bottom))
        }

        // Tap-to-Focus AF/AE Regions (AF regions strictly guarded by supportsMovableAf)
        activeFocusRect?.let { mr ->
            if (spec.supportsMovableAf && spec.maxRegionsAf > 0) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(mr))
            }
            if (spec.maxRegionsAe > 0) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(mr))
            }
        }

        // Locked-ISP controls: bypass synthetic edge oversharpening & heavy plastic denoising on capture
        if (isStillCapture) {
            spec.ispLockConfig.edgeMode?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
            spec.ispLockConfig.noiseReductionMode?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            spec.ispLockConfig.aberrationMode?.let { builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, it) }
        }
    }

    private fun handleCapturedJpegImage(
        reader: ImageReader,
        option: DirectCamera2Math.DirectCamera2LensOption
    ) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            val callback = pendingCaptureCallback
            pendingCaptureCallback = null
            if (callback == null) return

            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val jpegBytes = ByteArray(buffer.remaining())
            buffer.get(jpegBytes)

            var exifOrientation = ExifInterface.ORIENTATION_NORMAL
            var realIso = 100
            var realShutter = "1/160s"
            var rawExpStr = "0.00625"

            runCatching {
                val exif = ExifInterface(ByteArrayInputStream(jpegBytes))
                exifOrientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
                val isoTag = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
                if (isoTag > 0) realIso = isoTag
                exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.trim()?.takeIf { it.isNotEmpty() }?.let { exp ->
                    val (canonSec, prettyShutter) = ExifAndVaultManager.formatShutterSpeedAttribute(exp, "1/160s")
                    if (canonSec.isNotEmpty()) {
                        rawExpStr = canonSec
                        realShutter = prettyShutter
                    }
                }
            }

            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return

            val isFront = option.lensFacing == DirectCamera2Math.FACING_FRONT
            val m = Matrix()
            when (exifOrientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.preScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.preScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    m.postRotate(90f)
                    m.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    m.postRotate(270f)
                    m.postScale(-1f, 1f)
                }
            }
            // Mirror front camera horizontally so saved portrait matches live rangefinder viewfinder
            if (isFront && exifOrientation != ExifInterface.ORIENTATION_FLIP_HORIZONTAL) {
                m.postScale(-1f, 1f)
            }

            val finalBmp = if (m.isIdentity) {
                decoded
            } else {
                val transformed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
                if (transformed !== decoded) decoded.recycle()
                transformed
            }

            val meta = CapturedLensMetadata(
                subLensCategory = option.subLensCategory,
                focal35mm = option.focal35mmRounded,
                rawFocalMm = option.rawFocalMm,
                fNumber = option.fNumber,
                zoomLabel = option.label,
                iso = realIso,
                shutterSpeed = realShutter,
                rawExposureTimeSec = rawExpStr,
                cameraId = option.targetCameraId
            )

            mainHandler.post { callback(finalBmp, meta) }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed decoding Camera2 JPEG frame", t)
        } finally {
            image.close()
            isCaptureInFlight.set(false)
        }
    }

    private fun updateTextureViewTransformOnMain(
        textureView: TextureView,
        viewWidth: Int,
        viewHeight: Int,
        option: DirectCamera2Math.DirectCamera2LensOption
    ) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        mainHandler.post {
            val rotation = getDisplayRotationEnum(textureView)
            val bufferW = option.previewSize.width.toFloat()
            val bufferH = option.previewSize.height.toFloat()
            val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
            val bufRect = RectF(0f, 0f, bufferH, bufferW)
            val centerX = viewRect.centerX()
            val centerY = viewRect.centerY()
            val matrix = Matrix()

            if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
                bufRect.offset(centerX - bufRect.centerX(), centerY - bufRect.centerY())
                matrix.setRectToRect(viewRect, bufRect, Matrix.ScaleToFit.FILL)
                val scale = max(
                    viewHeight.toFloat() / bufferH,
                    viewWidth.toFloat() / bufferW
                )
                matrix.postScale(scale, scale, centerX, centerY)
                val rotDeg = 90f * (rotation - 2)
                matrix.postRotate(rotDeg, centerX, centerY)
            } else {
                // Portrait (ROTATION_0 / ROTATION_180): sensor buffer is landscape (bufferW x bufferH),
                // which SurfaceTexture rotates to upright (bufferH x bufferW); apply center-crop fill!
                val uprightBufW = bufferH
                val uprightBufH = bufferW
                val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
                val bufAspect = uprightBufW / uprightBufH
                val scaleX: Float
                val scaleY: Float
                if (bufAspect > viewAspect) {
                    scaleX = bufAspect / viewAspect
                    scaleY = 1f
                } else {
                    scaleX = 1f
                    scaleY = viewAspect / bufAspect
                }
                matrix.setScale(scaleX, scaleY, centerX, centerY)
                if (rotation == Surface.ROTATION_180) {
                    matrix.postRotate(180f, centerX, centerY)
                }
            }
            textureView.setTransform(matrix)
        }
    }

    private fun getDisplayRotationEnum(view: TextureView): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                view.display?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                (view.context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)
                    ?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            }
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }
    }

    private fun closeSessionAndDeviceInternal() {
        synchronized(cameraLifecycleLock) {
            openSessionGeneration++
            pendingRetryOpenRunnable?.let { cameraHandler.removeCallbacks(it) }
            pendingRetryOpenRunnable = null
            cancelFocusRunnable?.let { cameraHandler.removeCallbacks(it) }
            cancelFocusRunnable = null
            precaptureTimeoutRunnable?.let { cameraHandler.removeCallbacks(it) }
            precaptureTimeoutRunnable = null

            captureSession?.let { activeSes ->
                runCatching { activeSes.stopRepeating() }
                runCatching { activeSes.abortCaptures() }
                runCatching { activeSes.close() }
            }
            captureSession = null

            runCatching { cameraDevice?.close() }
            cameraDevice = null

            runCatching { jpegReader?.close() }
            jpegReader = null

            runCatching { previewSurface?.release() }
            previewSurface = null

            boundOpenCameraId = null
            boundPhysicalSubId = null
            isCaptureInFlight.set(false)
        }
    }

    private object Api28Camera2Helper {
        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.P)
        fun getPhysicalCameraIds(chars: CameraCharacteristics): Set<String> {
            return try {
                chars.physicalCameraIds
            } catch (_: Throwable) {
                emptySet()
            }
        }

        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.P)
        fun createSession(
            device: CameraDevice,
            surfaces: List<Surface>,
            physicalCameraId: String?,
            executor: Executor,
            callback: CameraCaptureSession.StateCallback
        ) {
            val outConfigs = surfaces.map { s ->
                OutputConfiguration(s).apply {
                    if (!physicalCameraId.isNullOrBlank()) {
                        try {
                            setPhysicalCameraId(physicalCameraId)
                        } catch (_: Throwable) {
                            // Ignore if HAL rejects physical tag
                        }
                    }
                }
            }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outConfigs,
                executor,
                callback
            )
            device.createCaptureSession(sessionConfig)
        }
    }

    private object Api30ZoomHelper {
        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.R)
        fun readZoomRange(chars: CameraCharacteristics): Pair<Float, Float>? {
            return try {
                val r = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return null
                r.lower.coerceAtLeast(0.1f) to r.upper.coerceAtLeast(1.0f)
            } catch (_: Throwable) {
                null
            }
        }

        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.R)
        fun applyControlZoomRatio(builder: CaptureRequest.Builder, zoom: Float) {
            try {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            } catch (_: Throwable) {
                // Safe no-op
            }
        }
    }

    private object Api31SensorPixelModeHelper {
        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.S)
        fun applyDefaultPixelModeSafely(builder: CaptureRequest.Builder) {
            try {
                builder.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_DEFAULT)
            } catch (_: Throwable) {
                // Safe no-op when key is unsupported on sensor
            }
        }
    }
}
