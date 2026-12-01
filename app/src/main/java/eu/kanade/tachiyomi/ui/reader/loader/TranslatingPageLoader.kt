package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.translation.TranslationDiagnostics
import eu.kanade.tachiyomi.data.translation.TranslationIndexCache
import eu.kanade.tachiyomi.data.translation.TranslationRepository
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Decorator around any [PageLoader] that translates and renders each page non-destructively
 * using isolated delegate pages and a private delegate [ReaderChapter] so preloaders
 * ([RemoteDownloadPageLoader], [HttpPageLoader]) can never overwrite UI pages with untranslated streams.
 */
internal class TranslatingPageLoader(
    private val delegate: PageLoader,
    private val source: Source,
    private val mangaTitle: String,
    private val readerChapter: ReaderChapter,
    private val translationRepository: TranslationRepository,
    private val translationIndexCache: TranslationIndexCache,
    private val diagnostics: TranslationDiagnostics,
    private val onTranslationError: (Throwable) -> Unit = {},
) : PageLoader() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val delegatePages = ConcurrentHashMap<Int, ReaderPage>()
    private val uiPages = ConcurrentHashMap<Int, ReaderPage>()
    private val activeJobs = ConcurrentHashMap<Int, Job>()
    private val errorReported = AtomicBoolean(false)
    private val completedPageIndices = ConcurrentHashMap.newKeySet<Int>()
    private val trackedPagesDone = AtomicInteger(0)

    // Private chapter instance exclusively for delegatePages so delegate preload never mutates uiPages.
    private val delegateChapter = ReaderChapter(readerChapter.chapter)

    override var isLocal: Boolean
        get() = delegate.isLocal
        set(value) {
            delegate.isLocal = value
        }

    override suspend fun getPages(): List<ReaderPage> {
        val rawPages = delegate.getPages()
        rawPages.forEach { it.chapter = delegateChapter }
        delegateChapter.state = ReaderChapter.State.Loaded(rawPages)
        diagnostics.info(
            "Loader",
            "TranslatingPageLoader.getPages: manga='$mangaTitle' ch='${readerChapter.chapter.name}' pages=${rawPages.size} base=${delegate::class.java.simpleName}",
        )

        delegatePages.clear()
        uiPages.clear()
        completedPageIndices.clear()
        val existingDone = translationIndexCache.getChapterStat(
            chapter = readerChapter.chapter,
            mangaTitle = mangaTitle,
            sourceId = source.id,
        )?.pagesDone ?: 0
        trackedPagesDone.set(existingDone)
        return rawPages.map { raw ->
            delegatePages[raw.index] = raw
            ReaderPage(raw.index, raw.url, raw.imageUrl).also { ui ->
                ui.status = Page.State.Queue
                uiPages[ui.index] = ui
            }
        }
    }

    override suspend fun loadPage(page: ReaderPage) = withContext(Dispatchers.IO) {
        if (page.status is Page.State.Error) {
            page.status = Page.State.Queue
        }
        launchTranslateIfNeeded(page, force = false)

        // Preload translations for the next 2 pages so page turns stay smooth.
        for (offset in 1..2) {
            val next = uiPages[page.index + offset] ?: continue
            if (next.status == Page.State.Queue) {
                launchTranslateIfNeeded(next, force = false)
            }
        }
    }

    override fun retryPage(page: ReaderPage) {
        page.status = Page.State.Queue
        activeJobs.remove(page.index)?.cancel()
        delegatePages[page.index]?.let { delegate.retryPage(it) }
        launchTranslateIfNeeded(page, force = true)
    }

    /**
     * Loads and returns the original untranslated bytes of [pageIndex] for manual editing or re-translation.
     */
    suspend fun readOriginalPageBytes(pageIndex: Int): ByteArray = withContext(Dispatchers.IO) {
        val rawPage = delegatePages[pageIndex]
            ?: throw IOException("Page $pageIndex is not loaded")
        readRawBytesWithRetry(rawPage)
    }

    private suspend fun readRawBytesWithRetry(rawPage: ReaderPage): ByteArray {
        ensureRawPageReady(rawPage)
        val firstStreamFn = rawPage.stream ?: throw IOException("Original page stream unavailable")
        return try {
            firstStreamFn().use { it.readBytes() }
        } catch (_: FileNotFoundException) {
            delegate.retryPage(rawPage)
            ensureRawPageReady(rawPage)
            val retryStreamFn = rawPage.stream ?: throw IOException("Original page stream unavailable after retry")
            retryStreamFn().use { it.readBytes() }
        }
    }

    override fun recycle() {
        super.recycle()
        scope.cancel()
        activeJobs.clear()
        delegatePages.clear()
        uiPages.clear()
        delegate.recycle()
    }

    private fun launchTranslateIfNeeded(uiPage: ReaderPage, force: Boolean) {
        if (!force && uiPage.status == Page.State.Ready && uiPage.stream != null) return
        val existing = activeJobs[uiPage.index]
        if (!force && existing?.isActive == true) return

        val job = scope.launch {
            processPage(uiPage, force)
        }
        activeJobs[uiPage.index] = job
        job.invokeOnCompletion { activeJobs.remove(uiPage.index, job) }
    }

    private suspend fun ensureRawPageReady(rawPage: ReaderPage) {
        if (rawPage.status == Page.State.Ready && rawPage.stream != null) return
        delegate.loadPage(rawPage)
        val terminal = rawPage.statusFlow.first {
            it == Page.State.Ready || it is Page.State.Error
        }
        if (terminal is Page.State.Error) {
            throw terminal.error
        }
    }

    private suspend fun processPage(uiPage: ReaderPage, force: Boolean) {
        val rawPage = delegatePages[uiPage.index] ?: run {
            uiPage.status = Page.State.Error(IllegalStateException("Missing delegate page ${uiPage.index}"))
            return
        }

        try {
            uiPage.status = Page.State.DownloadImage
            uiPage.progress = 20

            uiPage.progress = 60
            val rawBytes = readRawBytesWithRetry(rawPage)

            val rendered = try {
                translationRepository.translateAndRenderWithMeta(rawBytes, force = force)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                // Graceful fallback: show original image instead of breaking reading, but notify once per chapter.
                diagnostics.error("Loader", "Translation failed on page ${uiPage.index + 1}", e)
                if (errorReported.compareAndSet(false, true)) {
                    onTranslationError(e)
                }
                uiPage.stream = { ByteArrayInputStream(rawBytes) }
                uiPage.progress = 100
                uiPage.status = Page.State.Ready
                return
            }

            val totalPages = delegatePages.size.coerceAtLeast(1)
            val isNewInSession = completedPageIndices.add(uiPage.index)
            val updatedDone = if (rendered.freshlyTranslated && isNewInSession) {
                trackedPagesDone.updateAndGet { prev ->
                    maxOf(prev + 1, completedPageIndices.size).coerceAtMost(totalPages)
                }
            } else {
                trackedPagesDone.updateAndGet { prev ->
                    maxOf(prev, completedPageIndices.size).coerceAtMost(totalPages)
                }
            }
            if (isNewInSession || rendered.freshlyTranslated) {
                translationIndexCache.markChapterTranslated(
                    source = source,
                    mangaTitle = mangaTitle,
                    chapter = readerChapter.chapter,
                    pagesDone = updatedDone,
                    totalPages = totalPages,
                )
            }

            uiPage.stream = { rendered.file.inputStream() }
            uiPage.progress = 100
            uiPage.status = Page.State.Ready
        } catch (e: Throwable) {
            if (e is CancellationException) {
                uiPage.status = Page.State.Queue
                throw e
            }
            logcat(LogPriority.ERROR, e) { "TranslatingPageLoader failed on page ${uiPage.index}" }
            uiPage.status = Page.State.Error(e)
        }
    }
}
