package com.example.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import androidx.annotation.RequiresApi
import com.example.data.CuratedCameraProfiles
import com.example.data.GColorLabRepository
import com.example.data.PersonalTasteEntity
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.model.BandHslShift
import com.example.model.CameraAspectMode
import com.example.model.EditSliders
import com.example.model.ExifInspectionResult
import com.example.model.LightingBucket
import com.example.model.SPECTRAL_BAND_COUNT
import com.example.model.SensorTextureType
import com.example.model.SubLensCategory
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class ResolvedOpticalParams(
    val fullW: Int,
    val fullH: Int,
    val diagScale: Float,
    val rFine: Int,
    val rMed: Int,
    val rHalation: Int,
    val rNeighbor4: Int,
    val effectiveOverlapPx: Int,
    val computeTier: ComputeTier,
    val supportsWideGamutP3: Boolean,
    val preferGpu: Boolean,
    val effStrength: Float,
    val effPop: Float,
    val effSkinLock: Float,
    val effGrain: Float,
    val effHalation: Float,
    val effFalloff: Float,
    val isMono: Boolean,
    val rGain: Float,
    val gGain: Float,
    val bGain: Float,
    val hfAttenuation: Float,
    val haloOvershootSeverity: Float,
    val mfBoost: Float,
    val hdrDeFlatten: Float,
    val cos4Strength: Float,
    val radialCropScale: Float,
    val halStrength: Float,
    val skinHueCenterDeg: Float,
    val srcSkinChromaInv: Float,
    val skinBiasDeltaL: Float,
    val skinBiasDeltaChroma: Float,
    val lensChromaScale: Float,
    val antiPlasticShadowFactor: Float,
    val grainCoordStep: Float,
    val srcChromaBias12: FloatArray,
    val srcHueBias12: FloatArray,
    val tgtShd12: BandHslShift,
    val tgtMid12: BandHslShift,
    val tgtHi12: BandHslShift,
    val shadowToe: Float,
    val midtoneGamma: Float,
    val highlightShoulder: Float,
    val blackFloorLift: Float,
    val splitShadowTintA: Float,
    val splitShadowTintB: Float,
    val splitHighlightTintA: Float,
    val splitHighlightTintB: Float,
    val textureType: SensorTextureType
)

/**
 * G-ColorLab Universal 6-Stage Linear Floating-Point & Oklab Optical Physics Engine (API 24-36):
 * 1. Source Smartphone Sensor + Cross-Vendor Sub-Lens + Lighting + Skin-ISP Neutralizer
 * 2. Resolution-Invariant Spatial Frequency Pyramid MTF (Halo-Selective De-Sharpening + 3D Optical Pop)
 * 3. Pre-Curve Linear Cos⁴ Lens Falloff (Crop-Aware) & Dual-Path Specular Halation (Ultra HDR Gainmap + Contrast Gate)
 * 4. Perceptual Oklab Transfer + 12-Band Cosine Spectral Cross-Talk (Unity Partition)
 * 5. 3D Oklab Skin Ellipsoid Gate + Signature Taste + Soft-Knee Film-Shoulder Roll-Off
 * 6. Resolution-Invariant Spatially Correlated Micro-Texture (Micro-Variance Deficit Calibrated) + P3/Dither
 */
object SixStageOpticalEngine {

    const val CPU_MAX_TILE_SIDE_PX = 512
    const val MIN_HALO_TILE_OVERLAP_PX = 64

    data class TileWindowSpec(
        val coreX0: Int,
        val coreY0: Int,
        val coreW: Int,
        val coreH: Int,
        val padX0: Int,
        val padY0: Int,
        val tileW: Int,
        val tileH: Int
    ) {
        val cropOffsetX: Int get() = coreX0 - padX0
        val cropOffsetY: Int get() = coreY0 - padY0
    }

    /**
     * Pure JVM-testable tile window planner enforcing:
     * - Strictly `<= maxTileSide` (`512px` default on CPU) on every padded tile (`tileW <= maxTileSide`, `tileH <= maxTileSide`),
     * - Minimum `64px` spatial overlap padding (`MIN_HALO_TILE_OVERLAP_PX`) clamped safely to `[0..fullW, 0..fullH]`,
     * - Exact `cropOffsetX = coreX0 - padX0` and `cropOffsetY = coreY0 - padY0` core-box reconstruction with zero shift.
     */
    fun computeTileSpecs(
        fullW: Int,
        fullH: Int,
        maxTileSide: Int = CPU_MAX_TILE_SIDE_PX,
        overlapPx: Int = MIN_HALO_TILE_OVERLAP_PX
    ): List<TileWindowSpec> {
        val safeW = fullW.coerceAtLeast(1)
        val safeH = fullH.coerceAtLeast(1)
        val safeMaxSide = maxTileSide.coerceAtLeast(256)
        val safeOverlap = max(MIN_HALO_TILE_OVERLAP_PX, overlapPx).coerceAtMost(160)
        val coreStep = max(160, safeMaxSide - 2 * safeOverlap)

        val specs = mutableListOf<TileWindowSpec>()
        var cy = 0
        while (cy < safeH) {
            val cy1 = min(safeH, cy + coreStep)
            val py0 = max(0, cy - safeOverlap)
            val py1 = min(safeH, cy1 + safeOverlap)
            var cx = 0
            while (cx < safeW) {
                val cx1 = min(safeW, cx + coreStep)
                val px0 = max(0, cx - safeOverlap)
                val px1 = min(safeW, cx1 + safeOverlap)
                specs.add(
                    TileWindowSpec(
                        coreX0 = cx,
                        coreY0 = cy,
                        coreW = cx1 - cx,
                        coreH = cy1 - cy,
                        padX0 = px0,
                        padY0 = py0,
                        tileW = px1 - px0,
                        tileH = py1 - py0
                    )
                )
                cx = cx1
            }
            cy = cy1
        }
        return specs
    }

