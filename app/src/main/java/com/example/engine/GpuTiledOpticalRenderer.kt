package com.example.engine

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import com.example.model.SensorTextureType
import kotlinx.coroutines.CancellationException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

private const val TAG = "GpuTiledOpticalRenderer"

/**
 * OpenGL ES 3.0 Offscreen EGL14 Pbuffer + Overlap-Tiled Fragment Shader Pipeline.
 * Executes all 6 optical physics stages per padded tile in FP16 (RGBA16F) on Flagship/Mid tiers
 * or dithered RGBA8 on Compact Legacy tiers, cropping overlap margins so spatial MTF & halation
 * convolutions stitch seamlessly across tiles up to 8192px (50MP) with zero memory leaks.
 * Returns null cleanly if offscreen GLES 3.0 is unavailable (e.g. headless JVM tests), allowing
 * SixStageOpticalEngine to fall back automatically to its multi-threaded tiled CPU pipeline.
 */
object GpuTiledOpticalRenderer {

    private val FULLSCREEN_QUAD = floatArrayOf(
        -1f, -1f,
         1f, -1f,
        -1f,  1f,
         1f,  1f
    )

    private val glWorkerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GColorLab-PersistentEGL14").apply {
            isDaemon = true
        }
    }

    @Volatile
    private var eglUnavailableOnDevice: Boolean = false

    @Volatile
    private var eglSessionInitialized: Boolean = false

    // Strictly confined to "GColorLab-PersistentEGL14" worker thread
    private var workerSession: PersistentEglSession? = null

    private class PersistentEglSession(
        val display: EGLDisplay,
        val context: EGLContext,
        val surface: EGLSurface,
        val progLinear: Int,
        val progBlur: Int,
        val progHalMask: Int,
        val progReconstruct: Int,
        val quadVbo: Int,
        val texInput: Int,
        val texLinear: Int,
        val texBlurTemp: Int,
        val texLumFine: Int,
        val texLumMed: Int,
        val texHalSpread: Int,
        val texGainmap: Int,
        val texOut: Int,
        val fboLinear: Int,
        val fboBlurTemp: Int,
        val fboLumFine: Int,
        val fboLumMed: Int,
        val fboHalSpread: Int,
        val fboOut: Int
    ) {
        var allocatedW: Int = -1
        var allocatedH: Int = -1
        var allocatedFp16: Boolean? = null
        var fp16UnsupportedByFbo: Boolean = false

        var bufferCapacityPixels: Int = 0
        var argbTileBuf: IntArray = IntArray(0)
        var rgbaUploadBuf: ByteBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        var rgbaReadbackBuf: ByteBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        var gainmapFloatMask: FloatArray = FloatArray(0)
        var gainmapUploadBuf: ByteBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())

        fun ensureStagingCapacity(requiredPixels: Int) {
            if (requiredPixels <= bufferCapacityPixels) return
            bufferCapacityPixels = requiredPixels
            argbTileBuf = IntArray(requiredPixels)
            rgbaUploadBuf = ByteBuffer.allocateDirect(requiredPixels * 4).order(ByteOrder.nativeOrder())
            rgbaReadbackBuf = ByteBuffer.allocateDirect(requiredPixels * 4).order(ByteOrder.nativeOrder())
            gainmapFloatMask = FloatArray(requiredPixels)
            gainmapUploadBuf = ByteBuffer.allocateDirect(requiredPixels * 4).order(ByteOrder.nativeOrder())
        }
    }

    fun isPersistentWorkerReady(): Boolean = eglSessionInitialized && !eglUnavailableOnDevice

    fun renderTiledOrNull(
        input: Bitmap,
        params: ResolvedOpticalParams
    ): Bitmap? {
        if (!params.preferGpu || eglUnavailableOnDevice) return null

        val task = Callable<Bitmap?> {
            if (Thread.currentThread().isInterrupted) return@Callable null
            renderOnGlWorkerThread(input, params)
        }
        val future = try {
            glWorkerExecutor.submit(task)
        } catch (_: Throwable) {
            return null
        }

        return try {
            future.get()
        } catch (ie: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw CancellationException("Persistent EGL14 render cancelled by newer slider frame", ie)
        } catch (ce: CancellationException) {
            future.cancel(true)
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Persistent GLES 3.0 worker failed; falling back to CPU tiled engine", t)
            null
        }
    }

    private fun ensureWorkerSessionInitialized(): PersistentEglSession? {
        workerSession?.let { existing ->
            if (EGL14.eglGetCurrentContext() == existing.context) {
                return existing
            }
            if (EGL14.eglMakeCurrent(existing.display, existing.surface, existing.surface, existing.context)) {
                return existing
            }
            // Context lost; tear down cleanly before attempting 1 fresh re-init
            destroyWorkerSession(existing)
            workerSession = null
        }

        if (eglUnavailableOnDevice) return null

        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        val programs = mutableListOf<Int>()
        var quadVbo = 0
        val texIds = IntArray(8)
        val fboIds = IntArray(6)

        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == null || display == EGL14.EGL_NO_DISPLAY) {
                eglUnavailableOnDevice = true
                return null
            }
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) {
                eglUnavailableOnDevice = true
                return null
            }

            val configAttribs = intArrayOf(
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
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0 || configs[0] == null
            ) {
                eglUnavailableOnDevice = true
                EGL14.eglTerminate(display)
                return null
            }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == null || context == EGL14.EGL_NO_CONTEXT) {
                eglUnavailableOnDevice = true
                EGL14.eglTerminate(display)
                return null
            }

            val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 4, EGL14.EGL_HEIGHT, 4, EGL14.EGL_NONE)
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], pbufAttribs, 0)
            if (surface == null || surface == EGL14.EGL_NO_SURFACE ||
                !EGL14.eglMakeCurrent(display, surface, surface, context)
            ) {
                eglUnavailableOnDevice = true
                if (surface != null && surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                return null
            }

            // Compile all 4 GLSL programs ONCE for the lifetime of the app process
            val progLinear = createProgram(VS_QUAD, FS_STAGE1_LINEARIZE).also { if (it != 0) programs.add(it) else throw IllegalStateException("progLinear") }
            val progBlur = createProgram(VS_QUAD, FS_SEPARABLE_BLUR).also { if (it != 0) programs.add(it) else throw IllegalStateException("progBlur") }
            val progHalMask = createProgram(VS_QUAD, FS_HALATION_GATE).also { if (it != 0) programs.add(it) else throw IllegalStateException("progHalMask") }
            val progReconstruct = createProgram(VS_QUAD, FS_RECONSTRUCT_ALL).also { if (it != 0) programs.add(it) else throw IllegalStateException("progReconstruct") }

            val quadBuf: FloatBuffer = ByteBuffer.allocateDirect(FULLSCREEN_QUAD.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(FULLSCREEN_QUAD)
                    position(0)
                }
            val vboArr = IntArray(1)
            GLES30.glGenBuffers(1, vboArr, 0)
            quadVbo = vboArr[0]
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, FULLSCREEN_QUAD.size * 4, quadBuf, GLES30.GL_STATIC_DRAW)

            GLES30.glGenTextures(8, texIds, 0)
            GLES30.glGenFramebuffers(6, fboIds, 0)

            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)

            val session = PersistentEglSession(
                display = display,
                context = context,
                surface = surface,
                progLinear = progLinear,
                progBlur = progBlur,
                progHalMask = progHalMask,
                progReconstruct = progReconstruct,
                quadVbo = quadVbo,
                texInput = texIds[0],
                texLinear = texIds[1],
                texBlurTemp = texIds[2],
                texLumFine = texIds[3],
                texLumMed = texIds[4],
                texHalSpread = texIds[5],
                texGainmap = texIds[6],
                texOut = texIds[7],
                fboLinear = fboIds[0],
                fboBlurTemp = fboIds[1],
                fboLumFine = fboIds[2],
                fboLumMed = fboIds[3],
                fboHalSpread = fboIds[4],
                fboOut = fboIds[5]
            )
            workerSession = session
            eglSessionInitialized = true
            return session
        } catch (t: Throwable) {
            eglUnavailableOnDevice = true
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    if (texIds.any { it != 0 }) GLES30.glDeleteTextures(texIds.size, texIds, 0)
                    if (fboIds.any { it != 0 }) GLES30.glDeleteFramebuffers(fboIds.size, fboIds, 0)
                    if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
                    programs.forEach { if (it != 0) GLES30.glDeleteProgram(it) }
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            } catch (_: Throwable) {
                // Safe no-op on headless JVM unit tests
            }
            return null
        }
    }

    private fun destroyWorkerSession(s: PersistentEglSession) {
        try {
            GLES30.glDeleteTextures(
                8,
                intArrayOf(
                    s.texInput, s.texLinear, s.texBlurTemp, s.texLumFine,
                    s.texLumMed, s.texHalSpread, s.texGainmap, s.texOut
                ),
                0
            )
            GLES30.glDeleteFramebuffers(
                6,
                intArrayOf(
                    s.fboLinear, s.fboBlurTemp, s.fboLumFine,
                    s.fboLumMed, s.fboHalSpread, s.fboOut
                ),
                0
            )
            GLES30.glDeleteBuffers(1, intArrayOf(s.quadVbo), 0)
            GLES30.glDeleteProgram(s.progLinear)
            GLES30.glDeleteProgram(s.progBlur)
            GLES30.glDeleteProgram(s.progHalMask)
            GLES30.glDeleteProgram(s.progReconstruct)
            EGL14.eglMakeCurrent(s.display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(s.display, s.surface)
            EGL14.eglDestroyContext(s.display, s.context)
            EGL14.eglTerminate(s.display)
        } catch (_: Throwable) {
            // Safe teardown
        }
    }

    private fun renderOnGlWorkerThread(
        input: Bitmap,
        params: ResolvedOpticalParams
    ): Bitmap? {
        if (input.isRecycled) return null
        val session = ensureWorkerSessionInitialized() ?: return null

        val fullW = params.fullW
        val fullH = params.fullH
        val overlap = params.effectiveOverlapPx
        val maxTileSide = params.computeTier.tileSizePx
        val coreStep = max(256, maxTileSide - 2 * overlap)

        // Reuse staging buffers when capacity >= current frame's largest tile
        val actualMaxTileW = min(fullW, maxTileSide)
        val actualMaxTileH = min(fullH, maxTileSide)
        session.ensureStagingCapacity(actualMaxTileW * actualMaxTileH)

        val argbTileBuf = session.argbTileBuf
        val rgbaUploadBuf = session.rgbaUploadBuf
        val rgbaReadbackBuf = session.rgbaReadbackBuf
        val gainmapFloatMask = session.gainmapFloatMask
        val gainmapUploadBuf = session.gainmapUploadBuf

        val outBitmap = SixStageOpticalEngine.createCompatibleOutputBitmap(
            width = fullW,
            height = fullH,
            preferDisplayP3 = params.supportsWideGamutP3
        )

        val hasUltraHdr = UltraHdrGainmapHelper.hasUltraHdrGainmap(input)
        var useFp16Fbo = params.computeTier.useFp16Buffer && !session.fp16UnsupportedByFbo

        var coreY0 = 0
        while (coreY0 < fullH) {
            if (Thread.currentThread().isInterrupted) {
                outBitmap.recycle()
                return null
            }
            val coreY1 = min(fullH, coreY0 + coreStep)
            val coreH = coreY1 - coreY0
            val padY0 = max(0, coreY0 - overlap)
            val padY1 = min(fullH, coreY1 + overlap)
            val tileH = padY1 - padY0
            val cropOffsetY = coreY0 - padY0

            var coreX0 = 0
            while (coreX0 < fullW) {
                if (Thread.currentThread().isInterrupted) {
                    outBitmap.recycle()
                    return null
                }
                val coreX1 = min(fullW, coreX0 + coreStep)
                val coreW = coreX1 - coreX0
                val padX0 = max(0, coreX0 - overlap)
                val padX1 = min(fullW, coreX1 + overlap)
                val tileW = padX1 - padX0
                val cropOffsetX = coreX0 - padX0

                // Reuse FBO attachments across frames whenever tileW, tileH, and FP16 precision match!
                if (tileW != session.allocatedW || tileH != session.allocatedH || session.allocatedFp16 != useFp16Fbo) {
                    val fp16Ok = configureWorkingFbos(
                        tileW = tileW,
                        tileH = tileH,
                        wantFp16 = useFp16Fbo,
                        texLinear = session.texLinear, fboLinear = session.fboLinear,
                        texBlurTemp = session.texBlurTemp, fboBlurTemp = session.fboBlurTemp,
                        texLumFine = session.texLumFine, fboLumFine = session.fboLumFine,
                        texLumMed = session.texLumMed, fboLumMed = session.fboLumMed,
                        texHalSpread = session.texHalSpread, fboHalSpread = session.fboHalSpread,
                        texOut = session.texOut, fboOut = session.fboOut
                    )
                    if (!fp16Ok && useFp16Fbo) {
                        session.fp16UnsupportedByFbo = true
                        useFp16Fbo = false
                        if (!configureWorkingFbos(
                                tileW = tileW,
                                tileH = tileH,
                                wantFp16 = false,
                                texLinear = session.texLinear, fboLinear = session.fboLinear,
                                texBlurTemp = session.texBlurTemp, fboBlurTemp = session.fboBlurTemp,
                                texLumFine = session.texLumFine, fboLumFine = session.fboLumFine,
                                texLumMed = session.texLumMed, fboLumMed = session.fboLumMed,
                                texHalSpread = session.texHalSpread, fboHalSpread = session.fboHalSpread,
                                texOut = session.texOut, fboOut = session.fboOut
                            )
                        ) {
                            outBitmap.recycle()
                            return null
                        }
                    } else if (!fp16Ok) {
                        outBitmap.recycle()
                        return null
                    }
                    session.allocatedW = tileW
                    session.allocatedH = tileH
                    session.allocatedFp16 = useFp16Fbo
                }

                // Upload padded input tile
                synchronized(input) {
                    if (input.isRecycled) {
                        outBitmap.recycle()
                        return null
                    }
                    input.getPixels(argbTileBuf, 0, tileW, padX0, padY0, tileW, tileH)
                }
                val tileCount = tileW * tileH
                rgbaUploadBuf.clear()
                val srgbLut = OklabAndStatsAnalyzer.SRGB_TO_LINEAR
                for (i in 0 until tileCount) {
                    val px = argbTileBuf[i]
                    val r8 = (px shr 16) and 0xFF
                    val g8 = (px shr 8) and 0xFF
                    val b8 = px and 0xFF
                    rgbaUploadBuf.put(r8.toByte())
                    rgbaUploadBuf.put(g8.toByte())
                    rgbaUploadBuf.put(b8.toByte())
                    rgbaUploadBuf.put(0xFF.toByte())
                    if (hasUltraHdr) {
                        val rLin = srgbLut[r8] * params.rGain
                        val gLin = srgbLut[g8] * params.gGain
                        val bLin = srgbLut[b8] * params.bGain
                        gainmapFloatMask[i] = 0.2126f * rLin + 0.7152f * gLin + 0.0722f * bLin
                    }
                }
                rgbaUploadBuf.position(0)
                uploadRgba8Texture(session.texInput, tileW, tileH, rgbaUploadBuf)

                val gainmapExtracted = if (hasUltraHdr && params.effHalation > 0.02f) {
                    synchronized(input) {
                        UltraHdrGainmapHelper.extractTileGainmapHalationMask(
                            fullBitmap = input,
                            baseLumTile = gainmapFloatMask,
                            padX0 = padX0,
                            padY0 = padY0,
                            tileW = tileW,
                            tileH = tileH,
                            outMask = gainmapFloatMask
                        )
                    }
                } else {
                    false
                }

                if (gainmapExtracted) {
                    gainmapUploadBuf.clear()
                    for (i in 0 until tileCount) {
                        val enc = ((gainmapFloatMask[i] / 1.8f).coerceIn(0f, 1f) * 255f + 0.5f)
                            .toInt().coerceIn(0, 255).toByte()
                        gainmapUploadBuf.put(enc)
                        gainmapUploadBuf.put(enc)
                        gainmapUploadBuf.put(enc)
                        gainmapUploadBuf.put(0xFF.toByte())
                    }
                    gainmapUploadBuf.position(0)
                    uploadRgba8Texture(session.texGainmap, tileW, tileH, gainmapUploadBuf)
                }

                GLES30.glViewport(0, 0, tileW, tileH)
                val rgbaScale = if (useFp16Fbo) 1.0f else 0.5f

                // PASS 1: Linearize + Source WB Neutralize -> fboLinear
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboLinear)
                GLES30.glUseProgram(session.progLinear)
                bindQuad(session.progLinear, session.quadVbo)
                bindTex2D(session.progLinear, "uInputTex", 0, session.texInput)
                GLES30.glUniform3f(
                    GLES30.glGetUniformLocation(session.progLinear, "uWbGain"),
                    params.rGain * rgbaScale,
                    params.gGain * rgbaScale,
                    params.bGain * rgbaScale
                )
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                // PASS 2: Separable Box Blur for lumFine (rFine) and lumMed (rMed)
                runSeparableBlurPass(
                    progBlur = session.progBlur,
                    quadVbo = session.quadVbo,
                    srcTex = session.texLinear,
                    srcChannel = 3,
                    tempTex = session.texBlurTemp,
                    tempFbo = session.fboBlurTemp,
                    dstFbo = session.fboLumFine,
                    tileW = tileW,
                    tileH = tileH,
                    radius = params.rFine
                )
                runSeparableBlurPass(
                    progBlur = session.progBlur,
                    quadVbo = session.quadVbo,
                    srcTex = session.texLumFine,
                    srcChannel = 0,
                    tempTex = session.texBlurTemp,
                    tempFbo = session.fboBlurTemp,
                    dstFbo = session.fboLumMed,
                    tileW = tileW,
                    tileH = tileH,
                    radius = params.rMed
                )

                // PASS 3: Specular Halation Gate + Blur
                if (params.effHalation > 0.02f) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboHalSpread)
                    GLES30.glUseProgram(session.progHalMask)
                    bindQuad(session.progHalMask, session.quadVbo)
                    bindTex2D(session.progHalMask, "uLinearTex", 0, session.texLinear)
                    bindTex2D(session.progHalMask, "uLumMedTex", 1, session.texLumMed)
                    bindTex2D(session.progHalMask, "uGainmapTex", 2, if (gainmapExtracted) session.texGainmap else session.texInput)
                    GLES30.glUniform1i(
                        GLES30.glGetUniformLocation(session.progHalMask, "uUseGainmap"),
                        if (gainmapExtracted) 1 else 0
                    )
                    GLES30.glUniform1f(
                        GLES30.glGetUniformLocation(session.progHalMask, "uInvScale"),
                        1f / rgbaScale
                    )
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                    runSeparableBlurPass(
                        progBlur = session.progBlur,
                        quadVbo = session.quadVbo,
                        srcTex = session.texHalSpread,
                        srcChannel = 0,
                        tempTex = session.texBlurTemp,
                        tempFbo = session.fboBlurTemp,
                        dstFbo = session.fboHalSpread,
                        tileW = tileW,
                        tileH = tileH,
                        radius = params.rHalation
                    )
                }

                // PASS 4: Full 6-Stage Reconstruction -> fboOut
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboOut)
                GLES30.glUseProgram(session.progReconstruct)
                bindQuad(session.progReconstruct, session.quadVbo)
                bindTex2D(session.progReconstruct, "uLinearTex", 0, session.texLinear)
                bindTex2D(session.progReconstruct, "uLumFineTex", 1, session.texLumFine)
                bindTex2D(session.progReconstruct, "uLumMedTex", 2, session.texLumMed)
                bindTex2D(session.progReconstruct, "uHalSpreadTex", 3, session.texHalSpread)

                bindReconstructUniforms(session.progReconstruct, params, padX0, padY0, tileW, tileH, 1f / rgbaScale)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                // Overlap-cropped Readback
                rgbaReadbackBuf.clear()
                GLES30.glReadPixels(
                    cropOffsetX,
                    cropOffsetY,
                    coreW,
                    coreH,
                    GLES30.GL_RGBA,
                    GLES30.GL_UNSIGNED_BYTE,
                    rgbaReadbackBuf
                )
                rgbaReadbackBuf.position(0)
                val corePixels = coreW * coreH
                for (i in 0 until corePixels) {
                    val r8 = rgbaReadbackBuf.get().toInt() and 0xFF
                    val g8 = rgbaReadbackBuf.get().toInt() and 0xFF
                    val b8 = rgbaReadbackBuf.get().toInt() and 0xFF
                    rgbaReadbackBuf.get() // skip alpha
                    argbTileBuf[i] = (0xFF shl 24) or (r8 shl 16) or (g8 shl 8) or b8
                }
                outBitmap.setPixels(argbTileBuf, 0, coreW, coreX0, coreY0, coreW, coreH)

                coreX0 = coreX1
            }
            coreY0 = coreY1
        }

        return outBitmap
    }

    private fun configureWorkingFbos(
        tileW: Int,
        tileH: Int,
        wantFp16: Boolean,
        texLinear: Int, fboLinear: Int,
        texBlurTemp: Int, fboBlurTemp: Int,
        texLumFine: Int, fboLumFine: Int,
        texLumMed: Int, fboLumMed: Int,
        texHalSpread: Int, fboHalSpread: Int,
        texOut: Int, fboOut: Int
    ): Boolean {
        val internalFmt = if (wantFp16) GLES30.GL_RGBA16F else GLES30.GL_RGBA8
        val dataType = if (wantFp16) GLES30.GL_HALF_FLOAT else GLES30.GL_UNSIGNED_BYTE

        val pairs = arrayOf(
            texLinear to fboLinear,
            texBlurTemp to fboBlurTemp,
            texLumFine to fboLumFine,
            texLumMed to fboLumMed,
            texHalSpread to fboHalSpread
        )
        for ((tex, fbo) in pairs) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFmt, tileW, tileH, 0, GLES30.GL_RGBA, dataType, null)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                return false
            }
        }

        // Output FBO is always GL_RGBA8 for direct glReadPixels
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texOut)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, tileW, tileH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboOut)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texOut, 0)
        return GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
    }

    private fun uploadRgba8Texture(texId: Int, w: Int, h: Int, data: ByteBuffer) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, data)
    }

    private fun runSeparableBlurPass(
        progBlur: Int,
        quadVbo: Int,
        srcTex: Int,
        srcChannel: Int,
        tempTex: Int,
        tempFbo: Int,
        dstFbo: Int,
        tileW: Int,
        tileH: Int,
        radius: Int
    ) {
        GLES30.glUseProgram(progBlur)
        bindQuad(progBlur, quadVbo)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(progBlur, "uTileSize"), tileW, tileH)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progBlur, "uRadius"), radius)

        // Horizontal pass -> tempFbo
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tempFbo)
        bindTex2D(progBlur, "uSrcTex", 0, srcTex)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(progBlur, "uDir"), 1, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progBlur, "uChannel"), srcChannel)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // Vertical pass -> dstFbo
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
        bindTex2D(progBlur, "uSrcTex", 0, tempTex)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(progBlur, "uDir"), 0, 1)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progBlur, "uChannel"), 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun bindReconstructUniforms(
        prog: Int,
        p: ResolvedOpticalParams,
        padX0: Int,
        padY0: Int,
        tileW: Int,
        tileH: Int,
        invLinearScale: Float
    ) {
        GLES30.glUniform2i(GLES30.glGetUniformLocation(prog, "uTileSize"), tileW, tileH)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(prog, "uPadOrigin"), padX0, padY0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(prog, "uFullSize"), p.fullW.toFloat(), p.fullH.toFloat())
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uInvScale"), invLinearScale)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uRNeighbor4"), p.rNeighbor4)

        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uEffStrength"), p.effStrength)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uHfAttenuation"), p.hfAttenuation)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uHaloSeverity"), p.haloOvershootSeverity)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uMfBoost"), p.mfBoost)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uHdrDeFlatten"), p.hdrDeFlatten)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uCos4Strength"), p.cos4Strength)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uRadialCropScale"), p.radialCropScale)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uHalStrength"), if (p.effHalation > 0.02f) p.halStrength else 0f)

        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uSkinCenterDeg"), p.skinHueCenterDeg)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uEffSkinLock"), p.effSkinLock)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uSrcSkinChromaInv"), p.srcSkinChromaInv)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uSkinBiasDeltaL"), p.skinBiasDeltaL)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uSkinBiasDeltaChroma"), p.skinBiasDeltaChroma)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uLensChromaScale"), p.lensChromaScale)

        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uSrcChroma"), 12, p.srcChromaBias12, 0)
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uSrcHue"), 12, p.srcHueBias12, 0)

        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uShdH"), 12, p.tgtShd12.hueDeg, 0)
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uShdS"), 12, p.tgtShd12.satScale, 0)
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uShdL"), 12, p.tgtShd12.lumOffset, 0)

        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uMidH"), 12, p.tgtMid12.hueDeg, 0)
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uMidS"), 12, p.tgtMid12.satScale, 0)
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uMidL"), 12, p.tgtMid12.lumOffset, 0)

        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uHiH"), 12, p.tgtHi12.hueDeg, 0)
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uHiS"), 12, p.tgtHi12.satScale, 0)
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(prog, "uHiL"), 12, p.tgtHi12.lumOffset, 0)

        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uShadowToe"), p.shadowToe)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uMidtoneGamma"), p.midtoneGamma)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uHighlightShoulder"), p.highlightShoulder)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uBlackFloorLift"), p.blackFloorLift)
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(prog, "uSplitTints"),
            p.splitShadowTintA,
            p.splitShadowTintB,
            p.splitHighlightTintA,
            p.splitHighlightTintB
        )
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uIsMono"), if (p.isMono) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uEffGrain"), p.effGrain)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uGrainCoordScale"), p.grainCoordStep)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uAntiPlasticFactor"), p.antiPlasticShadowFactor)
        val texMode = when (p.textureType) {
            SensorTextureType.LEICA_FINE_CMOS -> 0
            SensorTextureType.FUJI_XTRANS_6X6 -> 1
            SensorTextureType.RICOH_SLIDE_GRIT -> 2
            SensorTextureType.HASSELBLAD_PURE_16BIT -> 3
            SensorTextureType.KODAK_PORTRA_TGRAIN -> 4
            SensorTextureType.KODAK_GOLD_HALIDE -> 5
            SensorTextureType.ILFORD_HP5_CUBIC_400 -> 6
        }
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uTextureMode"), texMode)
    }

    private fun bindQuad(prog: Int, vbo: Int) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        val loc = GLES30.glGetAttribLocation(prog, "aPos")
        GLES30.glEnableVertexAttribArray(loc)
        GLES30.glVertexAttribPointer(loc, 2, GLES30.GL_FLOAT, false, 0, 0)
    }

    private fun bindTex2D(prog: Int, uniformName: String, unit: Int, texId: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, uniformName), unit)
    }

    private fun createProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        if (fs == 0) {
            GLES30.glDeleteShader(vs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            Log.e(TAG, "GLSL link error: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES30.glCreateShader(type)
        GLES30.glShaderSource(sh, src)
        GLES30.glCompileShader(sh)
        val status = IntArray(1)
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "GLSL compile error: ${GLES30.glGetShaderInfoLog(sh)}")
            GLES30.glDeleteShader(sh)
            return 0
        }
        return sh
    }

    private const val VS_QUAD = """#version 300 es
in vec2 aPos;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    private const val FS_STAGE1_LINEARIZE = """#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uInputTex;
uniform vec3 uWbGain;
out vec4 fragColor;

