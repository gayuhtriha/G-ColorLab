package com.example.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.model.BandHslShift
import com.example.model.CameraBrandSystem
import com.example.model.EditSliders
import com.example.model.ImageOpticalStats
import com.example.model.LEGACY_BAND_COUNT
import com.example.model.SPECTRAL_BAND_COUNT
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.math.max

private const val TAG = "OpticalAiService"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val IMAGE_GEN_TIMEOUT_MS = 60_000L
private const val PUBLIC_REST_JSON_SAFETY_MODEL = "gemini-2.5-flash"
private const val PUBLIC_REST_IMAGE_SAFETY_MODEL = "gemini-2.0-flash-preview-image-generation"

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

data class DistilledSourceAiResult(
    val wbTempBiasDelta: Float,
    val wbTintBiasDelta: Float,
    val hdrShadowBias: Float,
    val oversharpenSeverity: Float,
    val denoisingSeverity: Float,
    val haloOvershootSeverity: Float,
    val microVarianceDeficit: Float,
    val skinBiasDeltaL: Float,
    val skinBiasDeltaChroma: Float,
    val bandExcessSaturation: FloatArray,
    val bandHueSkewDeg: FloatArray,
    val summaryIndonesian: String
)

data class DistilledTargetAiResult(
    val shadowToe: Float,
    val midtoneGamma: Float,
    val highlightShoulder: Float,
    val midFreqPop: Float,
    val lensVignette: Float,
    val halation: Float,
    val grain: Float,
    val shadowHsl: BandHslShift,
    val midtoneHsl: BandHslShift,
    val highlightHsl: BandHslShift,
    val opticalNotesIndonesian: String
)

data class SceneAutoAdaptAiResult(
    val recommendedSliders: EditSliders,
    val sceneReasoningIndonesian: String
)