    private val cpuTilePool by lazy {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        Executors.newFixedThreadPool(threads)
    }

    fun processBitmap(
        input: Bitmap,
        sourceDna: SourceSensorDnaEntity,
        targetDna: TargetCameraDnaEntity,
        sliders: EditSliders,
        exifInfo: ExifInspectionResult? = null,
        personalTaste: PersonalTasteEntity? = null,
        aspectCrop: CameraAspectMode? = null,
        includeExhibitionFrame: Boolean = sliders.opticalFrameStamp,
        capabilities: DeviceCapabilities? = null,
        preferGpu: Boolean = true
    ): Bitmap {
        val cropped = if (aspectCrop != null) cropToAspect(input, aspectCrop) else input
        val w = cropped.width
        val h = cropped.height

        val taste = if (sliders.applySignatureTaste && personalTaste != null) personalTaste else null
        val effStrength = (sliders.intensity + (taste?.preferredIntensityDelta ?: 0f)).coerceIn(0f, 1.35f)
        if (effStrength <= 0.01f && !includeExhibitionFrame) {
            val copy = cropped.copy(Bitmap.Config.ARGB_8888, false)
            if (cropped !== input) cropped.recycle()
            return copy
        }

        val resolvedParams = resolveOpticalParams(
            width = w,
            height = h,
            sourceDna = sourceDna,
            targetDna = targetDna,
            sliders = sliders,
            exifInfo = exifInfo,
            taste = taste,
            capabilities = capabilities,
            preferGpu = preferGpu
        )

        // Attempt GPU Tiled ES 3.0 Offscreen Pipeline first, seamlessly falling back to Tiled Multi-Thread CPU
        val graded = GpuTiledOpticalRenderer.renderTiledOrNull(cropped, resolvedParams)
            ?: processBitmapCpuTiled(cropped, resolvedParams)

        // Preserve Ultra HDR Gainmap metadata on Android 14+ when not stamped with white border
        if (!includeExhibitionFrame) {
            UltraHdrGainmapHelper.preserveGainmapOnTransform(cropped, graded, android.graphics.Matrix())
        }
        if (cropped !== input) cropped.recycle()

        return if (includeExhibitionFrame) {
            renderExhibitionOpticalFrame(graded, targetDna, exifInfo, resolvedParams.supportsWideGamutP3)
        } else {
            graded
        }
    }

