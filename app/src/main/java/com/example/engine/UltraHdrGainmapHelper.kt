package com.example.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Gainmap
import android.graphics.Matrix
import android.os.Build
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Isolated API 34+ Ultra HDR Gainmap inspector & specular halation energy extractor,
 * paired with a local-contrast gated SDR fallback for API 24-33 or standard 8-bit JPEGs.
 */
@Keep
object UltraHdrGainmapHelper {

    fun hasUltraHdrGainmap(bitmap: Bitmap): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Api34Impl.hasGainmap(bitmap)
        } else {
            false
        }
    }

    /**
     * Preserves Ultra HDR Gainmap across orientation/scaling transforms on Android 14+ (API 34+).
     */
    fun preserveGainmapOnTransform(source: Bitmap, transformed: Bitmap, matrix: Matrix) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && source !== transformed) {
            Api34Impl.copyTransformedGainmap(source, transformed, matrix)
        }
    }

    /**
     * Pure JVM-testable normalized crop mapper that maps a crop rectangle `(cropLeft, cropTop, cropWidth, cropHeight)`
     * inside `(srcWidth x srcHeight)` proportionally onto a `(gainmapWidth x gainmapHeight)` Ultra HDR `Gainmap` plane
     * so HDR highlight boost aligns pixel-accurately with `3:2`, `65:24`, `4:3`, and `4:5` carousel crops.
     */
    fun computeNormalizedGainmapCropRect(
        srcWidth: Int,
        srcHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        gainmapWidth: Int,
        gainmapHeight: Int
    ): PanoramaCarouselExporter.IntRectSpec {
        val safeSrcW = srcWidth.coerceAtLeast(1)
        val safeSrcH = srcHeight.coerceAtLeast(1)
        val safeGmW = gainmapWidth.coerceAtLeast(1)
        val safeGmH = gainmapHeight.coerceAtLeast(1)

        val clampedLeft = cropLeft.coerceIn(0, safeSrcW - 1)
        val clampedTop = cropTop.coerceIn(0, safeSrcH - 1)
        val clampedW = cropWidth.coerceIn(1, safeSrcW - clampedLeft)
        val clampedH = cropHeight.coerceIn(1, safeSrcH - clampedTop)

        val normLeft = clampedLeft.toFloat() / safeSrcW.toFloat()
        val normTop = clampedTop.toFloat() / safeSrcH.toFloat()
        val normRight = (clampedLeft + clampedW).toFloat() / safeSrcW.toFloat()
        val normBottom = (clampedTop + clampedH).toFloat() / safeSrcH.toFloat()

        val gmLeft = (normLeft * safeGmW).roundToInt().coerceIn(0, safeGmW - 1)
        val gmTop = (normTop * safeGmH).roundToInt().coerceIn(0, safeGmH - 1)
        val gmRight = (normRight * safeGmW).roundToInt().coerceIn(gmLeft + 1, safeGmW)
        val gmBottom = (normBottom * safeGmH).roundToInt().coerceIn(gmTop + 1, safeGmH)

        return PanoramaCarouselExporter.IntRectSpec(
            left = gmLeft,
            top = gmTop,
            width = gmRight - gmLeft,
            height = gmBottom - gmTop
        )
    }

    /**
     * Crops `gainmapContents` proportionally to the normalized crop rectangle on Android 14+ (API 34+)
     * so Ultra HDR highlight energy never shifts or stretches when cropping to `3:2`, `65:24`, or `4:5` carousel slides.
     */
    fun preserveGainmapOnCrop(
        source: Bitmap,
        cropped: Bitmap,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && source !== cropped) {
            Api34Impl.copyCroppedGainmap(source, cropped, cropLeft, cropTop, cropWidth, cropHeight)
        }
    }

    /**
     * Extracts specular halation emission mask for a tile region [padX0..padX0+tileW, padY0..padY0+tileH]
     * from a full image of size (fullW x fullH) when an Ultra HDR Gainmap is attached on API 34+.
     * Returns true if Gainmap energy was extracted into [outMask], or false when SDR fallback should run.
     */
    fun extractTileGainmapHalationMask(
        fullBitmap: Bitmap,
        baseLumTile: FloatArray,
        padX0: Int,
        padY0: Int,
        tileW: Int,
        tileH: Int,
        outMask: FloatArray
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return Api34Impl.extractTileHalation(fullBitmap, baseLumTile, padX0, padY0, tileW, tileH, outMask)
    }

    /**
     * Pure mathematical SDR Local-Contrast Specular Gate (API 24-36 universal fallback):
     * Requires linear luminance > 0.85 AND positive local contrast above surrounding medium blur + 0.10,
     * preventing non-emissive white shirts, paper, or overcast clouds from bleeding red halation.
     */
    fun computeSdrLocalContrastHalation(linearLum: Float, localMedBlurLum: Float): Float {
        if (linearLum <= 0.85f) return 0f
        val localContrastExcess = max(0f, linearLum - localMedBlurLum - 0.10f)
        if (localContrastExcess <= 0f) return 0f
        val lumFactor = ((linearLum - 0.85f) / 0.15f).coerceIn(0f, 1.25f).pow(1.35f)
        val contrastGate = (localContrastExcess / 0.22f).coerceIn(0f, 1.5f)
        return (lumFactor * contrastGate).coerceIn(0f, 1.6f)
    }

    @Keep
    private object Api34Impl {
        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        fun hasGainmap(bitmap: Bitmap): Boolean {
            return try {
                bitmap.hasGainmap() && bitmap.gainmap != null
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        private fun cloneGainmapWithContents(srcGm: Gainmap, contents: Bitmap): Gainmap {
            return Gainmap(contents).apply {
                val rMin = srcGm.ratioMin
                val rMax = srcGm.ratioMax
                val gam = srcGm.gamma
                val eSdr = srcGm.epsilonSdr
                val eHdr = srcGm.epsilonHdr
                setRatioMin(rMin[0], rMin[1], rMin[2])
                setRatioMax(rMax[0], rMax[1], rMax[2])
                setGamma(gam[0], gam[1], gam[2])
                setEpsilonSdr(eSdr[0], eSdr[1], eSdr[2])
                setEpsilonHdr(eHdr[0], eHdr[1], eHdr[2])
                displayRatioForFullHdr = srcGm.displayRatioForFullHdr
                minDisplayRatioForHdrTransition = srcGm.minDisplayRatioForHdrTransition
            }
        }

        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        fun copyTransformedGainmap(source: Bitmap, transformed: Bitmap, matrix: Matrix) {
            try {
                if (!source.hasGainmap()) return
                val srcGm = source.gainmap ?: return
                val gmBmp = srcGm.gainmapContents
                val newGmBmp = Bitmap.createBitmap(gmBmp, 0, 0, gmBmp.width, gmBmp.height, matrix, true)
                transformed.gainmap = cloneGainmapWithContents(srcGm, newGmBmp)
            } catch (_: Throwable) {
                // Non-fatal if custom bitmap config rejects gainmap attachment
            }
        }

        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        fun copyCroppedGainmap(
            source: Bitmap,
            cropped: Bitmap,
            cropLeft: Int,
            cropTop: Int,
            cropWidth: Int,
            cropHeight: Int
        ) {
            try {
                if (!source.hasGainmap()) return
                val srcGm = source.gainmap ?: return
                val gmBmp = srcGm.gainmapContents
                if (gmBmp.width <= 0 || gmBmp.height <= 0) return
                val gmRect = computeNormalizedGainmapCropRect(
                    srcWidth = source.width,
                    srcHeight = source.height,
                    cropLeft = cropLeft,
                    cropTop = cropTop,
                    cropWidth = cropWidth,
                    cropHeight = cropHeight,
                    gainmapWidth = gmBmp.width,
                    gainmapHeight = gmBmp.height
                )
                val croppedGmBmp = Bitmap.createBitmap(
                    gmBmp,
                    gmRect.left,
                    gmRect.top,
                    gmRect.width,
                    gmRect.height
                )
                cropped.gainmap = cloneGainmapWithContents(srcGm, croppedGmBmp)
            } catch (_: Throwable) {
                // Non-fatal fallback
            }
        }

        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        fun extractTileHalation(
            fullBitmap: Bitmap,
            baseLumTile: FloatArray,
            padX0: Int,
            padY0: Int,
            tileW: Int,
            tileH: Int,
            outMask: FloatArray
        ): Boolean {
            return try {
                if (!fullBitmap.hasGainmap()) return false
                val gm = fullBitmap.gainmap ?: return false
                val gmBmp = gm.gainmapContents
                val gmW = gmBmp.width
                val gmH = gmBmp.height
                if (gmW <= 0 || gmH <= 0) return false

                val fullW = fullBitmap.width.coerceAtLeast(1)
                val fullH = fullBitmap.height.coerceAtLeast(1)

                val ratioMin = gm.ratioMin
                val ratioMax = gm.ratioMax
                val gamma = gm.gamma
                val epsSdr = gm.epsilonSdr
                val epsHdr = gm.epsilonHdr

                val logMin = kotlin.math.ln(((ratioMin[0] + ratioMin[1] + ratioMin[2]) / 3f).coerceAtLeast(1f))
                val logMax = kotlin.math.ln(((ratioMax[0] + ratioMax[1] + ratioMax[2]) / 3f).coerceAtLeast(1.05f))
                val avgGamma = ((gamma[0] + gamma[1] + gamma[2]) / 3f).coerceIn(0.2f, 4.0f)
                val invGamma = 1f / avgGamma
                val avgEpsSdr = ((epsSdr[0] + epsSdr[1] + epsSdr[2]) / 3f).coerceAtLeast(0f)
                val avgEpsHdr = ((epsHdr[0] + epsHdr[1] + epsHdr[2]) / 3f).coerceAtLeast(0f)
                val maxHdrPeak = kotlin.math.exp(logMax).coerceAtLeast(1.4f)

                for (ty in 0 until tileH) {
                    val gy = (((padY0 + ty).coerceIn(0, fullH - 1).toLong() * gmH) / fullH)
                        .toInt().coerceIn(0, gmH - 1)
                    val rowOff = ty * tileW
                    for (tx in 0 until tileW) {
                        val gx = (((padX0 + tx).coerceIn(0, fullW - 1).toLong() * gmW) / fullW)
                            .toInt().coerceIn(0, gmW - 1)
                        val c = gmBmp.getPixel(gx, gy)
                        val rawNorm = if (gmBmp.config == Bitmap.Config.ALPHA_8) {
                            Color.alpha(c) / 255f
                        } else {
                            (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f
                        }
                        val recovery = rawNorm.coerceIn(0f, 1f).pow(invGamma)
                        val logBoost = logMin * (1f - recovery) + logMax * recovery
                        val gain = kotlin.math.exp(logBoost)
                        val sdrY = baseLumTile[rowOff + tx]
                        val hdrLum = (sdrY + avgEpsSdr) * gain - avgEpsHdr

                        outMask[rowOff + tx] = if (hdrLum > 1.05f) {
                            val normSpec = (hdrLum - 1.05f) / max(0.45f, min(3.5f, maxHdrPeak - 1.05f))
                            normSpec.coerceIn(0f, 1.8f).pow(1.25f)
                        } else {
                            0f
                        }
                    }
                }
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}
