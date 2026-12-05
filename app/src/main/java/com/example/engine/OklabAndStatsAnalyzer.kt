package com.example.engine

import android.graphics.Bitmap
import com.example.model.ImageOpticalStats
import com.example.model.LEGACY_BAND_COUNT
import com.example.model.SPECTRAL_BAND_COUNT
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

object OklabAndStatsAnalyzer {

    private const val RAD_TO_DEG = (180.0 / PI).toFloat()
    private const val DEG_TO_RAD = (PI / 180.0).toFloat()

    const val DEFAULT_SKIN_HUE_DEG = 52f
    const val ANCHOR_SKIN_L = 0.64f
    const val ANCHOR_SKIN_CHROMA = 0.082f

    // Precomputed 8-bit sRGB -> Linear Float LUT for fast conversion
    val SRGB_TO_LINEAR = FloatArray(256) { i ->
        val c = i / 255f
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    fun linearToSrgb8(linear: Float): Int {
        val clamped = linear.coerceIn(0f, 1f)
        val srgb = if (clamped <= 0.0031308f) {
            clamped * 12.92f
        } else {
            1.055f * clamped.pow(1f / 2.4f) - 0.055f
        }
        return (srgb * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    /**
     * Converts Linear sRGB [0..1] to Björn Ottosson perceptual Oklab (L, a, b).
     * Writes into out[0]=L, out[1]=a, out[2]=b.
     */
    fun linearRgbToOklab(r: Float, g: Float, b: Float, out: FloatArray) {
        val l = 0.41222147f * r + 0.53633255f * g + 0.051445995f * b
        val m = 0.2119035f * r + 0.6806995f * g + 0.10739696f * b
        val s = 0.08830246f * r + 0.28171885f * g + 0.6299787f * b

        val lCbrt = cbrt(l.coerceAtLeast(0f))
        val mCbrt = cbrt(m.coerceAtLeast(0f))
        val sCbrt = cbrt(s.coerceAtLeast(0f))

        out[0] = 0.21045426f * lCbrt + 0.7936178f * mCbrt - 0.004072047f * sCbrt
        out[1] = 1.9779985f * lCbrt - 2.4285922f * mCbrt + 0.4505937f * sCbrt
        out[2] = 0.025904037f * lCbrt + 0.78277177f * mCbrt - 0.80867577f * sCbrt
    }

    /**
     * Converts Oklab (L, a, b) back to Linear sRGB into out[0]=r, out[1]=g, out[2]=b.
     */
    fun oklabToLinearRgb(okL: Float, okA: Float, okB: Float, out: FloatArray) {
        val lCbrt = okL + 0.39633778f * okA + 0.21580376f * okB
        val mCbrt = okL - 0.105561346f * okA - 0.06385417f * okB
        val sCbrt = okL - 0.08948418f * okA - 1.2914855f * okB

        val l = lCbrt * lCbrt * lCbrt
        val m = mCbrt * mCbrt * mCbrt
        val s = sCbrt * sCbrt * sCbrt

        out[0] = +4.0767417f * l - 3.3077116f * m + 0.23096994f * s
        out[1] = -1.268438f * l + 2.6097574f * m - 0.34131938f * s
        out[2] = -0.0041960863f * l - 0.7034186f * m + 1.7076147f * s
    }

    fun hueDegrees(a: Float, b: Float): Float {
        var deg = atan2(b, a) * RAD_TO_DEG
        if (deg < 0f) deg += 360f
        return deg
    }

    fun degToRad(deg: Float): Float = deg * DEG_TO_RAD

    fun circularAbsDiffDeg(degA: Float, degB: Float): Float {
        var d = abs((degA % 360f + 360f) % 360f - (degB % 360f + 360f) % 360f)
        if (d > 180f) d = 360f - d
        return d
    }

    /**
     * 12-band cosine spectral centers every 30° in Oklch hue space:
     * [0]=0° Crimson, [1]=30° Leica Vermilion, [2]=60° Skin Corridor, [3]=90° Yellow-Amber,
     * [4]=120° Warm Foliage, [5]=150° Emerald Green, [6]=180° Seafoam Teal, [7]=210° Sky Cyan,
     * [8]=240° Cobalt Slate, [9]=270° Ultramarine, [10]=300° Violet, [11]=330° Rose-Magenta.
     * Raised-cosine 30° basis forms an exact mathematical Partition of Unity (sum == 1.0 everywhere).
     */
    val BAND_12_CENTERS_DEG = FloatArray(SPECTRAL_BAND_COUNT) { it * 30f }
    val LEGACY_BAND_6_CENTERS_DEG = floatArrayOf(25f, 85f, 142f, 198f, 258f, 322f)

    fun computeBandWeights12(hueDeg: Float, outWeights: FloatArray) {
        val normHue = ((hueDeg % 360f) + 360f) % 360f
        var total = 0f
        for (i in 0 until SPECTRAL_BAND_COUNT) {
            var diff = abs(normHue - BAND_12_CENTERS_DEG[i])
            if (diff > 180f) diff = 360f - diff
            val w = if (diff < 30f) {
                0.5f * (1f + cos(diff / 30f * PI.toFloat()))
            } else {
                0f
            }
            outWeights[i] = w
            total += w
        }
        if (total > 1e-5f) {
            val inv = 1f / total
            for (i in 0 until SPECTRAL_BAND_COUNT) outWeights[i] *= inv
        }
    }

    /**
     * Evaluates spectral cosine weights into [outWeights] (12-band primary, 6-band legacy compatible).
     */
    fun computeBandWeights(hueDeg: Float, outWeights: FloatArray) {
        if (outWeights.size >= SPECTRAL_BAND_COUNT) {
            computeBandWeights12(hueDeg, outWeights)
            return
        }
        val normHue = ((hueDeg % 360f) + 360f) % 360f
        var total = 0f
        val count = min(outWeights.size, LEGACY_BAND_COUNT)
        for (i in 0 until count) {
            var diff = abs(normHue - LEGACY_BAND_6_CENTERS_DEG[i])
            if (diff > 180f) diff = 360f - diff
            val w = if (diff < 68f) {
                0.5f * (1f + cos(diff / 68f * PI.toFloat()))
            } else {
                0f
            }
            outWeights[i] = w
            total += w
        }
        if (total > 1e-5f) {
            val inv = 1f / total
            for (i in 0 until count) outWeights[i] *= inv
        }
    }

    fun resolveSkinHueCenter(storedCenterDeg: Float): Float {
        return if (storedCenterDeg in 36f..68f) storedCenterDeg else DEFAULT_SKIN_HUE_DEG
    }

    /**
     * Stage 5 — 3D Oklab Skin Ellipsoid Gate:
     * Simultaneously bounds natural skin lightness L in [0.26..0.88], organic chroma C in [0.022..0.145],
     * and hue corridor Δh <= 22° around ~52° in Oklch, with smoothstep falloff.
     * Cleanly locks fair, medium, and deep human skin while rejecting brick, dark/stained wood, and neon orange.
     */
    fun computeSkinEllipsoidWeight(
        okL: Float,
        chroma: Float,
        hueDeg: Float,
        skinHueCenterDeg: Float = DEFAULT_SKIN_HUE_DEG
    ): Float {
        if (okL !in 0.26f..0.88f || chroma !in 0.022f..0.145f) return 0f
        val centerHue = resolveSkinHueCenter(skinHueCenterDeg)
        val dh = circularAbsDiffDeg(hueDeg, centerHue)
        if (dh > 22f) return 0f

        val nL = (okL - 0.57f) / 0.31f
        val nC = (chroma - 0.0835f) / 0.0615f
        val nH = dh / 22f

        val ellipsoidDistSq = nL * nL * 0.55f + nC * nC * 0.90f + nH * nH
        if (ellipsoidDistSq >= 1.0f) return 0f

        val dist = sqrt(ellipsoidDistSq)
        val t = ((1.0f - dist) / 0.65f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Stage 2 — Halo-Selective De-Sharpening:
     * Suppresses artificial 1-2px USM overshoot/undershoot ringing outside the 4px local [minNeighbor4, maxNeighbor4]
     * envelope while preserving low-amplitude genuine micro-texture (eyelashes, pores, fabric threads).
     */
    fun applyHaloSelectiveDeSharpen(
        origY: Float,
        fineBlurY: Float,
        minNeighbor4: Float,
        maxNeighbor4: Float,
        hfAttenuation: Float,
        haloOvershootSeverity: Float
    ): Float {
        val fineDetail = origY - fineBlurY
        val lo = min(minNeighbor4, maxNeighbor4)
        val hi = max(minNeighbor4, maxNeighbor4)
        val clampedY = origY.coerceIn(lo, hi)

        // Exact ringing spike/trench exceeding local neighborhood extrema
        val overshootRing = origY - clampedY
        val inBoundsMicroDetail = fineDetail - overshootRing

        val ringSuppression = (hfAttenuation * (0.65f + 0.35f * haloOvershootSeverity.coerceIn(0f, 1f)))
            .coerceIn(0f, 0.96f)
        val edgeContrastSpan = (hi - lo).coerceAtLeast(0f)
        val steepRampGate = ((edgeContrastSpan - 0.10f) / 0.28f).coerceIn(0f, 1f)
        val microAttenuation = (hfAttenuation * 0.26f * steepRampGate).coerceIn(0f, 0.45f)

        val cleanDetail = overshootRing * (1f - ringSuppression) + inBoundsMicroDetail * (1f - microAttenuation)
        return (fineBlurY + cleanDetail).coerceAtLeast(0f)
    }

    /**
     * Comprehensive universal optical & self-calibrating ISP analyzer (zero OEM hardcoding).
     * Extracts 12-band chroma/hue signatures, 3D Oklab skin bias, halo overshoot ratio, and micro-variance deficit.
     */
    fun analyzeBitmap(bitmap: Bitmap): ImageOpticalStats {
        val maxSide = 320
        val scale = min(1f, maxSide.toFloat() / max(bitmap.width, bitmap.height).toFloat())
        val w = max(16, (bitmap.width * scale).toInt())
        val h = max(16, (bitmap.height * scale).toInt())
        val work = if (w != bitmap.width || h != bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, w, h, true)
        } else {
            bitmap
        }

        val pixels = IntArray(w * h)
        work.getPixels(pixels, 0, w, 0, 0, w, h)
        if (work !== bitmap) work.recycle()

        val n = pixels.size
        val lumGrid = FloatArray(n)
        val histR = IntArray(64)
        val histG = IntArray(64)
        val histB = IntArray(64)
        val lumHist = IntArray(256)

        var sumL = 0.0
        var sumA = 0.0
        var sumB = 0.0
        var sumL2 = 0.0
        var sumA2 = 0.0
        var sumB2 = 0.0

        val bandSatSum = DoubleArray(SPECTRAL_BAND_COUNT)
        val bandHueDeltaSum = DoubleArray(SPECTRAL_BAND_COUNT)
        val bandCount = DoubleArray(SPECTRAL_BAND_COUNT)

        var skinSinSum = 0.0
        var skinCosSum = 0.0
        var skinLSum = 0.0
        var skinChromaSum = 0.0
        var skinWeightSum = 0.0

        val oklabBuf = FloatArray(3)
        val bandW = FloatArray(SPECTRAL_BAND_COUNT)

        for (i in 0 until n) {
            val px = pixels[i]
            val r8 = (px shr 16) and 0xFF
            val g8 = (px shr 8) and 0xFF
            val b8 = px and 0xFF

            histR[r8 shr 2]++
            histG[g8 shr 2]++
            histB[b8 shr 2]++

            val rl = SRGB_TO_LINEAR[r8]
            val gl = SRGB_TO_LINEAR[g8]
            val bl = SRGB_TO_LINEAR[b8]
            linearRgbToOklab(rl, gl, bl, oklabBuf)

            val okL = oklabBuf[0]
            val okA = oklabBuf[1]
            val okB = oklabBuf[2]
            lumGrid[i] = okL

            val lBin = (okL * 255f).toInt().coerceIn(0, 255)
            lumHist[lBin]++

            sumL += okL
            sumA += okA
            sumB += okB
            sumL2 += okL * okL
            sumA2 += okA * okA
            sumB2 += okB * okB

            val chroma = sqrt(okA * okA + okB * okB)
            if (chroma > 0.014f) {
                val hDeg = hueDegrees(okA, okB)
                computeBandWeights12(hDeg, bandW)
                for (bIdx in 0 until SPECTRAL_BAND_COUNT) {
                    val bw = bandW[bIdx]
                    if (bw > 0.04f) {
                        bandSatSum[bIdx] += chroma * bw
                        var signedDiff = hDeg - BAND_12_CENTERS_DEG[bIdx]
                        if (signedDiff > 180f) signedDiff -= 360f
                        if (signedDiff < -180f) signedDiff += 360f
                        bandHueDeltaSum[bIdx] += signedDiff * bw
                        bandCount[bIdx] += bw.toDouble()
                    }
                }

                val skinW = computeSkinEllipsoidWeight(okL, chroma, hDeg, DEFAULT_SKIN_HUE_DEG)
                if (skinW > 0.15f) {
                    val rad = degToRad(hDeg).toDouble()
                    val wD = skinW.toDouble()
                    skinSinSum += sin(rad) * wD
                    skinCosSum += cos(rad) * wD
                    skinLSum += okL * wD
                    skinChromaSum += chroma * wD
                    skinWeightSum += wD
                }
            }
        }

        val meanL = (sumL / n).toFloat()
        val meanA = (sumA / n).toFloat()
        val meanB = (sumB / n).toFloat()
        val stdL = sqrt(max(1e-6, sumL2 / n - meanL * meanL)).toFloat()
        val stdA = sqrt(max(1e-6, sumA2 / n - meanA * meanA)).toFloat()
        val stdB = sqrt(max(1e-6, sumB2 / n - meanB * meanB)).toFloat()

        fun quantileAt(frac: Float): Float {
            val target = (n * frac).toInt()
            var acc = 0
            for (bin in 0..255) {
                acc += lumHist[bin]
                if (acc >= target) return bin / 255f
            }
            return 1f
        }

        // Universal ISP Physics Analysis:
        // 1. 1px Laplacian vs 6px Mid-Frequency contrast
        // 2. Halo Overshoot Index (1-2px overshoot outside 4px local [min, max] ring)
        // 3. Micro-Variance Deficit (waxy denoising in flat shadow/midtone gradients)
        var hfSum = 0.0
        var mfSum = 0.0
        var shadowVarSum = 0.0
        var shadowCount = 1
        var interiorCount = 1

        var edgeOvershootSum = 0.0
        var edgeSpanSum = 1e-4
        var flatMicroDiffSum = 0.0
        var flatRegionCount = 0

        val step = 6.coerceAtMost(min(w, h) / 4).coerceAtLeast(4)
        val r4 = 4.coerceAtMost(step)

        for (y in step until (h - step)) {
            val row = y * w
            for (x in step until (w - step)) {
                val c = lumGrid[row + x]
                val nL = lumGrid[row + x - 1]
                val nR = lumGrid[row + x + 1]
                val nU = lumGrid[row - w + x]
                val nD = lumGrid[row + w + x]
                val lap = abs(4f * c - nL - nR - nU - nD)

                val midDiff = (abs(c - lumGrid[row + x - step]) + abs(c - lumGrid[row + x + step]) +
                    abs(c - lumGrid[(y - step) * w + x]) + abs(c - lumGrid[(y + step) * w + x])) * 0.25f

                hfSum += lap
                mfSum += midDiff
                interiorCount++

                if (c in 0.06f..0.34f) {
                    shadowVarSum += lap
                    shadowCount++
                }

                // 8-point radius-4 outer envelope for Halo Overshoot & Flat Micro-Variance detection
                val p0 = lumGrid[row + x - r4]
                val p1 = lumGrid[row + x + r4]
                val p2 = lumGrid[(y - r4) * w + x]
                val p3 = lumGrid[(y + r4) * w + x]
                val p4 = lumGrid[(y - r4) * w + x - r4]
                val p5 = lumGrid[(y - r4) * w + x + r4]
                val p6 = lumGrid[(y + r4) * w + x - r4]
                val p7 = lumGrid[(y + r4) * w + x + r4]

                val min4 = min(min(min(p0, p1), min(p2, p3)), min(min(p4, p5), min(p6, p7)))
                val max4 = max(max(max(p0, p1), max(p2, p3)), max(max(p4, p5), max(p6, p7)))
                val span4 = max4 - min4

                if (span4 > 0.065f) {
                    val over = max(0f, c - max4) + max(0f, min4 - c)
                    edgeOvershootSum += over
                    edgeSpanSum += span4
                } else if (span4 < 0.042f && c in 0.10f..0.68f) {
                    val micro1px = (abs(c - nL) + abs(c - nR) + abs(c - nU) + abs(c - nD)) * 0.25f
                    flatMicroDiffSum += micro1px
                    flatRegionCount++
                }
            }
        }

        val meanHf = (hfSum / interiorCount).toFloat()
        val meanMf = (mfSum / interiorCount).toFloat()
        val hfSharpnessIdx = ((meanHf / (meanMf + 0.015f)) * 0.42f).coerceIn(0.05f, 0.95f)
        val mfPopIdx = (meanMf * 6.5f).coerceIn(0.15f, 0.95f)
        val meanShadowLap = (shadowVarSum / shadowCount).toFloat()
        val shadowSmoothness = (1f - (meanShadowLap * 24f).coerceIn(0f, 0.95f)).coerceIn(0.05f, 0.95f)

        val haloOvershootIdx = ((edgeOvershootSum / edgeSpanSum).toFloat() * 3.8f).coerceIn(0.04f, 0.96f)
        val microVarDeficit = if (flatRegionCount > 24) {
            val meanFlatMicro = (flatMicroDiffSum / flatRegionCount).toFloat()
            ((0.0085f - meanFlatMicro) / 0.0085f).coerceIn(0.04f, 0.94f)
        } else {
            shadowSmoothness * 0.65f
        }

        val hasSkinSample = skinWeightSum > 14.0
        val skinHue = if (hasSkinSample) {
            var d = (atan2(skinSinSum, skinCosSum) * RAD_TO_DEG).toFloat()
            if (d < 0f) d += 360f
            d.coerceIn(38f, 64f)
        } else {
            DEFAULT_SKIN_HUE_DEG
        }
        val skinChroma = if (hasSkinSample) {
            (skinChromaSum / skinWeightSum).toFloat().coerceIn(0.03f, 0.14f)
        } else {
            ANCHOR_SKIN_CHROMA
        }
        val skinMeanL = if (hasSkinSample) {
            (skinLSum / skinWeightSum).toFloat()
        } else {
            ANCHOR_SKIN_L
        }

        // Detect artificial ISP skin whitening/brightening & chroma skew softly bounded
        val skinDeltaL = if (hasSkinSample) {
            ((skinMeanL - ANCHOR_SKIN_L) * 0.45f).coerceIn(-0.09f, 0.09f)
        } else {
            0f
        }
        val skinDeltaChroma = if (hasSkinSample) {
            ((skinChroma - ANCHOR_SKIN_CHROMA) * 0.50f).coerceIn(-0.035f, 0.035f)
        } else {
            0f
        }

        val bandSatMean = FloatArray(SPECTRAL_BAND_COUNT) { b ->
            if (bandCount[b] > 5.0) (bandSatSum[b] / bandCount[b]).toFloat() else 0.10f
        }
        val bandHueBias = FloatArray(SPECTRAL_BAND_COUNT) { b ->
            if (bandCount[b] > 5.0) (bandHueDeltaSum[b] / bandCount[b]).toFloat() else 0f
        }

        return ImageOpticalStats(
            oklabMeanL = meanL,
            oklabStdL = stdL,
            oklabMeanA = meanA,
            oklabStdA = stdA,
            oklabMeanB = meanB,
            oklabStdB = stdB,
            quantileP05 = quantileAt(0.05f),
            quantileP25 = quantileAt(0.25f),
            quantileP50 = quantileAt(0.50f),
            quantileP75 = quantileAt(0.75f),
            quantileP95 = quantileAt(0.95f),
            hfSharpnessIndex = hfSharpnessIdx,
            mfPopIndex = mfPopIdx,
            shadowSmoothness = shadowSmoothness,
            haloOvershootIndex = haloOvershootIdx,
            microVarianceDeficit = microVarDeficit,
            skinHueDeg = skinHue,
            skinChroma = skinChroma,
            skinBiasDeltaL = skinDeltaL,
            skinBiasDeltaChroma = skinDeltaChroma,
            bandSaturationMean = bandSatMean,
            bandHueBiasDeg = bandHueBias,
            histR = histR,
            histG = histG,
            histB = histB
        )
    }

    fun computeFastRgbHistogram(bitmap: Bitmap): Triple<IntArray, IntArray, IntArray> {
        val rH = IntArray(64)
        val gH = IntArray(64)
        val bH = IntArray(64)
        val w = bitmap.width
        val h = bitmap.height
        val stride = max(1, (w * h) / 16000)
        val rowBuf = IntArray(w)
        var y = 0
        while (y < h) {
            bitmap.getPixels(rowBuf, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val px = rowBuf[x]
                rH[((px shr 16) and 0xFF) shr 2]++
                gH[((px shr 8) and 0xFF) shr 2]++
                bH[(px and 0xFF) shr 2]++
                x += stride
            }
            y += max(1, stride / 2)
        }
        return Triple(rH, gH, bH)
    }
}
