package com.example.data

import com.example.ai.DistilledSourceAiResult
import com.example.ai.DistilledTargetAiResult
import com.example.engine.OklabAndStatsAnalyzer
import com.example.model.BandHslShift
import com.example.model.CameraBrandSystem
import com.example.model.EditSliders
import com.example.model.ExifInspectionResult
import com.example.model.ImageOpticalStats
import com.example.model.LEGACY_BAND_COUNT
import com.example.model.LightingBucket
import com.example.model.PipelineSourceType
import com.example.model.SPECTRAL_BAND_COUNT
import com.example.model.SensorTextureType
import com.example.model.SubLensCategory
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

class GColorLabRepository(private val dao: GColorLabDao) {

    val sourceProfiles: Flow<List<SourceSensorDnaEntity>> = dao.observeAllSourceProfiles()
    val targetProfiles: Flow<List<TargetCameraDnaEntity>> = dao.observeAllTargetProfiles()
    val personalTaste: Flow<PersonalTasteEntity?> = dao.observePersonalTaste()
    val savedEdits: Flow<List<SavedEditEntity>> = dao.observeSavedEdits()

    suspend fun ensureSeeded() {
        val builtIns = CuratedCameraProfiles.builtInTargetProfiles()
        val existingTargets = dao.getAllTargetProfilesOnce()
        if (existingTargets.isEmpty()) {
            dao.upsertTargetProfiles(builtIns)
        } else {
            // Non-destructive incremental seeding: insert any newly added factory presets (e.g. Kodak/Ilford)
            // while keeping existing user-enriched built-ins and custom recipes 100% untouched.
            val existingIds = existingTargets.map { it.id }.toSet()
            val missingBuiltIns = builtIns.filter { it.id !in existingIds }
            if (missingBuiltIns.isNotEmpty()) {
                dao.upsertTargetProfiles(missingBuiltIns)
            }
        }
        val existingSources = dao.getAllSourceProfilesOnce()
        if (existingSources.isEmpty()) {
            dao.upsertSourceProfile(CuratedCameraProfiles.createInitialInternalSourceProfile())
            dao.upsertSourceProfile(CuratedCameraProfiles.createInitialStockExternalProfile())
        }
        if (dao.getPersonalTasteOnce() == null) {
            dao.upsertPersonalTaste(PersonalTasteEntity())
        }
    }

    suspend fun matchOrRecommendSourceProfile(exif: ExifInspectionResult): Pair<SourceSensorDnaEntity, Boolean> {
        if (exif.isInternalLockedPipeline) {
            val internal = dao.findInternalCameraProfile()
                ?: CuratedCameraProfiles.createInitialInternalSourceProfile().also {
                    val id = dao.upsertSourceProfile(it)
                    return it.copy(id = id) to true
                }
            return internal to true
        }
        val canonicalKey = ExifAndVaultManager.normalizeImportedSignatureKey(exif.exifSignatureKey)
        val exact = dao.findSourceBySignature(canonicalKey) ?: dao.findSourceBySignature(exif.exifSignatureKey)
        if (exact != null) return exact to true

        val all = dao.getAllSourceProfilesOnce()
        // Seamless auto-upgrade if an older database row used a legacy _sw_ versioned key
        val migratedMatch = all.firstOrNull {
            ExifAndVaultManager.normalizeImportedSignatureKey(it.exifSignatureKey) == canonicalKey
        }
        if (migratedMatch != null) {
            val migrated = migratedMatch.copy(exifSignatureKey = canonicalKey)
            dao.upsertSourceProfile(migrated)
            return migrated to true
        }

        val fallback = all.firstOrNull { it.pipelineType == PipelineSourceType.EXTERNAL_GALLERY_APP.name }
            ?: all.firstOrNull()
            ?: CuratedCameraProfiles.createInitialStockExternalProfile()
        return fallback to false
    }

    suspend fun setActiveSource(id: Long) {
        dao.setActiveSourceProfile(id)
    }

