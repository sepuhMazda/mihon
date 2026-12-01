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
data class RemoteTranslateStatusResponse(
    val enabled: Boolean = false,
    @SerialName("base_url")
    val baseUrl: String = "",
    @SerialName("text_model")
    val textModel: String = "",
    @SerialName("vision_model")
    val visionModel: String = "",
    @SerialName("cached_pages")
    val cachedPages: Int = 0,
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
data class RemoteTranslatedChaptersManifest(
    val languages: Map<String, Map<String, Map<String, List<String>>>> = emptyMap(),
)

@Serializable
data class RemoteTranslateClientLogRequest(
    val level: String,
    val message: String,
)
