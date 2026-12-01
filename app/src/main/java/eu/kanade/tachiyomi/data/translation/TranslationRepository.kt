package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.remote.RemotePageTranslation
import eu.kanade.tachiyomi.data.download.remote.RemoteStorageClient
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateBlocksRequest
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateVisionRequest
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslationBlock
import eu.kanade.tachiyomi.data.download.remote.RemoteVisionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.RemoteStoragePreferences
import tachiyomi.domain.storage.service.TranslationPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 3-tier persistent translation repository:
 * 1) On-device JSON cache (0 ms, offline)
 * 2) Jetson Nano SQLite/NAS persistent cache (< 10 ms, cross-device)
 * 3) Live translation via Jetson -> 9Router (ML Kit OCR + Text, or Vision + automatic OCR fallback)
 */
@Inject
@SingleIn(AppScope::class)
class TranslationRepository(
    private val context: Context,
    private val json: Json,
    private val remoteStoragePreferences: RemoteStoragePreferences,
    private val translationPreferences: TranslationPreferences,
    private val remoteStorageClient: RemoteStorageClient,
    private val ocrEngine: MangaOcrEngine,
    private val renderer: TranslationRenderer,
    private val diagnostics: TranslationDiagnostics,
) {

    private val jsonCacheRoot = File(context.noBackupFilesDir, "translations_cache")
    private val renderedCacheRoot = File(context.cacheDir, "translated_pages")
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<RemotePageTranslation>>()

    suspend fun getOrTranslatePage(
        rawImageBytes: ByteArray,
        force: Boolean = false,
    ): RemotePageTranslation = withContext(Dispatchers.IO) {
        val targetLang = translationPreferences.targetLang.get()
        val pageHash = sha256Hex(rawImageBytes)
        val key = "$targetLang:$pageHash"

        if (!force) {
            readLocalJson(pageHash, targetLang)?.let { return@withContext it.copy(cached = true) }
        }

        // Deduplicate concurrent requests for the exact same page.
        val newDeferred = CompletableDeferred<RemotePageTranslation>()
        val existing = inFlight.putIfAbsent(key, newDeferred)
        if (existing != null) {
            return@withContext existing.await()
        }

        try {
            val result = resolveTranslation(rawImageBytes, pageHash, targetLang, force)
            writeLocalJson(result)
            newDeferred.complete(result)
            result
        } catch (e: Throwable) {
            newDeferred.completeExceptionally(e)
            throw e
        } finally {
            inFlight.remove(key, newDeferred)
        }
    }

    data class RenderedTranslation(
        val file: File,
        val freshlyTranslated: Boolean,
    )

    data class ExtractedOcrPage(
        val pageHash: String,
        val blocks: List<RemoteTranslationBlock>,
        val alreadyCached: Boolean,
    )

    /**
     * Checks local + Jetson caches first; if uncached, runs fast on-device ML Kit OCR
     * without calling 9Router so the extracted text payload can be offloaded to Jetson's job queue.
     */
    suspend fun extractOcrForServerJob(rawImageBytes: ByteArray): ExtractedOcrPage = withContext(Dispatchers.IO) {
        val targetLang = translationPreferences.targetLang.get()
        val pageHash = sha256Hex(rawImageBytes)

        if (readLocalJson(pageHash, targetLang) != null) {
            return@withContext ExtractedOcrPage(pageHash = pageHash, blocks = emptyList(), alreadyCached = true)
        }
        if (remoteStoragePreferences.isConfiguredAndEnabled()) {
            val remoteCached = runCatching {
                remoteStorageClient.getCachedTranslation(pageHash, targetLang)
            }.getOrNull()
            if (remoteCached != null) {
                writeLocalJson(remoteCached)
                return@withContext ExtractedOcrPage(pageHash = pageHash, blocks = emptyList(), alreadyCached = true)
            }
        }

        val sourceScript = translationPreferences.sourceScript.get()
        val bitmap = PageBitmapDecoder.decode(rawImageBytes, mutable = false)
        val blocks = try {
            ocrEngine.extractBlocks(bitmap, sourceScript)
        } finally {
            bitmap.recycle()
        }
        ExtractedOcrPage(pageHash = pageHash, blocks = blocks, alreadyCached = false)
    }

    suspend fun translateAndRenderToFile(
        rawImageBytes: ByteArray,
        force: Boolean = false,
    ): File = translateAndRenderWithMeta(rawImageBytes, force).file

    suspend fun translateAndRenderWithMeta(
        rawImageBytes: ByteArray,
        force: Boolean = false,
    ): RenderedTranslation = withContext(Dispatchers.IO) {
        val targetLang = translationPreferences.targetLang.get()
        val pageHash = sha256Hex(rawImageBytes)
        val renderedFile = renderedFileFor(pageHash, targetLang)

        if (!force && renderedFile.exists() && renderedFile.length() > 0L) {
            diagnostics.info("Repo", "Render cache HIT hash=${pageHash.take(10)} lang=$targetLang")
            return@withContext RenderedTranslation(file = renderedFile, freshlyTranslated = false)
        }

        if (force) {
            renderedFile.delete()
            localJsonFileFor(pageHash, targetLang).delete()
        }

        val translation = getOrTranslatePage(rawImageBytes, force = force)
        renderer.renderToFile(rawImageBytes, translation.blocks, renderedFile)
        diagnostics.info(
            "Repo",
            "Rendered hash=${pageHash.take(10)} blocks=${translation.blocks.size} engine=${translation.engine}",
        )
        RenderedTranslation(file = renderedFile, freshlyTranslated = !translation.cached)
    }

    suspend fun saveManualEdit(
        rawImageBytes: ByteArray,
        updatedBlocks: List<RemoteTranslationBlock>,
    ): File = withContext(Dispatchers.IO) {
        val targetLang = translationPreferences.targetLang.get()
        val pageHash = sha256Hex(rawImageBytes)
        val existing = readLocalJson(pageHash, targetLang)

        val edited = RemotePageTranslation(
            pageHash = pageHash,
            targetLang = targetLang,
            sourceLang = existing?.sourceLang ?: translationPreferences.sourceScript.get(),
            engine = "manual_edit",
            blocks = updatedBlocks,
            updatedAt = System.currentTimeMillis() / 1000L,
        )

        val persisted = if (remoteStoragePreferences.isConfiguredAndEnabled()) {
            runCatching { remoteStorageClient.saveManualTranslation(edited) }
                .onFailure { e ->
                    logcat(LogPriority.WARN, e) { "Failed to sync manual edit to Jetson; keeping local edit" }
                }
                .getOrDefault(edited)
        } else {
            edited
        }

        writeLocalJson(persisted)
        val renderedFile = renderedFileFor(pageHash, targetLang)
        renderedFile.delete()
        renderer.renderToFile(rawImageBytes, persisted.blocks, renderedFile)
        renderedFile
    }

    suspend fun clearLocalRenderedCache() = withContext(Dispatchers.IO) {
        renderedCacheRoot.deleteRecursively()
    }

    private suspend fun resolveTranslation(
        rawImageBytes: ByteArray,
        pageHash: String,
        targetLang: String,
        force: Boolean,
    ): RemotePageTranslation {
        if (!remoteStoragePreferences.isConfiguredAndEnabled()) {
            val err = IOException("Remote NAS server must be enabled and configured for translation")
            diagnostics.error("Repo", "Remote NAS not configured/enabled", err, sendToServer = false)
            throw err
        }

        if (force) {
            runCatching { remoteStorageClient.deleteCachedTranslation(pageHash, targetLang) }
        } else {
            // Tier 2: Check persistent cache on Jetson Nano / NAS first (zero 9Router API call).
            val remoteCached = runCatching {
                remoteStorageClient.getCachedTranslation(pageHash, targetLang)
            }.onFailure { e ->
                diagnostics.warn("Repo", "Jetson cache check failed hash=${pageHash.take(10)}", e, sendToServer = false)
            }.getOrNull()
            if (remoteCached != null) {
                diagnostics.info(
                    "Repo",
                    "Jetson cache HIT hash=${pageHash.take(10)} blocks=${remoteCached.blocks.size}",
                )
                return remoteCached
            }
        }

        val sourceScript = translationPreferences.sourceScript.get()
        val engineMode = translationPreferences.engineMode.get()
        diagnostics.info(
            "Repo",
            "Live translate start hash=${pageHash.take(10)} mode=$engineMode script=$sourceScript lang=$targetLang",
            sendToServer = true,
        )

        // Mode B (optional): Server Vision via 9Router with automatic fallback to Mode A on refusal/error.
        if (engineMode == TranslationPreferences.MODE_VISION_FALLBACK) {
            val base64Jpeg = compressForVisionBase64(rawImageBytes)
            val visionResult = runCatching {
                remoteStorageClient.translateVision(
                    RemoteTranslateVisionRequest(
                        pageHash = pageHash,
                        targetLang = targetLang,
                        sourceLang = sourceScript,
                        force = force,
                        imageBase64 = base64Jpeg,
                    ),
                )
            }.getOrElse { e ->
                diagnostics.warn("Repo", "Vision request error; falling back to OCR", e)
                RemoteVisionResult.NeedsOcrFallback(e.message.orEmpty())
            }
            when (visionResult) {
                is RemoteVisionResult.Success -> return visionResult.translation
                is RemoteVisionResult.NeedsOcrFallback -> {
                    diagnostics.info(
                        "Repo",
                        "Vision fallback to ML Kit OCR: ${visionResult.reason}",
                        sendToServer = true,
                    )
                }
            }
        }

        // Mode A (Default & NSFW-safe): On-device ML Kit OCR + 9Router Text translation.
        val bitmap = PageBitmapDecoder.decode(rawImageBytes, mutable = false)
        val blocks = try {
            ocrEngine.extractBlocks(bitmap, sourceScript)
        } catch (e: Throwable) {
            diagnostics.error("OCR", "ML Kit OCR failed (${bitmap.width}x${bitmap.height})", e)
            throw e
        } finally {
            bitmap.recycle()
        }
        diagnostics.info("OCR", "Extracted ${blocks.size} bubbles hash=${pageHash.take(10)}", sendToServer = true)

        return remoteStorageClient.translateBlocks(
            RemoteTranslateBlocksRequest(
                pageHash = pageHash,
                targetLang = targetLang,
                sourceLang = sourceScript,
                force = force,
                blocks = blocks,
            ),
        )
    }

    private fun compressForVisionBase64(rawBytes: ByteArray): String {
        val original = try {
            PageBitmapDecoder.decode(rawBytes, mutable = false)
        } catch (_: Throwable) {
            return Base64.encodeToString(rawBytes, Base64.NO_WRAP)
        }
        val maxSide = 1600
        val scale = minOf(1f, maxSide.toFloat() / max(original.width, original.height).toFloat())
        val scaled = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                original,
                (original.width * scale).roundToInt().coerceAtLeast(1),
                (original.height * scale).roundToInt().coerceAtLeast(1),
                true,
            ).also { original.recycle() }
        } else {
            original
        }
        return try {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            scaled.recycle()
        }
    }

    private fun localJsonFileFor(pageHash: String, targetLang: String): File {
        return File(File(jsonCacheRoot, targetLang), "$pageHash.json")
    }

    private fun renderedFileFor(pageHash: String, targetLang: String): File {
        return File(File(renderedCacheRoot, targetLang), "$pageHash.jpg")
    }

    private fun readLocalJson(pageHash: String, targetLang: String): RemotePageTranslation? {
        val file = localJsonFileFor(pageHash, targetLang)
        if (!file.exists()) return null
        return try {
            json.decodeFromString<RemotePageTranslation>(file.readText())
        } catch (_: Throwable) {
            file.delete()
            null
        }
    }

    private fun writeLocalJson(tr: RemotePageTranslation) {
        val file = localJsonFileFor(tr.pageHash, tr.targetLang)
        file.parentFile?.mkdirs()
        runCatching {
            file.writeText(json.encodeToString(RemotePageTranslation.serializer(), tr))
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(HEX_CHARS[(b.toInt() ushr 4) and 0x0F])
            sb.append(HEX_CHARS[b.toInt() and 0x0F])
        }
        return sb.toString()
    }

    companion object {
        private const val HEX_CHARS = "0123456789abcdef"
    }
}
