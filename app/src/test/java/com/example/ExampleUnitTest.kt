package com.example

import com.example.ai.AiModelEndpointConfig
import com.example.ai.EndpointSourceTier
import com.example.data.CuratedCameraProfiles
import com.example.data.ExifAndVaultManager
import com.example.data.GColorLabRepository
import com.example.engine.BatchCalibrationAggregator
import com.example.engine.CameraLensRouter
import com.example.engine.CameraSensorProbe
import com.example.engine.ComputeTier
import com.example.engine.CubeLutExporter
import com.example.engine.DeviceCapabilityResolver
import com.example.engine.DirectCamera2Math
import com.example.engine.IndexedSampleTelemetry
import com.example.engine.LensSwitchTopology
import com.example.engine.MediaPickerLimitHelper
import com.example.engine.OklabAndStatsAnalyzer
import com.example.engine.PanoramaCarouselExporter
import com.example.engine.ShareIntentValidator
import com.example.engine.SixStageOpticalEngine
import com.example.engine.UltraHdrGainmapHelper
import com.example.model.CameraBrandSystem
import com.example.model.EditSliders
import com.example.model.ExifInspectionResult
import com.example.model.ExportJpegQuality
import com.example.model.ImageOpticalStats
import com.example.model.LightingBucket
import com.example.model.SPECTRAL_BAND_COUNT
import com.example.model.SensorTextureType
import com.example.model.SubLensCategory
import com.example.viewmodel.GColorLabViewModel
import com.google.firebase.ai.type.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

class ExampleUnitTest {

    @Test
    fun `oklab perceptual conversion roundtrip is accurate`() {
        val oklab = FloatArray(3)
        val rgbBack = FloatArray(3)

        OklabAndStatsAnalyzer.linearRgbToOklab(0.52f, 0.31f, 0.21f, oklab)
        OklabAndStatsAnalyzer.oklabToLinearRgb(oklab[0], oklab[1], oklab[2], rgbBack)

        assertTrue(abs(0.52f - rgbBack[0]) < 0.002f)
        assertTrue(abs(0.31f - rgbBack[1]) < 0.002f)
        assertTrue(abs(0.21f - rgbBack[2]) < 0.002f)
    }

    @Test
    fun `spectral 12-band weights sum to unity across hue circle`() {
        val weights = FloatArray(SPECTRAL_BAND_COUNT)
        for (degInt in 0 until 360 step 5) {
            val deg = degInt.toFloat() + 1.37f
            OklabAndStatsAnalyzer.computeBandWeights12(deg, weights)
            val sum = weights.sum()
            assertTrue("Expected unity partition at $deg deg, got $sum", abs(1f - sum) < 1e-4f)
            assertTrue(weights.all { it in 0f..1f })
        }

        // Verify Leica vermilion (~28°) concentrates in band 1 (30°) and leaves amber band 3 (90°) untouched
        OklabAndStatsAnalyzer.computeBandWeights12(28f, weights)
        assertTrue(weights[1] > 0.98f)
        assertEquals(0f, weights[3], 1e-5f)

        // Verify human skin (~54°) concentrates in band 2 (60°) rather than crimson band 0 (0°)
        OklabAndStatsAnalyzer.computeBandWeights12(54f, weights)
        assertTrue(weights[2] > 0.90f)
        assertEquals(0f, weights[0], 1e-5f)
    }

    @Test
    fun `oklab 3d skin ellipsoid locks human skin tones while rejecting brick wood and neon orange`() {
        fun skinWeightForSrgb(r8: Int, g8: Int, b8: Int): Float {
            val oklab = FloatArray(3)
            OklabAndStatsAnalyzer.linearRgbToOklab(
                OklabAndStatsAnalyzer.SRGB_TO_LINEAR[r8],
                OklabAndStatsAnalyzer.SRGB_TO_LINEAR[g8],
                OklabAndStatsAnalyzer.SRGB_TO_LINEAR[b8],
                oklab
            )
            val chroma = sqrt(oklab[1] * oklab[1] + oklab[2] * oklab[2])
            val hue = OklabAndStatsAnalyzer.hueDegrees(oklab[1], oklab[2])
            return OklabAndStatsAnalyzer.computeSkinEllipsoidWeight(oklab[0], chroma, hue)
        }

        // Authentic fair, olive/Southeast Asian tan, and deep melanin skin tones must lock strongly
        assertTrue("Fair skin should lock", skinWeightForSrgb(236, 186, 158) > 0.45f)
        assertTrue("Tan/olive skin should lock", skinWeightForSrgb(196, 142, 108) > 0.55f)
        assertTrue("Deep melanin skin should lock", skinWeightForSrgb(112, 74, 56) > 0.35f)

        // Non-skin warm objects must be strictly rejected (0.0 weight)
        assertEquals("Red urban brick must be rejected", 0f, skinWeightForSrgb(198, 52, 42), 1e-5f)
        assertEquals("Dark stained wood must be rejected", 0f, skinWeightForSrgb(42, 24, 16), 1e-5f)
        assertEquals("Neon safety orange must be rejected", 0f, skinWeightForSrgb(255, 108, 12), 1e-5f)
        assertEquals("Bright white shirt must be rejected", 0f, skinWeightForSrgb(248, 246, 244), 1e-5f)
    }

    @Test
    fun `halo selective desharpening attenuates ringing overshoot while preserving micro texture`() {
        // 1. High-contrast edge with +0.17 artificial USM overshoot spike above maxNeighbor4 (0.62)
        val suppressedEdge = OklabAndStatsAnalyzer.applyHaloSelectiveDeSharpen(
            origY = 0.79f,
            fineBlurY = 0.58f,
            minNeighbor4 = 0.18f,
            maxNeighbor4 = 0.62f,
            hfAttenuation = 0.85f,
            haloOvershootSeverity = 0.80f
        )
        assertTrue(
            "Expected overshoot spike 0.79 -> near max4=0.62 (<=0.655), got $suppressedEdge",
            suppressedEdge in 0.58f..0.655f
        )

        // 2. Genuine low-amplitude micro-texture (eyelash/pore/fabric) strictly inside [min4, max4]
        val preservedMicro = OklabAndStatsAnalyzer.applyHaloSelectiveDeSharpen(
            origY = 0.492f,
            fineBlurY = 0.470f,
            minNeighbor4 = 0.440f,
            maxNeighbor4 = 0.505f,
            hfAttenuation = 0.85f,
            haloOvershootSeverity = 0.80f
        )
        val retainedAmplitude = preservedMicro - 0.470f
        assertTrue(
            "Expected genuine micro-texture +0.022 preserved without waxy blur, got $retainedAmplitude",
            abs(retainedAmplitude - 0.022f) < 0.001f
        )

        // 3. Stage 3 SDR Local-Contrast Halation Gate rejects flat white dress but lights specular lamp
        val whiteDressBleed = UltraHdrGainmapHelper.computeSdrLocalContrastHalation(
            linearLum = 0.92f,
            localMedBlurLum = 0.89f
        )
        val streetLampGlow = UltraHdrGainmapHelper.computeSdrLocalContrastHalation(
            linearLum = 0.98f,
            localMedBlurLum = 0.30f
        )
        assertEquals(0f, whiteDressBleed, 1e-5f)
        assertTrue(streetLampGlow > 0.15f)
    }

    @Test
    fun `resolution invariant scaling keeps spatial radii proportional across preview and full export`() {
        val previewScale = DeviceCapabilityResolver.computeDiagonalScale(1200, 800)
        val master24MpScale = DeviceCapabilityResolver.computeDiagonalScale(6000, 4000)
        assertEquals(5.0f, master24MpScale / previewScale, 0.002f)

        val rMedPreview = DeviceCapabilityResolver.scaleSpatialRadius(22.0f, 1200, 800, minPx = 3, maxPx = 64)
        val rMedMaster = DeviceCapabilityResolver.scaleSpatialRadius(22.0f, 6000, 4000, minPx = 3, maxPx = 64)
        assertEquals(8, rMedPreview)
        assertEquals(40, rMedMaster)
    }

    @Test
    fun `exif lens router distinguishes optical telephoto from in-sensor 2x crop across brands`() {
        // Ultra-wide 14mm equiv
        assertEquals(
            SubLensCategory.ULTRA_WIDE,
            ExifAndVaultManager.classifySubLens(focal35mm = 14, rawFocalMm = 2.2f, fNumber = 2.2f)
        )

        // Main 1x 24mm equiv (6.7mm physical, f/1.78, 12MP)
        assertEquals(
            SubLensCategory.MAIN_WIDE,
            ExifAndVaultManager.classifySubLens(
                focal35mm = 24,
                rawFocalMm = 6.7f,
                fNumber = 1.78f,
                imageWidthPx = 4000,
                imageHeightPx = 3000
            )
        )

        // 2x In-Sensor Digital Crop (48mm equiv tag, but physical 6.7mm f/1.78 main sensor)
        val inSensor2x = ExifAndVaultManager.classifySubLens(
            focal35mm = 48,
            rawFocalMm = 6.7f,
            fNumber = 1.78f,
            imageWidthPx = 4000,
            imageHeightPx = 3000
        )
        assertEquals(SubLensCategory.INSENSOR_CROP_2X, inSensor2x)
        assertEquals(0.5f, inSensor2x.radialVignetteCropScale, 1e-4f)

        // 2x In-Sensor Crop confirmed via 1x baseline comparison even at f/2.05
        assertEquals(
            SubLensCategory.INSENSOR_CROP_2X,
            ExifAndVaultManager.classifySubLens(
                focal35mm = 50,
                rawFocalMm = 6.85f,
                fNumber = 2.05f,
                mainBaselineFocalMm = 6.85f,
                mainBaselineFNumber = 2.05f
            )
        )

        // True Optical 2.2x Telephoto (52mm equiv, physical 12.2mm, f/2.4)
        assertEquals(
            SubLensCategory.OPTICAL_TELEPHOTO,
            ExifAndVaultManager.classifySubLens(
                focal35mm = 52,
                rawFocalMm = 12.2f,
                fNumber = 2.4f,
                imageWidthPx = 4000,
                imageHeightPx = 3000
            )
        )

        // 5x Periscope Telephoto (115mm equiv)
        assertEquals(
            SubLensCategory.OPTICAL_TELEPHOTO,
            ExifAndVaultManager.classifySubLens(focal35mm = 115, rawFocalMm = 22.0f, fNumber = 2.8f)
        )
    }

