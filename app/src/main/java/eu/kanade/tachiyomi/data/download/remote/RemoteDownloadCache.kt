package eu.kanade.tachiyomi.data.download.remote

import android.content.Context
import android.util.AtomicFile
import androidx.core.util.writeBytes
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.RemoteStoragePreferences
import java.io.File
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * In-memory and disk-persisted manifest of chapters stored on the Remote NAS server.
 *
 * Tracks [SourceManager.sources] live so chapters on NAS are recognized immediately
 * whenever an extension finishes loading or is trusted after the manifest was fetched.
 */
@Inject
@SingleIn(AppScope::class)
class RemoteDownloadCache(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val preferences: RemoteStoragePreferences,
    private val client: RemoteStorageClient,
    private val provider: DownloadProvider,
    private val sourceManager: SourceManager,
    private val json: Json,
) {

    private val _changes = Channel<Unit>(Channel.UNLIMITED)
    val changes = _changes.receiveAsFlow()
        .shareIn(scope, SharingStarted.Lazily, 0)

    private val mutex = Mutex()

    @Volatile
    private var snapshot: RemoteSnapshot = RemoteSnapshot.EMPTY

    @Volatile
    private var sourceDirLowerById: Map<Long, String> = emptyMap()

    @Volatile
    private var lastRenew = 0L

    private var refreshJob: Job? = null

    private val diskCacheFile: AtomicFile
        get() = AtomicFile(File(context.cacheDir, "remote_dl_manifest_v1.json"))

    init {
        scope.launch(Dispatchers.IO) {
            loadFromDisk()
            rebuildSourceIndex(sourceManager.getAll())
            if (preferences.isConfiguredAndEnabled()) {
                refresh(force = true)
            }
        }

        // Keep sourceId -> sourceDirName always fresh when extensions load, update, or get trusted.
        sourceManager.sources
            .onEach { loadedSources ->
                rebuildSourceIndex(loadedSources)
                if (isEnabled() && snapshot.raw.sources.isNotEmpty()) {
                    _changes.trySend(Unit)
                }
            }
            .launchIn(scope)

        combine(
            preferences.enabled.changes(),
            preferences.primaryUrl.changes(),
            preferences.fallbackUrl.changes(),
            preferences.apiToken.changes(),
        ) { enabled, primary, fallback, token ->
            listOf(enabled, primary, fallback, token)
        }
            .drop(1)
            .onEach {
                client.invalidateEndpointCache()
                if (preferences.isConfiguredAndEnabled()) {
                    refresh(force = true)
                } else {
                    clear()
                }
            }
            .launchIn(scope)
    }

    fun isEnabled(): Boolean = preferences.isConfiguredAndEnabled()

    fun getDownloadedChapterIds(chapters: List<Chapter>, mangaTitle: String, sourceId: Long): Set<Long> {
        if (!isEnabled()) return emptySet()
        maybeRefresh()

        val mangaEntry = resolveMangaEntry(sourceId, mangaTitle) ?: return emptySet()
        if (mangaEntry.chapters.isEmpty()) return emptySet()

        return chapters
            .filter { chapter ->
                provider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
                    .any { it.removeSuffix(".cbz").lowercase() in mangaEntry.chaptersLower }
            }
            .mapTo(HashSet()) { it.id }
    }

    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        sourceId: Long,
    ): Boolean {
        if (!isEnabled()) return false
        maybeRefresh()

        val mangaEntry = resolveMangaEntry(sourceId, mangaTitle) ?: return false
        return provider.getValidChapterDirNames(chapterName, chapterScanlator, chapterUrl)
            .any { it.removeSuffix(".cbz").lowercase() in mangaEntry.chaptersLower }
    }

    fun findChapter(source: Source, mangaTitle: String, chapter: Chapter): RemoteChapterRef? {
        if (!isEnabled()) return null
        maybeRefresh()

        val mangaEntry = resolveMangaEntry(source, mangaTitle) ?: return null
        val matched = provider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
            .map { it.removeSuffix(".cbz") }
            .firstNotNullOfOrNull { candidate -> mangaEntry.chaptersByLower[candidate.lowercase()] }
            ?: return null

        return RemoteChapterRef(
            sourceDir = mangaEntry.sourceDir,
            mangaDir = mangaEntry.mangaDir,
            chapterDir = matched,
        )
    }

    fun getChaptersForManga(mangaTitle: String, sourceId: Long): Set<String> {
        if (!isEnabled()) return emptySet()
        maybeRefresh()
        return resolveMangaEntry(sourceId, mangaTitle)?.chapters ?: emptySet()
    }

    fun getAllChaptersBySourceLower(sourceId: Long): Map<String, Set<String>> {
        if (!isEnabled()) return emptyMap()
        maybeRefresh()
        val sourceDirKey = sourceDirLowerById[sourceId] ?: return emptyMap()
        val mangaEntries = snapshot.bySourceDirLower[sourceDirKey] ?: return emptyMap()
        return mangaEntries.mapValues { it.value.chapters }
    }

    fun getRawManifest(): RemoteManifestResponse = snapshot.raw

    suspend fun addChapter(sourceDir: String, mangaDir: String, chapterDir: String, sourceId: Long) {
        val normalizedChapter = chapterDir.removeSuffix(".cbz")
        mutex.withLock {
            val updatedSources = snapshot.raw.sources.toMutableMap()
            val mangas = updatedSources[sourceDir].orEmpty().toMutableMap()
            val chapters = mangas[mangaDir].orEmpty().toMutableSet()
            chapters += normalizedChapter
            mangas[mangaDir] = chapters.sorted()
            updatedSources[sourceDir] = mangas

            val newRaw = snapshot.raw.copy(sources = updatedSources)
            snapshot = buildSnapshot(newRaw)
            if (sourceId !in sourceDirLowerById) {
                sourceDirLowerById = sourceDirLowerById + (sourceId to sourceDir.lowercase())
            }
            persistToDisk(newRaw)
        }
        _changes.trySend(Unit)
    }

    suspend fun removeChapters(chapters: List<Chapter>, manga: Manga, source: Source) {
        val sourceDir = provider.getSourceDirName(source)
        val mangaDir = provider.getMangaDirName(manga.title)
        val toRemoveLower = chapters
            .flatMap { provider.getValidChapterDirNames(it.name, it.scanlator, it.url) }
            .map { it.removeSuffix(".cbz").lowercase() }
            .toSet()

        mutex.withLock {
            val existing = resolveMangaEntry(source, manga.title)
            val actualSourceDir = existing?.sourceDir ?: sourceDir
            val actualMangaDir = existing?.mangaDir ?: mangaDir

            val updatedSources = snapshot.raw.sources.toMutableMap()
            val mangas = updatedSources[actualSourceDir]?.toMutableMap() ?: return@withLock
            val currentChapters = mangas[actualMangaDir]?.toMutableList() ?: return@withLock
            currentChapters.removeAll { it.removeSuffix(".cbz").lowercase() in toRemoveLower }
            if (currentChapters.isEmpty()) {
                mangas.remove(actualMangaDir)
            } else {
                mangas[actualMangaDir] = currentChapters.sorted()
            }
            if (mangas.isEmpty()) {
                updatedSources.remove(actualSourceDir)
            } else {
                updatedSources[actualSourceDir] = mangas
            }

            val newRaw = snapshot.raw.copy(sources = updatedSources)
            snapshot = buildSnapshot(newRaw)
            persistToDisk(newRaw)
        }
        _changes.trySend(Unit)
    }

    suspend fun removeManga(manga: Manga, source: Source) {
        val sourceDir = provider.getSourceDirName(source)
        val mangaDir = provider.getMangaDirName(manga.title)
        mutex.withLock {
            val existing = resolveMangaEntry(source, manga.title)
            val actualSourceDir = existing?.sourceDir ?: sourceDir
            val actualMangaDir = existing?.mangaDir ?: mangaDir

            val updatedSources = snapshot.raw.sources.toMutableMap()
            val mangas = updatedSources[actualSourceDir]?.toMutableMap() ?: return@withLock
            mangas.remove(actualMangaDir)
            if (mangas.isEmpty()) {
                updatedSources.remove(actualSourceDir)
            } else {
                updatedSources[actualSourceDir] = mangas
            }
            val newRaw = snapshot.raw.copy(sources = updatedSources)
            snapshot = buildSnapshot(newRaw)
            persistToDisk(newRaw)
        }
        _changes.trySend(Unit)
    }

    suspend fun renameManga(manga: Manga, source: Source, newTitle: String) {
        val newMangaDir = provider.getMangaDirName(newTitle)
        mutex.withLock {
            val existing = resolveMangaEntry(source, manga.title) ?: return@withLock
            val updatedSources = snapshot.raw.sources.toMutableMap()
            val mangas = updatedSources[existing.sourceDir]?.toMutableMap() ?: return@withLock
            val oldChapters = mangas.remove(existing.mangaDir) ?: return@withLock
            mangas[newMangaDir] = (mangas[newMangaDir].orEmpty() + oldChapters).distinct().sorted()
            updatedSources[existing.sourceDir] = mangas

            val newRaw = snapshot.raw.copy(sources = updatedSources)
            snapshot = buildSnapshot(newRaw)
            persistToDisk(newRaw)
        }
        _changes.trySend(Unit)
    }

    fun refresh(force: Boolean = false) {
        if (!isEnabled()) return
        if (!force && (lastRenew + RENEW_INTERVAL_MS >= System.currentTimeMillis() || refreshJob?.isActive == true)) {
            return
        }
        refreshJob?.cancel()
        refreshJob = scope.launch(Dispatchers.IO) {
            rebuildSourceIndex(sourceManager.getAll())
            val result = client.getManifest()
            result.onSuccess { manifest ->
                mutex.withLock {
                    snapshot = buildSnapshot(manifest)
                    persistToDisk(manifest)
                    lastRenew = System.currentTimeMillis()
                }
                _changes.trySend(Unit)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) { "RemoteDownloadCache: failed to fetch manifest" }
                lastRenew = System.currentTimeMillis() - RENEW_INTERVAL_MS + RETRY_BACKOFF_MS
            }
        }
    }

    private suspend fun rebuildSourceIndex(loadedSources: List<Source>) {
        val allSources = loadedSources + sourceManager.getStubSources()
        val map = HashMap<Long, String>(allSources.size)
        for (source in allSources) {
            map[source.id] = provider.getSourceDirName(source).lowercase()
        }
        sourceDirLowerById = map
    }

    private fun resolveMangaEntry(sourceId: Long, mangaTitle: String): RemoteMangaEntry? {
        val sourceDirKey = sourceDirLowerById[sourceId] ?: return null
        val mangaDirKey = provider.getMangaDirName(mangaTitle).lowercase()
        return snapshot.bySourceDirLower[sourceDirKey]?.get(mangaDirKey)
    }

    private fun resolveMangaEntry(source: Source, mangaTitle: String): RemoteMangaEntry? {
        val sourceDirKey = provider.getSourceDirName(source).lowercase()
        val mangaDirKey = provider.getMangaDirName(mangaTitle).lowercase()
        return snapshot.bySourceDirLower[sourceDirKey]?.get(mangaDirKey)
    }

    private fun maybeRefresh() {
        if (lastRenew + RENEW_INTERVAL_MS < System.currentTimeMillis() && refreshJob?.isActive != true) {
            refresh(force = false)
        }
    }

    private suspend fun clear() {
        mutex.withLock {
            snapshot = RemoteSnapshot.EMPTY
            lastRenew = 0L
            diskCacheFile.delete()
        }
        _changes.trySend(Unit)
    }

    private suspend fun loadFromDisk() {
        if (!diskCacheFile.baseFile.exists()) return
        try {
            val rawText = diskCacheFile.openRead().bufferedReader().use { it.readText() }
            val manifest = json.decodeFromString<RemoteManifestResponse>(rawText)
            mutex.withLock {
                snapshot = buildSnapshot(manifest)
            }
            _changes.trySend(Unit)
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "RemoteDownloadCache: failed to load disk snapshot" }
            diskCacheFile.delete()
        }
    }

    private fun persistToDisk(manifest: RemoteManifestResponse) {
        try {
            val bytes = json.encodeToString(RemoteManifestResponse.serializer(), manifest).toByteArray()
            diskCacheFile.writeBytes(bytes)
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "RemoteDownloadCache: failed to persist disk snapshot" }
        }
    }

    private fun buildSnapshot(manifest: RemoteManifestResponse): RemoteSnapshot {
        val bySourceDirLower = mutableMapOf<String, MutableMap<String, RemoteMangaEntry>>()
        for ((sourceDir, mangaMap) in manifest.sources) {
            val targetMangaMap = bySourceDirLower.getOrPut(sourceDir.lowercase()) { mutableMapOf() }
            for ((mangaDir, chapterList) in mangaMap) {
                val normalized = chapterList.map { it.removeSuffix(".cbz") }
                val byLower = normalized.associateBy { it.lowercase() }
                targetMangaMap[mangaDir.lowercase()] = RemoteMangaEntry(
                    sourceDir = sourceDir,
                    mangaDir = mangaDir,
                    chapters = normalized.toSet(),
                    chaptersByLower = byLower,
                )
            }
        }
        return RemoteSnapshot(raw = manifest, bySourceDirLower = bySourceDirLower)
    }

    private data class RemoteMangaEntry(
        val sourceDir: String,
        val mangaDir: String,
        val chapters: Set<String>,
        val chaptersByLower: Map<String, String>,
    ) {
        val chaptersLower: Set<String> get() = chaptersByLower.keys
    }

    private data class RemoteSnapshot(
        val raw: RemoteManifestResponse,
        val bySourceDirLower: Map<String, Map<String, RemoteMangaEntry>>,
    ) {
        companion object {
            val EMPTY = RemoteSnapshot(RemoteManifestResponse(), emptyMap())
        }
    }

    companion object {
        private val RENEW_INTERVAL_MS = 5.minutes.inWholeMilliseconds
        private val RETRY_BACKOFF_MS = 30.seconds.inWholeMilliseconds
    }
}
