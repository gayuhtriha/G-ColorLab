package com.example.engine

import com.example.data.CuratedCameraProfiles
import com.example.data.PersonalTasteEntity
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.model.EditSliders
import com.example.model.ExifInspectionResult
import com.example.model.LutExportMode
import com.example.model.PipelineSourceType
import com.example.model.SPECTRAL_BAND_COUNT
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.StringWriter
import java.io.Writer
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Standard Iridas / Adobe / DaVinci Resolve `.cube` 3D LUT Exporter (`33x33x33` = `35,937` entries).
 * Supports two clean modes:
 * - [LutExportMode.PURE_TARGET_D65] (default): Pure neutral D65 white-point camera/film transfer function
 *   with zero smartphone-specific sensor or sub-lens bias baked in (universal for DaVinci/Premiere/Lightroom).
 * - [LutExportMode.COUPLED_SOURCE_DNA]: Includes global active SourceSensorDna neutralization (with transient
 *   per-lens/lighting offsets zeroed) for matching video clips shot on the user's primary device.
 */
object CubeLutExporter {

    const val DEFAULT_LUT_GRID_SIZE = 33

    fun buildSafeLutFileName(
        profileName: String,
        lutMode: LutExportMode = LutExportMode.PURE_TARGET_D65
    ): String {
        val slug = profileName.trim()
            .replace(Regex("[^A-Za-z0-9]+"), "_")
            .trim('_')
            .ifBlank { "Optical_Profile" }
        val suffix = if (lutMode == LutExportMode.COUPLED_SOURCE_DNA) "_CoupledDNA" else ""
        return "GColorLab_${slug}${suffix}_33x33x33.cube"
    }

    fun createPureNeutralD65ReferenceSource(): SourceSensorDnaEntity {
        val neutralChroma = FloatArray(SPECTRAL_BAND_COUNT) { 1.0f }.joinToString(",") { "1.0000" }
        val neutralHue = FloatArray(SPECTRAL_BAND_COUNT) { 0.0f }.joinToString(",") { "0.0000" }
        val neutralLenses = """{"ULTRA_WIDE":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0},"MAIN_WIDE":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0},"INSENSOR_CROP_2X":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0},"OPTICAL_TELEPHOTO":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0}}"""
        return SourceSensorDnaEntity(
            id = 0L,
            profileName = "D65 Neutral Reference",
            pipelineType = PipelineSourceType.INTERNAL_LOCKED_CAMERA.name,
            exifSignatureKey = CuratedCameraProfiles.INTERNAL_PIPELINE_KEY,
            sampleCount = 0,
            maturityScore = 100,
            wbTempBias = 0f,
            wbTintBias = 0f,
            hdrShadowLiftBias = 0f,
            hdrHighlightCompBias = 0f,
            digitalOversharpenIndex = 0f,
            denoisingPlasticityIndex = 0f,
            chromaBiasCsv = neutralChroma,
            hueBiasCsv = neutralHue,
            lensOffsetsJson = neutralLenses,
            lightingBucketsJson = CuratedCameraProfiles.defaultLightingBucketsJson(),
            skinHueCenterDeg = OklabAndStatsAnalyzer.DEFAULT_SKIN_HUE_DEG,
            skinChromaScale = 1.0f,
            aiDistilledSummary = "Referensi standar putih netral D65.",
            isActiveDefault = false,
            haloOvershootIndex = 0f,
            microVarianceDeficit = 0f,
            skinBiasDeltaL = 0f,
            skinBiasDeltaChroma = 0f
        )
    }

    private fun sanitizeSourceForCoupledLut(sourceDna: SourceSensorDnaEntity): SourceSensorDnaEntity {
        val neutralLenses = """{"ULTRA_WIDE":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0},"MAIN_WIDE":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0},"INSENSOR_CROP_2X":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0},"OPTICAL_TELEPHOTO":{"wbTemp":0.0,"wbTint":0.0,"chromaScale":1.0,"count":0}}"""
        return sourceDna.copy(
            lensOffsetsJson = neutralLenses,
            lightingBucketsJson = CuratedCameraProfiles.defaultLightingBucketsJson()
        )
    }