float srgbToLinear(float c) {
    return (c <= 0.04045) ? (c / 12.92) : pow((c + 0.055) / 1.055, 2.4);
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    vec4 srgb = texelFetch(uInputTex, px, 0);
    vec3 lin = vec3(srgbToLinear(srgb.r), srgbToLinear(srgb.g), srgbToLinear(srgb.b)) * uWbGain;
    float y = 0.2126 * lin.r + 0.7152 * lin.g + 0.0722 * lin.b;
    fragColor = vec4(lin, y);
}
"""

    private const val FS_SEPARABLE_BLUR = """#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uSrcTex;
uniform ivec2 uTileSize;
uniform ivec2 uDir;
uniform int uRadius;
uniform int uChannel;
out vec4 fragColor;

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = uTileSize - ivec2(1);
    float sum = 0.0;
    for (int k = -72; k <= 72; k++) {
        if (k < -uRadius) continue;
        if (k > uRadius) break;
        ivec2 samplePos = clamp(px + uDir * k, ivec2(0), maxCoord);
        vec4 v = texelFetch(uSrcTex, samplePos, 0);
        sum += (uChannel == 3) ? v.a : v.r;
    }
    float avg = sum / float(2 * uRadius + 1);
    fragColor = vec4(avg, avg, avg, 1.0);
}
"""

    private const val FS_HALATION_GATE = """#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uLinearTex;
