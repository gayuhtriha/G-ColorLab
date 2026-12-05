package com.example

import com.example.data.CuratedCameraProfiles
import com.example.data.ExifAndVaultManager
import com.example.data.GColorLabRepository
import com.example.engine.CameraLensRouter
import com.example.engine.CameraSensorProbe
import com.example.engine.ComputeTier
import com.example.engine.DeviceCapabilityResolver
import com.example.engine.LensSwitchTopology
import com.example.engine.OklabAndStatsAnalyzer
import com.example.engine.UltraHdrGainmapHelper
import com.example.model.CameraBrandSystem
import com.example.model.SPECTRAL_BAND_COUNT
import com.example.model.SubLensCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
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
        assertEquals(12, profiles.size)
        val brands = profiles.map { it.brandSystem }.toSet()
        assertTrue(CameraBrandSystem.LEICA.name in brands)
        assertTrue(CameraBrandSystem.RICOH_GR.name in brands)
        assertTrue(CameraBrandSystem.FUJIFILM.name in brands)
        assertTrue(CameraBrandSystem.HASSELBLAD.name in brands)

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
}