    @Test
    fun `device capability resolver assigns expected compute tiers across low mid and flagship specs`() {
        val flagship = DeviceCapabilityResolver.resolveComputeTier(
            availMemMb = 4200L,
            glMaxTextureSize = 16384,
            supportsFp16ColorBuffer = true
        )
        assertEquals(ComputeTier.HIGH_FLAGSHIP, flagship)
        assertEquals(2048, flagship.tileSizePx)
        assertEquals(64, flagship.tileOverlapPx)
        assertEquals(8192, flagship.maxExportEdgePx)
        assertEquals(1920, flagship.previewMaxDimensionPx)
        assertTrue(flagship.useFp16Buffer)

        // 12GB LPDDR5X flagship with heavy OS page cache (availMemMb = 1850MB, totalMemMb = 11800MB)
        // must remain in HIGH_FLAGSHIP (50MP 8192px export + 1920px 1.5K preview)
        val cached12GbFlagship = DeviceCapabilityResolver.resolveComputeTier(
            availMemMb = 1850L,
            glMaxTextureSize = 16384,
            supportsFp16ColorBuffer = true,
            totalMemMb = 11800L
        )
        assertEquals(ComputeTier.HIGH_FLAGSHIP, cached12GbFlagship)

        val balanced = DeviceCapabilityResolver.resolveComputeTier(
            availMemMb = 1800L,
            glMaxTextureSize = 8192,
            supportsFp16ColorBuffer = true,
            totalMemMb = 5800L
        )
        assertEquals(ComputeTier.BALANCED_MID, balanced)
        assertEquals(1024, balanced.tileSizePx)
        assertEquals(48, balanced.tileOverlapPx)
        assertEquals(4800, balanced.maxExportEdgePx)
        assertEquals(1440, balanced.previewMaxDimensionPx)

        val lowRamLegacy = DeviceCapabilityResolver.resolveComputeTier(
            availMemMb = 850L,
            glMaxTextureSize = 4096,
            supportsFp16ColorBuffer = true
        )
        val noFp16Legacy = DeviceCapabilityResolver.resolveComputeTier(
            availMemMb = 3200L,
            glMaxTextureSize = 4096,
            supportsFp16ColorBuffer = false
        )
        assertEquals(ComputeTier.COMPACT_LEGACY, lowRamLegacy)
        assertEquals(ComputeTier.COMPACT_LEGACY, noFp16Legacy)
        assertEquals(3264, lowRamLegacy.maxExportEdgePx)
        assertEquals(false, lowRamLegacy.useFp16Buffer)
    }

    @Test
    fun `universal camera lens router resolves 0_6x ultra wide across logical standalone and physical topologies`() {
        // Diagonal 35mm-equivalent math for 1/1.95" 50MP main (26mm) and 1/4.0" 8MP ultra-wide (16mm)
        val mainEq35 = CameraLensRouter.compute35mmEquivalentFocal(4.90f, 6.53f, 4.90f)
        val uwEq35 = CameraLensRouter.compute35mmEquivalentFocal(1.68f, 3.67f, 2.76f)
        assertEquals(26, mainEq35)
        assertEquals(16, uwEq35)

        // Topology 1: Logical SAT multi-camera (minZoomRatio = 0.60f) preserves HAL SAT pipeline
        val rigLogicalSat = CameraLensRouter.buildLensRigFromProbes(
            lensFacing = 1,
            probes = listOf(
                CameraSensorProbe(
                    cameraId = "0",
                    parentLogicalId = null,
                    isExposedInCameraX = true,
                    rawFocalMm = 4.90f,
                    focal35mm = mainEq35,
                    fNumber = 1.59f,
                    sensorWidthMm = 6.53f,
                    sensorHeightMm = 4.90f,
                    activeArrayWidthPx = 8160,
                    activeArrayHeightPx = 6120,
                    minZoomRatio = 0.60f,
                    maxZoomRatio = 10.0f
                ),
                CameraSensorProbe(
                    cameraId = "2",
                    parentLogicalId = "0",
                    isExposedInCameraX = false,
                    rawFocalMm = 1.68f,
                    focal35mm = uwEq35,
                    fNumber = 2.20f,
                    sensorWidthMm = 3.67f,
                    sensorHeightMm = 2.76f,
                    activeArrayWidthPx = 3264,
                    activeArrayHeightPx = 2448
                )
            )
        )
        val uwSat = rigLogicalSat.optionForKeyOrDefault("0.6x")
        assertEquals(LensSwitchTopology.LOGICAL_ZOOM_RATIO, uwSat.topology)
        assertEquals("0", uwSat.logicalCameraId)
        assertEquals(0.60f, uwSat.targetZoomRatio, 0.02f)
        assertTrue("Logical SAT must not be bypassed by raw ISP lock", uwSat.preserveHalSatPipeline)
        val crop2x = rigLogicalSat.optionForKeyOrDefault("2x")
        assertEquals(SubLensCategory.INSENSOR_CROP_2X, crop2x.subLensCategory)
        assertEquals(52, crop2x.focal35mm)
        assertEquals(1.59f, crop2x.fNumber, 0.01f)

        // Topology 2: Primary camera "0" clamps minZoomRatio = 1.0f, standalone Camera "2" exposed in CameraX
        val rigStandalone = CameraLensRouter.buildLensRigFromProbes(
            lensFacing = 1,
            probes = listOf(
                CameraSensorProbe(
                    cameraId = "0",
                    parentLogicalId = null,
                    isExposedInCameraX = true,
                    rawFocalMm = 4.90f,
                    focal35mm = mainEq35,
                    fNumber = 1.59f,
                    sensorWidthMm = 6.53f,
                    sensorHeightMm = 4.90f,
                    activeArrayWidthPx = 8160,
                    activeArrayHeightPx = 6120,
                    minZoomRatio = 1.0f,
                    maxZoomRatio = 10.0f
                ),
                CameraSensorProbe(
                    cameraId = "2",
                    parentLogicalId = null,
                    isExposedInCameraX = true,
                    rawFocalMm = 1.68f,
                    focal35mm = uwEq35,
                    fNumber = 2.20f,
                    sensorWidthMm = 3.67f,
                    sensorHeightMm = 2.76f,
                    activeArrayWidthPx = 3264,
                    activeArrayHeightPx = 2448,
                    minZoomRatio = 1.0f,
                    maxZoomRatio = 4.0f
                )
            )
        )
        val uwStandalone = rigStandalone.optionForKeyOrDefault("0.6x")
        assertEquals(LensSwitchTopology.STANDALONE_CAMERA_ID, uwStandalone.topology)
        assertEquals("2", uwStandalone.logicalCameraId)
        assertEquals(1.0f, uwStandalone.targetZoomRatio, 1e-4f)
        assertEquals(16, uwStandalone.focal35mm)

        // Topology 3: Primary camera "0" clamps minZoomRatio = 1.0f, physical sub-camera "3" inside "0"
        val rigPhysical = CameraLensRouter.buildLensRigFromProbes(
            lensFacing = 1,
            probes = listOf(
                CameraSensorProbe(
                    cameraId = "0",
                    parentLogicalId = null,
                    isExposedInCameraX = true,
                    rawFocalMm = 4.90f,
                    focal35mm = mainEq35,
                    fNumber = 1.59f,
                    sensorWidthMm = 6.53f,
                    sensorHeightMm = 4.90f,
                    activeArrayWidthPx = 8160,
                    activeArrayHeightPx = 6120,
                    minZoomRatio = 1.0f,
                    maxZoomRatio = 10.0f
                ),
                CameraSensorProbe(
                    cameraId = "3",
                    parentLogicalId = "0",
                    isExposedInCameraX = false,
                    rawFocalMm = 1.68f,
                    focal35mm = uwEq35,
                    fNumber = 2.20f,
                    sensorWidthMm = 3.67f,
                    sensorHeightMm = 2.76f,
                    activeArrayWidthPx = 3264,
                    activeArrayHeightPx = 2448
                )
            )
        )
        val uwPhys = rigPhysical.optionForKeyOrDefault("0.6x")
        assertEquals(LensSwitchTopology.PHYSICAL_SUB_CAMERA, uwPhys.topology)
        assertEquals("0", uwPhys.logicalCameraId)
        assertEquals("3", uwPhys.physicalCameraId)
        assertEquals(1.0f, uwPhys.targetZoomRatio, 1e-4f)
    }

    @Test
    fun `vault v1 backward compatibility and clamping remain intact`() {
        val profiles = CuratedCameraProfiles.builtInTargetProfiles()
        assertEquals(15, profiles.size)
        assertTrue(profiles.all { it.isBuiltIn })
        val brands = profiles.map { it.brandSystem }.toSet()
        assertTrue(CameraBrandSystem.LEICA.name in brands)
        assertTrue(CameraBrandSystem.RICOH_GR.name in brands)
        assertTrue(CameraBrandSystem.FUJIFILM.name in brands)
        assertTrue(CameraBrandSystem.HASSELBLAD.name in brands)
        assertTrue(CameraBrandSystem.KODAK.name in brands)
        assertTrue(CameraBrandSystem.ILFORD.name in brands)

        val profileIds = profiles.map { it.id }.toSet()
        assertTrue("kodak_portra_400" in profileIds)
        assertTrue("kodak_gold_200" in profileIds)
        assertTrue("ilford_hp5_plus_400" in profileIds)

        // Legacy 6-band encoded HSL string from gcolorlab_vault_v1 upgrades smoothly to 12 bands
        val legacy6Encoded = "-4.000,2.000,-10.000,4.000,-5.000,-2.000|1.120,0.950,0.880,1.020,0.940,0.960|0,0,0,0,0,0"
        val upgradedShift = CuratedCameraProfiles.decodeBandHsl(legacy6Encoded)
        assertEquals(SPECTRAL_BAND_COUNT, upgradedShift.hueDeg.size)
        assertEquals(SPECTRAL_BAND_COUNT, upgradedShift.satScale.size)
        assertTrue(upgradedShift.hueDeg.all { it.isFinite() })

        // Legacy 6-band CSV from gcolorlab_vault_v1 upgrades smoothly to 12 bands
        val upgradedCsv12 = GColorLabRepository.parseSpectralCsv12("1.08,1.04,1.15,1.02,1.10,1.03", 1.0f)
        assertEquals(SPECTRAL_BAND_COUNT, upgradedCsv12.size)
        assertTrue(upgradedCsv12.all { it in 1.0f..1.16f })

        // Legacy TELEPHOTO key maps to OPTICAL_TELEPHOTO
        assertEquals(SubLensCategory.OPTICAL_TELEPHOTO, SubLensCategory.fromKeyOrFallback("TELEPHOTO"))

        // Strict NaN / Infinity / range clamping
        assertEquals(0.2f, GColorLabRepository.clampVaultFloat(Double.NaN, 0.2f, 0f, 0.65f), 0.0001f)
        assertEquals(0.2f, GColorLabRepository.clampVaultFloat(Double.POSITIVE_INFINITY, 0.2f, 0f, 0.65f), 0.0001f)
        assertEquals(0.65f, GColorLabRepository.clampVaultFloat(9999.0, 0.2f, 0f, 0.65f), 0.0001f)

        // Scene-Normalized Target Regularization (lambda in [0.30..0.45]) de-biases dark warm night references
        val reg = GColorLabRepository.regularizeTargetDistribution(
            rawMeanL = 0.22f,
            rawStdL = 0.14f,
            rawMeanA = 0.045f,
            rawMeanB = 0.085f,
            lambda = 0.38f
        )
        assertEquals(0.38f, reg.effectiveLambda, 1e-4f)
        assertTrue("Dark night MeanL=0.22 must regularize safely >=0.36, got ${reg.meanL}", reg.meanL >= 0.36f)
        assertTrue("Warm tungsten MeanB=0.085 must regularize <=0.038, got ${reg.meanB}", reg.meanB <= 0.038f)
    }