uniform sampler2D uLumMedTex;
uniform sampler2D uGainmapTex;
uniform int uUseGainmap;
uniform float uInvScale;
out vec4 fragColor;

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    float mask = 0.0;
    if (uUseGainmap == 1) {
        mask = texelFetch(uGainmapTex, px, 0).r * 1.8;
    } else {
        float yLin = texelFetch(uLinearTex, px, 0).a * uInvScale;
        float yMed = texelFetch(uLumMedTex, px, 0).r * uInvScale;
        float excess = max(0.0, yLin - yMed - 0.10);
        if (yLin > 0.85 && excess > 0.0) {
            float lumF = pow(clamp((yLin - 0.85) / 0.15, 0.0, 1.25), 1.35);
            float gate = clamp(excess / 0.22, 0.0, 1.5);
            mask = clamp(lumF * gate, 0.0, 1.6);
        }
    }
    fragColor = vec4(mask, mask, mask, 1.0);
}
"""

    private const val FS_RECONSTRUCT_ALL = """#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uLinearTex;
uniform sampler2D uLumFineTex;
uniform sampler2D uLumMedTex;
uniform sampler2D uHalSpreadTex;

uniform ivec2 uTileSize;
uniform ivec2 uPadOrigin;
uniform vec2 uFullSize;
uniform float uInvScale;
uniform int uRNeighbor4;

