package com.example.model

import androidx.annotation.Keep
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos

const val SPECTRAL_BAND_COUNT = 12
const val LEGACY_BAND_COUNT = 6

@Keep
enum class CameraBrandSystem(val displayName: String, val badgeCode: String) {
    LEICA("Leica", "LEICA"),
    RICOH_GR("Ricoh GR", "RICOH"),
    FUJIFILM("Fujifilm", "FUJI"),
    HASSELBLAD("Hasselblad", "HNCS"),
    KODAK("Kodak Film", "KODAK"),
    ILFORD("Ilford B&W", "ILFORD"),
    CUSTOM_USER("Resep Kustom", "USER");

    companion object {
        fun fromVaultOrFallback(raw: String?): CameraBrandSystem {
            if (raw.isNullOrBlank()) return CUSTOM_USER
            val normalized = raw.trim().uppercase(java.util.Locale.US)
            return entries.firstOrNull { it.name == normalized } ?: CUSTOM_USER
        }
    }
}

@Keep
enum class PipelineSourceType(val label: String) {
    INTERNAL_LOCKED_CAMERA("Kamera Internal Locked-ISP"),
    EXTERNAL_GALLERY_APP("Aplikasi Kamera Eksternal")
}

@Keep
enum class SubLensCategory(
    val label: String,
    val shortTag: String,
    val radialVignetteCropScale: Float
) {
    ULTRA_WIDE("Ultra-Wide (0.6x)", "UW 13-18mm", 1.0f),
    MAIN_WIDE("Main Lens (1x)", "MAIN 23-28mm", 1.0f),
    INSENSOR_CROP_2X("In-Sensor Crop (2x)", "CROP 45-55mm", 0.5f),
    OPTICAL_TELEPHOTO("Optical Tele (2x-5x)", "TELE 50mm+", 1.0f);

    companion object {
        fun fromKeyOrFallback(raw: String?): SubLensCategory {
            if (raw.isNullOrBlank()) return MAIN_WIDE
            if (raw == "TELEPHOTO") return OPTICAL_TELEPHOTO
            return entries.firstOrNull { it.name == raw } ?: MAIN_WIDE
        }
    }
}

@Keep
enum class LightingBucket(val label: String, val shortCode: String) {
    DAYLIGHT("Siang Terang", "DAY"),
    WARM_INDOOR("Hangat / Indoor", "WARM"),
    OVERCAST_SHADE("Mendung / Teduh", "SHADE"),
    LOW_LIGHT("Malam / Low-Light", "NIGHT")
}

@Keep
enum class SensorTextureType(val label: String) {
    LEICA_FINE_CMOS("Leica Fine Luminance CMOS"),
    FUJI_XTRANS_6X6("Fujifilm 6x6 Aperiodic X-Trans"),
    RICOH_SLIDE_GRIT("Ricoh Positive Slide Emulsion"),
    HASSELBLAD_PURE_16BIT("Hasselblad Ultra-Clean 16-Bit"),
    KODAK_PORTRA_TGRAIN("Kodak Portra Tabular T-Grain"),
    KODAK_GOLD_HALIDE("Kodak Gold 200 Silver Halide"),
    ILFORD_HP5_CUBIC_400("Ilford HP5 Plus Cubic 400");

    companion object {
        fun defaultForBrand(brand: CameraBrandSystem): SensorTextureType = when (brand) {
            CameraBrandSystem.LEICA -> LEICA_FINE_CMOS
            CameraBrandSystem.RICOH_GR -> RICOH_SLIDE_GRIT
            CameraBrandSystem.FUJIFILM -> FUJI_XTRANS_6X6
            CameraBrandSystem.HASSELBLAD -> HASSELBLAD_PURE_16BIT
            CameraBrandSystem.KODAK -> KODAK_PORTRA_TGRAIN
            CameraBrandSystem.ILFORD -> ILFORD_HP5_CUBIC_400
            CameraBrandSystem.CUSTOM_USER -> LEICA_FINE_CMOS
        }

        fun fromVaultOrBrandFallback(
            raw: String?,
            brand: CameraBrandSystem = CameraBrandSystem.CUSTOM_USER
        ): SensorTextureType {
            if (!raw.isNullOrBlank()) {
                val normalized = raw.trim().uppercase(java.util.Locale.US)
                entries.firstOrNull { it.name == normalized }?.let { return it }
            }
            return defaultForBrand(brand)
        }
    }
}

typealias MicroTextureType = SensorTextureType

@Keep
enum class CameraAspectMode(val label: String, val ratioWidth: Float, val ratioHeight: Float) {
    CLASSIC_3_2("3:2 Rangefinder", 3f, 2f),
    NATIVE_4_3("4:3 Medium", 4f, 3f),
    XPAN_65_24("65:24 XPan", 65f, 24f)
}

