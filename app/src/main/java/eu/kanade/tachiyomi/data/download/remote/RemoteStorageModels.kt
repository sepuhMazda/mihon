package eu.kanade.tachiyomi.data.download.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class RemoteHealthResponse(
    val status: String,
    val version: String = "",
    @SerialName("storage_ok")
    val storageOk: Boolean = false,
    @SerialName("storage_error")
    val storageError: String = "",
    @SerialName("nas_free_bytes")
    val nasFreeBytes: Long = 0L,
    @SerialName("nas_total_bytes")
    val nasTotalBytes: Long = 0L,
    @SerialName("indexed_chapters")
    val indexedChapters: Int = 0,
    @SerialName("cache_used_bytes")
    val cacheUsedBytes: Long = 0L,
    @SerialName("cache_max_bytes")
    val cacheMaxBytes: Long = 0L,
)

@Serializable
data class RemoteManifestResponse(
    val revision: Long = 0L,
    val sources: Map<String, Map<String, List<String>>> = emptyMap(),
)

@Serializable
data class RemotePageInfo(
    val index: Int,
    val name: String,
    @SerialName("content_type")
    val contentType: String = "image/jpeg",
    val size: Long = 0L,
)

@Serializable
data class RemotePagesResponse(
    val pages: List<RemotePageInfo> = emptyList(),
)

@Serializable
data class RemoteReindexResponse(
    val added: Int = 0,
    val removed: Int = 0,
    val total: Int = 0,
)

@Serializable
data class RemoteRenameRequest(
    val type: String,
    val source: String,
    val manga: String = "",
    @SerialName("old_name")
    val oldName: String,
    @SerialName("new_name")
    val newName: String,
)

data class RemoteChapterRef(
    val sourceDir: String,
    val mangaDir: String,
    val chapterDir: String,
)

@Serializable
data class RemoteFetchPageRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)

@Serializable
data class RemoteFetchRequest(
    val source: String,
    val manga: String,
    val chapter: String,
    @SerialName("comic_info_xml")
    val comicInfoXml: String = "",
    val pages: List<RemoteFetchPageRequest>,
)

@Serializable
data class RemoteFetchJobSnapshot(
    @SerialName("job_id")
    val jobId: String,
    val source: String = "",
    val manga: String = "",
    val chapter: String = "",
    val status: String,
    @SerialName("total_pages")
    val totalPages: Int = 0,
    @SerialName("completed_pages")
    val completedPages: Int = 0,
    @SerialName("size_bytes")
    val sizeBytes: Long = 0L,
    val error: String = "",
) {
    companion object {
        const val STATUS_QUEUED = "queued"
        const val STATUS_RUNNING = "running"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_NEEDS_FALLBACK = "needs_fallback"
        const val STATUS_FAILED = "failed"
    }
}

@Serializable
data class RemoteSyncMetaResponse(
    val exists: Boolean = false,
    val revision: Long = 0L,
    @SerialName("size_bytes")
    val sizeBytes: Long = 0L,
    val sha256: String = "",
    @SerialName("device_name")
    val deviceName: String = "",
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
)

@Serializable
data class RemoteTranslateModelCooldown(
    val model: String = "",
    val reason: String = "",
    @SerialName("retry_in_sec")
    val retryInSec: Int = 0,
)

@Serializable
data class RemoteTranslateStatusResponse(
    val enabled: Boolean = false,
    @SerialName("base_url")
    val baseUrl: String = "",
    @SerialName("text_model")
    val textModel: String = "",
    @SerialName("text_fallback_models")
    val textFallbackModels: List<String> = emptyList(),
    @SerialName("vision_model")
    val visionModel: String = "",
    @SerialName("vision_fallback_models")
    val visionFallbackModels: List<String> = emptyList(),
    @SerialName("timeout_sec")
    val timeoutSec: Int = 90,
    @SerialName("using_override")
    val usingOverride: Boolean = false,
    val cooldowns: List<RemoteTranslateModelCooldown> = emptyList(),
    @SerialName("cached_pages")
    val cachedPages: Int = 0,
)

@Serializable
data class RemoteTranslateConfigResponse(
    val enabled: Boolean = false,
    @SerialName("base_url")
    val baseUrl: String = "",
    @SerialName("api_key_configured")
    val apiKeyConfigured: Boolean = false,
    @SerialName("api_key_masked")
    val apiKeyMasked: String = "",
    @SerialName("text_model")
    val textModel: String = "",
    @SerialName("text_fallback_models")
    val textFallbackModels: List<String> = emptyList(),
    @SerialName("vision_model")
    val visionModel: String = "",
    @SerialName("vision_fallback_models")
    val visionFallbackModels: List<String> = emptyList(),
    @SerialName("timeout_sec")
    val timeoutSec: Int = 90,
    @SerialName("using_override")
    val usingOverride: Boolean = false,
    val cooldowns: List<RemoteTranslateModelCooldown> = emptyList(),
)

@Serializable
data class RemoteTranslateConfigUpdateRequest(
    @SerialName("base_url")
    val baseUrl: String? = null,
    @SerialName("api_key")
    val apiKey: String? = null,
    @SerialName("text_model")
    val textModel: String? = null,
    @SerialName("text_fallback_models")
    val textFallbackModels: List<String>? = null,
    @SerialName("vision_model")
    val visionModel: String? = null,
    @SerialName("vision_fallback_models")
    val visionFallbackModels: List<String>? = null,
    @SerialName("timeout_sec")
    val timeoutSec: Int? = null,
)

@Serializable
data class RemoteTranslateModelInfo(
    val id: String,
    @SerialName("owned_by")
    val ownedBy: String = "",
)