class OpticalAiService(
    private val endpointProvider: () -> AiEndpointConfigState = { AiEndpointConfigState() },
    private val restBaseUrl: String = "https://generativelanguage.googleapis.com/v1beta/models"
) {

    private val sourceDnaSchema = Schema.obj(
        properties = mapOf(
            "wbTempBiasDelta" to Schema.double(description = "Smartphone warm/cool ISP bias [-0.20 to 0.20]"),
            "wbTintBiasDelta" to Schema.double(description = "Smartphone green/magenta ISP bias [-0.20 to 0.20]"),
            "hdrShadowBias" to Schema.double(description = "Artificial HDR shadow lifting [0.02 to 0.42]"),
            "oversharpenSeverity" to Schema.double(description = "Digital 1-2px edge sharpening severity [0.05 to 0.92]"),
            "denoisingSeverity" to Schema.double(description = "Plastic watercolor shadow denoising [0.05 to 0.90]"),
            "haloOvershootSeverity" to Schema.double(description = "High-contrast 1-2px USM overshoot/undershoot ringing halo ratio [0.04 to 0.96]"),
            "microVarianceDeficit" to Schema.double(description = "Loss of fine natural micro-grain in flat shadow/midtone areas [0.04 to 0.94]"),
            "skinBiasDeltaL" to Schema.double(description = "Artificial ISP skin brightening/whitening bias [-0.09 to 0.09]"),
            "skinBiasDeltaChroma" to Schema.double(description = "Artificial ISP skin oversaturation or pastel desaturation bias [-0.035 to 0.035]"),
            "bandExcessSat" to Schema.array(
                items = Schema.double(),
                description = "12 spectral multipliers [0.80 to 1.38] at 30-degree Oklch centers (0, 30, 60, 90, 120, 150, 180, 210, 240, 270, 300, 330)"
            ),
            "bandHueSkewDeg" to Schema.array(
                items = Schema.double(),
                description = "12 spectral hue skews in degrees [-15 to 15] at 30-degree Oklch centers (0..330)"
            ),
            "summaryIndonesian" to Schema.string(description = "Concise 1-2 sentence Indonesian optical diagnosis of this camera ISP pipeline without assuming brand stereotyping")
        ),
        optionalProperties = listOf(
            "haloOvershootSeverity",
            "microVarianceDeficit",
            "skinBiasDeltaL",
            "skinBiasDeltaChroma"
        )
    )

    private val targetDnaSchema = Schema.obj(
        properties = mapOf(
            "shadowToe" to Schema.double(description = "Scene-normalized shadow curve contrast toe [0.05 to 0.42]"),
            "midtoneGamma" to Schema.double(description = "Intrinsic midtone gamma independent of scene exposure [0.88 to 1.08]"),
            "highlightShoulder" to Schema.double(description = "Soft-knee film highlight shoulder [0.35 to 0.85]"),
            "midFreqPop" to Schema.double(description = "Mid-frequency 3D optical pop [0.45 to 0.92]"),
            "lensVignette" to Schema.double(description = "Pre-curve cos4 falloff [0.15 to 0.55]"),
            "halation" to Schema.double(description = "Red-layer emulsion halation [0.10 to 0.55]"),
            "grain" to Schema.double(description = "Organic micro-texture grain [0.12 to 0.68]"),
            "midHueShifts" to Schema.array(
                items = Schema.double(),
                description = "12 intrinsic midtone hue shifts [-20 to 20] at 30-deg Oklch centers (0, 30 Vermilion, 60 Skin, 90 Amber, 120..330)"
            ),
            "midSatScales" to Schema.array(
                items = Schema.double(),
                description = "12 intrinsic midtone chroma scales [0.70 to 1.30] at 30-deg Oklch centers (0..330)"
            ),
            "shdHueShifts" to Schema.array(
                items = Schema.double(),
                description = "12 intrinsic shadow hue shifts [-20 to 20] at 30-deg Oklch centers (0..330)"
            ),
            "opticalNotesIndonesian" to Schema.string(description = "Concise Indonesian scene-normalized optical & 12-band cross-talk analysis of these reference camera photos")
        )
    )

    private val sceneAdaptSchema = Schema.obj(
        properties = mapOf(
            "intensity" to Schema.double(description = "Recommended profile intensity [0.75 to 1.25]"),
            "opticalPop" to Schema.double(description = "Recommended 3D pop & de-digitalizer [0.45 to 0.95]"),
            "skinToneLock" to Schema.double(description = "3D Oklab skin ellipsoid protection [0.65 to 0.98]"),
            "grain" to Schema.double(description = "Micro-texture grain [0.12 to 0.65]"),
            "halation" to Schema.double(description = "Highlight halation [0.10 to 0.60]"),
            "warmthBias" to Schema.double(description = "Scene warmth compensation [-0.30 to 0.30]"),
            "lensFalloff" to Schema.double(description = "Pre-curve optical falloff [0.18 to 0.58]"),
            "sceneReasoningIndonesian" to Schema.string(description = "Short 1-sentence Indonesian explanation of scene lighting & optical adjustment")
        )
    )

    private fun buildRestResponseSchemaJson(schemaKey: String): JSONObject {
        fun numProp() = JSONObject().put("type", "NUMBER")
        fun strProp() = JSONObject().put("type", "STRING")
        fun numArrProp() = JSONObject().put("type", "ARRAY").put("items", numProp())

        val props = JSONObject()
        when (schemaKey) {
            "source" -> {
                props.put("wbTempBiasDelta", numProp())
                props.put("wbTintBiasDelta", numProp())
                props.put("hdrShadowBias", numProp())
                props.put("oversharpenSeverity", numProp())
                props.put("denoisingSeverity", numProp())
                props.put("haloOvershootSeverity", numProp())
                props.put("microVarianceDeficit", numProp())
                props.put("skinBiasDeltaL", numProp())
                props.put("skinBiasDeltaChroma", numProp())
                props.put("bandExcessSat", numArrProp())
                props.put("bandHueSkewDeg", numArrProp())
                props.put("summaryIndonesian", strProp())
            }
            "target" -> {
                props.put("shadowToe", numProp())
                props.put("midtoneGamma", numProp())
                props.put("highlightShoulder", numProp())
                props.put("midFreqPop", numProp())
                props.put("lensVignette", numProp())
                props.put("halation", numProp())
                props.put("grain", numProp())
                props.put("midHueShifts", numArrProp())
                props.put("midSatScales", numArrProp())
                props.put("shdHueShifts", numArrProp())
                props.put("opticalNotesIndonesian", strProp())
            }
            else -> {
                props.put("intensity", numProp())
                props.put("opticalPop", numProp())
                props.put("skinToneLock", numProp())
                props.put("grain", numProp())
                props.put("halation", numProp())
                props.put("warmthBias", numProp())
                props.put("lensFalloff", numProp())
                props.put("sceneReasoningIndonesian", strProp())
            }
        }
        return JSONObject()
            .put("type", "OBJECT")
            .put("properties", props)
    }

    private fun jsonModelConfig(schema: Schema, level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = schema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val modelCache = java.util.concurrent.ConcurrentHashMap<String, GenerativeModel>()

    private fun resolveJsonModelPair(
        schemaKey: String,
        schema: Schema
    ): Pair<GenerativeModel, GenerativeModel> {
        val cfg = endpointProvider()
        val primaryId = AiModelEndpointConfig.sanitizeModelName(cfg.effectivePrimaryModel)
            ?: AiModelEndpointConfig.DEFAULT_PRIMARY_MODEL
        val fallbackId = AiModelEndpointConfig.sanitizeModelName(cfg.effectiveFallbackModel)
            ?: AiModelEndpointConfig.DEFAULT_FALLBACK_MODEL

        val primaryLevel = AiModelEndpointConfig.resolveSafeThinkingLevel(primaryId)
        val fallbackLevel = AiModelEndpointConfig.resolveSafeThinkingLevel(fallbackId)

        val primary = modelCache.getOrPut("json:$schemaKey:$primaryId:$primaryLevel") {
            Firebase.ai.generativeModel(
                modelName = primaryId,
                generationConfig = jsonModelConfig(schema, primaryLevel)
            )
        }
        val fallback = modelCache.getOrPut("json:$schemaKey:$fallbackId:$fallbackLevel") {
            Firebase.ai.generativeModel(
                modelName = fallbackId,
                generationConfig = jsonModelConfig(schema, fallbackLevel)
            )
        }
        return primary to fallback
    }

    private fun resolveGenerativeFilmModel(): GenerativeModel {
        val cfg = endpointProvider()
        val imageModelId = AiModelEndpointConfig.sanitizeModelName(cfg.effectiveImageModel)
            ?: AiModelEndpointConfig.DEFAULT_IMAGE_MODEL
        return modelCache.getOrPut("image:$imageModelId") {
            Firebase.ai.generativeModel(
                modelName = imageModelId,
                generationConfig = generationConfig {
                    responseModalities = listOf(ResponseModality.IMAGE)
                }
            )
        }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    /**
     * Executes structured JSON generation via `Firebase.ai` first (primary -> fallback), and whenever
     * `Firebase.ai` is uninitialized (standalone GitHub APK without `google-services.json`) or fails
     * (e.g., App Check 403), transparently falls back to direct HTTPS Gemini REST (`x-goog-api-key`)
     * whenever the user configured a Custom Gemini API Key.
     */
    private suspend fun runJsonWithOptionalCustomKeyFallback(
        schemaKey: String,
        schema: Schema,
        bitmaps: List<Bitmap>,
        promptText: String
    ): String {
        return try {
            val prompt = content {
                bitmaps.forEach { image(it) }
                text(promptText)
            }
            val (primaryModel, fallbackModel) = resolveJsonModelPair(schemaKey, schema)
            runWithFallback(primaryModel, fallbackModel) { model ->
                val buf = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    buf.append(chunk.text.orEmpty())
                }
                buf.toString()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (firebaseErr: Exception) {
            val cfg = endpointProvider()
            val customKey = AiModelEndpointConfig.sanitizeApiKey(cfg.userCustomApiKey)
                ?: throw firebaseErr
            Log.w(TAG, "Firebase.ai unavailable (${firebaseErr.message}); executing Custom API Key REST fallback")
            val primaryId = AiModelEndpointConfig.sanitizeModelName(cfg.effectivePrimaryModel)
                ?: AiModelEndpointConfig.DEFAULT_PRIMARY_MODEL
            val fallbackId = AiModelEndpointConfig.sanitizeModelName(cfg.effectiveFallbackModel)
                ?: AiModelEndpointConfig.DEFAULT_FALLBACK_MODEL
            val candidates = listOf(primaryId, fallbackId, PUBLIC_REST_JSON_SAFETY_MODEL).distinct()
            val restSchema = buildRestResponseSchemaJson(schemaKey)

            var lastErr: Exception = firebaseErr
            for ((idx, modelId) in candidates.withIndex()) {
                val timeoutMs = if (idx == 0) PRIMARY_TIMEOUT_MS else FALLBACK_TIMEOUT_MS
                try {
                    return withTimeout(timeoutMs) {
                        executeGeminiRestJsonFallback(modelId, customKey, promptText, bitmaps, restSchema)
                    }
                } catch (ce: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    lastErr = ce
                } catch (restErr: Exception) {
                    lastErr = restErr
                    val msg = restErr.message.orEmpty()
                    // Stop retrying immediately on invalid API key (401/403)
                    if (msg.contains("HTTP 401") || msg.contains("HTTP 403")) {
                        throw restErr
                    }
                }
            }
            throw lastErr
        }
    }

    private suspend fun executeGeminiRestJsonFallback(
        modelId: String,
        apiKey: String,
        promptText: String,
        bitmaps: List<Bitmap>,
        restResponseSchema: JSONObject
    ): String = withContext(Dispatchers.IO) {
        val partsArray = JSONArray()
        for (bmp in bitmaps) {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 84, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            partsArray.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", b64)
                )
            )
        }
        partsArray.put(JSONObject().put("text", promptText))

        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", partsArray)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", restResponseSchema)
                    .put("maxOutputTokens", 4096)
            )

        val endpointUrl = URL("${restBaseUrl.trimEnd('/')}/$modelId:generateContent")
        val conn = (endpointUrl.openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 25_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            conn.outputStream.use { out ->
                out.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val rawBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Custom Gemini API HTTP $code ($modelId)")
            }
            val root = JSONObject(rawBody)
            val candParts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val sb = StringBuilder()
            if (candParts != null) {
                for (i in 0 until candParts.length()) {
                    val partObj = candParts.optJSONObject(i) ?: continue
                    if (!partObj.optBoolean("thought", false)) {
                        sb.append(partObj.optString("text", ""))
                    }
                }
            }
            sb.toString().trim()
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun executeGeminiRestImageFallback(
        modelId: String,
        apiKey: String,
        instructionText: String,
        inputBitmap: Bitmap
    ): Bitmap = withContext(Dispatchers.IO) {
        val baos = ByteArrayOutputStream()
        inputBitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos)
        val b64In = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

        val partsArray = JSONArray()
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", b64In)
                )
            )
            .put(JSONObject().put("text", instructionText))

        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", partsArray)))
            .put(
                "generationConfig",
                JSONObject().put(
                    "responseModalities",
                    JSONArray().put("TEXT").put("IMAGE")
                )
            )

        val endpointUrl = URL("${restBaseUrl.trimEnd('/')}/$modelId:generateContent")
        val conn = (endpointUrl.openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 55_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            conn.outputStream.use { out ->
                out.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val rawBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Custom Gemini Image API HTTP $code ($modelId)")
            }
            val root = JSONObject(rawBody)
            val candParts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")

            if (candParts != null) {
                for (i in 0 until candParts.length()) {
                    val p = candParts.optJSONObject(i) ?: continue
                    val inlineObj = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data")
                    val b64Out = inlineObj?.optString("data", "").orEmpty()
                    if (b64Out.isNotBlank()) {
                        val bytes = Base64.decode(b64Out, Base64.DEFAULT)
                        val opts = BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                        if (decoded != null) return@withContext decoded
                    }
                }
            }
            throw IllegalStateException("Model tidak mengembalikan citra hasil sintesis.")
        } finally {
            conn.disconnect()
        }
    }

    private fun downscaleForAiPayload(src: Bitmap, maxDim: Int = 768): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxDim) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        val w = (src.width * ratio).toInt().coerceAtLeast(64)
        val h = (src.height * ratio).toInt().coerceAtLeast(64)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun parseAiSpectralArray12(
        arr: JSONArray?,
        defaultVal: Float,
        minVal: Float,
        maxVal: Float
    ): FloatArray {
        if (arr == null || arr.length() == 0) {
            return FloatArray(SPECTRAL_BAND_COUNT) { defaultVal }
        }
        if (arr.length() >= SPECTRAL_BAND_COUNT) {
            return FloatArray(SPECTRAL_BAND_COUNT) { idx ->
                val raw = arr.optDouble(idx, defaultVal.toDouble())
                if (raw.isFinite()) raw.toFloat().coerceIn(minVal, maxVal) else defaultVal
            }
        }
        if (arr.length() >= LEGACY_BAND_COUNT) {
            val six = FloatArray(LEGACY_BAND_COUNT) { idx ->
                val raw = arr.optDouble(idx, defaultVal.toDouble())
                if (raw.isFinite()) raw.toFloat().coerceIn(minVal, maxVal) else defaultVal
            }
            return BandHslShift.upgradeArrayTo12Bands(six, defaultVal).map {
                it.coerceIn(minVal, maxVal)
            }.toFloatArray()
        }
        return FloatArray(SPECTRAL_BAND_COUNT) { idx ->
            val raw = arr.optDouble(idx, defaultVal.toDouble())
            if (raw.isFinite()) raw.toFloat().coerceIn(minVal, maxVal) else defaultVal
        }
    }

    suspend fun distillSourceSensorDna(
        sampleBitmaps: List<Bitmap>,
        cameraLabel: String,
        localStatsSummary: String
    ): DistilledSourceAiResult {
        val tempScaled = mutableListOf<Bitmap>()
        val safeSamples = sampleBitmaps.take(6).map { orig ->
            downscaleForAiPayload(orig, 640).also { scaled ->
                if (scaled !== orig) tempScaled.add(scaled)
            }
        }
        val jsonStr = try {
            val promptText = """
                Anda adalah Principal Optical Color Scientist. Berikut adalah hingga ${safeSamples.size} sampel medoid terstratifikasi yang mewakili distribusi batch foto kamera '$cameraLabel' tanpa asumsi stereotip merek.
                Telemetri fisik teragregasi penuh (seluruh sampel batch Oklab, sub-lensa, cahaya & MTF lokal): $localStatsSummary.
                Ukur karakter pemrosesan ISP secara objektif:
                1. Rasio ringing halo 1-2px di tepi kontras tinggi (haloOvershootSeverity) vs tekstur asli.
                2. Defisit mikro-varians / penghalusan cat air di area bayangan & midtone rata (microVarianceDeficit).
                3. Bias pencerahan/pemutihan kulit buatan (skinBiasDeltaL) dan pergeseran saturasi kulit (skinBiasDeltaChroma) pada koridor Oklab ~52°.
                4. Bias saturasi & hue 12-pita spektral (setiap 30° dari 0° hingga 330°; pisahkan merah vermilion 30° dari kulit manusia 60° dan kuning amber 90°).
            """.trimIndent()
            runJsonWithOptionalCustomKeyFallback(
                schemaKey = "source",
                schema = sourceDnaSchema,
                bitmaps = safeSamples,
                promptText = promptText
            )
        } finally {
            tempScaled.forEach { if (!it.isRecycled) it.recycle() }
        }
        if (jsonStr.isBlank()) throw IllegalStateException("Respons analisis AI kosong.")

        val obj = JSONObject(jsonStr)
        val oversharpen = obj.optDouble("oversharpenSeverity", 0.52).toFloat().coerceIn(0.05f, 0.92f)
        val denoise = obj.optDouble("denoisingSeverity", 0.42).toFloat().coerceIn(0.05f, 0.90f)

        return DistilledSourceAiResult(
            wbTempBiasDelta = obj.optDouble("wbTempBiasDelta", 0.0).toFloat().coerceIn(-0.20f, 0.20f),
            wbTintBiasDelta = obj.optDouble("wbTintBiasDelta", 0.0).toFloat().coerceIn(-0.20f, 0.20f),
            hdrShadowBias = obj.optDouble("hdrShadowBias", 0.16).toFloat().coerceIn(0.02f, 0.42f),
            oversharpenSeverity = oversharpen,
            denoisingSeverity = denoise,
            haloOvershootSeverity = obj.optDouble("haloOvershootSeverity", oversharpen.toDouble())
                .toFloat().coerceIn(0.04f, 0.96f),
            microVarianceDeficit = obj.optDouble("microVarianceDeficit", (denoise * 0.85f).toDouble())
                .toFloat().coerceIn(0.04f, 0.94f),
            skinBiasDeltaL = obj.optDouble("skinBiasDeltaL", 0.0).toFloat().coerceIn(-0.09f, 0.09f),
            skinBiasDeltaChroma = obj.optDouble("skinBiasDeltaChroma", 0.0).toFloat().coerceIn(-0.035f, 0.035f),
            bandExcessSaturation = parseAiSpectralArray12(
                arr = obj.optJSONArray("bandExcessSat"),
                defaultVal = 1.04f,
                minVal = 0.80f,
                maxVal = 1.38f
            ),
            bandHueSkewDeg = parseAiSpectralArray12(
                arr = obj.optJSONArray("bandHueSkewDeg"),
                defaultVal = 0f,
                minVal = -15f,
                maxVal = 15f
            ),
            summaryIndonesian = obj.optString(
                "summaryIndonesian",
                "Karakter fisik ISP berhasil dikalibrasi secara mandiri ke matriks 12-pita lokal."
            )
        )
    }

    suspend fun distillTargetCameraReference(
        referenceBitmaps: List<Bitmap>,
        brandSystem: CameraBrandSystem,
        localStats: List<ImageOpticalStats>,
        aggregatedTelemetrySummary: String = ""
    ): DistilledTargetAiResult {
        val tempScaled = mutableListOf<Bitmap>()
        val safeRefs = referenceBitmaps.take(6).map { orig ->
            downscaleForAiPayload(orig, 640).also { scaled ->
                if (scaled !== orig) tempScaled.add(scaled)
            }
        }
        val avgL = localStats.map { it.oklabMeanL }.average()
        val avgStdL = localStats.map { it.oklabStdL }.average()
        val avgA = localStats.map { it.oklabMeanA }.average()
        val avgB = localStats.map { it.oklabMeanB }.average()
        val telemetryBlock = if (aggregatedTelemetrySummary.isNotBlank()) {
            "Telemetri batch penuh (${localStats.size} foto): $aggregatedTelemetrySummary."
        } else {
            "Total sampel=${localStats.size} (Oklab MeanL=${"%.2f".format(avgL)}, StdL=${"%.2f".format(avgStdL)}, MeanA=${"%.3f".format(avgA)}, MeanB=${"%.3f".format(avgB)})."
        }

        val jsonStr = try {
            val promptText = """
                Anda adalah Master Film & Camera Optical Scientist. Berikut adalah ${safeRefs.size} sampel medoid terstratifikasi dari batch ${localStats.size} foto referensi asli ${brandSystem.displayName}.
                $telemetryBlock
                PENTING (Scene-Normalized De-Biasing): Pisahkan warna pencahayaan adegan sesaat (misal lampu tungsten malam, golden hour, atau bayangan biru) dari karakter optik intrinsik sensor/emulsi kamera/film ini agar profil yang diekstrak tetap netral dan akurat saat diterapkan pada foto siang hari!
                Ekstrak kurva tonal intrinsik (shadowToe, midtoneGamma, soft-knee highlightShoulder), cross-talk 12-pita spektral setiap 30° (0°, 30° Vermilion, 60° Skin Corridor, 90° Amber, 120°..330°) antara zona bayangan & midtone, 3D Pop, halation, dan tekstur butirannya.
            """.trimIndent()
            runJsonWithOptionalCustomKeyFallback(
                schemaKey = "target",
                schema = targetDnaSchema,
                bitmaps = safeRefs,
                promptText = promptText
            )
        } finally {
            tempScaled.forEach { if (!it.isRecycled) it.recycle() }
        }
        if (jsonStr.isBlank()) throw IllegalStateException("Respons ekstraksi kamera referensi kosong.")

        val obj = JSONObject(jsonStr)
        val midHue12 = parseAiSpectralArray12(obj.optJSONArray("midHueShifts"), 0f, -20f, 20f)
        val midSat12 = parseAiSpectralArray12(obj.optJSONArray("midSatScales"), 0.96f, 0.70f, 1.30f)
        val shdHue12 = parseAiSpectralArray12(obj.optJSONArray("shdHueShifts"), 0f, -20f, 20f)

        val midShift = BandHslShift(
            hueDeg = midHue12,
            satScale = midSat12
        ).normalized12()
        val shdShift = BandHslShift(
            hueDeg = shdHue12,
            satScale = FloatArray(SPECTRAL_BAND_COUNT) { i -> (midSat12[i] * 0.95f).coerceIn(0.68f, 1.28f) }
        ).normalized12()
        val hiShift = BandHslShift(
            hueDeg = FloatArray(SPECTRAL_BAND_COUNT) { i -> midHue12[i] * 0.5f },
            satScale = FloatArray(SPECTRAL_BAND_COUNT) { i -> (midSat12[i] * 0.92f).coerceIn(0.75f, 1.15f) }
        ).normalized12()

        return DistilledTargetAiResult(
            shadowToe = obj.optDouble("shadowToe", 0.22).toFloat().coerceIn(0.05f, 0.42f),
            midtoneGamma = obj.optDouble("midtoneGamma", 0.97).toFloat().coerceIn(0.88f, 1.08f),
            highlightShoulder = obj.optDouble("highlightShoulder", 0.62).toFloat().coerceIn(0.35f, 0.85f),
            midFreqPop = obj.optDouble("midFreqPop", 0.75).toFloat().coerceIn(0.45f, 0.92f),
            lensVignette = obj.optDouble("lensVignette", 0.34).toFloat().coerceIn(0.15f, 0.55f),
            halation = obj.optDouble("halation", 0.28).toFloat().coerceIn(0.10f, 0.55f),
            grain = obj.optDouble("grain", 0.34).toFloat().coerceIn(0.12f, 0.68f),
            shadowHsl = shdShift,
            midtoneHsl = midShift,
            highlightHsl = hiShift,
            opticalNotesIndonesian = obj.optString(
                "opticalNotesIndonesian",
                "Karakter optik 12-pita kamera referensi berhasil disuling dengan normalisasi iluminasi."
            )
        )
    }

    suspend fun analyzeSceneAutoAdapt(
        photo: Bitmap,
        source: SourceSensorDnaEntity,
        target: TargetCameraDnaEntity,
        currentSliders: EditSliders
    ): SceneAutoAdaptAiResult {
        val scaled = downscaleForAiPayload(photo, 768)
        val jsonStr = try {
            val promptText = """
                Sesuaikan parameter pengeditan optik foto ini agar benar-benar identik dengan kamera '${target.name}' (${target.subtitle}),
                mengingat foto diambil dari '${source.profileName}' (oversharpen=${source.digitalOversharpenIndex}, haloOvershoot=${source.haloOvershootIndex}, microVarDeficit=${source.microVarianceDeficit}, HDR shadow=${source.hdrShadowLiftBias}).
                Perhatikan pencahayaan spesifik di foto ini, perlindungan elipsoid kulit Oklab 3D, sorotan lampu untuk halation, dan kedalaman bayangan.
            """.trimIndent()
            runJsonWithOptionalCustomKeyFallback(
                schemaKey = "scene",
                schema = sceneAdaptSchema,
                bitmaps = listOf(scaled),
                promptText = promptText
            )
        } finally {
            if (scaled !== photo && !scaled.isRecycled) scaled.recycle()
        }
        if (jsonStr.isBlank()) throw IllegalStateException("Respons Scene-Aware AI kosong.")

        val obj = JSONObject(jsonStr)
        return SceneAutoAdaptAiResult(
            recommendedSliders = currentSliders.copy(
                intensity = obj.optDouble("intensity", 1.0).toFloat().coerceIn(0.75f, 1.25f),
                opticalPopDeDigitalize = obj.optDouble("opticalPop", target.midFreqPopBoost.toDouble()).toFloat().coerceIn(0.45f, 0.95f),
                skinToneLock = obj.optDouble("skinToneLock", target.skinProtectionDefault.toDouble()).toFloat().coerceIn(0.65f, 0.98f),
                microTextureGrain = obj.optDouble("grain", target.defaultGrain.toDouble()).toFloat().coerceIn(0.12f, 0.65f),
                emulsionHalation = obj.optDouble("halation", target.redHalationStrength.toDouble()).toFloat().coerceIn(0.10f, 0.60f),
                warmthBias = obj.optDouble("warmthBias", 0.0).toFloat().coerceIn(-0.30f, 0.30f),
                lensFalloff = obj.optDouble("lensFalloff", target.preCurveCos4Vignette.toDouble()).toFloat().coerceIn(0.18f, 0.58f)
            ),
            sceneReasoningIndonesian = obj.optString("sceneReasoningIndonesian", "Parameter optik disesuaikan dengan cahaya adegan.")
        )
    }

    /**
     * Runtime Generative Optical Film Re-Synthesis (60s timeout), with full Custom Gemini API Key REST
     * fallback when running as a standalone sideloaded APK without `google-services.json`.
     */
    suspend fun renderGenerativeOpticalFilm(
        inputPhoto: Bitmap,
        target: TargetCameraDnaEntity,
        extraHint: String
    ): Bitmap {
        val scaledInput = downscaleForAiPayload(inputPhoto, 1024)
        val instruction = buildString {
            append("Re-render this photograph with the exact authentic optical lens physics, ")
            append("perceptual color science, highlight roll-off, micro-contrast, and sensor/film grain texture of ")
            append("${target.name} (${target.subtitle}: ${target.description}). ")
            append("Preserve the exact subjects, faces, geometry, and composition completely intact without adding or removing objects. ")
            append("Eliminate harsh smartphone digital sharpening halos and flat HDR, replacing them with genuine optical depth and natural skin tones.")
            if (extraHint.isNotBlank()) {
                append(" Additional optical nuance: $extraHint")
            }
        }

        return try {
            try {
                val imageModel = resolveGenerativeFilmModel()
                withTimeout(IMAGE_GEN_TIMEOUT_MS) {
                    val response = imageModel.generateContent(
                        content {
                            image(scaledInput)
                            text(instruction)
                        }
                    )
                    val imagePart = response.candidates.firstOrNull()
                        ?.content?.parts?.filterIsInstance<ImagePart>()
                        ?.firstOrNull()
                    imagePart?.image ?: throw IllegalStateException("Model tidak mengembalikan citra hasil sintesis.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (firebaseErr: Exception) {
                val cfg = endpointProvider()
                val customKey = AiModelEndpointConfig.sanitizeApiKey(cfg.userCustomApiKey)
                    ?: throw firebaseErr
                Log.w(TAG, "Firebase.ai image model unavailable (${firebaseErr.message}); executing Custom API Key REST fallback")
                val imageModelId = AiModelEndpointConfig.sanitizeModelName(cfg.effectiveImageModel)
                    ?: AiModelEndpointConfig.DEFAULT_IMAGE_MODEL
                val candidates = listOf(imageModelId, PUBLIC_REST_IMAGE_SAFETY_MODEL).distinct()
                var lastErr: Exception = firebaseErr
                for (modelId in candidates) {
                    try {
                        return withTimeout(IMAGE_GEN_TIMEOUT_MS) {
                            executeGeminiRestImageFallback(modelId, customKey, instruction, scaledInput)
                        }
                    } catch (ce: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        lastErr = ce
                    } catch (restErr: Exception) {
                        lastErr = restErr
                        val msg = restErr.message.orEmpty()
                        if (msg.contains("HTTP 401") || msg.contains("HTTP 403")) {
                            throw restErr
                        }
                    }
                }
                throw lastErr
            }
        } finally {
            if (scaledInput !== inputPhoto && !scaledInput.isRecycled) {
                scaledInput.recycle()
            }
        }
    }
}