uniform float uEffStrength;
uniform float uHfAttenuation;
uniform float uHaloSeverity;
uniform float uMfBoost;
uniform float uHdrDeFlatten;
uniform float uCos4Strength;
uniform float uRadialCropScale;
uniform float uHalStrength;

uniform float uSkinCenterDeg;
uniform float uEffSkinLock;
uniform float uSrcSkinChromaInv;
uniform float uSkinBiasDeltaL;
uniform float uSkinBiasDeltaChroma;
uniform float uLensChromaScale;

uniform float uSrcChroma[12];
uniform float uSrcHue[12];
uniform float uShdH[12];
uniform float uShdS[12];
uniform float uShdL[12];
uniform float uMidH[12];
uniform float uMidS[12];
uniform float uMidL[12];
uniform float uHiH[12];
uniform float uHiS[12];
uniform float uHiL[12];

uniform float uShadowToe;
uniform float uMidtoneGamma;
uniform float uHighlightShoulder;
uniform float uBlackFloorLift;
uniform vec4 uSplitTints;
uniform int uIsMono;
uniform float uEffGrain;
uniform float uGrainCoordScale;
uniform float uAntiPlasticFactor;
uniform int uTextureMode;

out vec4 fragColor;

const float PI = 3.14159265359;

float cbrtPos(float v) {
    return pow(max(v, 0.0), 1.0 / 3.0);
}