    fun resolveOpticalParams(
        width: Int,
        height: Int,
        sourceDna: SourceSensorDnaEntity,
        targetDna: TargetCameraDnaEntity,
        sliders: EditSliders,
        exifInfo: ExifInspectionResult?,
        taste: PersonalTasteEntity?,
        capabilities: DeviceCapabilities?,
        preferGpu: Boolean
    ): ResolvedOpticalParams {
        val effSource = GColorLabRepository.applySmallSampleConfidenceRamp(sourceDna)

        val effStrength = (sliders.intensity + (taste?.preferredIntensityDelta ?: 0f)).coerceIn(0f, 1.35f)
        val effPop = (sliders.opticalPopDeDigitalize + (taste?.preferredPopDelta ?: 0f)).coerceIn(0f, 1f)
        val effSkinLock = (if (taste != null) (sliders.skinToneLock * 0.6f + taste.preferredSkinLock * 0.4f) else sliders.skinToneLock)
            .coerceIn(0f, 1f)
        val effGrain = (sliders.microTextureGrain + (taste?.preferredGrainDelta ?: 0f)).coerceIn(0f, 1f)
        val effHalation = (sliders.emulsionHalation + (taste?.preferredHalationDelta ?: 0f)).coerceIn(0f, 1f)
        val effWarmth = (sliders.warmthBias + (taste?.preferredWarmthDelta ?: 0f)).coerceIn(-0.5f, 0.5f)
        val effFalloff = (sliders.lensFalloff + (taste?.preferredFalloffDelta ?: 0f)).coerceIn(0f, 0.90f)
        val isMono = targetDna.isMonochrome || sliders.isMonochromeOverride

        val subLens = exifInfo?.subLens ?: SubLensCategory.MAIN_WIDE
        val lightBucket = exifInfo?.detectedLighting ?: LightingBucket.DAYLIGHT

        var lensWbTemp = 0f
        var lensWbTint = 0f
        var lensChromaScale = 1f
        try {
            val lensRoot = JSONObject(effSource.lensOffsetsJson)
            val lo = lensRoot.optJSONObject(subLens.name)
                ?: (if (subLens == SubLensCategory.OPTICAL_TELEPHOTO || subLens == SubLensCategory.INSENSOR_CROP_2X) {
                    lensRoot.optJSONObject("TELEPHOTO")
                } else null)
            if (lo != null) {
                lensWbTemp = GColorLabRepository.clampVaultFloat(lo.optDouble("wbTemp", 0.0), 0f, -0.25f, 0.25f)
                lensWbTint = GColorLabRepository.clampVaultFloat(lo.optDouble("wbTint", 0.0), 0f, -0.25f, 0.25f)
                lensChromaScale = GColorLabRepository.clampVaultFloat(lo.optDouble("chromaScale", 1.0), 1f, 0.75f, 1.35f)
            }
        } catch (_: Exception) {}

        var lightWbAdj = 0f
        var lightShdAdj = 0f
        try {
            JSONObject(effSource.lightingBucketsJson).optJSONObject(lightBucket.name)?.let { lb ->
                lightWbAdj = GColorLabRepository.clampVaultFloat(lb.optDouble("wbAdjust", 0.0), 0f, -0.25f, 0.25f)
                lightShdAdj = GColorLabRepository.clampVaultFloat(lb.optDouble("shadowComp", 0.0), 0f, -0.25f, 0.25f)
            }
        } catch (_: Exception) {}

        val srcChromaBias12 = GColorLabRepository.parseSpectralCsv12(effSource.chromaBiasCsv, 1.0f)
        val srcHueBias12 = GColorLabRepository.parseSpectralCsv12(effSource.hueBiasCsv, 0.0f)

        val tgtShadowHsl12 = CuratedCameraProfiles.decodeBandHsl(targetDna.shadowHslJson).normalized12()
        val tgtMidHsl12 = CuratedCameraProfiles.decodeBandHsl(targetDna.midtoneHslJson).normalized12()
        val tgtHighHsl12 = CuratedCameraProfiles.decodeBandHsl(targetDna.highlightHslJson).normalized12()
        val textureType = runCatching { SensorTextureType.valueOf(targetDna.microTextureType) }
            .getOrDefault(SensorTextureType.LEICA_FINE_CMOS)

        val totalWbTempNeutralize = -(effSource.wbTempBias + lensWbTemp + lightWbAdj * 0.5f) * min(1f, effStrength)
        val totalWbTintNeutralize = -(effSource.wbTintBias + lensWbTint) * min(1f, effStrength)
        val userWarmthShift = effWarmth * 0.14f

        val rGain = (1f + (totalWbTempNeutralize + userWarmthShift) * 0.55f + totalWbTintNeutralize * 0.25f).coerceIn(0.65f, 1.45f)
        val gGain = (1f - totalWbTintNeutralize * 0.45f).coerceIn(0.70f, 1.35f)
        val bGain = (1f - (totalWbTempNeutralize + userWarmthShift) * 0.65f + totalWbTintNeutralize * 0.20f).coerceIn(0.65f, 1.45f)

        // Resolution-Invariant Spatial Scaling anchored at 4000px diagonal
        val diagScale = DeviceCapabilityResolver.computeDiagonalScale(width, height)
        val rFine = DeviceCapabilityResolver.scaleSpatialRadius(2.0f, width, height, minPx = 1, maxPx = 6)
        val rMed = DeviceCapabilityResolver.scaleSpatialRadius(22.0f, width, height, minPx = 3, maxPx = 64)
        val rHalation = DeviceCapabilityResolver.scaleSpatialRadius(28.0f, width, height, minPx = 4, maxPx = 72)
        val rNeighbor4 = DeviceCapabilityResolver.scaleSpatialRadius(4.0f, width, height, minPx = 2, maxPx = 12)

        val tier = capabilities?.computeTier ?: ComputeTier.BALANCED_MID
        val requiredConvMargin = max(rMed + rFine + 2, rHalation + 2)
        val effectiveOverlap = max(MIN_HALO_TILE_OVERLAP_PX, max(tier.tileOverlapPx, requiredConvMargin)).coerceAtMost(160)

        // Low-MP Ultra-Wide safeguard: prevent over-softening 8MP-10MP ultra-wide sensors
        // and moderate synthetic Cos⁴ vignette since rectilinear 14-18mm lenses carry natural edge falloff
        val sourceMp = exifInfo?.estimatedMegapixels ?: ((width.toLong() * height.toLong()) / 1_000_000f)
        val uwAttenuationScale = if (subLens == SubLensCategory.ULTRA_WIDE && sourceMp <= 10.2f) 0.45f else 1.0f
        val uwVignetteScale = if (subLens == SubLensCategory.ULTRA_WIDE) 0.78f else 1.0f

        val hfAttenuation = (effSource.digitalOversharpenIndex * targetDna.hfEdgeSoftening * effPop *
            min(1f, effStrength) * uwAttenuationScale).coerceIn(0f, 0.85f)
        val mfBoost = (targetDna.midFreqPopBoost * effPop * 0.62f * effStrength).coerceIn(0f, 0.85f)
        val hdrDeFlatten = ((effSource.hdrShadowLiftBias + lightShdAdj * 0.3f) * 0.55f * min(1f, effStrength)).coerceIn(0f, 0.28f)

        val cos4Strength = (effFalloff * 0.72f * uwVignetteScale * min(1.1f, effStrength)).coerceIn(0f, 0.75f)
        val halStrength = (effHalation * 0.58f * min(1.1f, effStrength)).coerceIn(0f, 0.65f)
        val antiPlasticFactor = (effSource.denoisingPlasticityIndex * 0.28f + effSource.microVarianceDeficit * 0.36f)
            .coerceIn(0f, 0.65f)

        return ResolvedOpticalParams(
            fullW = width,
            fullH = height,
            diagScale = diagScale,
            rFine = rFine,
            rMed = rMed,
            rHalation = rHalation,
            rNeighbor4 = rNeighbor4,
            effectiveOverlapPx = effectiveOverlap,
            computeTier = tier,
            supportsWideGamutP3 = capabilities?.supportsWideColorGamutP3 == true,
            preferGpu = preferGpu && (capabilities?.supportsGles30 != false),
            effStrength = effStrength,
            effPop = effPop,
            effSkinLock = effSkinLock,
            effGrain = effGrain,
            effHalation = effHalation,
            effFalloff = effFalloff,
            isMono = isMono,
            rGain = rGain,
            gGain = gGain,
            bGain = bGain,
            hfAttenuation = hfAttenuation,
            haloOvershootSeverity = effSource.haloOvershootIndex.coerceIn(0f, 1f),
            mfBoost = mfBoost,
            hdrDeFlatten = hdrDeFlatten,
            cos4Strength = cos4Strength,
            radialCropScale = subLens.radialVignetteCropScale,
            halStrength = halStrength,
            skinHueCenterDeg = OklabAndStatsAnalyzer.resolveSkinHueCenter(effSource.skinHueCenterDeg),
            srcSkinChromaInv = 1f / effSource.skinChromaScale.coerceIn(0.80f, 1.25f),
            skinBiasDeltaL = effSource.skinBiasDeltaL.coerceIn(-0.12f, 0.12f),
            skinBiasDeltaChroma = effSource.skinBiasDeltaChroma.coerceIn(-0.05f, 0.05f),
            lensChromaScale = lensChromaScale,
            antiPlasticShadowFactor = antiPlasticFactor,
            grainCoordStep = (1f / diagScale).coerceIn(0.28f, 3.5f),
            srcChromaBias12 = srcChromaBias12,
            srcHueBias12 = srcHueBias12,
            tgtShd12 = tgtShadowHsl12,
            tgtMid12 = tgtMidHsl12,
            tgtHi12 = tgtHighHsl12,
            shadowToe = targetDna.shadowToe,
            midtoneGamma = targetDna.midtoneGamma,
            highlightShoulder = targetDna.highlightShoulder,
            blackFloorLift = targetDna.blackFloorLift,
            splitShadowTintA = targetDna.splitShadowTintA,
            splitShadowTintB = targetDna.splitShadowTintB,
            splitHighlightTintA = targetDna.splitHighlightTintA,
            splitHighlightTintB = targetDna.splitHighlightTintB,
            textureType = textureType
        )
    }

