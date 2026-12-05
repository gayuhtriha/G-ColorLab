package com.example.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import com.example.data.ExifAndVaultManager
import com.example.model.ExifInspectionResult
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * XPan / Panorama Seamless Carousel Splitter (`65:24` -> `4:5` Portrait Slides):
 * 1. Crops non-panoramic frames into an optical `65:24` XPan window (or preserves already-panoramic `>= 1.65:1` frames).
 * 2. Computes `2..4` contiguous, exact `4:5` (`width * 5 == height * 4`) seamless vertical slices with 0-pixel seam gap.
 * 3. Appends 1 final `4:5` summary slide featuring the full panoramic frame centered on an **Obsidian Matte (`#0B0C0E`)** canvas.
 * 4. Saves all slides sequentially at JPEG 100% into `Pictures/G-ColorLab` via `MediaStore` with zero storage permissions.
 */
object PanoramaCarouselExporter {

    const val OBSIDIAN_MATTE_HEX = "#0B0C0E"
    const val OBSIDIAN_MATTE_ARGB: Int = 0xFF0B0C0E.toInt()
    private const val XPAN_ASPECT = 65f / 24f
    private const val SLIDE_PORTRAIT_ASPECT = 4f / 5f // 0.8f

    data class IntRectSpec(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int
    ) {
        val right: Int get() = left + width
        val bottom: Int get() = top + height
    }

    data class CarouselGeometrySpec(
        val panoCropRect: IntRectSpec,
        val slideRectsInSource: List<IntRectSpec>,
        val slideWidth: Int,
        val slideHeight: Int,
        val summaryWidth: Int,
        val summaryHeight: Int,
        val summaryPanoDestRect: IntRectSpec,
        val summaryBackgroundArgb: Int = OBSIDIAN_MATTE_ARGB
    ) {
        val slideCount: Int get() = slideRectsInSource.size
        val totalOutputSlideCount: Int get() = slideRectsInSource.size + 1
    }

    /**
     * Pure JVM-testable geometry solver guaranteeing exact integer `4:5` ratios (`width * 5 == height * 4`),
     * zero seam gap (`slide[i].right == slide[i+1].left`), and Obsidian Matte `#0B0C0E` `4:5` summary framing.
     */
    fun computeCarouselGeometry(
        srcWidth: Int,
        srcHeight: Int,
        minSlides: Int = 2,
        maxSlides: Int = 4
    ): CarouselGeometrySpec {
        val safeW = srcWidth.coerceAtLeast(32)
        val safeH = srcHeight.coerceAtLeast(32)
        val safeMin = minSlides.coerceIn(2, 4)
        val safeMax = maxSlides.coerceIn(safeMin, 4)

        val srcRatio = safeW.toFloat() / safeH.toFloat()
        val panoCrop = if (srcRatio < 1.65f) {
            // Center-crop standard 4:3 / 3:2 / portrait frame into 65:24 XPan panoramic window
            val cropW = safeW
            val cropH = (cropW / XPAN_ASPECT).roundToInt().coerceIn(20, safeH)
            val x0 = (safeW - cropW) / 2
            val y0 = (safeH - cropH) / 2
            IntRectSpec(left = x0, top = y0, width = cropW, height = cropH)
        } else {
            IntRectSpec(left = 0, top = 0, width = safeW, height = safeH)
        }

        val panoRatio = panoCrop.width.toFloat() / panoCrop.height.toFloat().coerceAtLeast(1f)
        val slideCount = (panoRatio / SLIDE_PORTRAIT_ASPECT).roundToInt().coerceIn(safeMin, safeMax)

        // Exact 4:5 integer unit so slideWidth : slideHeight == 4 : 5 without rounding drift
        val unit = min(panoCrop.height / 5, panoCrop.width / (4 * slideCount)).coerceAtLeast(1)
        val slideW = unit * 4
        val slideH = unit * 5
        val totalSpanW = slideW * slideCount

        val startX = panoCrop.left + (panoCrop.width - totalSpanW) / 2
        val startY = panoCrop.top + (panoCrop.height - slideH) / 2

        val slides = List(slideCount) { idx ->
            IntRectSpec(
                left = startX + idx * slideW,
                top = startY,
                width = slideW,
                height = slideH
            )
        }

        // Summary slide: exact 4:5 portrait frame (>= 1080x1350 when source permits, or matching slide resolution)
        val summaryUnit = max(min(270, max(64, safeW / 4)), unit)
        val summaryW = summaryUnit * 4
        val summaryH = summaryUnit * 5

        val sidePad = (summaryW * 0.048f).roundToInt().coerceAtLeast(8)
        val availW = (summaryW - sidePad * 2).coerceAtLeast(16)
        val fittedH = (availW.toFloat() * panoCrop.height.toFloat() / panoCrop.width.toFloat())
            .roundToInt()
            .coerceIn(12, (summaryH * 0.78f).roundToInt().coerceAtLeast(16))
        val fittedW = min(availW, (fittedH.toFloat() * panoRatio).roundToInt().coerceAtLeast(16))
        val destLeft = (summaryW - fittedW) / 2
        val destTop = (summaryH - fittedH) / 2

        return CarouselGeometrySpec(
            panoCropRect = panoCrop,
            slideRectsInSource = slides,
            slideWidth = slideW,
            slideHeight = slideH,
            summaryWidth = summaryW,
            summaryHeight = summaryH,
            summaryPanoDestRect = IntRectSpec(destLeft, destTop, fittedW, fittedH),
            summaryBackgroundArgb = OBSIDIAN_MATTE_ARGB
        )
    }