    @Test
    fun `analog film presets render pure zero-cast ilford hp5 monochrome and panchromatic separation`() {
        val profiles = CuratedCameraProfiles.builtInTargetProfiles()
        val portra = profiles.firstOrNull { it.id == "kodak_portra_400" }
        val gold = profiles.firstOrNull { it.id == "kodak_gold_200" }
        val hp5 = profiles.firstOrNull { it.id == "ilford_hp5_plus_400" }
        assertNotNull(portra)
        assertNotNull(gold)
        assertNotNull(hp5)
        assertEquals(SensorTextureType.KODAK_PORTRA_TGRAIN.name, portra!!.microTextureType)
        assertEquals(SensorTextureType.KODAK_GOLD_HALIDE.name, gold!!.microTextureType)
        assertEquals(SensorTextureType.ILFORD_HP5_CUBIC_400.name, hp5!!.microTextureType)
        assertTrue(hp5.isMonochrome)

        val srcDna = CuratedCameraProfiles.createInitialInternalSourceProfile()
        val w = 24
        val h = 24
        // 4 quadrants of vivid color: Q0=warm coral skin, Q1=vivid cobalt sky, Q2=green foliage, Q3=flat mid-gray
        val inputPixels = IntArray(w * h)
        fun packRgb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        for (y in 0 until h) {
            for (x in 0 until w) {
                inputPixels[y * w + x] = when {
                    y < 12 && x < 12 -> packRgb(218, 128, 96)   // Q0: warm red-orange skin
                    y < 12 && x >= 12 -> packRgb(48, 118, 226)  // Q1: deep cobalt blue sky
                    y >= 12 && x < 12 -> packRgb(64, 156, 72)   // Q2: green foliage
                    else -> packRgb(128, 128, 128)              // Q3: flat mid-gray emulsion patch
                }
            }
        }

        // 1. Ilford HP5 Plus 400: 100% zero chroma cast (C < 0.002), panchromatic lift on skin vs blue sky, and cubic grain
        val hp5Params = SixStageOpticalEngine.resolveOpticalParams(
            width = w,
            height = h,
            sourceDna = srcDna,
            targetDna = hp5,
            sliders = EditSliders(microTextureGrain = 0.55f, lensFalloff = 0f),
            exifInfo = null,
            taste = null,
            capabilities = null,
            preferGpu = false
        )
        val hp5Out = SixStageOpticalEngine.processArgbPixelsCpu(
            pixels = inputPixels.copyOf(),
            tileW = w,
            tileH = h,
            p = hp5Params,
            coreX0 = 0,
            coreY0 = 0,
            coreW = w,
            coreH = h,
            padX0 = 0,
            padY0 = 0
        )

        val oklab = FloatArray(3)
        var skinLumSum = 0.0
        var skyLumSum = 0.0
        val grayPatchLums = ArrayList<Float>()

        for (y in 0 until h) {
            for (x in 0 until w) {
                val px = hp5Out[y * w + x]
                val r8 = (px shr 16) and 0xFF
                val g8 = (px shr 8) and 0xFF
                val b8 = px and 0xFF
                OklabAndStatsAnalyzer.linearRgbToOklab(
                    OklabAndStatsAnalyzer.SRGB_TO_LINEAR[r8],
                    OklabAndStatsAnalyzer.SRGB_TO_LINEAR[g8],
                    OklabAndStatsAnalyzer.SRGB_TO_LINEAR[b8],
                    oklab
                )
                val chroma = hypot(oklab[1], oklab[2])
                assertTrue(
                    "Ilford HP5 output pixel ($x,$y) must be pure zero-cast monochrome (C < 0.002), got C=$chroma",
                    chroma < 0.002f
                )
                if (y in 2..9 && x in 2..9) skinLumSum += oklab[0]
                if (y in 2..9 && x in 14..21) skyLumSum += oklab[0]
                if (y in 14..21 && x in 14..21) grayPatchLums.add(oklab[0])
            }
        }

        val skinMeanL = (skinLumSum / 64.0).toFloat()
        val skyMeanL = (skyLumSum / 64.0).toFloat()
        assertTrue(
            "Panchromatic response should render warm skin ($skinMeanL) brighter than deep blue sky ($skyMeanL)",
            skinMeanL > skyMeanL + 0.08f
        )

        val grayMean = grayPatchLums.average().toFloat()
        val grayStd = sqrt(grayPatchLums.map { (it - grayMean) * (it - grayMean) }.average()).toFloat()
        assertTrue(
            "Ilford HP5 cubic 400 grain should create crisp monochrome micro-texture on flat gray (std=$grayStd)",
            grayStd > 0.002f
        )

        // 2. Kodak Portra 400 & Kodak Gold 200 execute cleanly with warm highlight character and finite RGB pixels
        for (colorFilm in listOf(portra, gold)) {
            val filmParams = SixStageOpticalEngine.resolveOpticalParams(
                width = w,
                height = h,
                sourceDna = srcDna,
                targetDna = colorFilm,
                sliders = EditSliders(microTextureGrain = 0.45f, lensFalloff = 0.2f),
                exifInfo = null,
                taste = null,
                capabilities = null,
                preferGpu = false
            )
            val filmOut = SixStageOpticalEngine.processArgbPixelsCpu(
                pixels = inputPixels.copyOf(),
                tileW = w,
                tileH = h,
                p = filmParams,
                coreX0 = 0,
                coreY0 = 0,
                coreW = w,
                coreH = h,
                padX0 = 0,
                padY0 = 0
            )
            assertEquals(w * h, filmOut.size)
            assertTrue(filmOut.all { ((it ushr 24) and 0xFF) == 0xFF })
        }
    }

    @Test
    fun `stratified batch aggregator selects at most 6 medoids across 30 multi-lens multi-lighting samples`() {
        // Cross-OS safe PickMultipleVisualMedia limit clamping
        assertEquals(50, MediaPickerLimitHelper.computeClampedPickLimit(50, null))
        assertEquals(50, MediaPickerLimitHelper.computeClampedPickLimit(50, 100))
        assertEquals(30, MediaPickerLimitHelper.computeClampedPickLimit(50, 30))
        assertEquals(2, MediaPickerLimitHelper.computeClampedPickLimit(1, 1))

        val lenses = SubLensCategory.entries
        val lights = LightingBucket.entries

        // Generate 30 synthetic telemetry samples spanning all 4 lighting buckets and all 4 sub-lens categories
        val syntheticBatch30 = (0 until 30).map { idx ->
            val lens = lenses[idx % lenses.size]
            val light = lights[(idx / 2) % lights.size]
            val baseL = when (light) {
                LightingBucket.DAYLIGHT -> 0.58f
                LightingBucket.OVERCAST_SHADE -> 0.50f
                LightingBucket.WARM_INDOOR -> 0.46f
                LightingBucket.LOW_LIGHT -> 0.31f
            }
            val jitter = (idx % 5 - 2) * 0.012f
            val st = ImageOpticalStats(
                oklabMeanL = baseL + jitter,
                oklabStdL = 0.20f + (idx % 4) * 0.015f,
                oklabMeanA = 0.006f + jitter * 0.2f,
                oklabStdA = 0.028f,
                oklabMeanB = if (light == LightingBucket.WARM_INDOOR) 0.036f else 0.014f,
                oklabStdB = 0.032f,
                quantileP05 = 0.05f,
                quantileP25 = 0.26f,
                quantileP50 = baseL,
                quantileP75 = 0.76f,
                quantileP95 = 0.93f,
                hfSharpnessIndex = if (lens == SubLensCategory.INSENSOR_CROP_2X) 0.58f else 0.42f,
                mfPopIndex = 0.46f,
                shadowSmoothness = 0.48f,
                haloOvershootIndex = if (lens == SubLensCategory.INSENSOR_CROP_2X) 0.52f else 0.34f,
                microVarianceDeficit = 0.28f
            )
            IndexedSampleTelemetry(
                sampleIndex = idx,
                subLens = lens,
                lighting = light,
                stats = st
            )
        }

        val summary = BatchCalibrationAggregator.selectStratifiedMedoids(
            samples = syntheticBatch30,
            maxMedoids = 6,
            priorSampleCount = 12,
            hasAiDistillation = true
        )

        assertEquals(30, summary.totalSampleCount)
        assertEquals(6, summary.selectedMedoidIndices.size)
        assertTrue(summary.selectedMedoidIndices.distinct().size == 6)
        assertEquals(30, summary.lensCounts.values.sum())
        assertEquals(30, summary.lightingCounts.values.sum())
        assertEquals(lights.toSet(), summary.coveredLightingBuckets)
        assertEquals(lenses.toSet(), summary.coveredSubLenses)

        // All 4 lighting buckets and all 4 sub-lenses must be represented inside the <= 6 selected medoids
        val medoidLights = summary.selectedMedoidIndices.map { syntheticBatch30[it].lighting }.toSet()
        val medoidLenses = summary.selectedMedoidIndices.map { syntheticBatch30[it].subLens }.toSet()
        assertEquals("Medoids must span all 4 lighting buckets", lights.toSet(), medoidLights)
        assertEquals("Medoids must span all 4 sub-lenses", lenses.toSet(), medoidLenses)

        // Cumulative weights scale proportionally to the full 30-sample batch against 12 prior samples
        assertEquals(12.0f, summary.cumulativeOldWeight, 1e-4f)
        assertEquals(30f * 1.35f, summary.cumulativeNewWeight, 1e-3f)
        assertTrue(summary.telemetryPromptText.contains("TotalBatchSamples=30"))
        assertTrue(summary.telemetryPromptText.contains("RepresentativeMedoids=6"))
    }

