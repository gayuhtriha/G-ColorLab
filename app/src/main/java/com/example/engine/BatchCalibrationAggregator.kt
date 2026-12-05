package com.example.engine

import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.example.model.ImageOpticalStats
import com.example.model.LightingBucket
import com.example.model.SPECTRAL_BAND_COUNT
import com.example.model.SubLensCategory
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.min

/**
 * Cross-OS Safe Photo Picker Limit Resolver (API 24-36, Zero Storage Permissions).
 * Respects OEM/Android MediaStore.getPickImagesMaxLimit() on API 33+ so launching
 * PickMultipleVisualMedia(maxItems) for 20-50 photos never throws IllegalArgumentException.
 */
object MediaPickerLimitHelper {

    const val DEFAULT_BATCH_MAX_ITEMS = 50

    fun getSafeMaxPickLimit(desiredMax: Int = DEFAULT_BATCH_MAX_ITEMS): Int {
        val osLimit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33PickLimitBridge.queryOsMaxPickLimitOrNull()
        } else {
            null
        }
        return computeClampedPickLimit(desiredMax, osLimit)
    }

    fun computeClampedPickLimit(desiredMax: Int, osReportedMax: Int?): Int {
        val safeDesired = desiredMax.coerceAtLeast(2)
        if (osReportedMax == null || osReportedMax <= 0) {
            return safeDesired
        }
        return minOf(safeDesired, osReportedMax).coerceAtLeast(2)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33PickLimitBridge {
        fun queryOsMaxPickLimitOrNull(): Int? {
            return try {
                MediaStore.getPickImagesMaxLimit()
            } catch (_: Throwable) {
                null
            }
        }
    }
}

data class IndexedSampleTelemetry(
    val sampleIndex: Int,
    val subLens: SubLensCategory,
    val lighting: LightingBucket,
    val stats: ImageOpticalStats
)

data class StratifiedBatchSummary(
    val totalSampleCount: Int,
    val selectedMedoidIndices: List<Int>,
    val coveredSubLenses: Set<SubLensCategory>,
    val coveredLightingBuckets: Set<LightingBucket>,
    val lensCounts: Map<SubLensCategory, Int>,
    val lightingCounts: Map<LightingBucket, Int>,
    val meanL: Float,
    val stdL: Float,
    val meanA: Float,
    val meanB: Float,
    val meanP05: Float,
    val meanP50: Float,
    val meanP95: Float,
    val meanHfSharpness: Float,
    val meanHaloOvershoot: Float,
    val meanMicroVarianceDeficit: Float,
    val meanSkinBiasDeltaL: Float,
    val meanSkinBiasDeltaChroma: Float,
    val meanBandSaturation12: FloatArray,
    val meanBandHueBias12: FloatArray,
    val cumulativeOldWeight: Float,
    val cumulativeNewWeight: Float,
    val telemetryPromptText: String
)

/**
 * Pure deterministic Stratified Representative Medoid Selector & Telemetry Aggregator.
 * Computes exact mathematical statistics across 100% of N batch samples (e.g. 20-50 photos),
 * then selects at most 6 representative medoid indices across distinct (LightingBucket, SubLensCategory)
 * strata so Firebase AI Logic receives rich visual diversity + full-batch numeric telemetry
 * without OOM or 25-second timeout payloads.
 */
object BatchCalibrationAggregator {

    const val MAX_AI_MEDOID_IMAGES = 6

    fun computeCumulativeBlendWeights(
        previousSampleCount: Int,
        addedBatchCount: Int,
        hasAiDistillation: Boolean
    ): Pair<Float, Float> {
        val oldW = if (previousSampleCount <= 0) 1.2f else previousSampleCount.toFloat()
        val newW = addedBatchCount.coerceAtLeast(1).toFloat() * (if (hasAiDistillation) 1.35f else 1.0f)
        return oldW to newW
    }