    /**
     * Slices [gradedPanorama] into seamless `4:5` carousel slides + 1 Obsidian Matte `#0B0C0E` `4:5` summary slide,
     * writing each slide sequentially to `Pictures/G-ColorLab` at JPEG 100% and recycling each slice immediately.
     */
    fun exportCarouselToGallery(
        context: Context,
        gradedPanorama: Bitmap,
        targetProfileName: String,
        exifInfo: ExifInspectionResult?,
        preferWideGamutP3: Boolean,
        jpegQuality: Int = com.example.model.ExportJpegQuality.IDEAL_92.quality
    ): List<Uri> {
        val geom = computeCarouselGeometry(gradedPanorama.width, gradedPanorama.height)
        val savedUris = ArrayList<Uri>(geom.totalOutputSlideCount)
        val isInternal = exifInfo?.isInternalLockedPipeline == true

        // 1. Export each contiguous 4:5 seamless panoramic slice
        geom.slideRectsInSource.forEachIndexed { idx, rect ->
            val sliceBmp = Bitmap.createBitmap(
                gradedPanorama,
                rect.left,
                rect.top,
                rect.width,
                rect.height
            )
            try {
                UltraHdrGainmapHelper.preserveGainmapOnCrop(
                    source = gradedPanorama,
                    cropped = sliceBmp,
                    cropLeft = rect.left,
                    cropTop = rect.top,
                    cropWidth = rect.width,
                    cropHeight = rect.height
                )
                val slideExif = exifInfo?.copy(
                    imageWidthPx = sliceBmp.width,
                    imageHeightPx = sliceBmp.height
                )
                val uri = ExifAndVaultManager.saveMasterJpegToGallery(
                    context = context,
                    bitmap = sliceBmp,
                    targetProfileName = "${targetProfileName}_XPan_${idx + 1}of${geom.slideCount}",
                    exifInfo = slideExif,
                    isInternalCapture = isInternal,
                    preferWideGamutP3 = preferWideGamutP3,
                    jpegQuality = jpegQuality
                )
                if (uri != null) {
                    savedUris.add(uri)
                }
            } finally {
                if (sliceBmp !== gradedPanorama && !sliceBmp.isRecycled) {
                    sliceBmp.recycle()
                }
            }
        }

        // 2. Render & export final Obsidian Matte (#0B0C0E) 4:5 full-panorama summary slide
        val summaryBmp = SixStageOpticalEngine.createCompatibleOutputBitmap(
            width = geom.summaryWidth,
            height = geom.summaryHeight,
            preferDisplayP3 = preferWideGamutP3
        )
        try {
            val canvas = Canvas(summaryBmp)
            canvas.drawColor(OBSIDIAN_MATTE_ARGB)

            val srcRect = Rect(
                geom.panoCropRect.left,
                geom.panoCropRect.top,
                geom.panoCropRect.right,
                geom.panoCropRect.bottom
            )
            val dstRect = Rect(
                geom.summaryPanoDestRect.left,
                geom.summaryPanoDestRect.top,
                geom.summaryPanoDestRect.right,
                geom.summaryPanoDestRect.bottom
            )
            val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(gradedPanorama, srcRect, dstRect, bitmapPaint)

            // Subtle hairline border + quiet darkroom metadata caption on Obsidian Matte frame
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x2EFFFFFF
                style = Paint.Style.STROKE
                strokeWidth = max(1.5f, geom.summaryWidth * 0.0014f)
            }
            canvas.drawRect(
                dstRect.left.toFloat(),
                dstRect.top.toFloat(),
                dstRect.right.toFloat(),
                dstRect.bottom.toFloat(),
                borderPaint
            )

            val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x99E6E1DC.toInt()
                textSize = (geom.summaryWidth * 0.021f).coerceAtLeast(14f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
                textAlign = Paint.Align.CENTER
                letterSpacing = 0.12f
            }
            val captionY = (dstRect.bottom + (geom.summaryHeight - dstRect.bottom) * 0.42f)
                .coerceAtMost(geom.summaryHeight - captionPaint.textSize)
            val caption = String.format(
                Locale.US,
                "%s  •  65:24 XPAN MASTER",
                targetProfileName.uppercase(Locale.US)
            )
            canvas.drawText(caption, geom.summaryWidth * 0.5f, captionY, captionPaint)

            val summaryExif = exifInfo?.copy(
                imageWidthPx = summaryBmp.width,
                imageHeightPx = summaryBmp.height
            )
            val summaryUri = ExifAndVaultManager.saveMasterJpegToGallery(
                context = context,
                bitmap = summaryBmp,
                targetProfileName = "${targetProfileName}_XPan_FullFrame",
                exifInfo = summaryExif,
                isInternalCapture = isInternal,
                preferWideGamutP3 = preferWideGamutP3,
                jpegQuality = jpegQuality
            )
            if (summaryUri != null) {
                savedUris.add(summaryUri)
            }
        } finally {
            if (!summaryBmp.isRecycled) {
                summaryBmp.recycle()
            }
        }

        return savedUris
    }
}
