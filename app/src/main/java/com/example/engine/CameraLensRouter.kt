package com.example.engine

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExtendableBuilder
import androidx.camera.lifecycle.ProcessCameraProvider
import com.example.model.SubLensCategory
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

private const val TAG = "CameraLensRouter"
private const val FULL_FRAME_DIAGONAL_MM = 43.266615f

enum class LensSwitchTopology {
    /** Logical camera natively zooms < 1.0x (e.g. minZoomRatio <= 0.88f via HAL SAT) without session rebind. */
    LOGICAL_ZOOM_RATIO,

    /** Auxiliary lens is exposed as its own CameraInfo in ProcessCameraProvider.availableCameraInfos. */
    STANDALONE_CAMERA_ID,

    /** Logical camera clamps minZoomRatio >= 1.0x, so we route to physical sub-camera ID (API 28+). */
    PHYSICAL_SUB_CAMERA
}

data class SafeCamera2IspLockConfig(
    val edgeMode: Int?,
    val noiseReductionMode: Int?,
    val aberrationMode: Int?
)

/**
 * Pure hardware descriptor for a discovered logical or physical camera sensor.
 * Kept free of Android framework types so multi-topology routing is 100% unit-testable on JVM.
 */
data class CameraSensorProbe(
    val cameraId: String,
    val parentLogicalId: String?, // Non-null when discovered via CameraCharacteristics.physicalCameraIds
    val isExposedInCameraX: Boolean,
    val rawFocalMm: Float,
    val focal35mm: Int,
    val fNumber: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val activeArrayWidthPx: Int,
    val activeArrayHeightPx: Int,
    val minZoomRatio: Float = 1.0f,
    val maxZoomRatio: Float = 8.0f,
    val ispLockConfig: SafeCamera2IspLockConfig = SafeCamera2IspLockConfig(null, null, null)
) {
    val megapixels: Float
        get() = if (activeArrayWidthPx > 0 && activeArrayHeightPx > 0) {
            (activeArrayWidthPx.toLong() * activeArrayHeightPx.toLong()) / 1_000_000f
        } else {
            12f
        }
}

data class LensHardwareOption(
    val key: String, // "0.6x", "1x", "2x", "3x", "5x"
    val label: String,
    val nominalZoom: Float,
    val subLensCategory: SubLensCategory,
    val topology: LensSwitchTopology,
    val logicalCameraId: String,
    val physicalCameraId: String?,
    val targetZoomRatio: Float,
    val focal35mm: Int,
    val rawFocalMm: Float,
    val fNumber: Float,
    val ispLockConfig: SafeCamera2IspLockConfig,
    val preserveHalSatPipeline: Boolean = false
) {
    val opticalHudBadge: String
        get() = String.format(
            Locale.US,
            "%dmm f/%.2f • %s",
            focal35mm,
            fNumber,
            when (subLensCategory) {
                SubLensCategory.ULTRA_WIDE -> "UW"
                SubLensCategory.MAIN_WIDE -> "MAIN"
                SubLensCategory.INSENSOR_CROP_2X -> "2X CROP"
                SubLensCategory.OPTICAL_TELEPHOTO -> "TELE"
            }
        )
}

data class LensRigProfile(
    val lensFacing: Int,
    val options: List<LensHardwareOption>,
    val hasDedicatedTelephoto: Boolean
) {
    fun optionForKeyOrDefault(key: String): LensHardwareOption {
        return options.firstOrNull { it.key == key }
            ?: options.firstOrNull { it.key == "1x" }
            ?: options.first()
    }
}

data class CapturedLensMetadata(
    val subLensCategory: SubLensCategory,
    val focal35mm: Int,
    val rawFocalMm: Float,
    val fNumber: Float,
    val zoomLabel: String,
    val iso: Int = 100,
    val shutterSpeed: String = "1/160s",
    val rawExposureTimeSec: String = "0.00625",
    val cameraId: String = "0"
)

