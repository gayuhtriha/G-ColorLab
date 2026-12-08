package com.example.data

import androidx.annotation.Keep
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Keep
@Entity(tableName = "source_sensor_dna")
data class SourceSensorDnaEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val profileName: String,
    val pipelineType: String, // PipelineSourceType.name
    val exifSignatureKey: String,
    val sampleCount: Int,
    val maturityScore: Int, // 0..100
    val wbTempBias: Float, // [-0.35..+0.35] inverse neutralization needed
    val wbTintBias: Float, // [-0.35..+0.35]
    val hdrShadowLiftBias: Float, // Smartphone over-lifted shadows [0..0.45]
    val hdrHighlightCompBias: Float, // Smartphone flattened highlights [0..0.45]
    val digitalOversharpenIndex: Float, // [0..1] 1-2px digital HF ratio
    val denoisingPlasticityIndex: Float, // [0..1] waxy shadow smoothing severity
    val chromaBiasCsv: String, // 12 floats (legacy 6-float auto-upgraded)
    val hueBiasCsv: String, // 12 floats (legacy 6-float auto-upgraded)
    val lensOffsetsJson: String, // Per-lens (ULTRA_WIDE, MAIN_WIDE, INSENSOR_CROP_2X, OPTICAL_TELEPHOTO)
    val lightingBucketsJson: String, // Sample counts & WB scale per 4 lighting conditions
    val skinHueCenterDeg: Float, // Learned user portrait skin undertone center in Oklab deg (~52°)
    val skinChromaScale: Float, // Learned healthy skin chroma ratio
    val aiDistilledSummary: String,
    val isActiveDefault: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    // Universal Self-Calibrating ISP Metrics (Added in Schema v2 with safe defaults)
    @ColumnInfo(defaultValue = "0.35") val haloOvershootIndex: Float = 0.35f,
    @ColumnInfo(defaultValue = "0.25") val microVarianceDeficit: Float = 0.25f,
    @ColumnInfo(defaultValue = "0.0") val skinBiasDeltaL: Float = 0.0f,
    @ColumnInfo(defaultValue = "0.0") val skinBiasDeltaChroma: Float = 0.0f
)

@Keep
@Entity(tableName = "target_camera_dna")
data class TargetCameraDnaEntity(
    @PrimaryKey val id: String,
    val name: String,
    val brandSystem: String, // CameraBrandSystem.name
    val subtitle: String,
    val description: String,
    // Scene-Normalized Oklab Perceptual Distribution Signature
    val oklabMeanL: Float,
    val oklabStdL: Float,
    val oklabMeanA: Float,
    val oklabStdA: Float,
    val oklabMeanB: Float,
    val oklabStdB: Float,
    // Tonal Curve Physics
    val shadowToe: Float,
    val midtoneGamma: Float,
    val highlightShoulder: Float,
    val blackFloorLift: Float,
    val splitShadowTintA: Float,
    val splitShadowTintB: Float,
    val splitHighlightTintA: Float,
    val splitHighlightTintB: Float,
    // 3D Luminance-Coupled HSL (12-band primary; legacy 6-band auto-interpolated)
    val shadowHslJson: String,
    val midtoneHslJson: String,
    val highlightHslJson: String,
    // Spatial Frequency MTF & Lens Optical Physics
    val midFreqPopBoost: Float,
    val hfEdgeSoftening: Float,
    val preCurveCos4Vignette: Float,
    val redHalationStrength: Float,
    val microTextureType: String, // SensorTextureType.name
    val defaultGrain: Float,
    val skinProtectionDefault: Float,
    val isMonochrome: Boolean = false,
    val referenceSampleCount: Int = 0,
    val isBuiltIn: Boolean = true,
    val isCustomRecipe: Boolean = false,
    val savedSliderIntensity: Float = 1.0f,
    val savedSliderWarmth: Float = 0.0f,
    val aiOpticalNotes: String = "",
    val sortOrder: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
    // Scene-Normalization Regularization Lambda (Added in Schema v2 with safe default)
    @ColumnInfo(defaultValue = "0.38") val regularizationLambda: Float = 0.38f,
    // Custom Recipe Switch Persistence (Added in Schema v3 with safe defaults)
    @ColumnInfo(defaultValue = "0") val savedOpticalFrameStamp: Boolean = false,
    @ColumnInfo(defaultValue = "0") val savedApplySignatureTaste: Boolean = false
)

@Keep
@Entity(tableName = "personal_taste_profile")
data class PersonalTasteEntity(
    @PrimaryKey val id: Int = 1,
    val editCount: Int = 0,
    val preferredIntensityDelta: Float = 0f,
    val preferredPopDelta: Float = 0f,
    val preferredWarmthDelta: Float = 0f,
    val preferredGrainDelta: Float = 0f,
    val preferredHalationDelta: Float = 0f,
    val preferredFalloffDelta: Float = 0f,
    val preferredSkinLock: Float = 0.85f,
    val updatedAt: Long = System.currentTimeMillis()
)

@Keep
@Entity(tableName = "saved_edits")
data class SavedEditEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val outputUri: String,
    val sourceProfileName: String,
    val targetProfileName: String,
    val brandName: String,
    val subLensLabel: String,
    val lightingLabel: String,
    val exifSummary: String,
    val createdAt: Long = System.currentTimeMillis(),
    // Non-Destructive Session Re-Open Metadata (Added in Schema v3 with safe defaults)
    @ColumnInfo(defaultValue = "") val sourceInputUri: String = "",
    @ColumnInfo(defaultValue = "") val targetProfileId: String = "",
    @ColumnInfo(defaultValue = "") val slidersJson: String = ""
)