@Keep
enum class ExportJpegQuality(
    val quality: Int,
    val shortLabel: String,
    val settingsLabel: String
) {
    COMPACT_85(85, "Ringkas 85%", "Ringkas 85%"),
    IDEAL_92(92, "Ideal 92%", "Ideal 92% [Default]"),
    MASTER_98(98, "Master Cetak 98%", "Master Cetak 98%");

    companion object {
        val DEFAULT = IDEAL_92

        fun fromQualityInt(rawQuality: Int): ExportJpegQuality = when {
            rawQuality <= 88 -> COMPACT_85
            rawQuality >= 96 -> MASTER_98
            else -> IDEAL_92
        }
    }
}

@Keep
enum class LutExportMode(
    val shortLabel: String,
    val description: String
) {
    PURE_TARGET_D65(
        shortLabel = "Universal D65 Murni",
        description = "Mengekspor karakter murni kamera/film tanpa kompensasi sensor HP (ideal untuk DaVinci/Premiere/Lightroom lintas kamera)."
    ),
    COUPLED_SOURCE_DNA(
        shortLabel = "Coupled Sensor DNA",
        description = "Menyertakan netralisasi global Sensor DNA aktif (ideal untuk rekaman video dari perangkat utama Anda)."
    )
}

@Keep
enum class CameraFlashMode(val label: String) {
    OFF("OFF"),
    AUTO("AUTO"),
    ON("ON");

    fun next(): CameraFlashMode = when (this) {
        OFF -> AUTO
        AUTO -> ON
        ON -> OFF
    }
}

@Keep
data class BandHslShift(
    val hueDeg: FloatArray = FloatArray(SPECTRAL_BAND_COUNT),
    val satScale: FloatArray = FloatArray(SPECTRAL_BAND_COUNT) { 1f },
    val lumOffset: FloatArray = FloatArray(SPECTRAL_BAND_COUNT)
) {
    fun normalized12(): BandHslShift {
        if (hueDeg.size == SPECTRAL_BAND_COUNT &&
            satScale.size == SPECTRAL_BAND_COUNT &&
            lumOffset.size == SPECTRAL_BAND_COUNT
        ) {
            return this
        }
        return BandHslShift(
            hueDeg = upgradeArrayTo12Bands(hueDeg, defaultVal = 0f),
            satScale = upgradeArrayTo12Bands(satScale, defaultVal = 1f),
            lumOffset = upgradeArrayTo12Bands(lumOffset, defaultVal = 0f)
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BandHslShift) return false
        val a = this.normalized12()
        val b = other.normalized12()
        return a.hueDeg.contentEquals(b.hueDeg) &&
            a.satScale.contentEquals(b.satScale) &&
            a.lumOffset.contentEquals(b.lumOffset)
    }

    override fun hashCode(): Int {
        val n = normalized12()
        var res = n.hueDeg.contentHashCode()
        res = 31 * res + n.satScale.contentHashCode()
        res = 31 * res + n.lumOffset.contentHashCode()
        return res
    }

    companion object {
        private val LEGACY_6_CENTERS = floatArrayOf(25f, 85f, 142f, 198f, 258f, 322f)

        fun upgradeArrayTo12Bands(src: FloatArray, defaultVal: Float): FloatArray {
            if (src.size == SPECTRAL_BAND_COUNT) return src.copyOf()
            if (src.size != LEGACY_BAND_COUNT) {
                return FloatArray(SPECTRAL_BAND_COUNT) { idx -> src.getOrNull(idx) ?: defaultVal }
            }
            return FloatArray(SPECTRAL_BAND_COUNT) { band12 ->
                val targetAngle = band12 * 30f
                interpolateFromLegacy6(targetAngle, src)
            }
        }

        private fun interpolateFromLegacy6(angleDeg: Float, values6: FloatArray): Float {
            var idx0 = 5
            var idx1 = 0
            var span = (360f - LEGACY_6_CENTERS[5]) + LEGACY_6_CENTERS[0]
            var offset = if (angleDeg >= LEGACY_6_CENTERS[5]) {
                angleDeg - LEGACY_6_CENTERS[5]
            } else {
                (360f - LEGACY_6_CENTERS[5]) + angleDeg
            }

            for (i in 0 until 5) {
                val c0 = LEGACY_6_CENTERS[i]
                val c1 = LEGACY_6_CENTERS[i + 1]
                if (angleDeg in c0..c1) {
                    idx0 = i
                    idx1 = i + 1
                    span = c1 - c0
                    offset = angleDeg - c0
                    break
                }
            }

            val tLinear = (offset / span.coerceAtLeast(1f)).coerceIn(0f, 1f)
            val tCos = 0.5f * (1f - cos(tLinear * PI.toFloat()))
            return values6[idx0] * (1f - tCos) + values6[idx1] * tCos
        }
    }
}