/**
 * Universal Cross-Vendor Multi-Topology Camera Lens Router (API 24-36, Zero OEM Hardcoding).
 *
 * Solves Android auxiliary/ultra-wide camera switching across all 3 HAL topologies:
 * 1. Native Logical Zoom (`minZoomRatio <= 0.88f` on primary logical camera, preserving HAL SAT compatibility).
 * 2. Standalone Auxiliary CameraInfo (`minZoomRatio >= 1.0f` on primary `"0"`, separate back CameraInfo `"2"`/`"21"`).
 * 3. Hidden Physical Sub-Camera (`minZoomRatio >= 1.0f` on `"0"`, physical Ultra-Wide ID inside `physicalCameraIds` on API 28+).
 */
object CameraLensRouter {

    /**
     * Computes exact 35mm full-frame equivalent focal length from physical focal length (mm)
     * and active sensor physical dimensions (mm) using diagonal equivalence (43.2666mm).
     */
    fun compute35mmEquivalentFocal(
        rawFocalMm: Float,
        sensorWidthMm: Float,
        sensorHeightMm: Float
    ): Int {
        if (rawFocalMm <= 0f) return 26
        val sensorDiag = hypot(sensorWidthMm.coerceAtLeast(0f), sensorHeightMm.coerceAtLeast(0f))
        if (sensorDiag in 1.8f..45.0f) {
            val eq = (rawFocalMm * (FULL_FRAME_DIAGONAL_MM / sensorDiag)).roundToInt()
            if (eq in 8..400) return eq
        }
        return when {
            rawFocalMm < 2.85f -> 16
            rawFocalMm < 8.4f -> 26
            rawFocalMm < 14.0f -> 52
            else -> 75
        }
    }

    /**
     * Pure deterministic builder that constructs the lens switcher options (`0.6x`, `1x`, `2x`, and
     * optional `3x+` optical tele) from probed sensors without any device/OEM string checks.
     */
    fun buildLensRigFromProbes(
        lensFacing: Int,
        probes: List<CameraSensorProbe>,
        blockedPhysicalIds: Set<String> = emptySet()
    ): LensRigProfile {
        if (probes.isEmpty()) {
            val fallbackLock = SafeCamera2IspLockConfig(null, null, null)
            val fallbackMain = LensHardwareOption(
                key = "1x",
                label = "1x",
                nominalZoom = 1.0f,
                subLensCategory = SubLensCategory.MAIN_WIDE,
                topology = LensSwitchTopology.LOGICAL_ZOOM_RATIO,
                logicalCameraId = if (lensFacing == CameraSelector.LENS_FACING_FRONT) "1" else "0",
                physicalCameraId = null,
                targetZoomRatio = 1.0f,
                focal35mm = 26,
                rawFocalMm = 5.0f,
                fNumber = 1.8f,
                ispLockConfig = fallbackLock
            )
            return LensRigProfile(lensFacing, listOf(fallbackMain), hasDedicatedTelephoto = false)
        }

        if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            val frontPrimary = probes.firstOrNull { it.isExposedInCameraX && it.parentLogicalId == null } ?: probes.first()
            val frontMain = LensHardwareOption(
                key = "1x",
                label = "1x",
                nominalZoom = 1.0f,
                subLensCategory = SubLensCategory.MAIN_WIDE,
                topology = LensSwitchTopology.LOGICAL_ZOOM_RATIO,
                logicalCameraId = frontPrimary.cameraId,
                physicalCameraId = null,
                targetZoomRatio = 1.0f,
                focal35mm = frontPrimary.focal35mm.coerceIn(18, 35),
                rawFocalMm = frontPrimary.rawFocalMm,
                fNumber = frontPrimary.fNumber,
                ispLockConfig = frontPrimary.ispLockConfig
            )
            return LensRigProfile(lensFacing, listOf(frontMain), hasDedicatedTelephoto = false)
        }

        val exposedLogical = probes.filter { it.isExposedInCameraX && it.parentLogicalId == null }