    fun selectStratifiedMedoids(
        samples: List<IndexedSampleTelemetry>,
        maxMedoids: Int = MAX_AI_MEDOID_IMAGES,
        priorSampleCount: Int = 0,
        hasAiDistillation: Boolean = true
    ): StratifiedBatchSummary {
        require(samples.isNotEmpty()) { "Samples must not be empty" }
        val safeMax = maxMedoids.coerceIn(1, MAX_AI_MEDOID_IMAGES)
        val n = samples.size

        val lensCounts = LinkedHashMap<SubLensCategory, Int>()
        val lightCounts = LinkedHashMap<LightingBucket, Int>()
        SubLensCategory.entries.forEach { lens ->
            val c = samples.count { it.subLens == lens }
            if (c > 0) lensCounts[lens] = c
        }
        LightingBucket.entries.forEach { lb ->
            val c = samples.count { it.lighting == lb }
            if (c > 0) lightCounts[lb] = c
        }

        val meanL = samples.map { it.stats.oklabMeanL }.average().toFloat()
        val stdL = samples.map { it.stats.oklabStdL }.average().toFloat()
        val meanA = samples.map { it.stats.oklabMeanA }.average().toFloat()
        val meanB = samples.map { it.stats.oklabMeanB }.average().toFloat()
        val meanP05 = samples.map { it.stats.quantileP05 }.average().toFloat()
        val meanP50 = samples.map { it.stats.quantileP50 }.average().toFloat()
        val meanP95 = samples.map { it.stats.quantileP95 }.average().toFloat()
        val meanHf = samples.map { it.stats.hfSharpnessIndex }.average().toFloat()
        val meanHalo = samples.map { it.stats.haloOvershootIndex }.average().toFloat()
        val meanMicro = samples.map { it.stats.microVarianceDeficit }.average().toFloat()
        val meanSkinDL = samples.map { it.stats.skinBiasDeltaL }.average().toFloat()
        val meanSkinDC = samples.map { it.stats.skinBiasDeltaChroma }.average().toFloat()

        val bandSat12 = FloatArray(SPECTRAL_BAND_COUNT) { b ->
            samples.map { it.stats.bandSaturationMean.getOrElse(b) { 0.10f } }.average().toFloat()
        }
        val bandHue12 = FloatArray(SPECTRAL_BAND_COUNT) { b ->
            samples.map { it.stats.bandHueBiasDeg.getOrElse(b) { 0f } }.average().toFloat()
        }

        // Group into (LightingBucket, SubLensCategory) strata sorted by descending count (deterministic tie-break)
        data class Stratum(
            val lighting: LightingBucket,
            val subLens: SubLensCategory,
            val rankedByCentroidDist: List<IndexedSampleTelemetry>
        )

        val strata = samples
            .groupBy { it.lighting to it.subLens }
            .map { (key, group) ->
                val cL = group.map { it.stats.oklabMeanL }.average().toFloat()
                val cStd = group.map { it.stats.oklabStdL }.average().toFloat()
                val cChroma = group.map { hypot(it.stats.oklabMeanA, it.stats.oklabMeanB) }.average().toFloat()
                val cHalo = group.map { it.stats.haloOvershootIndex }.average().toFloat()

                val ranked = group.sortedWith(
                    compareBy<IndexedSampleTelemetry> { item ->
                        val ch = hypot(item.stats.oklabMeanA, item.stats.oklabMeanB)
                        val dL = (item.stats.oklabMeanL - cL) / 0.18f
                        val dStd = (item.stats.oklabStdL - cStd) / 0.10f
                        val dC = (ch - cChroma) / 0.04f
                        val dH = (item.stats.haloOvershootIndex - cHalo) / 0.25f
                        dL * dL + dStd * dStd + dC * dC + dH * dH
                    }.thenBy { it.sampleIndex }
                )
                Stratum(key.first, key.second, ranked)
            }
            .sortedWith(
                compareByDescending<Stratum> { it.rankedByCentroidDist.size }
                    .thenBy { it.lighting.ordinal * 10 + it.subLens.ordinal }
            )

        val chosen = LinkedHashSet<Int>()
        val coveredLightsInMedoids = HashSet<LightingBucket>()
        val coveredLensesInMedoids = HashSet<SubLensCategory>()
        val targetCount = min(safeMax, n)

        // Pass 1a: Cover every distinct LightingBucket with its largest stratum's medoid
        for (stratum in strata) {
            if (chosen.size >= targetCount) break
            if (stratum.lighting !in coveredLightsInMedoids) {
                val medoid = stratum.rankedByCentroidDist.first()
                if (chosen.add(medoid.sampleIndex)) {
                    coveredLightsInMedoids.add(stratum.lighting)
                    coveredLensesInMedoids.add(stratum.subLens)
                }
            }
        }

        // Pass 1b: Cover any remaining distinct SubLensCategory with its largest stratum's medoid
        for (stratum in strata) {
            if (chosen.size >= targetCount) break
            if (stratum.subLens !in coveredLensesInMedoids) {
                val medoid = stratum.rankedByCentroidDist.firstOrNull { it.sampleIndex !in chosen }
                if (medoid != null && chosen.add(medoid.sampleIndex)) {
                    coveredLightsInMedoids.add(stratum.lighting)
                    coveredLensesInMedoids.add(stratum.subLens)
                }
            }
        }

        // Pass 2: Round-robin across strata by rank depth until targetCount (<= 6) is reached
        var depth = 0
        while (chosen.size < targetCount) {
            var addedInRound = false
            for (stratum in strata) {
                if (chosen.size >= targetCount) break
                val candidate = stratum.rankedByCentroidDist.getOrNull(depth)
                if (candidate != null) {
                    addedInRound = true
                    chosen.add(candidate.sampleIndex)
                }
            }
            if (!addedInRound) break
            depth++
        }

        val medoidList = chosen.toList()
        val (oldW, newW) = computeCumulativeBlendWeights(priorSampleCount, n, hasAiDistillation)

        val lensDistStr = lensCounts.entries.joinToString(", ") { "${it.key.name}:${it.value}" }
        val lightDistStr = lightCounts.entries.joinToString(", ") { "${it.key.name}:${it.value}" }
        val sat12Str = bandSat12.joinToString(",") { String.format(Locale.US, "%.3f", it) }
        val hue12Str = bandHue12.joinToString(",") { String.format(Locale.US, "%.1f", it) }

        val promptSummary = String.format(
            Locale.US,
            "TotalBatchSamples=%d (RepresentativeMedoids=%d), PriorSamples=%d | Lenses=[%s] | Lighting=[%s] | " +
                "Oklab(MeanL=%.3f, StdL=%.3f, MeanA=%.3f, MeanB=%.3f, P05=%.3f, P50=%.3f, P95=%.3f) | " +
                "ISP(HF=%.2f, HaloOvershoot=%.2f, MicroVarDeficit=%.2f, SkinDeltaL=%.3f, SkinDeltaC=%.3f) | " +
                "BandSat12=[%s] | BandHue12=[%s]",
            n,
            medoidList.size,
            priorSampleCount,
            lensDistStr,
            lightDistStr,
            meanL,
            stdL,
            meanA,
            meanB,
            meanP05,
            meanP50,
            meanP95,
            meanHf,
            meanHalo,
            meanMicro,
            meanSkinDL,
            meanSkinDC,
            sat12Str,
            hue12Str
        )

        return StratifiedBatchSummary(
            totalSampleCount = n,
            selectedMedoidIndices = medoidList,
            coveredSubLenses = lensCounts.keys.toSet(),
            coveredLightingBuckets = lightCounts.keys.toSet(),
            lensCounts = lensCounts,
            lightingCounts = lightCounts,
            meanL = meanL,
            stdL = stdL,
            meanA = meanA,
            meanB = meanB,
            meanP05 = meanP05,
            meanP50 = meanP50,
            meanP95 = meanP95,
            meanHfSharpness = meanHf,
            meanHaloOvershoot = meanHalo,
            meanMicroVarianceDeficit = meanMicro,
            meanSkinBiasDeltaL = meanSkinDL,
            meanSkinBiasDeltaChroma = meanSkinDC,
            meanBandSaturation12 = bandSat12,
            meanBandHueBias12 = bandHue12,
            cumulativeOldWeight = oldW,
            cumulativeNewWeight = newW,
            telemetryPromptText = promptSummary
        )
    }