    /**
     * Overlap-Tiled Multi-Threaded CPU Pipeline with 100% mathematical parity to GpuTiledOpticalRenderer.
     * Bounds memory footprint strictly per tile so 50MP images never allocate full-frame float arrays.
     */
    fun processBitmapCpuTiled(
        input: Bitmap,
        params: ResolvedOpticalParams
    ): Bitmap {
        val fullW = params.fullW
        val fullH = params.fullH
        val overlap = params.effectiveOverlapPx

        val outBitmap = createCompatibleOutputBitmap(
            width = fullW,
            height = fullH,
            preferDisplayP3 = params.supportsWideGamutP3
        )
        val hasUltraHdr = UltraHdrGainmapHelper.hasUltraHdrGainmap(input)
        val specs = computeTileSpecs(
            fullW = fullW,
            fullH = fullH,
            maxTileSide = CPU_MAX_TILE_SIDE_PX,
            overlapPx = overlap
        )

        if (specs.size == 1) {
            if (Thread.currentThread().isInterrupted) {
                if (!outBitmap.isRecycled) outBitmap.recycle()
                throw kotlinx.coroutines.CancellationException("Optical single-tile CPU render cancelled")
            }
            val s = specs[0]
            val coreOut = processSingleCpuTile(input, params, hasUltraHdr, s.coreX0, s.coreY0, s.coreW, s.coreH, s.padX0, s.padY0, s.tileW, s.tileH)
            outBitmap.setPixels(coreOut, 0, s.coreW, s.coreX0, s.coreY0, s.coreW, s.coreH)
            return outBitmap
        }

        // Process tiles in bounded batches of 4 to cap peak heap usage while saturating CPU cores
        try {
            specs.chunked(4).forEach { batch ->
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("Optical CPU tile batch interrupted")
                }
                val tasks = batch.map { s ->
                    Callable {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException("Optical CPU tile worker interrupted")
                        }
                        s to processSingleCpuTile(
                            input = input,
                            p = params,
                            hasUltraHdr = hasUltraHdr,
                            coreX0 = s.coreX0,
                            coreY0 = s.coreY0,
                            coreW = s.coreW,
                            coreH = s.coreH,
                            padX0 = s.padX0,
                            padY0 = s.padY0,
                            tileW = s.tileW,
                            tileH = s.tileH
                        )
                    }
                }
                val results = cpuTilePool.invokeAll(tasks)
                for (future in results) {
                    val (s, corePixels) = future.get()
                    outBitmap.setPixels(corePixels, 0, s.coreW, s.coreX0, s.coreY0, s.coreW, s.coreH)
                }
            }
        } catch (ie: InterruptedException) {
            if (!outBitmap.isRecycled) outBitmap.recycle()
            Thread.currentThread().interrupt()
            throw kotlinx.coroutines.CancellationException("Optical CPU tiled render cancelled", ie)
        }

        return outBitmap
    }

    private fun processSingleCpuTile(
        input: Bitmap,
        p: ResolvedOpticalParams,
        hasUltraHdr: Boolean,
        coreX0: Int,
        coreY0: Int,
        coreW: Int,
        coreH: Int,
        padX0: Int,
        padY0: Int,
        tileW: Int,
        tileH: Int
    ): IntArray {
        val n = tileW * tileH
        val pixels = IntArray(n)
        synchronized(input) {
            input.getPixels(pixels, 0, tileW, padX0, padY0, tileW, tileH)
        }

        var gainmapMask: FloatArray? = null
        if (hasUltraHdr && p.effHalation > 0.02f) {
            val srgbLut = OklabAndStatsAnalyzer.SRGB_TO_LINEAR
            val baseLumTmp = FloatArray(n)
            for (i in 0 until n) {
                val px = pixels[i]
                val r = srgbLut[(px shr 16) and 0xFF] * p.rGain
                val g = srgbLut[(px shr 8) and 0xFF] * p.gGain
                val b = srgbLut[px and 0xFF] * p.bGain
                baseLumTmp[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
            }
            val candidateMask = FloatArray(n)
            val ok = synchronized(input) {
                UltraHdrGainmapHelper.extractTileGainmapHalationMask(
                    fullBitmap = input,
                    baseLumTile = baseLumTmp,
                    padX0 = padX0,
                    padY0 = padY0,
                    tileW = tileW,
                    tileH = tileH,
                    outMask = candidateMask
                )
            }
            if (ok) {
                gainmapMask = candidateMask
            }
        }

        return processArgbPixelsCpu(
            pixels = pixels,
            tileW = tileW,
            tileH = tileH,
            p = p,
            coreX0 = coreX0,
            coreY0 = coreY0,
            coreW = coreW,
            coreH = coreH,
            padX0 = padX0,
            padY0 = padY0,
            externalHalationMask = gainmapMask
        )
    }

    /**
     * Pure deterministic 6-Stage CPU tile kernel operating directly on ARGB_8888 pixels.
     * Shared by the multi-threaded tiled Bitmap pipeline and headless JVM unit tests.
     */
    fun processArgbPixelsCpu(
        pixels: IntArray,
        tileW: Int,
        tileH: Int,
        p: ResolvedOpticalParams,
        coreX0: Int = 0,
        coreY0: Int = 0,
        coreW: Int = tileW,
        coreH: Int = tileH,
        padX0: Int = 0,
        padY0: Int = 0,
        externalHalationMask: FloatArray? = null
    ): IntArray {
        val n = tileW * tileH
        val linR = FloatArray(n)
        val linG = FloatArray(n)
        val linB = FloatArray(n)
        val baseLum = FloatArray(n)
        val srgbLut = OklabAndStatsAnalyzer.SRGB_TO_LINEAR

        for (i in 0 until n) {
            val px = pixels[i]
            val r = srgbLut[(px shr 16) and 0xFF] * p.rGain
            val g = srgbLut[(px shr 8) and 0xFF] * p.gGain
            val b = srgbLut[px and 0xFF] * p.bGain
            linR[i] = r
            linG[i] = g
            linB[i] = b
            baseLum[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
        }

        val lumFine = FloatArray(n)
        val lumMed = FloatArray(n)
        val tempBuf = FloatArray(n)
        boxBlurSeparable(baseLum, lumFine, tempBuf, tileW, tileH, p.rFine)
        boxBlurSeparable(lumFine, lumMed, tempBuf, tileW, tileH, p.rMed)

        val halSpread = FloatArray(n)
        if (p.effHalation > 0.02f) {
            val halMask = externalHalationMask ?: FloatArray(n) { i ->
                UltraHdrGainmapHelper.computeSdrLocalContrastHalation(baseLum[i], lumMed[i])
            }
            boxBlurSeparable(halMask, halSpread, tempBuf, tileW, tileH, p.rHalation)
        }

        val oklab = FloatArray(3)
        val outRgb = FloatArray(3)
        val bandW = FloatArray(SPECTRAL_BAND_COUNT)

        val halfFullW = p.fullW * 0.5f
        val halfFullH = p.fullH * 0.5f
        val invMaxRad2 = 1f / (halfFullW * halfFullW + halfFullH * halfFullH).coerceAtLeast(1f)
        val cropScaleSq = p.radialCropScale * p.radialCropScale
        val strengthClamped = min(1f, p.effStrength)
        val r4 = p.rNeighbor4

        val cropOffsetX = coreX0 - padX0
        val cropOffsetY = coreY0 - padY0
        val coreOut = IntArray(coreW * coreH)

        for (cy in 0 until coreH) {
            if ((cy and 63) == 0 && Thread.currentThread().isInterrupted) {
                throw kotlinx.coroutines.CancellationException("Optical CPU kernel cancelled at row $cy")
            }
            val ty = cropOffsetY + cy
            val globalY = coreY0 + cy
            val dy = globalY - halfFullH
            val dy2 = dy * dy
            val rowOff = ty * tileW
            val outRowOff = cy * coreW

            val yUp4 = max(0, ty - r4) * tileW
            val yDn4 = min(tileH - 1, ty + r4) * tileW

            for (cx in 0 until coreW) {
                val tx = cropOffsetX + cx
                val globalX = coreX0 + cx
                val idx = rowOff + tx

                val dx = globalX - halfFullW
                val r2Norm = (dx * dx + dy2) * invMaxRad2
                val effR2 = r2Norm * cropScaleSq

                // 8-point radius-rNeighbor4 envelope for Halo-Selective De-Sharpening
                val xLt4 = max(0, tx - r4)
                val xRt4 = min(tileW - 1, tx + r4)
                val p0 = baseLum[rowOff + xLt4]
                val p1 = baseLum[rowOff + xRt4]
                val p2 = baseLum[yUp4 + tx]
                val p3 = baseLum[yDn4 + tx]
                val p4 = baseLum[yUp4 + xLt4]
                val p5 = baseLum[yUp4 + xRt4]
                val p6 = baseLum[yDn4 + xLt4]
                val p7 = baseLum[yDn4 + xRt4]
                val min4 = min(min(min(p0, p1), min(p2, p3)), min(min(p4, p5), min(p6, p7)))
                val max4 = max(max(max(p0, p1), max(p2, p3)), max(max(p4, p5), max(p6, p7)))

                val origY = baseLum[idx].coerceAtLeast(1e-5f)
                val deHaloFineY = OklabAndStatsAnalyzer.applyHaloSelectiveDeSharpen(
                    origY = origY,
                    fineBlurY = lumFine[idx],
                    minNeighbor4 = min4,
                    maxNeighbor4 = max4,
                    hfAttenuation = p.hfAttenuation,
                    haloOvershootSeverity = p.haloOvershootSeverity
                )
                val deHaloDetail = deHaloFineY - lumFine[idx]
                val midDetail = lumFine[idx] - lumMed[idx]
                val cornerMtfSoft = (1f - effR2 * 0.35f).coerceIn(0.6f, 1f)
                val mtfTargetY = (lumMed[idx] +
                    midDetail * (1f + p.mfBoost * cornerMtfSoft) +
                    deHaloDetail * cornerMtfSoft).coerceAtLeast(0f)
                val mtfRatio = (mtfTargetY / origY).coerceIn(0.45f, 1.85f)

                // Stage 3: Pre-Curve Linear Cos⁴ Optical Falloff & Specular Red-Layer Halation
                val denom = 1f + p.cos4Strength * effR2 * 0.65f
                val cos4Factor = 1f / (denom * denom)
                val halGlow = halSpread[idx] * p.halStrength

                val rPre = (linR[idx] * mtfRatio * cos4Factor + halGlow * 0.52f).coerceAtLeast(0f)
                val gPre = (linG[idx] * mtfRatio * cos4Factor + halGlow * 0.14f).coerceAtLeast(0f)
                val bPre = (linB[idx] * mtfRatio * cos4Factor + halGlow * 0.03f).coerceAtLeast(0f)

                // Stage 4 & Stage 5: Oklab + 3D Skin Ellipsoid Gate + 12-Band Spectral Cross-Talk
                OklabAndStatsAnalyzer.linearRgbToOklab(rPre, gPre, bPre, oklab)
                var okL = oklab[0]
                var okA = oklab[1]
                var okB = oklab[2]

                var chroma = sqrt(okA * okA + okB * okB)
                var hueDeg = if (chroma > 1e-5f) OklabAndStatsAnalyzer.hueDegrees(okA, okB) else 0f

                val rawSkinEllipsoid = OklabAndStatsAnalyzer.computeSkinEllipsoidWeight(
                    okL = okL,
                    chroma = chroma,
                    hueDeg = hueDeg,
                    skinHueCenterDeg = p.skinHueCenterDeg
                )
                val skinWeight = (rawSkinEllipsoid * p.effSkinLock).coerceIn(0f, 0.96f)

                // Neutralize smartphone ISP beauty-mode skin brightening & chroma skew
                okL = (okL - p.skinBiasDeltaL * skinWeight * strengthClamped).coerceIn(0f, 1f)
                chroma = (chroma - p.skinBiasDeltaChroma * skinWeight * strengthClamped).coerceAtLeast(0f)

                OklabAndStatsAnalyzer.computeBandWeights12(hueDeg, bandW)

                var srcSatDiv = 0f
                var srcHueCorr = 0f
                for (b in 0 until SPECTRAL_BAND_COUNT) {
                    srcSatDiv += bandW[b] * p.srcChromaBias12[b]
                    srcHueCorr -= bandW[b] * p.srcHueBias12[b]
                }
                if (srcSatDiv > 0.1f) {
                    val invIspChroma = (1f / (srcSatDiv * p.lensChromaScale)).coerceIn(0.68f, 1.25f)
                    chroma *= (1f + (invIspChroma - 1f) * strengthClamped)
                }
                hueDeg += srcHueCorr * strengthClamped

                val wShadow = (1f - (okL / 0.52f).coerceIn(0f, 1f)).pow(1.4f)
                val wHighlight = ((okL - 0.48f) / 0.52f).coerceIn(0f, 1f).pow(1.4f)
                val wMid = (1f - wShadow - wHighlight).coerceAtLeast(0f)
                val wNorm = 1f / (wShadow + wMid + wHighlight).coerceAtLeast(1e-4f)
                val zs = wShadow * wNorm
                val zm = wMid * wNorm
                val zh = wHighlight * wNorm

                var tgtHueDelta = 0f
                var tgtSatMult = 0f
                var tgtLumOff = 0f
                for (b in 0 until SPECTRAL_BAND_COUNT) {
                    val bw = bandW[b]
                    if (bw > 0.001f) {
                        val hShift = zs * p.tgtShd12.hueDeg[b] + zm * p.tgtMid12.hueDeg[b] + zh * p.tgtHi12.hueDeg[b]
                        val sMult = zs * p.tgtShd12.satScale[b] + zm * p.tgtMid12.satScale[b] + zh * p.tgtHi12.satScale[b]
                        val lOff = zs * p.tgtShd12.lumOffset[b] + zm * p.tgtMid12.lumOffset[b] + zh * p.tgtHi12.lumOffset[b]
                        tgtHueDelta += bw * hShift
                        tgtSatMult += bw * sMult
                        tgtLumOff += bw * lOff
                    }
                }

                val skinGuardDampen = 1f - skinWeight * 0.72f
                val finalHueDeg = hueDeg + tgtHueDelta * p.effStrength * skinGuardDampen
                val rawTargetSat = if (tgtSatMult > 0.05f) tgtSatMult else 1f
                val blendedSat = 1f + (rawTargetSat - 1f) * p.effStrength * (1f - skinWeight * 0.55f)
                val skinHealthyScale = 1f + (p.srcSkinChromaInv - 1f) * skinWeight * 0.5f
                chroma = (chroma * blendedSat * skinHealthyScale).coerceIn(0f, 0.34f)

                var lNorm = okL.coerceIn(0f, 1f)
                lNorm = (lNorm - p.hdrDeFlatten * (1f - lNorm) * lNorm * 1.8f).coerceIn(0f, 1f)
                val chromaPresence = (chroma / 0.14f).coerceIn(0f, 1.2f)
                val skinLumDampen = if (p.isMono) 1f else (1f - skinWeight * 0.45f)
                lNorm = (lNorm + tgtLumOff * chromaPresence * p.effStrength * skinLumDampen).coerceIn(0f, 1f)

                val effToe = p.shadowToe * p.effStrength
                if (effToe > 0.001f && lNorm < 0.55f) {
                    val t = lNorm / 0.55f
                    lNorm = t.pow(1f + effToe * 0.85f) * 0.55f
                }
                val effGamma = 1f + (p.midtoneGamma - 1f) * p.effStrength
                lNorm = lNorm.pow(effGamma)

                val shoulderKnee = 0.68f
                if (lNorm > shoulderKnee) {
                    val excess = (lNorm - shoulderKnee) / (1f - shoulderKnee)
                    val comp = p.highlightShoulder * strengthClamped
                    val rolled = excess / (1f + comp * excess * 0.95f) * (1f + comp * 0.88f)
                    lNorm = shoulderKnee + rolled.coerceAtMost(1f) * (1f - shoulderKnee)
                }

                val floorLift = p.blackFloorLift * strengthClamped
                okL = (floorLift + lNorm * (1f - floorLift)).coerceIn(0f, 1f)

                val splitA = (zs * p.splitShadowTintA + zh * p.splitHighlightTintA) * p.effStrength
                val splitB = (zs * p.splitShadowTintB + zh * p.splitHighlightTintB) * p.effStrength
                if (p.isMono) {
                    okA = splitA
                    okB = splitB
                } else {
                    val rad = OklabAndStatsAnalyzer.degToRad(finalHueDeg)
                    okA = chroma * cos(rad) + splitA * (1f - skinWeight * 0.65f)
                    okB = chroma * sin(rad) + splitB * (1f - skinWeight * 0.65f)
                }

                // Stage 6: Resolution-Invariant Spatially Correlated Micro-Texture + Micro-Variance Deficit Boost
                if (p.effGrain > 0.02f) {
                    val lumEnvelope = when (p.textureType) {
                        SensorTextureType.KODAK_PORTRA_TGRAIN -> {
                            // Tabular T-Grain: gentle on highlights & skin transitions, velvety across midtones
                            (3.6f * okL * (1f - okL)).coerceIn(0.06f, 0.88f) * (1f - skinWeight * 0.28f)
                        }
                        SensorTextureType.KODAK_GOLD_HALIDE -> {
                            // 200 ASA consumer negative: slightly richer organic silver-halide texture in shadows & midtones
                            ((4.1f * okL * (1f - okL)).coerceIn(0.10f, 1f) * (1f + zs * 0.18f)).coerceAtMost(1.08f)
                        }
                        else -> (4f * okL * (1f - okL)).coerceIn(0.08f, 1f)
                    }
                    val antiPlasticBoost = 1f + p.antiPlasticShadowFactor * (zs + zm * 0.5f)
                    val gVal = evaluateResolutionInvariantGrain(globalX, globalY, p.grainCoordStep, p.textureType)
                    okL = (okL + gVal * p.effGrain * 0.082f * lumEnvelope * antiPlasticBoost).coerceIn(0f, 1f)
                }

                OklabAndStatsAnalyzer.oklabToLinearRgb(okL, okA, okB, outRgb)
                val dither = (((globalX * 13 + globalY * 37) and 7) - 3.5f) / 2048f
                val r8 = OklabAndStatsAnalyzer.linearToSrgb8(outRgb[0] + dither)
                val g8 = OklabAndStatsAnalyzer.linearToSrgb8(outRgb[1] + dither)
                val b8 = OklabAndStatsAnalyzer.linearToSrgb8(outRgb[2] + dither)

                coreOut[outRowOff + cx] = (0xFF shl 24) or (r8 shl 16) or (g8 shl 8) or b8
            }
        }

        return coreOut
    }

    internal fun createCompatibleOutputBitmap(width: Int, height: Int, preferDisplayP3: Boolean): Bitmap {
        if (preferDisplayP3 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return Api26BitmapColorSpaceHelper.createDisplayP3Bitmap(width, height)
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    private fun hashGaussianCoord(ix: Int, iy: Int): Float {
        var h = (ix * 374761393L) xor (iy * 668265263L) xor 0x6C010B2BL
        h = (h xor (h ushr 13)) * 1274126177L
        val u1 = ((h ushr 16).toInt() and 0xFFFF) / 32768f - 1f
        h = (h xor (h ushr 15)) * 2246822519L
        val u2 = ((h ushr 16).toInt() and 0xFFFF) / 32768f - 1f
        return 0.5f * (u1 + u2)
    }

    /**
     * Evaluates continuous, tile-seamless, resolution-invariant correlated sensor/emulsion grain at (globalX, globalY).
     */
    internal fun evaluateResolutionInvariantGrain(
        globalX: Int,
        globalY: Int,
        grainCoordStep: Float,
        type: SensorTextureType
    ): Float {
        val sx = globalX * grainCoordStep
        val sy = globalY * grainCoordStep
        val ix = floor(sx).toInt()
        val iy = floor(sy).toInt()
        val fx = sx - ix
        val fy = sy - iy
        val ux = fx * fx * (3f - 2f * fx)
        val uy = fy * fy * (3f - 2f * fy)

        val n00 = hashGaussianCoord(ix, iy)
        val n10 = hashGaussianCoord(ix + 1, iy)
        val n01 = hashGaussianCoord(ix, iy + 1)
        val n11 = hashGaussianCoord(ix + 1, iy + 1)
        val smoothClump = (n00 * (1f - ux) + n10 * ux) * (1f - uy) +
            (n01 * (1f - ux) + n11 * ux) * uy
        val crisp = hashGaussianCoord(floor(sx * 1.75f).toInt(), floor(sy * 1.75f).toInt())

        return when (type) {
            SensorTextureType.LEICA_FINE_CMOS -> crisp * 0.68f + smoothClump * 0.42f
            SensorTextureType.FUJI_XTRANS_6X6 -> {
                val gx = ((ix % 6) + 6) % 6
                val gy = ((iy % 6) + 6) % 6
                val py = (gy * 5 + 3) % 6
                val px6 = (gx * 7 + py) % 6
                val aperiodicWeight = if ((px6 + py) % 2 == 0) 1.15f else 0.88f
                (smoothClump * 0.78f + crisp * 0.36f) * aperiodicWeight
            }
            SensorTextureType.RICOH_SLIDE_GRIT -> {
                val v = smoothClump * 0.62f + crisp * 0.58f
                v * (1f + abs(v) * 0.35f)
            }
            SensorTextureType.HASSELBLAD_PURE_16BIT -> crisp * 0.35f + smoothClump * 0.15f
            SensorTextureType.KODAK_PORTRA_TGRAIN -> {
                // Ultra-fine Tabular T-Grain emulsion: smooth flat-crystal overlap with soft harmonic micro-detail
                val fineTabular = hashGaussianCoord(floor(sx * 1.35f).toInt(), floor(sy * 1.35f).toInt())
                val raw = smoothClump * 0.70f + fineTabular * 0.24f
                raw / (1f + abs(raw) * 0.22f)
            }
            SensorTextureType.KODAK_GOLD_HALIDE -> {
                // Consumer 200 ASA color negative silver-halide dye clouds: warm organic mid/shadow texture
                val coarseCloud = hashGaussianCoord(floor(sx * 0.68f).toInt(), floor(sy * 0.68f).toInt())
                smoothClump * 0.68f + coarseCloud * 0.26f + crisp * 0.34f
            }
            SensorTextureType.ILFORD_HP5_CUBIC_400 -> {
                // Pure 400 ASA monochrome cubic silver crystal clusters with crisp darkroom print micro-acutance
                val microSilver = hashGaussianCoord(floor(sx * 2.15f).toInt(), floor(sy * 2.15f).toInt())
                val v = crisp * 0.56f + smoothClump * 0.48f + microSilver * 0.28f
                v * (1f + abs(v) * 0.28f)
            }
        }
    }

    private fun cropToAspect(src: Bitmap, mode: CameraAspectMode): Bitmap {
        val srcRatio = src.width.toFloat() / src.height.toFloat()
        val isPortrait = src.height > src.width && mode != CameraAspectMode.XPAN_65_24
        val targetRatio = if (isPortrait) {
            mode.ratioHeight / mode.ratioWidth
        } else {
            mode.ratioWidth / mode.ratioHeight
        }
        if (abs(srcRatio - targetRatio) < 0.03f) return src

        val cropW: Int
        val cropH: Int
        if (srcRatio > targetRatio) {
            cropH = src.height
            cropW = (cropH * targetRatio).roundToInt().coerceIn(16, src.width)
        } else {
            cropW = src.width
            cropH = (cropW / targetRatio).roundToInt().coerceIn(16, src.height)
        }
        val x0 = ((src.width - cropW) / 2).coerceAtLeast(0)
        val y0 = ((src.height - cropH) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(src, x0, y0, cropW, cropH)
        UltraHdrGainmapHelper.preserveGainmapOnCrop(
            source = src,
            cropped = cropped,
            cropLeft = x0,
            cropTop = y0,
            cropWidth = cropW,
            cropHeight = cropH
        )
        return cropped
    }

    /**
     * O(N) sliding-window separable box blur in floating-point space.
     */
    private fun boxBlurSeparable(src: FloatArray, dst: FloatArray, tmp: FloatArray, w: Int, h: Int, radius: Int) {
        val r = radius.coerceIn(1, max(1, min(w, h) / 2))
        val invWindow = 1f / (2 * r + 1)

        for (y in 0 until h) {
            val row = y * w
            var sum = src[row] * (r + 1)
            for (dx in 1..r) sum += src[row + min(w - 1, dx)]
            for (x in 0 until w) {
                tmp[row + x] = sum * invWindow
                val addIdx = row + min(w - 1, x + r + 1)
                val subIdx = row + max(0, x - r)
                sum += src[addIdx] - src[subIdx]
            }
        }

        for (x in 0 until w) {
            var sum = tmp[x] * (r + 1)
            for (dy in 1..r) sum += tmp[min(h - 1, dy) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = sum * invWindow
                val addIdx = min(h - 1, y + r + 1) * w + x
                val subIdx = max(0, y - r) * w + x
                sum += tmp[addIdx] - tmp[subIdx]
            }
        }
    }

    private fun renderExhibitionOpticalFrame(
        photo: Bitmap,
        targetDna: TargetCameraDnaEntity,
        exifInfo: ExifInspectionResult?,
        preferDisplayP3: Boolean
    ): Bitmap {
        val sidePad = (min(photo.width, photo.height) * 0.045f).roundToInt().coerceAtLeast(18)
        val bottomPad = (sidePad * 2.5f).roundToInt()
        val outW = photo.width + sidePad * 2
        val outH = photo.height + sidePad + bottomPad

        val framed = createCompatibleOutputBitmap(outW, outH, preferDisplayP3)
        val canvas = Canvas(framed)
        canvas.drawColor(Color.rgb(246, 244, 239))
        canvas.drawBitmap(photo, sidePad.toFloat(), sidePad.toFloat(), null)

        val dotRadius = (bottomPad * 0.095f).coerceAtLeast(4f)
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(229, 57, 53)
            style = Paint.Style.FILL
        }
        val textY = photo.height + sidePad + bottomPad * 0.58f
        canvas.drawCircle(sidePad + dotRadius, textY - dotRadius * 0.9f, dotRadius, dotPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 25, 28)
            textSize = (bottomPad * 0.25f).coerceAtLeast(13f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        canvas.drawText(
            targetDna.name.uppercase(),
            sidePad + dotRadius * 3.0f,
            textY,
            titlePaint
        )

        val metaText = exifInfo?.let {
            "${it.focalLength35mm}MM  f/${it.fNumber}  ${it.shutterSpeed}  ISO${it.iso}  •  G-COLORLAB"
        } ?: "OPTICAL DUAL-DNA  •  G-COLORLAB"

        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(105, 108, 116)
            textSize = (bottomPad * 0.19f).coerceAtLeast(10f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textAlign = Paint.Align.RIGHT
        }
        canvas.drawText(metaText, (outW - sidePad).toFloat(), textY, metaPaint)

        photo.recycle()
        return framed
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26BitmapColorSpaceHelper {
        fun createDisplayP3Bitmap(width: Int, height: Int): Bitmap {
            return try {
                val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, true, p3)
            } catch (_: Throwable) {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }
        }
    }
}
