package com.example.ai

import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import com.google.firebase.ai.type.ThinkingLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "AiEndpointConfig"

@Keep
enum class EndpointSourceTier(val badgeLabel: String) {
    USER_OVERRIDE("Override Lokal"),
    REMOTE_CONFIG("Remote Config"),
    BUILT_IN_DEFAULT("Default Bawaan")
}

@Keep
data class AiEndpointConfigState(
    val effectivePrimaryModel: String = AiModelEndpointConfig.DEFAULT_PRIMARY_MODEL,
    val effectiveFallbackModel: String = AiModelEndpointConfig.DEFAULT_FALLBACK_MODEL,
    val effectiveImageModel: String = AiModelEndpointConfig.DEFAULT_IMAGE_MODEL,
    val userPrimaryOverride: String = "",
    val userFallbackOverride: String = "",
    val userImageOverride: String = "",
    val userCustomApiKey: String = "",
    val remotePrimaryModel: String? = null,
    val remoteFallbackModel: String? = null,
    val remoteImageModel: String? = null,
    val primarySource: EndpointSourceTier = EndpointSourceTier.BUILT_IN_DEFAULT,
    val fallbackSource: EndpointSourceTier = EndpointSourceTier.BUILT_IN_DEFAULT,
    val imageSource: EndpointSourceTier = EndpointSourceTier.BUILT_IN_DEFAULT
) {
    val hasCustomApiKey: Boolean
        get() = userCustomApiKey.isNotBlank()

    val hasAnyUserOverride: Boolean
        get() = userPrimaryOverride.isNotBlank() ||
            userFallbackOverride.isNotBlank() ||
            userImageOverride.isNotBlank() ||
            hasCustomApiKey
}

object AiModelEndpointConfig {
    const val DEFAULT_PRIMARY_MODEL = "gemini-4-hydrogen"
    const val DEFAULT_FALLBACK_MODEL = "gemini-3.5-flash-lite"
    const val DEFAULT_IMAGE_MODEL = "gemini-nano-banana-2.1"

    const val RC_KEY_PRIMARY_MODEL = "ai_primary_model"
    const val RC_KEY_FALLBACK_MODEL = "ai_fallback_model"
    const val RC_KEY_IMAGE_MODEL = "ai_image_model"

    const val PREFS_FILE_NAME = "gcolorlab_ai_endpoint_prefs"
    const val PREF_USER_PRIMARY_MODEL = "user_override_ai_primary_model"
    const val PREF_USER_FALLBACK_MODEL = "user_override_ai_fallback_model"
    const val PREF_USER_IMAGE_MODEL = "user_override_ai_image_model"
    const val PREF_USER_CUSTOM_API_KEY = "user_override_custom_gemini_api_key"

    private val SAFE_MODEL_ID_REGEX = Regex("^[a-zA-Z0-9._-]{3,64}$")
    private val SAFE_API_KEY_REGEX = Regex("^[a-zA-Z0-9._-]{16,128}$")

    /**
     * Sanitizes a Gemini model identifier:
     * - Trims surrounding whitespace
     * - Strips optional leading "models/" resource prefix
     * - Enforces strict character whitelist `[a-zA-Z0-9._-]` and length `3..64`
     * Returns `null` if blank or invalid so layered resolution safely falls through.
     */
    fun sanitizeModelName(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val stripped = if (trimmed.startsWith("models/", ignoreCase = true)) {
            trimmed.substring(7).trim()
        } else {
            trimmed
        }
        if (stripped.length !in 3..64) return null
        return if (SAFE_MODEL_ID_REGEX.matches(stripped)) stripped else null
    }

    /**
     * Sanitizes an optional user-entered Gemini API key (stored exclusively in private SharedPreferences
     * for sideloaded APKs outside Play Store). Returns `null` when blank or malformed.
     */
    fun sanitizeApiKey(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return if (SAFE_API_KEY_REGEX.matches(trimmed)) trimmed else null
    }

    /**
     * Selects a compatible `ThinkingLevel` for any resolved general/multimodal model ID:
     * - Flash-Lite family supports `ThinkingLevel.MINIMAL` for lowest failover latency.
     * - Flagship / standard Flash & Hydrogen/Argon models reject `MINIMAL` (HTTP 400) and use `LOW`.
     */
    fun resolveSafeThinkingLevel(modelName: String): ThinkingLevel {
        return if (modelName.contains("flash-lite", ignoreCase = true)) {
            ThinkingLevel.MINIMAL
        } else {
            ThinkingLevel.LOW
        }
    }

