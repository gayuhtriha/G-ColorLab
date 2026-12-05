package com.example.data

import android.os.Build
import com.example.engine.OklabAndStatsAnalyzer
import com.example.model.BandHslShift
import com.example.model.CameraBrandSystem
import com.example.model.LEGACY_BAND_COUNT
import com.example.model.LightingBucket
import com.example.model.PipelineSourceType
import com.example.model.SPECTRAL_BAND_COUNT
import com.example.model.SensorTextureType
import com.example.model.SubLensCategory
import org.json.JSONObject

object CuratedCameraProfiles {

    const val INTERNAL_PIPELINE_KEY = "GCOLORLAB_LOCKED_ISP_V1"

    /**
     * Encodes 12-band (or legacy 6-band upgraded to 12-band) shifts into a zero-JSON-overhead pipe string.
     */
    fun encodeBandHsl(shift: BandHslShift): String {
        val norm = shift.normalized12()
        val hStr = norm.hueDeg.joinToString(",") { String.format(java.util.Locale.US, "%.3f", it) }
        val sStr = norm.satScale.joinToString(",") { String.format(java.util.Locale.US, "%.3f", it) }
        val lStr = norm.lumOffset.joinToString(",") { String.format(java.util.Locale.US, "%.3f", it) }
        return "$hStr|$sStr|$lStr"
    }

    /**
     * Decodes either 12-band or legacy 6-band pipe/JSON strings into a normalized 12-band BandHslShift.
     */
    fun decodeBandHsl(encoded: String): BandHslShift {
        if (encoded.contains("|")) {
            val sections = encoded.split("|")
            val h = GColorLabRepository.parseSpectralCsv12(sections.getOrNull(0), 0f)
            val s = GColorLabRepository.parseSpectralCsv12(sections.getOrNull(1), 1f)
            val l = GColorLabRepository.parseSpectralCsv12(sections.getOrNull(2), 0f)
            return BandHslShift(h, s, l)
        }
        return try {
            val obj = JSONObject(encoded)
            val hArr = obj.optJSONArray("h")
            val sArr = obj.optJSONArray("s")
            val lArr = obj.optJSONArray("l")
            val len = hArr?.length() ?: sArr?.length() ?: lArr?.length() ?: LEGACY_BAND_COUNT
            val targetLen = if (len >= SPECTRAL_BAND_COUNT) SPECTRAL_BAND_COUNT else LEGACY_BAND_COUNT
            val hRaw = FloatArray(targetLen) { idx -> hArr?.optDouble(idx, 0.0)?.toFloat() ?: 0f }
            val sRaw = FloatArray(targetLen) { idx -> sArr?.optDouble(idx, 1.0)?.toFloat() ?: 1f }
            val lRaw = FloatArray(targetLen) { idx -> lArr?.optDouble(idx, 0.0)?.toFloat() ?: 0f }
            BandHslShift(hRaw, sRaw, lRaw).normalized12()
        } catch (_: Exception) {
            BandHslShift()
        }
    }

    fun defaultLensOffsetsJson(): String {
        return try {
            val root = JSONObject()
            SubLensCategory.entries.forEach { lens ->
                val item = JSONObject()
                when (lens) {
                    SubLensCategory.ULTRA_WIDE -> {
                        item.put("wbTemp", 0.04)
                        item.put("wbTint", -0.03)
                        item.put("chromaScale", 0.96)
                        item.put("count", 0)
                    }
                    SubLensCategory.MAIN_WIDE -> {
                        item.put("wbTemp", 0.0)
                        item.put("wbTint", 0.0)
                        item.put("chromaScale", 1.0)
                        item.put("count", 0)
                    }
                    SubLensCategory.INSENSOR_CROP_2X -> {
                        // Shares main sensor CFA but often receives extra digital contrast/chroma from mobile ISP
                        item.put("wbTemp", 0.0)
                        item.put("wbTint", 0.0)
                        item.put("chromaScale", 1.02)
                        item.put("count", 0)
                    }
                    SubLensCategory.OPTICAL_TELEPHOTO -> {
                        item.put("wbTemp", -0.02)
                        item.put("wbTint", 0.01)
                        item.put("chromaScale", 1.03)
                        item.put("count", 0)
                    }
                }
                root.put(lens.name, item)
            }
            root.toString()
        } catch (_: Exception) {
            """{"ULTRA_WIDE":{"wbTemp":0.04,"wbTint":-0.03,"chromaScale":0.96,"count":0},"MAIN_WIDE":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0},"INSENSOR_CROP_2X":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.02,"count":0},"OPTICAL_TELEPHOTO":{"wbTemp":-0.02,"wbTint":0.01,"chromaScale":1.03,"count":0}}"""
        }
    }

    fun defaultLightingBucketsJson(): String {
        return try {
            val root = JSONObject()
            LightingBucket.entries.forEach { b ->
                val obj = JSONObject()
                obj.put("count", 0)
                obj.put("wbAdjust", 0.0)
                obj.put("shadowComp", 0.0)
                root.put(b.name, obj)
            }
            root.toString()
        } catch (_: Exception) {
            """{"DAYLIGHT":{"count":0,"wbAdjust":0.0,"shadowComp":0.0},"WARM_INDOOR":{"count":0,"wbAdjust":0.0,"shadowComp":0.0},"OVERCAST_SHADE":{"count":0,"wbAdjust":0.0,"shadowComp":0.0},"LOW_LIGHT":{"count":0,"wbAdjust":0.0,"shadowComp":0.0}}"""
        }
    }

