package com.example.engine

import com.example.data.TargetCameraDnaEntity
import com.example.model.CameraBrandSystem

/**
 * Pure 4x5 Android ColorMatrix generator for real-time 60fps GPU hardware-layer viewfinder preview
 * in [com.example.ui.screens.LockedIspCameraScreen].
 * - Monochrome profiles (Ilford HP5 Plus 400, Leica M11 Monochrom): True panchromatic B&W response
 *   (lifting warm skin tones via 0.34 R + 0.54 G + 0.12 B while deepening cobalt skies, zero chroma cast).
 * - Color profiles: Distinct brand-calibrated live contrast, warmth, and saturation matrices.
 */
object OpticalViewfinderColorMatrix {

    fun forTargetProfile(target: TargetCameraDnaEntity?): FloatArray {
        if (target == null) return identityMatrix()

        if (target.isMonochrome) {
            // Panchromatic silver-halide / Monochrom sensor luminance weights with crisp S-contrast
            val contrast = 1.12f
            val translate = (-0.5f * contrast + 0.5f) * 255f
            val rW = 0.34f * contrast
            val gW = 0.54f * contrast
            val bW = 0.12f * contrast
            return floatArrayOf(
                rW, gW, bW, 0f, translate,
                rW, gW, bW, 0f, translate,
                rW, gW, bW, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        }

        val idLower = target.id.lowercase()
        val brand = CameraBrandSystem.fromVaultOrFallback(target.brandSystem)

        return when {
            idLower.contains("classic_neg") -> {
                // Fujifilm Superia Classic Neg: crisp contrast, warm amber highs, cool cyan-green shadows
                composeTonalMatrix(sat = 0.94f, contrast = 1.08f, rScale = 1.04f, gScale = 0.99f, bScale = 0.97f, rOff = 2f, gOff = 1f, bOff = 4f)
            }
            idLower.contains("portra") -> {
                // Kodak Portra 400: soft highlight roll-off, golden warmth, natural skin saturation
                composeTonalMatrix(sat = 0.96f, contrast = 0.98f, rScale = 1.03f, gScale = 1.01f, bScale = 0.96f, rOff = 4f, gOff = 2f, bOff = -2f)
            }
            idLower.contains("gold") -> {
                // Kodak Gold 200: nostalgic warm golden-amber negative
                composeTonalMatrix(sat = 1.05f, contrast = 1.04f, rScale = 1.06f, gScale = 1.02f, bScale = 0.92f, rOff = 5f, gOff = 2f, bOff = -5f)
            }
            brand == CameraBrandSystem.RICOH_GR -> {
                // Ricoh GR Positive Film: deep shadows, punchy street saturation
                composeTonalMatrix(sat = 1.08f, contrast = 1.09f, rScale = 1.03f, gScale = 0.99f, bScale = 0.98f, rOff = -3f, gOff = -3f, bOff = -1f)
            }
            brand == CameraBrandSystem.LEICA -> {
                // Leica M Rangefinder: 3D micro-contrast toe with controlled natural chroma
                composeTonalMatrix(sat = 0.97f, contrast = 1.06f, rScale = 1.02f, gScale = 1.00f, bScale = 0.99f, rOff = -2f, gOff = -2f, bOff = -1f)
            }
            brand == CameraBrandSystem.HASSELBLAD -> {
                // Hasselblad HNCS: ultra-clean neutral medium-format tonal fidelity
                composeTonalMatrix(sat = 0.99f, contrast = 1.02f, rScale = 1.01f, gScale = 1.00f, bScale = 1.00f, rOff = 0f, gOff = 0f, bOff = 0f)
            }
            else -> {
                composeTonalMatrix(sat = 1.02f, contrast = 1.03f, rScale = 1.01f, gScale = 1.00f, bScale = 0.99f, rOff = 0f, gOff = 0f, bOff = 0f)
            }
        }
    }

    fun identityMatrix(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )

    private fun composeTonalMatrix(
        sat: Float,
        contrast: Float,
        rScale: Float,
        gScale: Float,
        bScale: Float,
        rOff: Float,
        gOff: Float,
        bOff: Float
    ): FloatArray {
        val invSat = 1f - sat
        val rLum = 0.2126f * invSat
        val gLum = 0.7152f * invSat
        val bLum = 0.0722f * invSat

        val cOff = (-0.5f * contrast + 0.5f) * 255f
        val rs = contrast * rScale
        val gs = contrast * gScale
        val bs = contrast * bScale

        return floatArrayOf(
            (rLum + sat) * rs, gLum * rs, bLum * rs, 0f, cOff + rOff,
            rLum * gs, (gLum + sat) * gs, bLum * gs, 0f, cOff + gOff,
            rLum * bs, gLum * bs, (bLum + sat) * bs, 0f, cOff + bOff,
            0f, 0f, 0f, 1f, 0f
        )
    }
}