    /**
     * Pure deterministic 3-layer endpoint resolver:
     * (a) Local User Override (SharedPreferences)
     * (b) Firebase Remote Config (`ai_primary_model`, `ai_fallback_model`, `ai_image_model`)
     * (c) Built-in Defaults (`gemini-4-hydrogen`, `gemini-3.5-flash-lite`, `gemini-nano-banana-2.1`)
     */
    fun resolveEndpoints(
        userPrimary: String?,
        userFallback: String?,
        userImage: String?,
        remoteValues: Map<String, String?> = emptyMap(),
        userApiKey: String? = null
    ): AiEndpointConfigState {
        val cleanUserPrimary = sanitizeModelName(userPrimary)
        val cleanUserFallback = sanitizeModelName(userFallback)
        val cleanUserImage = sanitizeModelName(userImage)
        val cleanUserApiKey = sanitizeApiKey(userApiKey)

        val cleanRemotePrimary = sanitizeModelName(remoteValues[RC_KEY_PRIMARY_MODEL])
        val cleanRemoteFallback = sanitizeModelName(remoteValues[RC_KEY_FALLBACK_MODEL])
        val cleanRemoteImage = sanitizeModelName(remoteValues[RC_KEY_IMAGE_MODEL])

        val (effPrimary, srcPrimary) = when {
            cleanUserPrimary != null -> cleanUserPrimary to EndpointSourceTier.USER_OVERRIDE
            cleanRemotePrimary != null -> cleanRemotePrimary to EndpointSourceTier.REMOTE_CONFIG
            else -> DEFAULT_PRIMARY_MODEL to EndpointSourceTier.BUILT_IN_DEFAULT
        }

        val (effFallback, srcFallback) = when {
            cleanUserFallback != null -> cleanUserFallback to EndpointSourceTier.USER_OVERRIDE
            cleanRemoteFallback != null -> cleanRemoteFallback to EndpointSourceTier.REMOTE_CONFIG
            else -> DEFAULT_FALLBACK_MODEL to EndpointSourceTier.BUILT_IN_DEFAULT
        }

        val (effImage, srcImage) = when {
            cleanUserImage != null -> cleanUserImage to EndpointSourceTier.USER_OVERRIDE
            cleanRemoteImage != null -> cleanRemoteImage to EndpointSourceTier.REMOTE_CONFIG
            else -> DEFAULT_IMAGE_MODEL to EndpointSourceTier.BUILT_IN_DEFAULT
        }

        return AiEndpointConfigState(
            effectivePrimaryModel = effPrimary,
            effectiveFallbackModel = effFallback,
            effectiveImageModel = effImage,
            userPrimaryOverride = cleanUserPrimary.orEmpty(),
            userFallbackOverride = cleanUserFallback.orEmpty(),
            userImageOverride = cleanUserImage.orEmpty(),
            userCustomApiKey = cleanUserApiKey.orEmpty(),
            remotePrimaryModel = cleanRemotePrimary,
            remoteFallbackModel = cleanRemoteFallback,
            remoteImageModel = cleanRemoteImage,
            primarySource = srcPrimary,
            fallbackSource = srcFallback,
            imageSource = srcImage
        )
    }
}

/**
 * Runtime manager backed by private `SharedPreferences` + optional non-blocking `Firebase Remote Config`.
 */