@Keep
data class EditSliders(
    val intensity: Float = 1.0f,
    val opticalPopDeDigitalize: Float = 0.72f,
    val skinToneLock: Float = 0.85f,
    val microTextureGrain: Float = 0.42f,
    val emulsionHalation: Float = 0.32f,
    val warmthBias: Float = 0.0f,
    val lensFalloff: Float = 0.38f,
    val isMonochromeOverride: Boolean = false,
    val opticalFrameStamp: Boolean = false,
    val applySignatureTaste: Boolean = false
) {
    fun toJsonString(): String {
        return JSONObject().apply {
            put("intensity", intensity.toDouble())
            put("opticalPopDeDigitalize", opticalPopDeDigitalize.toDouble())
            put("skinToneLock", skinToneLock.toDouble())
            put("microTextureGrain", microTextureGrain.toDouble())
            put("emulsionHalation", emulsionHalation.toDouble())
            put("warmthBias", warmthBias.toDouble())
            put("lensFalloff", lensFalloff.toDouble())
            put("isMonochromeOverride", isMonochromeOverride)
            put("opticalFrameStamp", opticalFrameStamp)
            put("applySignatureTaste", applySignatureTaste)
        }.toString()
    }

    companion object {
        fun fromJsonOrNull(raw: String?): EditSliders? {
            if (raw.isNullOrBlank()) return null
            return try {
                val o = JSONObject(raw)
                fun f(key: String, def: Float, lo: Float, hi: Float): Float {
                    val v = o.optDouble(key, def.toDouble())
                    return if (v.isFinite()) v.toFloat().coerceIn(lo, hi) else def
                }
                EditSliders(
                    intensity = f("intensity", 1.0f, 0f, 1.35f),
                    opticalPopDeDigitalize = f("opticalPopDeDigitalize", 0.72f, 0f, 1f),
                    skinToneLock = f("skinToneLock", 0.85f, 0f, 1f),
                    microTextureGrain = f("microTextureGrain", 0.42f, 0f, 1f),
                    emulsionHalation = f("emulsionHalation", 0.32f, 0f, 1f),
                    warmthBias = f("warmthBias", 0.0f, -0.5f, 0.5f),
                    lensFalloff = f("lensFalloff", 0.38f, 0f, 0.90f),
                    isMonochromeOverride = o.optBoolean("isMonochromeOverride", false),
                    opticalFrameStamp = o.optBoolean("opticalFrameStamp", false),
                    applySignatureTaste = o.optBoolean("applySignatureTaste", false)
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

@Keep
data class ExifInspectionResult(
    val make: String,
    val model: String,
    val software: String,
    val exifSignatureKey: String,
    val displaySourceLabel: String,
    val focalLength35mm: Int,
    val subLens: SubLensCategory,
    val fNumber: Float,
    val iso: Int,
    val shutterSpeed: String,
    val detectedLighting: LightingBucket,
    val isInternalLockedPipeline: Boolean,
    val rawFocalLengthMm: Float = 0f,
    val rawExposureTimeSec: String = "",
    val dateTimeOriginal: String = "",
    val imageWidthPx: Int = 0,
    val imageHeightPx: Int = 0,
    val hasRawCameraMakeOrModel: Boolean = true,
    val digitalZoomRatio: Float = 1.0f
) {
    val estimatedMegapixels: Float
        get() = if (imageWidthPx > 0 && imageHeightPx > 0) {
            (imageWidthPx.toLong() * imageHeightPx.toLong()) / 1_000_000f
        } else {
            12f
        }
}

@Keep
data class ImageOpticalStats(
    val oklabMeanL: Float,
    val oklabStdL: Float,
    val oklabMeanA: Float,
    val oklabStdA: Float,
    val oklabMeanB: Float,
    val oklabStdB: Float,
    val quantileP05: Float,
    val quantileP25: Float,
    val quantileP50: Float,
    val quantileP75: Float,
    val quantileP95: Float,
    val hfSharpnessIndex: Float,
    val mfPopIndex: Float,
    val shadowSmoothness: Float,
    val haloOvershootIndex: Float = 0.35f,
    val microVarianceDeficit: Float = 0.25f,
    val skinHueDeg: Float = 52f,
    val skinChroma: Float = 0.082f,
    val skinBiasDeltaL: Float = 0f,
    val skinBiasDeltaChroma: Float = 0f,
    val bandSaturationMean: FloatArray = FloatArray(SPECTRAL_BAND_COUNT) { 0.10f },
    val bandHueBiasDeg: FloatArray = FloatArray(SPECTRAL_BAND_COUNT),
    val histR: IntArray = IntArray(64),
    val histG: IntArray = IntArray(64),
    val histB: IntArray = IntArray(64)
)
