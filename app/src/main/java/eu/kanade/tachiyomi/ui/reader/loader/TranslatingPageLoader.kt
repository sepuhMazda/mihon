package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.translation.TranslationRepository
import eu.kanade.tachiyomi.source.model.Page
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
import java.util.concurrent.ConcurrentHashMap

/**
 * Decorator around any [PageLoader] that translates and renders each page non-destructively
 * using proxy delegate pages so viewers (Pager, Webtoon, WebGPU) never race with the underlying loader.
 */
internal class TranslatingPageLoader(
    private val delegate: PageLoader,
    private val translationRepository: TranslationRepository,
) : PageLoader() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val delegatePages = ConcurrentHashMap<Int, ReaderPage>()
    private val uiPages = ConcurrentHashMap<Int, ReaderPage>()
    private val activeJobs = ConcurrentHashMap<Int, Job>()

    override var isLocal: Boolean
        get() = delegate.isLocal
        set(value) {
            delegate.isLocal = value
        }

    override suspend fun getPages(): List<ReaderPage> {
        val rawPages = delegate.getPages()
        delegatePages.clear()
        uiPages.clear()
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

    private suspend fun processPage(uiPage: ReaderPage, force: Boolean) {
        val rawPage = delegatePages[uiPage.index] ?: run {
            uiPage.status = Page.State.Error(IllegalStateException("Missing delegate page ${uiPage.index}"))
            return
        }
        // Ensure delegate page has chapter reference for loaders like HttpPageLoader.
        rawPage.chapter = uiPage.chapter

        try {
            uiPage.status = Page.State.DownloadImage
            uiPage.progress = 20

            if (rawPage.status != Page.State.Ready || rawPage.stream == null) {
                delegate.loadPage(rawPage)
                val terminal = rawPage.statusFlow.first {
                    it == Page.State.Ready || it is Page.State.Error
                }
                if (terminal is Page.State.Error) {
                    uiPage.status = Page.State.Error(terminal.error)
                    return
                }
            }

            val rawStreamFn = rawPage.stream ?: run {
                uiPage.status = Page.State.Error(IllegalStateException("Delegate stream unavailable"))
                return
            }

            uiPage.progress = 60
            val rawBytes = rawStreamFn().use { it.readBytes() }

            val renderedFile = try {
                translationRepository.translateAndRenderToFile(rawBytes, force = force)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                // Graceful fallback: show original image instead of breaking reading when translator is unavailable.
                logcat(LogPriority.WARN, e) {
                    "Translation unavailable for page ${uiPage.index}; displaying original page"
                }
                uiPage.stream = { ByteArrayInputStream(rawBytes) }
                uiPage.progress = 100
                uiPage.status = Page.State.Ready
                return
            }

            uiPage.stream = { renderedFile.inputStream() }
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