        // 1. Identify Primary 1x Main Wide sensor (21..40mm equiv, preferring first exposed CameraX logical ID)
        val primaryLogical = exposedLogical.firstOrNull { it.focal35mm in 21..40 }
            ?: exposedLogical.firstOrNull()
            ?: probes.firstOrNull { it.focal35mm in 21..40 }
            ?: probes.first()

        val physicalMainMatch = probes.firstOrNull {
            it.parentLogicalId == primaryLogical.cameraId && it.focal35mm in 21..40
        }
        val mainFocal35 = physicalMainMatch?.focal35mm ?: primaryLogical.focal35mm.coerceIn(22, 35)
        val mainRawFocal = if ((physicalMainMatch?.rawFocalMm ?: 0f) > 0f) {
            physicalMainMatch!!.rawFocalMm
        } else {
            primaryLogical.rawFocalMm
        }
        val mainFNumber = if ((physicalMainMatch?.fNumber ?: 0f) > 0f) {
            physicalMainMatch!!.fNumber
        } else {
            primaryLogical.fNumber
        }

        val usesLogicalSat = primaryLogical.minZoomRatio <= 0.88f

        // 2. Discover Ultra-Wide (0.6x): focal35mm <= 20mm OR rawFocalMm in 0.7..2.85mm (strictly wider than main)
        val uwCandidates = probes.filter { p ->
            p.cameraId != primaryLogical.cameraId &&
                (p.focal35mm in 10..20 || (p.rawFocalMm in 0.7f..2.85f && p.focal35mm < mainFocal35 - 3))
        }
        val standaloneUw = uwCandidates
            .filter { it.isExposedInCameraX && it.parentLogicalId == null }
            .minByOrNull { it.focal35mm }
        val physicalUw = uwCandidates
            .filter { it.parentLogicalId != null && it.cameraId !in blockedPhysicalIds }
            .minByOrNull { it.focal35mm }
        val anyUwHardware = standaloneUw ?: physicalUw ?: uwCandidates.minByOrNull { it.focal35mm }

        val uwFocal35 = anyUwHardware?.focal35mm ?: 16
        val uwRawFocal = anyUwHardware?.rawFocalMm ?: 1.75f
        val uwFNumber = anyUwHardware?.fNumber ?: 2.2f

        val ultraWideOption: LensHardwareOption? = when {
            // Topology 1: Primary logical camera natively supports < 0.88x optical ultra-wide zoom via HAL SAT.
            // Preserve HAL SAT pipeline (do not force EDGE_MODE_OFF/MINIMAL_NR) so Qualcomm/MTK/Exynos SAT switches lenses!
            usesLogicalSat -> {
                val desiredRatio = (uwFocal35.toFloat() / mainFocal35.toFloat())
                    .coerceIn(primaryLogical.minZoomRatio, 0.72f)
                LensHardwareOption(
                    key = "0.6x",
                    label = "0.6x",
                    nominalZoom = 0.6f,
                    subLensCategory = SubLensCategory.ULTRA_WIDE,
                    topology = LensSwitchTopology.LOGICAL_ZOOM_RATIO,
                    logicalCameraId = primaryLogical.cameraId,
                    physicalCameraId = null,
                    targetZoomRatio = min(desiredRatio, primaryLogical.minZoomRatio.coerceAtLeast(0.5f)),
                    focal35mm = uwFocal35,
                    rawFocalMm = uwRawFocal,
                    fNumber = uwFNumber,
                    ispLockConfig = primaryLogical.ispLockConfig,
                    preserveHalSatPipeline = true
                )
            }
            // Topology 2: Standalone Ultra-Wide CameraInfo exposed in CameraX (e.g. Camera ID "2" / "21")
            standaloneUw != null -> {
                LensHardwareOption(
                    key = "0.6x",
                    label = "0.6x",
                    nominalZoom = 0.6f,
                    subLensCategory = SubLensCategory.ULTRA_WIDE,
                    topology = LensSwitchTopology.STANDALONE_CAMERA_ID,
                    logicalCameraId = standaloneUw.cameraId,
                    physicalCameraId = null,
                    targetZoomRatio = 1.0f,
                    focal35mm = standaloneUw.focal35mm,
                    rawFocalMm = standaloneUw.rawFocalMm,
                    fNumber = standaloneUw.fNumber,
                    ispLockConfig = standaloneUw.ispLockConfig,
                    preserveHalSatPipeline = false
                )
            }
            // Topology 3: Physical Ultra-Wide sub-camera inside logical wrapper (API 28+)
            physicalUw != null && physicalUw.parentLogicalId != null -> {
                LensHardwareOption(
                    key = "0.6x",
                    label = "0.6x",
                    nominalZoom = 0.6f,
                    subLensCategory = SubLensCategory.ULTRA_WIDE,
                    topology = LensSwitchTopology.PHYSICAL_SUB_CAMERA,
                    logicalCameraId = physicalUw.parentLogicalId,
                    physicalCameraId = physicalUw.cameraId,
                    targetZoomRatio = 1.0f,
                    focal35mm = physicalUw.focal35mm,
                    rawFocalMm = physicalUw.rawFocalMm,
                    fNumber = physicalUw.fNumber,
                    ispLockConfig = physicalUw.ispLockConfig,
                    preserveHalSatPipeline = false
                )
            }
            else -> null
        }

