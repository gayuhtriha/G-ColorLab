package com.example.engine

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class ComputeTier(
    val tileSizePx: Int,
    val tileOverlapPx: Int,
    val useFp16Buffer: Boolean,
    val maxExportEdgePx: Int,
    val previewMaxDimensionPx: Int,
    val badgeLabel: String
) {
    HIGH_FLAGSHIP(
        tileSizePx = 2048,
        tileOverlapPx = 64,
        useFp16Buffer = true,
        maxExportEdgePx = 8192,
        previewMaxDimensionPx = 1920,
        badgeLabel = "Flagship FP16 (50MP)"
    ),
    BALANCED_MID(
        tileSizePx = 1024,
        tileOverlapPx = 48,
        useFp16Buffer = true,
        maxExportEdgePx = 4800,
        previewMaxDimensionPx = 1440,
        badgeLabel = "Balanced FP16 (16MP)"
    ),
    COMPACT_LEGACY(
        tileSizePx = 1024,
        tileOverlapPx = 32,
        useFp16Buffer = false,
        maxExportEdgePx = 3264,
        previewMaxDimensionPx = 1080,
        badgeLabel = "Compact Dithered (8MP)"
    )
}

data class DeviceCapabilities(
    val sdkInt: Int,
    val availMemMb: Long,
    val totalMemMb: Long,
    val glMaxTextureSize: Int,
    val supportsGles30: Boolean,
    val supportsFp16ColorBuffer: Boolean,
    val supportsWideColorGamutP3: Boolean,
    val supportsUltraHdrGainmap: Boolean,
    val computeTier: ComputeTier
)

/**
 * Universal Runtime Capability Discovery (API 24-36) with zero OEM/model hardcoding.
 * Dynamically inspects available RAM, GPU GLES 3.0 / FP16 buffer extensions, GL_MAX_TEXTURE_SIZE,
 * Wide Color Gamut Display P3 support, and Android 14+ Ultra HDR Gainmap capability.
 */
object DeviceCapabilityResolver {

    const val REFERENCE_DIAGONAL_PX = 4000f

    private data class CachedGlCaps(
        val maxTextureSize: Int,
        val supportsGles30: Boolean,
        val supportsFp16: Boolean
    )

    @Volatile
    private var cachedGlCaps: CachedGlCaps? = null

    /**
     * Pure deterministic tier assignment based on runtime memory and GPU limits.
     */
    fun resolveComputeTier(
        availMemMb: Long,
        glMaxTextureSize: Int,
        supportsFp16ColorBuffer: Boolean,
        totalMemMb: Long = 0L
    ): ComputeTier {
        val qualifiesFlagshipRam = availMemMb >= 2500L || (totalMemMb >= 7500L && availMemMb >= 1400L)
        return when {
            qualifiesFlagshipRam && supportsFp16ColorBuffer && glMaxTextureSize >= 8192 ->
                ComputeTier.HIGH_FLAGSHIP
            availMemMb >= 1200L && supportsFp16ColorBuffer && glMaxTextureSize >= 4096 ->
                ComputeTier.BALANCED_MID
            else ->
                ComputeTier.COMPACT_LEGACY
        }
    }

    /**
     * Resolution-invariant diagonal ratio relative to a 4000px reference diagonal (~9.6MP 3:2).
     * Ensures 3D Optical Pop MTF, Halation spread, and Stage 6 X-Trans/CMOS grain scale identically
     * between screen-resolution live previews and full-resolution Master exports.
     */
    fun computeDiagonalScale(width: Int, height: Int): Float {
        val diag = hypot(width.toFloat().coerceAtLeast(1f), height.toFloat().coerceAtLeast(1f))
        return (diag / REFERENCE_DIAGONAL_PX).coerceIn(0.08f, 3.5f)
    }

    fun scaleSpatialRadius(
        baseRadiusAt4000Diag: Float,
        width: Int,
        height: Int,
        minPx: Int = 1,
        maxPx: Int = 96
    ): Int {
        val scaled = (baseRadiusAt4000Diag * computeDiagonalScale(width, height)).roundToInt()
        return scaled.coerceIn(minPx, maxPx)
    }