    /**
     * Lifelong Cumulative Source DNA Merger (Universal Self-Calibrating ISP, Zero OEM Hardcoding):
     * Merges 12-band spectral statistics, 3D Oklab skin bias, halo overshoot ratio, micro-variance deficit,
     * and 4-category lens/lighting offsets without erasing prior knowledge.
     */
    suspend fun mergeSourceCalibrationBatch(
        signatureKey: String,
        displayLabel: String,
        isInternalPipeline: Boolean,
        sampleStats: List<Pair<ExifInspectionResult, ImageOpticalStats>>,
        aiResult: DistilledSourceAiResult?
    ): SourceSensorDnaEntity {
        if (sampleStats.isEmpty()) {
            return dao.findInternalCameraProfile() ?: CuratedCameraProfiles.createInitialInternalSourceProfile()
        }

        val canonicalSig = if (isInternalPipeline) {
            CuratedCameraProfiles.INTERNAL_PIPELINE_KEY
        } else {
            ExifAndVaultManager.normalizeImportedSignatureKey(signatureKey).ifBlank { signatureKey }
        }

        val existing = if (isInternalPipeline) {
            dao.findInternalCameraProfile()
        } else {
            dao.findSourceBySignature(canonicalSig) ?: dao.getAllSourceProfilesOnce().firstOrNull {
                ExifAndVaultManager.normalizeImportedSignatureKey(it.exifSignatureKey) == canonicalSig
            }
        }

        val addedCount = sampleStats.size
        val prevCount = existing?.sampleCount ?: 0
        val totalCount = prevCount + addedCount

        // Weighted Bayesian-style blend: prior weight stabilizes small initial counts
        val oldW = if (prevCount == 0) 1.2f else prevCount.toFloat()
        val newW = addedCount.toFloat() * (if (aiResult != null) 1.35f else 1.0f)
        val sumW = oldW + newW

        val avgL = sampleStats.map { it.second.oklabMeanL }.average().toFloat()
        val avgStdL = sampleStats.map { it.second.oklabStdL }.average().toFloat()
        val avgA = sampleStats.map { it.second.oklabMeanA }.average().toFloat()
        val avgB = sampleStats.map { it.second.oklabMeanB }.average().toFloat()
        val avgHf = sampleStats.map { it.second.hfSharpnessIndex }.average().toFloat()
        val avgSmooth = sampleStats.map { it.second.shadowSmoothness }.average().toFloat()
        val avgHalo = sampleStats.map { it.second.haloOvershootIndex }.average().toFloat()
        val avgMicroDeficit = sampleStats.map { it.second.microVarianceDeficit }.average().toFloat()
        val avgSkinHue = sampleStats.map { OklabAndStatsAnalyzer.resolveSkinHueCenter(it.second.skinHueDeg) }
            .average().toFloat()
        val avgSkinChroma = sampleStats.map { it.second.skinChroma }.average().toFloat()
        val avgSkinDeltaL = sampleStats.map { it.second.skinBiasDeltaL }.average().toFloat()
        val avgSkinDeltaChroma = sampleStats.map { it.second.skinBiasDeltaChroma }.average().toFloat()

        // Universal ISP Neutralization Biases relative to neutral optical anchor
        val measuredWbTemp = (avgB - 0.016f).coerceIn(-0.28f, 0.28f) + (aiResult?.wbTempBiasDelta ?: 0f)
        val measuredWbTint = (avgA - 0.010f).coerceIn(-0.25f, 0.25f) + (aiResult?.wbTintBiasDelta ?: 0f)
        val measuredHdrShadow = ((avgL - 0.48f).coerceAtLeast(0f) * 1.2f + (0.24f - avgStdL).coerceAtLeast(0f))
            .coerceIn(0.02f, 0.42f).let { base -> aiResult?.hdrShadowBias ?: base }
        val measuredHdrHighlight = ((0.24f - avgStdL).coerceAtLeast(0f) * 1.3f)
            .coerceIn(0.02f, 0.40f)
        val measuredOversharpen = aiResult?.oversharpenSeverity ?: avgHf.coerceIn(0.08f, 0.92f)
        val measuredPlasticity = aiResult?.denoisingSeverity ?: avgSmooth.coerceIn(0.08f, 0.90f)

        val measuredHaloOvershoot = if (aiResult != null) {
            (avgHalo * 0.60f + aiResult.haloOvershootSeverity * 0.40f).coerceIn(0.04f, 0.96f)
        } else {
            avgHalo.coerceIn(0.04f, 0.96f)
        }
        val measuredMicroDeficit = if (aiResult != null) {
            (avgMicroDeficit * 0.65f + aiResult.microVarianceDeficit * 0.35f).coerceIn(0.04f, 0.94f)
        } else {
            avgMicroDeficit.coerceIn(0.04f, 0.94f)
        }
        val measuredSkinDeltaL = if (aiResult != null) {
            (avgSkinDeltaL * 0.65f + aiResult.skinBiasDeltaL * 0.35f).coerceIn(-0.09f, 0.09f)
        } else {
            avgSkinDeltaL.coerceIn(-0.09f, 0.09f)
        }
        val measuredSkinDeltaChroma = if (aiResult != null) {
            (avgSkinDeltaChroma * 0.65f + aiResult.skinBiasDeltaChroma * 0.35f).coerceIn(-0.035f, 0.035f)
        } else {
            avgSkinDeltaChroma.coerceIn(-0.035f, 0.035f)
        }

        val avgBandSat12 = FloatArray(SPECTRAL_BAND_COUNT) { band ->
            val rawSat = sampleStats.map {
                it.second.bandSaturationMean.getOrElse(band) { 0.10f }
            }.average().toFloat()
            val aiScale = aiResult?.bandExcessSaturation?.getOrNull(band) ?: 1.0f
            ((rawSat / 0.105f).coerceIn(0.82f, 1.36f) * 0.55f + aiScale * 0.45f).coerceIn(0.80f, 1.40f)
        }
        val avgBandHue12 = FloatArray(SPECTRAL_BAND_COUNT) { band ->
            val rawHue = sampleStats.map {
                it.second.bandHueBiasDeg.getOrElse(band) { 0f }
            }.average().toFloat()
            val aiHue = aiResult?.bandHueSkewDeg?.getOrNull(band) ?: 0f
            (rawHue * 0.5f + aiHue * 0.5f).coerceIn(-18f, 18f)
        }

        val prevChroma12 = parseSpectralCsv12(existing?.chromaBiasCsv, 1.0f)
        val prevHue12 = parseSpectralCsv12(existing?.hueBiasCsv, 0.0f)
        val mergedChroma12 = FloatArray(SPECTRAL_BAND_COUNT) { i ->
            (prevChroma12[i] * oldW + avgBandSat12[i] * newW) / sumW
        }
        val mergedHue12 = FloatArray(SPECTRAL_BAND_COUNT) { i ->
            (prevHue12[i] * oldW + avgBandHue12[i] * newW) / sumW
        }

        val lensJson = updateLensOffsetsJson(
            existing?.lensOffsetsJson ?: CuratedCameraProfiles.defaultLensOffsetsJson(),
            sampleStats
        )
        val lightJson = updateLightingBucketsJson(
            existing?.lightingBucketsJson ?: CuratedCameraProfiles.defaultLightingBucketsJson(),
            sampleStats
        )

        val coveredLenses = countNonZeroEntries(lensJson)
        val coveredLights = countNonZeroEntries(lightJson)
        val sampleProgress = min(
            48,
            (kotlin.math.ln(1.0 + totalCount.toDouble()) * 11.5).roundToInt() + min(16, totalCount / 3)
        )
        val maturity = min(
            100,
            20 + sampleProgress + coveredLenses * 6 + coveredLights * 4 + (if (aiResult != null) 8 else 0)
        )

        val base = existing ?: SourceSensorDnaEntity(
            profileName = displayLabel,
            pipelineType = if (isInternalPipeline) PipelineSourceType.INTERNAL_LOCKED_CAMERA.name
            else PipelineSourceType.EXTERNAL_GALLERY_APP.name,
            exifSignatureKey = canonicalSig,
            sampleCount = 0,
            maturityScore = 20,
            wbTempBias = measuredWbTemp,
            wbTintBias = measuredWbTint,
            hdrShadowLiftBias = measuredHdrShadow,
            hdrHighlightCompBias = measuredHdrHighlight,
            digitalOversharpenIndex = measuredOversharpen,
            denoisingPlasticityIndex = measuredPlasticity,
            chromaBiasCsv = formatCsvFloats(mergedChroma12),
            hueBiasCsv = formatCsvFloats(mergedHue12),
            lensOffsetsJson = lensJson,
            lightingBucketsJson = lightJson,
            skinHueCenterDeg = avgSkinHue,
            skinChromaScale = (avgSkinChroma / OklabAndStatsAnalyzer.ANCHOR_SKIN_CHROMA).coerceIn(0.80f, 1.25f),
            aiDistilledSummary = "",
            isActiveDefault = existing?.isActiveDefault ?: false,
            haloOvershootIndex = measuredHaloOvershoot,
            microVarianceDeficit = measuredMicroDeficit,
            skinBiasDeltaL = measuredSkinDeltaL,
            skinBiasDeltaChroma = measuredSkinDeltaChroma
        )

        val prevSkinCenter = OklabAndStatsAnalyzer.resolveSkinHueCenter(base.skinHueCenterDeg)
        val targetSkinChromaScale = (avgSkinChroma / OklabAndStatsAnalyzer.ANCHOR_SKIN_CHROMA).coerceIn(0.80f, 1.25f)

        val summaryText = aiResult?.summaryIndonesian?.takeIf { it.isNotBlank() }
            ?: "Terkalibrasi mandiri dari $totalCount sampel ($coveredLenses sub-lensa • $coveredLights kondisi cahaya)."

        val updated = base.copy(
            profileName = existing?.profileName ?: displayLabel,
            exifSignatureKey = canonicalSig,
            sampleCount = totalCount,
            maturityScore = maturity,
            wbTempBias = (base.wbTempBias * oldW + measuredWbTemp * newW) / sumW,
            wbTintBias = (base.wbTintBias * oldW + measuredWbTint * newW) / sumW,
            hdrShadowLiftBias = (base.hdrShadowLiftBias * oldW + measuredHdrShadow * newW) / sumW,
            hdrHighlightCompBias = (base.hdrHighlightCompBias * oldW + measuredHdrHighlight * newW) / sumW,
            digitalOversharpenIndex = (base.digitalOversharpenIndex * oldW + measuredOversharpen * newW) / sumW,
            denoisingPlasticityIndex = (base.denoisingPlasticityIndex * oldW + measuredPlasticity * newW) / sumW,
            chromaBiasCsv = formatCsvFloats(mergedChroma12),
            hueBiasCsv = formatCsvFloats(mergedHue12),
            lensOffsetsJson = lensJson,
            lightingBucketsJson = lightJson,
            skinHueCenterDeg = (prevSkinCenter * oldW + avgSkinHue * newW) / sumW,
            skinChromaScale = (base.skinChromaScale * oldW + targetSkinChromaScale * newW) / sumW,
            aiDistilledSummary = summaryText,
            updatedAt = System.currentTimeMillis(),
            haloOvershootIndex = (base.haloOvershootIndex * oldW + measuredHaloOvershoot * newW) / sumW,
            microVarianceDeficit = (base.microVarianceDeficit * oldW + measuredMicroDeficit * newW) / sumW,
            skinBiasDeltaL = (base.skinBiasDeltaL * oldW + measuredSkinDeltaL * newW) / sumW,
            skinBiasDeltaChroma = (base.skinBiasDeltaChroma * oldW + measuredSkinDeltaChroma * newW) / sumW
        )

        val savedId = dao.upsertSourceProfile(updated)
        val finalId = if (updated.id != 0L) updated.id else savedId
        return updated.copy(id = finalId)
    }