vec3 linearRgbToOklab(vec3 c) {
    float l = cbrtPos(0.41222147 * c.r + 0.53633255 * c.g + 0.051445995 * c.b);
    float m = cbrtPos(0.21190350 * c.r + 0.68069950 * c.g + 0.107396960 * c.b);
    float s = cbrtPos(0.08830246 * c.r + 0.28171885 * c.g + 0.629978700 * c.b);
    return vec3(
        0.21045426 * l + 0.79361780 * m - 0.004072047 * s,
        1.97799850 * l - 2.42859220 * m + 0.450593700 * s,
        0.025904037 * l + 0.78277177 * m - 0.808675770 * s
    );
}

vec3 oklabToLinearRgb(vec3 lab) {
    float l = lab.x + 0.39633778 * lab.y + 0.21580376 * lab.z;
    float m = lab.x - 0.105561346 * lab.y - 0.06385417 * lab.z;
    float s = lab.x - 0.08948418 * lab.y - 1.29148550 * lab.z;
    float l3 = l * l * l;
    float m3 = m * m * m;
    float s3 = s * s * s;
    return vec3(
         4.0767417 * l3 - 3.3077116 * m3 + 0.23096994 * s3,
        -1.2684380 * l3 + 2.6097574 * m3 - 0.34131938 * s3,
        -0.0041960863 * l3 - 0.7034186 * m3 + 1.70761470 * s3
    );
}

