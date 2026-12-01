package eu.kanade.tachiyomi.data.translation

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.EpubPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.loader.RemoteDownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import mihon.core.metro.AppCoroutineScope
import mihon.data.cache.ChapterCache
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.RemoteStoragePreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Format

data class ChapterTranslationProgress(
    val mangaId: Long,
    val mangaTitle: String = "",
    val chapterId: Long,
    val chapterName: String = "",
    val completedPages: Int = 0,
    val totalPages: Int = 0,
    val failedPages: Int = 0,
    val queued: Boolean = true,
)

/**
 * Translates full chapters in the background so every page is pre-cached on Jetson/NAS
 * and exposes live per-chapter progress for UI indicators in Library and Manga screens.
 */
@Inject
@SingleIn(AppScope::class)
class ChapterTranslationManager(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val context: Context,
    private val sourceManager: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val chapterCache: ChapterCache,
    private val remoteStoragePreferences: RemoteStoragePreferences,
    private val translationRepository: TranslationRepository,
    private val translationIndexCache: TranslationIndexCache,
    private val diagnostics: TranslationDiagnostics,
) {

    private val mutex = Mutex()
    private val jobsLock = Any()
    private val activeJobs = mutableListOf<Job>()

    private val _activeChapters = MutableStateFlow<Map<Long, ChapterTranslationProgress>>(emptyMap())
    val activeChapters: StateFlow<Map<Long, ChapterTranslationProgress>> = _activeChapters.asStateFlow()

    fun cancelAll() {
        val toCancel = synchronized(jobsLock) {
            activeJobs.toList().also { activeJobs.clear() }
        }
        toCancel.forEach { it.cancel() }
        _activeChapters.value = emptyMap()
        context.cancelNotification(NOTIFICATION_ID)
        diagnostics.info("Batch", "Cancelled all background translation jobs", sendToServer = true)
    }

    fun translateChapters(manga: Manga, chapters: List<Chapter>): Boolean {
        val pendingChapters = chapters.filterNot { it.id in _activeChapters.value }
        if (pendingChapters.isEmpty()) return false
        if (!remoteStoragePreferences.isConfiguredAndEnabled()) {
            diagnostics.error("Batch", "Remote NAS not configured/enabled", sendToServer = false)
            showComplete(
                title = "Translation unavailable",
                content = "Enable & configure Remote NAS server in Settings first",
            )
            return false
        }
        diagnostics.info("Batch", "Queued ${pendingChapters.size} chapters for '${manga.title}'", sendToServer = true)

        // Register all requested chapters immediately so queued indicators appear in UI right away.
        _activeChapters.update { current ->
            current + pendingChapters.associate { ch ->
                ch.id to ChapterTranslationProgress(
                    mangaId = manga.id,
                    mangaTitle = manga.title,
                    chapterId = ch.id,
                    chapterName = ch.name,
                    queued = true,
                )
            }
        }

        val job = appScope.launch(Dispatchers.IO) {
            try {
                mutex.withLock {
                    val source = sourceManager.getOrStub(manga.source)
                    var translatedChapters = 0
                    var failedPages = 0
                    var lastErrorMessage: String? = null

                    for (chapter in pendingChapters) {
                        var loader: PageLoader? = null
                        var succeededPagesInChapter = 0
                        var failedPagesInChapter = 0
                        var totalPagesInChapter = 0
                        try {
                            val readerChapter = ReaderChapter(chapter)
                            loader = createPageLoader(manga, source, readerChapter)
                            val pages = loader.getPages().onEach { it.chapter = readerChapter }
                            readerChapter.state = ReaderChapter.State.Loaded(pages)
                            totalPagesInChapter = pages.size

                            _activeChapters.update { current ->
                                current + (
                                    chapter.id to ChapterTranslationProgress(
                                        mangaId = manga.id,
                                        mangaTitle = manga.title,
                                        chapterId = chapter.id,
                                        chapterName = chapter.name,
                                        completedPages = 0,
                                        totalPages = pages.size,
                                        failedPages = 0,
                                        queued = false,
                                    )
                                    )
                            }

                            pages.forEachIndexed { idx, page ->
                                showProgress(
                                    title = "Translating ${manga.title}",
                                    content = "${chapter.name} • Page ${idx + 1}/${pages.size}",
                                    progress = idx,
                                    max = pages.size,
                                )
                                try {
                                    if (page.status != Page.State.Ready || page.stream == null) {
                                        loader.loadPage(page)
                                        val terminal = page.statusFlow.first {
                                            it == Page.State.Ready || it is Page.State.Error
                                        }
                                        if (terminal is Page.State.Error) {
                                            throw terminal.error
                                        }
                                    }
                                    val stream = page.stream?.invoke() ?: continue
                                    val rawBytes = stream.use { it.readBytes() }
                                    translationRepository.getOrTranslatePage(rawBytes)
                                    succeededPagesInChapter++
                                    translationIndexCache.markChapterTranslated(
                                        source = source,
                                        mangaTitle = manga.title,
                                        chapter = chapter,
                                        pagesDone = succeededPagesInChapter,
                                        totalPages = totalPagesInChapter,
                                    )
                                } catch (e: Throwable) {
                                    if (e is CancellationException) throw e
                                    failedPages++
                                    failedPagesInChapter++
                                    lastErrorMessage = e.message ?: e::class.java.simpleName
                                    diagnostics.warn("Batch", "${chapter.name} page ${idx + 1} failed", e)
                                }
                                _activeChapters.update { current ->
                                    current + (
                                        chapter.id to ChapterTranslationProgress(
                                            mangaId = manga.id,
                                            mangaTitle = manga.title,
                                            chapterId = chapter.id,
                                            chapterName = chapter.name,
                                            completedPages = idx + 1,
                                            totalPages = pages.size,
                                            failedPages = failedPagesInChapter,
                                            queued = false,
                                        )
                                        )
                                }
                            }

                            if (succeededPagesInChapter > 0) {
                                translatedChapters++
                                translationIndexCache.markChapterTranslated(
                                    source = source,
                                    mangaTitle = manga.title,
                                    chapter = chapter,
                                    pagesDone = succeededPagesInChapter,
                                    totalPages = totalPagesInChapter,
                                )
                            }
                        } catch (e: Throwable) {
                            if (e is CancellationException) throw e
                            lastErrorMessage = e.message ?: e::class.java.simpleName
                            diagnostics.error("Batch", "Chapter '${chapter.name}' failed", e)
                        } finally {
                            loader?.recycle()
                            _activeChapters.update { it - chapter.id }
                        }
                    }

                    val summary = buildString {
                        append("${manga.title}: $translatedChapters/${pendingChapters.size} chapters")
                        if (failedPages > 0) {
                            append(" ($failedPages pages failed")
                            lastErrorMessage?.take(80)?.let { append(": $it") }
                            append(")")
                        } else if (translatedChapters < pendingChapters.size && lastErrorMessage != null) {
                            append(" (${lastErrorMessage.take(80)})")
                        }
                    }
                    showComplete(
                        title = if (translatedChapters > 0) "Translation complete" else "Translation failed",
                        content = summary,
                    )
                }
            } catch (e: CancellationException) {
                pendingChapters.forEach { ch ->
                    _activeChapters.update { it - ch.id }
                }
                context.cancelNotification(NOTIFICATION_ID)
                throw e
            }
        }
        synchronized(jobsLock) {
            activeJobs.add(job)
        }
        job.invokeOnCompletion {
            synchronized(jobsLock) {
                activeJobs.remove(job)
            }
        }
        return true
    }

    private suspend fun createPageLoader(
        manga: Manga,
        source: Source,
        chapter: ReaderChapter,
    ): PageLoader {
        val dbChapter = chapter.chapter
        val isDownloadedLocal = downloadManager.isChapterDownloadedOnDisk(
            dbChapter.name,
            dbChapter.scanlator,
            dbChapter.url,
            manga.title,
            source,
        )
        val remoteChapter = if (!isDownloadedLocal) {
            downloadManager.findRemoteChapter(source, manga.title, dbChapter)
        } else {
            null
        }
        return when {
            isDownloadedLocal -> DownloadPageLoader(
                context,
                chapter,
                manga,
                source,
                downloadManager,
                downloadProvider,
            )
            remoteChapter != null -> RemoteDownloadPageLoader(
                remoteChapter,
                downloadManager.remoteStorageClient,
                chapterCache,
            )
            source is LocalSource -> source.getFormat(dbChapter.toSChapter()).let { format ->
                when (format) {
                    is Format.Directory -> DirectoryPageLoader(format.file)
                    is Format.Archive -> ArchivePageLoader(format.file.archiveReader(context))
                    is Format.Epub -> EpubPageLoader(format.file.epubReader(context))
                }
            }
            source is HttpSource -> HttpPageLoader(chapter, source, chapterCache, appScope) { false }
            source is StubSource -> error("Extension for $source is not installed and chapter not on NAS")
            else -> error("Unsupported source for translation")
        }
    }

    private fun showProgress(title: String, content: String, progress: Int, max: Int) {
        val notification = context.notificationBuilder(Notifications.CHANNEL_COMMON) {
            setSmallIcon(R.drawable.ic_mihon)
            setContentTitle(title)
            setContentText(content)
            setOngoing(true)
            setOnlyAlertOnce(true)
            setProgress(max, progress, false)
        }.build()
        context.notify(NOTIFICATION_ID, notification)
    }

    private fun showComplete(title: String, content: String) {
        context.cancelNotification(NOTIFICATION_ID)
        val notification = context.notificationBuilder(Notifications.CHANNEL_COMMON) {
            setSmallIcon(R.drawable.ic_mihon)
            setContentTitle(title)
            setContentText(content)
            setAutoCancel(true)
        }.build()
        context.notify(NOTIFICATION_ID + 1, notification)
    }

    companion object {
        private const val NOTIFICATION_ID = 98421
    }
}