    /**
     * Scene-Normalized Target Camera Reference Lab Merger:
     * Applies Oklab regularization (lambda in [0.30..0.45]) and global scene illumination de-biasing
     * before extracting 12-band 3D Color Cross-Talk so night/tungsten reference samples never skew
     * daylight white balance or exposure.
     */
    suspend fun mergeTargetReferenceBatch(
        targetIdToEnrich: String?,
        customName: String,
        brandSystem: CameraBrandSystem,
        statsList: List<ImageOpticalStats>,
        aiResult: DistilledTargetAiResult?
    ): TargetCameraDnaEntity {
        val rawAvgL = statsList.map { it.oklabMeanL }.average().toFloat()
        val rawAvgStdL = statsList.map { it.oklabStdL }.average().toFloat()
        val rawAvgA = statsList.map { it.oklabMeanA }.average().toFloat()
        val avgStdA = statsList.map { it.oklabStdA }.average().toFloat()
        val rawAvgB = statsList.map { it.oklabMeanB }.average().toFloat()
        val avgStdB = statsList.map { it.oklabStdB }.average().toFloat()
        val avgPop = statsList.map { it.mfPopIndex }.average().toFloat().coerceIn(0.45f, 0.92f)
        val avgP05 = statsList.map { it.quantileP05 }.average().toFloat()
        val avgP95 = statsList.map { it.quantileP95 }.average().toFloat()

        val existing = targetIdToEnrich?.let { dao.findTargetById(it) }
        val lambda = (existing?.regularizationLambda ?: DEFAULT_REGULARIZATION_LAMBDA).coerceIn(0.30f, 0.45f)
        val normDist = regularizeTargetDistribution(
            rawMeanL = rawAvgL,
            rawStdL = rawAvgStdL,
            rawMeanA = rawAvgA,
            rawMeanB = rawAvgB,
            lambda = lambda
        )

        val added = statsList.size

        val defaultTexture = when (brandSystem) {
            CameraBrandSystem.LEICA -> SensorTextureType.LEICA_FINE_CMOS
            CameraBrandSystem.RICOH_GR -> SensorTextureType.RICOH_SLIDE_GRIT
            CameraBrandSystem.FUJIFILM -> SensorTextureType.FUJI_XTRANS_6X6
            CameraBrandSystem.HASSELBLAD -> SensorTextureType.HASSELBLAD_PURE_16BIT
            CameraBrandSystem.KODAK -> SensorTextureType.KODAK_PORTRA_TGRAIN
            CameraBrandSystem.ILFORD -> SensorTextureType.ILFORD_HP5_CUBIC_400
            CameraBrandSystem.CUSTOM_USER -> SensorTextureType.LEICA_FINE_CMOS
        }

        // Normalize P05/P95 relative to scene exposure deviation so dark night frames don't crush daytime shadows
        val exposureShift = (rawAvgL - ANCHOR_TARGET_MEAN_L).coerceIn(-0.22f, 0.22f)
        val debiasedP05 = (avgP05 - exposureShift * 0.45f).coerceIn(0.01f, 0.25f)
        val debiasedP95 = (avgP95 - exposureShift * 0.45f).coerceIn(0.72f, 0.99f)

        val derivedShadowToe = aiResult?.shadowToe
            ?: ((0.12f - debiasedP05).coerceAtLeast(0.04f) * 2.2f).coerceIn(0.05f, 0.42f)
        val derivedShoulder = aiResult?.highlightShoulder
            ?: ((1.0f - debiasedP95) * 2.4f + 0.35f).coerceIn(0.40f, 0.82f)

        if (existing != null) {
            val oldW = existing.referenceSampleCount.coerceAtLeast(10).toFloat()
            val newW = (added * 10).toFloat()
            val sumW = oldW + newW

            val oldShd = CuratedCameraProfiles.decodeBandHsl(existing.shadowHslJson).normalized12()
            val oldMid = CuratedCameraProfiles.decodeBandHsl(existing.midtoneHslJson).normalized12()
            val oldHi = CuratedCameraProfiles.decodeBandHsl(existing.highlightHslJson).normalized12()

            val newShd = aiResult?.shadowHsl?.normalized12() ?: oldShd
            val newMid = aiResult?.midtoneHsl?.normalized12() ?: oldMid
            val newHi = aiResult?.highlightHsl?.normalized12() ?: oldHi

            fun blendShift(a: BandHslShift, b: BandHslShift): BandHslShift = BandHslShift(
                hueDeg = FloatArray(SPECTRAL_BAND_COUNT) { i -> (a.hueDeg[i] * oldW + b.hueDeg[i] * newW) / sumW },
                satScale = FloatArray(SPECTRAL_BAND_COUNT) { i -> (a.satScale[i] * oldW + b.satScale[i] * newW) / sumW },
                lumOffset = FloatArray(SPECTRAL_BAND_COUNT) { i -> (a.lumOffset[i] * oldW + b.lumOffset[i] * newW) / sumW }
            )

            val updated = existing.copy(
                oklabMeanL = (existing.oklabMeanL * oldW + normDist.meanL * newW) / sumW,
                oklabStdL = (existing.oklabStdL * oldW + normDist.stdL * newW) / sumW,
                oklabMeanA = (existing.oklabMeanA * oldW + normDist.meanA * newW) / sumW,
                oklabStdA = (existing.oklabStdA * oldW + avgStdA.coerceIn(0.002f, 0.070f) * newW) / sumW,
                oklabMeanB = (existing.oklabMeanB * oldW + normDist.meanB * newW) / sumW,
                oklabStdB = (existing.oklabStdB * oldW + avgStdB.coerceIn(0.002f, 0.072f) * newW) / sumW,
                shadowToe = (existing.shadowToe * oldW + derivedShadowToe * newW) / sumW,
                highlightShoulder = (existing.highlightShoulder * oldW + derivedShoulder * newW) / sumW,
                shadowHslJson = CuratedCameraProfiles.encodeBandHsl(blendShift(oldShd, newShd)),
                midtoneHslJson = CuratedCameraProfiles.encodeBandHsl(blendShift(oldMid, newMid)),
                highlightHslJson = CuratedCameraProfiles.encodeBandHsl(blendShift(oldHi, newHi)),
                midFreqPopBoost = (existing.midFreqPopBoost * oldW + (aiResult?.midFreqPop ?: avgPop) * newW) / sumW,
                referenceSampleCount = existing.referenceSampleCount + added,
                aiOpticalNotes = aiResult?.opticalNotesIndonesian?.takeIf { it.isNotBlank() } ?: existing.aiOpticalNotes,
                updatedAt = System.currentTimeMillis(),
                regularizationLambda = normDist.effectiveLambda
            )
            dao.upsertTargetProfile(updated)
            return updated
        } else {
            val newId = "ref_${brandSystem.name.lowercase(Locale.US)}_${System.currentTimeMillis()}"
            val castMagnitude = kotlin.math.hypot(normDist.globalCastA, normDist.globalCastB)
            val castDampening = (1f - (castMagnitude * 3.5f).coerceIn(0f, 0.45f))

            val fallbackMid = BandHslShift(
                hueDeg = FloatArray(SPECTRAL_BAND_COUNT) { idx ->
                    val rawHue = statsList.map { it.bandHueBiasDeg.getOrElse(idx) { 0f } }.average().toFloat()
                    (rawHue * castDampening).coerceIn(-16f, 16f)
                },
                satScale = FloatArray(SPECTRAL_BAND_COUNT) { idx ->
                    val rawSat = statsList.map { it.bandSaturationMean.getOrElse(idx) { 0.10f } }.average().toFloat()
                    val ratio = (rawSat / 0.105f).coerceIn(0.76f, 1.24f)
                    1f + (ratio - 1f) * castDampening
                }
            )
            val shdHsl = (aiResult?.shadowHsl ?: BandHslShift(
                hueDeg = FloatArray(SPECTRAL_BAND_COUNT) { i -> fallbackMid.hueDeg[i] * 0.9f },
                satScale = FloatArray(SPECTRAL_BAND_COUNT) { i -> (fallbackMid.satScale[i] * 0.95f).coerceIn(0.72f, 1.24f) }
            )).normalized12()
            val midHsl = (aiResult?.midtoneHsl ?: fallbackMid).normalized12()
            val hiHsl = (aiResult?.highlightHsl ?: BandHslShift(
                hueDeg = FloatArray(SPECTRAL_BAND_COUNT) { i -> midHsl.hueDeg[i] * 0.45f },
                satScale = FloatArray(SPECTRAL_BAND_COUNT) { 0.94f }
            )).normalized12()

            // De-biased split-toning residual after subtracting scene illumination cast
            val residualA = (normDist.meanA - ANCHOR_TARGET_MEAN_A)
            val residualB = (normDist.meanB - ANCHOR_TARGET_MEAN_B)

            val created = TargetCameraDnaEntity(
                id = newId,
                name = customName.ifBlank { "${brandSystem.displayName} Reference DNA" },
                brandSystem = brandSystem.name,
                subtitle = "Scene-Normalized DNA • $added Sampel Asli",
                description = aiResult?.opticalNotesIndonesian?.takeIf { it.isNotBlank() }
                    ?: "Diekstrak dengan regularisasi Oklab (λ=${String.format(Locale.US, "%.2f", normDist.effectiveLambda)}) dan cross-talk 12-pita bebas bias iluminasi.",
                oklabMeanL = normDist.meanL,
                oklabStdL = normDist.stdL,
                oklabMeanA = normDist.meanA,
                oklabStdA = avgStdA.coerceIn(0.002f, 0.070f),
                oklabMeanB = normDist.meanB,
                oklabStdB = avgStdB.coerceIn(0.002f, 0.072f),
                shadowToe = derivedShadowToe,
                midtoneGamma = aiResult?.midtoneGamma ?: 0.97f,
                highlightShoulder = derivedShoulder,
                blackFloorLift = (debiasedP05 * 0.24f).coerceIn(0.005f, 0.030f),
                splitShadowTintA = (residualA * 0.30f).coerceIn(-0.012f, 0.012f),
                splitShadowTintB = (residualB * 0.30f).coerceIn(-0.014f, 0.014f),
                splitHighlightTintA = (residualA * 0.25f).coerceIn(-0.010f, 0.012f),
                splitHighlightTintB = (residualB * 0.40f + 0.004f).coerceIn(-0.008f, 0.020f),
                shadowHslJson = CuratedCameraProfiles.encodeBandHsl(shdHsl),
                midtoneHslJson = CuratedCameraProfiles.encodeBandHsl(midHsl),
                highlightHslJson = CuratedCameraProfiles.encodeBandHsl(hiHsl),
                midFreqPopBoost = aiResult?.midFreqPop ?: avgPop,
                hfEdgeSoftening = 0.70f,
                preCurveCos4Vignette = aiResult?.lensVignette ?: 0.34f,
                redHalationStrength = aiResult?.halation ?: 0.28f,
                microTextureType = defaultTexture.name,
                defaultGrain = aiResult?.grain ?: 0.34f,
                skinProtectionDefault = 0.90f,
                isMonochrome = avgStdA < 0.006f && avgStdB < 0.006f,
                referenceSampleCount = added,
                isBuiltIn = false,
                isCustomRecipe = false,
                aiOpticalNotes = aiResult?.opticalNotesIndonesian.orEmpty(),
                sortOrder = 50,
                regularizationLambda = normDist.effectiveLambda
            )
            dao.upsertTargetProfile(created)
            return created
        }
    }