    fun generateCubeLutContent(
        sourceDna: SourceSensorDnaEntity,
        targetDna: TargetCameraDnaEntity,
        sliders: EditSliders,
        exifInfo: ExifInspectionResult? = null,
        personalTaste: PersonalTasteEntity? = null,
        gridSize: Int = DEFAULT_LUT_GRID_SIZE,
        lutMode: LutExportMode = LutExportMode.PURE_TARGET_D65
    ): String {
        val safeGrid = gridSize.coerceIn(2, 65)
        val approxCapacity = safeGrid * safeGrid * safeGrid * 28 + 256
        val sw = StringWriter(approxCapacity)
        writeCubeLut(
            writer = sw,
            sourceDna = sourceDna,
            targetDna = targetDna,
            sliders = sliders,
            exifInfo = exifInfo,
            personalTaste = personalTaste,
            gridSize = safeGrid,
            lutMode = lutMode
        )
        return sw.toString()
    }

    fun writeCubeLutToStream(
        outputStream: OutputStream,
        sourceDna: SourceSensorDnaEntity,
        targetDna: TargetCameraDnaEntity,
        sliders: EditSliders,
        exifInfo: ExifInspectionResult? = null,
        personalTaste: PersonalTasteEntity? = null,
        gridSize: Int = DEFAULT_LUT_GRID_SIZE,
        lutMode: LutExportMode = LutExportMode.PURE_TARGET_D65
    ) {
        BufferedWriter(OutputStreamWriter(outputStream, Charsets.UTF_8), 64 * 1024).use { bw ->
            writeCubeLut(
                writer = bw,
                sourceDna = sourceDna,
                targetDna = targetDna,
                sliders = sliders,
                exifInfo = exifInfo,
                personalTaste = personalTaste,
                gridSize = gridSize.coerceIn(2, 65),
                lutMode = lutMode
            )
            bw.flush()
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun writeCubeLut(
        writer: Writer,
        sourceDna: SourceSensorDnaEntity,
        targetDna: TargetCameraDnaEntity,
        sliders: EditSliders,
        exifInfo: ExifInspectionResult?,
        personalTaste: PersonalTasteEntity?,
        gridSize: Int,
        lutMode: LutExportMode
    ) {
        val taste = if (sliders.applySignatureTaste && personalTaste != null) personalTaste else null
        val effectiveSource = when (lutMode) {
            LutExportMode.PURE_TARGET_D65 -> createPureNeutralD65ReferenceSource()
            LutExportMode.COUPLED_SOURCE_DNA -> sanitizeSourceForCoupledLut(sourceDna)
        }
        val params = SixStageOpticalEngine.resolveOpticalParams(
            width = 4000,
            height = 2667,
            sourceDna = effectiveSource,
            targetDna = targetDna,
            sliders = sliders,
            exifInfo = null,
            taste = taste,
            capabilities = null,
            preferGpu = false
        )

        val modeTag = if (lutMode == LutExportMode.COUPLED_SOURCE_DNA) "Coupled DNA" else "Pure D65"
        val cleanTitle = "G-ColorLab - ${targetDna.name} ($modeTag)"
            .replace("\"", "'")
            .replace(Regex("[\\r\\n]+"), " ")
            .trim()
            .take(96)

        writer.write("# Generated by G-ColorLab 6-Stage Optical Physics Engine ($modeTag)\n")
        writer.write("# Color Space: sRGB [0.0..1.0] | Oklab 12-Band Cross-Talk + 3D Skin Ellipsoid\n")
        writer.write("TITLE \"$cleanTitle\"\n")
        writer.write("LUT_3D_SIZE $gridSize\n")
        writer.write("DOMAIN_MIN 0.0 0.0 0.0\n")
        writer.write("DOMAIN_MAX 1.0 1.0 1.0\n")

        val maxIdx = (gridSize - 1).coerceAtLeast(1).toFloat()
        val oklabBuf = FloatArray(3)
        val linOutBuf = FloatArray(3)
        val bandWBuf = FloatArray(SPECTRAL_BAND_COUNT)
        val srgbOut = FloatArray(3)

        for (bIdx in 0 until gridSize) {
            val inB = bIdx.toFloat() / maxIdx
            for (gIdx in 0 until gridSize) {
                val inG = gIdx.toFloat() / maxIdx
                for (rIdx in 0 until gridSize) {
                    val inR = rIdx.toFloat() / maxIdx
                    evaluatePointColorTransform(
                        srgbR = inR,
                        srgbG = inG,
                        srgbB = inB,
                        p = params,
                        oklabScratch = oklabBuf,
                        linOutScratch = linOutBuf,
                        bandWeightsScratch = bandWBuf,
                        outSrgb = srgbOut
                    )
                    writer.write(
                        String.format(
                            Locale.US,
                            "%.6f %.6f %.6f\n",
                            srgbOut[0],
                            srgbOut[1],
                            srgbOut[2]
                        )
                    )
                }
            }
        }
    }

    fun evaluatePointColorTransform(
        srgbR: Float,
        srgbG: Float,
        srgbB: Float,
        p: ResolvedOpticalParams,
        oklabScratch: FloatArray = FloatArray(3),
        linOutScratch: FloatArray = FloatArray(3),
        bandWeightsScratch: FloatArray = FloatArray(SPECTRAL_BAND_COUNT),
        outSrgb: FloatArray
    ) {
        if (p.effStrength <= 0.001f) {
            outSrgb[0] = srgbR.coerceIn(0f, 1f)
            outSrgb[1] = srgbG.coerceIn(0f, 1f)
            outSrgb[2] = srgbB.coerceIn(0f, 1f)
            return
        }

        val rLin = (srgb01ToLinear(srgbR) * p.rGain).coerceAtLeast(0f)
        val gLin = (srgb01ToLinear(srgbG) * p.gGain).coerceAtLeast(0f)
        val bLin = (srgb01ToLinear(srgbB) * p.bGain).coerceAtLeast(0f)

        OklabAndStatsAnalyzer.linearRgbToOklab(rLin, gLin, bLin, oklabScratch)
        var okL = oklabScratch[0]
        var okA = oklabScratch[1]
        var okB = oklabScratch[2]

        var chroma = sqrt(okA * okA + okB * okB)
        var hueDeg = if (chroma > 1e-5f) OklabAndStatsAnalyzer.hueDegrees(okA, okB) else 0f

        val strengthClamped = min(1f, p.effStrength)
        val rawSkinEllipsoid = OklabAndStatsAnalyzer.computeSkinEllipsoidWeight(
            okL = okL,
            chroma = chroma,
            hueDeg = hueDeg,
            skinHueCenterDeg = p.skinHueCenterDeg
        )
        val skinWeight = (rawSkinEllipsoid * p.effSkinLock).coerceIn(0f, 0.96f)

        okL = (okL - p.skinBiasDeltaL * skinWeight * strengthClamped).coerceIn(0f, 1f)
        chroma = (chroma - p.skinBiasDeltaChroma * skinWeight * strengthClamped).coerceAtLeast(0f)

        OklabAndStatsAnalyzer.computeBandWeights12(hueDeg, bandWeightsScratch)

        var srcSatDiv = 0f
        var srcHueCorr = 0f
        for (b in 0 until SPECTRAL_BAND_COUNT) {
            srcSatDiv += bandWeightsScratch[b] * p.srcChromaBias12[b]
            srcHueCorr -= bandWeightsScratch[b] * p.srcHueBias12[b]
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
            val bw = bandWeightsScratch[b]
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

        OklabAndStatsAnalyzer.oklabToLinearRgb(okL, okA, okB, linOutScratch)
        outSrgb[0] = linearToSrgb01(linOutScratch[0])
        outSrgb[1] = linearToSrgb01(linOutScratch[1])
        outSrgb[2] = linearToSrgb01(linOutScratch[2])
    }

    private fun srgb01ToLinear(c: Float): Float {
        val v = c.coerceIn(0f, 1f)
        return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    private fun linearToSrgb01(linear: Float): Float {
        val clamped = linear.coerceIn(0f, 1f)
        val srgb = if (clamped <= 0.0031308f) {
            clamped * 12.92f
        } else {
            1.055f * clamped.pow(1f / 2.4f) - 0.055f
        }
        return srgb.coerceIn(0f, 1f)
    }
}