        // 3. Main 1x Option (if logical camera uses SAT for 0.6x, keep Preview SAT-compatible so instant 0.6x<->1x zoom works!)
        val mainOption = LensHardwareOption(
            key = "1x",
            label = "1x",
            nominalZoom = 1.0f,
            subLensCategory = SubLensCategory.MAIN_WIDE,
            topology = LensSwitchTopology.LOGICAL_ZOOM_RATIO,
            logicalCameraId = primaryLogical.cameraId,
            physicalCameraId = null,
            targetZoomRatio = 1.0f.coerceIn(primaryLogical.minZoomRatio, primaryLogical.maxZoomRatio),
            focal35mm = mainFocal35,
            rawFocalMm = mainRawFocal,
            fNumber = mainFNumber,
            ispLockConfig = primaryLogical.ispLockConfig,
            preserveHalSatPipeline = usesLogicalSat
        )

        // 4. Discover Dedicated Optical Telephoto (>= 42mm equiv & distinct physical focal length) vs 2x In-Sensor Crop
        val teleCandidates = probes.filter { p ->
            p.cameraId != primaryLogical.cameraId &&
                p.focal35mm >= 42 &&
                abs(p.rawFocalMm - mainRawFocal) > 0.6f
        }
        val tele2xCandidate = teleCandidates.firstOrNull { it.focal35mm in 42..64 }
        val teleLongCandidate = teleCandidates.maxByOrNull { it.focal35mm }?.takeIf { it.focal35mm >= 65 }