@Serializable
data class RemoteTranslateModelsResponse(
    @SerialName("base_url")
    val baseUrl: String = "",
    val models: List<RemoteTranslateModelInfo> = emptyList(),
)

@Serializable
data class RemoteTranslateTestRequest(
    @SerialName("target_lang")
    val targetLang: String = "id",
    val model: String = "",
)

@Serializable
data class RemoteTranslateAttempt(
    val model: String = "",
    val ok: Boolean = false,
    val error: String = "",
)

@Serializable
data class RemoteTranslateTestResponse(
    val ok: Boolean = false,
    @SerialName("model_used")
    val modelUsed: String = "",
    @SerialName("fallback_used")
    val fallbackUsed: Boolean = false,
    @SerialName("sample_original")
    val sampleOriginal: String = "",
    @SerialName("sample_translated")
    val sampleTranslated: String = "",
    @SerialName("latency_ms")
    val latencyMs: Long = 0L,
    val error: String = "",
    val attempts: List<RemoteTranslateAttempt> = emptyList(),
)

@Serializable
data class RemoteTranslationBlock(
    val box: List<Double>,
    val original: String = "",
    val translated: String = "",
    @SerialName("bg_color")
    val bgColor: String = "#FFFFFF",
    @SerialName("text_color")
    val textColor: String = "#111111",
)

@Serializable
data class RemotePageTranslation(
    @SerialName("page_hash")
    val pageHash: String,
    @SerialName("target_lang")
    val targetLang: String,
    @SerialName("source_lang")
    val sourceLang: String = "auto",
    val engine: String = "",
    val blocks: List<RemoteTranslationBlock> = emptyList(),
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
    val cached: Boolean = false,
)

@Serializable
data class RemoteTranslateBlocksRequest(
    @SerialName("page_hash")
    val pageHash: String,
    @SerialName("target_lang")
    val targetLang: String,
    @SerialName("source_lang")
    val sourceLang: String = "auto",
    val force: Boolean = false,
    val blocks: List<RemoteTranslationBlock>,
)

@Serializable
data class RemoteTranslateVisionRequest(
    @SerialName("page_hash")
    val pageHash: String,
    @SerialName("target_lang")
    val targetLang: String,
    @SerialName("source_lang")
    val sourceLang: String = "auto",
    val force: Boolean = false,
    @SerialName("image_base64")
    val imageBase64: String,
    @SerialName("mime_type")
    val mimeType: String = "image/jpeg",
)

sealed interface RemoteVisionResult {
    data class Success(val translation: RemotePageTranslation) : RemoteVisionResult
    data class NeedsOcrFallback(val reason: String) : RemoteVisionResult
}

@Serializable
data class RemoteTranslatedChapterRequest(
    val source: String,
    val manga: String,
    val chapter: String,
    @SerialName("target_lang")
    val targetLang: String,
    @SerialName("pages_done")
    val pagesDone: Int = 0,
    @SerialName("total_pages")
    val totalPages: Int = 0,
)

@Serializable
data class RemoteTranslatedChapterDetail(
    @SerialName("pages_done")
    val pagesDone: Int = 0,
    @SerialName("total_pages")
    val totalPages: Int = 0,
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
)

@Serializable
data class RemoteTranslatedChaptersManifest(
    val languages: Map<String, Map<String, Map<String, List<String>>>> = emptyMap(),
    val details: Map<String, Map<String, Map<String, Map<String, RemoteTranslatedChapterDetail>>>> = emptyMap(),
)

@Serializable
data class RemoteTranslateClientLogRequest(
    val level: String,
    val message: String,
)

@Serializable
data class RemoteTranslateJobPage(
    val index: Int,
    @SerialName("page_hash")
    val pageHash: String,
    val blocks: List<RemoteTranslationBlock> = emptyList(),
    @SerialName("already_cached")
    val alreadyCached: Boolean = false,
)

@Serializable
data class RemoteTranslateJobRequest(
    val source: String,
    val manga: String,
    val chapter: String,
    @SerialName("manga_title")
    val mangaTitle: String = "",
    @SerialName("chapter_name")
    val chapterName: String = "",
    @SerialName("manga_id")
    val mangaId: Long = 0L,
    @SerialName("chapter_id")
    val chapterId: Long = 0L,
    @SerialName("target_lang")
    val targetLang: String = "id",
    @SerialName("source_lang")
    val sourceLang: String = "auto",
    val pages: List<RemoteTranslateJobPage>,
)

@Serializable
data class RemoteTranslateJobSnapshot(
    @SerialName("job_id")
    val jobId: String,
    val source: String = "",
    val manga: String = "",
    val chapter: String = "",
    @SerialName("manga_title")
    val mangaTitle: String = "",
    @SerialName("chapter_name")
    val chapterName: String = "",
    @SerialName("manga_id")
    val mangaId: Long = 0L,
    @SerialName("chapter_id")
    val chapterId: Long = 0L,
    @SerialName("target_lang")
    val targetLang: String = "id",
    @SerialName("source_lang")
    val sourceLang: String = "auto",
    val status: String = "",
    @SerialName("total_pages")
    val totalPages: Int = 0,
    @SerialName("completed_pages")
    val completedPages: Int = 0,
    @SerialName("failed_pages")
    val failedPages: Int = 0,
    @SerialName("last_error")
    val lastError: String = "",
    @SerialName("created_at")
    val createdAt: Long = 0L,
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
)

@Serializable
data class RemoteTranslateJobsResponse(
    val jobs: List<RemoteTranslateJobSnapshot> = emptyList(),
)
