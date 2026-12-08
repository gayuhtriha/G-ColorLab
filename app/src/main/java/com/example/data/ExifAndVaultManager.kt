package com.example.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

object ExifAndVaultManager {

    private val exportFileCounter = AtomicInteger(0)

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
        if (focal35mm in 1..20 || (focal35mm <= 0 && rawFocalMm in 0.5f..2.85f)) {
            return SubLensCategory.ULTRA_WIDE
        }
        if (digitalZoomRatio >= 1.75f &&
            (focal35mm in 21..65 || (focal35mm <= 0 && (rawFocalMm <= 0f || rawFocalMm in 2.86f..8.6f)))
        ) {
            return SubLensCategory.INSENSOR_CROP_2X
        }
        if (focal35mm in 21..41 || (focal35mm <= 0 && (rawFocalMm <= 0f || rawFocalMm in 2.86f..8.4f))) {
            return SubLensCategory.MAIN_WIDE
        }
        if (focal35mm > 65) {
            return SubLensCategory.OPTICAL_TELEPHOTO
        }
        if (focal35mm in 42..65) {
            if (mainBaselineFocalMm != null && mainBaselineFocalMm > 0f && rawFocalMm > 0f) {
                val samePhysicalFocal = abs(rawFocalMm - mainBaselineFocalMm) <= 0.35f
                val sameAperture = mainBaselineFNumber == null || mainBaselineFNumber <= 0f ||
                    abs(fNumber - mainBaselineFNumber) <= 0.15f
                if (samePhysicalFocal && sameAperture) {
                    return SubLensCategory.INSENSOR_CROP_2X
                }
            }
            if (rawFocalMm in 4.0f..8.5f && fNumber in 1.15f..2.0f) {
                val equivRatio = focal35mm.toFloat() / rawFocalMm
                if (equivRatio >= 6.8f) {
                    return SubLensCategory.INSENSOR_CROP_2X
                }
            }
            val totalPixels = imageWidthPx.toLong() * imageHeightPx.toLong()
            if (totalPixels in 1_000_000L..9_800_000L && fNumber in 1.15f..2.0f && rawFocalMm < 8.6f) {
                return SubLensCategory.INSENSOR_CROP_2X
            }
            if (rawFocalMm <= 0f && fNumber in 1.15f..2.0f && focal35mm in 45..56) {
                return SubLensCategory.INSENSOR_CROP_2X
            }
        }
        return SubLensCategory.OPTICAL_TELEPHOTO
    }

    /**
     * Parses both decimal floats (`"0.002"`, `"2.8"`) and EXIF rational fractions (`"1/500"`, `"28/10"`).
     */
    fun parseRationalOrFloatAttribute(raw: String?): Float? {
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

    /**
     * Formats an EXIF `ExposureTime` attribute (either decimal `"0.002"` or rational `"1/500"` or `"10/2500"`)
     * into `(canonicalDecimalSecondsString, humanReadableShutterLabel)`.
     */
    fun formatShutterSpeedAttribute(rawExp: String?, fallbackLabel: String = "1/125s"): Pair<String, String> {
        val trimmed = rawExp?.trim().orEmpty()
        if (trimmed.isEmpty()) return "" to fallbackLabel
        val sec = parseRationalOrFloatAttribute(trimmed)?.toDouble() ?: return "" to fallbackLabel
        val canonicalSec = String.format(Locale.US, "%.6f", sec).trimEnd('0').trimEnd('.')
        val label = when {
            sec >= 1.0 -> {
                if (abs(sec - sec.roundToInt()) < 0.05) "${sec.roundToInt()}s"
                else String.format(Locale.US, "%.1fs", sec)
            }
            sec > 0.0 -> "1/${(1.0 / sec).roundToInt().coerceAtLeast(1)}s"
            else -> fallbackLabel
        }
        return canonicalSec to label
    }

    fun buildUniqueMasterFileName(targetProfileName: String, nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(nowMs))
        val seq = (exportFileCounter.incrementAndGet() and 0xFFFF)
        val cleanProfile = targetProfileName.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').ifBlank { "Master" }
        return String.format(Locale.US, "GColorLab_%s_%s_%03d.jpg", cleanProfile, stamp, seq % 1000)
    }

    fun inspectUri(context: Context, uri: Uri, forceInternalPipeline: Boolean = false): ExifInspectionResult {
        var make = (Build.MANUFACTURER ?: "Android").replaceFirstChar { it.uppercase() }
        var model = Build.MODEL ?: "Device"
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
                } else {
                    parseRationalOrFloatAttribute(exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH))?.let {
                        rawFocalMm = it
                    }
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

                parseRationalOrFloatAttribute(exif.getAttribute(ExifInterface.TAG_F_NUMBER))?.let { parsedF ->
                    fNum = parsedF.coerceIn(0.7f, 64f)
                }

                val isoAttr = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
                if (isoAttr > 0) iso = isoAttr

                exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.let { rawExp ->
                    val (canonSec, prettyLabel) = formatShutterSpeedAttribute(rawExp, "1/125s")
                    if (canonSec.isNotEmpty()) {
                        rawExpStr = canonSec
                        expTime = prettyLabel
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

    fun saveMasterJpegToGallery(
        context: Context,
        bitmap: Bitmap,
        targetProfileName: String,
        exifInfo: ExifInspectionResult?,
        isInternalCapture: Boolean,
        preferWideGamutP3: Boolean = false,
        jpegQuality: Int = com.example.model.ExportJpegQuality.IDEAL_92.quality
    ): Uri? {
        var tempFile: File? = null
        return try {
            val fileName = buildUniqueMasterFileName(targetProfileName)
            val cacheBase = context.cacheDir.canonicalFile
            val createdTemp = File.createTempFile("gclab_export_", ".jpg", cacheBase).canonicalFile
            tempFile = createdTemp
            if (!createdTemp.path.startsWith(cacheBase.path + File.separator)) {
                createdTemp.delete()
                return null
            }

            val bitmapToWrite = if (preferWideGamutP3 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Api29SetColorSpaceHelper.ensureDisplayP3Tag(bitmap)
            } else {
                bitmap
            }

            val clampedQuality = jpegQuality.coerceIn(70, 100)
            FileOutputStream(createdTemp).use { fos ->
                bitmapToWrite.compress(Bitmap.CompressFormat.JPEG, clampedQuality, fos)
            }

            try {
                val exif = ExifInterface(createdTemp.absolutePath)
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
                        parseRationalOrFloatAttribute(info.rawExposureTimeSec)?.let { sec ->
                            exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", sec))
                        }
                    }
                    if (info.iso > 0) {
                        exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, info.iso.toString())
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
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                exif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, bitmapToWrite.width.toString())
                exif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, bitmapToWrite.height.toString())
                exif.setAttribute(ExifInterface.TAG_COLOR_SPACE, if (preferWideGamutP3) "65535" else "1")
                exif.saveAttributes()
            } catch (_: Exception) {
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
            val outUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(outUri)?.use { out ->
                createdTemp.inputStream().use { input -> input.copyTo(out) }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val doneValues = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(outUri, doneValues, null, null)
            }
            outUri
        } catch (_: Exception) {
            null
        } finally {
            runCatching { tempFile?.delete() }
        }
    }

    fun serializeVaultJson(
        sources: List<SourceSensorDnaEntity>,
        targets: List<TargetCameraDnaEntity>,
        taste: PersonalTasteEntity?
    ): String {
        val root = JSONObject()
        root.put("format", "gcolorlab_vault_v1")
        root.put("schemaRevision", 3)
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
                    put("savedOpticalFrameStamp", t.savedOpticalFrameStamp)
                    put("savedApplySignatureTaste", t.savedApplySignatureTaste)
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

    private val PAREN_OR_BRACKET_REGEX = Regex("\\([^)]*\\)|\\[[^]]*\\]")
    private val DOTTED_VERSION_REGEX = Regex("(?i)(?:\\bv?|_v?|(?<=[a-z]))\\d+(?:\\.\\d+)+[a-z0-9._\\-]*")
    private val EXPLICIT_VER_TOKEN_REGEX = Regex(
        "(?i)(?:\\b|_)(?:v|ver|version|rev|rel|r|rc|build|code|alpha|beta)[._\\-\\s]*\\d+[a-z0-9._\\-]*"
    )
    private val TRAILING_BUILD_NUM_REGEX = Regex("(?i)(?<=[a-z])\\s+\\d{2,}\\b")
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

    fun normalizeThirdPartySoftwareSlug(
        rawSoftware: String?,
        make: String = "",
        model: String = ""
    ): String? {
        val trimmed = rawSoftware?.trim().orEmpty()
        if (trimmed.isBlank()) return null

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
     * Canonical Source Sensor DNA `signatureKey` generator.
     * Preserves deterministic `signatureKey` for EXIF & `.gclab` deduplication while keeping
     * user-visible UI labels clean and free of local smartphone hardware model codes.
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

        val localDeviceModel = (Build.MODEL ?: "").trim()
        val isLocalDevice = localDeviceModel.isNotEmpty() && model.trim().equals(localDeviceModel, ignoreCase = true)

        val appSlug = normalizeThirdPartySoftwareSlug(software, make, model)
        return if (appSlug != null) {
            val cleanAppLabel = extractCleanAppDisplayName(software, appSlug)
            val uiSuffix = if (isLocalDevice) "Perangkat Utama" else "Eksternal"
            "${baseHwKey}_3p_${appSlug}" to "Kamera ($cleanAppLabel • $uiSuffix)"
        } else {
            val uiLabel = if (isLocalDevice) {
                "Kamera Bawaan Perangkat Utama"
            } else {
                val cleanMake = make.trim().ifBlank { "Perangkat" }
                "Kamera Bawaan ($cleanMake)"
            }
            "${baseHwKey}_stock" to uiLabel
        }
    }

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

    private object Api26DecodeColorSpaceHelper {
        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.O)
        fun applyPreferredP3(opts: BitmapFactory.Options) {
            try {
                opts.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
            } catch (_: Throwable) {
            }
        }
    }

    private object Api29SetColorSpaceHelper {
        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.Q)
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