        val twoXOption: LensHardwareOption = if (tele2xCandidate != null) {
            val isStandaloneTele = tele2xCandidate.isExposedInCameraX && tele2xCandidate.parentLogicalId == null
            val canUseLogicalZoom = primaryLogical.maxZoomRatio >= 2.0f && tele2xCandidate.parentLogicalId == primaryLogical.cameraId
            when {
                canUseLogicalZoom -> LensHardwareOption(
                    key = "2x",
                    label = "2x",
                    nominalZoom = 2.0f,
                    subLensCategory = SubLensCategory.OPTICAL_TELEPHOTO,
                    topology = LensSwitchTopology.LOGICAL_ZOOM_RATIO,
                    logicalCameraId = primaryLogical.cameraId,
                    physicalCameraId = null,
                    targetZoomRatio = 2.0f,
                    focal35mm = tele2xCandidate.focal35mm,
                    rawFocalMm = tele2xCandidate.rawFocalMm,
                    fNumber = tele2xCandidate.fNumber,
                    ispLockConfig = primaryLogical.ispLockConfig,
                    preserveHalSatPipeline = true
                )
                isStandaloneTele -> LensHardwareOption(
                    key = "2x",
                    label = "2x",
                    nominalZoom = 2.0f,
                    subLensCategory = SubLensCategory.OPTICAL_TELEPHOTO,
                    topology = LensSwitchTopology.STANDALONE_CAMERA_ID,
                    logicalCameraId = tele2xCandidate.cameraId,
                    physicalCameraId = null,
                    targetZoomRatio = 1.0f,
                    focal35mm = tele2xCandidate.focal35mm,
                    rawFocalMm = tele2xCandidate.rawFocalMm,
                    fNumber = tele2xCandidate.fNumber,
                    ispLockConfig = tele2xCandidate.ispLockConfig
                )
                else -> LensHardwareOption(
                    key = "2x",
                    label = "2x",
                    nominalZoom = 2.0f,
                    subLensCategory = SubLensCategory.INSENSOR_CROP_2X,
                    topology = LensSwitchTopology.LOGICAL_ZOOM_RATIO,
                    logicalCameraId = primaryLogical.cameraId,
                    physicalCameraId = null,
                    targetZoomRatio = 2.0f.coerceAtMost(primaryLogical.maxZoomRatio),
                    focal35mm = mainFocal35 * 2,
                    rawFocalMm = mainRawFocal,
                    fNumber = mainFNumber,
                    ispLockConfig = primaryLogical.ispLockConfig,
                    preserveHalSatPipeline = usesLogicalSat
                )
            }
        } else {
            // High-MP Main Sensor 2x In-Sensor Lossless Crop (e.g. 50MP IMX882 26mm -> 52mm f/1.59, radialCropScale=0.5f)
            LensHardwareOption(
                key = "2x",
                label = "2x",
                nominalZoom = 2.0f,
                subLensCategory = SubLensCategory.INSENSOR_CROP_2X,
                topology = LensSwitchTopology.LOGICAL_ZOOM_RATIO,
                logicalCameraId = primaryLogical.cameraId,
                physicalCameraId = null,
                targetZoomRatio = 2.0f.coerceAtMost(primaryLogical.maxZoomRatio),
                focal35mm = mainFocal35 * 2,
                rawFocalMm = mainRawFocal,
                fNumber = mainFNumber,
                ispLockConfig = primaryLogical.ispLockConfig,
                preserveHalSatPipeline = usesLogicalSat
            )
        }

        val longTeleOption: LensHardwareOption? = teleLongCandidate?.let { tele ->
            val mag = (tele.focal35mm.toFloat() / mainFocal35.toFloat()).roundToInt().coerceIn(3, 10)
            val label = "${mag}x"
            val isStandalone = tele.isExposedInCameraX && tele.parentLogicalId == null
            when {
                primaryLogical.maxZoomRatio >= mag.toFloat() && tele.parentLogicalId == primaryLogical.cameraId ->
                    LensHardwareOption(
                        key = label,
                        label = label,
                        nominalZoom = mag.toFloat(),
                        subLensCategory = SubLensCategory.OPTICAL_TELEPHOTO,
                        topology = LensSwitchTopology.LOGICAL_ZOOM_RATIO,
                        logicalCameraId = primaryLogical.cameraId,
                        physicalCameraId = null,
                        targetZoomRatio = mag.toFloat().coerceAtMost(primaryLogical.maxZoomRatio),
                        focal35mm = tele.focal35mm,
                        rawFocalMm = tele.rawFocalMm,
                        fNumber = tele.fNumber,
                        ispLockConfig = primaryLogical.ispLockConfig,
                        preserveHalSatPipeline = true
                    )
                isStandalone ->
                    LensHardwareOption(
                        key = label,
                        label = label,
                        nominalZoom = mag.toFloat(),
                        subLensCategory = SubLensCategory.OPTICAL_TELEPHOTO,
                        topology = LensSwitchTopology.STANDALONE_CAMERA_ID,
                        logicalCameraId = tele.cameraId,
                        physicalCameraId = null,
                        targetZoomRatio = 1.0f,
                        focal35mm = tele.focal35mm,
                        rawFocalMm = tele.rawFocalMm,
                        fNumber = tele.fNumber,
                        ispLockConfig = tele.ispLockConfig
                    )
                tele.parentLogicalId != null && tele.cameraId !in blockedPhysicalIds ->
                    LensHardwareOption(
                        key = label,
                        label = label,
                        nominalZoom = mag.toFloat(),
                        subLensCategory = SubLensCategory.OPTICAL_TELEPHOTO,
                        topology = LensSwitchTopology.PHYSICAL_SUB_CAMERA,
                        logicalCameraId = tele.parentLogicalId,
                        physicalCameraId = tele.cameraId,
                        targetZoomRatio = 1.0f,
                        focal35mm = tele.focal35mm,
                        rawFocalMm = tele.rawFocalMm,
                        fNumber = tele.fNumber,
                        ispLockConfig = tele.ispLockConfig
                    )
                else -> null
            }
        }