    suspend fun saveCustomUserRecipe(
        recipeName: String,
        baseTarget: TargetCameraDnaEntity,
        sliders: EditSliders
    ): TargetCameraDnaEntity {
        val custom = baseTarget.copy(
            id = "recipe_${System.currentTimeMillis()}",
            name = recipeName.trim().ifBlank { "${baseTarget.name} Custom" },
            brandSystem = CameraBrandSystem.CUSTOM_USER.name,
            subtitle = "Berbasis ${baseTarget.name} • Intensitas ${(sliders.intensity * 100).roundToInt()}%",
            midFreqPopBoost = sliders.opticalPopDeDigitalize.coerceIn(0f, 1f),
            defaultGrain = sliders.microTextureGrain.coerceIn(0f, 1f),
            redHalationStrength = sliders.emulsionHalation.coerceIn(0f, 1f),
            preCurveCos4Vignette = sliders.lensFalloff.coerceIn(0f, 0.85f),
            skinProtectionDefault = sliders.skinToneLock.coerceIn(0f, 1f),
            isMonochrome = baseTarget.isMonochrome || sliders.isMonochromeOverride,
            isBuiltIn = false,
            isCustomRecipe = true,
            savedSliderIntensity = sliders.intensity,
            savedSliderWarmth = sliders.warmthBias,
            sortOrder = 100,
            updatedAt = System.currentTimeMillis()
        )
        dao.upsertTargetProfile(custom)
        return custom
    }

    suspend fun recordUserTasteAndHistory(
        outputUri: String,
        sourceProfile: SourceSensorDnaEntity,
        targetProfile: TargetCameraDnaEntity,
        exifInfo: ExifInspectionResult?,
        sliders: EditSliders
    ) {
        val curTaste = dao.getPersonalTasteOnce() ?: PersonalTasteEntity()
        val alpha = 0.22f // Smooth EMA adaptation to user's personal eye
        val intDelta = (sliders.intensity - 1.0f).coerceIn(-0.4f, 0.4f)
        val popDelta = (sliders.opticalPopDeDigitalize - targetProfile.midFreqPopBoost).coerceIn(-0.4f, 0.4f)
        val grainDelta = (sliders.microTextureGrain - targetProfile.defaultGrain).coerceIn(-0.4f, 0.4f)
        val halDelta = (sliders.emulsionHalation - targetProfile.redHalationStrength).coerceIn(-0.4f, 0.4f)
        val fallDelta = (sliders.lensFalloff - targetProfile.preCurveCos4Vignette).coerceIn(-0.4f, 0.4f)

        dao.upsertPersonalTaste(
            curTaste.copy(
                editCount = curTaste.editCount + 1,
                preferredIntensityDelta = curTaste.preferredIntensityDelta * (1f - alpha) + intDelta * alpha,
                preferredPopDelta = curTaste.preferredPopDelta * (1f - alpha) + popDelta * alpha,
                preferredWarmthDelta = curTaste.preferredWarmthDelta * (1f - alpha) + sliders.warmthBias * alpha,
                preferredGrainDelta = curTaste.preferredGrainDelta * (1f - alpha) + grainDelta * alpha,
                preferredHalationDelta = curTaste.preferredHalationDelta * (1f - alpha) + halDelta * alpha,
                preferredFalloffDelta = curTaste.preferredFalloffDelta * (1f - alpha) + fallDelta * alpha,
                preferredSkinLock = curTaste.preferredSkinLock * (1f - alpha) + sliders.skinToneLock * alpha,
                updatedAt = System.currentTimeMillis()
            )
        )

        dao.insertSavedEdit(
            SavedEditEntity(
                outputUri = outputUri,
                sourceProfileName = sourceProfile.profileName,
                targetProfileName = targetProfile.name,
                brandName = targetProfile.brandSystem,
                subLensLabel = exifInfo?.subLens?.shortTag ?: SubLensCategory.MAIN_WIDE.shortTag,
                lightingLabel = exifInfo?.detectedLighting?.label ?: LightingBucket.DAYLIGHT.label,
                exifSummary = exifInfo?.let { "${it.focalLength35mm}mm • f/${it.fNumber} • ISO ${it.iso}" } ?: "26mm • Master Optical"
            )
        )
    }

