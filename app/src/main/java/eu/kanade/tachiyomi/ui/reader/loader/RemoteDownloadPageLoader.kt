package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.download.remote.RemoteChapterRef
import eu.kanade.tachiyomi.data.download.remote.RemoteStorageClient
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.data.cache.ChapterCache
import tachiyomi.core.common.util.system.logcat
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

/**
 * Loader that streams downloaded chapter pages on demand from the Remote NAS server,
 * caching individual pages locally in [ChapterCache] for responsive reading.
 */
internal class RemoteDownloadPageLoader(
    private val ref: RemoteChapterRef,
    private val client: RemoteStorageClient,
    private val chapterCache: ChapterCache,
) : PageLoader() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadJobs = ConcurrentHashMap<Int, Job>()

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> {
        val remotePages = client.getChapterPages(ref)
        return remotePages.mapIndexed { idx, _ ->
            val cacheKey = pageCacheKey(idx)
            ReaderPage(idx, cacheKey, cacheKey).also { page ->
                page.status = Page.State.Queue
            }
        }
    }

    override suspend fun loadPage(page: ReaderPage) = withContext(Dispatchers.IO) {
        val cacheKey = pageCacheKey(page.index)
        if (page.status == Page.State.Ready && !chapterCache.isImageInCache(cacheKey)) {
            page.status = Page.State.Queue
        }
        if (page.status is Page.State.Error) {
            page.status = Page.State.Queue
        }

        launchLoadIfNeeded(page)

        val pages = page.chapter.pages.orEmpty()
        for (offset in 1..3) {
            val next = pages.getOrNull(page.index + offset) ?: break
            if (next.status == Page.State.Queue) {
                launchLoadIfNeeded(next)
            }
        }
    }

    override fun retryPage(page: ReaderPage) {
        if (page.status is Page.State.Error) {
            page.status = Page.State.Queue
        }
        loadJobs.remove(page.index)?.cancel()
        launchLoadIfNeeded(page, force = true)
    }

    override fun recycle() {
        super.recycle()
        scope.cancel()
        loadJobs.clear()
    }

    private fun launchLoadIfNeeded(page: ReaderPage, force: Boolean = false) {
        if (!force && page.status == Page.State.Ready) return
        val existing = loadJobs[page.index]
        if (!force && existing?.isActive == true) return

        val job = scope.launch {
            internalLoadPage(page, force)
        }
        loadJobs[page.index] = job
        job.invokeOnCompletion { loadJobs.remove(page.index, job) }
    }

    private suspend fun internalLoadPage(page: ReaderPage, force: Boolean) {
        val cacheKey = pageCacheKey(page.index)
        try {
            val file = chapterCache.getImageFile(cacheKey).takeUnless { force } ?: run {
                val live = page.downloadStream
                page.status = Page.State.DownloadImage
                page.progress = 0
                try {
                    chapterCache.putImage(cacheKey, client.fetchChapterPage(ref, page.index), live)
                        .also { live?.finish() }
                } catch (e: Throwable) {
                    live?.finish(e)
                    throw e
                }
            }

            page.downloadStream = null
            page.stream = {
                try {
                    file.inputStream()
                } catch (e: FileNotFoundException) {
                    page.status = Page.State.Queue
                    launchLoadIfNeeded(page)
                    throw e
                }
            }
            page.progress = 100
            page.status = Page.State.Ready
        } catch (e: Throwable) {
            page.downloadStream = null
            if (e is CancellationException) {
                page.status = Page.State.Queue
                throw e
            }
            logcat(LogPriority.ERROR, e) { "RemoteDownloadPageLoader: failed page ${page.index}" }
            page.status = Page.State.Error(e)
        }
    }

    private fun pageCacheKey(index: Int): String {
        return "remote_nas://${ref.sourceDir}/${ref.mangaDir}/${ref.chapterDir}/$index"
    }
}