    /**
     * Stratifies Target Camera Reference samples across exposure & color-cast buckets
     * so 20-50 reference photos distill cleanly via <= 6 medoid images + full N-photo telemetry.
     */
    fun selectTargetReferenceMedoids(
        statsList: List<ImageOpticalStats>,
        maxMedoids: Int = MAX_AI_MEDOID_IMAGES,
        priorReferenceCount: Int = 0
    ): StratifiedBatchSummary {
        val pseudoIndexed = statsList.mapIndexed { idx, st ->
            val virtualLighting = when {
                st.oklabMeanL < 0.40f -> LightingBucket.LOW_LIGHT
                st.oklabMeanB > 0.030f -> LightingBucket.WARM_INDOOR
                st.oklabMeanB < 0.005f -> LightingBucket.OVERCAST_SHADE
                else -> LightingBucket.DAYLIGHT
            }
            val virtualContrastZone = when {
                st.oklabStdL < 0.19f -> SubLensCategory.ULTRA_WIDE
                st.oklabStdL < 0.23f -> SubLensCategory.MAIN_WIDE
                st.oklabStdL < 0.27f -> SubLensCategory.INSENSOR_CROP_2X
                else -> SubLensCategory.OPTICAL_TELEPHOTO
            }
            IndexedSampleTelemetry(
                sampleIndex = idx,
                subLens = virtualContrastZone,
                lighting = virtualLighting,
                stats = st
            )
        }
        return selectStratifiedMedoids(
            samples = pseudoIndexed,
            maxMedoids = maxMedoids,
            priorSampleCount = priorReferenceCount,
            hasAiDistillation = true
        )
    }
}