    @Test
    fun `third party software signatureKey deduplicates versions and vault enums resolve all brands and textures`() {
        // 1. Cross-version 3rd-party camera apps must deduplicate to a single *_3p_<base> signatureKey
        val (oc152, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Xiaomi",
            model = "OEM device",
            software = "OpenCamera 1.52.1"
        )
        val (oc153, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Xiaomi",
            model = "OEM device",
            software = "OpenCamera v1.53.0 (Code 94)"
        )
        assertEquals("xiaomi_oem_device_3p_opencamera", oc152)
        assertEquals(oc152, oc153)

        val (ps82, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Xiaomi",
            model = "OEM device",
            software = "ProShot v8.2"
        )
        val (ps815, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Xiaomi",
            model = "OEM device",
            software = "ProShot 8.15.4 build 402"
        )
        assertEquals("xiaomi_oem_device_3p_proshot", ps82)
        assertEquals(ps82, ps815)

        // Single-digit product branding ("Camera FV-5") stays intact while stripping version
        val (fv5a, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Samsung",
            model = "SM-S928B",
            software = "Camera FV-5 5.2.8"
        )
        val (fv5b, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Samsung",
            model = "SM-S928B",
            software = "Camera FV-5 v5.3.1"
        )
        assertEquals("samsung_sm_s928b_3p_camera_fv_5", fv5a)
        assertEquals(fv5a, fv5b)
        assertEquals(fv5a, ExifAndVaultManager.normalizeImportedSignatureKey(fv5a))

        // Legacy *_sw_<app_ver> keys from older vaults normalize seamlessly to *_3p_<app_base>
        assertEquals(
            "xiaomi_oem_device_3p_opencamera",
            ExifAndVaultManager.normalizeImportedSignatureKey("xiaomi_oem_device_sw_opencamera_1_52_1")
        )
        assertEquals(
            "xiaomi_oem_device_3p_proshot",
            ExifAndVaultManager.normalizeImportedSignatureKey("xiaomi_oem_device_3p_proshot_v8_2")
        )

        // 2. Stock OS firmware build IDs in EXIF Software must map cleanly to *_stock across OTA updates
        val (stockHyperOs, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Xiaomi",
            model = "OEM device",
            software = "OS1.0.9.0.UNPMIXM"
        )
        val (stockAosp, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Xiaomi",
            model = "OEM device",
            software = "UKQ1.240116.001"
        )
        val (stockOneUi, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Samsung",
            model = "SM-S928B",
            software = "S928BXXU1AXCA"
        )
        assertEquals("xiaomi_oem_device_stock", stockHyperOs)
        assertEquals(stockHyperOs, stockAosp)
        assertEquals("samsung_sm_s928b_stock", stockOneUi)

        // Internal Locked-ISP Camera always resolves to canonical key
        val (internalKey, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = "Xiaomi",
            model = "OEM device",
            software = "G-ColorLab Locked-ISP v1"
        )
        assertEquals(CuratedCameraProfiles.INTERNAL_PIPELINE_KEY, internalKey)

        // 3. Complete .gclab enum deserialization coverage for all CameraBrandSystem & SensorTextureType values
        val expectedBrands = listOf(
            CameraBrandSystem.LEICA,
            CameraBrandSystem.RICOH_GR,
            CameraBrandSystem.FUJIFILM,
            CameraBrandSystem.HASSELBLAD,
            CameraBrandSystem.KODAK,
            CameraBrandSystem.ILFORD,
            CameraBrandSystem.CUSTOM_USER
        )
        for (brand in expectedBrands) {
            assertEquals(brand, CameraBrandSystem.fromVaultOrFallback(brand.name))
            assertEquals(brand, CameraBrandSystem.fromVaultOrFallback("  ${brand.name.lowercase()}  "))
        }
        assertEquals(CameraBrandSystem.CUSTOM_USER, CameraBrandSystem.fromVaultOrFallback("UNKNOWN_BRAND_X"))

        val expectedTextures = listOf(
            SensorTextureType.LEICA_FINE_CMOS,
            SensorTextureType.FUJI_XTRANS_6X6,
            SensorTextureType.RICOH_SLIDE_GRIT,
            SensorTextureType.HASSELBLAD_PURE_16BIT,
            SensorTextureType.KODAK_PORTRA_TGRAIN,
            SensorTextureType.KODAK_GOLD_HALIDE,
            SensorTextureType.ILFORD_HP5_CUBIC_400
        )
        for (tex in expectedTextures) {
            assertEquals(tex, SensorTextureType.fromVaultOrBrandFallback(tex.name, CameraBrandSystem.CUSTOM_USER))
            assertEquals(tex, SensorTextureType.fromVaultOrBrandFallback(tex.name.lowercase(), CameraBrandSystem.LEICA))
        }
        assertEquals(
            SensorTextureType.KODAK_PORTRA_TGRAIN,
            SensorTextureType.fromVaultOrBrandFallback("INVALID_TEX", CameraBrandSystem.KODAK)
        )
        assertEquals(
            SensorTextureType.ILFORD_HP5_CUBIC_400,
            SensorTextureType.fromVaultOrBrandFallback(null, CameraBrandSystem.ILFORD)
        )
    }

    @Test
    fun `dynamic ai model endpoint resolver enforces priority order and strict sanitization`() {
        // 1. Sanitization whitelist [a-zA-Z0-9._-] & length 3..64
        assertEquals("gemini-4-hydrogen", AiModelEndpointConfig.sanitizeModelName("gemini-4-hydrogen"))
        assertEquals("gemini-5.0-pro_v2", AiModelEndpointConfig.sanitizeModelName("  models/gemini-5.0-pro_v2  "))
        assertNull(AiModelEndpointConfig.sanitizeModelName(null))
        assertNull(AiModelEndpointConfig.sanitizeModelName("  "))
        assertNull(AiModelEndpointConfig.sanitizeModelName("ab")) // < 3 chars
        assertNull(AiModelEndpointConfig.sanitizeModelName("a".repeat(65))) // > 64 chars
        assertNull(AiModelEndpointConfig.sanitizeModelName("gemini 4 hydrogen")) // whitespace
        assertNull(AiModelEndpointConfig.sanitizeModelName("gemini-4;drop_table")) // illegal semicolon
        assertNull(AiModelEndpointConfig.sanitizeModelName("../gemini-4")) // path traversal slash

        // 2. Layer (c): Built-in defaults when neither user override nor Remote Config is set
        val defaultState = AiModelEndpointConfig.resolveEndpoints(
            userPrimary = null,
            userFallback = "",
            userImage = "   ",
            remoteValues = emptyMap()
        )
        assertEquals("gemini-4-hydrogen", defaultState.effectivePrimaryModel)
        assertEquals("gemini-3.5-flash-lite", defaultState.effectiveFallbackModel)
        assertEquals("gemini-nano-banana-2.1", defaultState.effectiveImageModel)
        assertEquals(EndpointSourceTier.BUILT_IN_DEFAULT, defaultState.primarySource)
        assertEquals(EndpointSourceTier.BUILT_IN_DEFAULT, defaultState.fallbackSource)
        assertEquals(EndpointSourceTier.BUILT_IN_DEFAULT, defaultState.imageSource)

        // 3. Layer (b): Firebase Remote Config overrides built-in defaults (invalid RC value falls back to default)
        val remoteState = AiModelEndpointConfig.resolveEndpoints(
            userPrimary = null,
            userFallback = null,
            userImage = null,
            remoteValues = mapOf(
                AiModelEndpointConfig.RC_KEY_PRIMARY_MODEL to "gemini-5-hydrogen",
                AiModelEndpointConfig.RC_KEY_FALLBACK_MODEL to "invalid model with spaces!!",
                AiModelEndpointConfig.RC_KEY_IMAGE_MODEL to "gemini-4-pro-image"
            )
        )
        assertEquals("gemini-5-hydrogen", remoteState.effectivePrimaryModel)
        assertEquals(EndpointSourceTier.REMOTE_CONFIG, remoteState.primarySource)
        assertEquals("gemini-3.5-flash-lite", remoteState.effectiveFallbackModel)
        assertEquals(EndpointSourceTier.BUILT_IN_DEFAULT, remoteState.fallbackSource)
        assertEquals("gemini-4-pro-image", remoteState.effectiveImageModel)
        assertEquals(EndpointSourceTier.REMOTE_CONFIG, remoteState.imageSource)

        // 4. Layer (a): Local user override takes top priority over both Remote Config and Built-in Default
        val userOverrideState = AiModelEndpointConfig.resolveEndpoints(
            userPrimary = "gemini-6-ultra",
            userFallback = "  ",
            userImage = "models/gemini-nano-banana-3.0",
            remoteValues = mapOf(
                AiModelEndpointConfig.RC_KEY_PRIMARY_MODEL to "gemini-5-hydrogen",
                AiModelEndpointConfig.RC_KEY_FALLBACK_MODEL to "gemini-4.5-flash-lite",
                AiModelEndpointConfig.RC_KEY_IMAGE_MODEL to "gemini-4-pro-image"
            )
        )
        assertEquals("gemini-6-ultra", userOverrideState.effectivePrimaryModel)
        assertEquals(EndpointSourceTier.USER_OVERRIDE, userOverrideState.primarySource)
        assertEquals("gemini-4.5-flash-lite", userOverrideState.effectiveFallbackModel)
        assertEquals(EndpointSourceTier.REMOTE_CONFIG, userOverrideState.fallbackSource)
        assertEquals("gemini-nano-banana-3.0", userOverrideState.effectiveImageModel)
        assertEquals(EndpointSourceTier.USER_OVERRIDE, userOverrideState.imageSource)
        assertTrue(userOverrideState.hasAnyUserOverride)

        // 5. ThinkingLevel compatibility guard
        assertEquals(ThinkingLevel.LOW, AiModelEndpointConfig.resolveSafeThinkingLevel("gemini-4-hydrogen"))
        assertEquals(ThinkingLevel.MINIMAL, AiModelEndpointConfig.resolveSafeThinkingLevel("gemini-3.5-flash-lite"))
        assertEquals(ThinkingLevel.LOW, AiModelEndpointConfig.resolveSafeThinkingLevel("gemini-5-pro"))
    }

