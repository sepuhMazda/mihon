package eu.kanade.tachiyomi.data.download.remote

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import tachiyomi.domain.storage.service.RemoteStoragePreferences
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * HTTP client for the Jetson Nano NAS storage server with automatic LAN -> Tailscale failover.
 */
@Inject
@SingleIn(AppScope::class)
class RemoteStorageClient(
    private val preferences: RemoteStoragePreferences,
    private val json: Json,
) {

    // Dedicated OkHttp client avoids Mihon's DoH/Cloudflare/CookieJar interceptors on LAN/Tailscale traffic.
    private val fastProbeClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()

    @Volatile
    private var cachedBaseUrl: String? = null

    @Volatile
    private var cachedBaseUrlExpiresAt: Long = 0L

    fun invalidateEndpointCache() {
        cachedBaseUrl = null
        cachedBaseUrlExpiresAt = 0L
    }

    suspend fun health(): Result<RemoteHealthResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/health").get().build()
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body.string()
                    if (!resp.isSuccessful && resp.code != 503) {
                        throw IOException("HTTP ${resp.code}: $body")
                    }
                    json.decodeFromString<RemoteHealthResponse>(body)
                }
            }
        }
    }

    suspend fun getManifest(): Result<RemoteManifestResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/manifest").get().build()
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Manifest HTTP ${resp.code}: $body")
                    }
                    json.decodeFromString<RemoteManifestResponse>(body)
                }
            }
        }
    }

    suspend fun uploadChapter(
        sourceDir: String,
        mangaDir: String,
        chapterDir: String,
        cbzFile: File,
    ) = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val url = buildUrl(
                baseUrl = baseUrl,
                path = "/api/v1/chapter",
                params = mapOf(
                    "source" to sourceDir,
                    "manga" to mangaDir,
                    "chapter" to chapterDir,
                ),
            )
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${requireToken()}")
                .put(cbzFile.asRequestBody(CBZ_MEDIA_TYPE))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Upload HTTP ${resp.code}: ${resp.body.string()}")
                }
            }
        }
    }

    suspend fun getChapterPages(ref: RemoteChapterRef): List<RemotePageInfo> = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val url = buildUrl(
                baseUrl = baseUrl,
                path = "/api/v1/chapter/pages",
                params = mapOf(
                    "source" to ref.sourceDir,
                    "manga" to ref.mangaDir,
                    "chapter" to ref.chapterDir,
                ),
            )
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${requireToken()}")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    throw IOException("Pages HTTP ${resp.code}: $body")
                }
                json.decodeFromString<RemotePagesResponse>(body).pages
            }
        }
    }

    suspend fun fetchChapterPage(ref: RemoteChapterRef, index: Int): Response = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val url = buildUrl(
                baseUrl = baseUrl,
                path = "/api/v1/chapter/page",
                params = mapOf(
                    "source" to ref.sourceDir,
                    "manga" to ref.mangaDir,
                    "chapter" to ref.chapterDir,
                    "index" to index.toString(),
                ),
            )
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${requireToken()}")
                .get()
                .build()
            val resp = httpClient.newCall(req).execute()
            if (!resp.isSuccessful) {
                val errBody = resp.use { it.body.string() }
                throw IOException("Page $index HTTP ${resp.code}: $errBody")
            }
            resp
        }
    }

    suspend fun deleteChapter(sourceDir: String, mangaDir: String, chapterDir: String) = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val url = buildUrl(
                baseUrl = baseUrl,
                path = "/api/v1/chapter",
                params = mapOf(
                    "source" to sourceDir,
                    "manga" to mangaDir,
                    "chapter" to chapterDir,
                ),
            )
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${requireToken()}")
                .delete()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 404) {
                    throw IOException("Delete chapter HTTP ${resp.code}: ${resp.body.string()}")
                }
            }
        }
    }

    suspend fun deleteManga(sourceDir: String, mangaDir: String) = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val url = buildUrl(
                baseUrl = baseUrl,
                path = "/api/v1/manga",
                params = mapOf(
                    "source" to sourceDir,
                    "manga" to mangaDir,
                ),
            )
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${requireToken()}")
                .delete()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 404) {
                    throw IOException("Delete manga HTTP ${resp.code}: ${resp.body.string()}")
                }
            }
        }
    }

    suspend fun renameManga(sourceDir: String, oldMangaDir: String, newMangaDir: String) =
        withContext(Dispatchers.IO) {
            postRename(
                RemoteRenameRequest(
                    type = "manga",
                    source = sourceDir,
                    oldName = oldMangaDir,
                    newName = newMangaDir,
                ),
            )
        }

    suspend fun renameChapter(
        sourceDir: String,
        mangaDir: String,
        oldChapterDir: String,
        newChapterDir: String,
    ) = withContext(Dispatchers.IO) {
        postRename(
            RemoteRenameRequest(
                type = "chapter",
                source = sourceDir,
                manga = mangaDir,
                oldName = oldChapterDir,
                newName = newChapterDir,
            ),
        )
    }

    suspend fun reindex(): Result<RemoteReindexResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/reindex")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Reindex HTTP ${resp.code}: $body")
                    }
                    json.decodeFromString<RemoteReindexResponse>(body)
                }
            }
        }
    }

    suspend fun submitFetchJob(payload: RemoteFetchRequest): RemoteFetchJobSnapshot = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val body = json.encodeToString(RemoteFetchRequest.serializer(), payload)
                .toRequestBody(JSON_MEDIA_TYPE)
            val req = requestBuilder(baseUrl, "/api/v1/jobs/fetch").post(body).build()
            httpClient.newCall(req).execute().use { resp ->
                val respBody = resp.body.string()
                if (!resp.isSuccessful) {
                    throw IOException("Submit fetch job HTTP ${resp.code}: $respBody")
                }
                json.decodeFromString<RemoteFetchJobSnapshot>(respBody)
            }
        }
    }

    suspend fun getFetchJob(jobId: String): RemoteFetchJobSnapshot = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val req = requestBuilder(baseUrl, "/api/v1/jobs/$jobId").get().build()
            httpClient.newCall(req).execute().use { resp ->
                val respBody = resp.body.string()
                if (!resp.isSuccessful) {
                    throw IOException("Poll fetch job HTTP ${resp.code}: $respBody")
                }
                json.decodeFromString<RemoteFetchJobSnapshot>(respBody)
            }
        }
    }

    suspend fun getSyncMeta(): RemoteSyncMetaResponse = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val req = requestBuilder(baseUrl, "/api/v1/sync/library/meta").get().build()
            httpClient.newCall(req).execute().use { resp ->
                val respBody = resp.body.string()
                if (!resp.isSuccessful) {
                    throw IOException("Sync meta HTTP ${resp.code}: $respBody")
                }
                json.decodeFromString<RemoteSyncMetaResponse>(respBody)
            }
        }
    }

    suspend fun downloadSyncSnapshot(destFile: File) = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val req = requestBuilder(baseUrl, "/api/v1/sync/library").get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Download sync snapshot HTTP ${resp.code}: ${resp.body.string()}")
                }
                destFile.outputStream().use { out ->
                    resp.body.byteStream().copyTo(out)
                }
            }
        }
    }

    suspend fun uploadSyncSnapshot(snapshotFile: File, deviceName: String): RemoteSyncMetaResponse =
        withContext(Dispatchers.IO) {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/sync/library")
                    .header("X-Device-Name", deviceName)
                    .put(snapshotFile.asRequestBody(GZIP_MEDIA_TYPE))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Upload sync snapshot HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemoteSyncMetaResponse>(respBody)
                }
            }
        }

    suspend fun getTranslateStatus(): Result<RemoteTranslateStatusResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/translate/status").get().build()
                httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Translate status HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemoteTranslateStatusResponse>(respBody)
                }
            }
        }
    }

    suspend fun getTranslateConfig(): Result<RemoteTranslateConfigResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/translate/config").get().build()
                httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Translate config HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemoteTranslateConfigResponse>(respBody)
                }
            }
        }
    }

    suspend fun updateTranslateConfig(
        payload: RemoteTranslateConfigUpdateRequest,
    ): Result<RemoteTranslateConfigResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val body = json.encodeToString(RemoteTranslateConfigUpdateRequest.serializer(), payload)
                    .toRequestBody(JSON_MEDIA_TYPE)
                val req = requestBuilder(baseUrl, "/api/v1/translate/config").put(body).build()
                httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Update translate config HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemoteTranslateConfigResponse>(respBody)
                }
            }
        }
    }

    suspend fun resetTranslateConfig(): Result<RemoteTranslateConfigResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/translate/config").delete().build()
                httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Reset translate config HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemoteTranslateConfigResponse>(respBody)
                }
            }
        }
    }

    suspend fun getTranslateModels(): Result<RemoteTranslateModelsResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/translate/models").get().build()
                httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Translate models HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemoteTranslateModelsResponse>(respBody)
                }
            }
        }
    }

    suspend fun testTranslate(
        targetLang: String = "id",
        model: String = "",
    ): Result<RemoteTranslateTestResponse> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val testHttp = httpClient.newBuilder()
                    .readTimeout(180, TimeUnit.SECONDS)
                    .build()
                val body = json.encodeToString(
                    RemoteTranslateTestRequest.serializer(),
                    RemoteTranslateTestRequest(targetLang = targetLang, model = model),
                ).toRequestBody(JSON_MEDIA_TYPE)
                val req = requestBuilder(baseUrl, "/api/v1/translate/test").post(body).build()
                testHttp.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Translate test HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemoteTranslateTestResponse>(respBody)
                }
            }
        }
    }

    suspend fun getCachedTranslation(pageHash: String, targetLang: String): RemotePageTranslation? =
        withContext(Dispatchers.IO) {
            executeWithFailover { baseUrl, httpClient ->
                val url = buildUrl(
                    baseUrl = baseUrl,
                    path = "/api/v1/translate/page",
                    params = mapOf("hash" to pageHash, "lang" to targetLang),
                )
                val req = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer ${requireToken()}")
                    .get()
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 404) return@executeWithFailover null
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Get translation HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemotePageTranslation>(respBody)
                }
            }
        }

    suspend fun deleteCachedTranslation(pageHash: String, targetLang: String) = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val url = buildUrl(
                baseUrl = baseUrl,
                path = "/api/v1/translate/page",
                params = mapOf("hash" to pageHash, "lang" to targetLang),
            )
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${requireToken()}")
                .delete()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 404) {
                    throw IOException("Delete translation HTTP ${resp.code}: ${resp.body.string()}")
                }
            }
        }
    }

    suspend fun translateBlocks(payload: RemoteTranslateBlocksRequest): RemotePageTranslation =
        withContext(Dispatchers.IO) {
            executeWithFailover { baseUrl, httpClient ->
                val translateHttp = httpClient.newBuilder()
                    .readTimeout(180, TimeUnit.SECONDS)
                    .build()
                val body = json.encodeToString(RemoteTranslateBlocksRequest.serializer(), payload)
                    .toRequestBody(JSON_MEDIA_TYPE)
                val req = requestBuilder(baseUrl, "/api/v1/translate/blocks").post(body).build()
                translateHttp.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Translate blocks HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemotePageTranslation>(respBody)
                }
            }
        }

    suspend fun translateVision(payload: RemoteTranslateVisionRequest): RemoteVisionResult =
        withContext(Dispatchers.IO) {
            executeWithFailover { baseUrl, httpClient ->
                val translateHttp = httpClient.newBuilder()
                    .readTimeout(180, TimeUnit.SECONDS)
                    .build()
                val body = json.encodeToString(RemoteTranslateVisionRequest.serializer(), payload)
                    .toRequestBody(JSON_MEDIA_TYPE)
                val req = requestBuilder(baseUrl, "/api/v1/translate/vision").post(body).build()
                translateHttp.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (resp.code == 422) {
                        return@executeWithFailover RemoteVisionResult.NeedsOcrFallback(respBody)
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("Translate vision HTTP ${resp.code}: $respBody")
                    }
                    RemoteVisionResult.Success(json.decodeFromString<RemotePageTranslation>(respBody))
                }
            }
        }

    suspend fun saveManualTranslation(payload: RemotePageTranslation): RemotePageTranslation =
        withContext(Dispatchers.IO) {
            executeWithFailover { baseUrl, httpClient ->
                val body = json.encodeToString(RemotePageTranslation.serializer(), payload)
                    .toRequestBody(JSON_MEDIA_TYPE)
                val req = requestBuilder(baseUrl, "/api/v1/translate/page").put(body).build()
                httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Save manual translation HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemotePageTranslation>(respBody)
                }
            }
        }

    suspend fun getTranslatedChaptersManifest(): Result<RemoteTranslatedChaptersManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                executeWithFailover { baseUrl, httpClient ->
                    val req = requestBuilder(baseUrl, "/api/v1/translate/manifest").get().build()
                    httpClient.newCall(req).execute().use { resp ->
                        val respBody = resp.body.string()
                        if (!resp.isSuccessful) {
                            throw IOException("Translate manifest HTTP ${resp.code}: $respBody")
                        }
                        json.decodeFromString<RemoteTranslatedChaptersManifest>(respBody)
                    }
                }
            }
        }

    suspend fun markChapterTranslated(payload: RemoteTranslatedChapterRequest) = withContext(Dispatchers.IO) {
        executeWithFailover { baseUrl, httpClient ->
            val body = json.encodeToString(RemoteTranslatedChapterRequest.serializer(), payload)
                .toRequestBody(JSON_MEDIA_TYPE)
            val req = requestBuilder(baseUrl, "/api/v1/translate/chapter").put(body).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Mark chapter translated HTTP ${resp.code}: ${resp.body.string()}")
                }
            }
        }
    }

    suspend fun submitTranslateJob(payload: RemoteTranslateJobRequest): RemoteTranslateJobSnapshot =
        withContext(Dispatchers.IO) {
            executeWithFailover { baseUrl, httpClient ->
                val body = json.encodeToString(RemoteTranslateJobRequest.serializer(), payload)
                    .toRequestBody(JSON_MEDIA_TYPE)
                val req = requestBuilder(baseUrl, "/api/v1/translate/jobs").post(body).build()
                httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw IOException("Submit translate job HTTP ${resp.code}: $respBody")
                    }
                    json.decodeFromString<RemoteTranslateJobSnapshot>(respBody)
                }
            }
        }

    suspend fun listTranslateJobs(activeOnly: Boolean = true): Result<RemoteTranslateJobsResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                executeWithFailover { baseUrl, httpClient ->
                    val url = buildUrl(
                        baseUrl = baseUrl,
                        path = "/api/v1/translate/jobs",
                        params = if (activeOnly) mapOf("active_only" to "true") else emptyMap(),
                    )
                    val req = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer ${requireToken()}")
                        .get()
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        val respBody = resp.body.string()
                        if (!resp.isSuccessful) {
                            throw IOException("List translate jobs HTTP ${resp.code}: $respBody")
                        }
                        json.decodeFromString<RemoteTranslateJobsResponse>(respBody)
                    }
                }
            }
        }

    suspend fun cancelAllTranslateJobs(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val req = requestBuilder(baseUrl, "/api/v1/translate/jobs").delete().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("Cancel translate jobs HTTP ${resp.code}: ${resp.body.string()}")
                    }
                }
            }
        }
    }

    fun sendTranslationClientLog(level: String, message: String) {
        runCatching {
            executeWithFailover { baseUrl, httpClient ->
                val body = json.encodeToString(
                    RemoteTranslateClientLogRequest.serializer(),
                    RemoteTranslateClientLogRequest(level = level, message = message.take(800)),
                ).toRequestBody(JSON_MEDIA_TYPE)
                val req = requestBuilder(baseUrl, "/api/v1/translate/client-log").post(body).build()
                httpClient.newCall(req).execute().use { _ -> }
            }
        }
    }

    private fun postRename(payload: RemoteRenameRequest) {
        executeWithFailover { baseUrl, httpClient ->
            val body = json.encodeToString(RemoteRenameRequest.serializer(), payload)
                .toRequestBody(JSON_MEDIA_TYPE)
            val req = requestBuilder(baseUrl, "/api/v1/rename").post(body).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 404) {
                    throw IOException("Rename HTTP ${resp.code}: ${resp.body.string()}")
                }
            }
        }
    }

    private fun <T> executeWithFailover(block: (baseUrl: String, httpClient: OkHttpClient) -> T): T {
        val candidates = candidateBaseUrls()
        if (candidates.isEmpty()) {
            throw IOException("Remote storage server URL is not configured")
        }

        val now = System.currentTimeMillis()
        val pinned = cachedBaseUrl?.takeIf { now < cachedBaseUrlExpiresAt && it in candidates }
        val ordered = if (pinned != null) {
            listOf(pinned) + candidates.filterNot { it == pinned }
        } else {
            candidates
        }

        var lastError: Throwable? = null
        ordered.forEachIndexed { idx, baseUrl ->
            // Use shorter connect timeout when trying primary while a fallback is still available.
            val useFastConnect = idx == 0 && ordered.size > 1 && pinned == null
            val httpClient = if (useFastConnect) {
                client.newBuilder()
                    .connectTimeout(fastProbeClient.connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                    .build()
            } else {
                client
            }
            try {
                val result = block(baseUrl, httpClient)
                cachedBaseUrl = baseUrl
                cachedBaseUrlExpiresAt = System.currentTimeMillis() + ENDPOINT_CACHE_TTL_MS
                return result
            } catch (e: IOException) {
                lastError = e
                if (cachedBaseUrl == baseUrl) {
                    invalidateEndpointCache()
                }
            }
        }
        throw lastError ?: IOException("Failed to reach remote storage server")
    }

    private fun candidateBaseUrls(): List<String> {
        return listOf(
            normalizeBaseUrl(preferences.primaryUrl.get()),
            normalizeBaseUrl(preferences.fallbackUrl.get()),
        )
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    private fun requireToken(): String {
        val token = preferences.apiToken.get().trim()
        if (token.isEmpty()) {
            throw IOException("Remote storage API token is not configured")
        }
        return token
    }

    private fun requestBuilder(baseUrl: String, path: String): Request.Builder {
        return Request.Builder()
            .url(buildUrl(baseUrl, path))
            .header("Authorization", "Bearer ${requireToken()}")
    }

    private fun buildUrl(baseUrl: String, path: String, params: Map<String, String> = emptyMap()): String {
        val builder = (baseUrl + path).toHttpUrl().newBuilder()
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    companion object {
        private const val ENDPOINT_CACHE_TTL_MS = 120_000L
        private val CBZ_MEDIA_TYPE = "application/vnd.comicbook+zip".toMediaType()
        private val GZIP_MEDIA_TYPE = "application/gzip".toMediaType()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