        val options = buildList {
            if (ultraWideOption != null) add(ultraWideOption)
            add(mainOption)
            add(twoXOption)
            if (longTeleOption != null) add(longTeleOption)
        }

        return LensRigProfile(
            lensFacing = lensFacing,
            options = options,
            hasDedicatedTelephoto = teleCandidates.isNotEmpty()
        )
    }

    /**
     * Dynamically introspects CameraManager + ProcessCameraProvider.availableCameraInfos at runtime.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun discoverRig(
        context: Context,
        provider: ProcessCameraProvider?,
        selectorLensFacing: Int,
        blockedPhysicalIds: Set<String> = emptySet(),
        overridePrimaryMinZoom: Float? = null
    ): LensRigProfile {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return buildLensRigFromProbes(selectorLensFacing, emptyList(), blockedPhysicalIds)

            val targetC2Facing = if (selectorLensFacing == CameraSelector.LENS_FACING_FRONT) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }

            val exposedZoomMap = mutableMapOf<String, Pair<Float, Float>>()
            val physicalFromCameraX = mutableMapOf<String, MutableSet<String>>()
            provider?.availableCameraInfos?.forEach { info ->
                runCatching {
                    val camId = Camera2CameraInfo.from(info).cameraId
                    val zs = info.zoomState.value
                    if (zs != null) {
                        exposedZoomMap[camId] = zs.minZoomRatio to zs.maxZoomRatio
                    } else {
                        exposedZoomMap[camId] = inspectHardwareZoomRange(cm.getCameraCharacteristics(camId))
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        Api28CameraXPhysicalHelper.collectPhysicalIds(info, camId, physicalFromCameraX)
                    }
                }
            }

            val allCandidateIds = LinkedHashSet<String>()
            allCandidateIds.addAll(cm.cameraIdList)
            allCandidateIds.addAll(exposedZoomMap.keys)

            val probes = mutableListOf<CameraSensorProbe>()
            val visitedPhysical = mutableSetOf<String>()
            var appliedPrimaryOverride = false

            for (id in allCandidateIds) {
                val chars = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: continue
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing != targetC2Facing) continue

                val isExposed = if (provider != null) id in exposedZoomMap else true
                val hwZoomRange = inspectHardwareZoomRange(chars)
                val cxZoomRange = exposedZoomMap[id]
                var effMinZoom = cxZoomRange?.first ?: hwZoomRange.first
                val effMaxZoom = cxZoomRange?.second ?: hwZoomRange.second

                if (!appliedPrimaryOverride && isExposed && overridePrimaryMinZoom != null) {
                    effMinZoom = overridePrimaryMinZoom
                    appliedPrimaryOverride = true
                }

                probes.add(
                    probeCharacteristics(
                        cameraId = id,
                        parentLogicalId = null,
                        isExposedInCameraX = isExposed,
                        minZoom = effMinZoom,
                        maxZoom = effMaxZoom,
                        chars = chars
                    )
                )

                // Probe underlying physical sub-cameras on API 28+ (e.g. hidden Ultra-Wide sensor inside logical "0")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val physIds = LinkedHashSet<String>()
                    physIds.addAll(Api28PhysicalCameraHelper.getPhysicalIds(chars))
                    physicalFromCameraX[id]?.let { physIds.addAll(it) }

                    for (physId in physIds) {
                        if (physId == id || !visitedPhysical.add("$id->$physId")) continue
                        val physChars = runCatching { cm.getCameraCharacteristics(physId) }.getOrNull() ?: continue
                        val physFacing = physChars.get(CameraCharacteristics.LENS_FACING) ?: targetC2Facing
                        if (physFacing != targetC2Facing) continue

                        probes.add(
                            probeCharacteristics(
                                cameraId = physId,
                                parentLogicalId = id,
                                isExposedInCameraX = physId in exposedZoomMap,
                                minZoom = 1.0f,
                                maxZoom = 4.0f,
                                chars = physChars
                            )
                        )
                    }
                }
            }

            buildLensRigFromProbes(selectorLensFacing, probes, blockedPhysicalIds)
        } catch (e: Exception) {
            Log.w(TAG, "Runtime camera lens discovery fallback", e)
            buildLensRigFromProbes(selectorLensFacing, emptyList(), blockedPhysicalIds)
        }
    }

    /**
     * Builds a CameraSelector targeting the exact logical/standalone camera ID (and API 28+ physical sub-camera if needed).
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun buildSelectorForOption(lensFacing: Int, option: LensHardwareOption): CameraSelector {
        val builder = CameraSelector.Builder()
            .requireLensFacing(lensFacing)

        if (option.logicalCameraId.isNotBlank()) {
            builder.addCameraFilter { cameraInfos ->
                val matched = cameraInfos.filter { info ->
                    runCatching { Camera2CameraInfo.from(info).cameraId == option.logicalCameraId }
                        .getOrDefault(false)
                }
                matched.ifEmpty { cameraInfos }
            }
        }
        return builder.build()
    }

    /**
     * Applies per-sensor safe ISP lock modes and optional API 28+ physical sub-camera routing.
     * Critically avoids forcing EDGE_MODE_OFF / NOISE_REDUCTION_MODE_MINIMAL on Preview streams or
     * HAL SAT multi-camera sessions so Qualcomm Spectra / MediaTek Imagiq SAT nodes can smoothly
     * switch between physical 1x and 0.6x sensors!
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun <T> applyCamera2Options(
        extendableBuilder: ExtendableBuilder<T>,
        option: LensHardwareOption,
        isStillCaptureStream: Boolean
    ) {
        val ext = Camera2Interop.Extender(extendableBuilder)

        // Only lock raw-like EDGE_MODE_OFF / MINIMAL_NR on dedicated still-capture streams when NOT relying
        // on logical SAT multi-camera fusion (prevents HAL SAT bypass on Snapdragon/HyperOS devices!).
        if (isStillCaptureStream && !option.preserveHalSatPipeline) {
            option.ispLockConfig.edgeMode?.let { mode ->
                ext.setCaptureRequestOption(CaptureRequest.EDGE_MODE, mode)
            }
            option.ispLockConfig.noiseReductionMode?.let { mode ->
                ext.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, mode)
            }
            option.ispLockConfig.aberrationMode?.let { mode ->
                ext.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, mode)
            }
        } else if (isStillCaptureStream && option.preserveHalSatPipeline && option.subLensCategory != SubLensCategory.ULTRA_WIDE) {
            // On 1x/2x within an SAT logical camera, keep aberration correction high quality while leaving SAT active
            option.ispLockConfig.aberrationMode?.let { mode ->
                ext.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, mode)
            }
        }

        if (option.topology == LensSwitchTopology.PHYSICAL_SUB_CAMERA &&
            !option.physicalCameraId.isNullOrBlank() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            Api28PhysicalCameraHelper.applyPhysicalCameraId(ext, option.physicalCameraId)
        }
    }

    private fun inspectHardwareZoomRange(chars: CameraCharacteristics): Pair<Float, Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = Api30ZoomRangeHelper.getZoomRatioRange(chars)
            if (range != null) return range
        }
        val maxDig = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)?.coerceAtLeast(1.0f) ?: 8.0f
        return 1.0f to maxDig
    }

    private fun probeCharacteristics(
        cameraId: String,
        parentLogicalId: String?,
        isExposedInCameraX: Boolean,
        minZoom: Float,
        maxZoom: Float,
        chars: CameraCharacteristics
    ): CameraSensorProbe {
        val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val rawFocal = focals?.firstOrNull { it > 0f } ?: 5.0f
        val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        val fNum = apertures?.firstOrNull { it > 0f } ?: 1.8f
        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sensorW = physSize?.width ?: 0f
        val sensorH = physSize?.height ?: 0f
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val pxW = activeRect?.width() ?: 4000
        val pxH = activeRect?.height() ?: 3000

        val focal35 = compute35mmEquivalentFocal(rawFocal, sensorW, sensorH)

        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        val isLegacyHal = hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        val abModes = chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: intArrayOf()

        val safeEdge = when {
            !isLegacyHal && CaptureRequest.EDGE_MODE_OFF in edgeModes -> CaptureRequest.EDGE_MODE_OFF
            CaptureRequest.EDGE_MODE_FAST in edgeModes -> CaptureRequest.EDGE_MODE_FAST
            else -> null
        }
        val safeNr = when {
            !isLegacyHal && CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in nrModes ->
                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
            CaptureRequest.NOISE_REDUCTION_MODE_FAST in nrModes ->
                CaptureRequest.NOISE_REDUCTION_MODE_FAST
            else -> null
        }
        val safeAberration = when {
            !isLegacyHal && CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY in abModes ->
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST in abModes ->
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST
            else -> null
        }

        return CameraSensorProbe(
            cameraId = cameraId,
            parentLogicalId = parentLogicalId,
            isExposedInCameraX = isExposedInCameraX,
            rawFocalMm = rawFocal,
            focal35mm = focal35,
            fNumber = fNum,
            sensorWidthMm = sensorW,
            sensorHeightMm = sensorH,
            activeArrayWidthPx = pxW,
            activeArrayHeightPx = pxH,
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom,
            ispLockConfig = SafeCamera2IspLockConfig(safeEdge, safeNr, safeAberration)
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private object Api30ZoomRangeHelper {
        fun getZoomRatioRange(chars: CameraCharacteristics): Pair<Float, Float>? {
            return try {
                val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return null
                range.lower.coerceAtLeast(0.1f) to range.upper.coerceAtLeast(1.0f)
            } catch (_: Throwable) {
                null
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private object Api28PhysicalCameraHelper {
        fun getPhysicalIds(chars: CameraCharacteristics): Set<String> {
            return try {
                chars.physicalCameraIds
            } catch (_: Throwable) {
                emptySet()
            }
        }

        @OptIn(ExperimentalCamera2Interop::class)
        fun <T> applyPhysicalCameraId(ext: Camera2Interop.Extender<T>, physicalId: String) {
            try {
                ext.setPhysicalCameraId(physicalId)
            } catch (_: Throwable) {
                // Ignored if restricted by vendor HAL
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private object Api28CameraXPhysicalHelper {
        @OptIn(ExperimentalCamera2Interop::class)
        fun collectPhysicalIds(
            info: CameraInfo,
            logicalId: String,
            outMap: MutableMap<String, MutableSet<String>>
        ) {
            try {
                val physInfos = info.physicalCameraInfos
                if (physInfos.isNotEmpty()) {
                    val bucket = outMap.getOrPut(logicalId) { LinkedHashSet() }
                    for (pInfo in physInfos) {
                        runCatching { Camera2CameraInfo.from(pInfo).cameraId }.getOrNull()?.let { pid ->
                            bucket.add(pid)
                        }
                    }
                }
            } catch (_: Throwable) {
                // Safe no-op on older implementations
            }
        }
    }
}
