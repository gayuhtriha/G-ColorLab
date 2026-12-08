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
            val builtInMap = builtIns.associateBy { it.id }
            val existingIds = existingTargets.map { it.id }.toSet()
            val missingBuiltIns = builtIns.filter { it.id !in existingIds }
            if (missingBuiltIns.isNotEmpty()) {
                dao.upsertTargetProfiles(missingBuiltIns)
            }
            // Normalize any legacy untouched factory preset count (>0 with identical factory curve) to 0
            // so the first real user training batch transitions 100% empirically.
            val legacyUntouched = existingTargets.mapNotNull { row ->
                val factory = builtInMap[row.id] ?: return@mapNotNull null
                val untouchedCurve = row.isBuiltIn &&
                    row.referenceSampleCount > 0 &&
                    kotlin.math.abs(row.oklabMeanL - factory.oklabMeanL) < 1e-4f &&
                    kotlin.math.abs(row.oklabStdL - factory.oklabStdL) < 1e-4f &&
                    row.shadowHslJson == factory.shadowHslJson &&
                    row.midtoneHslJson == factory.midtoneHslJson &&
                    row.aiOpticalNotes == factory.aiOpticalNotes
                if (untouchedCurve) row.copy(referenceSampleCount = 0) else null
            }
            if (legacyUntouched.isNotEmpty()) {
                dao.upsertTargetProfiles(legacyUntouched)
            }
        }
        val existingSources = dao.getAllSourceProfilesOnce()
        if (existingSources.isEmpty()) {
            dao.upsertSourceProfile(CuratedCameraProfiles.createInitialInternalSourceProfile())
            dao.upsertSourceProfile(CuratedCameraProfiles.createInitialStockExternalProfile())
        } else {
            val localModel = (android.os.Build.MODEL ?: "").trim()
            if (localModel.length >= 2) {
                existingSources.forEach { src ->
                    if (src.profileName.contains(localModel, ignoreCase = true)) {
                        val sanitizedName = if (src.pipelineType == PipelineSourceType.INTERNAL_LOCKED_CAMERA.name) {
                            "Kamera Internal G-ColorLab"
                        } else {
                            "Kamera Bawaan Perangkat Utama"
                        }
                        dao.upsertSourceProfile(src.copy(profileName = sanitizedName))
                    }
                }
            }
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
     * Deterministic Empirical State Machine for Source Sensor DNA (Zero Manual Toggle):
     * - State 0 (sampleCount == 0): First real photo batch computes 100% pure empirical ISP neutralization
     *   (oldW = 0f, sampleCount = batchSize) with zero factory-prior dilution.
     * - State 1+ (sampleCount > 0): Subsequent batches merge cumulatively via Bayesian weighted average.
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

        val updated = mergeSourceBatchPure(
            existing = existing,
            canonicalSig = canonicalSig,
            displayLabel = displayLabel,
            isInternalPipeline = isInternalPipeline,
            sampleStats = sampleStats,
            aiResult = aiResult
        )

        val savedId = dao.upsertSourceProfile(updated)
        val finalId = if (updated.id != 0L) updated.id else savedId
        return updated.copy(id = finalId)
    }

    /**
     * Deterministic Empirical State Machine for Target Camera/Film DNA (Zero Manual Toggle):
     * - State 0 (referenceSampleCount == 0 on built-in preset or empty custom slot): Replaces tonal curve,
     *   Oklab moments, and 12-band cross-talk 100% empirically from the real reference batch (oldW = 0f,
     *   with light numerical-stability regularization) and sets referenceSampleCount = batchSize.
     * - State 1+ (referenceSampleCount > 0): Accumulates weighted averages across batches.
     */
    suspend fun mergeTargetReferenceBatch(
        targetIdToEnrich: String?,
        customName: String,
        brandSystem: CameraBrandSystem,
        statsList: List<ImageOpticalStats>,
        aiResult: DistilledTargetAiResult?
    ): TargetCameraDnaEntity {
        val existing = targetIdToEnrich?.let { dao.findTargetById(it) }
        val saved = mergeTargetBatchPure(
            existing = existing,
            customName = customName,
            brandSystem = brandSystem,
            statsList = statsList,
            aiResult = aiResult
        )
        dao.upsertTargetProfile(saved)
        return saved
    }

    suspend fun createEmptyCustomTargetSlot(
        name: String,
        brandSystem: CameraBrandSystem,
        textureType: SensorTextureType,
        isMonochrome: Boolean
    ): TargetCameraDnaEntity {
        val slot = createCustomTargetSlotPure(
            name = name,
            brandSystem = brandSystem,
            textureType = textureType,
            isMonochrome = isMonochrome
        )
        dao.upsertTargetProfile(slot)
        return slot
    }

    suspend fun resetTargetProfileToFactory(id: String): TargetCameraDnaEntity? {
        val existing = dao.findTargetById(id) ?: CuratedCameraProfiles.findBuiltInTargetById(id) ?: return null
        val resetEntity = resetTargetToFactoryPure(existing)
        dao.upsertTargetProfile(resetEntity)
        return resetEntity
    }

    suspend fun resetSourceProfileToFactory(id: Long): SourceSensorDnaEntity? {
        val existing = dao.getAllSourceProfilesOnce().firstOrNull { it.id == id } ?: return null
        val resetEntity = resetSourceToFactoryPure(existing)
        dao.upsertSourceProfile(resetEntity)
        return resetEntity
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
            savedOpticalFrameStamp = sliders.opticalFrameStamp,
            savedApplySignatureTaste = sliders.applySignatureTaste,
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
        sliders: EditSliders,
        sourceInputUri: String = ""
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
                exifSummary = exifInfo?.let { "${it.focalLength35mm}mm • f/${it.fNumber} • ISO ${it.iso}" } ?: "26mm • Master Optical",
                sourceInputUri = sourceInputUri,
                targetProfileId = targetProfile.id,
                slidersJson = sliders.toJsonString()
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
                val incomingRefCount = o.optInt("referenceSampleCount", 0).coerceIn(0, 100_000)

                if (factoryBuiltIn != null) {
                    // Protect all 15 built-in presets: ignore untrained (0-sample) overwrites completely, and if
                    // genuinely trained with real reference samples (> 0), lock canonical identity & topology!
                    if (incomingRefCount <= 0) {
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
                        savedOpticalFrameStamp = o.optBoolean("savedOpticalFrameStamp", false),
                        savedApplySignatureTaste = o.optBoolean("savedApplySignatureTaste", false),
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

    enum class SourceSampleVerdict {
        ACCEPTED,
        REJECTED_GCOLORLAB_GRADED,
        REJECTED_MISSING_CAMERA_EXIF
    }

    companion object {
        const val MAX_VAULT_CHARS = 2 * 1024 * 1024
        const val MAX_VAULT_ARRAY_ITEMS = 200
        const val DEFAULT_REGULARIZATION_LAMBDA = 0.38f
        const val FULL_EMPIRICAL_SOURCE_SAMPLE_THRESHOLD = 8

        private const val ANCHOR_TARGET_MEAN_L = 0.50f
        private const val ANCHOR_TARGET_STD_L = 0.23f
        private const val ANCHOR_TARGET_MEAN_A = 0.008f
        private const val ANCHOR_TARGET_MEAN_B = 0.016f

        /**
         * Anti-Contamination Gate for Source Sensor DNA Lab:
         * 1. Rejects already-graded G-ColorLab master exports (`Software` containing `"G-ColorLab"` unless
         *    evaluating an authentic raw Locked-ISP capture when `allowInternalCapture = true`).
         * 2. Rejects screenshots, memes, and chat-recompressed images lacking both raw `Make`/`Model`
         *    AND `ExposureTime` camera telemetry.
         */
        fun validateSourceCalibrationSample(
            exif: ExifInspectionResult,
            allowInternalCapture: Boolean = false
        ): SourceSampleVerdict {
            val isGradedMasterSoftware = exif.software.contains("G-ColorLab", ignoreCase = true)
            if (isGradedMasterSoftware && !(allowInternalCapture && exif.isInternalLockedPipeline)) {
                return SourceSampleVerdict.REJECTED_GCOLORLAB_GRADED
            }
            if (!allowInternalCapture && exif.isInternalLockedPipeline) {
                return SourceSampleVerdict.REJECTED_GCOLORLAB_GRADED
            }
            val hasCameraIdentity = exif.hasRawCameraMakeOrModel &&
                (exif.make.isNotBlank() || exif.model.isNotBlank())
            val hasExposureTelemetry = exif.rawExposureTimeSec.isNotBlank()
            if (!hasCameraIdentity && !hasExposureTelemetry) {
                return SourceSampleVerdict.REJECTED_MISSING_CAMERA_EXIF
            }
            return SourceSampleVerdict.ACCEPTED
        }

        /**
         * Anti-Contamination Gate for Target Camera/Film Reference Lab:
         * Rejects photos already exported/graded by G-ColorLab so users cannot train a target film profile
         * on G-ColorLab's own synthetic output.
         */
        fun validateTargetReferenceSample(exif: ExifInspectionResult): Boolean {
            if (exif.software.contains("G-ColorLab", ignoreCase = true)) {
                return false
            }
            if (exif.isInternalLockedPipeline && exif.software.contains("Optical Engine", ignoreCase = true)) {
                return false
            }
            return true
        }

        /**
         * Smooth Small-Sample Confidence Ramp (`1..7` real samples -> `1.0f` at `>= 8` samples):
         * - `sampleCount <= 0`: `1.0f` (untouched factory prior baseline stays intact)
         * - `sampleCount in 1..7`: `sampleCount / 8f` (`0.125f .. 0.875f`) damping single-scene outlier bias
         * - `sampleCount >= 8`: `1.0f` (`100%` pure empirical neutralization)
         */
        fun computeSourceEmpiricalConfidence(sampleCount: Int): Float {
            if (sampleCount <= 0) return 1.0f
            if (sampleCount >= FULL_EMPIRICAL_SOURCE_SAMPLE_THRESHOLD) return 1.0f
            return (sampleCount.toFloat() / FULL_EMPIRICAL_SOURCE_SAMPLE_THRESHOLD.toFloat())
                .coerceIn(0.125f, 0.875f)
        }

        /**
         * Nondestructively scales a `1..7` sample `SourceSensorDnaEntity` from a neutral ISP anchor
         * by [computeSourceEmpiricalConfidence], reaching 100% un-damped empirical fidelity at `>= 8` samples
         * while keeping stored Room statistics pure for cumulative Bayesian updates.
         */
        fun applySmallSampleConfidenceRamp(source: SourceSensorDnaEntity): SourceSensorDnaEntity {
            val w = computeSourceEmpiricalConfidence(source.sampleCount)
            if (w >= 0.999f) return source

            val invW = 1f - w
            val rawChroma = parseSpectralCsv12(source.chromaBiasCsv, 1.0f)
            val rawHue = parseSpectralCsv12(source.hueBiasCsv, 0.0f)
            val dampedChroma = FloatArray(SPECTRAL_BAND_COUNT) { i -> 1.0f * invW + rawChroma[i] * w }
            val dampedHue = FloatArray(SPECTRAL_BAND_COUNT) { i -> rawHue[i] * w }

            val dampedLensJson = try {
                val root = JSONObject(source.lensOffsetsJson)
                val out = JSONObject()
                SubLensCategory.entries.forEach { cat ->
                    val o = root.optJSONObject(cat.name)
                    val wbT = clampVaultFloat(o?.optDouble("wbTemp", 0.0) ?: 0.0, 0f, -0.25f, 0.25f) * w
                    val wbG = clampVaultFloat(o?.optDouble("wbTint", 0.0) ?: 0.0, 0f, -0.25f, 0.25f) * w
                    val cScaleRaw = clampVaultFloat(o?.optDouble("chromaScale", 1.0) ?: 1.0, 1f, 0.75f, 1.35f)
                    val cScale = 1.0f * invW + cScaleRaw * w
                    val cnt = (o?.optInt("count", 0) ?: 0).coerceAtLeast(0)
                    out.put(
                        cat.name,
                        JSONObject()
                            .put("wbTemp", wbT.toDouble())
                            .put("wbTint", wbG.toDouble())
                            .put("chromaScale", cScale.toDouble())
                            .put("count", cnt)
                    )
                }
                out.toString()
            } catch (_: Exception) {
                source.lensOffsetsJson
            }

            val dampedLightJson = try {
                val root = JSONObject(source.lightingBucketsJson)
                val out = JSONObject()
                LightingBucket.entries.forEach { lb ->
                    val o = root.optJSONObject(lb.name)
                    val wbA = clampVaultFloat(o?.optDouble("wbAdjust", 0.0) ?: 0.0, 0f, -0.25f, 0.25f) * w
                    val shdC = clampVaultFloat(o?.optDouble("shadowComp", 0.0) ?: 0.0, 0f, -0.25f, 0.25f) * w
                    val cnt = (o?.optInt("count", 0) ?: 0).coerceAtLeast(0)
                    out.put(
                        lb.name,
                        JSONObject()
                            .put("count", cnt)
                            .put("wbAdjust", wbA.toDouble())
                            .put("shadowComp", shdC.toDouble())
                    )
                }
                out.toString()
            } catch (_: Exception) {
                source.lightingBucketsJson
            }

            val resolvedSkinCenter = OklabAndStatsAnalyzer.resolveSkinHueCenter(source.skinHueCenterDeg)
            return source.copy(
                wbTempBias = source.wbTempBias * w,
                wbTintBias = source.wbTintBias * w,
                hdrShadowLiftBias = 0.08f * invW + source.hdrShadowLiftBias * w,
                hdrHighlightCompBias = 0.08f * invW + source.hdrHighlightCompBias * w,
                digitalOversharpenIndex = 0.25f * invW + source.digitalOversharpenIndex * w,
                denoisingPlasticityIndex = 0.20f * invW + source.denoisingPlasticityIndex * w,
                chromaBiasCsv = formatCsvFloats(dampedChroma),
                hueBiasCsv = formatCsvFloats(dampedHue),
                lensOffsetsJson = dampedLensJson,
                lightingBucketsJson = dampedLightJson,
                skinHueCenterDeg = OklabAndStatsAnalyzer.DEFAULT_SKIN_HUE_DEG * invW + resolvedSkinCenter * w,
                skinChromaScale = 1.0f * invW + source.skinChromaScale * w,
                haloOvershootIndex = 0.20f * invW + source.haloOvershootIndex * w,
                microVarianceDeficit = 0.15f * invW + source.microVarianceDeficit * w,
                skinBiasDeltaL = source.skinBiasDeltaL * w,
                skinBiasDeltaChroma = source.skinBiasDeltaChroma * w
            )
        }

        private data class LensEntryState(
            val wbTemp: Float,
            val wbTint: Float,
            val chromaScale: Float,
            val count: Int
        )

        private data class LightEntryState(
            val wbAdjust: Float,
            val shadowComp: Float,
            val count: Int
        )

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
         * Pure Deterministic Empirical State Machine for SourceSensorDna:
         * - prevCount == 0: 100% pure empirical calibration from real user samples (oldW = 0f, sampleCount = batchSize).
         * - prevCount > 0: Cumulative Bayesian weighted merge (oldW = prevCount, sampleCount = prevCount + batchSize).
         */
        fun mergeSourceBatchPure(
            existing: SourceSensorDnaEntity?,
            canonicalSig: String,
            displayLabel: String,
            isInternalPipeline: Boolean,
            sampleStats: List<Pair<ExifInspectionResult, ImageOpticalStats>>,
            aiResult: DistilledSourceAiResult? = null
        ): SourceSensorDnaEntity {
            require(sampleStats.isNotEmpty()) { "sampleStats must not be empty" }

            val addedCount = sampleStats.size
            val prevCount = (existing?.sampleCount ?: 0).coerceAtLeast(0)
            val isFirstRealBatch = prevCount == 0
            val totalCount = prevCount + addedCount

            val oldW = if (isFirstRealBatch) 0f else prevCount.toFloat()
            val newW = addedCount.toFloat() * (if (aiResult != null) 1.35f else 1.0f)
            val sumW = (oldW + newW).coerceAtLeast(1e-5f)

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
                if (aiResult != null) {
                    ((rawSat / 0.105f).coerceIn(0.82f, 1.36f) * 0.55f + aiScale * 0.45f).coerceIn(0.80f, 1.40f)
                } else {
                    (rawSat / 0.105f).coerceIn(0.80f, 1.40f)
                }
            }
            val avgBandHue12 = FloatArray(SPECTRAL_BAND_COUNT) { band ->
                val rawHue = sampleStats.map {
                    it.second.bandHueBiasDeg.getOrElse(band) { 0f }
                }.average().toFloat()
                val aiHue = aiResult?.bandHueSkewDeg?.getOrNull(band) ?: 0f
                if (aiResult != null) {
                    (rawHue * 0.5f + aiHue * 0.5f).coerceIn(-18f, 18f)
                } else {
                    rawHue.coerceIn(-18f, 18f)
                }
            }

            val prevChroma12 = if (isFirstRealBatch) FloatArray(SPECTRAL_BAND_COUNT) { 1.0f }
            else parseSpectralCsv12(existing?.chromaBiasCsv, 1.0f)
            val prevHue12 = if (isFirstRealBatch) FloatArray(SPECTRAL_BAND_COUNT) { 0.0f }
            else parseSpectralCsv12(existing?.hueBiasCsv, 0.0f)

            val mergedChroma12 = FloatArray(SPECTRAL_BAND_COUNT) { i ->
                (prevChroma12[i] * oldW + avgBandSat12[i] * newW) / sumW
            }
            val mergedHue12 = FloatArray(SPECTRAL_BAND_COUNT) { i ->
                (prevHue12[i] * oldW + avgBandHue12[i] * newW) / sumW
            }

            val seedLensJson = if (isFirstRealBatch) zeroUntrainedLensJson() else {
                existing?.lensOffsetsJson ?: zeroUntrainedLensJson()
            }
            val seedLightJson = if (isFirstRealBatch) zeroUntrainedLightingJson() else {
                existing?.lightingBucketsJson ?: zeroUntrainedLightingJson()
            }
            val lensJson = updateLensOffsetsJsonPure(seedLensJson, sampleStats)
            val lightJson = updateLightingBucketsJsonPure(seedLightJson, sampleStats)

            val coveredLenses = countNonZeroEntriesPure(lensJson)
            val coveredLights = countNonZeroEntriesPure(lightJson)
            val sampleProgress = min(
                48,
                (kotlin.math.ln(1.0 + totalCount.toDouble()) * 11.5).roundToInt() + min(16, totalCount / 3)
            )
            val maturity = min(
                100,
                20 + sampleProgress + coveredLenses * 6 + coveredLights * 4 + (if (aiResult != null) 8 else 0)
            )

            val targetSkinChromaScale = (avgSkinChroma / OklabAndStatsAnalyzer.ANCHOR_SKIN_CHROMA).coerceIn(0.80f, 1.25f)
            val prevSkinCenter = if (isFirstRealBatch || existing == null) avgSkinHue
            else OklabAndStatsAnalyzer.resolveSkinHueCenter(existing.skinHueCenterDeg)

            val summaryText = aiResult?.summaryIndonesian?.takeIf { it.isNotBlank() }
                ?: "Terkalibrasi empiris dari $totalCount sampel nyata ($coveredLenses sub-lensa • $coveredLights kondisi cahaya)."

            if (isFirstRealBatch || existing == null) {
                return SourceSensorDnaEntity(
                    id = existing?.id ?: 0L,
                    profileName = existing?.profileName ?: displayLabel,
                    pipelineType = if (isInternalPipeline) PipelineSourceType.INTERNAL_LOCKED_CAMERA.name
                    else PipelineSourceType.EXTERNAL_GALLERY_APP.name,
                    exifSignatureKey = canonicalSig,
                    sampleCount = totalCount,
                    maturityScore = maturity,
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
                    skinChromaScale = targetSkinChromaScale,
                    aiDistilledSummary = summaryText,
                    isActiveDefault = existing?.isActiveDefault ?: false,
                    updatedAt = System.currentTimeMillis(),
                    haloOvershootIndex = measuredHaloOvershoot,
                    microVarianceDeficit = measuredMicroDeficit,
                    skinBiasDeltaL = measuredSkinDeltaL,
                    skinBiasDeltaChroma = measuredSkinDeltaChroma
                )
            }

            return existing.copy(
                exifSignatureKey = canonicalSig,
                sampleCount = totalCount,
                maturityScore = maturity,
                wbTempBias = (existing.wbTempBias * oldW + measuredWbTemp * newW) / sumW,
                wbTintBias = (existing.wbTintBias * oldW + measuredWbTint * newW) / sumW,
                hdrShadowLiftBias = (existing.hdrShadowLiftBias * oldW + measuredHdrShadow * newW) / sumW,
                hdrHighlightCompBias = (existing.hdrHighlightCompBias * oldW + measuredHdrHighlight * newW) / sumW,
                digitalOversharpenIndex = (existing.digitalOversharpenIndex * oldW + measuredOversharpen * newW) / sumW,
                denoisingPlasticityIndex = (existing.denoisingPlasticityIndex * oldW + measuredPlasticity * newW) / sumW,
                chromaBiasCsv = formatCsvFloats(mergedChroma12),
                hueBiasCsv = formatCsvFloats(mergedHue12),
                lensOffsetsJson = lensJson,
                lightingBucketsJson = lightJson,
                skinHueCenterDeg = (prevSkinCenter * oldW + avgSkinHue * newW) / sumW,
                skinChromaScale = (existing.skinChromaScale * oldW + targetSkinChromaScale * newW) / sumW,
                aiDistilledSummary = summaryText,
                updatedAt = System.currentTimeMillis(),
                haloOvershootIndex = (existing.haloOvershootIndex * oldW + measuredHaloOvershoot * newW) / sumW,
                microVarianceDeficit = (existing.microVarianceDeficit * oldW + measuredMicroDeficit * newW) / sumW,
                skinBiasDeltaL = (existing.skinBiasDeltaL * oldW + measuredSkinDeltaL * newW) / sumW,
                skinBiasDeltaChroma = (existing.skinBiasDeltaChroma * oldW + measuredSkinDeltaChroma * newW) / sumW
            )
        }

        /**
         * Pure Deterministic Empirical State Machine for TargetCameraDna:
         * - existing == null || existing.referenceSampleCount == 0: 100% pure empirical replacement from the
         *   real photo batch (using numerical-stability regularization only) and referenceSampleCount = batchSize.
         * - existing.referenceSampleCount > 0: Cumulative weighted average across batches.
         */
        fun mergeTargetBatchPure(
            existing: TargetCameraDnaEntity?,
            customName: String,
            brandSystem: CameraBrandSystem,
            statsList: List<ImageOpticalStats>,
            aiResult: DistilledTargetAiResult? = null
        ): TargetCameraDnaEntity {
            require(statsList.isNotEmpty()) { "statsList must not be empty" }

            val rawAvgL = statsList.map { it.oklabMeanL }.average().toFloat()
            val rawAvgStdL = statsList.map { it.oklabStdL }.average().toFloat()
            val rawAvgA = statsList.map { it.oklabMeanA }.average().toFloat()
            val avgStdA = statsList.map { it.oklabStdA }.average().toFloat()
            val rawAvgB = statsList.map { it.oklabMeanB }.average().toFloat()
            val avgStdB = statsList.map { it.oklabStdB }.average().toFloat()
            val avgPop = statsList.map { it.mfPopIndex }.average().toFloat().coerceIn(0.45f, 0.92f)
            val avgP05 = statsList.map { it.quantileP05 }.average().toFloat()
            val avgP95 = statsList.map { it.quantileP95 }.average().toFloat()

            val added = statsList.size
            // Minimal numerical-stability regularization for real empirical batches
            val lambda = (existing?.regularizationLambda ?: 0.32f).coerceIn(0.30f, 0.45f)
            val normDist = regularizeTargetDistribution(
                rawMeanL = rawAvgL,
                rawStdL = rawAvgStdL,
                rawMeanA = rawAvgA,
                rawMeanB = rawAvgB,
                lambda = lambda
            )

            val exposureShift = (rawAvgL - ANCHOR_TARGET_MEAN_L).coerceIn(-0.22f, 0.22f)
            val debiasedP05 = (avgP05 - exposureShift * 0.45f).coerceIn(0.01f, 0.25f)
            val debiasedP95 = (avgP95 - exposureShift * 0.45f).coerceIn(0.72f, 0.99f)

            val derivedShadowToe = aiResult?.shadowToe
                ?: ((0.12f - debiasedP05).coerceAtLeast(0.04f) * 2.2f).coerceIn(0.05f, 0.42f)
            val derivedMidtoneGamma = aiResult?.midtoneGamma
                ?: (1.0f + (ANCHOR_TARGET_MEAN_L - normDist.meanL) * 0.35f).coerceIn(0.88f, 1.12f)
            val derivedShoulder = aiResult?.highlightShoulder
                ?: ((1.0f - debiasedP95) * 2.4f + 0.35f).coerceIn(0.40f, 0.82f)
            val derivedBlackFloor = (debiasedP05 * 0.24f).coerceIn(0.005f, 0.030f)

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
            val empiricalShd = (aiResult?.shadowHsl ?: BandHslShift(
                hueDeg = FloatArray(SPECTRAL_BAND_COUNT) { i -> fallbackMid.hueDeg[i] * 0.9f },
                satScale = FloatArray(SPECTRAL_BAND_COUNT) { i -> (fallbackMid.satScale[i] * 0.95f).coerceIn(0.72f, 1.24f) }
            )).normalized12()
            val empiricalMid = (aiResult?.midtoneHsl ?: fallbackMid).normalized12()
            val empiricalHi = (aiResult?.highlightHsl ?: BandHslShift(
                hueDeg = FloatArray(SPECTRAL_BAND_COUNT) { i -> empiricalMid.hueDeg[i] * 0.45f },
                satScale = FloatArray(SPECTRAL_BAND_COUNT) { 0.94f }
            )).normalized12()

            val residualA = (normDist.meanA - ANCHOR_TARGET_MEAN_A)
            val residualB = (normDist.meanB - ANCHOR_TARGET_MEAN_B)
            val empSplitShdA = (residualA * 0.30f).coerceIn(-0.012f, 0.012f)
            val empSplitShdB = (residualB * 0.30f).coerceIn(-0.014f, 0.014f)
            val empSplitHiA = (residualA * 0.25f).coerceIn(-0.010f, 0.012f)
            val empSplitHiB = (residualB * 0.40f + 0.004f).coerceIn(-0.008f, 0.020f)

            if (existing != null) {
                val prevRefCount = existing.referenceSampleCount.coerceAtLeast(0)
                val lockedMono = existing.isMonochrome

                if (prevRefCount == 0) {
                    // STATE 0 -> STATE 1: 100% Pure Empirical Replacement of Factory/Slot Curve!
                    return existing.copy(
                        subtitle = if (existing.isBuiltIn) {
                            "${existing.subtitle.substringBefore(" •")} • $added Sampel Empiris"
                        } else {
                            "DNA Empiris Murni • $added Sampel Asli"
                        },
                        oklabMeanL = normDist.meanL,
                        oklabStdL = normDist.stdL,
                        oklabMeanA = if (lockedMono) 0f else normDist.meanA,
                        oklabStdA = if (lockedMono) 0f else avgStdA.coerceIn(0.002f, 0.070f),
                        oklabMeanB = if (lockedMono) 0f else normDist.meanB,
                        oklabStdB = if (lockedMono) 0f else avgStdB.coerceIn(0.002f, 0.072f),
                        shadowToe = derivedShadowToe,
                        midtoneGamma = derivedMidtoneGamma,
                        highlightShoulder = derivedShoulder,
                        blackFloorLift = derivedBlackFloor,
                        splitShadowTintA = if (lockedMono) 0f else empSplitShdA,
                        splitShadowTintB = if (lockedMono) 0f else empSplitShdB,
                        splitHighlightTintA = if (lockedMono) 0f else empSplitHiA,
                        splitHighlightTintB = if (lockedMono) 0f else empSplitHiB,
                        shadowHslJson = CuratedCameraProfiles.encodeBandHsl(empiricalShd),
                        midtoneHslJson = CuratedCameraProfiles.encodeBandHsl(empiricalMid),
                        highlightHslJson = CuratedCameraProfiles.encodeBandHsl(empiricalHi),
                        midFreqPopBoost = aiResult?.midFreqPop ?: avgPop,
                        preCurveCos4Vignette = aiResult?.lensVignette ?: existing.preCurveCos4Vignette,
                        redHalationStrength = aiResult?.halation ?: existing.redHalationStrength,
                        defaultGrain = aiResult?.grain ?: existing.defaultGrain,
                        referenceSampleCount = added,
                        aiOpticalNotes = aiResult?.opticalNotesIndonesian?.takeIf { it.isNotBlank() }
                            ?: "Terkalibrasi empiris 100% murni dari $added foto referensi nyata.",
                        updatedAt = System.currentTimeMillis(),
                        regularizationLambda = normDist.effectiveLambda
                    )
                }

                // STATE 1 -> STATE 2+: Cumulative Weighted Merge
                val oldW = prevRefCount.toFloat()
                val newW = added.toFloat()
                val sumW = oldW + newW

                val oldShd = CuratedCameraProfiles.decodeBandHsl(existing.shadowHslJson).normalized12()
                val oldMid = CuratedCameraProfiles.decodeBandHsl(existing.midtoneHslJson).normalized12()
                val oldHi = CuratedCameraProfiles.decodeBandHsl(existing.highlightHslJson).normalized12()

                fun blendShift(a: BandHslShift, b: BandHslShift): BandHslShift = BandHslShift(
                    hueDeg = FloatArray(SPECTRAL_BAND_COUNT) { i -> (a.hueDeg[i] * oldW + b.hueDeg[i] * newW) / sumW },
                    satScale = FloatArray(SPECTRAL_BAND_COUNT) { i -> (a.satScale[i] * oldW + b.satScale[i] * newW) / sumW },
                    lumOffset = FloatArray(SPECTRAL_BAND_COUNT) { i -> (a.lumOffset[i] * oldW + b.lumOffset[i] * newW) / sumW }
                )

                val totalRefs = prevRefCount + added
                return existing.copy(
                    subtitle = if (existing.isBuiltIn) {
                        "${existing.subtitle.substringBefore(" •")} • $totalRefs Sampel Empiris"
                    } else {
                        "DNA Empiris Kumulatif • $totalRefs Sampel Asli"
                    },
                    oklabMeanL = (existing.oklabMeanL * oldW + normDist.meanL * newW) / sumW,
                    oklabStdL = (existing.oklabStdL * oldW + normDist.stdL * newW) / sumW,
                    oklabMeanA = if (lockedMono) 0f else (existing.oklabMeanA * oldW + normDist.meanA * newW) / sumW,
                    oklabStdA = if (lockedMono) 0f else (existing.oklabStdA * oldW + avgStdA.coerceIn(0.002f, 0.070f) * newW) / sumW,
                    oklabMeanB = if (lockedMono) 0f else (existing.oklabMeanB * oldW + normDist.meanB * newW) / sumW,
                    oklabStdB = if (lockedMono) 0f else (existing.oklabStdB * oldW + avgStdB.coerceIn(0.002f, 0.072f) * newW) / sumW,
                    shadowToe = (existing.shadowToe * oldW + derivedShadowToe * newW) / sumW,
                    midtoneGamma = (existing.midtoneGamma * oldW + derivedMidtoneGamma * newW) / sumW,
                    highlightShoulder = (existing.highlightShoulder * oldW + derivedShoulder * newW) / sumW,
                    blackFloorLift = (existing.blackFloorLift * oldW + derivedBlackFloor * newW) / sumW,
                    splitShadowTintA = if (lockedMono) 0f else (existing.splitShadowTintA * oldW + empSplitShdA * newW) / sumW,
                    splitShadowTintB = if (lockedMono) 0f else (existing.splitShadowTintB * oldW + empSplitShdB * newW) / sumW,
                    splitHighlightTintA = if (lockedMono) 0f else (existing.splitHighlightTintA * oldW + empSplitHiA * newW) / sumW,
                    splitHighlightTintB = if (lockedMono) 0f else (existing.splitHighlightTintB * oldW + empSplitHiB * newW) / sumW,
                    shadowHslJson = CuratedCameraProfiles.encodeBandHsl(blendShift(oldShd, empiricalShd)),
                    midtoneHslJson = CuratedCameraProfiles.encodeBandHsl(blendShift(oldMid, empiricalMid)),
                    highlightHslJson = CuratedCameraProfiles.encodeBandHsl(blendShift(oldHi, empiricalHi)),
                    midFreqPopBoost = (existing.midFreqPopBoost * oldW + (aiResult?.midFreqPop ?: avgPop) * newW) / sumW,
                    referenceSampleCount = totalRefs,
                    aiOpticalNotes = aiResult?.opticalNotesIndonesian?.takeIf { it.isNotBlank() }
                        ?: "Terkalibrasi kumulatif dari $totalRefs foto referensi nyata.",
                    updatedAt = System.currentTimeMillis(),
                    regularizationLambda = normDist.effectiveLambda
                )
            }

            val defaultTexture = SensorTextureType.defaultForBrand(brandSystem)
            val autoMono = avgStdA < 0.006f && avgStdB < 0.006f
            val newId = "ref_${brandSystem.name.lowercase(Locale.US)}_${System.currentTimeMillis()}"

            return TargetCameraDnaEntity(
                id = newId,
                name = customName.trim().ifBlank { "${brandSystem.displayName} Reference DNA" },
                brandSystem = brandSystem.name,
                subtitle = "DNA Empiris Murni • $added Sampel Asli",
                description = aiResult?.opticalNotesIndonesian?.takeIf { it.isNotBlank() }
                    ?: "Diekstrak murni dari $added foto referensi dengan regularisasi Oklab (λ=${String.format(Locale.US, "%.2f", normDist.effectiveLambda)}).",
                oklabMeanL = normDist.meanL,
                oklabStdL = normDist.stdL,
                oklabMeanA = if (autoMono) 0f else normDist.meanA,
                oklabStdA = if (autoMono) 0f else avgStdA.coerceIn(0.002f, 0.070f),
                oklabMeanB = if (autoMono) 0f else normDist.meanB,
                oklabStdB = if (autoMono) 0f else avgStdB.coerceIn(0.002f, 0.072f),
                shadowToe = derivedShadowToe,
                midtoneGamma = derivedMidtoneGamma,
                highlightShoulder = derivedShoulder,
                blackFloorLift = derivedBlackFloor,
                splitShadowTintA = if (autoMono) 0f else empSplitShdA,
                splitShadowTintB = if (autoMono) 0f else empSplitShdB,
                splitHighlightTintA = if (autoMono) 0f else empSplitHiA,
                splitHighlightTintB = if (autoMono) 0f else empSplitHiB,
                shadowHslJson = CuratedCameraProfiles.encodeBandHsl(empiricalShd),
                midtoneHslJson = CuratedCameraProfiles.encodeBandHsl(empiricalMid),
                highlightHslJson = CuratedCameraProfiles.encodeBandHsl(empiricalHi),
                midFreqPopBoost = aiResult?.midFreqPop ?: avgPop,
                hfEdgeSoftening = 0.70f,
                preCurveCos4Vignette = aiResult?.lensVignette ?: 0.34f,
                redHalationStrength = aiResult?.halation ?: 0.28f,
                microTextureType = defaultTexture.name,
                defaultGrain = aiResult?.grain ?: 0.34f,
                skinProtectionDefault = 0.90f,
                isMonochrome = autoMono,
                referenceSampleCount = added,
                isBuiltIn = false,
                isCustomRecipe = false,
                aiOpticalNotes = aiResult?.opticalNotesIndonesian.orEmpty(),
                sortOrder = 50,
                regularizationLambda = normDist.effectiveLambda
            )
        }

        fun createCustomTargetSlotPure(
            name: String,
            brandSystem: CameraBrandSystem,
            textureType: SensorTextureType,
            isMonochrome: Boolean,
            explicitId: String? = null
        ): TargetCameraDnaEntity {
            val cleanName = name.trim().take(80).ifBlank { "${brandSystem.displayName} Custom Film" }
            val slotId = explicitId ?: "slot_${brandSystem.name.lowercase(Locale.US)}_${System.currentTimeMillis()}"
            val neutralShift = CuratedCameraProfiles.encodeBandHsl(BandHslShift())
            return TargetCameraDnaEntity(
                id = slotId,
                name = cleanName,
                brandSystem = brandSystem.name,
                subtitle = "${textureType.label} • 0 Sampel (Siap Dilatih)",
                description = "Slot kamera/film kustom bebas prior. Pilih sampel foto referensi di DNA Lab untuk mengisinya 100% secara empiris.",
                oklabMeanL = ANCHOR_TARGET_MEAN_L,
                oklabStdL = ANCHOR_TARGET_STD_L,
                oklabMeanA = if (isMonochrome) 0f else ANCHOR_TARGET_MEAN_A,
                oklabStdA = if (isMonochrome) 0f else 0.045f,
                oklabMeanB = if (isMonochrome) 0f else ANCHOR_TARGET_MEAN_B,
                oklabStdB = if (isMonochrome) 0f else 0.048f,
                shadowToe = 0.14f,
                midtoneGamma = 1.00f,
                highlightShoulder = 0.62f,
                blackFloorLift = 0.010f,
                splitShadowTintA = 0f,
                splitShadowTintB = 0f,
                splitHighlightTintA = 0f,
                splitHighlightTintB = 0f,
                shadowHslJson = neutralShift,
                midtoneHslJson = neutralShift,
                highlightHslJson = neutralShift,
                midFreqPopBoost = 0.68f,
                hfEdgeSoftening = 0.68f,
                preCurveCos4Vignette = 0.28f,
                redHalationStrength = 0.22f,
                microTextureType = textureType.name,
                defaultGrain = 0.30f,
                skinProtectionDefault = 0.90f,
                isMonochrome = isMonochrome,
                referenceSampleCount = 0,
                isBuiltIn = false,
                isCustomRecipe = false,
                aiOpticalNotes = "Slot kosong siap dilatih murni dari sampel foto nyata.",
                sortOrder = 48,
                regularizationLambda = 0.32f
            )
        }

        fun resetTargetToFactoryPure(existing: TargetCameraDnaEntity): TargetCameraDnaEntity {
            val factory = CuratedCameraProfiles.findBuiltInTargetById(existing.id)
            if (factory != null) {
                return factory.copy(
                    referenceSampleCount = 0,
                    updatedAt = System.currentTimeMillis()
                )
            }
            val parsedBrand = CameraBrandSystem.fromVaultOrFallback(existing.brandSystem)
            val parsedTexture = SensorTextureType.fromVaultOrBrandFallback(existing.microTextureType, parsedBrand)
            return createCustomTargetSlotPure(
                name = existing.name,
                brandSystem = parsedBrand,
                textureType = parsedTexture,
                isMonochrome = existing.isMonochrome,
                explicitId = existing.id
            ).copy(updatedAt = System.currentTimeMillis())
        }

        fun resetSourceToFactoryPure(existing: SourceSensorDnaEntity): SourceSensorDnaEntity {
            val isInternal = existing.pipelineType == PipelineSourceType.INTERNAL_LOCKED_CAMERA.name ||
                existing.exifSignatureKey == CuratedCameraProfiles.INTERNAL_PIPELINE_KEY
            return if (isInternal) {
                CuratedCameraProfiles.createInitialInternalSourceProfile().copy(
                    id = existing.id,
                    profileName = existing.profileName,
                    isActiveDefault = existing.isActiveDefault,
                    sampleCount = 0,
                    updatedAt = System.currentTimeMillis()
                )
            } else {
                CuratedCameraProfiles.createInitialStockExternalProfile().copy(
                    id = existing.id,
                    profileName = existing.profileName,
                    exifSignatureKey = existing.exifSignatureKey,
                    isActiveDefault = existing.isActiveDefault,
                    sampleCount = 0,
                    updatedAt = System.currentTimeMillis()
                )
            }
        }

        private fun zeroUntrainedLensJson(): String =
            SubLensCategory.entries.joinToString(prefix = "{", postfix = "}", separator = ",") { lens ->
                val chroma = when (lens) {
                    SubLensCategory.ULTRA_WIDE -> 0.96f
                    SubLensCategory.MAIN_WIDE -> 1.00f
                    SubLensCategory.INSENSOR_CROP_2X -> 1.02f
                    SubLensCategory.OPTICAL_TELEPHOTO -> 1.03f
                }
                "\"${lens.name}\":{\"wbTemp\":0.0,\"wbTint\":0.0,\"chromaScale\":$chroma,\"count\":0}"
            }

        private fun zeroUntrainedLightingJson(): String =
            LightingBucket.entries.joinToString(prefix = "{", postfix = "}", separator = ",") { lb ->
                "\"${lb.name}\":{\"count\":0,\"wbAdjust\":0.0,\"shadowComp\":0.0}"
            }

        private fun parseLensStateFallback(json: String, key: String, defaultChroma: Float): LensEntryState {
            val pattern = Regex("\"$key\"\\s*:\\s*\\{([^}]*)\\}")
            val body = pattern.find(json)?.groupValues?.getOrNull(1) ?: return LensEntryState(0f, 0f, defaultChroma, 0)
            fun findNum(field: String, def: Float): Float =
                Regex("\"$field\"\\s*:\\s*([-+0-9.eE]+)").find(body)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: def
            val count = Regex("\"count\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            return LensEntryState(
                wbTemp = findNum("wbTemp", 0f),
                wbTint = findNum("wbTint", 0f),
                chromaScale = findNum("chromaScale", defaultChroma),
                count = count
            )
        }

        private fun parseLightStateFallback(json: String, key: String): LightEntryState {
            val pattern = Regex("\"$key\"\\s*:\\s*\\{([^}]*)\\}")
            val body = pattern.find(json)?.groupValues?.getOrNull(1) ?: return LightEntryState(0f, 0f, 0)
            fun findNum(field: String, def: Float): Float =
                Regex("\"$field\"\\s*:\\s*([-+0-9.eE]+)").find(body)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: def
            val count = Regex("\"count\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            return LightEntryState(
                wbAdjust = findNum("wbAdjust", 0f),
                shadowComp = findNum("shadowComp", 0f),
                count = count
            )
        }

        private fun updateLensOffsetsJsonPure(
            currentJson: String,
            samples: List<Pair<ExifInspectionResult, ImageOpticalStats>>
        ): String {
            val byLens = samples.groupBy { it.first.subLens }
            return SubLensCategory.entries.joinToString(prefix = "{", postfix = "}", separator = ",") { lens ->
                val defaultChroma = when (lens) {
                    SubLensCategory.ULTRA_WIDE -> 0.96f
                    SubLensCategory.MAIN_WIDE -> 1.00f
                    SubLensCategory.INSENSOR_CROP_2X -> 1.02f
                    SubLensCategory.OPTICAL_TELEPHOTO -> 1.03f
                }
                val prev = parseLensStateFallback(currentJson, lens.name, defaultChroma)
                val group = byLens[lens]
                val updated = if (group.isNullOrEmpty()) {
                    prev
                } else {
                    val oldW = if (prev.count <= 0) 0f else prev.count.toFloat()
                    val newW = group.size.toFloat()
                    val sumW = oldW + newW
                    val wbTempMeas = (group.map { it.second.oklabMeanB }.average().toFloat() - 0.016f).coerceIn(-0.18f, 0.18f)
                    val wbTintMeas = (group.map { it.second.oklabMeanA }.average().toFloat() - 0.010f).coerceIn(-0.18f, 0.18f)
                    LensEntryState(
                        wbTemp = (prev.wbTemp * oldW + wbTempMeas * newW) / sumW,
                        wbTint = (prev.wbTint * oldW + wbTintMeas * newW) / sumW,
                        chromaScale = prev.chromaScale,
                        count = prev.count + group.size
                    )
                }
                String.format(
                    Locale.US,
                    "\"%s\":{\"wbTemp\":%.5f,\"wbTint\":%.5f,\"chromaScale\":%.3f,\"count\":%d}",
                    lens.name,
                    updated.wbTemp,
                    updated.wbTint,
                    updated.chromaScale,
                    updated.count
                )
            }
        }

        private fun updateLightingBucketsJsonPure(
            currentJson: String,
            samples: List<Pair<ExifInspectionResult, ImageOpticalStats>>
        ): String {
            val byLight = samples.groupBy { it.first.detectedLighting }
            return LightingBucket.entries.joinToString(prefix = "{", postfix = "}", separator = ",") { light ->
                val prev = parseLightStateFallback(currentJson, light.name)
                val group = byLight[light]
                val updated = if (group.isNullOrEmpty()) {
                    prev
                } else {
                    val oldW = if (prev.count <= 0) 0f else prev.count.toFloat()
                    val newW = group.size.toFloat()
                    val sumW = oldW + newW
                    val wbMeas = (group.map { it.second.oklabMeanB }.average().toFloat() - 0.016f).coerceIn(-0.20f, 0.20f)
                    val shdMeas = (group.map { it.second.oklabMeanL }.average().toFloat() - 0.49f).coerceIn(-0.20f, 0.20f)
                    LightEntryState(
                        wbAdjust = (prev.wbAdjust * oldW + wbMeas * newW) / sumW,
                        shadowComp = (prev.shadowComp * oldW + shdMeas * newW) / sumW,
                        count = prev.count + group.size
                    )
                }
                String.format(
                    Locale.US,
                    "\"%s\":{\"count\":%d,\"wbAdjust\":%.5f,\"shadowComp\":%.5f}",
                    light.name,
                    updated.count,
                    updated.wbAdjust,
                    updated.shadowComp
                )
            }
        }

        private fun countNonZeroEntriesPure(jsonStr: String): Int =
            Regex("\"count\"\\s*:\\s*(\\d+)").findAll(jsonStr)
                .count { (it.groupValues.getOrNull(1)?.toIntOrNull() ?: 0) > 0 }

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