    @Test
    fun `empirical state machine transitions from zero factory prior to pure batch 1 then cumulative batch 2 and resets`() {
        // 1. All 15 built-in presets and initial source profiles start at 0 real user samples
        val builtIns = CuratedCameraProfiles.builtInTargetProfiles()
        assertTrue("All 15 factory presets must start at referenceSampleCount=0", builtIns.all { it.referenceSampleCount == 0 })
        val initialSrc = CuratedCameraProfiles.createInitialInternalSourceProfile()
        assertEquals(0, initialSrc.sampleCount)

        val (oldWZero, _) = BatchCalibrationAggregator.computeCumulativeBlendWeights(
            previousSampleCount = 0,
            addedBatchCount = 5,
            hasAiDistillation = false
        )
        assertEquals(0f, oldWZero, 1e-5f)

        // 2. SourceSensorDna: 0 samples -> Batch 1 (100% pure empirical) -> Batch 2 (cumulative) -> Reset (0 samples)
        val dummyExif = ExifInspectionResult(
            make = "Xiaomi",
            model = "OEM device",
            software = "G-ColorLab Locked-ISP",
            exifSignatureKey = CuratedCameraProfiles.INTERNAL_PIPELINE_KEY,
            displaySourceLabel = "Kamera Internal G-ColorLab",
            focalLength35mm = 26,
            subLens = SubLensCategory.MAIN_WIDE,
            fNumber = 1.59f,
            iso = 100,
            shutterSpeed = "1/250s",
            detectedLighting = LightingBucket.DAYLIGHT,
            isInternalLockedPipeline = true
        )
        fun makeStats(meanB: Float, hfSharp: Float, meanL: Float = 0.52f, stdL: Float = 0.22f): ImageOpticalStats {
            return ImageOpticalStats(
                oklabMeanL = meanL,
                oklabStdL = stdL,
                oklabMeanA = 0.010f,
                oklabStdA = 0.030f,
                oklabMeanB = meanB,
                oklabStdB = 0.035f,
                quantileP05 = 0.06f,
                quantileP25 = 0.28f,
                quantileP50 = meanL,
                quantileP75 = 0.74f,
                quantileP95 = 0.92f,
                hfSharpnessIndex = hfSharp,
                mfPopIndex = 0.50f,
                shadowSmoothness = 0.36f,
                haloOvershootIndex = 0.44f,
                microVarianceDeficit = 0.30f
            )
        }

        // Batch 1 (4 photos): meanB=0.116 -> measuredWbTemp = +0.10f, hfSharp = 0.74f
        val srcBatch1 = GColorLabRepository.mergeSourceBatchPure(
            existing = initialSrc,
            canonicalSig = CuratedCameraProfiles.INTERNAL_PIPELINE_KEY,
            displayLabel = initialSrc.profileName,
            isInternalPipeline = true,
            sampleStats = List(4) { dummyExif to makeStats(meanB = 0.116f, hfSharp = 0.74f) },
            aiResult = null
        )
        assertEquals(4, srcBatch1.sampleCount)
        assertEquals("First batch must be 100% pure empirical without 0.01f factory prior dilution", 0.10f, srcBatch1.wbTempBias, 1e-4f)
        assertEquals(0.74f, srcBatch1.digitalOversharpenIndex, 1e-4f)

        // Batch 2 (4 photos): meanB=0.016 -> measuredWbTemp = 0.00f, hfSharp = 0.34f -> cumulative 50/50 blend!
        val srcBatch2 = GColorLabRepository.mergeSourceBatchPure(
            existing = srcBatch1,
            canonicalSig = CuratedCameraProfiles.INTERNAL_PIPELINE_KEY,
            displayLabel = initialSrc.profileName,
            isInternalPipeline = true,
            sampleStats = List(4) { dummyExif to makeStats(meanB = 0.016f, hfSharp = 0.34f) },
            aiResult = null
        )
        assertEquals(8, srcBatch2.sampleCount)
        assertEquals(0.05f, srcBatch2.wbTempBias, 1e-4f)
        assertEquals(0.54f, srcBatch2.digitalOversharpenIndex, 1e-4f)

        // Reset Source to Factory Calibration -> restores sampleCount=0 and factory wbTempBias=0.01f
        val srcReset = GColorLabRepository.resetSourceToFactoryPure(srcBatch2)
        assertEquals(0, srcReset.sampleCount)
        assertEquals(initialSrc.wbTempBias, srcReset.wbTempBias, 1e-4f)
        assertEquals(initialSrc.digitalOversharpenIndex, srcReset.digitalOversharpenIndex, 1e-4f)

        // 3. TargetCameraDna: Custom Slot Creation + Built-in Preset 0 -> Pure Batch 1 -> Cumulative Batch 2 -> Factory Reset
        val newSlot = GColorLabRepository.createCustomTargetSlotPure(
            name = "Nikon FM2 Portra",
            brandSystem = CameraBrandSystem.KODAK,
            textureType = SensorTextureType.KODAK_PORTRA_TGRAIN,
            isMonochrome = false,
            explicitId = "custom_slot_fm2"
        )
        assertFalse(newSlot.isBuiltIn)
        assertFalse(newSlot.isCustomRecipe)
        assertEquals(0, newSlot.referenceSampleCount)

        val portraFactory = CuratedCameraProfiles.findBuiltInTargetById("kodak_portra_400")!!
        assertEquals(0, portraFactory.referenceSampleCount)

        val tgtBatch1 = GColorLabRepository.mergeTargetBatchPure(
            existing = portraFactory,
            customName = "",
            brandSystem = CameraBrandSystem.KODAK,
            statsList = List(3) { makeStats(meanB = 0.032f, hfSharp = 0.40f, meanL = 0.62f, stdL = 0.18f) },
            aiResult = null
        )
        assertEquals(3, tgtBatch1.referenceSampleCount)
        assertTrue("Built-in flag must stay protected", tgtBatch1.isBuiltIn)
        assertTrue("Batch 1 must replace factory gamma empirically", abs(tgtBatch1.midtoneGamma - portraFactory.midtoneGamma) > 0.01f)

        val tgtBatch2 = GColorLabRepository.mergeTargetBatchPure(
            existing = tgtBatch1,
            customName = "",
            brandSystem = CameraBrandSystem.KODAK,
            statsList = List(3) { makeStats(meanB = 0.012f, hfSharp = 0.40f, meanL = 0.38f, stdL = 0.28f) },
            aiResult = null
        )
        assertEquals(6, tgtBatch2.referenceSampleCount)
        assertTrue(
            "Batch 2 meanL must sit cumulatively between Batch 1 and Batch 2",
            tgtBatch2.oklabMeanL < tgtBatch1.oklabMeanL - 0.01f
        )

        val tgtReset = GColorLabRepository.resetTargetToFactoryPure(tgtBatch2)
        assertEquals(0, tgtReset.referenceSampleCount)
        assertEquals(portraFactory.midtoneGamma, tgtReset.midtoneGamma, 1e-5f)
        assertEquals(portraFactory.shadowHslJson, tgtReset.shadowHslJson)
    }