float linearToSrgb(float lin) {
    float cl = clamp(lin, 0.0, 1.0);
    return (cl <= 0.0031308) ? (cl * 12.92) : (1.055 * pow(cl, 1.0 / 2.4) - 0.055);
}

float hashGaussian(vec2 p) {
    vec2 p1 = fract(p * vec2(443.897, 441.423));
    p1 += dot(p1, p1.yx + 19.19);
    float u1 = fract((p1.x + p1.y) * p1.x) * 2.0 - 1.0;
    vec2 p2 = fract((p + vec2(17.3, 9.7)) * vec2(317.13, 289.47));
    p2 += dot(p2, p2.yx + 23.41);
    float u2 = fract((p2.x + p2.y) * p2.y) * 2.0 - 1.0;
    return 0.5 * (u1 + u2);
}

float correlatedGrain(vec2 globalCoord) {
    vec2 scaled = globalCoord * uGrainCoordScale;
    vec2 i = floor(scaled);
    vec2 f = fract(scaled);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float n00 = hashGaussian(i);
    float n10 = hashGaussian(i + vec2(1.0, 0.0));
    float n01 = hashGaussian(i + vec2(0.0, 1.0));
    float n11 = hashGaussian(i + vec2(1.0, 1.0));
    float smoothClump = mix(mix(n00, n10, u.x), mix(n01, n11, u.x), u.y);
    float crisp = hashGaussian(floor(scaled * 1.75));

    if (uTextureMode == 0) {
        return crisp * 0.68 + smoothClump * 0.42;
    } else if (uTextureMode == 1) {
        int gx = int(mod(floor(scaled.x), 6.0));
        int gy = int(mod(floor(scaled.y), 6.0));
        int py = (gy * 5 + 3) % 6;
        int px6 = (gx * 7 + py) % 6;
        float ap = (((px6 + py) % 2) == 0) ? 1.15 : 0.88;
        return (smoothClump * 0.78 + crisp * 0.36) * ap;
    } else if (uTextureMode == 2) {
        float v = smoothClump * 0.62 + crisp * 0.58;
        return v * (1.0 + abs(v) * 0.35);
    } else if (uTextureMode == 3) {
        return crisp * 0.35 + smoothClump * 0.15;
    } else if (uTextureMode == 4) {
        float fineTabular = hashGaussian(floor(scaled * 1.35));
        float raw = smoothClump * 0.70 + fineTabular * 0.24;
        return raw / (1.0 + abs(raw) * 0.22);
    } else if (uTextureMode == 5) {
        float coarseCloud = hashGaussian(floor(scaled * 0.68));
        return smoothClump * 0.68 + coarseCloud * 0.26 + crisp * 0.34;
    } else {
        float microSilver = hashGaussian(floor(scaled * 2.15));
        float v = crisp * 0.56 + smoothClump * 0.48 + microSilver * 0.28;
        return v * (1.0 + abs(v) * 0.28);
    }
}