    fun createInitialInternalSourceProfile(): SourceSensorDnaEntity {
        val mfr = (Build.MANUFACTURER ?: "Android").replaceFirstChar { it.uppercase() }
        val mdl = Build.MODEL ?: "Device"
        val deviceLabel = "$mfr $mdl".trim()
        val chroma12 = BandHslShift.upgradeArrayTo12Bands(
            floatArrayOf(1.02f, 1.03f, 1.06f, 1.02f, 1.04f, 1.02f),
            1.0f
        )
        val hue12 = BandHslShift.upgradeArrayTo12Bands(
            floatArrayOf(0.0f, 0.0f, -2.0f, 0.0f, 1.0f, 0.0f),
            0.0f
        )
        return SourceSensorDnaEntity(
            profileName = "Kamera Internal G-ColorLab ($deviceLabel)",
            pipelineType = PipelineSourceType.INTERNAL_LOCKED_CAMERA.name,
            exifSignatureKey = INTERNAL_PIPELINE_KEY,
            sampleCount = 0,
            maturityScore = 25,
            wbTempBias = 0.01f,
            wbTintBias = 0.0f,
            hdrShadowLiftBias = 0.06f,
            hdrHighlightCompBias = 0.05f,
            digitalOversharpenIndex = 0.22f,
            denoisingPlasticityIndex = 0.18f,
            chromaBiasCsv = GColorLabRepository.formatCsvFloats(chroma12),
            hueBiasCsv = GColorLabRepository.formatCsvFloats(hue12),
            lensOffsetsJson = defaultLensOffsetsJson(),
            lightingBucketsJson = defaultLightingBucketsJson(),
            skinHueCenterDeg = OklabAndStatsAnalyzer.DEFAULT_SKIN_HUE_DEG,
            skinChromaScale = 1.0f,
            aiDistilledSummary = "Pipeline kamera internal Locked-ISP siap memotret & belajar dalam 1 database sensor murni.",
            isActiveDefault = true,
            haloOvershootIndex = 0.18f,
            microVarianceDeficit = 0.15f,
            skinBiasDeltaL = 0.0f,
            skinBiasDeltaChroma = 0.0f
        )
    }

    fun createInitialStockExternalProfile(): SourceSensorDnaEntity {
        val brand = (Build.MANUFACTURER ?: "Android").replaceFirstChar { it.uppercase() }
        val model = Build.MODEL ?: "Device"
        val (sig, _) = ExifAndVaultManager.buildSourceSignatureKey(
            make = brand,
            model = model,
            software = ""
        )
        val chroma12 = BandHslShift.upgradeArrayTo12Bands(
            floatArrayOf(1.06f, 1.09f, 1.18f, 1.08f, 1.15f, 1.07f),
            1.0f
        )
        val hue12 = BandHslShift.upgradeArrayTo12Bands(
            floatArrayOf(-1.5f, 1.0f, -5.5f, 1.5f, 3.0f, -1.0f),
            0.0f
        )
        return SourceSensorDnaEntity(
            profileName = "Kamera Bawaan $brand $model",
            pipelineType = PipelineSourceType.EXTERNAL_GALLERY_APP.name,
            exifSignatureKey = sig,
            sampleCount = 0,
            maturityScore = 15,
            wbTempBias = 0.03f,
            wbTintBias = -0.02f,
            hdrShadowLiftBias = 0.22f,
            hdrHighlightCompBias = 0.19f,
            digitalOversharpenIndex = 0.62f,
            denoisingPlasticityIndex = 0.54f,
            chromaBiasCsv = GColorLabRepository.formatCsvFloats(chroma12),
            hueBiasCsv = GColorLabRepository.formatCsvFloats(hue12),
            lensOffsetsJson = defaultLensOffsetsJson(),
            lightingBucketsJson = defaultLightingBucketsJson(),
            skinHueCenterDeg = OklabAndStatsAnalyzer.DEFAULT_SKIN_HUE_DEG,
            skinChromaScale = 0.96f,
            aiDistilledSummary = "Baseline kompensasi HDR, halo tepi & denoising kamera bawaan HP. Tambahkan sampel galeri Anda di DNA Lab untuk kalibrasi mandiri 100%.",
            isActiveDefault = false,
            haloOvershootIndex = 0.56f,
            microVarianceDeficit = 0.48f,
            skinBiasDeltaL = 0.02f,
            skinBiasDeltaChroma = 0.0f
        )
    }

    /**
     * Helper that upgrades 6-band profile definitions to 12-band (30° intervals) while allowing
     * fine-grained vermilion (30°, index 1) vs human skin corridor (60°, index 2) overrides!
     */
    private fun shift6To12(
        hue6: FloatArray = FloatArray(6),
        sat6: FloatArray = FloatArray(6) { 1f },
        lum6: FloatArray = FloatArray(6),
        vermilionSatOverride: Float? = null,
        skinHueOverride: Float? = null,
        skinSatOverride: Float? = null
    ): BandHslShift {
        val base12 = BandHslShift(hue6, sat6, lum6).normalized12()
        vermilionSatOverride?.let { base12.satScale[1] = it } // 30° Leica Vermilion
        skinHueOverride?.let { base12.hueDeg[2] = it }        // 60° Human Skin Corridor
        skinSatOverride?.let { base12.satScale[2] = it }      // 60° Human Skin Corridor
        return base12
    }