    suspend fun exportVaultJson(): String {
        val sources = dao.getAllSourceProfilesOnce()
        val targets = dao.getAllTargetProfilesOnce()
        val taste = dao.getPersonalTasteOnce()
        return ExifAndVaultManager.serializeVaultJson(sources, targets, taste)
    }

    /**
     * Restores .gclab vaults via Non-Destructive Upsert / Merge:
     * - Updates matching SourceSensorDna (by normalized exifSignatureKey) or TargetCameraDna (by id)
     *   and inserts new entries WITHOUT deleting any other locally trained user profiles.
     * - Strictly protects all 15 `isBuiltIn = true` factory presets against tampering/deletion.
     * - Recognizes all CameraBrandSystem (including KODAK & ILFORD) and all 7 MicroTextureType values,
     *   while remaining 100% backward-compatible with legacy 6-band gcolorlab_vault_v1 files.
     */
    suspend fun restoreVaultJson(rawJson: String): Int {
        if (rawJson.length > MAX_VAULT_CHARS) {
            throw IllegalArgumentException("Ukuran berkas .gclab melebihi batas aman.")
        }
        val root = JSONObject(rawJson)
        if (root.optString("format") != "gcolorlab_vault_v1") {
            throw IllegalArgumentException("Format berkas .gclab tidak dikenali.")
        }
        val builtInMap = CuratedCameraProfiles.builtInTargetProfiles().associateBy { it.id }
        var restoredItems = 0
        var preferredActiveSourceId: Long? = null

        val srcArr = root.optJSONArray("sources")
        if (srcArr != null) {
            val count = min(srcArr.length(), MAX_VAULT_ARRAY_ITEMS)
            for (i in 0 until count) {
                val o = srcArr.getJSONObject(i)
                val rawSig = o.optString("exifSignatureKey", "").trim().take(120)
                val sig = ExifAndVaultManager.normalizeImportedSignatureKey(rawSig)
                if (sig.isBlank()) continue

                val isInternal = sig == CuratedCameraProfiles.INTERNAL_PIPELINE_KEY
                val existing = if (isInternal) {
                    dao.findInternalCameraProfile() ?: dao.findSourceBySignature(sig)
                } else {
                    dao.findSourceBySignature(sig) ?: dao.getAllSourceProfilesOnce().firstOrNull {
                        ExifAndVaultManager.normalizeImportedSignatureKey(it.exifSignatureKey) == sig
                    }
                }

                // Enforce single INTERNAL_LOCKED_CAMERA invariant; all other keys use EXTERNAL_GALLERY_APP
                val resolvedPipeline = if (isInternal) {
                    PipelineSourceType.INTERNAL_LOCKED_CAMERA.name
                } else {
                    PipelineSourceType.EXTERNAL_GALLERY_APP.name
                }

                val rawSkinDeg = clampVaultFloat(o.optDouble("skinHueCenterDeg", 52.0), 52f, 0f, 72f)
                val resolvedSkinDeg = OklabAndStatsAnalyzer.resolveSkinHueCenter(rawSkinDeg)
                val oversharpen = clampVaultFloat(o.optDouble("digitalOversharpenIndex", 0.4), 0.4f, 0f, 1.0f)
                val plasticity = clampVaultFloat(o.optDouble("denoisingPlasticityIndex", 0.4), 0.4f, 0f, 1.0f)
                val wantsActive = o.optBoolean("isActiveDefault", false)

                val entity = SourceSensorDnaEntity(
                    id = existing?.id ?: 0L,
                    profileName = o.optString("profileName", "Profil Sensor").trim().take(80).ifBlank { "Profil Sensor" },
                    pipelineType = resolvedPipeline,
                    exifSignatureKey = sig,
                    sampleCount = o.optInt("sampleCount", 1).coerceIn(0, 100_000),
                    maturityScore = o.optInt("maturityScore", 50).coerceIn(0, 100),
                    wbTempBias = clampVaultFloat(o.optDouble("wbTempBias", 0.0), 0f, -0.35f, 0.35f),
                    wbTintBias = clampVaultFloat(o.optDouble("wbTintBias", 0.0), 0f, -0.35f, 0.35f),
                    hdrShadowLiftBias = clampVaultFloat(o.optDouble("hdrShadowLiftBias", 0.1), 0.1f, 0f, 0.50f),
                    hdrHighlightCompBias = clampVaultFloat(o.optDouble("hdrHighlightCompBias", 0.1), 0.1f, 0f, 0.50f),
                    digitalOversharpenIndex = oversharpen,
                    denoisingPlasticityIndex = plasticity,
                    chromaBiasCsv = formatCsvFloats(
                        parseSpectralCsv12(o.optString("chromaBiasCsv", "1,1,1,1,1,1"), 1.0f)
                            .map { it.coerceIn(0.70f, 1.50f) }.toFloatArray()
                    ),
                    hueBiasCsv = formatCsvFloats(
                        parseSpectralCsv12(o.optString("hueBiasCsv", "0,0,0,0,0,0"), 0.0f)
                            .map { it.coerceIn(-25f, 25f) }.toFloatArray()
                    ),
                    lensOffsetsJson = sanitizeLensOffsetsJson(
                        o.optString("lensOffsetsJson", CuratedCameraProfiles.defaultLensOffsetsJson()).take(4096)
                    ),
                    lightingBucketsJson = sanitizeLightingBucketsJson(
                        o.optString("lightingBucketsJson", CuratedCameraProfiles.defaultLightingBucketsJson()).take(4096)
                    ),
                    skinHueCenterDeg = resolvedSkinDeg,
                    skinChromaScale = clampVaultFloat(o.optDouble("skinChromaScale", 1.0), 1f, 0.70f, 1.40f),
                    aiDistilledSummary = o.optString("aiDistilledSummary", "Dipulihkan dari brankas .gclab").take(400),
                    isActiveDefault = existing?.isActiveDefault ?: false,
                    haloOvershootIndex = clampVaultFloat(
                        o.optDouble("haloOvershootIndex", (oversharpen * 0.85f).toDouble()),
                        0.35f,
                        0.0f,
                        1.0f
                    ),
                    microVarianceDeficit = clampVaultFloat(
                        o.optDouble("microVarianceDeficit", (plasticity * 0.75f).toDouble()),
                        0.25f,
                        0.0f,
                        1.0f
                    ),
                    skinBiasDeltaL = clampVaultFloat(o.optDouble("skinBiasDeltaL", 0.0), 0f, -0.12f, 0.12f),
                    skinBiasDeltaChroma = clampVaultFloat(o.optDouble("skinBiasDeltaChroma", 0.0), 0f, -0.06f, 0.06f)
                )
                val savedRowId = dao.upsertSourceProfile(entity)
                val effectiveId = if (entity.id != 0L) entity.id else savedRowId
                if (wantsActive && preferredActiveSourceId == null) {
                    preferredActiveSourceId = effectiveId
                }
                restoredItems++
            }

            // Guarantee exactly one active default SourceSensorDna without wiping local profiles
            val allSourcesAfter = dao.getAllSourceProfilesOnce()
            if (allSourcesAfter.isNotEmpty() && allSourcesAfter.none { it.isActiveDefault }) {
                val targetActiveId = preferredActiveSourceId ?: allSourcesAfter.first().id
                dao.setActiveSourceProfile(targetActiveId)
            }
        }

        val tgtArr = root.optJSONArray("targets")
        if (tgtArr != null) {
            val count = min(tgtArr.length(), MAX_VAULT_ARRAY_ITEMS)
            for (i in 0 until count) {
                val o = tgtArr.getJSONObject(i)
                val rawId = o.optString("id", "").trim().take(80)
                if (rawId.isBlank()) continue

                val factoryBuiltIn = builtInMap[rawId]
                val incomingRefCount = o.optInt("referenceSampleCount", 1).coerceIn(1, 100_000)

                if (factoryBuiltIn != null) {
                    // Protect all 15 built-in presets: ignore non-enriched overwrites completely, and if
                    // genuinely enriched with extra reference samples, lock canonical identity & topology!
                    if (incomingRefCount <= factoryBuiltIn.referenceSampleCount) {
                        continue
                    }
                    val lockedMono = factoryBuiltIn.isMonochrome
                    dao.upsertTargetProfile(
                        factoryBuiltIn.copy(
                            oklabMeanL = clampVaultFloat(o.optDouble("oklabMeanL", factoryBuiltIn.oklabMeanL.toDouble()), factoryBuiltIn.oklabMeanL, 0.15f, 0.85f),
                            oklabStdL = clampVaultFloat(o.optDouble("oklabStdL", factoryBuiltIn.oklabStdL.toDouble()), factoryBuiltIn.oklabStdL, 0.08f, 0.42f),
                            oklabMeanA = if (lockedMono) 0f else clampVaultFloat(o.optDouble("oklabMeanA", factoryBuiltIn.oklabMeanA.toDouble()), factoryBuiltIn.oklabMeanA, -0.15f, 0.15f),
                            oklabStdA = if (lockedMono) 0f else clampVaultFloat(o.optDouble("oklabStdA", factoryBuiltIn.oklabStdA.toDouble()), factoryBuiltIn.oklabStdA, 0.0f, 0.15f),
                            oklabMeanB = if (lockedMono) 0f else clampVaultFloat(o.optDouble("oklabMeanB", factoryBuiltIn.oklabMeanB.toDouble()), factoryBuiltIn.oklabMeanB, -0.15f, 0.15f),
                            oklabStdB = if (lockedMono) 0f else clampVaultFloat(o.optDouble("oklabStdB", factoryBuiltIn.oklabStdB.toDouble()), factoryBuiltIn.oklabStdB, 0.0f, 0.15f),
                            shadowToe = clampVaultFloat(o.optDouble("shadowToe", factoryBuiltIn.shadowToe.toDouble()), factoryBuiltIn.shadowToe, 0.0f, 0.65f),
                            midtoneGamma = clampVaultFloat(o.optDouble("midtoneGamma", factoryBuiltIn.midtoneGamma.toDouble()), factoryBuiltIn.midtoneGamma, 0.70f, 1.35f),
                            highlightShoulder = clampVaultFloat(o.optDouble("highlightShoulder", factoryBuiltIn.highlightShoulder.toDouble()), factoryBuiltIn.highlightShoulder, 0.10f, 0.95f),
                            blackFloorLift = clampVaultFloat(o.optDouble("blackFloorLift", factoryBuiltIn.blackFloorLift.toDouble()), factoryBuiltIn.blackFloorLift, 0.0f, 0.08f),
                            splitShadowTintA = if (lockedMono) 0f else clampVaultFloat(o.optDouble("splitShadowTintA", factoryBuiltIn.splitShadowTintA.toDouble()), factoryBuiltIn.splitShadowTintA, -0.05f, 0.05f),
                            splitShadowTintB = if (lockedMono) 0f else clampVaultFloat(o.optDouble("splitShadowTintB", factoryBuiltIn.splitShadowTintB.toDouble()), factoryBuiltIn.splitShadowTintB, -0.05f, 0.05f),
                            splitHighlightTintA = if (lockedMono) 0f else clampVaultFloat(o.optDouble("splitHighlightTintA", factoryBuiltIn.splitHighlightTintA.toDouble()), factoryBuiltIn.splitHighlightTintA, -0.05f, 0.05f),
                            splitHighlightTintB = if (lockedMono) 0f else clampVaultFloat(o.optDouble("splitHighlightTintB", factoryBuiltIn.splitHighlightTintB.toDouble()), factoryBuiltIn.splitHighlightTintB, -0.05f, 0.05f),
                            shadowHslJson = CuratedCameraProfiles.encodeBandHsl(
                                CuratedCameraProfiles.decodeBandHsl(o.optString("shadowHslJson", factoryBuiltIn.shadowHslJson))
                            ),
                            midtoneHslJson = CuratedCameraProfiles.encodeBandHsl(
                                CuratedCameraProfiles.decodeBandHsl(o.optString("midtoneHslJson", factoryBuiltIn.midtoneHslJson))
                            ),
                            highlightHslJson = CuratedCameraProfiles.encodeBandHsl(
                                CuratedCameraProfiles.decodeBandHsl(o.optString("highlightHslJson", factoryBuiltIn.highlightHslJson))
                            ),
                            midFreqPopBoost = clampVaultFloat(o.optDouble("midFreqPopBoost", factoryBuiltIn.midFreqPopBoost.toDouble()), factoryBuiltIn.midFreqPopBoost, 0.0f, 1.0f),
                            referenceSampleCount = incomingRefCount,
                            aiOpticalNotes = o.optString("aiOpticalNotes", factoryBuiltIn.aiOpticalNotes).take(400),
                            regularizationLambda = clampVaultFloat(
                                o.optDouble("regularizationLambda", factoryBuiltIn.regularizationLambda.toDouble()),
                                factoryBuiltIn.regularizationLambda,
                                0.30f,
                                0.45f
                            ),
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    restoredItems++
                    continue
                }

                val parsedBrand = CameraBrandSystem.fromVaultOrFallback(o.optString("brandSystem"))
                val parsedTexture = SensorTextureType.fromVaultOrBrandFallback(
                    raw = o.optString("microTextureType"),
                    brand = parsedBrand
                )

                dao.upsertTargetProfile(
                    TargetCameraDnaEntity(
                        id = rawId,
                        name = o.optString("name", "Resep Optik").trim().take(80).ifBlank { "Resep Optik" },
                        brandSystem = parsedBrand.name,
                        subtitle = o.optString("subtitle", "Dipulihkan dari .gclab").take(140),
                        description = o.optString("description", "").take(500),
                        oklabMeanL = clampVaultFloat(o.optDouble("oklabMeanL", 0.5), 0.5f, 0.15f, 0.85f),
                        oklabStdL = clampVaultFloat(o.optDouble("oklabStdL", 0.23), 0.23f, 0.08f, 0.42f),
                        oklabMeanA = clampVaultFloat(o.optDouble("oklabMeanA", 0.01), 0.01f, -0.15f, 0.15f),
                        oklabStdA = clampVaultFloat(o.optDouble("oklabStdA", 0.045), 0.045f, 0.0f, 0.15f),
                        oklabMeanB = clampVaultFloat(o.optDouble("oklabMeanB", 0.02), 0.02f, -0.15f, 0.15f),
                        oklabStdB = clampVaultFloat(o.optDouble("oklabStdB", 0.05), 0.05f, 0.0f, 0.15f),
                        shadowToe = clampVaultFloat(o.optDouble("shadowToe", 0.2), 0.2f, 0.0f, 0.65f),
                        midtoneGamma = clampVaultFloat(o.optDouble("midtoneGamma", 0.97), 0.97f, 0.70f, 1.35f),
                        highlightShoulder = clampVaultFloat(o.optDouble("highlightShoulder", 0.6), 0.6f, 0.10f, 0.95f),
                        blackFloorLift = clampVaultFloat(o.optDouble("blackFloorLift", 0.01), 0.01f, 0.0f, 0.08f),
                        splitShadowTintA = clampVaultFloat(o.optDouble("splitShadowTintA", 0.0), 0.0f, -0.05f, 0.05f),
                        splitShadowTintB = clampVaultFloat(o.optDouble("splitShadowTintB", 0.0), 0.0f, -0.05f, 0.05f),
                        splitHighlightTintA = clampVaultFloat(o.optDouble("splitHighlightTintA", 0.0), 0.0f, -0.05f, 0.05f),
                        splitHighlightTintB = clampVaultFloat(o.optDouble("splitHighlightTintB", 0.01), 0.01f, -0.05f, 0.05f),
                        shadowHslJson = CuratedCameraProfiles.encodeBandHsl(
                            CuratedCameraProfiles.decodeBandHsl(o.optString("shadowHslJson", ""))
                        ),
                        midtoneHslJson = CuratedCameraProfiles.encodeBandHsl(
                            CuratedCameraProfiles.decodeBandHsl(o.optString("midtoneHslJson", ""))
                        ),
                        highlightHslJson = CuratedCameraProfiles.encodeBandHsl(
                            CuratedCameraProfiles.decodeBandHsl(o.optString("highlightHslJson", ""))
                        ),
                        midFreqPopBoost = clampVaultFloat(o.optDouble("midFreqPopBoost", 0.72), 0.72f, 0.0f, 1.0f),
                        hfEdgeSoftening = clampVaultFloat(o.optDouble("hfEdgeSoftening", 0.70), 0.70f, 0.0f, 1.0f),
                        preCurveCos4Vignette = clampVaultFloat(o.optDouble("preCurveCos4Vignette", 0.34), 0.34f, 0.0f, 0.85f),
                        redHalationStrength = clampVaultFloat(o.optDouble("redHalationStrength", 0.28), 0.28f, 0.0f, 1.0f),
                        microTextureType = parsedTexture.name,
                        defaultGrain = clampVaultFloat(o.optDouble("defaultGrain", 0.32), 0.32f, 0.0f, 1.0f),
                        skinProtectionDefault = clampVaultFloat(o.optDouble("skinProtectionDefault", 0.88), 0.88f, 0.0f, 1.0f),
                        isMonochrome = o.optBoolean("isMonochrome", false),
                        referenceSampleCount = incomingRefCount,
                        isBuiltIn = false,
                        isCustomRecipe = o.optBoolean("isCustomRecipe", true),
                        savedSliderIntensity = clampVaultFloat(o.optDouble("savedSliderIntensity", 1.0), 1.0f, 0.20f, 1.35f),
                        savedSliderWarmth = clampVaultFloat(o.optDouble("savedSliderWarmth", 0.0), 0.0f, -0.50f, 0.50f),
                        aiOpticalNotes = o.optString("aiOpticalNotes", "").take(400),
                        sortOrder = o.optInt("sortOrder", 90).coerceIn(45, 200),
                        regularizationLambda = clampVaultFloat(
                            o.optDouble("regularizationLambda", DEFAULT_REGULARIZATION_LAMBDA.toDouble()),
                            DEFAULT_REGULARIZATION_LAMBDA,
                            0.30f,
                            0.45f
                        )
                    )
                )
                restoredItems++
            }
        }

        root.optJSONObject("taste")?.let { t ->
            dao.upsertPersonalTaste(
                PersonalTasteEntity(
                    id = 1,
                    editCount = t.optInt("editCount", 1).coerceIn(0, 1_000_000),
                    preferredIntensityDelta = clampVaultFloat(t.optDouble("preferredIntensityDelta", 0.0), 0f, -0.4f, 0.4f),
                    preferredPopDelta = clampVaultFloat(t.optDouble("preferredPopDelta", 0.0), 0f, -0.4f, 0.4f),
                    preferredWarmthDelta = clampVaultFloat(t.optDouble("preferredWarmthDelta", 0.0), 0f, -0.4f, 0.4f),
                    preferredGrainDelta = clampVaultFloat(t.optDouble("preferredGrainDelta", 0.0), 0f, -0.4f, 0.4f),
                    preferredHalationDelta = clampVaultFloat(t.optDouble("preferredHalationDelta", 0.0), 0f, -0.4f, 0.4f),
                    preferredFalloffDelta = clampVaultFloat(t.optDouble("preferredFalloffDelta", 0.0), 0f, -0.4f, 0.4f),
                    preferredSkinLock = clampVaultFloat(t.optDouble("preferredSkinLock", 0.85), 0.85f, 0.0f, 1.0f)
                )
            )
            restoredItems++
        }
        return restoredItems
    }

    suspend fun deleteCustomTarget(id: String) = dao.deleteCustomTargetProfile(id)

    suspend fun deleteExternalSource(id: Long) = dao.deleteExternalSourceProfile(id)

    private fun updateLensOffsetsJson(
        currentJson: String,
        samples: List<Pair<ExifInspectionResult, ImageOpticalStats>>
    ): String {
        val root = try { JSONObject(currentJson) } catch (_: Exception) { JSONObject(CuratedCameraProfiles.defaultLensOffsetsJson()) }
        samples.groupBy { it.first.subLens }.forEach { (lens, group) ->
            val obj = root.optJSONObject(lens.name) ?: JSONObject()
            val prevCount = obj.optInt("count", 0)
            val addCount = group.size
            val oldW = prevCount.coerceAtLeast(1).toFloat()
            val newW = addCount.toFloat()
            val wbTempMeas = (group.map { it.second.oklabMeanB }.average().toFloat() - 0.016f).coerceIn(-0.18f, 0.18f)
            val wbTintMeas = (group.map { it.second.oklabMeanA }.average().toFloat() - 0.010f).coerceIn(-0.18f, 0.18f)
            val prevTemp = obj.optDouble("wbTemp", 0.0).toFloat()
            val prevTint = obj.optDouble("wbTint", 0.0).toFloat()
            obj.put("wbTemp", ((prevTemp * oldW + wbTempMeas * newW) / (oldW + newW)).toDouble())
            obj.put("wbTint", ((prevTint * oldW + wbTintMeas * newW) / (oldW + newW)).toDouble())
            obj.put("chromaScale", obj.optDouble("chromaScale", 1.0))
            obj.put("count", prevCount + addCount)
            root.put(lens.name, obj)
        }
        return root.toString()
    }

    private fun updateLightingBucketsJson(
        currentJson: String,
        samples: List<Pair<ExifInspectionResult, ImageOpticalStats>>
    ): String {
        val root = try { JSONObject(currentJson) } catch (_: Exception) { JSONObject(CuratedCameraProfiles.defaultLightingBucketsJson()) }
        samples.groupBy { it.first.detectedLighting }.forEach { (light, group) ->
            val obj = root.optJSONObject(light.name) ?: JSONObject()
            val prevCount = obj.optInt("count", 0)
            val addCount = group.size
            val oldW = prevCount.coerceAtLeast(1).toFloat()
            val newW = addCount.toFloat()
            val wbMeas = (group.map { it.second.oklabMeanB }.average().toFloat() - 0.016f).coerceIn(-0.20f, 0.20f)
            val shdMeas = (group.map { it.second.oklabMeanL }.average().toFloat() - 0.49f).coerceIn(-0.20f, 0.20f)
            val prevWb = obj.optDouble("wbAdjust", 0.0).toFloat()
            val prevShd = obj.optDouble("shadowComp", 0.0).toFloat()
            obj.put("wbAdjust", ((prevWb * oldW + wbMeas * newW) / (oldW + newW)).toDouble())
            obj.put("shadowComp", ((prevShd * oldW + shdMeas * newW) / (oldW + newW)).toDouble())
            obj.put("count", prevCount + addCount)
            root.put(light.name, obj)
        }
        return root.toString()
    }

    private fun countNonZeroEntries(jsonStr: String): Int {
        return try {
            val root = JSONObject(jsonStr)
            var count = 0
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if ((root.optJSONObject(key)?.optInt("count", 0) ?: 0) > 0) count++
            }
            count
        } catch (_: Exception) {
            0
        }
    }

    private fun sanitizeLensOffsetsJson(rawJson: String): String {
        return try {
            val parsed = JSONObject(rawJson)
            val safeOut = JSONObject()
            SubLensCategory.entries.forEach { cat ->
                val srcObj = parsed.optJSONObject(cat.name)
                    ?: (if (cat == SubLensCategory.OPTICAL_TELEPHOTO) parsed.optJSONObject("TELEPHOTO") else null)
                val wbTemp = clampVaultFloat(srcObj?.optDouble("wbTemp", 0.0) ?: 0.0, 0f, -0.25f, 0.25f)
                val wbTint = clampVaultFloat(srcObj?.optDouble("wbTint", 0.0) ?: 0.0, 0f, -0.25f, 0.25f)
                val chromaScale = clampVaultFloat(srcObj?.optDouble("chromaScale", 1.0) ?: 1.0, 1f, 0.75f, 1.35f)
                val count = (srcObj?.optInt("count", 0) ?: 0).coerceIn(0, 100_000)
                safeOut.put(
                    cat.name,
                    JSONObject()
                        .put("wbTemp", wbTemp.toDouble())
                        .put("wbTint", wbTint.toDouble())
                        .put("chromaScale", chromaScale.toDouble())
                        .put("count", count)
                )
            }
            safeOut.toString()
        } catch (_: Exception) {
            CuratedCameraProfiles.defaultLensOffsetsJson()
        }
    }

    private fun sanitizeLightingBucketsJson(rawJson: String): String {
        return try {
            val parsed = JSONObject(rawJson)
            val safeOut = JSONObject()
            LightingBucket.entries.forEach { bucket ->
                val srcObj = parsed.optJSONObject(bucket.name)
                val wbAdjust = clampVaultFloat(srcObj?.optDouble("wbAdjust", 0.0) ?: 0.0, 0f, -0.25f, 0.25f)
                val shadowComp = clampVaultFloat(srcObj?.optDouble("shadowComp", 0.0) ?: 0.0, 0f, -0.25f, 0.25f)
                val count = (srcObj?.optInt("count", 0) ?: 0).coerceIn(0, 100_000)
                safeOut.put(
                    bucket.name,
                    JSONObject()
                        .put("wbAdjust", wbAdjust.toDouble())
                        .put("shadowComp", shadowComp.toDouble())
                        .put("count", count)
                )
            }
            safeOut.toString()
        } catch (_: Exception) {
            CuratedCameraProfiles.defaultLightingBucketsJson()
        }
    }

    data class SceneNormalizedDistribution(
        val meanL: Float,
        val stdL: Float,
        val meanA: Float,
        val meanB: Float,
        val globalCastA: Float,
        val globalCastB: Float,
        val effectiveLambda: Float
    )

    companion object {
        const val MAX_VAULT_CHARS = 2 * 1024 * 1024
        const val MAX_VAULT_ARRAY_ITEMS = 200
        const val DEFAULT_REGULARIZATION_LAMBDA = 0.38f

        private const val ANCHOR_TARGET_MEAN_L = 0.50f
        private const val ANCHOR_TARGET_STD_L = 0.23f
        private const val ANCHOR_TARGET_MEAN_A = 0.008f
        private const val ANCHOR_TARGET_MEAN_B = 0.016f

        fun clampVaultFloat(raw: Double, fallback: Float, minVal: Float, maxVal: Float): Float {
            if (!raw.isFinite()) return fallback.coerceIn(minVal, maxVal)
            return raw.toFloat().coerceIn(minVal, maxVal)
        }

        fun parseCsvFloats(csv: String?, expectedSize: Int, fallback: Float): FloatArray {
            if (csv.isNullOrBlank()) return FloatArray(expectedSize) { fallback }
            val parts = csv.split(",")
            return FloatArray(expectedSize) { idx ->
                val v = parts.getOrNull(idx)?.trim()?.toFloatOrNull()
                if (v != null && v.isFinite()) v else fallback
            }
        }

        /**
         * Parses a 12-band CSV string, automatically upgrading legacy 6-band CSVs (e.g. from gcolorlab_vault_v1)
         * via smooth circular cosine interpolation around the 360° hue wheel.
         */
        fun parseSpectralCsv12(csv: String?, fallback: Float): FloatArray {
            if (csv.isNullOrBlank()) return FloatArray(SPECTRAL_BAND_COUNT) { fallback }
            val parts = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) return FloatArray(SPECTRAL_BAND_COUNT) { fallback }

            if (parts.size >= SPECTRAL_BAND_COUNT) {
                return FloatArray(SPECTRAL_BAND_COUNT) { idx ->
                    val v = parts.getOrNull(idx)?.toFloatOrNull()
                    if (v != null && v.isFinite()) v else fallback
                }
            }
            if (parts.size >= LEGACY_BAND_COUNT) {
                val arr6 = FloatArray(LEGACY_BAND_COUNT) { idx ->
                    val v = parts.getOrNull(idx)?.toFloatOrNull()
                    if (v != null && v.isFinite()) v else fallback
                }
                return BandHslShift.upgradeArrayTo12Bands(arr6, fallback)
            }
            return FloatArray(SPECTRAL_BAND_COUNT) { idx ->
                val v = parts.getOrNull(idx)?.toFloatOrNull()
                if (v != null && v.isFinite()) v else fallback
            }
        }

        fun formatCsvFloats(arr: FloatArray): String =
            arr.joinToString(",") { String.format(Locale.US, "%.4f", it) }

        /**
         * Scene-Normalized Target Reference Regularizer:
         * Regularizes sample Oklab moments toward a daylight-neutral optical anchor with lambda in [0.30..0.45]
         * so extreme lighting in reference samples (e.g., tungsten night street shots) does not corrupt
         * daytime white balance or exposure when applied to user photos.
         */
        fun regularizeTargetDistribution(
            rawMeanL: Float,
            rawStdL: Float,
            rawMeanA: Float,
            rawMeanB: Float,
            lambda: Float = DEFAULT_REGULARIZATION_LAMBDA
        ): SceneNormalizedDistribution {
            val effLambda = if (lambda.isFinite()) lambda.coerceIn(0.30f, 0.45f) else DEFAULT_REGULARIZATION_LAMBDA
            val safeL = if (rawMeanL.isFinite()) rawMeanL else ANCHOR_TARGET_MEAN_L
            val safeStdL = if (rawStdL.isFinite()) rawStdL else ANCHOR_TARGET_STD_L
            val safeA = if (rawMeanA.isFinite()) rawMeanA else ANCHOR_TARGET_MEAN_A
            val safeB = if (rawMeanB.isFinite()) rawMeanB else ANCHOR_TARGET_MEAN_B

            val regL = (safeL * (1f - effLambda) + ANCHOR_TARGET_MEAN_L * effLambda).coerceIn(0.36f, 0.64f)
            val stdWeight = effLambda * 0.75f
            val regStdL = (safeStdL * (1f - stdWeight) + ANCHOR_TARGET_STD_L * stdWeight).coerceIn(0.17f, 0.30f)
            val regA = (safeA * (1f - effLambda) + ANCHOR_TARGET_MEAN_A * effLambda).coerceIn(-0.028f, 0.032f)
            val regB = (safeB * (1f - effLambda) + ANCHOR_TARGET_MEAN_B * effLambda).coerceIn(-0.030f, 0.038f)

            val castA = (safeA - ANCHOR_TARGET_MEAN_A).coerceIn(-0.08f, 0.08f)
            val castB = (safeB - ANCHOR_TARGET_MEAN_B).coerceIn(-0.10f, 0.10f)

            return SceneNormalizedDistribution(
                meanL = regL,
                stdL = regStdL,
                meanA = regA,
                meanB = regB,
                globalCastA = castA,
                globalCastB = castB,
                effectiveLambda = effLambda
            )
        }
    }
}
