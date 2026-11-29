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
import kotlinx.coroutines.flow.first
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
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Format

/**
 * Translates full chapters in the background so every page is pre-cached on Jetson/NAS
 * and ready for instant reading later.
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
    private val translationRepository: TranslationRepository,
) {

    private val mutex = Mutex()

    fun translateChapters(manga: Manga, chapters: List<Chapter>) {
        if (chapters.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            mutex.withLock {
                val source = sourceManager.getOrStub(manga.source)
                var translatedChapters = 0
                var failedPages = 0

                for (chapter in chapters) {
                    var loader: PageLoader? = null
                    try {
                        val readerChapter = ReaderChapter(chapter)
                        loader = createPageLoader(manga, source, readerChapter)
                        val pages = loader.getPages().onEach { it.chapter = readerChapter }
                        readerChapter.state = ReaderChapter.State.Loaded(pages)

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
                            } catch (e: Throwable) {
                                if (e is CancellationException) throw e
                                failedPages++
                                logcat(LogPriority.WARN, e) {
                                    "Failed to translate ${chapter.name} page ${idx + 1}"
                                }
                            }
                        }
                        translatedChapters++
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        logcat(LogPriority.ERROR, e) { "Chapter translation failed for ${chapter.name}" }
                    } finally {
                        loader?.recycle()
                    }
                }

                showComplete(
                    title = "Translation complete",
                    content = "${manga.title}: $translatedChapters/${chapters.size} chapters" +
                        if (failedPages > 0) " ($failedPages pages skipped)" else "",
                )
            }
        }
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
