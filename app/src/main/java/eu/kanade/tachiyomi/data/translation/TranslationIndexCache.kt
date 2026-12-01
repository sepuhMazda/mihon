package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.util.AtomicFile
import androidx.core.util.writeBytes
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.remote.RemoteStorageClient
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslatedChapterDetail
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslatedChapterRequest
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslatedChaptersManifest
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.RemoteStoragePreferences
import tachiyomi.domain.storage.service.TranslationPreferences
import java.io.File

data class ChapterTranslationStats(
    val pagesDone: Int = 0,
    val totalPages: Int = 0,
) {
    val isComplete: Boolean
        get() = totalPages > 0 && pagesDone >= totalPages
}

data class MangaTranslationSummary(
    val translatedChapters: Int = 0,
    val completeChapters: Int = 0,
    val singleChapterPagesDone: Int = 0,
    val singleChapterTotalPages: Int = 0,
) {
    val hasAnyTranslation: Boolean
        get() = translatedChapters > 0

    val isFullyTranslated: Boolean
        get() = translatedChapters > 0 &&
            completeChapters == translatedChapters &&
            (
                translatedChapters > 1 ||
                    singleChapterTotalPages <= 0 ||
                    singleChapterPagesDone >= singleChapterTotalPages
                )
}

/**
 * In-memory, disk-persisted, and NAS-synced index of translated chapters (including per-chapter
 * page counts) per target language, powering O(1) Library Home and Chapter List indicators.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationIndexCache(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val remoteStoragePreferences: RemoteStoragePreferences,
    private val translationPreferences: TranslationPreferences,
    private val remoteStorageClient: RemoteStorageClient,
    private val downloadProvider: DownloadProvider,
    private val sourceManager: SourceManager,
    private val json: Json,
) {

    private val mutex = Mutex()

    // Monotonic revision counter emitted whenever translated chapters or loaded sources change.
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Volatile
    private var snapshot: Snapshot = Snapshot.EMPTY

    @Volatile
    private var sourceDirLowerById: Map<Long, String> = emptyMap()

    private val diskCacheFile: AtomicFile
        get() = AtomicFile(File(context.noBackupFilesDir, "translated_chapters_v2.json"))

    init {
        scope.launch(Dispatchers.IO) {
            loadFromDisk()
            rebuildSourceIndex(sourceManager.getAll())
            if (remoteStoragePreferences.isConfiguredAndEnabled()) {
                refresh()
            }
        }

        sourceManager.sources
            .onEach { loadedSources ->
                rebuildSourceIndex(loadedSources)
                bumpRevision()
            }
            .launchIn(scope)

        combine(
            remoteStoragePreferences.enabled.changes(),
            remoteStoragePreferences.primaryUrl.changes(),
            remoteStoragePreferences.fallbackUrl.changes(),
            remoteStoragePreferences.apiToken.changes(),
        ) { a, b, c, d -> listOf(a, b, c, d) }
            .drop(1)
            .onEach {
                if (remoteStoragePreferences.isConfiguredAndEnabled()) {
                    refresh()
                }
            }
            .launchIn(scope)
    }

    fun getMangaSummary(
        mangaTitle: String,
        sourceId: Long,
        targetLang: String = translationPreferences.targetLang.get(),
    ): MangaTranslationSummary {
        val langKey = targetLang.lowercase()
        val sourceDirKey = sourceDirLowerById[sourceId] ?: return MangaTranslationSummary()
        val mangaDirKey = downloadProvider.getMangaDirName(mangaTitle).lowercase()
        val chaptersMap = snapshot.byLang[langKey]?.get(sourceDirKey)?.get(mangaDirKey)
            ?: return MangaTranslationSummary()
        if (chaptersMap.isEmpty()) return MangaTranslationSummary()

        val completeCount = chaptersMap.values.count { it.isComplete }
        val single = if (chaptersMap.size == 1) chaptersMap.values.first() else null
        return MangaTranslationSummary(
            translatedChapters = chaptersMap.size,
            completeChapters = completeCount,
            singleChapterPagesDone = single?.pagesDone ?: 0,
            singleChapterTotalPages = single?.totalPages ?: 0,
        )
    }

    fun getTranslatedChapterCount(
        mangaTitle: String,
        sourceId: Long,
        targetLang: String = translationPreferences.targetLang.get(),
    ): Int = getMangaSummary(mangaTitle, sourceId, targetLang).translatedChapters

    fun getChapterStats(
        chapters: List<Chapter>,
        mangaTitle: String,
        sourceId: Long,
        targetLang: String = translationPreferences.targetLang.get(),
    ): Map<Long, ChapterTranslationStats> {
        val langKey = targetLang.lowercase()
        val sourceDirKey = sourceDirLowerById[sourceId] ?: return emptyMap()
        val mangaDirKey = downloadProvider.getMangaDirName(mangaTitle).lowercase()
        val translatedChapters = snapshot.byLang[langKey]?.get(sourceDirKey)?.get(mangaDirKey) ?: return emptyMap()
        if (translatedChapters.isEmpty()) return emptyMap()

        val result = HashMap<Long, ChapterTranslationStats>()
        for (ch in chapters) {
            val matched = downloadProvider.getValidChapterDirNames(ch.name, ch.scanlator, ch.url)
                .firstNotNullOfOrNull { translatedChapters[it.removeSuffix(".cbz").lowercase()] }
            if (matched != null) {
                result[ch.id] = matched
            }
        }
        return result
    }

    fun getChapterStat(
        chapter: Chapter,
        mangaTitle: String,
        sourceId: Long,
        targetLang: String = translationPreferences.targetLang.get(),
    ): ChapterTranslationStats? {
        return getChapterStats(listOf(chapter), mangaTitle, sourceId, targetLang)[chapter.id]
    }

    fun markChapterTranslated(
        source: Source,
        mangaTitle: String,
        chapter: Chapter,
        targetLang: String = translationPreferences.targetLang.get(),
        pagesDone: Int = 1,
        totalPages: Int = 1,
    ) {
        val sourceDir = downloadProvider.getSourceDirName(source)
        val mangaDir = downloadProvider.getMangaDirName(mangaTitle)
        val chapterDir = downloadProvider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
            .removeSuffix(".cbz")
        val lang = targetLang.lowercase()
        val nowSec = System.currentTimeMillis() / 1000L

        scope.launch(Dispatchers.IO) {
            var syncedPagesDone = pagesDone
            var syncedTotalPages = totalPages

            mutex.withLock {
                val updatedLangs = snapshot.raw.languages.toMutableMap()
                val sourcesMap = updatedLangs[lang].orEmpty().toMutableMap()
                val mangasMap = sourcesMap[sourceDir].orEmpty().toMutableMap()
                val chaptersSet = mangasMap[mangaDir].orEmpty().toMutableSet()
                val addedChapter = chaptersSet.add(chapterDir)

                val updatedDetails = snapshot.raw.details.toMutableMap()
                val detSources = updatedDetails[lang].orEmpty().toMutableMap()
                val detMangas = detSources[sourceDir].orEmpty().toMutableMap()
                val detChapters = detMangas[mangaDir].orEmpty().toMutableMap()
                val prev = detChapters[chapterDir]
                val nextDone = maxOf(prev?.pagesDone ?: 0, pagesDone)
                val nextTotal = maxOf(prev?.totalPages ?: 0, totalPages, nextDone)
                syncedPagesDone = nextDone
                syncedTotalPages = nextTotal

                val changedDetail = prev == null || prev.pagesDone != nextDone || prev.totalPages != nextTotal
                if (addedChapter || changedDetail) {
                    mangasMap[mangaDir] = chaptersSet.sorted()
                    sourcesMap[sourceDir] = mangasMap
                    updatedLangs[lang] = sourcesMap

                    detChapters[chapterDir] = RemoteTranslatedChapterDetail(
                        pagesDone = nextDone,
                        totalPages = nextTotal,
                        updatedAt = nowSec,
                    )
                    detMangas[mangaDir] = detChapters
                    detSources[sourceDir] = detMangas
                    updatedDetails[lang] = detSources

                    val newRaw = RemoteTranslatedChaptersManifest(
                        languages = updatedLangs,
                        details = updatedDetails,
                    )
                    snapshot = buildSnapshot(newRaw)
                    if (source.id !in sourceDirLowerById) {
                        sourceDirLowerById = sourceDirLowerById + (source.id to sourceDir.lowercase())
                    }
                    persistToDisk(newRaw)
                }
            }
            bumpRevision()

            if (remoteStoragePreferences.isConfiguredAndEnabled()) {
                runCatching {
                    remoteStorageClient.markChapterTranslated(
                        RemoteTranslatedChapterRequest(
                            source = sourceDir,
                            manga = mangaDir,
                            chapter = chapterDir,
                            targetLang = lang,
                            pagesDone = syncedPagesDone,
                            totalPages = syncedTotalPages,
                        ),
                    )
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    logcat(LogPriority.WARN, e) { "TranslationIndexCache: failed to sync chapter mark to NAS" }
                }
            }
        }
    }

    fun refresh() {
        if (!remoteStoragePreferences.isConfiguredAndEnabled()) return
        scope.launch(Dispatchers.IO) {
            rebuildSourceIndex(sourceManager.getAll())
            remoteStorageClient.getTranslatedChaptersManifest()
                .onSuccess { remote ->
                    mutex.withLock {
                        val merged = mergeManifests(snapshot.raw, remote)
                        snapshot = buildSnapshot(merged)
                        persistToDisk(merged)
                    }
                    bumpRevision()
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    logcat(LogPriority.WARN, e) { "TranslationIndexCache: failed to fetch manifest from NAS" }
                }
        }
    }

    private suspend fun rebuildSourceIndex(loadedSources: List<Source>) {
        val allSources = loadedSources + sourceManager.getStubSources()
        val map = HashMap<Long, String>(allSources.size)
        for (source in allSources) {
            map[source.id] = downloadProvider.getSourceDirName(source).lowercase()
        }
        sourceDirLowerById = map
    }

    private suspend fun loadFromDisk() {
        if (!diskCacheFile.baseFile.exists()) return
        try {
            val rawText = diskCacheFile.openRead().bufferedReader().use { it.readText() }
            val manifest = json.decodeFromString<RemoteTranslatedChaptersManifest>(rawText)
            mutex.withLock {
                snapshot = buildSnapshot(manifest)
            }
            bumpRevision()
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "TranslationIndexCache: failed to load disk cache" }
            diskCacheFile.delete()
        }
    }

    private fun persistToDisk(manifest: RemoteTranslatedChaptersManifest) {
        try {
            val bytes = json.encodeToString(RemoteTranslatedChaptersManifest.serializer(), manifest).toByteArray()
            diskCacheFile.writeBytes(bytes)
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "TranslationIndexCache: failed to persist disk cache" }
        }
    }

    private fun mergeManifests(
        local: RemoteTranslatedChaptersManifest,
        remote: RemoteTranslatedChaptersManifest,
    ): RemoteTranslatedChaptersManifest {
        val mergedLangs = mutableMapOf<String, MutableMap<String, MutableMap<String, MutableSet<String>>>>()
        val mergedDetails = mutableMapOf<
            String,
            MutableMap<String, MutableMap<String, MutableMap<String, RemoteTranslatedChapterDetail>>>,
            >()

        fun ingest(m: RemoteTranslatedChaptersManifest) {
            for ((lang, sources) in m.languages) {
                val lKey = lang.lowercase()
                val targetSources = mergedLangs.getOrPut(lKey) { mutableMapOf() }
                for ((src, mangas) in sources) {
                    val targetMangas = targetSources.getOrPut(src) { mutableMapOf() }
                    for ((manga, chapters) in mangas) {
                        val targetChapters = targetMangas.getOrPut(manga) { mutableSetOf() }
                        for (ch in chapters) {
                            targetChapters.add(ch.removeSuffix(".cbz"))
                        }
                    }
                }
            }
            for ((lang, sources) in m.details) {
                val lKey = lang.lowercase()
                val targetSources = mergedDetails.getOrPut(lKey) { mutableMapOf() }
                for ((src, mangas) in sources) {
                    val targetMangas = targetSources.getOrPut(src) { mutableMapOf() }
                    for ((manga, chapters) in mangas) {
                        val targetChapters = targetMangas.getOrPut(manga) { mutableMapOf() }
                        for ((ch, detail) in chapters) {
                            val chKey = ch.removeSuffix(".cbz")
                            val prev = targetChapters[chKey]
                            targetChapters[chKey] = if (prev == null) {
                                detail
                            } else {
                                RemoteTranslatedChapterDetail(
                                    pagesDone = maxOf(prev.pagesDone, detail.pagesDone),
                                    totalPages = maxOf(prev.totalPages, detail.totalPages),
                                    updatedAt = maxOf(prev.updatedAt, detail.updatedAt),
                                )
                            }
                        }
                    }
                }
            }
        }
        ingest(local)
        ingest(remote)

        return RemoteTranslatedChaptersManifest(
            languages = mergedLangs.mapValues { (_, sources) ->
                sources.mapValues { (_, mangas) ->
                    mangas.mapValues { (_, chapters) -> chapters.sorted() }
                }
            },
            details = mergedDetails.mapValues { (_, sources) ->
                sources.mapValues { (_, mangas) ->
                    mangas.mapValues { (_, chapters) -> chapters.toMap() }
                }
            },
        )
    }

    private fun buildSnapshot(manifest: RemoteTranslatedChaptersManifest): Snapshot {
        val byLang =
            mutableMapOf<String, MutableMap<String, MutableMap<String, MutableMap<String, ChapterTranslationStats>>>>()

        for ((lang, sources) in manifest.languages) {
            val langMap = byLang.getOrPut(lang.lowercase()) { mutableMapOf() }
            for ((src, mangas) in sources) {
                val srcMap = langMap.getOrPut(src.lowercase()) { mutableMapOf() }
                for ((manga, chapters) in mangas) {
                    val chMap = srcMap.getOrPut(manga.lowercase()) { mutableMapOf() }
                    for (ch in chapters) {
                        val chKey = ch.removeSuffix(".cbz").lowercase()
                        chMap.putIfAbsent(chKey, ChapterTranslationStats())
                    }
                }
            }
        }

        for ((lang, sources) in manifest.details) {
            val langMap = byLang.getOrPut(lang.lowercase()) { mutableMapOf() }
            for ((src, mangas) in sources) {
                val srcMap = langMap.getOrPut(src.lowercase()) { mutableMapOf() }
                for ((manga, chapters) in mangas) {
                    val chMap = srcMap.getOrPut(manga.lowercase()) { mutableMapOf() }
                    for ((ch, detail) in chapters) {
                        val chKey = ch.removeSuffix(".cbz").lowercase()
                        val prev = chMap[chKey]
                        chMap[chKey] = ChapterTranslationStats(
                            pagesDone = maxOf(prev?.pagesDone ?: 0, detail.pagesDone),
                            totalPages = maxOf(prev?.totalPages ?: 0, detail.totalPages),
                        )
                    }
                }
            }
        }
        return Snapshot(raw = manifest, byLang = byLang)
    }

    private fun bumpRevision() {
        _revision.value += 1L
    }

    private data class Snapshot(
        val raw: RemoteTranslatedChaptersManifest,
        val byLang: Map<String, Map<String, Map<String, Map<String, ChapterTranslationStats>>>>,
    ) {
        companion object {
            val EMPTY = Snapshot(RemoteTranslatedChaptersManifest(), emptyMap())
        }
    }
}