    fun builtInTargetProfiles(): List<TargetCameraDnaEntity> = listOf(
        // ==================== LEICA ====================
        TargetCameraDnaEntity(
            id = "leica_m11_classic",
            name = "Leica M Classic",
            brandSystem = CameraBrandSystem.LEICA.name,
            subtitle = "Summilux 35mm • 3D Optical Pop",
            description = "Mikro-kontras frekuensi menengah khas kaca Summilux, bayangan berdimensi terbuka, merah vermilion pekat yang terpisah bersih dari warna kulit organik, serta biru-hijau slate Jerman yang tenang.",
            oklabMeanL = 0.51f, oklabStdL = 0.23f,
            oklabMeanA = 0.012f, oklabStdA = 0.048f,
            oklabMeanB = 0.018f, oklabStdB = 0.052f,
            shadowToe = 0.14f,
            midtoneGamma = 0.96f,
            highlightShoulder = 0.58f,
            blackFloorLift = 0.012f,
            splitShadowTintA = -0.004f, splitShadowTintB = -0.008f,
            splitHighlightTintA = 0.005f, splitHighlightTintB = 0.012f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2f, -2f, -8f, -4f, -6f, -3f),
                    sat6 = floatArrayOf(0.96f, 0.88f, 0.78f, 0.86f, 0.85f, 0.88f),
                    lum6 = floatArrayOf(0.02f, 0f, -0.05f, -0.02f, -0.06f, -0.02f),
                    vermilionSatOverride = 1.08f,
                    skinHueOverride = 0.5f,
                    skinSatOverride = 0.95f
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(1.5f, -1f, -6f, -3f, -5f, -2f),
                    sat6 = floatArrayOf(1.04f, 0.94f, 0.82f, 0.90f, 0.88f, 0.92f),
                    lum6 = floatArrayOf(0.03f, 0.01f, -0.04f, -0.01f, -0.05f, 0f),
                    vermilionSatOverride = 1.14f,
                    skinHueOverride = 0.2f,
                    skinSatOverride = 0.98f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(0.5f, -2f, -4f, -2f, -3f, 0f),
                    sat6 = floatArrayOf(0.95f, 0.92f, 0.84f, 0.88f, 0.86f, 0.90f),
                    lum6 = floatArrayOf(0.02f, 0.02f, 0f, 0.01f, -0.02f, 0f),
                    vermilionSatOverride = 1.02f,
                    skinHueOverride = 0.0f,
                    skinSatOverride = 0.94f
                )
            ),
            midFreqPopBoost = 0.78f,
            hfEdgeSoftening = 0.68f,
            preCurveCos4Vignette = 0.36f,
            redHalationStrength = 0.22f,
            microTextureType = SensorTextureType.LEICA_FINE_CMOS.name,
            defaultGrain = 0.26f,
            skinProtectionDefault = 0.92f,
            referenceSampleCount = 0,
            sortOrder = 1,
            aiOpticalNotes = "Kurva Summilux M-Series 12-Spektrum: meredam halo tepi HP sambil memisahkan vermilion Leica (~28°) dari kulit natural (~52°)."
        ),
        TargetCameraDnaEntity(
            id = "leica_q3_contemporary",
            name = "Leica Contemporary",
            brandSystem = CameraBrandSystem.LEICA.name,
            subtitle = "Summilux 28mm • Painterly Cinema",
            description = "Kompresi tonal sinematik modern khas Leica Look Contemporary dengan transisi bayangan hangat-netral dan highlight lembut seperti lukisan.",
            oklabMeanL = 0.50f, oklabStdL = 0.22f,
            oklabMeanA = 0.008f, oklabStdA = 0.044f,
            oklabMeanB = 0.022f, oklabStdB = 0.049f,
            shadowToe = 0.18f,
            midtoneGamma = 0.98f,
            highlightShoulder = 0.65f,
            blackFloorLift = 0.020f,
            splitShadowTintA = -0.006f, splitShadowTintB = -0.004f,
            splitHighlightTintA = 0.004f, splitHighlightTintB = 0.016f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(1f, -3f, -10f, -5f, -7f, -4f),
                    sat6 = floatArrayOf(0.92f, 0.85f, 0.74f, 0.84f, 0.82f, 0.85f),
                    lum6 = floatArrayOf(0.01f, -0.01f, -0.06f, -0.02f, -0.05f, -0.02f)
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2f, -2f, -8f, -4f, -6f, -2f),
                    sat6 = floatArrayOf(0.98f, 0.90f, 0.78f, 0.88f, 0.84f, 0.88f),
                    lum6 = floatArrayOf(0.03f, 0.01f, -0.04f, -0.02f, -0.04f, 0f),
                    vermilionSatOverride = 1.06f,
                    skinSatOverride = 0.94f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(1f, -3f, -5f, -2f, -4f, 0f),
                    sat6 = floatArrayOf(0.90f, 0.88f, 0.80f, 0.85f, 0.82f, 0.86f),
                    lum6 = floatArrayOf(0.02f, 0.02f, 0f, 0f, -0.02f, 0f)
                )
            ),
            midFreqPopBoost = 0.72f,
            hfEdgeSoftening = 0.72f,
            preCurveCos4Vignette = 0.40f,
            redHalationStrength = 0.28f,
            microTextureType = SensorTextureType.LEICA_FINE_CMOS.name,
            defaultGrain = 0.30f,
            skinProtectionDefault = 0.90f,
            referenceSampleCount = 0,
            sortOrder = 2,
            aiOpticalNotes = "Tonalitas Leica Q3 Contemporary: pemisahan subjek halus dengan palet urban terkendali."
        ),
        TargetCameraDnaEntity(
            id = "leica_m_monochrom",
            name = "Leica M Monochrom",
            brandSystem = CameraBrandSystem.LEICA.name,
            subtitle = "True Panchromatic • Silver Richness",
            description = "Sensor monokrom murni tanpa filter Bayer: gradasi perak super kaya, ketajaman mikro luar biasa, dan hitam pekat bertekstur.",
            oklabMeanL = 0.49f, oklabStdL = 0.25f,
            oklabMeanA = 0.0f, oklabStdA = 0.001f,
            oklabMeanB = 0.002f, oklabStdB = 0.002f,
            shadowToe = 0.24f,
            midtoneGamma = 0.94f,
            highlightShoulder = 0.62f,
            blackFloorLift = 0.008f,
            splitShadowTintA = 0f, splitShadowTintB = -0.002f,
            splitHighlightTintA = 0f, splitHighlightTintB = 0.004f,
            shadowHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0.03f, 0.02f, -0.07f, -0.04f, -0.09f, 0f))),
            midtoneHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0.06f, 0.05f, -0.05f, -0.03f, -0.08f, 0.02f))),
            highlightHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0.04f, 0.04f, -0.02f, -0.01f, -0.04f, 0f))),
            midFreqPopBoost = 0.86f,
            hfEdgeSoftening = 0.55f,
            preCurveCos4Vignette = 0.42f,
            redHalationStrength = 0.18f,
            microTextureType = SensorTextureType.LEICA_FINE_CMOS.name,
            defaultGrain = 0.36f,
            skinProtectionDefault = 0.80f,
            isMonochrome = true,
            referenceSampleCount = 0,
            sortOrder = 3,
            aiOpticalNotes = "Bobot spektral filter kuning-oranye optik: mencerahkan kulit & meredupkan langit biru secara dramatis."
        ),

        // ==================== RICOH GR ====================
        TargetCameraDnaEntity(
            id = "ricoh_gr_positive_film",
            name = "GR Positive Film",
            brandSystem = CameraBrandSystem.RICOH_GR.name,
            subtitle = "GR Lens 18.3mm f/2.8 • Street Slide",
            description = "Ikon fotografi jalanan Ricoh GR III: hitam dalam berkarakter slide film, merah & kuning menyala pekat di eksposur rendah, serta hijau olive-teal.",
            oklabMeanL = 0.47f, oklabStdL = 0.26f,
            oklabMeanA = 0.018f, oklabStdA = 0.058f,
            oklabMeanB = 0.024f, oklabStdB = 0.060f,
            shadowToe = 0.34f,
            midtoneGamma = 0.92f,
            highlightShoulder = 0.50f,
            blackFloorLift = 0.006f,
            splitShadowTintA = -0.008f, splitShadowTintB = -0.010f,
            splitHighlightTintA = 0.008f, splitHighlightTintB = 0.018f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(-2f, -3f, -14f, -6f, -4f, -2f),
                    sat6 = floatArrayOf(1.22f, 1.18f, 0.84f, 0.96f, 1.14f, 1.05f),
                    lum6 = floatArrayOf(-0.02f, -0.01f, -0.08f, -0.04f, -0.08f, -0.03f),
                    vermilionSatOverride = 1.28f,
                    skinSatOverride = 1.02f
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(-1f, -2f, -12f, -5f, -3f, -1f),
                    sat6 = floatArrayOf(1.24f, 1.20f, 0.88f, 1.02f, 1.16f, 1.08f),
                    lum6 = floatArrayOf(0.01f, 0.02f, -0.06f, -0.03f, -0.06f, -0.01f),
                    vermilionSatOverride = 1.30f,
                    skinSatOverride = 1.04f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(1f, -2f, -6f, -2f, -2f, 0f),
                    sat6 = floatArrayOf(1.08f, 1.10f, 0.90f, 0.95f, 1.04f, 1.0f),
                    lum6 = floatArrayOf(0.03f, 0.03f, 0f, 0.01f, -0.02f, 0f)
                )
            ),
            midFreqPopBoost = 0.82f,
            hfEdgeSoftening = 0.60f,
            preCurveCos4Vignette = 0.48f,
            redHalationStrength = 0.30f,
            microTextureType = SensorTextureType.RICOH_SLIDE_GRIT.name,
            defaultGrain = 0.38f,
            skinProtectionDefault = 0.84f,
            referenceSampleCount = 0,
            sortOrder = 4,
            aiOpticalNotes = "Karakter lensa wide 28mm Ricoh GR: vinyet optik pre-curve memadatkan saturasi langit & sudut jalanan."
        ),
        TargetCameraDnaEntity(
            id = "ricoh_gr_negative_film",
            name = "GR Negative Film",
            brandSystem = CameraBrandSystem.RICOH_GR.name,
            subtitle = "GR IIIx 40mm • Nostalgic Print",
            description = "Keseimbangan hangat film negatif cetak harian Ricoh GR dengan bayangan agak terangkat lembut namun warna primer tetap hidup.",
            oklabMeanL = 0.52f, oklabStdL = 0.21f,
            oklabMeanA = 0.014f, oklabStdA = 0.050f,
            oklabMeanB = 0.028f, oklabStdB = 0.054f,
            shadowToe = 0.12f,
            midtoneGamma = 1.02f,
            highlightShoulder = 0.64f,
            blackFloorLift = 0.026f,
            splitShadowTintA = 0.005f, splitShadowTintB = -0.004f,
            splitHighlightTintA = 0.006f, splitHighlightTintB = 0.020f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(3f, -2f, -6f, -3f, -5f, 2f),
                    sat6 = floatArrayOf(1.05f, 1.06f, 0.86f, 0.92f, 0.94f, 0.95f),
                    lum6 = floatArrayOf(0.02f, 0.02f, -0.02f, 0f, -0.02f, 0f)
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2.5f, -1f, -5f, -3f, -4f, 1f),
                    sat6 = floatArrayOf(1.10f, 1.08f, 0.90f, 0.94f, 0.96f, 0.96f),
                    lum6 = floatArrayOf(0.03f, 0.02f, -0.02f, 0f, -0.02f, 0f),
                    skinSatOverride = 0.98f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2f, -3f, -2f, -1f, -2f, 0f),
                    sat6 = floatArrayOf(0.96f, 1.02f, 0.92f, 0.90f, 0.90f, 0.92f),
                    lum6 = floatArrayOf(0.02f, 0.03f, 0.01f, 0.01f, 0f, 0f)
                )
            ),
            midFreqPopBoost = 0.64f,
            hfEdgeSoftening = 0.70f,
            preCurveCos4Vignette = 0.34f,
            redHalationStrength = 0.38f,
            microTextureType = SensorTextureType.RICOH_SLIDE_GRIT.name,
            defaultGrain = 0.40f,
            skinProtectionDefault = 0.88f,
            referenceSampleCount = 0,
            sortOrder = 5,
            aiOpticalNotes = "Rentang dinamis cetak negatif dengan highlight keemasan lembut dan tekstur jalanan natural."
        ),
        TargetCameraDnaEntity(
            id = "ricoh_gr_hi_bw",
            name = "GR Hi-Contrast B&W",
            brandSystem = CameraBrandSystem.RICOH_GR.name,
            subtitle = "Daido Moriyama Inspired • Grit",
            description = "Hitam-putih kontras ekstrem legendaris Ricoh GR dengan butiran perak kasar berenergi tinggi untuk street photography ekspresif.",
            oklabMeanL = 0.46f, oklabStdL = 0.29f,
            oklabMeanA = 0f, oklabStdA = 0.001f,
            oklabMeanB = 0f, oklabStdB = 0.001f,
            shadowToe = 0.42f,
            midtoneGamma = 0.90f,
            highlightShoulder = 0.44f,
            blackFloorLift = 0.004f,
            splitShadowTintA = 0f, splitShadowTintB = 0f,
            splitHighlightTintA = 0f, splitHighlightTintB = 0.003f,
            shadowHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0f, 0.02f, -0.09f, -0.06f, -0.10f, -0.02f))),
            midtoneHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0.04f, 0.05f, -0.06f, -0.04f, -0.08f, 0f))),
            highlightHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0.06f, 0.06f, 0f, 0f, -0.02f, 0f))),
            midFreqPopBoost = 0.90f,
            hfEdgeSoftening = 0.45f,
            preCurveCos4Vignette = 0.52f,
            redHalationStrength = 0.24f,
            microTextureType = SensorTextureType.RICOH_SLIDE_GRIT.name,
            defaultGrain = 0.68f,
            skinProtectionDefault = 0.70f,
            isMonochrome = true,
            referenceSampleCount = 0,
            sortOrder = 6,
            aiOpticalNotes = "Kontras dramatis Daido-style dengan struktur grain film pushed Tri-X 1600."
        ),

        // ==================== FUJIFILM ====================
        TargetCameraDnaEntity(
            id = "fuji_classic_chrome",
            name = "Fujifilm Classic Chrome",
            brandSystem = CameraBrandSystem.FUJIFILM.name,
            subtitle = "X-Trans V • Documentary Kodachrome",
            description = "Saturasi tenang ala majalah dokumenter abad ke-20 dengan kontras bayangan tegas, langit cyan-slate, dan merah kecokelatan hangat.",
            oklabMeanL = 0.50f, oklabStdL = 0.24f,
            oklabMeanA = 0.006f, oklabStdA = 0.042f,
            oklabMeanB = 0.020f, oklabStdB = 0.046f,
            shadowToe = 0.26f,
            midtoneGamma = 0.97f,
            highlightShoulder = 0.66f,
            blackFloorLift = 0.016f,
            splitShadowTintA = -0.007f, splitShadowTintB = -0.005f,
            splitHighlightTintA = 0.004f, splitHighlightTintB = 0.015f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(4f, -4f, -12f, -8f, -10f, -4f),
                    sat6 = floatArrayOf(0.88f, 0.82f, 0.72f, 0.84f, 0.80f, 0.82f),
                    lum6 = floatArrayOf(-0.01f, -0.02f, -0.06f, -0.03f, -0.06f, -0.02f)
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(3.5f, -3f, -10f, -7f, -9f, -3f),
                    sat6 = floatArrayOf(0.92f, 0.86f, 0.75f, 0.86f, 0.82f, 0.84f),
                    lum6 = floatArrayOf(0.01f, 0f, -0.04f, -0.02f, -0.05f, -0.01f),
                    skinHueOverride = 1.0f,
                    skinSatOverride = 0.93f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2f, -4f, -6f, -5f, -6f, -2f),
                    sat6 = floatArrayOf(0.86f, 0.85f, 0.78f, 0.82f, 0.78f, 0.82f),
                    lum6 = floatArrayOf(0.01f, 0.02f, 0f, 0f, -0.02f, 0f)
                )
            ),
            midFreqPopBoost = 0.70f,
            hfEdgeSoftening = 0.74f,
            preCurveCos4Vignette = 0.30f,
            redHalationStrength = 0.34f,
            microTextureType = SensorTextureType.FUJI_XTRANS_6X6.name,
            defaultGrain = 0.44f,
            skinProtectionDefault = 0.88f,
            referenceSampleCount = 0,
            sortOrder = 7,
            aiOpticalNotes = "Cross-talk X-Trans Classic Chrome: menekan kuning/hijau neon HP menjadi warna editorial tenang."
        ),
        TargetCameraDnaEntity(
            id = "fuji_classic_neg",
            name = "Fujifilm Classic Neg",
            brandSystem = CameraBrandSystem.FUJIFILM.name,
            subtitle = "Superia Emulsion • 3D Color Cross-Talk",
            description = "Karakter film Superia legendaris: cross-talk warna non-linear di mana hijau bayangan jatuh ke cyan-emerald dingin sementara sorotan berpendar amber-magenta.",
            oklabMeanL = 0.49f, oklabStdL = 0.25f,
            oklabMeanA = 0.015f, oklabStdA = 0.053f,
            oklabMeanB = 0.019f, oklabStdB = 0.055f,
            shadowToe = 0.30f,
            midtoneGamma = 0.95f,
            highlightShoulder = 0.60f,
            blackFloorLift = 0.022f,
            splitShadowTintA = 0.008f, splitShadowTintB = -0.012f,
            splitHighlightTintA = 0.010f, splitHighlightTintB = 0.022f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(-3f, -5f, 16f, 8f, -8f, 5f),
                    sat6 = floatArrayOf(1.12f, 0.92f, 0.82f, 0.96f, 0.92f, 0.95f),
                    lum6 = floatArrayOf(-0.02f, -0.02f, -0.07f, -0.04f, -0.06f, -0.02f),
                    vermilionSatOverride = 1.18f,
                    skinHueOverride = -1.0f,
                    skinSatOverride = 0.96f
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(-2f, -3f, 8f, 4f, -6f, 3f),
                    sat6 = floatArrayOf(1.16f, 0.98f, 0.86f, 0.95f, 0.94f, 0.96f),
                    lum6 = floatArrayOf(0.02f, 0.01f, -0.04f, -0.02f, -0.04f, 0f),
                    vermilionSatOverride = 1.22f,
                    skinHueOverride = -0.5f,
                    skinSatOverride = 0.98f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(4f, -6f, -10f, -3f, -4f, 2f),
                    sat6 = floatArrayOf(1.04f, 1.06f, 0.88f, 0.88f, 0.86f, 0.90f),
                    lum6 = floatArrayOf(0.03f, 0.03f, 0.01f, 0.01f, -0.01f, 0.01f)
                )
            ),
            midFreqPopBoost = 0.68f,
            hfEdgeSoftening = 0.76f,
            preCurveCos4Vignette = 0.35f,
            redHalationStrength = 0.46f,
            microTextureType = SensorTextureType.FUJI_XTRANS_6X6.name,
            defaultGrain = 0.48f,
            skinProtectionDefault = 0.86f,
            referenceSampleCount = 0,
            sortOrder = 8,
            aiOpticalNotes = "True 3D Luminance-Chroma Cross-Talk 12-Pita: hijau gelap bergeser ke cyan dingin, sorotan berpendar hangat."
        ),
        TargetCameraDnaEntity(
            id = "fuji_velvia_vivid",
            name = "Fujifilm Velvia 50",
            brandSystem = CameraBrandSystem.FUJIFILM.name,
            subtitle = "Reversal Slide • Landscape & Golden Hour",
            description = "Film slide lanskap paling ikonik di dunia: kroma mikro-spektral sangat pekat namun bergradasi dalam tanpa efek neon murahan sensor HP.",
            oklabMeanL = 0.48f, oklabStdL = 0.25f,
            oklabMeanA = 0.020f, oklabStdA = 0.064f,
            oklabMeanB = 0.026f, oklabStdB = 0.068f,
            shadowToe = 0.28f,
            midtoneGamma = 0.94f,
            highlightShoulder = 0.56f,
            blackFloorLift = 0.008f,
            splitShadowTintA = 0.004f, splitShadowTintB = -0.008f,
            splitHighlightTintA = 0.006f, splitHighlightTintB = 0.014f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(-1f, -2f, -4f, -2f, -3f, 2f),
                    sat6 = floatArrayOf(1.18f, 1.20f, 1.16f, 1.18f, 1.22f, 1.18f),
                    lum6 = floatArrayOf(-0.01f, 0f, -0.04f, -0.03f, -0.06f, -0.02f),
                    skinSatOverride = 1.02f
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(0f, -1f, -3f, -1f, -2f, 2f),
                    sat6 = floatArrayOf(1.20f, 1.24f, 1.18f, 1.20f, 1.24f, 1.20f),
                    lum6 = floatArrayOf(0.01f, 0.02f, -0.02f, -0.02f, -0.04f, 0f),
                    skinSatOverride = 1.04f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(1f, -2f, -2f, 0f, -1f, 1f),
                    sat6 = floatArrayOf(1.08f, 1.14f, 1.08f, 1.10f, 1.12f, 1.10f),
                    lum6 = floatArrayOf(0.02f, 0.03f, 0.01f, 0.01f, -0.01f, 0f)
                )
            ),
            midFreqPopBoost = 0.76f,
            hfEdgeSoftening = 0.66f,
            preCurveCos4Vignette = 0.32f,
            redHalationStrength = 0.28f,
            microTextureType = SensorTextureType.FUJI_XTRANS_6X6.name,
            defaultGrain = 0.30f,
            skinProtectionDefault = 0.94f,
            referenceSampleCount = 0,
            sortOrder = 9,
            aiOpticalNotes = "Saturasi dalam Velvia 50 dengan 3D Skin Ellipsoid aktif agar wajah tetap natural di tengah lanskap hidup."
        ),
        TargetCameraDnaEntity(
            id = "fuji_acros_100",
            name = "Fujifilm Acros",
            brandSystem = CameraBrandSystem.FUJIFILM.name,
            subtitle = "Neopan 100 Acros II • Fine Silver",
            description = "Monokrom berbutir super halus di sorotan dengan klaster perak organik di midtone-bayangan dan ketajaman kontur halus.",
            oklabMeanL = 0.50f, oklabStdL = 0.24f,
            oklabMeanA = 0f, oklabStdA = 0.001f,
            oklabMeanB = 0.001f, oklabStdB = 0.001f,
            shadowToe = 0.22f,
            midtoneGamma = 0.96f,
            highlightShoulder = 0.68f,
            blackFloorLift = 0.010f,
            splitShadowTintA = 0f, splitShadowTintB = -0.001f,
            splitHighlightTintA = 0f, splitHighlightTintB = 0.003f,
            shadowHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0.02f, 0.02f, -0.05f, -0.03f, -0.07f, 0f))),
            midtoneHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0.05f, 0.04f, -0.03f, -0.02f, -0.06f, 0.01f))),
            highlightHslJson = encodeBandHsl(shift6To12(lum6 = floatArrayOf(0.03f, 0.03f, 0f, 0f, -0.02f, 0f))),
            midFreqPopBoost = 0.75f,
            hfEdgeSoftening = 0.65f,
            preCurveCos4Vignette = 0.28f,
            redHalationStrength = 0.16f,
            microTextureType = SensorTextureType.FUJI_XTRANS_6X6.name,
            defaultGrain = 0.34f,
            skinProtectionDefault = 0.82f,
            isMonochrome = true,
            referenceSampleCount = 0,
            sortOrder = 10,
            aiOpticalNotes = "Kurva grain non-linear Acros: bersih berkilau di highlight, bertekstur perak organik di midtone."
        ),

        // ==================== HASSELBLAD ====================
        TargetCameraDnaEntity(
            id = "hasselblad_hncs_natural",
            name = "Hasselblad HNCS",
            brandSystem = CameraBrandSystem.HASSELBLAD.name,
            subtitle = "X2D 100C • 16-Bit Natural Colour",
            description = "Hasselblad Natural Colour Solution: kemurnian sudut Hue mutlak dari bayangan hingga sorotan, rentang dinamis medium format mulus, dan warna kulit paling akurat.",
            oklabMeanL = 0.53f, oklabStdL = 0.21f,
            oklabMeanA = 0.010f, oklabStdA = 0.046f,
            oklabMeanB = 0.016f, oklabStdB = 0.048f,
            shadowToe = 0.06f,
            midtoneGamma = 1.00f,
            highlightShoulder = 0.78f,
            blackFloorLift = 0.008f,
            splitShadowTintA = 0f, splitShadowTintB = -0.002f,
            splitHighlightTintA = 0.002f, splitHighlightTintB = 0.006f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(0.5f, -1f, -3f, -1f, -2f, 0f),
                    sat6 = floatArrayOf(0.98f, 0.96f, 0.90f, 0.95f, 0.94f, 0.95f),
                    lum6 = floatArrayOf(0.02f, 0.01f, -0.01f, 0f, -0.02f, 0f)
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(0.5f, -0.5f, -2f, -1f, -1.5f, 0f),
                    sat6 = floatArrayOf(1.00f, 0.98f, 0.92f, 0.96f, 0.96f, 0.96f),
                    lum6 = floatArrayOf(0.02f, 0.01f, -0.01f, 0f, -0.01f, 0f),
                    skinHueOverride = 0.0f,
                    skinSatOverride = 1.00f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(0f, -1.5f, -1f, 0f, -1f, 0f),
                    sat6 = floatArrayOf(0.94f, 0.94f, 0.92f, 0.94f, 0.93f, 0.94f),
                    lum6 = floatArrayOf(0.01f, 0.01f, 0.01f, 0.01f, 0f, 0f)
                )
            ),
            midFreqPopBoost = 0.74f,
            hfEdgeSoftening = 0.80f,
            preCurveCos4Vignette = 0.20f,
            redHalationStrength = 0.12f,
            microTextureType = SensorTextureType.HASSELBLAD_PURE_16BIT.name,
            defaultGrain = 0.14f,
            skinProtectionDefault = 0.96f,
            referenceSampleCount = 0,
            sortOrder = 11,
            aiOpticalNotes = "Transisi gradasi 16-bit medium format: menghilangkan clipping kuning pada kulit terang & awan."
        ),
        TargetCameraDnaEntity(
            id = "hasselblad_xpan_cinema",
            name = "Hasselblad XPan Cinema",
            brandSystem = CameraBrandSystem.HASSELBLAD.name,
            subtitle = "45mm f/4 • Panoramic Portra & Tungsten",
            description = "Estetika sinematik kamera medium-format panoramik legendaris Hasselblad XPan dengan kedalaman warna Portra hangat dan transisi sorotan berlapis.",
            oklabMeanL = 0.51f, oklabStdL = 0.22f,
            oklabMeanA = 0.011f, oklabStdA = 0.047f,
            oklabMeanB = 0.023f, oklabStdB = 0.051f,
            shadowToe = 0.15f,
            midtoneGamma = 0.99f,
            highlightShoulder = 0.74f,
            blackFloorLift = 0.015f,
            splitShadowTintA = -0.003f, splitShadowTintB = -0.006f,
            splitHighlightTintA = 0.005f, splitHighlightTintB = 0.016f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(1.5f, -2f, -6f, -3f, -4f, -1f),
                    sat6 = floatArrayOf(0.98f, 0.95f, 0.85f, 0.92f, 0.92f, 0.92f),
                    lum6 = floatArrayOf(0.02f, 0.01f, -0.03f, -0.01f, -0.03f, 0f)
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(1.5f, -1.5f, -5f, -2f, -3f, 0f),
                    sat6 = floatArrayOf(1.02f, 1.00f, 0.88f, 0.94f, 0.94f, 0.94f),
                    lum6 = floatArrayOf(0.03f, 0.02f, -0.02f, -0.01f, -0.02f, 0f)
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(1f, -2f, -2f, -1f, -2f, 0f),
                    sat6 = floatArrayOf(0.95f, 0.96f, 0.90f, 0.92f, 0.91f, 0.92f),
                    lum6 = floatArrayOf(0.02f, 0.02f, 0.01f, 0.01f, 0f, 0f)
                )
            ),
            midFreqPopBoost = 0.76f,
            hfEdgeSoftening = 0.78f,
            preCurveCos4Vignette = 0.34f,
            redHalationStrength = 0.26f,
            microTextureType = SensorTextureType.HASSELBLAD_PURE_16BIT.name,
            defaultGrain = 0.24f,
            skinProtectionDefault = 0.94f,
            referenceSampleCount = 0,
            sortOrder = 12,
            aiOpticalNotes = "Karakter optik Hasselblad XPan 45mm: lebar pandang sinematik dengan highlight roll-off seluloid medium format."
        ),

        // ==================== KODAK ANALOG FILM ====================
        TargetCameraDnaEntity(
            id = "kodak_portra_400",
            name = "Kodak Portra 400",
            brandSystem = CameraBrandSystem.KODAK.name,
            subtitle = "Color Negative 400 • Tabular T-Grain",
            description = "Standar emas film negatif potret profesional: bahu sorotan sangat landai tahan overexposure, bayangan terbuka lembut, pendaran peach-amber di highlight, hijau dedaunan olive-sage tenang, langit biru airy-cyan, dan proteksi koridor kulit 3D Oklab maksimal.",
            oklabMeanL = 0.54f, oklabStdL = 0.20f,
            oklabMeanA = 0.011f, oklabStdA = 0.044f,
            oklabMeanB = 0.025f, oklabStdB = 0.049f,
            shadowToe = 0.09f,
            midtoneGamma = 1.02f,
            highlightShoulder = 0.82f,
            blackFloorLift = 0.022f,
            splitShadowTintA = -0.002f, splitShadowTintB = 0.004f,
            splitHighlightTintA = 0.006f, splitHighlightTintB = 0.019f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2.5f, -2.5f, -9f, -5f, -7f, -1f),
                    sat6 = floatArrayOf(0.94f, 0.90f, 0.76f, 0.86f, 0.85f, 0.90f),
                    lum6 = floatArrayOf(0.02f, 0.02f, -0.03f, -0.01f, -0.02f, 0f),
                    vermilionSatOverride = 0.96f,
                    skinHueOverride = 0.6f,
                    skinSatOverride = 0.96f
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(3.0f, -2.0f, -8f, -6f, -8f, -1f),
                    sat6 = floatArrayOf(0.98f, 0.95f, 0.80f, 0.90f, 0.88f, 0.92f),
                    lum6 = floatArrayOf(0.03f, 0.03f, -0.02f, 0.01f, 0.01f, 0.01f),
                    vermilionSatOverride = 1.00f,
                    skinHueOverride = 0.4f,
                    skinSatOverride = 0.98f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2.0f, -3.5f, -5f, -4f, -6f, 0f),
                    sat6 = floatArrayOf(0.90f, 0.93f, 0.84f, 0.88f, 0.86f, 0.88f),
                    lum6 = floatArrayOf(0.03f, 0.04f, 0.01f, 0.02f, 0.02f, 0.01f),
                    skinHueOverride = 0.2f,
                    skinSatOverride = 0.95f
                )
            ),
            midFreqPopBoost = 0.68f,
            hfEdgeSoftening = 0.82f,
            preCurveCos4Vignette = 0.26f,
            redHalationStrength = 0.28f,
            microTextureType = SensorTextureType.KODAK_PORTRA_TGRAIN.name,
            defaultGrain = 0.28f,
            skinProtectionDefault = 0.96f,
            referenceSampleCount = 0,
            sortOrder = 13,
            aiOpticalNotes = "Emulsi Kodak Vision3 / Portra 400 T-Grain: latitude highlight ekstra lebar dengan rona kulit pastel-organik."
        ),
        TargetCameraDnaEntity(
            id = "kodak_gold_200",
            name = "Kodak Gold 200",
            brandSystem = CameraBrandSystem.KODAK.name,
            subtitle = "Consumer Negative 200 • Golden Nostalgia",
            description = "Kehangatan golden-hour klasik film seluloid liburan keluarga: dorongan keemasan kaya di midtone & highlight, bayangan cokelat-amber hangat, merah dan kuning ceria, biru kobalt nostalgik, serta halation merah-hangat lembut.",
            oklabMeanL = 0.52f, oklabStdL = 0.23f,
            oklabMeanA = 0.015f, oklabStdA = 0.052f,
            oklabMeanB = 0.034f, oklabStdB = 0.058f,
            shadowToe = 0.19f,
            midtoneGamma = 0.97f,
            highlightShoulder = 0.72f,
            blackFloorLift = 0.018f,
            splitShadowTintA = 0.006f, splitShadowTintB = 0.011f,
            splitHighlightTintA = 0.007f, splitHighlightTintB = 0.024f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(3.0f, -3.5f, -5f, -2f, 3f, 2f),
                    sat6 = floatArrayOf(1.10f, 1.14f, 0.88f, 0.92f, 1.04f, 0.98f),
                    lum6 = floatArrayOf(0.01f, 0.02f, -0.04f, -0.02f, -0.04f, -0.01f),
                    vermilionSatOverride = 1.14f,
                    skinHueOverride = -0.8f,
                    skinSatOverride = 1.00f
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2.5f, -3.0f, -4f, -2f, 2.5f, 1.5f),
                    sat6 = floatArrayOf(1.14f, 1.18f, 0.92f, 0.94f, 1.08f, 1.00f),
                    lum6 = floatArrayOf(0.03f, 0.04f, -0.02f, -0.01f, -0.03f, 0f),
                    vermilionSatOverride = 1.18f,
                    skinHueOverride = -0.5f,
                    skinSatOverride = 1.02f
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    hue6 = floatArrayOf(2.0f, -4.0f, -2f, -1f, 1f, 1f),
                    sat6 = floatArrayOf(1.02f, 1.10f, 0.90f, 0.90f, 0.96f, 0.94f),
                    lum6 = floatArrayOf(0.03f, 0.04f, 0.01f, 0.01f, -0.01f, 0f),
                    skinSatOverride = 0.98f
                )
            ),
            midFreqPopBoost = 0.72f,
            hfEdgeSoftening = 0.74f,
            preCurveCos4Vignette = 0.34f,
            redHalationStrength = 0.38f,
            microTextureType = SensorTextureType.KODAK_GOLD_HALIDE.name,
            defaultGrain = 0.38f,
            skinProtectionDefault = 0.90f,
            referenceSampleCount = 0,
            sortOrder = 14,
            aiOpticalNotes = "Coupler pewarna kuning-emas khas Kodak Gold 200 ASA dengan shadow toe amber-chocolate hangat."
        ),

        // ==================== ILFORD BLACK & WHITE FILM ====================
        TargetCameraDnaEntity(
            id = "ilford_hp5_plus_400",
            name = "Ilford HP5 Plus 400",
            brandSystem = CameraBrandSystem.ILFORD.name,
            subtitle = "Panchromatic 400 • Pure Cubic Silver",
            description = "Film dokumenter hitam-putih legendaris Inggris: respons spektral panchromatic murni yang mengangkat kecerahan kulit merah-oranye & meredupkan langit biru secara dramatis, kurva S-toe kaya abu-abu midtone, highlight tahan push, dan kristal perak kubik bebas bias warna 100%.",
            oklabMeanL = 0.49f, oklabStdL = 0.25f,
            oklabMeanA = 0.0f, oklabStdA = 0.0f,
            oklabMeanB = 0.0f, oklabStdB = 0.0f,
            shadowToe = 0.27f,
            midtoneGamma = 0.95f,
            highlightShoulder = 0.70f,
            blackFloorLift = 0.012f,
            // Strictly 0.0 split tints for 100% pure zero-cast darkroom silver gelatin neutrality (C < 0.002)
            splitShadowTintA = 0f, splitShadowTintB = 0f,
            splitHighlightTintA = 0f, splitHighlightTintB = 0f,
            shadowHslJson = encodeBandHsl(
                shift6To12(
                    lum6 = floatArrayOf(0.05f, 0.04f, -0.06f, -0.05f, -0.10f, 0.01f)
                )
            ),
            midtoneHslJson = encodeBandHsl(
                shift6To12(
                    lum6 = floatArrayOf(0.08f, 0.07f, -0.04f, -0.04f, -0.09f, 0.02f)
                )
            ),
            highlightHslJson = encodeBandHsl(
                shift6To12(
                    lum6 = floatArrayOf(0.06f, 0.05f, -0.02f, -0.02f, -0.05f, 0.01f)
                )
            ),
            midFreqPopBoost = 0.84f,
            hfEdgeSoftening = 0.58f,
            preCurveCos4Vignette = 0.38f,
            redHalationStrength = 0.20f,
            microTextureType = SensorTextureType.ILFORD_HP5_CUBIC_400.name,
            defaultGrain = 0.46f,
            skinProtectionDefault = 0.84f,
            isMonochrome = true,
            referenceSampleCount = 0,
            sortOrder = 15,
            aiOpticalNotes = "Sensitivitas panchromatic Ilford HP5 Plus 400 murni achromatic (kroma 0.000) dengan struktur grain perak kubik tajam."
        )
    )

    fun findBuiltInTargetById(id: String): TargetCameraDnaEntity? =
        builtInTargetProfiles().firstOrNull { it.id == id }
}