    @Test
    fun `cube lut exporter generates 35937 valid 33x33x33 rgb entries in blue outer green middle red inner order`() {
        val srcDna = CuratedCameraProfiles.createInitialInternalSourceProfile()
        val leicaM11 = CuratedCameraProfiles.findBuiltInTargetById("leica_m11_classic")!!

        // 1. Identity LUT check (intensity = 0f) proves exact Blue-outer -> Green-middle -> Red-inner lattice order
        val identityLut = CubeLutExporter.generateCubeLutContent(
            sourceDna = srcDna,
            targetDna = leicaM11,
            sliders = EditSliders(intensity = 0f),
            gridSize = 33
        )
        val idLines = identityLut.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        assertTrue(idLines.any { it == "LUT_3D_SIZE 33" })
        assertTrue(idLines.any { it == "DOMAIN_MIN 0.0 0.0 0.0" })
        assertTrue(idLines.any { it == "DOMAIN_MAX 1.0 1.0 1.0" })

        val idDataLines = idLines.filter { it[0].isDigit() }
        assertEquals("33^3 must equal 35,937 RGB lines", 35_937, idDataLines.size)

        // Index [32] => (r=32, g=0, b=0) -> Pure Red = 1 0 0 (Red inner loop varies fastest!)
        assertEquals("1.000000 0.000000 0.000000", idDataLines[32])
        // Index [32 * 33 = 1056] => (r=0, g=32, b=0) -> Pure Green = 0 1 0 (Green middle loop!)
        assertEquals("0.000000 1.000000 0.000000", idDataLines[32 * 33])
        // Index [32 * 33 * 33 = 34848] => (r=0, g=0, b=32) -> Pure Blue = 0 0 1 (Blue outer loop!)
        assertEquals("0.000000 0.000000 1.000000", idDataLines[32 * 33 * 33])

        // 2. Full-strength optical grading LUT check: all 35,937 RGB triplets finite and within [0.0..1.0]
        val gradedLut = CubeLutExporter.generateCubeLutContent(
            sourceDna = srcDna,
            targetDna = leicaM11,
            sliders = EditSliders(intensity = 1.0f, skinToneLock = 0.85f),
            gridSize = 33
        )
        val gradedData = gradedLut.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it[0].isDigit() }
            .toList()
        assertEquals(35_937, gradedData.size)
        for (row in gradedData) {
            val parts = row.split(' ')
            assertEquals(3, parts.size)
            for (token in parts) {
                val v = token.toFloat()
                assertTrue("Expected LUT value in [0..1], got $v", v.isFinite() && v in 0.0f..1.0f)
            }
        }
    }

    @Test
    fun `panorama carousel exporter slices 65_24 into 2 to 4 seamless 4_5 frames plus obsidian matte summary slide`() {
        // 1. Native 65:24 XPan panorama (6500x2400) -> 3 seamless 4:5 slides + 1 Obsidian Matte summary slide
        val xpanGeom = PanoramaCarouselExporter.computeCarouselGeometry(6500, 2400)
        assertTrue(xpanGeom.slideCount in 2..4)
        assertEquals(3, xpanGeom.slideCount)
        assertEquals(4, xpanGeom.totalOutputSlideCount)
        assertEquals("Slide aspect must be exact 4:5", xpanGeom.slideWidth * 5, xpanGeom.slideHeight * 4)

        for (i in 0 until xpanGeom.slideRectsInSource.size - 1) {
            val cur = xpanGeom.slideRectsInSource[i]
            val next = xpanGeom.slideRectsInSource[i + 1]
            assertEquals("Zero-pixel horizontal seam required between slide $i and ${i + 1}", cur.right, next.left)
            assertEquals(cur.top, next.top)
            assertEquals(cur.height, next.height)
        }

        // Summary slide must be exact 4:5 on Obsidian Matte (#0B0C0E)
        assertEquals(0xFF0B0C0E.toInt(), xpanGeom.summaryBackgroundArgb)
        assertEquals(xpanGeom.summaryWidth * 5, xpanGeom.summaryHeight * 4)
        assertTrue(xpanGeom.summaryPanoDestRect.left > 0)
        assertTrue(xpanGeom.summaryPanoDestRect.right < xpanGeom.summaryWidth)

        // 2. Standard 4:3 sensor frame (4000x3000) automatically center-crops to 65:24 and slices cleanly
        val croppedGeom = PanoramaCarouselExporter.computeCarouselGeometry(4000, 3000)
        assertTrue(croppedGeom.slideCount in 2..4)
        assertEquals(croppedGeom.slideWidth * 5, croppedGeom.slideHeight * 4)
        val croppedAspect = croppedGeom.panoCropRect.width.toFloat() / croppedGeom.panoCropRect.height.toFloat()
        assertEquals(65f / 24f, croppedAspect, 0.01f)

        // 3. Ultra-wide 32:9 panorama (7680x2160) caps cleanly at 4 seamless 4:5 slides
        val ultraPanoGeom = PanoramaCarouselExporter.computeCarouselGeometry(7680, 2160)
        assertEquals(4, ultraPanoGeom.slideCount)
        assertEquals(ultraPanoGeom.slideWidth * 5, ultraPanoGeom.slideHeight * 4)
    }

    @Test
    fun `share intent validator enforces image content scheme and blocks file traversal and own package paths`() {
        val pkg = "com.aistudio.gcolorlab.rxmvtq"
        val privDirs = listOf(
            "/data/user/0/$pkg/cache",
            "/data/user/0/$pkg/files",
            "/storage/emulated/0/Android/data/$pkg/cache"
        )

        // Valid external MediaStore & Google Photos content:// image URIs must be accepted
        assertTrue(
            ShareIntentValidator.isSafeExternalImageUriStrings(
                intentMimeType = "image/jpeg",
                scheme = "content",
                authority = "media",
                rawPath = "/external/images/media/10492",
                appPackageName = pkg,
                privateDirPaths = privDirs
            )
        )
        assertTrue(
            ShareIntentValidator.isSafeExternalImageUriStrings(
                intentMimeType = "image/*",
                scheme = "content",
                authority = "com.google.android.apps.photos.contentprovider",
                rawPath = "/0/1/content%3A%2F%2Fmedia%2Fexternal%2Fimages%2Fmedia%2F88/ORIGINAL/NONE/123",
                appPackageName = pkg,
                privateDirPaths = privDirs
            )
        )

        // Reject file:// scheme, http:// scheme, and non-image MIME types
        assertFalse(
            ShareIntentValidator.isSafeExternalImageUriStrings(
                intentMimeType = "image/jpeg",
                scheme = "file",
                authority = "",
                rawPath = "/sdcard/DCIM/Camera/IMG_001.jpg",
                appPackageName = pkg,
                privateDirPaths = privDirs
            )
        )
        assertFalse(
            ShareIntentValidator.isSafeExternalImageUriStrings(
                intentMimeType = "text/plain",
                scheme = "content",
                authority = "media",
                rawPath = "/external/images/media/10492",
                appPackageName = pkg,
                privateDirPaths = privDirs
            )
        )

        // Reject Confused-Deputy URIs pointing to own package authority, internal dirs, or .. traversal
        assertFalse(
            ShareIntentValidator.isSafeExternalImageUriStrings(
                intentMimeType = "image/jpeg",
                scheme = "content",
                authority = "$pkg.fileprovider",
                rawPath = "/cache/temp_master.jpg",
                appPackageName = pkg,
                privateDirPaths = privDirs
            )
        )
        assertFalse(
            ShareIntentValidator.isSafeExternalImageUriStrings(
                intentMimeType = "image/jpeg",
                scheme = "content",
                authority = "evil.external.provider",
                rawPath = "/images/%2e%2e/%2e%2e/data/data/$pkg/shared_prefs/gcolorlab_ai_endpoints.xml",
                appPackageName = pkg,
                privateDirPaths = privDirs
            )
        )
        assertFalse(
            ShareIntentValidator.isSafeExternalImageUriStrings(
                intentMimeType = "image/png",
                scheme = "content",
                authority = "evil.external.provider",
                rawPath = "/data/user/0/$pkg/files/vault.json",
                appPackageName = pkg,
                privateDirPaths = privDirs
            )
        )

        // Cap batch strictly at 50 URIs
        val eightyItems = (1..80).map { "content://media/external/images/media/$it" }
        val capped = ShareIntentValidator.capSafeBatch(eightyItems)
        assertEquals(50, capped.size)
    }

    @Test
    fun `native camera2 probing math resolves hidden system id 2 ultra wide 1x pixel binned and 2x crop without 50mp lag`() {
        assertEquals(15, DirectCamera2Math.MAX_PROBING_CAMERA_ID)
        assertEquals(4656, DirectCamera2Math.MAX_AUTO_BINNED_JPEG_EDGE_PX)
        assertEquals(1920, DirectCamera2Math.MAX_PREVIEW_STREAM_EDGE_PX)

        // Exact 35mm-equivalent geometry: focalMm * 43.2666f / hypot(sensorW, sensorH)
        val mainEq35 = DirectCamera2Math.computeExact35mmEquivalent(4.94f, 6.40f, 4.80f) // ~26.71mm
        val hiddenUwEq35 = DirectCamera2Math.computeExact35mmEquivalent(1.65f, 3.67f, 2.76f) // ~15.55mm
        val frontEq35 = DirectCamera2Math.computeExact35mmEquivalent(2.48f, 3.60f, 2.70f) // ~23.84mm
        assertTrue("Main 1x eq35mm must sit in 22..35mm, got $mainEq35", mainEq35 in 22.0f..35.0f)
        assertTrue("Hidden ID=2 Ultra-Wide eq35mm must be < 21.0mm, got $hiddenUwEq35", hiddenUwEq35 < 21.0f)

        val rig = DirectCamera2Math.buildDirectCamera2Rig(
            specs = listOf(
                // System ID "0": 50MP Sony IMX882 (binned default 4096x3072; 8192x6144 must be ignored automatically)
                DirectCamera2Math.NativeCamera2SensorSpec(
                    cameraId = "0",
                    lensFacing = DirectCamera2Math.FACING_BACK,
                    focalMm = 4.94f,
                    eq35mm = mainEq35,
                    fNumber = 1.59f,
                    sensorWidthMm = 6.40f,
                    sensorHeightMm = 4.80f,
                    activeArrayWidthPx = 8192,
                    activeArrayHeightPx = 6144,
                    standardJpegSizes = listOf(
                        DirectCamera2Math.PixelSize(8192, 6144),
                        DirectCamera2Math.PixelSize(4096, 3072),
                        DirectCamera2Math.PixelSize(4096, 2304),
                        DirectCamera2Math.PixelSize(1920, 1080)
                    ),
                    previewSizes = listOf(
                        DirectCamera2Math.PixelSize(3840, 2160),
                        DirectCamera2Math.PixelSize(1920, 1440),
                        DirectCamera2Math.PixelSize(1440, 1080)
                    )
                ),
                // System ID "1": Front sensor (binned default 2592x1944)
                DirectCamera2Math.NativeCamera2SensorSpec(
                    cameraId = "1",
                    lensFacing = DirectCamera2Math.FACING_FRONT,
                    focalMm = 2.48f,
                    eq35mm = frontEq35,
                    fNumber = 2.20f,
                    sensorWidthMm = 3.60f,
                    sensorHeightMm = 2.70f,
                    activeArrayWidthPx = 5184,
                    activeArrayHeightPx = 3880,
                    sensorOrientationDeg = 270,
                    standardJpegSizes = listOf(
                        DirectCamera2Math.PixelSize(5184, 3880),
                        DirectCamera2Math.PixelSize(2592, 1944),
                        DirectCamera2Math.PixelSize(1920, 1080)
                    ),
                    previewSizes = listOf(
                        DirectCamera2Math.PixelSize(1440, 1080),
                        DirectCamera2Math.PixelSize(1280, 720)
                    )
                ),
                // System ID "2": Hidden Ultra-Wide 8MP (1.65mm f/2.2, 3280x2464) discovered via direct ID 0..15 probing!
                DirectCamera2Math.NativeCamera2SensorSpec(
                    cameraId = "2",
                    lensFacing = DirectCamera2Math.FACING_BACK,
                    focalMm = 1.65f,
                    eq35mm = hiddenUwEq35,
                    fNumber = 2.20f,
                    sensorWidthMm = 3.67f,
                    sensorHeightMm = 2.76f,
                    activeArrayWidthPx = 3280,
                    activeArrayHeightPx = 2464,
                    standardJpegSizes = listOf(
                        DirectCamera2Math.PixelSize(3280, 2464),
                        DirectCamera2Math.PixelSize(3280, 1848),
                        DirectCamera2Math.PixelSize(1920, 1440)
                    ),
                    previewSizes = listOf(
                        DirectCamera2Math.PixelSize(1920, 1440),
                        DirectCamera2Math.PixelSize(1280, 960)
                    )
                )
            )
        )

        val uwOpt = rig.resolveOption(DirectCamera2Math.FACING_BACK, "0.6x")
        assertEquals("0.6x", uwOpt.key)
        assertEquals("2", uwOpt.targetCameraId)
        assertEquals(SubLensCategory.ULTRA_WIDE, uwOpt.subLensCategory)
        assertEquals(3280, uwOpt.captureSize.width)
        assertEquals(2464, uwOpt.captureSize.height)
        assertTrue(uwOpt.previewSize.longestEdge <= 1920)

        val mainOpt = rig.resolveOption(DirectCamera2Math.FACING_BACK, "1x")
        assertEquals("1x", mainOpt.key)
        assertEquals("0", mainOpt.targetCameraId)
        assertEquals(SubLensCategory.MAIN_WIDE, mainOpt.subLensCategory)
        assertEquals("Automatic pixel-binned capture must pick 4096x3072 and skip 8192x6144", 4096, mainOpt.captureSize.width)
        assertEquals(3072, mainOpt.captureSize.height)
        assertEquals(1920, mainOpt.previewSize.width)
        assertEquals(1440, mainOpt.previewSize.height)

        val crop2xOpt = rig.resolveOption(DirectCamera2Math.FACING_BACK, "2x")
        assertEquals("2x", crop2xOpt.key)
        assertEquals("0", crop2xOpt.targetCameraId)
        assertEquals(SubLensCategory.INSENSOR_CROP_2X, crop2xOpt.subLensCategory)
        assertEquals(2.0f, crop2xOpt.zoomRatio, 1e-4f)
        assertTrue(crop2xOpt.focal35mmRounded in 50..56)

        val frontOpt = rig.resolveOption(DirectCamera2Math.FACING_FRONT, "1x")
        assertEquals("1", frontOpt.targetCameraId)
        assertEquals(2592, frontOpt.captureSize.width)
        assertEquals(1944, frontOpt.captureSize.height)

        // < API 30 SCALER_CROP_REGION 50% center window for 2.0x zoom
        val centerCrop2x = DirectCamera2Math.computeCenterCropRegion(0, 0, 4096, 3072, 2.0f)
        assertEquals(2048, centerCrop2x.width)
        assertEquals(1536, centerCrop2x.height)
        assertEquals(1024, centerCrop2x.left)
        assertEquals(768, centerCrop2x.top)

        // Accurate JPEG_ORIENTATION across back (90°) and front (270°) sensors
        assertEquals(90, DirectCamera2Math.computeJpegOrientation(90, isFrontFacing = false, surfaceRotationDegrees = 0))
        assertEquals(0, DirectCamera2Math.computeJpegOrientation(90, isFrontFacing = false, surfaceRotationDegrees = 90))
        assertEquals(270, DirectCamera2Math.computeJpegOrientation(270, isFrontFacing = true, surfaceRotationDegrees = 0))
    }

    @Test
    fun `dual resolution slider drag downscales to 840px and visual lossless jpeg defaults to 92 percent`() {
        // 1. Visual-Lossless JPEG Export Compression default = 92% + 85% / 92% / 98% options
        assertEquals(ExportJpegQuality.IDEAL_92, ExportJpegQuality.DEFAULT)
        assertEquals(92, ExportJpegQuality.DEFAULT.quality)
        assertEquals("Ringkas 85%", ExportJpegQuality.COMPACT_85.settingsLabel)
        assertEquals("Ideal 92% [Default]", ExportJpegQuality.IDEAL_92.settingsLabel)
        assertEquals("Master Cetak 98%", ExportJpegQuality.MASTER_98.settingsLabel)
        assertEquals(ExportJpegQuality.COMPACT_85, ExportJpegQuality.fromQualityInt(85))
        assertEquals(ExportJpegQuality.IDEAL_92, ExportJpegQuality.fromQualityInt(92))
        assertEquals(ExportJpegQuality.MASTER_98, ExportJpegQuality.fromQualityInt(98))

        // 2. Dual-Resolution Interactive Slider Drag constants & proportional scaling
        assertEquals(840, GColorLabViewModel.DRAG_PREVIEW_MAX_EDGE_PX)
        assertEquals(1600, GColorLabViewModel.SHARP_PREVIEW_MAX_EDGE_PX)
        assertEquals(120L, GColorLabViewModel.SLIDER_SETTLE_DELAY_MS)

        val (dragW, dragH) = GColorLabViewModel.computeDownscaledDimensions(1600, 1200, 840)
        assertEquals(840, dragW)
        assertEquals(630, dragH)

        val (smallW, smallH) = GColorLabViewModel.computeDownscaledDimensions(720, 540, 840)
        assertEquals(720, smallW)
        assertEquals(540, smallH)
    }

    @Test
    fun `source dna hygiene filter rejects gcolorlab graded photos and exifless screenshots while cube lut stays pure d65`() {
        // 1. Reject already-graded G-ColorLab exports to prevent self-feedback loops
        val gradedExif = ExifInspectionResult(
            make = "Xiaomi",
            model = "OEM device",
            software = "G-ColorLab • Leica M11 Classic",
            exifSignatureKey = "xiaomi_oem_device_stock",
            displaySourceLabel = "Xiaomi OEM device (Stock ISP)",
            focalLength35mm = 26,
            subLens = SubLensCategory.MAIN_WIDE,
            fNumber = 1.59f,
            iso = 100,
            shutterSpeed = "1/250s",
            detectedLighting = LightingBucket.DAYLIGHT,
            isInternalLockedPipeline = false,
            rawExposureTimeSec = "0.004",
            hasRawCameraMakeOrModel = true
        )
        assertEquals(
            GColorLabRepository.SourceSampleVerdict.REJECTED_GCOLORLAB_GRADED,
            GColorLabRepository.validateSourceCalibrationSample(gradedExif, allowInternalCapture = false)
        )

        // 2. Reject non-camera screenshots / chat downloads lacking both Make/Model and ExposureTime
        val screenshotExif = ExifInspectionResult(
            make = "Xiaomi",
            model = "OEM device",
            software = "",
            exifSignatureKey = "xiaomi_oem_device_stock",
            displaySourceLabel = "Xiaomi OEM device (Stock ISP)",
            focalLength35mm = 26,
            subLens = SubLensCategory.MAIN_WIDE,
            fNumber = 1.8f,
            iso = 100,
            shutterSpeed = "1/125s",
            detectedLighting = LightingBucket.DAYLIGHT,
            isInternalLockedPipeline = false,
            rawExposureTimeSec = "",
            hasRawCameraMakeOrModel = false
        )
        assertEquals(
            GColorLabRepository.SourceSampleVerdict.REJECTED_MISSING_CAMERA_EXIF,
            GColorLabRepository.validateSourceCalibrationSample(screenshotExif, allowInternalCapture = false)
        )

        // 3. Accept authentic camera photos from Gallery & live internal calibration captures
        val authenticCameraExif = gradedExif.copy(software = "OS1.0.9.0.UNPMIXM")
        assertEquals(
            GColorLabRepository.SourceSampleVerdict.ACCEPTED,
            GColorLabRepository.validateSourceCalibrationSample(authenticCameraExif, allowInternalCapture = false)
        )
        val liveInternalShot = gradedExif.copy(
            software = "G-ColorLab Locked-ISP",
            isInternalLockedPipeline = true
        )
        assertEquals(
            GColorLabRepository.SourceSampleVerdict.ACCEPTED,
            GColorLabRepository.validateSourceCalibrationSample(liveInternalShot, allowInternalCapture = true)
        )

        // 4. Optional Custom Gemini API Key sanitization & isolated endpoint resolution
        assertNull(AiModelEndpointConfig.sanitizeApiKey(null))
        assertNull(AiModelEndpointConfig.sanitizeApiKey("short_key"))
        assertNull(AiModelEndpointConfig.sanitizeApiKey("bad key with spaces 1234567890"))
        assertEquals(
            "AIzaSyTestKey_Valid1234567890",
            AiModelEndpointConfig.sanitizeApiKey("  AIzaSyTestKey_Valid1234567890  ")
        )
        val stateWithCustomKey = AiModelEndpointConfig.resolveEndpoints(
            userPrimary = null,
            userFallback = null,
            userImage = null,
            remoteValues = emptyMap(),
            userApiKey = "AIzaSyTestKey_Valid1234567890"
        )
        assertTrue(stateWithCustomKey.hasCustomApiKey)
        assertTrue(stateWithCustomKey.hasAnyUserOverride)

        // 5. .cube 3D LUT evaluates strictly at pure neutral D65 white-point regardless of photo lighting EXIF
        val srcDna = CuratedCameraProfiles.createInitialInternalSourceProfile()
        val portra = CuratedCameraProfiles.findBuiltInTargetById("kodak_portra_400")!!
        val warmNightExif = authenticCameraExif.copy(
            iso = 3200,
            detectedLighting = LightingBucket.WARM_INDOOR,
            subLens = SubLensCategory.ULTRA_WIDE
        )
        val lutWithNullExif = CubeLutExporter.generateCubeLutContent(
            sourceDna = srcDna,
            targetDna = portra,
            sliders = EditSliders(),
            exifInfo = null,
            gridSize = 9
        )
        val lutWithWarmExif = CubeLutExporter.generateCubeLutContent(
            sourceDna = srcDna,
            targetDna = portra,
            sliders = EditSliders(),
            exifInfo = warmNightExif,
            gridSize = 9
        )
        assertEquals(
            "Exported .cube LUT must stay invariant to single-photo ambient EXIF (pure D65)",
            lutWithNullExif,
            lutWithWarmExif
        )
    }

    @Test
    fun `small sample confidence ramp damps 1 to 7 samples smoothly and hits 100 percent pure empirical at 8 samples`() {
        // 1. Confidence curve: 0 samples = 1.0 (factory default), 1..7 = linear ramp toward neutral baseline, >= 8 = 1.0 (100% pure empirical)
        assertEquals(1.0f, GColorLabRepository.computeSourceEmpiricalConfidence(0), 1e-5f)
        assertEquals(0.125f, GColorLabRepository.computeSourceEmpiricalConfidence(1), 1e-5f)
        assertEquals(0.50f, GColorLabRepository.computeSourceEmpiricalConfidence(4), 1e-5f)
        assertEquals(0.875f, GColorLabRepository.computeSourceEmpiricalConfidence(7), 1e-5f)
        assertEquals(1.0f, GColorLabRepository.computeSourceEmpiricalConfidence(8), 1e-5f)
        assertEquals(1.0f, GColorLabRepository.computeSourceEmpiricalConfidence(32), 1e-5f)

        val extremeSingleSample = CuratedCameraProfiles.createInitialInternalSourceProfile().copy(
            sampleCount = 1,
            wbTempBias = 0.16f,
            wbTintBias = -0.12f,
            skinBiasDeltaL = 0.08f
        )
        val damped1 = GColorLabRepository.applySmallSampleConfidenceRamp(extremeSingleSample)
        assertEquals("1-sample sunset outlier must be damped to 12.5% WB shift", 0.02f, damped1.wbTempBias, 1e-4f)
        assertEquals(-0.015f, damped1.wbTintBias, 1e-4f)
        assertEquals(0.01f, damped1.skinBiasDeltaL, 1e-4f)

        val mature8Samples = extremeSingleSample.copy(sampleCount = 8)
        val undamped8 = GColorLabRepository.applySmallSampleConfidenceRamp(mature8Samples)
        assertEquals("At >= 8 samples, empirical WB shift must reach 100% full strength", 0.16f, undamped8.wbTempBias, 1e-5f)
        assertEquals(-0.12f, undamped8.wbTintBias, 1e-5f)
        assertEquals(0.08f, undamped8.skinBiasDeltaL, 1e-5f)

        // Verify SixStageOpticalEngine.resolveOpticalParams honors the confidence ramp automatically
        val target = CuratedCameraProfiles.findBuiltInTargetById("leica_m11_classic")!!
        val params1 = SixStageOpticalEngine.resolveOpticalParams(
            width = 640, height = 480, sourceDna = extremeSingleSample, targetDna = target,
            sliders = EditSliders(warmthBias = 0f), exifInfo = null, taste = null, capabilities = null, preferGpu = false
        )
        val params8 = SixStageOpticalEngine.resolveOpticalParams(
            width = 640, height = 480, sourceDna = mature8Samples, targetDna = target,
            sliders = EditSliders(warmthBias = 0f), exifInfo = null, taste = null, capabilities = null, preferGpu = false
        )
        assertTrue(abs(params8.rGain - 1f) > abs(params1.rGain - 1f) * 4f)
        assertTrue(abs(params8.bGain - 1f) > abs(params1.bGain - 1f) * 4f)

        // 2. OEM device Fixed-Focus AF Guard (ID=2 IMX355 0.6x & ID=1 OV20B Front have minFocusDistance=0.0f)
        assertFalse(
            "Fixed-focus 0.6x / Front lens (0.0 diopters) must NEVER fire AF_TRIGGER_START",
            DirectCamera2Math.shouldTriggerAfOnTap(minimumFocusDistanceDiopters = 0.0f, availableAfModes = intArrayOf(0, 1, 4))
        )
        assertTrue(
            "Variable-focus Main 1x IMX882 (10.0 diopters) must fire AF_TRIGGER_START + AE",
            DirectCamera2Math.shouldTriggerAfOnTap(minimumFocusDistanceDiopters = 10.0f, availableAfModes = intArrayOf(0, 1, 4))
        )

        // 3. Physical gravity OrientationEventListener JPEG_ORIENTATION across portrait & landscape holds
        assertEquals(90, DirectCamera2Math.computeJpegOrientationFromDeviceGravity(90, isFrontFacing = false, deviceGravityDegrees = 0))
        assertEquals(180, DirectCamera2Math.computeJpegOrientationFromDeviceGravity(90, isFrontFacing = false, deviceGravityDegrees = 90))
        assertEquals(0, DirectCamera2Math.computeJpegOrientationFromDeviceGravity(90, isFrontFacing = false, deviceGravityDegrees = 270))
        assertEquals(270, DirectCamera2Math.computeJpegOrientationFromDeviceGravity(270, isFrontFacing = true, deviceGravityDegrees = 0))
        assertEquals(180, DirectCamera2Math.computeJpegOrientationFromDeviceGravity(270, isFrontFacing = true, deviceGravityDegrees = 90))

        // 4. 2x In-Sensor Crop EXIF roundtrip via DigitalZoomRatio = 2.0
        assertEquals(
            SubLensCategory.INSENSOR_CROP_2X,
            ExifAndVaultManager.classifySubLens(focal35mm = 26, rawFocalMm = 4.94f, fNumber = 1.59f, digitalZoomRatio = 2.0f)
        )
    }

    @Test
    fun `cpu 512px tile ceiling 64px overlap clamping and gainmap crop rect prevent seam artifacts and coordinate shifts`() {
        // 1. Verify hard constants: CPU padded tile <= 512px and halo/vignette overlap >= 64px
        assertEquals(512, SixStageOpticalEngine.CPU_MAX_TILE_SIDE_PX)
        assertEquals(64, SixStageOpticalEngine.MIN_HALO_TILE_OVERLAP_PX)

        val fullW = 2000
        val fullH = 1500
        val tiles = SixStageOpticalEngine.computeTileSpecs(
            fullW = fullW,
            fullH = fullH,
            maxTileSide = SixStageOpticalEngine.CPU_MAX_TILE_SIDE_PX,
            overlapPx = SixStageOpticalEngine.MIN_HALO_TILE_OVERLAP_PX
        )
        assertTrue(tiles.size >= 12)

        var totalCoveredArea = 0L
        for (t in tiles) {
            assertTrue("CPU padded tile width must never exceed 512px, got ${t.tileW}", t.tileW in 1..512)
            assertTrue("CPU padded tile height must never exceed 512px, got ${t.tileH}", t.tileH in 1..512)
            assertTrue("Padded left bound must clamp >= 0", t.padX0 in 0 until fullW)
            assertTrue("Padded top bound must clamp >= 0", t.padY0 in 0 until fullH)
            assertTrue("Padded right bound must clamp <= fullW", t.padX0 + t.tileW <= fullW)
            assertTrue("Padded bottom bound must clamp <= fullH", t.padY0 + t.tileH <= fullH)
            assertEquals("Exact core X offset inside padded buffer", t.coreX0 - t.padX0, t.cropOffsetX)
            assertEquals("Exact core Y offset inside padded buffer", t.coreY0 - t.padY0, t.cropOffsetY)
            if (t.coreX0 > 0) assertEquals(64, t.cropOffsetX)
            if (t.coreY0 > 0) assertEquals(64, t.cropOffsetY)
            totalCoveredArea += t.coreW.toLong() * t.coreH.toLong()
        }
        assertEquals("Core tiles must partition fullW x fullH with zero gaps and zero overlaps", fullW.toLong() * fullH.toLong(), totalCoveredArea)

        // 2. End-to-end zero-shift & seam-free verification between full-frame CPU render and tiled+64px-padded render
        val synthW = 360
        val synthH = 300
        val fullPixels = IntArray(synthW * synthH) { idx ->
            val x = idx % synthW
            val y = idx / synthW
            val r = ((x * 255) / synthW).coerceIn(0, 255)
            val g = ((y * 255) / synthH).coerceIn(0, 255)
            val b = if ((x / 24 + y / 24) % 2 == 0) 220 else 45
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val srcDna = CuratedCameraProfiles.createInitialInternalSourceProfile()
        val tgtDna = CuratedCameraProfiles.findBuiltInTargetById("kodak_portra_400")!!
        val params = SixStageOpticalEngine.resolveOpticalParams(
            width = synthW,
            height = synthH,
            sourceDna = srcDna,
            targetDna = tgtDna,
            sliders = EditSliders(lensFalloff = 0.35f, emulsionHalation = 0.35f, microTextureGrain = 0.30f),
            exifInfo = null,
            taste = null,
            capabilities = null,
            preferGpu = false
        )
        assertTrue("Effective overlap in OpticalParams must be >= 64px", params.effectiveOverlapPx >= 64)

        val singlePassOut = SixStageOpticalEngine.processArgbPixelsCpu(
            pixels = fullPixels.copyOf(),
            tileW = synthW,
            tileH = synthH,
            p = params,
            coreX0 = 0,
            coreY0 = 0,
            coreW = synthW,
            coreH = synthH,
            padX0 = 0,
            padY0 = 0
        )

        val subTiles = SixStageOpticalEngine.computeTileSpecs(
            fullW = synthW,
            fullH = synthH,
            maxTileSide = 300,
            overlapPx = 64
        )
        assertTrue("Expected multi-tile split, got ${subTiles.size}", subTiles.size >= 4)
        val stitchedOut = IntArray(synthW * synthH)
        for (st in subTiles) {
            val padBuf = IntArray(st.tileW * st.tileH)
            for (row in 0 until st.tileH) {
                System.arraycopy(fullPixels, (st.padY0 + row) * synthW + st.padX0, padBuf, row * st.tileW, st.tileW)
            }
            val corePixels = SixStageOpticalEngine.processArgbPixelsCpu(
                pixels = padBuf,
                tileW = st.tileW,
                tileH = st.tileH,
                p = params,
                coreX0 = st.coreX0,
                coreY0 = st.coreY0,
                coreW = st.coreW,
                coreH = st.coreH,
                padX0 = st.padX0,
                padY0 = st.padY0
            )
            assertEquals(st.coreW * st.coreH, corePixels.size)
            for (row in 0 until st.coreH) {
                val srcRowStart = row * st.coreW
                val dstRowStart = (st.coreY0 + row) * synthW + st.coreX0
                System.arraycopy(corePixels, srcRowStart, stitchedOut, dstRowStart, st.coreW)
            }
        }

        // Across tile boundaries, 64px overlap >> rMed guarantees exact zero-shift & seam-free match!
        var maxChannelDiffAtSeam = 0
        for (idx in singlePassOut.indices) {
            val a = singlePassOut[idx]
            val b = stitchedOut[idx]
            val dr = abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
            val dg = abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
            val db = abs((a and 0xFF) - (b and 0xFF))
            maxChannelDiffAtSeam = maxOf(maxChannelDiffAtSeam, dr, dg, db)
        }
        assertTrue(
            "Stitched 64px-padded tiles must match full-frame render with <= 1 LSB across seams, got diff=$maxChannelDiffAtSeam",
            maxChannelDiffAtSeam <= 1
        )

        // 3. Proportional Ultra HDR Gainmap crop rectangle math (for 65:24 XPan & 4:5 carousel slices)
        // Source 4000x3000 with 1000x750 Gainmap cropped to XPan 4000x1476 centered at y=762:
        val gmXpan = UltraHdrGainmapHelper.computeNormalizedGainmapCropRect(
            srcWidth = 4000,
            srcHeight = 3000,
            cropLeft = 0,
            cropTop = 762,
            cropWidth = 4000,
            cropHeight = 1476,
            gainmapWidth = 1000,
            gainmapHeight = 750
        )
        assertEquals(0, gmXpan.left)
        assertEquals(1000, gmXpan.width)
        assertEquals(191, gmXpan.top)
        assertEquals(369, gmXpan.height)
    }
}