    fun discover(context: Context): DeviceCapabilities {
        val sdk = Build.VERSION.SDK_INT
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val availMb = if (memInfo.availMem > 0L) memInfo.availMem / (1024L * 1024L) else 1024L
        val totalMb = if (memInfo.totalMem > 0L) memInfo.totalMem / (1024L * 1024L) else 2048L

        val glCaps = cachedGlCaps ?: probeOffscreenGlCapabilities().also { cachedGlCaps = it }
        val wideGamut = if (sdk >= Build.VERSION_CODES.O) {
            Api26WideGamutHelper.isWideColorGamut(context.resources.configuration)
        } else {
            false
        }
        val supportsGainmap = sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        val tier = resolveComputeTier(
            availMemMb = availMb,
            glMaxTextureSize = glCaps.maxTextureSize,
            supportsFp16ColorBuffer = glCaps.supportsFp16 && glCaps.supportsGles30,
            totalMemMb = totalMb
        )

        return DeviceCapabilities(
            sdkInt = sdk,
            availMemMb = availMb,
            totalMemMb = totalMb,
            glMaxTextureSize = glCaps.maxTextureSize,
            supportsGles30 = glCaps.supportsGles30,
            supportsFp16ColorBuffer = glCaps.supportsFp16 && glCaps.supportsGles30,
            supportsWideColorGamutP3 = wideGamut,
            supportsUltraHdrGainmap = supportsGainmap,
            computeTier = tier
        )
    }

    private fun probeOffscreenGlCapabilities(): CachedGlCaps {
        var display = EGL14.EGL_NO_DISPLAY
        var surface = EGL14.EGL_NO_SURFACE
        var eglContext = EGL14.EGL_NO_CONTEXT
        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                return CachedGlCaps(2048, supportsGles30 = false, supportsFp16 = false)
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                return CachedGlCaps(2048, supportsGles30 = false, supportsFp16 = false)
            }

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            val hasEs3Config = EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null

            if (!hasEs3Config) {
                return CachedGlCaps(4096, supportsGles30 = false, supportsFp16 = false)
            }

            val ctxAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
                return CachedGlCaps(4096, supportsGles30 = false, supportsFp16 = false)
            }

            val pbufAttribs = intArrayOf(
                EGL14.EGL_WIDTH, 4,
                EGL14.EGL_HEIGHT, 4,
                EGL14.EGL_NONE
            )
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], pbufAttribs, 0)
            if (surface == null || surface == EGL14.EGL_NO_SURFACE ||
                !EGL14.eglMakeCurrent(display, surface, surface, eglContext)
            ) {
                return CachedGlCaps(4096, supportsGles30 = false, supportsFp16 = false)
            }

            val maxTexBuf = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexBuf, 0)
            val maxTex = maxTexBuf[0].coerceAtLeast(2048)

            val glVersion = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
            val glExt = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty()
            val isEs3 = glVersion.contains("OpenGL ES 3.")
            val isEs32Plus = glVersion.contains("OpenGL ES 3.2")
            val hasFp16Ext = isEs32Plus ||
                glExt.contains("GL_EXT_color_buffer_half_float") ||
                glExt.contains("GL_EXT_color_buffer_float")

            CachedGlCaps(
                maxTextureSize = maxTex,
                supportsGles30 = isEs3,
                supportsFp16 = hasFp16Ext
            )
        } catch (_: Throwable) {
            // Safe fallback for headless JVM unit tests or restricted GPU environments
            CachedGlCaps(2048, supportsGles30 = false, supportsFp16 = false)
        } finally {
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(
                        display,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
                    EGL14.eglTerminate(display)
                }
            } catch (_: Throwable) {
                // Ignore cleanup exceptions on headless test JVM
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26WideGamutHelper {
        fun isWideColorGamut(configuration: Configuration): Boolean {
            return configuration.isScreenWideColorGamut
        }
    }
}
