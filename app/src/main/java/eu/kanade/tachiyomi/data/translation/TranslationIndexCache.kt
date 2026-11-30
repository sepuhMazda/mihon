package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.util.AtomicFile
import androidx.core.util.writeBytes
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.remote.RemoteStorageClient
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

/**
 * In-memory, disk-persisted, and NAS-synced index of translated chapters per target language,
 * powering O(1) Library Home and Chapter List badges across devices.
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
        get() = AtomicFile(File(context.noBackupFilesDir, "translated_chapters_v1.json"))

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

    fun getTranslatedChapterCount(
        mangaTitle: String,
        sourceId: Long,
        targetLang: String = translationPreferences.targetLang.get(),
    ): Int {
        val langKey = targetLang.lowercase()
        val sourceDirKey = sourceDirLowerById[sourceId] ?: return 0
        val mangaDirKey = downloadProvider.getMangaDirName(mangaTitle).lowercase()
        return snapshot.byLang[langKey]?.get(sourceDirKey)?.get(mangaDirKey)?.size ?: 0
    }

    fun getTranslatedChapterIds(
        chapters: List<Chapter>,
        mangaTitle: String,
        sourceId: Long,
        targetLang: String = translationPreferences.targetLang.get(),
    ): Set<Long> {
        val langKey = targetLang.lowercase()
        val sourceDirKey = sourceDirLowerById[sourceId] ?: return emptySet()
        val mangaDirKey = downloadProvider.getMangaDirName(mangaTitle).lowercase()
        val translatedChapters = snapshot.byLang[langKey]?.get(sourceDirKey)?.get(mangaDirKey) ?: return emptySet()
        if (translatedChapters.isEmpty()) return emptySet()

        return chapters
            .filter { ch ->
                downloadProvider.getValidChapterDirNames(ch.name, ch.scanlator, ch.url)
                    .any { it.removeSuffix(".cbz").lowercase() in translatedChapters }
            }
            .mapTo(HashSet()) { it.id }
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

        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                val updatedLangs = snapshot.raw.languages.toMutableMap()
                val sourcesMap = updatedLangs[lang].orEmpty().toMutableMap()
                val mangasMap = sourcesMap[sourceDir].orEmpty().toMutableMap()
                val chaptersSet = mangasMap[mangaDir].orEmpty().toMutableSet()
                val added = chaptersSet.add(chapterDir)
                if (added) {
                    mangasMap[mangaDir] = chaptersSet.sorted()
                    sourcesMap[sourceDir] = mangasMap
                    updatedLangs[lang] = sourcesMap
                    val newRaw = RemoteTranslatedChaptersManifest(languages = updatedLangs)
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
                            pagesDone = pagesDone,
                            totalPages = totalPages,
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
        fun ingest(m: RemoteTranslatedChaptersManifest) {
            for ((lang, sources) in m.languages) {
                val targetSources = mergedLangs.getOrPut(lang.lowercase()) { mutableMapOf() }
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
        }
        ingest(local)
        ingest(remote)
        return RemoteTranslatedChaptersManifest(
            languages = mergedLangs.mapValues { (_, sources) ->
                sources.mapValues { (_, mangas) ->
                    mangas.mapValues { (_, chapters) -> chapters.sorted() }
                }
            },
        )
    }

    private fun buildSnapshot(manifest: RemoteTranslatedChaptersManifest): Snapshot {
        val byLang = mutableMapOf<String, MutableMap<String, MutableMap<String, MutableSet<String>>>>()
        for ((lang, sources) in manifest.languages) {
            val langMap = byLang.getOrPut(lang.lowercase()) { mutableMapOf() }
            for ((src, mangas) in sources) {
                val srcMap = langMap.getOrPut(src.lowercase()) { mutableMapOf() }
                for ((manga, chapters) in mangas) {
                    val chSet = srcMap.getOrPut(manga.lowercase()) { mutableSetOf() }
                    for (ch in chapters) {
                        chSet.add(ch.removeSuffix(".cbz").lowercase())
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
        val byLang: Map<String, Map<String, Map<String, Set<String>>>>,
    ) {
        companion object {
            val EMPTY = Snapshot(RemoteTranslatedChaptersManifest(), emptyMap())
        }
    }
}
