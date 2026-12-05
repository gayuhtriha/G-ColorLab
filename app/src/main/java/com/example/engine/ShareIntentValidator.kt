package com.example.engine

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import java.io.File
import java.net.URLDecoder
import java.util.Locale

/**
 * Anti-Confused-Deputy sanitizer for external `ACTION_SEND` and `ACTION_SEND_MULTIPLE` image intents:
 * 1. Accepts ONLY `image/` MIME intents and `content://` (`ContentResolver.SCHEME_CONTENT`) URIs.
 * 2. Rejects `file://`, `android.resource://`, `http(s)://`, `data:`, empty/null schemes, and path traversal (`..`).
 * 3. Rejects URIs targeting this application's own authorities or private internal directories
 *    (`packageName`, `cacheDir`, `filesDir`, `codeCacheDir`, `dataDir`, `/data/data/<pkg>`, `/data/user/`).
 * 4. Caps batch size strictly at [MAX_SHARED_IMAGE_URIS] (50).
 */
object ShareIntentValidator {

    const val MAX_SHARED_IMAGE_URIS = 50

    /**
     * Pure JVM-testable URI & MIME validator (zero Android framework Stub dependencies).
     */
    fun isSafeExternalImageUriStrings(
        intentMimeType: String?,
        scheme: String?,
        authority: String?,
        rawPath: String?,
        appPackageName: String,
        privateDirPaths: List<String> = emptyList()
    ): Boolean {
        val cleanMime = intentMimeType?.trim()?.lowercase(Locale.US).orEmpty()
        if (!cleanMime.startsWith("image/")) {
            return false
        }

        if (!scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true)) {
            return false
        }

        val cleanPkg = appPackageName.trim().lowercase(Locale.US)
        if (cleanPkg.isBlank()) {
            return false
        }

        val cleanAuthority = authority?.trim()?.lowercase(Locale.US).orEmpty()
        if (cleanAuthority.isBlank()) {
            return false
        }
        // Block own package authorities (e.g. "<pkg>", "<pkg>.fileprovider", "<pkg>.provider")
        if (cleanAuthority == cleanPkg ||
            cleanAuthority.startsWith("$cleanPkg.") ||
            cleanAuthority.contains(cleanPkg)
        ) {
            return false
        }

        val decodedOnce = decodePercentSafely(rawPath.orEmpty())
        val decodedTwice = decodePercentSafely(decodedOnce)
        val normalizedPath = decodedTwice.replace('\\', '/').lowercase(Locale.US)

        if (normalizedPath.isBlank()) {
            return false
        }

        // Reject path traversal segments anywhere in raw or decoded paths
        val rawSegments = rawPath.orEmpty().replace('\\', '/').split('/')
        val decodedSegments = normalizedPath.split('/')
        if (rawSegments.any { it == ".." } ||
            decodedSegments.any { it == ".." } ||
            normalizedPath.contains("../") ||
            normalizedPath.contains("/..")
        ) {
            return false
        }

        // Block internal sandbox & app-private directories
        if (normalizedPath.contains("/$cleanPkg/") ||
            normalizedPath.endsWith("/$cleanPkg") ||
            normalizedPath.contains("/data/data/") ||
            normalizedPath.contains("/data/user/") ||
            normalizedPath.contains("/data/user_de/") ||
            normalizedPath.contains("/shared_prefs/") ||
            normalizedPath.contains("/databases/") ||
            normalizedPath.contains("/code_cache/")
        ) {
            return false
        }

        for (privDir in privateDirPaths) {
            val cleanPriv = privDir.trim().replace('\\', '/').trimEnd('/').lowercase(Locale.US)
            if (cleanPriv.isNotEmpty() &&
                (normalizedPath == cleanPriv ||
                    normalizedPath.startsWith("$cleanPriv/") ||
                    normalizedPath.contains(cleanPriv))
            ) {
                return false
            }
        }

        return true
    }

    fun <T> capSafeBatch(items: List<T>, maxCount: Int = MAX_SHARED_IMAGE_URIS): List<T> {
        val safeCap = maxCount.coerceIn(1, MAX_SHARED_IMAGE_URIS)
        return items.distinct().take(safeCap)
    }

    fun isSupportedShareAction(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        return action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE
    }

    fun extractSafeSharedImageUris(
        context: Context,
        intent: Intent?,
        maxItems: Int = MAX_SHARED_IMAGE_URIS
    ): List<Uri> {
        if (intent == null || !isSupportedShareAction(intent)) {
            return emptyList()
        }
        val intentMime = intent.type?.trim()?.lowercase(Locale.US) ?: return emptyList()
        if (!intentMime.startsWith("image/")) {
            return emptyList()
        }

        val candidateUris = ArrayList<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let {
                    candidateUris.add(it)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let {
                    candidateUris.addAll(it)
                }
            }
        }

        // Fallback to ClipData when EXTRA_STREAM is omitted by certain gallery share targets
        if (candidateUris.isEmpty()) {
            val clip = intent.clipData
            if (clip != null) {
                val clipLimit = clip.itemCount.coerceAtMost(MAX_SHARED_IMAGE_URIS * 2)
                for (i in 0 until clipLimit) {
                    clip.getItemAt(i)?.uri?.let { candidateUris.add(it) }
                }
            }
        }

        if (candidateUris.isEmpty()) return emptyList()

        val privatePaths = collectAppPrivatePaths(context)
        val pkg = context.packageName
        val resolver = context.contentResolver
        val safeCap = maxItems.coerceIn(1, MAX_SHARED_IMAGE_URIS)
        val validated = ArrayList<Uri>(minOf(candidateUris.size, safeCap))
        val seen = HashSet<String>()

        for (uri in candidateUris) {
            if (validated.size >= safeCap) break
            val key = uri.toString()
            if (!seen.add(key)) continue

            val okStatic = isSafeExternalImageUriStrings(
                intentMimeType = intentMime,
                scheme = uri.scheme,
                authority = uri.authority,
                rawPath = uri.encodedPath ?: uri.path,
                appPackageName = pkg,
                privateDirPaths = privatePaths
            )
            if (!okStatic) continue

            val providerMime = runCatching { resolver.getType(uri) }.getOrNull()
            if (providerMime != null && !providerMime.trim().lowercase(Locale.US).startsWith("image/")) {
                continue
            }

            validated.add(uri)
        }

        return validated
    }

    private fun collectAppPrivatePaths(context: Context): List<String> {
        val dirs = mutableListOf<File?>()
        dirs.add(context.cacheDir)
        dirs.add(context.filesDir)
        dirs.add(context.codeCacheDir)
        dirs.add(context.dataDir)
        dirs.add(context.externalCacheDir)
        dirs.add(context.getExternalFilesDir(null))
        val result = ArrayList<String>(dirs.size * 2)
        for (d in dirs) {
            if (d == null) continue
            result.add(d.absolutePath)
            runCatching { d.canonicalPath }.getOrNull()?.let { result.add(it) }
        }
        return result.distinct()
    }

    private fun decodePercentSafely(raw: String): String {
        return try {
            // Preserve literal '+' characters in file names while decoding %XX sequences
            URLDecoder.decode(raw.replace("+", "%2B"), Charsets.UTF_8.name())
        } catch (_: Exception) {
            raw
        }
    }
}
