package eu.kanade.tachiyomi.data.translation

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.remote.RemoteStorageClient
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateJobPage
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateJobRequest
import eu.kanade.tachiyomi.data.download.remote.RemoteTranslateJobSnapshot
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import mihon.core.metro.AppCoroutineScope
import mihon.data.cache.ChapterCache
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.RemoteStoragePreferences
import tachiyomi.domain.storage.service.TranslationPreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Format
import java.util.concurrent.atomic.AtomicInteger

enum class TranslationPhase {
    LOCAL_OCR,
    SERVER_QUEUED,
    SERVER_RUNNING,
    LOCAL_TRANSLATING,
}

data class ChapterTranslationProgress(
    val mangaId: Long,
    val mangaTitle: String = "",
    val chapterId: Long,
    val chapterName: String = "",
    val completedPages: Int = 0,
    val totalPages: Int = 0,
    val failedPages: Int = 0,
    val queued: Boolean = true,
    val phase: TranslationPhase = TranslationPhase.LOCAL_OCR,
    val serverJobId: String? = null,
)

/**
 * Coordinates split-phase chapter translation:
 * 1) Fast on-device ML Kit OCR extraction (skips already-cached pages, runs 2x concurrent OCR)
 * 2) Offloads the extracted JSON payload to Jetson's persistent SQLite job queue so LLM
 *    translation continues 24/7 even after Jihon is closed or the phone is locked.
 * Also syncs live server-side job progress back into Library, Manga Detail, and Settings UIs.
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
    private val translationPreferences: TranslationPreferences,
    private val remoteStorageClient: RemoteStorageClient,
    private val translationRepository: TranslationRepository,
    private val translationIndexCache: TranslationIndexCache,
    private val diagnostics: TranslationDiagnostics,
) {

    private val localWorkMutex = Mutex()
    private val stateLock = Any()
    private val localJobs = mutableListOf<Job>()
    private var localMap: Map<Long, ChapterTranslationProgress> = emptyMap()
    private var serverMap: Map<Long, ChapterTranslationProgress> = emptyMap()
    private var serverPollJob: Job? = null
    private var lastServerCompletedTotal: Int = -1

    private val _activeChapters = MutableStateFlow<Map<Long, ChapterTranslationProgress>>(emptyMap())
    val activeChapters: StateFlow<Map<Long, ChapterTranslationProgress>> = _activeChapters.asStateFlow()

    init {
        appScope.launch(Dispatchers.IO) {
            if (remoteStoragePreferences.isConfiguredAndEnabled()) {
                syncServerJobsOnce()
            }
        }
    }

    fun refreshServerJobs() {
        if (!remoteStoragePreferences.isConfiguredAndEnabled()) return
        appScope.launch(Dispatchers.IO) {
            syncServerJobsOnce()
        }
    }

    fun cancelAll() {
        val toCancel = synchronized(stateLock) {
            localMap = emptyMap()
            serverMap = emptyMap()
            emitCombinedLocked()
            localJobs.toList().also { localJobs.clear() }
        }
        toCancel.forEach { it.cancel() }
        context.cancelNotification(NOTIFICATION_ID)
        diagnostics.info("Batch", "Cancelled all local & server translation jobs", sendToServer = true)

        if (remoteStoragePreferences.isConfiguredAndEnabled()) {
            appScope.launch(Dispatchers.IO) {
                remoteStorageClient.cancelAllTranslateJobs()
                translationIndexCache.refresh()
            }
        }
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

        val engineMode = translationPreferences.engineMode.get()
        val useServerQueue = engineMode == TranslationPreferences.MODE_OCR_TEXT
        val initialPhase = if (useServerQueue) TranslationPhase.LOCAL_OCR else TranslationPhase.LOCAL_TRANSLATING

        diagnostics.info(
            "Batch",
            "Queued ${pendingChapters.size} chapters for '${manga.title}' (serverOffload=$useServerQueue)",
            sendToServer = true,
        )

        synchronized(stateLock) {
            localMap = localMap + pendingChapters.associate { ch ->
                ch.id to ChapterTranslationProgress(
                    mangaId = manga.id,
                    mangaTitle = manga.title,
                    chapterId = ch.id,
                    chapterName = ch.name,
                    queued = true,
                    phase = initialPhase,
                )
            }
            emitCombinedLocked()
        }

        val job = appScope.launch(Dispatchers.IO) {
            try {
                localWorkMutex.withLock {
                    if (useServerQueue) {
                        runFastOcrOffloadToServer(manga, pendingChapters)
                    } else {
                        runLegacyLocalTranslation(manga, pendingChapters)
                    }
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    localMap = localMap - pendingChapters.map { it.id }.toSet()
                    emitCombinedLocked()
                }
                context.cancelNotification(NOTIFICATION_ID)
                throw e
            }
        }
        synchronized(stateLock) {
            localJobs.add(job)
        }
        job.invokeOnCompletion {
            synchronized(stateLock) {
                localJobs.remove(job)
            }
        }
        return true
    }

    /**
     * Phase 1 (Phone): Fast OCR-only extraction with bounded 2x concurrency, skipping cached pages,
     * then submits a single persistent job per chapter to Jetson so the user can close Jihon safely.
     */
    private suspend fun runFastOcrOffloadToServer(manga: Manga, chapters: List<Chapter>) {
        val source = sourceManager.getOrStub(manga.source)
        val sourceDir = downloadProvider.getSourceDirName(source)
        val mangaDir = downloadProvider.getMangaDirName(manga.title)
        val targetLang = translationPreferences.targetLang.get()
        val sourceScript = translationPreferences.sourceScript.get()

        var submittedCount = 0
        var alreadyCompleteCount = 0
        var lastError: String? = null

        for (chapter in chapters) {
            var loader: PageLoader? = null
            try {
                val readerChapter = ReaderChapter(chapter)
                loader = createPageLoader(manga, source, readerChapter)
                val pages = loader.getPages().onEach { it.chapter = readerChapter }
                readerChapter.state = ReaderChapter.State.Loaded(pages)
                val totalPages = pages.size

                updateLocalChapter(
                    ChapterTranslationProgress(
                        mangaId = manga.id,
                        mangaTitle = manga.title,
                        chapterId = chapter.id,
                        chapterName = chapter.name,
                        completedPages = 0,
                        totalPages = totalPages,
                        queued = false,
                        phase = TranslationPhase.LOCAL_OCR,
                    ),
                )

                val ocrDoneCounter = AtomicInteger(0)
                val ocrFailedCounter = AtomicInteger(0)
                val ocrSemaphore = Semaphore(2)

                // Load raw page bytes sequentially (safe for Archive/HTTP loaders) and pipeline OCR 2x concurrently.
                val extractedPages: List<RemoteTranslateJobPage> = coroutineScope {
                    val deferreds = ArrayList<kotlinx.coroutines.Deferred<RemoteTranslateJobPage?>>(totalPages)
                    for ((idx, page) in pages.withIndex()) {
                        val rawBytes = try {
                            loadRawPageBytes(loader, page)
                        } catch (e: Throwable) {
                            if (e is CancellationException) throw e
                            ocrFailedCounter.incrementAndGet()
                            diagnostics.warn("OCR-Offload", "${chapter.name} page ${idx + 1} load failed", e)
                            null
                        }
                        if (rawBytes == null) {
                            val done = ocrDoneCounter.incrementAndGet()
                            updateLocalOcrProgress(manga, chapter, done, totalPages, ocrFailedCounter.get())
                            continue
                        }
                        val d = async(Dispatchers.IO) {
                            ocrSemaphore.withPermit {
                                try {
                                    val ocr = translationRepository.extractOcrForServerJob(rawBytes)
                                    RemoteTranslateJobPage(
                                        index = idx,
                                        pageHash = ocr.pageHash,
                                        blocks = ocr.blocks,
                                        alreadyCached = ocr.alreadyCached,
                                    )
                                } catch (e: Throwable) {
                                    if (e is CancellationException) throw e
                                    ocrFailedCounter.incrementAndGet()
                                    diagnostics.warn("OCR-Offload", "${chapter.name} page ${idx + 1} OCR failed", e)
                                    null
                                } finally {
                                    val done = ocrDoneCounter.incrementAndGet()
                                    updateLocalOcrProgress(manga, chapter, done, totalPages, ocrFailedCounter.get())
                                }
                            }
                        }
                        deferreds.add(d)
                    }
                    deferreds.awaitAll().filterNotNull().sortedBy { it.index }
                }

                if (extractedPages.isEmpty()) {
                    throw IllegalStateException("No pages could be extracted for ${chapter.name}")
                }

                val chapterDir = downloadProvider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
                    .removeSuffix(".cbz")
                val snap = remoteStorageClient.submitTranslateJob(
                    RemoteTranslateJobRequest(
                        source = sourceDir,
                        manga = mangaDir,
                        chapter = chapterDir,
                        mangaTitle = manga.title,
                        chapterName = chapter.name,
                        mangaId = manga.id,
                        chapterId = chapter.id,
                        targetLang = targetLang,
                        sourceLang = sourceScript,
                        pages = extractedPages,
                    ),
                )
                diagnostics.info(
                    "Batch",
                    "Submitted server job ${snap.jobId} for '${manga.title}' / '${chapter.name}' " +
                        "(${snap.completedPages}/${snap.totalPages} already cached)",
                    sendToServer = true,
                )

                synchronized(stateLock) {
                    localMap = localMap - chapter.id
                    if (snap.status == "queued" || snap.status == "running") {
                        serverMap = serverMap + (chapter.id to snap.toProgress())
                    }
                    emitCombinedLocked()
                }

                if (snap.status == "completed") {
                    alreadyCompleteCount++
                    translationIndexCache.refresh()
                } else {
                    submittedCount++
                    ensureServerPolling()
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                lastError = e.message ?: e::class.java.simpleName
                diagnostics.error("Batch", "OCR offload failed for '${chapter.name}'", e)
                synchronized(stateLock) {
                    localMap = localMap - chapter.id
                    emitCombinedLocked()
                }
            } finally {
                loader?.recycle()
            }
        }

        context.cancelNotification(NOTIFICATION_ID)
        when {
            submittedCount > 0 -> showComplete(
                title = "Dikirim ke Server Jetson",
                content = "${manga.title}: $submittedCount chapter diproses di Jetson — Jihon aman ditutup!",
            )
            alreadyCompleteCount > 0 -> showComplete(
                title = "Translasi sudah lengkap",
                content = "${manga.title}: semua halaman sudah ada di cache Jetson.",
            )
            else -> showComplete(
                title = "Gagal mengirim ke Jetson",
                content = "${manga.title}: ${lastError?.take(100) ?: "unknown error"}",
            )
        }
    }

    private fun updateLocalOcrProgress(
        manga: Manga,
        chapter: Chapter,
        done: Int,
        totalPages: Int,
        failed: Int,
    ) {
        showProgress(
            title = "Menyiapkan OCR ${manga.title}",
            content = "${chapter.name} • Hal $done/$totalPages (akan dikirim ke Jetson)",
            progress = done,
            max = totalPages,
        )
        updateLocalChapter(
            ChapterTranslationProgress(
                mangaId = manga.id,
                mangaTitle = manga.title,
                chapterId = chapter.id,
                chapterName = chapter.name,
                completedPages = done,
                totalPages = totalPages,
                failedPages = failed,
                queued = false,
                phase = TranslationPhase.LOCAL_OCR,
            ),
        )
    }

    private suspend fun runLegacyLocalTranslation(manga: Manga, chapters: List<Chapter>) {
        val source = sourceManager.getOrStub(manga.source)
        var translatedChapters = 0
        var failedPages = 0
        var lastErrorMessage: String? = null

        for (chapter in chapters) {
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

                updateLocalChapter(
                    ChapterTranslationProgress(
                        mangaId = manga.id,
                        mangaTitle = manga.title,
                        chapterId = chapter.id,
                        chapterName = chapter.name,
                        completedPages = 0,
                        totalPages = pages.size,
                        failedPages = 0,
                        queued = false,
                        phase = TranslationPhase.LOCAL_TRANSLATING,
                    ),
                )

                pages.forEachIndexed { idx, page ->
                    showProgress(
                        title = "Translating ${manga.title}",
                        content = "${chapter.name} • Page ${idx + 1}/${pages.size}",
                        progress = idx,
                        max = pages.size,
                    )
                    try {
                        val rawBytes = loadRawPageBytes(loader, page) ?: return@forEachIndexed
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
                    updateLocalChapter(
                        ChapterTranslationProgress(
                            mangaId = manga.id,
                            mangaTitle = manga.title,
                            chapterId = chapter.id,
                            chapterName = chapter.name,
                            completedPages = idx + 1,
                            totalPages = pages.size,
                            failedPages = failedPagesInChapter,
                            queued = false,
                            phase = TranslationPhase.LOCAL_TRANSLATING,
                        ),
                    )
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
                synchronized(stateLock) {
                    localMap = localMap - chapter.id
                    emitCombinedLocked()
                }
            }
        }

        val summary = buildString {
            append("${manga.title}: $translatedChapters/${chapters.size} chapters")
            if (failedPages > 0) {
                append(" ($failedPages pages failed")
                lastErrorMessage?.take(80)?.let { append(": $it") }
                append(")")
            } else if (translatedChapters < chapters.size && lastErrorMessage != null) {
                append(" (${lastErrorMessage.take(80)})")
            }
        }
        showComplete(
            title = if (translatedChapters > 0) "Translation complete" else "Translation failed",
            content = summary,
        )
    }

    private suspend fun syncServerJobsOnce(): Boolean {
        val resp = remoteStorageClient.listTranslateJobs(activeOnly = true).getOrNull() ?: return false
        val newServerMap = HashMap<Long, ChapterTranslationProgress>(resp.jobs.size)
        for (j in resp.jobs) {
            val key = if (j.chapterId != 0L) j.chapterId else j.jobId.hashCode().toLong()
            newServerMap[key] = j.toProgress()
        }

        val completedSum = resp.jobs.sumOf { it.completedPages }
        val shouldRefreshManifest: Boolean
        synchronized(stateLock) {
            val hadServerJobs = serverMap.isNotEmpty()
            val progressChanged = lastServerCompletedTotal != -1 && completedSum != lastServerCompletedTotal
            val finishedSome = hadServerJobs && newServerMap.size < serverMap.size
            shouldRefreshManifest = progressChanged || finishedSome
            lastServerCompletedTotal = completedSum
            serverMap = newServerMap
            emitCombinedLocked()
        }

        if (shouldRefreshManifest) {
            translationIndexCache.refresh()
        }
        if (newServerMap.isNotEmpty()) {
            ensureServerPolling()
            return true
        }
        return false
    }

    private fun ensureServerPolling() {
        synchronized(stateLock) {
            if (serverPollJob?.isActive == true) return
            serverPollJob = appScope.launch(Dispatchers.IO) {
                while (true) {
                    delay(SERVER_POLL_INTERVAL_MS)
                    if (!remoteStoragePreferences.isConfiguredAndEnabled()) break
                    val hasActive = syncServerJobsOnce()
                    if (!hasActive) break
                }
            }
        }
    }

    private fun updateLocalChapter(progress: ChapterTranslationProgress) {
        synchronized(stateLock) {
            localMap = localMap + (progress.chapterId to progress)
            emitCombinedLocked()
        }
    }

    private fun emitCombinedLocked() {
        // Local OCR takes precedence while actively uploading; server jobs fill everything else.
        _activeChapters.value = serverMap + localMap
    }

    private fun RemoteTranslateJobSnapshot.toProgress(): ChapterTranslationProgress {
        val isQueued = status == "queued"
        return ChapterTranslationProgress(
            mangaId = mangaId,
            mangaTitle = mangaTitle.ifBlank { manga },
            chapterId = if (chapterId != 0L) chapterId else jobId.hashCode().toLong(),
            chapterName = chapterName.ifBlank { chapter },
            completedPages = completedPages,
            totalPages = totalPages,
            failedPages = failedPages,
            queued = isQueued,
            phase = if (isQueued) TranslationPhase.SERVER_QUEUED else TranslationPhase.SERVER_RUNNING,
            serverJobId = jobId,
        )
    }

    private suspend fun loadRawPageBytes(
        loader: PageLoader,
        page: eu.kanade.tachiyomi.ui.reader.model.ReaderPage,
    ): ByteArray? {
        if (page.status != Page.State.Ready || page.stream == null) {
            loader.loadPage(page)
            val terminal = page.statusFlow.first {
                it == Page.State.Ready || it is Page.State.Error
            }
            if (terminal is Page.State.Error) {
                throw terminal.error
            }
        }
        val streamFn = page.stream ?: return null
        return streamFn().use { it.readBytes() }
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
        private const val SERVER_POLL_INTERVAL_MS = 4_000L
    }
}