void main() {
    ivec2 localPx = ivec2(gl_FragCoord.xy);
    ivec2 maxTileCoord = uTileSize - ivec2(1);
    vec2 globalPx = vec2(uPadOrigin + localPx);

    vec4 linSample = texelFetch(uLinearTex, localPx, 0) * uInvScale;
    float origY = max(linSample.a, 1e-5);
    float fineY = texelFetch(uLumFineTex, localPx, 0).r * uInvScale;
    float medY = texelFetch(uLumMedTex, localPx, 0).r * uInvScale;

    // 8-point radius-uRNeighbor4 local extrema for Stage 2 Halo-Selective De-Sharpening
    int r4 = uRNeighbor4;
    float p0 = texelFetch(uLinearTex, clamp(localPx + ivec2(-r4, 0), ivec2(0), maxTileCoord), 0).a * uInvScale;
    float p1 = texelFetch(uLinearTex, clamp(localPx + ivec2( r4, 0), ivec2(0), maxTileCoord), 0).a * uInvScale;
    float p2 = texelFetch(uLinearTex, clamp(localPx + ivec2(0, -r4), ivec2(0), maxTileCoord), 0).a * uInvScale;
    float p3 = texelFetch(uLinearTex, clamp(localPx + ivec2(0,  r4), ivec2(0), maxTileCoord), 0).a * uInvScale;
    float p4 = texelFetch(uLinearTex, clamp(localPx + ivec2(-r4, -r4), ivec2(0), maxTileCoord), 0).a * uInvScale;
    float p5 = texelFetch(uLinearTex, clamp(localPx + ivec2( r4, -r4), ivec2(0), maxTileCoord), 0).a * uInvScale;
    float p6 = texelFetch(uLinearTex, clamp(localPx + ivec2(-r4,  r4), ivec2(0), maxTileCoord), 0).a * uInvScale;
    float p7 = texelFetch(uLinearTex, clamp(localPx + ivec2( r4,  r4), ivec2(0), maxTileCoord), 0).a * uInvScale;

    float min4 = min(min(min(p0, p1), min(p2, p3)), min(min(p4, p5), min(p6, p7)));
    float max4 = max(max(max(p0, p1), max(p2, p3)), max(max(p4, p5), max(p6, p7)));

    float fineDetail = origY - fineY;
    float clampedY = clamp(origY, min4, max4);
    float overshootRing = origY - clampedY;
    float inBoundsMicro = fineDetail - overshootRing;
    float ringSupp = clamp(uHfAttenuation * (0.65 + 0.35 * uHaloSeverity), 0.0, 0.96);
    float steepGate = clamp((max4 - min4 - 0.10) / 0.28, 0.0, 1.0);
    float microAtten = clamp(uHfAttenuation * 0.26 * steepGate, 0.0, 0.45);

    vec2 halfFull = uFullSize * 0.5;
    vec2 dFull = globalPx - halfFull;
    float invMaxR2 = 1.0 / max(1.0, dot(halfFull, halfFull));
    float r2Norm = dot(dFull, dFull) * invMaxR2;
    float effR2 = r2Norm * (uRadialCropScale * uRadialCropScale);

    float cornerSoft = clamp(1.0 - effR2 * 0.35, 0.6, 1.0);
    float midDetail = fineY - medY;
    float deHaloDetail = (overshootRing * (1.0 - ringSupp) + inBoundsMicro * (1.0 - microAtten)) * cornerSoft;
    float mtfTargetY = max(0.0, medY + midDetail * (1.0 + uMfBoost * cornerSoft) + deHaloDetail);
    float mtfRatio = clamp(mtfTargetY / origY, 0.45, 1.85);

    // Stage 3: Pre-Curve Cos4 Optical Falloff & Red-Layer Emulsion Halation
    float denom = 1.0 + uCos4Strength * effR2 * 0.65;
    float cos4Factor = 1.0 / (denom * denom);
    float halGlow = (uHalStrength > 0.0) ? (texelFetch(uHalSpreadTex, localPx, 0).r * uHalStrength) : 0.0;

    vec3 rgbPre = max(vec3(0.0), linSample.rgb * mtfRatio * cos4Factor + halGlow * vec3(0.52, 0.14, 0.03));

    // Stage 4: Oklab + 12-Band Cosine Spectral Cross-Talk
    vec3 lab = linearRgbToOklab(rgbPre);
    float okL = lab.x;
    float chroma = length(lab.yz);
    float hueDeg = 0.0;
    if (chroma > 1e-5) {
        hueDeg = atan(lab.z, lab.y) * (180.0 / PI);
        if (hueDeg < 0.0) hueDeg += 360.0;
    }

    // Stage 5: 3D Oklab Skin Ellipsoid Gate
    float skinWeight = 0.0;
    if (okL >= 0.26 && okL <= 0.88 && chroma >= 0.022 && chroma <= 0.145) {
        float dh = abs(hueDeg - uSkinCenterDeg);
        if (dh > 180.0) dh = 360.0 - dh;
        if (dh <= 22.0) {
            float nL = (okL - 0.57) / 0.31;
            float nC = (chroma - 0.0835) / 0.0615;
            float nH = dh / 22.0;
            float dSq = nL * nL * 0.55 + nC * nC * 0.90 + nH * nH;
            if (dSq < 1.0) {
                float t = clamp((1.0 - sqrt(dSq)) / 0.65, 0.0, 1.0);
                skinWeight = clamp(t * t * (3.0 - 2.0 * t) * uEffSkinLock, 0.0, 0.96);
            }
        }
    }

    // Reverse smartphone ISP beauty-mode skin brightening/chroma bias
    float strengthClamped = min(1.0, uEffStrength);
    okL = clamp(okL - uSkinBiasDeltaL * skinWeight * strengthClamped, 0.0, 1.0);
    chroma = max(0.0, chroma - uSkinBiasDeltaChroma * skinWeight * strengthClamped);

    // 12-Band Cosine Unity Partition
    float bw[12];
    float bwSum = 0.0;
    for (int b = 0; b < 12; b++) {
        float center = float(b) * 30.0;
        float diff = abs(hueDeg - center);
        if (diff > 180.0) diff = 360.0 - diff;
        float w = (diff < 30.0) ? (0.5 * (1.0 + cos(diff / 30.0 * PI))) : 0.0;
        bw[b] = w;
        bwSum += w;
    }
    float invBw = (bwSum > 1e-5) ? (1.0 / bwSum) : 0.0;

    float srcSatDiv = 0.0;
    float srcHueCorr = 0.0;
    for (int b = 0; b < 12; b++) {
        float wb = bw[b] * invBw;
        bw[b] = wb;
        srcSatDiv += wb * uSrcChroma[b];
        srcHueCorr -= wb * uSrcHue[b];
    }
    if (srcSatDiv > 0.1) {
        float invIsp = clamp(1.0 / (srcSatDiv * uLensChromaScale), 0.68, 1.25);
        chroma *= (1.0 + (invIsp - 1.0) * strengthClamped);
    }
    hueDeg += srcHueCorr * strengthClamped;

    float wShd = pow(1.0 - clamp(okL / 0.52, 0.0, 1.0), 1.4);
    float wHi = pow(clamp((okL - 0.48) / 0.52, 0.0, 1.0), 1.4);
    float wMid = max(0.0, 1.0 - wShd - wHi);
    float wNorm = 1.0 / max(1e-4, wShd + wMid + wHi);
    float zs = wShd * wNorm;
    float zm = wMid * wNorm;
    float zh = wHi * wNorm;

    float tgtHueDelta = 0.0;
    float tgtSatMult = 0.0;
    float tgtLumOff = 0.0;
    for (int b = 0; b < 12; b++) {
        float wb = bw[b];
        if (wb > 0.001) {
            tgtHueDelta += wb * (zs * uShdH[b] + zm * uMidH[b] + zh * uHiH[b]);
            tgtSatMult  += wb * (zs * uShdS[b] + zm * uMidS[b] + zh * uHiS[b]);
            tgtLumOff   += wb * (zs * uShdL[b] + zm * uMidL[b] + zh * uHiL[b]);
        }
    }

    float skinGuardDampen = 1.0 - skinWeight * 0.72;
    float finalHueDeg = hueDeg + tgtHueDelta * uEffStrength * skinGuardDampen;
    float rawTargetSat = (tgtSatMult > 0.05) ? tgtSatMult : 1.0;
    float blendedSat = 1.0 + (rawTargetSat - 1.0) * uEffStrength * (1.0 - skinWeight * 0.55);
    float skinHealthyScale = 1.0 + (uSrcSkinChromaInv - 1.0) * skinWeight * 0.5;
    chroma = clamp(chroma * blendedSat * skinHealthyScale, 0.0, 0.34);

    float lNorm = clamp(okL, 0.0, 1.0);
    lNorm = clamp(lNorm - uHdrDeFlatten * (1.0 - lNorm) * lNorm * 1.8, 0.0, 1.0);
    float chromaPresence = clamp(chroma / 0.14, 0.0, 1.2);
    float skinLumDampen = (uIsMono == 1) ? 1.0 : (1.0 - skinWeight * 0.45);
    lNorm = clamp(lNorm + tgtLumOff * chromaPresence * uEffStrength * skinLumDampen, 0.0, 1.0);

    float effToe = uShadowToe * uEffStrength;
    if (effToe > 0.001 && lNorm < 0.55) {
        float tToe = lNorm / 0.55;
        lNorm = pow(tToe, 1.0 + effToe * 0.85) * 0.55;
    }
    float effGamma = 1.0 + (uMidtoneGamma - 1.0) * uEffStrength;
    lNorm = pow(max(lNorm, 0.0), effGamma);

    if (lNorm > 0.68) {
        float ex = (lNorm - 0.68) / 0.32;
        float comp = uHighlightShoulder * strengthClamped;
        float rolled = (ex / (1.0 + comp * ex * 0.95)) * (1.0 + comp * 0.88);
        lNorm = 0.68 + min(rolled, 1.0) * 0.32;
    }

    float floorLift = uBlackFloorLift * strengthClamped;
    okL = clamp(floorLift + lNorm * (1.0 - floorLift), 0.0, 1.0);

    float splitA = (zs * uSplitTints.x + zh * uSplitTints.z) * uEffStrength;
    float splitB = (zs * uSplitTints.y + zh * uSplitTints.w) * uEffStrength;
    float okA;
    float okB;
    if (uIsMono == 1) {
        okA = splitA;
        okB = splitB;
    } else {
        float rad = finalHueDeg * (PI / 180.0);
        okA = chroma * cos(rad) + splitA * (1.0 - skinWeight * 0.65);
        okB = chroma * sin(rad) + splitB * (1.0 - skinWeight * 0.65);
    }

    // Stage 6: Resolution-Invariant Spatially Correlated Micro-Texture + Micro-Variance Deficit Restoration
    if (uEffGrain > 0.02) {
        float lumEnv;
        if (uTextureMode == 4) {
            lumEnv = clamp(3.6 * okL * (1.0 - okL), 0.06, 0.88) * (1.0 - skinWeight * 0.28);
        } else if (uTextureMode == 5) {
            lumEnv = min(1.08, clamp(4.1 * okL * (1.0 - okL), 0.10, 1.0) * (1.0 + zs * 0.18));
        } else {
            lumEnv = clamp(4.0 * okL * (1.0 - okL), 0.08, 1.0);
        }
        float antiPlastic = 1.0 + uAntiPlasticFactor * (zs + zm * 0.5);
        float gVal = correlatedGrain(globalPx);
        okL = clamp(okL + gVal * uEffGrain * 0.082 * lumEnv * antiPlastic, 0.0, 1.0);
    }

    vec3 outLin = oklabToLinearRgb(vec3(okL, okA, okB));
    float dither = (float((int(globalPx.x) * 13 + int(globalPx.y) * 37) & 7) - 3.5) / 2048.0;
    vec3 outSrgb = vec3(
        linearToSrgb(outLin.r + dither),
        linearToSrgb(outLin.g + dither),
        linearToSrgb(outLin.b + dither)
    );
    fragColor = vec4(outSrgb, 1.0);
}
"""
}