class AiModelEndpointManager(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        AiModelEndpointConfig.PREFS_FILE_NAME,
        Context.MODE_PRIVATE
    )
    private val remoteCache = ConcurrentHashMap<String, String>()

    private val _configState = MutableStateFlow(computeCurrentState())
    val configState: StateFlow<AiEndpointConfigState> = _configState.asStateFlow()

    private fun computeCurrentState(): AiEndpointConfigState {
        return AiModelEndpointConfig.resolveEndpoints(
            userPrimary = prefs.getString(AiModelEndpointConfig.PREF_USER_PRIMARY_MODEL, null),
            userFallback = prefs.getString(AiModelEndpointConfig.PREF_USER_FALLBACK_MODEL, null),
            userImage = prefs.getString(AiModelEndpointConfig.PREF_USER_IMAGE_MODEL, null),
            remoteValues = remoteCache,
            userApiKey = prefs.getString(AiModelEndpointConfig.PREF_USER_CUSTOM_API_KEY, null)
        )
    }

    /**
     * Validates and persists user model overrides and optional custom Gemini API key.
     * Blank inputs clear that slot's override so it falls back to Remote Config / Built-in Default.
     */
    fun saveUserOverrides(
        primaryInput: String,
        fallbackInput: String,
        imageInput: String,
        customApiKeyInput: String? = null
    ): AiEndpointConfigState {
        val current = _configState.value

        fun resolveOverrideToPersist(
            rawInput: String,
            existingOverride: String,
            remoteOrDefault: String
        ): String? {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty()) return null
            val sanitized = AiModelEndpointConfig.sanitizeModelName(trimmed)
                ?: throw IllegalArgumentException(
                    "Nama model '$trimmed' tidak valid. Gunakan huruf, angka, titik, '_', atau '-' (3–64 karakter)."
                )
            return if (existingOverride.isEmpty() && sanitized == remoteOrDefault) {
                null
            } else {
                sanitized
            }
        }

        val nextCustomKey: String? = if (customApiKeyInput != null) {
            val trimmedKey = customApiKeyInput.trim()
            if (trimmedKey.isEmpty()) {
                null
            } else {
                AiModelEndpointConfig.sanitizeApiKey(trimmedKey)
                    ?: throw IllegalArgumentException(
                        "Format Custom Gemini API Key tidak valid (16–128 karakter tanpa spasi)."
                    )
            }
        } else {
            current.userCustomApiKey.ifBlank { null }
        }

        val basePrimary = current.remotePrimaryModel ?: AiModelEndpointConfig.DEFAULT_PRIMARY_MODEL
        val baseFallback = current.remoteFallbackModel ?: AiModelEndpointConfig.DEFAULT_FALLBACK_MODEL
        val baseImage = current.remoteImageModel ?: AiModelEndpointConfig.DEFAULT_IMAGE_MODEL

        val nextPrimary = resolveOverrideToPersist(primaryInput, current.userPrimaryOverride, basePrimary)
        val nextFallback = resolveOverrideToPersist(fallbackInput, current.userFallbackOverride, baseFallback)
        val nextImage = resolveOverrideToPersist(imageInput, current.userImageOverride, baseImage)

        prefs.edit().apply {
            if (nextPrimary != null) putString(AiModelEndpointConfig.PREF_USER_PRIMARY_MODEL, nextPrimary)
            else remove(AiModelEndpointConfig.PREF_USER_PRIMARY_MODEL)

            if (nextFallback != null) putString(AiModelEndpointConfig.PREF_USER_FALLBACK_MODEL, nextFallback)
            else remove(AiModelEndpointConfig.PREF_USER_FALLBACK_MODEL)

            if (nextImage != null) putString(AiModelEndpointConfig.PREF_USER_IMAGE_MODEL, nextImage)
            else remove(AiModelEndpointConfig.PREF_USER_IMAGE_MODEL)

            if (nextCustomKey != null) putString(AiModelEndpointConfig.PREF_USER_CUSTOM_API_KEY, nextCustomKey)
            else remove(AiModelEndpointConfig.PREF_USER_CUSTOM_API_KEY)
        }.apply()

        return computeCurrentState().also { _configState.value = it }
    }

    fun resetUserOverridesToDefault(): AiEndpointConfigState {
        prefs.edit()
            .remove(AiModelEndpointConfig.PREF_USER_PRIMARY_MODEL)
            .remove(AiModelEndpointConfig.PREF_USER_FALLBACK_MODEL)
            .remove(AiModelEndpointConfig.PREF_USER_IMAGE_MODEL)
            .remove(AiModelEndpointConfig.PREF_USER_CUSTOM_API_KEY)
            .apply()
        return computeCurrentState().also { _configState.value = it }
    }

    /**
     * Non-blocking optional fetch from `Firebase Remote Config` (`ai_primary_model`, `ai_fallback_model`,
     * `ai_image_model`) if `com.google.firebase.remoteconfig.FirebaseRemoteConfig` is present on classpath.
     * Never blocks the main thread and degrades silently to defaults if unavailable.
     */
    suspend fun fetchRemoteConfigIfAvailableAsync() = withContext(Dispatchers.IO) {
        try {
            val rcClass = Class.forName("com.google.firebase.remoteconfig.FirebaseRemoteConfig")
            val rcInstance = rcClass.getMethod("getInstance").invoke(null) ?: return@withContext
            val getStringMethod = rcClass.getMethod("getString", String::class.java)

            fun syncActivatedValues() {
                var changed = false
                for (key in listOf(
                    AiModelEndpointConfig.RC_KEY_PRIMARY_MODEL,
                    AiModelEndpointConfig.RC_KEY_FALLBACK_MODEL,
                    AiModelEndpointConfig.RC_KEY_IMAGE_MODEL
                )) {
                    val raw = getStringMethod.invoke(rcInstance, key) as? String
                    val sanitized = AiModelEndpointConfig.sanitizeModelName(raw)
                    if (sanitized != null && remoteCache[key] != sanitized) {
                        remoteCache[key] = sanitized
                        changed = true
                    }
                }
                if (changed) {
                    _configState.value = computeCurrentState()
                }
            }

            // Read any previously cached/activated Remote Config values first
            syncActivatedValues()

            // Trigger asynchronous fetchAndActivate() without blocking any thread
            val taskObj = rcClass.getMethod("fetchAndActivate").invoke(rcInstance) ?: return@withContext
            val listenerInterface = Class.forName("com.google.android.gms.tasks.OnCompleteListener")
            val listenerProxy = Proxy.newProxyInstance(
                listenerInterface.classLoader,
                arrayOf(listenerInterface)
            ) { _, method, _ ->
                if (method.name == "onComplete") {
                    runCatching { syncActivatedValues() }
                }
                null
            }
            taskObj.javaClass
                .getMethod("addOnCompleteListener", listenerInterface)
                .invoke(taskObj, listenerProxy)
        } catch (_: ClassNotFoundException) {
            // Firebase Remote Config SDK not bundled; local override + built-in defaults remain active.
        } catch (t: Throwable) {
            Log.d(TAG, "Optional Firebase Remote Config fetch skipped: ${t.message}")
        }
    }
}
