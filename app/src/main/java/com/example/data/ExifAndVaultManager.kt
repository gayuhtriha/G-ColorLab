package com.example.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.example.engine.UltraHdrGainmapHelper
import com.example.model.ExifInspectionResult
import com.example.model.LightingBucket
import com.example.model.SubLensCategory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

object ExifAndVaultManager {

    /**
     * Deletes temporary files inside `context.cacheDir` older than [maxAgeMs] (default 24 hours)
     * so leftover interrupted export/capture cache files never accumulate over years of usage.
     */
    fun cleanStaleCacheFiles(
        context: Context,
        maxAgeMs: Long = 24L * 60L * 60L * 1000L
    ): Int {
        return try {
            val dir = context.cacheDir ?: return 0
            val now = System.currentTimeMillis()
            var deletedCount = 0
            dir.listFiles()?.forEach { f ->
                if (f.isFile && (now - f.lastModified()) > maxAgeMs) {
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        deletedCount++
                    }
                }
            }
            deletedCount
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * Universal Cross-Vendor Sub-Lens Router (Zero OEM/Model Hardcoding):
     * Distinguishes ULTRA_WIDE, MAIN_WIDE, INSENSOR_CROP_2X, and OPTICAL_TELEPHOTO
     * purely from physical focal length (mm), 35mm-equivalent focal length, f-number aperture,
     * digital zoom ratio, pixel dimensions, and optional main-sensor baseline comparison.
     */
    fun classifySubLens(
        focal35mm: Int,
        rawFocalMm: Float,
        fNumber: Float,
        imageWidthPx: Int = 0,
        imageHeightPx: Int = 0,
        mainBaselineFocalMm: Float? = null,
        mainBaselineFNumber: Float? = null,
        digitalZoomRatio: Float = 1.0f
    ): SubLensCategory {
        // 1. Ultra-Wide: 35mm equiv <= 20mm or very short physical focal length (< 2.85mm)
        if (focal35mm in 1..20 || (focal35mm <= 0 && rawFocalMm in 0.5f..2.85f)) {
            return SubLensCategory.ULTRA_WIDE
        }

        // 1b. Explicit >= 1.75x Digital/In-Sensor Zoom Ratio on Main Wide sensor -> INSENSOR_CROP_2X!
        if (digitalZoomRatio >= 1.75f &&
            (focal35mm in 21..65 || (focal35mm <= 0 && (rawFocalMm <= 0f || rawFocalMm in 2.86f..8.6f)))
        ) {
            return SubLensCategory.INSENSOR_CROP_2X
        }

        // 2. Main Wide (1x): 35mm equiv 21-41mm (or standard physical focal length when 35mm tag missing)
        if (focal35mm in 21..41 || (focal35mm <= 0 && (rawFocalMm <= 0f || rawFocalMm in 2.86f..8.4f))) {
            return SubLensCategory.MAIN_WIDE
        }

        // 3. Long telephoto (> 65mm equiv) is always a dedicated optical/periscope telephoto module
        if (focal35mm > 65) {
            return SubLensCategory.OPTICAL_TELEPHOTO
        }

        // 4. 2x Zone (42mm..65mm equiv): Mathematically distinguish In-Sensor Crop from Optical Telephoto
        if (focal35mm in 42..65) {
            // Check A: Matches known 1x Main physical focal length & f-number -> In-Sensor Crop!
            if (mainBaselineFocalMm != null && mainBaselineFocalMm > 0f && rawFocalMm > 0f) {
                val samePhysicalFocal = abs(rawFocalMm - mainBaselineFocalMm) <= 0.35f
                val sameAperture = mainBaselineFNumber == null || mainBaselineFNumber <= 0f ||
                    abs(fNumber - mainBaselineFNumber) <= 0.15f
                if (samePhysicalFocal && sameAperture) {
                    return SubLensCategory.INSENSOR_CROP_2X
                }
            }

            // Check B: Intrinsic optical ratio & fast main-sensor aperture geometry.
            // Main 1x sensors have rawFocal in [4.0..8.5mm] and fast fNumber <= 2.0 (normal 1x ratio ~3.4..5.5).
            // When cropped >= 1.75x in-sensor to 44-62mm equiv, focal35 / rawFocal jumps >= 6.8 while fNumber stays <= 2.0!
            if (rawFocalMm in 4.0f..8.5f && fNumber in 1.15f..2.0f) {
                val equivRatio = focal35mm.toFloat() / rawFocalMm
                if (equivRatio >= 6.8f) {
                    return SubLensCategory.INSENSOR_CROP_2X
                }
            }

            // Check C: Cropped resolution window (< 9.8MP) paired with fast main-sensor aperture (<= f/2.0)
            val totalPixels = imageWidthPx.toLong() * imageHeightPx.toLong()
            if (totalPixels in 1_000_000L..9_800_000L && fNumber in 1.15f..2.0f && rawFocalMm < 8.6f) {
                return SubLensCategory.INSENSOR_CROP_2X
            }

            // Check D: Missing physical focal length tag, fast main aperture, classic 45-56mm 2x crop tag
            if (rawFocalMm <= 0f && fNumber in 1.15f..2.0f && focal35mm in 45..56) {
                return SubLensCategory.INSENSOR_CROP_2X
            }
        }

        return SubLensCategory.OPTICAL_TELEPHOTO
    }

    private fun parseRationalOrFloatAttribute(raw: String?): Float? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        trimmed.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }?.let { return it }
        val slash = trimmed.indexOf('/')
        if (slash > 0 && slash < trimmed.length - 1) {
            val num = trimmed.substring(0, slash).trim().toFloatOrNull()
            val den = trimmed.substring(slash + 1).trim().toFloatOrNull()
            if (num != null && den != null && den > 0f) {
                val v = num / den
                if (v.isFinite() && v > 0f) return v
            }
        }
        return null
    }

    fun inspectUri(context: Context, uri: Uri, forceInternalPipeline: Boolean = false): ExifInspectionResult {
        var make = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        var model = Build.MODEL
        var hasRawMakeOrModel = false
        var software = ""
        var userComment = ""
        var dateTimeOrig = ""
        var rawExpStr = ""
        var focal35 = 26
        var rawFocalMm = 0f
        var digitalZoomRatio = 1.0f
        var fNum = 1.8f
        var iso = 100
        var expTime = "1/125s"
        var imgW = 0
        var imgH = 0

        try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                exif.getAttribute(ExifInterface.TAG_MAKE)?.takeIf { it.isNotBlank() }?.let {
                    make = it.trim()
                    hasRawMakeOrModel = true
                }
                exif.getAttribute(ExifInterface.TAG_MODEL)?.takeIf { it.isNotBlank() }?.let {
                    model = it.trim()
                    hasRawMakeOrModel = true
                }
                exif.getAttribute(ExifInterface.TAG_SOFTWARE)?.let { software = it.trim() }
                exif.getAttribute(ExifInterface.TAG_USER_COMMENT)?.let { userComment = it.trim() }
                exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.let { dateTimeOrig = it.trim() }

                val rawFocalDouble = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
                if (rawFocalDouble > 0.0) {
                    rawFocalMm = rawFocalDouble.toFloat()
                }

                parseRationalOrFloatAttribute(exif.getAttribute(ExifInterface.TAG_DIGITAL_ZOOM_RATIO))?.let { dz ->
                    digitalZoomRatio = dz.coerceIn(1.0f, 20.0f)
                }

                val f35Attr = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
                if (f35Attr > 0) {
                    focal35 = f35Attr
                } else if (rawFocalMm > 0f) {
                    focal35 = when {
                        rawFocalMm < 2.85f -> 15
                        rawFocalMm < 8.4f -> 26
                        else -> 65
                    }
                }
                if (digitalZoomRatio >= 1.75f && focal35 in 21..35) {
                    focal35 = (focal35 * digitalZoomRatio).roundToInt().coerceIn(45, 62)
                }

                exif.getAttribute(ExifInterface.TAG_F_NUMBER)?.toFloatOrNull()?.let { fNum = it }
                val isoAttr = exif.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
                if (isoAttr > 0) iso = isoAttr

                exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.let { rawExp ->
                    rawExpStr = rawExp.trim()
                    rawExp.toDoubleOrNull()?.let { sec ->
                        expTime = if (sec >= 1.0) {
                            "${sec}s"
                        } else if (sec > 0.0) {
                            "1/${(1.0 / sec).roundToInt()}s"
                        } else {
                            "1/125s"
                        }
                    }
                }

                imgW = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                imgH = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
            }

            if (imgW <= 0 || imgH <= 0) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { s ->
                    BitmapFactory.decodeStream(s, null, bounds)
                }
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    imgW = bounds.outWidth
                    imgH = bounds.outHeight
                }
            }
        } catch (_: Exception) {
            // Keep clean fallbacks
        }

        val isInternal = forceInternalPipeline ||
            software.contains("G-ColorLab", ignoreCase = true) ||
            userComment.contains(CuratedCameraProfiles.INTERNAL_PIPELINE_KEY, ignoreCase = true)

        val (sigKey, sourceLabel) = buildSourceSignatureKey(
            make = make,
            model = model,
            software = software,
            userComment = userComment,
            forceInternalPipeline = isInternal
        )

        val subLens = classifySubLens(
            focal35mm = focal35,
            rawFocalMm = rawFocalMm,
            fNumber = fNum,
            imageWidthPx = imgW,
            imageHeightPx = imgH,
            digitalZoomRatio = digitalZoomRatio
        )

        val lighting = when {
            iso >= 700 -> LightingBucket.LOW_LIGHT
            iso in 260..699 -> LightingBucket.WARM_INDOOR
            iso in 130..259 -> LightingBucket.OVERCAST_SHADE
            else -> LightingBucket.DAYLIGHT
        }

        return ExifInspectionResult(
            make = make,
            model = model,
            software = software,
            exifSignatureKey = sigKey,
            displaySourceLabel = sourceLabel,
            focalLength35mm = focal35,
            subLens = subLens,
            fNumber = fNum,
            iso = iso,
            shutterSpeed = expTime,
            detectedLighting = lighting,
            isInternalLockedPipeline = isInternal,
            rawFocalLengthMm = rawFocalMm,
            rawExposureTimeSec = rawExpStr,
            dateTimeOriginal = dateTimeOrig,
            imageWidthPx = imgW,
            imageHeightPx = imgH,
            hasRawCameraMakeOrModel = hasRawMakeOrModel || forceInternalPipeline,
            digitalZoomRatio = if (subLens == SubLensCategory.INSENSOR_CROP_2X && digitalZoomRatio < 1.75f) {
                2.0f
            } else {
                digitalZoomRatio
            }
        )
    }

    fun loadOrientedBitmap(
        context: Context,
        uri: Uri,
        maxDimension: Int,
        preferWideGamutP3: Boolean = false
    ): Bitmap? {
        return try {
            var orientation = ExifInterface.ORIENTATION_NORMAL
            context.contentResolver.openInputStream(uri)?.use { s ->
                orientation = ExifInterface(s).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { s ->
                BitmapFactory.decodeStream(s, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            val longest = max(bounds.outWidth, bounds.outHeight)
            while (longest / sampleSize > maxDimension * 1.45f) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
                if (preferWideGamutP3 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Api26DecodeColorSpaceHelper.applyPreferredP3(this)
                }
            }
            val raw = context.contentResolver.openInputStream(uri)?.use { s ->
                BitmapFactory.decodeStream(s, null, decodeOpts)
            } ?: return null

            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
            }

            val curLongest = max(raw.width, raw.height)
            if (curLongest > maxDimension) {
                val scale = maxDimension.toFloat() / curLongest.toFloat()
                matrix.postScale(scale, scale)
            }

            if (matrix.isIdentity) {
                raw
            } else {
                val transformed = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                UltraHdrGainmapHelper.preserveGainmapOnTransform(raw, transformed, matrix)
                if (transformed !== raw) raw.recycle()
                transformed
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Saves Visual-Lossless Master JPEG (default 92% quality, ~2.4-3.2 MB with identical grain/acutance,
     * configurable across 85% / 92% / 98%) to MediaStore Pictures/G-ColorLab, preserving photographic
     * EXIF metadata and Display P3 ICC color profile (API 26+) with zero broad storage permissions.
     */
    fun saveMasterJpegToGallery(
        context: Context,
        bitmap: Bitmap,
        targetProfileName: String,
        exifInfo: ExifInspectionResult?,
        isInternalCapture: Boolean,
        preferWideGamutP3: Boolean = false,
        jpegQuality: Int = com.example.model.ExportJpegQuality.IDEAL_92.quality
    ): Uri? {
        return try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val cleanProfile = targetProfileName.replace(Regex("[^A-Za-z0-9]+"), "_")
            val fileName = "GColorLab_${cleanProfile}_$stamp.jpg"

            val cacheBase = context.cacheDir.canonicalFile
            val tempFile = File(cacheBase, fileName).canonicalFile
            if (!tempFile.path.startsWith(cacheBase.path + File.separator)) {
                return null
            }

            val bitmapToWrite = if (preferWideGamutP3 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Api29SetColorSpaceHelper.ensureDisplayP3Tag(bitmap)
            } else {
                bitmap
            }

            val clampedQuality = jpegQuality.coerceIn(70, 100)
            FileOutputStream(tempFile).use { fos ->
                bitmapToWrite.compress(Bitmap.CompressFormat.JPEG, clampedQuality, fos)
            }

            // Preserve photographic EXIF tags safely on tempFile before streaming into MediaStore
            try {
                val exif = ExifInterface(tempFile.absolutePath)
                exif.setAttribute(ExifInterface.TAG_MAKE, exifInfo?.make ?: Build.MANUFACTURER)
                exif.setAttribute(ExifInterface.TAG_MODEL, exifInfo?.model ?: Build.MODEL)
                exif.setAttribute(
                    ExifInterface.TAG_SOFTWARE,
                    if (isInternalCapture) "G-ColorLab Locked-ISP • $targetProfileName"
                    else "G-ColorLab Optical Engine • $targetProfileName"
                )
                exif.setAttribute(
                    ExifInterface.TAG_USER_COMMENT,
                    if (isInternalCapture) CuratedCameraProfiles.INTERNAL_PIPELINE_KEY else "GCOLORLAB_MASTER"
                )

                val fallbackDate = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
                val origDate = exifInfo?.dateTimeOriginal?.takeIf { it.isNotBlank() } ?: fallbackDate
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, origDate)
                exif.setAttribute(ExifInterface.TAG_DATETIME, fallbackDate)

                exifInfo?.let { info ->
                    if (info.fNumber > 0f) {
                        exif.setAttribute(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.2f", info.fNumber))
                    }
                    if (info.rawExposureTimeSec.isNotBlank()) {
                        exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, info.rawExposureTimeSec)
                    }
                    if (info.iso > 0) {
                        exif.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, info.iso.toString())
                    }
                    if (info.rawFocalLengthMm > 0f) {
                        val num = (info.rawFocalLengthMm * 100f).roundToInt()
                        exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "$num/100")
                    }
                    val is2xCrop = info.subLens == SubLensCategory.INSENSOR_CROP_2X
                    val resolved35mm = when {
                        is2xCrop && info.focalLength35mm in 42..65 -> info.focalLength35mm
                        is2xCrop -> 52
                        else -> info.focalLength35mm
                    }
                    if (resolved35mm > 0) {
                        exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, resolved35mm.toString())
                    }
                    if (is2xCrop) {
                        exif.setAttribute(ExifInterface.TAG_DIGITAL_ZOOM_RATIO, "2.0")
                    } else if (info.digitalZoomRatio > 1.05f) {
                        exif.setAttribute(
                            ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
                            String.format(Locale.US, "%.2f", info.digitalZoomRatio)
                        )
                    }
                }
                // Explicitly lock TAG_ORIENTATION to ORIENTATION_NORMAL ("1") and upright pixel dimensions
                // because pixels in bitmapToWrite have already been physically oriented, preventing double-rotation.
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                exif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, bitmapToWrite.width.toString())
                exif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, bitmapToWrite.height.toString())
                exif.setAttribute(ExifInterface.TAG_COLOR_SPACE, if (preferWideGamutP3) "65535" else "1")
                exif.saveAttributes()
            } catch (_: Exception) {
                // Non-fatal if device EXIF writer skips optional tag
            }

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/G-ColorLab")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }

            val resolver = context.contentResolver
            val outUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: run {
                tempFile.delete()
                return null
            }
            resolver.openOutputStream(outUri)?.use { out ->
                tempFile.inputStream().use { input -> input.copyTo(out) }
            }
            tempFile.delete()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val doneValues = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(outUri, doneValues, null, null)
            }
            outUri
        } catch (_: Exception) {
            null
        }
    }

    // --- Portable .gclab Lifelong Vault Backup / Restore (Backward compatible with gcolorlab_vault_v1) ---
    fun serializeVaultJson(
        sources: List<SourceSensorDnaEntity>,
        targets: List<TargetCameraDnaEntity>,
        taste: PersonalTasteEntity?
    ): String {
        val root = JSONObject()
        root.put("format", "gcolorlab_vault_v1")
        root.put("schemaRevision", 2)
        root.put("exportedAt", System.currentTimeMillis())

        val srcArr = JSONArray()
        sources.forEach { s ->
            srcArr.put(
                JSONObject().apply {
                    put("profileName", s.profileName)
                    put("pipelineType", s.pipelineType)
                    put("exifSignatureKey", s.exifSignatureKey)
                    put("sampleCount", s.sampleCount)
                    put("maturityScore", s.maturityScore)
                    put("wbTempBias", s.wbTempBias.toDouble())
                    put("wbTintBias", s.wbTintBias.toDouble())
                    put("hdrShadowLiftBias", s.hdrShadowLiftBias.toDouble())
                    put("hdrHighlightCompBias", s.hdrHighlightCompBias.toDouble())
                    put("digitalOversharpenIndex", s.digitalOversharpenIndex.toDouble())
                    put("denoisingPlasticityIndex", s.denoisingPlasticityIndex.toDouble())
                    put("haloOvershootIndex", s.haloOvershootIndex.toDouble())
                    put("microVarianceDeficit", s.microVarianceDeficit.toDouble())
                    put("skinBiasDeltaL", s.skinBiasDeltaL.toDouble())
                    put("skinBiasDeltaChroma", s.skinBiasDeltaChroma.toDouble())
                    put("chromaBiasCsv", s.chromaBiasCsv)
                    put("hueBiasCsv", s.hueBiasCsv)
                    put("lensOffsetsJson", s.lensOffsetsJson)
                    put("lightingBucketsJson", s.lightingBucketsJson)
                    put("skinHueCenterDeg", s.skinHueCenterDeg.toDouble())
                    put("skinChromaScale", s.skinChromaScale.toDouble())
                    put("aiDistilledSummary", s.aiDistilledSummary)
                    put("isActiveDefault", s.isActiveDefault)
                }
            )
        }
        root.put("sources", srcArr)

        val tgtArr = JSONArray()
        targets.filter { t ->
            !t.isBuiltIn || t.isCustomRecipe || t.referenceSampleCount > 0
        }.forEach { t ->
            tgtArr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("name", t.name)
                    put("brandSystem", t.brandSystem)
                    put("subtitle", t.subtitle)
                    put("description", t.description)
                    put("oklabMeanL", t.oklabMeanL.toDouble())
                    put("oklabStdL", t.oklabStdL.toDouble())
                    put("oklabMeanA", t.oklabMeanA.toDouble())
                    put("oklabStdA", t.oklabStdA.toDouble())
                    put("oklabMeanB", t.oklabMeanB.toDouble())
                    put("oklabStdB", t.oklabStdB.toDouble())
                    put("shadowToe", t.shadowToe.toDouble())
                    put("midtoneGamma", t.midtoneGamma.toDouble())
                    put("highlightShoulder", t.highlightShoulder.toDouble())
                    put("blackFloorLift", t.blackFloorLift.toDouble())
                    put("splitShadowTintA", t.splitShadowTintA.toDouble())
                    put("splitShadowTintB", t.splitShadowTintB.toDouble())
                    put("splitHighlightTintA", t.splitHighlightTintA.toDouble())
                    put("splitHighlightTintB", t.splitHighlightTintB.toDouble())
                    put("shadowHslJson", t.shadowHslJson)
                    put("midtoneHslJson", t.midtoneHslJson)
                    put("highlightHslJson", t.highlightHslJson)
                    put("midFreqPopBoost", t.midFreqPopBoost.toDouble())
                    put("hfEdgeSoftening", t.hfEdgeSoftening.toDouble())
                    put("preCurveCos4Vignette", t.preCurveCos4Vignette.toDouble())
                    put("redHalationStrength", t.redHalationStrength.toDouble())
                    put("microTextureType", t.microTextureType)
                    put("defaultGrain", t.defaultGrain.toDouble())
                    put("skinProtectionDefault", t.skinProtectionDefault.toDouble())
                    put("isMonochrome", t.isMonochrome)
                    put("referenceSampleCount", t.referenceSampleCount)
                    put("isBuiltIn", t.isBuiltIn)
                    put("isCustomRecipe", t.isCustomRecipe)
                    put("savedSliderIntensity", t.savedSliderIntensity.toDouble())
                    put("savedSliderWarmth", t.savedSliderWarmth.toDouble())
                    put("aiOpticalNotes", t.aiOpticalNotes)
                    put("sortOrder", t.sortOrder)
                    put("regularizationLambda", t.regularizationLambda.toDouble())
                }
            )
        }
        root.put("targets", tgtArr)

        taste?.let { p ->
            root.put(
                "taste",
                JSONObject().apply {
                    put("editCount", p.editCount)
                    put("preferredIntensityDelta", p.preferredIntensityDelta.toDouble())
                    put("preferredPopDelta", p.preferredPopDelta.toDouble())
                    put("preferredWarmthDelta", p.preferredWarmthDelta.toDouble())
                    put("preferredGrainDelta", p.preferredGrainDelta.toDouble())
                    put("preferredHalationDelta", p.preferredHalationDelta.toDouble())
                    put("preferredFalloffDelta", p.preferredFalloffDelta.toDouble())
                    put("preferredSkinLock", p.preferredSkinLock.toDouble())
                }
            )
        }
        return root.toString(2)
    }

    // --- Pure Deterministic EXIF Software & SignatureKey Deduplication (Zero OEM Hardcoding) ---
    private val PAREN_OR_BRACKET_REGEX = Regex("\\([^)]*\\)|\\[[^]]*\\]")
    // Matches dotted version numbers anywhere: "1.52.1", "v8.2", "9.2.14_V11.0", "3.4.1-rc2", "1.0.540104767zd"
    private val DOTTED_VERSION_REGEX = Regex("(?i)(?:\\bv?|_v?|(?<=[a-z]))\\d+(?:\\.\\d+)+[a-z0-9._\\-]*")
    // Matches explicit version/release/build markers: "v8", "ver 2", "version 10", "r18", "rc2", "build 402", "beta3"
    private val EXPLICIT_VER_TOKEN_REGEX = Regex(
        "(?i)(?:\\b|_)(?:v|ver|version|rev|rel|r|rc|build|code|alpha|beta)[._\\-\\s]*\\d+[a-z0-9._\\-]*"
    )
    // Matches trailing pure build integers after an alphabetic word: "OpenCamera 102" -> "OpenCamera"
    private val TRAILING_BUILD_NUM_REGEX = Regex("(?i)(?<=[a-z])\\s+\\d{2,}\\b")
    // Structural OS/ROM firmware build-fingerprint patterns placed in TAG_SOFTWARE by stock camera HALs
    private val AOSP_BUILD_ID_REGEX = Regex("^[A-Z0-9]{2,6}\\d\\.\\d{5,}\\.\\d+[A-Z0-9._\\-]*$")
    private val ROM_BUILD_ID_REGEX = Regex("^(?:OS|V|RKQ|SKQ|TKQ|UKQ|VKQ)\\d+(?:\\.\\d+){2,}\\.[A-Z]{4,}[A-Z0-9._\\-]*$")
    private val BASEBAND_BUILD_REGEX = Regex("^[A-Z]\\d{3,4}[A-Z]{2,5}\\d[A-Z0-9]{3,}$")

    fun sanitizeHardwareToken(raw: String?): String {
        val cleaned = raw.orEmpty()
            .trim()
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
        return cleaned.ifBlank { "unknown" }
    }

    /**
     * Normalizes EXIF `Software` into a version-invariant 3rd-party app base slug (e.g.,
     * `"OpenCamera 1.52.1"` & `"OpenCamera 1.53.0"` -> `"opencamera"`, `"ProShot v8.2"` -> `"proshot"`).
     * Returns `null` when `rawSoftware` is empty or is a structural OS/firmware build ID so stock
     * camera captures consistently map to `*_stock`.
     */
    fun normalizeThirdPartySoftwareSlug(
        rawSoftware: String?,
        make: String = "",
        model: String = ""
    ): String? {
        val trimmed = rawSoftware?.trim().orEmpty()
        if (trimmed.isBlank()) return null

        // Structural firmware/OS build fingerprint check (keeps stock camera unified across OTA updates)
        val upperNoSpace = trimmed.replace(" ", "")
        if (AOSP_BUILD_ID_REGEX.matches(upperNoSpace) ||
            ROM_BUILD_ID_REGEX.matches(upperNoSpace) ||
            BASEBAND_BUILD_REGEX.matches(upperNoSpace)
        ) {
            return null
        }

        val makeSlug = sanitizeHardwareToken(make)
        val modelSlug = sanitizeHardwareToken(model)

        var working = trimmed
            .replace("HDR+", "hdrplus", ignoreCase = true)
            .replace(PAREN_OR_BRACKET_REGEX, " ")
        working = DOTTED_VERSION_REGEX.replace(working, " ")
        working = EXPLICIT_VER_TOKEN_REGEX.replace(working, " ")
        working = TRAILING_BUILD_NUM_REGEX.replace(working, " ")

        val slug = working
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(24)
            .trim('_')

        // Reject empty, pure-numeric, or bare hardware/OS echo strings
        if (slug.isBlank() ||
            slug.none { it in 'a'..'z' } ||
            slug == "android" ||
            slug == "camera" ||
            slug == "mediatek_camera_applicat" ||
            slug == makeSlug ||
            slug == modelSlug ||
            slug == "${makeSlug}_${modelSlug}"
        ) {
            return null
        }
        return slug
    }

    private fun extractCleanAppDisplayName(rawSoftware: String, fallbackSlug: String): String {
        var display = rawSoftware.trim()
            .replace(PAREN_OR_BRACKET_REGEX, " ")
        display = DOTTED_VERSION_REGEX.replace(display, " ")
        display = EXPLICIT_VER_TOKEN_REGEX.replace(display, " ")
        display = TRAILING_BUILD_NUM_REGEX.replace(display, " ")
        val collapsed = display.replace(Regex("[_\\s]+"), " ").trim()
        return collapsed.ifBlank {
            fallbackSlug.replace('_', ' ').replaceFirstChar { it.uppercase(Locale.US) }
        }
    }

    /**
     * Canonical Source Sensor DNA `signatureKey` generator:
     * 1. Internal Locked-ISP Camera -> `"GCOLORLAB_LOCKED_ISP_V1"`
     * 2. 3rd-Party Camera App -> `"<make>_<model>_3p_<app_base>"` (version-stripped)
     * 3. Stock Device Camera -> `"<make>_<model>_stock"`
     */
    fun buildSourceSignatureKey(
        make: String,
        model: String,
        software: String,
        userComment: String = "",
        forceInternalPipeline: Boolean = false
    ): Pair<String, String> {
        val isInternal = forceInternalPipeline ||
            software.contains("G-ColorLab", ignoreCase = true) ||
            userComment.contains(CuratedCameraProfiles.INTERNAL_PIPELINE_KEY, ignoreCase = true)
        if (isInternal) {
            return CuratedCameraProfiles.INTERNAL_PIPELINE_KEY to "Kamera Internal G-ColorLab"
        }

        val makeSlug = sanitizeHardwareToken(make)
        val modelSlug = sanitizeHardwareToken(model)
        val baseHwKey = if (modelSlug.startsWith("${makeSlug}_")) {
            modelSlug
        } else {
            "${makeSlug}_${modelSlug}"
        }

        val appSlug = normalizeThirdPartySoftwareSlug(software, make, model)
        return if (appSlug != null) {
            val cleanAppLabel = extractCleanAppDisplayName(software, appSlug)
            "${baseHwKey}_3p_${appSlug}" to "Kamera ($cleanAppLabel • ${model.trim()})"
        } else {
            val cleanMake = make.trim().ifBlank { "Android" }
            val cleanModel = model.trim().ifBlank { "Device" }
            "${baseHwKey}_stock" to "Kamera Bawaan $cleanMake $cleanModel"
        }
    }

    /**
     * Normalizes imported or legacy `exifSignatureKey` strings so legacy `*_sw_<app_ver>` keys
     * or versioned `*_3p_<app_ver>` keys seamlessly deduplicate into canonical `*_3p_<app_base>`.
     */
    fun normalizeImportedSignatureKey(rawSig: String): String {
        val trimmed = rawSig.trim().take(120)
        if (trimmed.isBlank()) return ""
        if (trimmed.equals(CuratedCameraProfiles.INTERNAL_PIPELINE_KEY, ignoreCase = true)) {
            return CuratedCameraProfiles.INTERNAL_PIPELINE_KEY
        }

        val lower = trimmed.lowercase(Locale.US)
        val marker3p = lower.indexOf("_3p_")
        val markerSw = lower.indexOf("_sw_")
        val splitIdx = when {
            marker3p > 0 -> marker3p to 4
            markerSw > 0 -> markerSw to 4
            else -> null
        }

        if (splitIdx != null) {
            val (idx, markerLen) = splitIdx
            val hwPart = lower.substring(0, idx).replace(Regex("[^a-z0-9]+"), "_").trim('_')
            val rawAppPart = lower.substring(idx + markerLen).replace('_', '.')
            val spaceAppPart = lower.substring(idx + markerLen)
                .replace(Regex("(?<=\\d)_(?=\\d)"), ".")
                .replace('_', ' ')
            val slug = normalizeThirdPartySoftwareSlug(spaceAppPart)
                ?: normalizeThirdPartySoftwareSlug(rawAppPart)
            return if (slug != null) {
                "${hwPart}_3p_${slug}"
            } else {
                "${hwPart}_stock"
            }
        }

        if (lower.endsWith("_stock")) {
            val hwPart = lower.removeSuffix("_stock").replace(Regex("[^a-z0-9]+"), "_").trim('_')
            return if (hwPart.isNotBlank()) "${hwPart}_stock" else "unknown_device_stock"
        }

        return lower.replace(Regex("[^a-z0-9_]+"), "_").trim('_')
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26DecodeColorSpaceHelper {
        fun applyPreferredP3(opts: BitmapFactory.Options) {
            try {
                opts.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
            } catch (_: Throwable) {
                // Fallback to default sRGB
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object Api29SetColorSpaceHelper {
        fun ensureDisplayP3Tag(bitmap: Bitmap): Bitmap {
            return try {
                val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
                if (bitmap.colorSpace != p3) {
                    bitmap.setColorSpace(p3)
                }
                bitmap
            } catch (_: Throwable) {
                bitmap
            }
        }
    }
}
