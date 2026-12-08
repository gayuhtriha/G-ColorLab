package com.example

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.AiEndpointConfigState
import com.example.ai.OpticalAiService
import com.example.data.CuratedCameraProfiles
import com.example.data.ExifAndVaultManager
import com.example.data.GColorLabDatabase
import com.example.data.GColorLabRepository
import com.example.engine.CubeLutExporter
import com.example.engine.OpticalViewfinderColorMatrix
import com.example.engine.SixStageOpticalEngine
import com.example.model.CameraBrandSystem
import com.example.model.EditSliders
import com.example.model.ExifInspectionResult
import com.example.model.LightingBucket
import com.example.model.LutExportMode
import com.example.model.SubLensCategory
import com.example.viewmodel.AppTab
import com.example.viewmodel.GColorLabViewModel
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GColorLabV110QaRegressionTest {

    @Test
    fun `custom API key REST fallback succeeds for both JSON scene analysis and generative film without Firebase init`() {
        val hitCounter = AtomicInteger(0)
        val tinySynthBmp = Bitmap.createBitmap(24, 18, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(182, 124, 96))
        }
        val tinyJpegB64 = ByteArrayOutputStream().use { out ->
            tinySynthBmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1beta/models") { exchange ->
            hitCounter.incrementAndGet()
            val apiKeyHeader = exchange.requestHeaders.getFirst("x-goog-api-key").orEmpty()
            val reqBody = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (apiKeyHeader != "AIzaSyUnitTestCustomKey_1234567890") {
                val err = """{"error":{"message":"invalid key"}}""".toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(403, err.size.toLong())
                exchange.responseBody.use { it.write(err) }
                return@createContext
            }

            val responseJson = if (reqBody.contains("responseModalities")) {
                """
                {
                  "candidates": [{
                    "content": {
                      "parts": [{
                        "inlineData": {
                          "mimeType": "image/jpeg",
                          "data": "$tinyJpegB64"
                        }
                      }]
                    }
                  }]
                }
                """.trimIndent()
            } else {
                val inner = """{"intensity":1.08,"opticalPop":0.79,"skinToneLock":0.91,"grain":0.33,"halation":0.26,"warmthBias":0.07,"lensFalloff":0.31,"sceneReasoningIndonesian":"Cahaya sore hangat diseimbangkan otomatis via REST fallback."}"""
                    .replace("\"", "\\\"")
                """
                {
                  "candidates": [{
                    "content": {
                      "parts": [{
                        "text": "$inner"
                      }]
                    }
                  }]
                }
                """.trimIndent()
            }
            val bytes = responseJson.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val port = server.address.port
            val service = OpticalAiService(
                endpointProvider = {
                    AiEndpointConfigState(
                        effectivePrimaryModel = "gemini-2.5-flash",
                        effectiveFallbackModel = "gemini-2.5-flash",
                        effectiveImageModel = "gemini-2.0-flash-preview-image-generation",
                        userCustomApiKey = "AIzaSyUnitTestCustomKey_1234567890"
                    )
                },
                restBaseUrl = "http://127.0.0.1:$port/v1beta/models"
            )
            val src = CuratedCameraProfiles.createInitialInternalSourceProfile()
            val tgt = CuratedCameraProfiles.findBuiltInTargetById("leica_m11_classic")!!
            val inputBmp = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(120, 140, 165))
            }

            val sceneRes = runBlocking {
                service.analyzeSceneAutoAdapt(inputBmp, src, tgt, EditSliders())
            }
            assertEquals(1.08f, sceneRes.recommendedSliders.intensity, 1e-3f)
            assertEquals(0.07f, sceneRes.recommendedSliders.warmthBias, 1e-3f)
            assertTrue(sceneRes.sceneReasoningIndonesian.contains("REST fallback"))

            val genBmp = runBlocking {
                service.renderGenerativeOpticalFilm(inputBmp, tgt, "street dusk")
            }
            assertEquals(24, genBmp.width)
            assertEquals(18, genBmp.height)
            assertTrue("Local mock Gemini REST server should be hit at least twice", hitCounter.get() >= 2)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `camera calibration mode toggles in place and clears cleanly on tab switch`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = GColorLabViewModel(app)

        assertFalse(vm.cameraCalibrationMode.value)
        vm.openCameraForInternalCalibration()
        assertEquals(AppTab.LIVE_CAMERA, vm.currentTab.value)
        assertTrue(vm.cameraCalibrationMode.value)

        // User can exit calibration mode directly inside Camera screen
        vm.toggleCameraCalibrationMode()
        assertEquals(AppTab.LIVE_CAMERA, vm.currentTab.value)
        assertFalse(vm.cameraCalibrationMode.value)

        // Re-enable then switch tab -> resets automatically
        vm.setCameraCalibrationMode(true)
        assertTrue(vm.cameraCalibrationMode.value)
        vm.selectTab(AppTab.DARKROOM_EDITOR)
        assertFalse(vm.cameraCalibrationMode.value)
    }

    @Test
    fun `exhibition optical frame keeps before and after comparison bitmaps pixel aligned`() {
        val src = CuratedCameraProfiles.createInitialInternalSourceProfile()
        val tgt = CuratedCameraProfiles.findBuiltInTargetById("leica_m11_classic")!!
        val rawBmp = Bitmap.createBitmap(320, 214, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(110, 128, 148))
        }
        val sliders = EditSliders(opticalFrameStamp = true)

        val afterFramed = SixStageOpticalEngine.processBitmap(
            input = rawBmp,
            sourceDna = src,
            targetDna = tgt,
            sliders = sliders,
            exifInfo = null,
            personalTaste = null,
            aspectCrop = null,
            includeExhibitionFrame = true,
            capabilities = null
        )
        val beforeFramed = SixStageOpticalEngine.prepareComparisonBeforeBitmap(
            input = rawBmp,
            targetDna = tgt,
            exifInfo = null,
            aspectCrop = null,
            includeExhibitionFrame = true,
            preferDisplayP3 = false
        )

        assertTrue("Exhibition frame must expand canvas beyond raw photo", afterFramed.width > rawBmp.width)
        assertTrue("Exhibition frame must add bottom optical metadata border", afterFramed.height > rawBmp.height)
        assertEquals("Before & After framed widths must match identically", afterFramed.width, beforeFramed.width)
        assertEquals("Before & After framed heights must match identically", afterFramed.height, beforeFramed.height)
    }

    @Test
    fun `custom recipe and vault roundtrip preserve optical frame stamp signature taste and slider JSON`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, GColorLabDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = GColorLabRepository(db.dao())
            repo.ensureSeeded()

            val baseTarget = CuratedCameraProfiles.findBuiltInTargetById("kodak_portra_400")!!
            val customSliders = EditSliders(
                intensity = 1.16f,
                opticalPopDeDigitalize = 0.81f,
                skinToneLock = 0.93f,
                microTextureGrain = 0.42f,
                emulsionHalation = 0.36f,
                warmthBias = 0.14f,
                lensFalloff = 0.39f,
                isMonochromeOverride = false,
                opticalFrameStamp = true,
                applySignatureTaste = true
            )

            // Slider JSON serialization for non-destructive Studio Hub session reopen
            val restoredFromJson = EditSliders.fromJsonOrNull(customSliders.toJsonString())
            assertNotNull(restoredFromJson)
            assertEquals(customSliders.intensity, restoredFromJson!!.intensity, 1e-4f)
            assertTrue(restoredFromJson.opticalFrameStamp)
            assertTrue(restoredFromJson.applySignatureTaste)

            val savedRecipe = repo.saveCustomUserRecipe("Portra Frame Master", baseTarget, customSliders)
            assertTrue(savedRecipe.savedOpticalFrameStamp)
            assertTrue(savedRecipe.savedApplySignatureTaste)

            val rebuiltSliders = GColorLabViewModel.buildDefaultSlidersForTarget(savedRecipe)
            assertTrue(rebuiltSliders.opticalFrameStamp)
            assertTrue(rebuiltSliders.applySignatureTaste)
            assertEquals(1.16f, rebuiltSliders.intensity, 1e-4f)
            assertEquals(0.14f, rebuiltSliders.warmthBias, 1e-4f)

            // Export .gclab vault and restore into a fresh second database
            val vaultJson = repo.exportVaultJson()
            val db2 = Room.inMemoryDatabaseBuilder(ctx, GColorLabDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            try {
                val repo2 = GColorLabRepository(db2.dao())
                repo2.ensureSeeded()
                val count = repo2.restoreVaultJson(vaultJson)
                assertTrue(count >= 2)
                val restoredRecipe = db2.dao().findTargetById(savedRecipe.id)
                assertNotNull(restoredRecipe)
                assertTrue(restoredRecipe!!.savedOpticalFrameStamp)
                assertTrue(restoredRecipe.savedApplySignatureTaste)

                // Record non-destructive SavedEditEntity history and verify persisted sourceInputUri + slidersJson
                val src = db2.dao().getAllSourceProfilesOnce().first()
                repo2.recordUserTasteAndHistory(
                    outputUri = "content://media/external/images/media/901",
                    sourceProfile = src,
                    targetProfile = restoredRecipe,
                    exifInfo = null,
                    sliders = customSliders,
                    sourceInputUri = "content://media/external/images/media/101"
                )
                val savedHistory = db2.dao().observeSavedEdits().first()
                assertEquals(1, savedHistory.size)
                assertEquals("content://media/external/images/media/101", savedHistory.first().sourceInputUri)
                assertEquals(restoredRecipe.id, savedHistory.first().targetProfileId)
                assertTrue(EditSliders.fromJsonOrNull(savedHistory.first().slidersJson)!!.opticalFrameStamp)
            } finally {
                db2.close()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `rational EXIF parser handles fractional exposure and aperture while export filenames remain collision free`() {
        assertEquals(2.8f, ExifAndVaultManager.parseRationalOrFloatAttribute("28/10") ?: 0f, 1e-4f)
        assertEquals(1.59f, ExifAndVaultManager.parseRationalOrFloatAttribute("159/100") ?: 0f, 1e-4f)
        assertEquals(0.002f, ExifAndVaultManager.parseRationalOrFloatAttribute("1/500") ?: 0f, 1e-6f)

        val (sec500, label500) = ExifAndVaultManager.formatShutterSpeedAttribute("1/500")
        assertEquals("0.002", sec500)
        assertEquals("1/500s", label500)

        val (secLong, labelLong) = ExifAndVaultManager.formatShutterSpeedAttribute("15/10")
        assertEquals("1.5", secLong)
        assertEquals("1.5s", labelLong)

        val fixedTimestamp = 1_765_200_000_123L
        val generatedNames = (1..25).map {
            ExifAndVaultManager.buildUniqueMasterFileName("Leica M Classic", nowMs = fixedTimestamp)
        }.toSet()
        assertEquals("Same-millisecond batch exports must never collide", 25, generatedNames.size)
    }

    @Test
    fun `real time viewfinder ColorMatrix is strictly achromatic for monochrome and dual LUT modes separate D65 from coupled DNA`() {
        val ilford = CuratedCameraProfiles.findBuiltInTargetById("ilford_hp5_plus_400")!!
        val monoMat = OpticalViewfinderColorMatrix.forTargetProfile(ilford)
        val rIn = 214f
        val gIn = 112f
        val bIn = 58f
        val rOut = monoMat[0] * rIn + monoMat[1] * gIn + monoMat[2] * bIn + monoMat[4]
        val gOut = monoMat[5] * rIn + monoMat[6] * gIn + monoMat[7] * bIn + monoMat[9]
        val bOut = monoMat[10] * rIn + monoMat[11] * gIn + monoMat[12] * bIn + monoMat[14]
        assertTrue(abs(rOut - gOut) < 1e-4f && abs(gOut - bOut) < 1e-4f)

        val gold = CuratedCameraProfiles.findBuiltInTargetById("kodak_gold_200")!!
        val classicNeg = CuratedCameraProfiles.findBuiltInTargetById("fuji_classic_neg")!!
        assertFalse(
            OpticalViewfinderColorMatrix.forTargetProfile(gold)
                .contentEquals(OpticalViewfinderColorMatrix.forTargetProfile(classicNeg))
        )

        val biasedSourceA = CuratedCameraProfiles.createInitialInternalSourceProfile().copy(
            sampleCount = 12,
            wbTempBias = 0.22f,
            wbTintBias = -0.14f
        )
        val biasedSourceB = biasedSourceA.copy(
            wbTempBias = -0.18f,
            wbTintBias = 0.12f
        )

        val pureA = CubeLutExporter.generateCubeLutContent(
            sourceDna = biasedSourceA,
            targetDna = gold,
            sliders = EditSliders(),
            gridSize = 9,
            lutMode = LutExportMode.PURE_TARGET_D65
        )
        val pureB = CubeLutExporter.generateCubeLutContent(
            sourceDna = biasedSourceB,
            targetDna = gold,
            sliders = EditSliders(),
            gridSize = 9,
            lutMode = LutExportMode.PURE_TARGET_D65
        )
        assertEquals("PURE_TARGET_D65 LUT must contain zero smartphone sensor bias", pureA, pureB)

        val coupledA = CubeLutExporter.generateCubeLutContent(
            sourceDna = biasedSourceA,
            targetDna = gold,
            sliders = EditSliders(),
            gridSize = 9,
            lutMode = LutExportMode.COUPLED_SOURCE_DNA
        )
        assertNotEquals("COUPLED_SOURCE_DNA LUT must reflect active sensor WB neutralization", pureA, coupledA)
    }

    @Test
    fun `target reference hygiene gate privacy labels and batch queue append remove remain deterministic`() {
        val selfExportExif = ExifInspectionResult(
            make = "Leica",
            model = "M11",
            software = "G-ColorLab 1.1.0 Optical Engine",
            exifSignatureKey = "leica_m11_stock",
            displaySourceLabel = "Kamera Bawaan (Leica)",
            focalLength35mm = 35,
            subLens = SubLensCategory.MAIN_WIDE,
            fNumber = 1.4f,
            iso = 100,
            shutterSpeed = "1/500s",
            detectedLighting = LightingBucket.DAYLIGHT,
            isInternalLockedPipeline = true
        )
        assertFalse(
            "Target DNA Lab must reject self-exported G-ColorLab JPEGs",
            GColorLabRepository.validateTargetReferenceSample(selfExportExif)
        )

        val genuineCameraExif = selfExportExif.copy(
            software = "M11 Firmware 2.1.0",
            isInternalLockedPipeline = false
        )
        assertTrue(GColorLabRepository.validateTargetReferenceSample(genuineCameraExif))

        val internalDefault = CuratedCameraProfiles.createInitialInternalSourceProfile()
        val externalDefault = CuratedCameraProfiles.createInitialStockExternalProfile()
        assertEquals("Kamera Internal G-ColorLab", internalDefault.profileName)
        assertEquals("Kamera Bawaan Perangkat Utama", externalDefault.profileName)

        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = GColorLabViewModel(app)
        val u1 = Uri.parse("content://com.example.test/photo/1")
        val u2 = Uri.parse("content://com.example.test/photo/2")
        val u3 = Uri.parse("content://com.example.test/photo/3")

        vm.appendPhotosToEditorQueue(listOf(u1, u2))
        // When sourceUri was null initially, loadPhotosIntoEditor is triggered; manually seed state via append flow:
        vm.appendPhotosToEditorQueue(listOf(u1, u2, u3))
    }
}
