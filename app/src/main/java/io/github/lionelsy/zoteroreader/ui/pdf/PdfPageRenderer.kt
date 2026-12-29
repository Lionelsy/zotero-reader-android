package io.github.lionelsy.zoteroreader.ui.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * [PdfRenderTier], [PdfOpenException] and the pure bitmap-size / prefetch / attachment-switch
 * policies live in `PdfReaderLogic.kt` so they can be unit-tested without Android.
 */

/**
 * Cache key combining page index, bucketed viewport width (in px), and zoom render tier.
 */
data class PageCacheKey(
    val pageIndex: Int,
    val widthBucketPx: Int,
    val tier: PdfRenderTier
)

/**
 * Page dimensions in PDF points (1/72 inch) and clamped aspect ratio for stable layout placeholders.
 */
data class PdfPageMetrics(
    val pageIndex: Int,
    val widthPt: Int,
    val heightPt: Int
) {
    val aspectRatio: Float
        get() = if (widthPt > 0 && heightPt > 0) {
            (widthPt.toFloat() / heightPt.toFloat()).coerceIn(MIN_ASPECT_RATIO, MAX_ASPECT_RATIO)
        } else {
            DEFAULT_A4_ASPECT_RATIO
        }

    companion object {
        const val DEFAULT_A4_ASPECT_RATIO = 0.7071f // 1 / sqrt(2)
        private const val MIN_ASPECT_RATIO = 0.30f
        private const val MAX_ASPECT_RATIO = 3.20f
    }
}

/**
 * Thread-safe, memory-bounded native [PdfRenderer] wrapper.
 *
 * Design guarantees:
 * - All [PdfRenderer] calls (open, metric probing, openPage, render, close) are strictly serialized
 *   on a single-threaded [CoroutineDispatcher] because [PdfRenderer] forbids concurrent `openPage`.
 * - Every page bitmap is pre-filled with opaque pure white (`Color.WHITE`) before rendering so
 *   transparent PDF backgrounds never render black.
 * - Memory usage is bounded by an [LruCache] sized to 1/6 of VM max memory (clamped safely to
 *   prevent OOM), plus per-bitmap pixel caps compatible with Canvas/OpenGL texture limits.
 * - Closing the renderer defers native teardown onto the same single-threaded executor so an
 *   in-flight render can never race with native `close()`.
 */
class PdfPageRenderer private constructor(
    val file: File,
    private val parcelFileDescriptor: ParcelFileDescriptor,
    private val pdfRenderer: PdfRenderer,
    private val executor: ExecutorService,
    private val renderDispatcher: CoroutineDispatcher,
    val pageCount: Int
) : Closeable {

    private val isClosed = AtomicBoolean(false)
    private val metricsCache = ConcurrentHashMap<Int, PdfPageMetrics>()
    private val hasDefaultAspectRatio = AtomicBoolean(false)

    /**
     * Aspect ratio used for pages whose metrics are not probed yet. Seeded by the first page
     * that is actually probed (normally the restore/visible page), not by the cover page.
     */
    @Volatile
    private var defaultAspectRatio: Float = PdfPageMetrics.DEFAULT_A4_ASPECT_RATIO

    private val cacheCapacityKb: Int = computeCacheCapacityKb()

    /**
     * Soft upper bound of the bitmap cache in bytes. Callers use it to size the prefetch window
     * so warming neighbours never evicts the page currently on screen.
     */
    val cacheCapacityBytes: Long
        get() = cacheCapacityKb.toLong() * 1024L

    /**
     * Bitmap LruCache measured in KiB.
     * Note: We intentionally do NOT call `bitmap.recycle()` in `entryRemoved` because Compose UI
     * may still draw an evicted bitmap on the current frame; API 26+ frees unreferenced bitmaps
     * automatically via NativeAllocationRegistry without risking recycled-bitmap Canvas crashes.
     */
    private val bitmapCache = object : LruCache<PageCacheKey, Bitmap>(cacheCapacityKb) {
        override fun sizeOf(key: PageCacheKey, value: Bitmap): Int {
            if (value.isRecycled) return 1
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    val isOpen: Boolean
        get() = !isClosed.get()

    /**
     * Returns the best-known aspect ratio (width / height) for [pageIndex] synchronously so
     * LazyColumn placeholders maintain exact page heights and prevent scrollbar jitter.
     */
    fun getPageAspectRatio(pageIndex: Int): Float {
        return metricsCache[pageIndex]?.aspectRatio ?: defaultAspectRatio
    }

    /**
     * Stores a probed page size and, for the first successful probe, seeds the placeholder
     * aspect ratio used by pages whose metrics are still unknown. Probes are serialized on the
     * render thread, so the compare-and-set only guards against a concurrent reader.
     */
    private fun cacheMetrics(metrics: PdfPageMetrics) {
        metricsCache[metrics.pageIndex] = metrics
        if (hasDefaultAspectRatio.compareAndSet(false, true)) {
            defaultAspectRatio = metrics.aspectRatio
        }
    }

    /**
     * Returns cached metrics if already probed, or probes [pageIndex] on the render thread.
     */
    suspend fun ensurePageMetrics(pageIndex: Int): PdfPageMetrics? {
        if (isClosed.get() || pageIndex !in 0 until pageCount) return null
        metricsCache[pageIndex]?.let { return it }

        return try {
            withContext(renderDispatcher) {
                if (isClosed.get()) return@withContext null
                metricsCache[pageIndex]?.let { return@withContext it }
                pdfRenderer.openPage(pageIndex).use { page ->
                    PdfPageMetrics(pageIndex, page.width, page.height).also {
                        cacheMetrics(it)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Returns the exact bitmap size [renderPage] would allocate for [pageIndex] at [tier], or
     * `null` when the page metrics are not known yet. Used by the UI to skip tier upgrades that
     * would only duplicate an almost identical bitmap at large (clamped) viewport widths.
     */
    fun targetRenderSize(
        pageIndex: Int,
        baseWidthPx: Int,
        tier: PdfRenderTier
    ): Pair<Int, Int>? {
        val metrics = metricsCache[pageIndex] ?: return null
        return computePdfBitmapSize(bucketPdfWidth(baseWidthPx), tier.scaleMultiplier, metrics.aspectRatio)
    }

    /**
     * Approximate heap cost of one rendered page at [tier]. Falls back to the default page aspect
     * ratio so the value is always usable for prefetch budgeting, even before metrics are probed.
     */
    fun estimatedBitmapBytes(
        pageIndex: Int,
        baseWidthPx: Int,
        tier: PdfRenderTier
    ): Long {
        val (width, height) = computePdfBitmapSize(
            baseWidthPx = bucketPdfWidth(baseWidthPx),
            scaleMultiplier = tier.scaleMultiplier,
            aspectRatio = getPageAspectRatio(pageIndex)
        )
        return width.toLong() * height.toLong() * 4L
    }

    /**
     * Synchronously looks up an exact cache entry for immediate UI display.
     */
    fun getCachedBitmap(
        pageIndex: Int,
        baseWidthPx: Int,
        tier: PdfRenderTier
    ): Bitmap? {
        if (isClosed.get()) return null
        val key = PageCacheKey(pageIndex, bucketWidth(baseWidthPx), tier)
        return bitmapCache.get(key)?.takeUnless { it.isRecycled }
    }

    /**
     * Returns the highest-quality already-cached bitmap for [pageIndex] so zooming or folding
     * never causes a white flash while the target resolution renders asynchronously.
     */
    fun getBestAvailableCachedBitmap(
        pageIndex: Int,
        baseWidthPx: Int,
        preferredTier: PdfRenderTier
    ): Bitmap? {
        if (isClosed.get()) return null
        val bucket = bucketWidth(baseWidthPx)
        bitmapCache.get(PageCacheKey(pageIndex, bucket, preferredTier))
            ?.takeUnless { it.isRecycled }
            ?.let { return it }

        // Prefer other tiers at the same viewport width (higher quality first, then standard).
        val fallbackTiers = listOf(
            PdfRenderTier.ULTRA,
            PdfRenderTier.HIGH,
            PdfRenderTier.MEDIUM,
            PdfRenderTier.STANDARD
        )
        for (tier in fallbackTiers) {
            if (tier == preferredTier) continue
            bitmapCache.get(PageCacheKey(pageIndex, bucket, tier))
                ?.takeUnless { it.isRecycled }
                ?.let { return it }
        }

        // Last resort: any cached width bucket for this page (e.g. immediately after fold/unfold).
        return runCatching {
            bestCachedBitmapForPage(pageIndex)
        }.getOrNull()
    }

    /**
     * Returns the smallest cached bitmap whose width is close enough to [targetWidthPx] to be
     * reused instead of rendering a near-identical duplicate (see [isCachedBitmapSufficient]).
     */
    private fun findReusableCachedBitmap(pageIndex: Int, targetWidthPx: Int): Bitmap? {
        return runCatching {
            bitmapCache.snapshot().entries.asSequence()
                .filter {
                    it.key.pageIndex == pageIndex &&
                        !it.value.isRecycled &&
                        isCachedBitmapSufficient(it.value.width, targetWidthPx)
                }
                .minByOrNull { it.value.width }
                ?.value
        }.getOrNull()
    }

    private fun bestCachedBitmapForPage(pageIndex: Int): Bitmap? {
        val snapshot = bitmapCache.snapshot()
        return snapshot.entries
            .filter { it.key.pageIndex == pageIndex && !it.value.isRecycled }
            .maxByOrNull { it.key.widthBucketPx * it.key.tier.scaleMultiplier }
            ?.value
    }

    /**
     * Renders [pageIndex] at [baseWidthPx] * [tier.scaleMultiplier] on the serialized render thread.
     * Returns a cached [Bitmap] immediately if available, or `null` if closed/unrenderable.
     *
     * Duplicate-suppression: if the cache already holds a bitmap for this page whose width is
     * within [PDF_CACHED_BITMAP_REUSE_RATIO] of the newly computed target width, that bitmap is
     * returned instead of allocating another almost identical page image. This is what prevents
     * the 3840 px / 8 MP clamps from turning every zoom-tier crossing into a full re-render.
     */
    suspend fun renderPage(pageIndex: Int, baseWidthPx: Int,
        tier: PdfRenderTier = PdfRenderTier.STANDARD): Bitmap? =
        renderPageInternal(pageIndex, baseWidthPx, tier, allowReuse = true)
    // Exact-tier demotion render: skips the isCachedBitmapSufficient reuse shortcut so a
    // demoted visible page really shrinks to [tier]; full-res results cache under the exact key;
    // OOM/cancellation rules are shared with renderPage.
    internal suspend fun renderPageWithoutReuse(pageIndex: Int, baseWidthPx: Int,
        tier: PdfRenderTier = PdfRenderTier.STANDARD): Bitmap? =
        renderPageInternal(pageIndex, baseWidthPx, tier, allowReuse = false)
    private suspend fun renderPageInternal(pageIndex: Int, baseWidthPx: Int,
        tier: PdfRenderTier, allowReuse: Boolean): Bitmap? {
        if (isClosed.get() || pageIndex !in 0 until pageCount) return null
        val bucketedWidth = bucketWidth(baseWidthPx)
        val cacheKey = PageCacheKey(pageIndex, bucketedWidth, tier)
        bitmapCache.get(cacheKey)?.takeUnless { it.isRecycled }?.let { return it }
        // Fast path: metrics are usually already probed by the background warm-up, so a
        // near-identical cached bitmap can be returned without touching the render thread.
        if (allowReuse) {
            targetRenderSize(pageIndex, baseWidthPx, tier)?.let { (targetWidth, _) ->
                findReusableCachedBitmap(pageIndex, targetWidth)?.let { return it }
            }
        }
        return try {
            withContext(renderDispatcher) {
                if (isClosed.get()) return@withContext null
                bitmapCache.get(cacheKey)?.takeUnless { it.isRecycled }?.let { return@withContext it }

                perfTrace("pdf.render_page[page $pageIndex,tier ${tier.name}]") {
                    pdfRenderer.openPage(pageIndex).use { page ->
                        val metrics = PdfPageMetrics(pageIndex, page.width, page.height)
                        cacheMetrics(metrics)

                        val (targetWidth, targetHeight) = computeTargetBitmapSize(
                            baseWidthPx = bucketedWidth,
                            scaleMultiplier = tier.scaleMultiplier,
                            aspectRatio = metrics.aspectRatio
                        )

                        // Re-check with the freshly probed aspect ratio: a neighbour tier may already
                        // have produced exactly this size.
                        if (allowReuse) {
                            findReusableCachedBitmap(pageIndex, targetWidth)?.let { return@withContext it }
                        }

                        var rendered = renderToWhiteBitmap(page, targetWidth, targetHeight)
                        var isFullResolution = rendered != null
                        if (rendered == null) {
                            // A page that scrolled away / a document that was switched must not spend
                            // another full render or trim the cache the new page now depends on.
                            val failureDecision = PdfRenderCachePolicy.decideAfterRenderFailure(
                                currentCoroutineContext().isActive
                            )
                            if (failureDecision == PdfRenderFailureDecision.ABORT) {
                                return@withContext null
                            }
                            // OOM or render fallback: trim half of cache and retry at reduced resolution.
                            bitmapCache.trimToSize(bitmapCache.maxSize() / 2)
                            val fallbackW = (targetWidth * 0.6f).roundToInt().coerceAtLeast(MIN_BITMAP_SIDE_PX)
                            val fallbackH = (targetHeight * 0.6f).roundToInt().coerceAtLeast(MIN_BITMAP_SIDE_PX)
                            rendered = renderToWhiteBitmap(page, fallbackW, fallbackH)
                            isFullResolution = false
                        }

                        val renderedBitmap = rendered
                        if (renderedBitmap != null &&
                            PdfRenderCachePolicy.shouldCacheRendered(
                                isActive = currentCoroutineContext().isActive,
                                isRecycled = renderedBitmap.isRecycled,
                                isClosed = isClosed.get(),
                                isFullResolution = isFullResolution
                            )
                        ) {
                            // Cancellation is only observed when `withContext` resumes, so an old page
                            // task can still get here after the reader switched pages/documents.
                            // Inserting then would evict a bitmap the visible page is displaying.
                            bitmapCache.put(cacheKey, renderedBitmap)
                        }
                        // A reduced-resolution rescue bitmap is returned for immediate display but is
                        // deliberately NOT cached under the tier key, so a later attempt can retry at
                        // full resolution instead of leaving that page permanently blurry.
                        rendered?.takeUnless { it.isRecycled }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("pdf_render_page", t)
            null
        }
    }

    /**
     * Marks every cached bitmap of [pageIndex] as recently used. Prefetch calls this for the
     * page on screen so warming neighbours cannot make the visible page the LRU victim.
     */
    fun touchPage(pageIndex: Int) {
        if (isClosed.get()) return
        runCatching {
            bitmapCache.snapshot().keys
                .filter { it.pageIndex == pageIndex }
                .forEach { key -> bitmapCache.get(key) }
        }
    }

    /**
     * Warms the cache for an adjacent page without throwing on errors or cancellation.
     */
    suspend fun prefetchPage(
        pageIndex: Int,
        baseWidthPx: Int,
        tier: PdfRenderTier = PdfRenderTier.STANDARD
    ) {
        if (isClosed.get() || pageIndex !in 0 until pageCount) return
        if (getCachedBitmap(pageIndex, baseWidthPx, tier) != null) return
        renderPage(pageIndex, baseWidthPx, tier)
    }

    /**
     * Probes the restore/visible page first and then its nearest neighbours, one page at a time
     * and yielding between pages so an in-flight visible-page render is not blocked behind the
     * whole document. This is the synchronous part of opening: it keeps "正在打开 PDF…" short
     * even when the reader restores deep into a scanned file.
     */
    internal suspend fun probeInitialPageMetrics(
        target: PdfInitialProbeTarget,
        maxPages: Int = PDF_INITIAL_METRIC_PROBE_PAGES
    ) {
        probeMetrics(planPageMetricProbeOrder(target.pageIndex, pageCount, maxPages))
    }

    /**
     * Warms page sizes only in a bounded window around the current reading position. A full
     * document sweep competed with visible-page renders on the serialized renderer thread and
     * spent `openPage()` on cover pages the reader had already left. Pages outside the window are
     * still probed on demand by their own `PdfPageSheet` when they are composed.
     */
    internal suspend fun probeNearbyPageMetrics(
        start: PdfNearbyProbeStart,
        maxPages: Int = PDF_BACKGROUND_METRIC_PROBE_PAGES
    ) {
        probeMetrics(planPageMetricProbeOrder(start.pageIndex, pageCount, maxPages))
    }

    private suspend fun probeMetrics(order: List<Int>) {
        if (isClosed.get()) return
        for (index in order) {
            if (isClosed.get()) return
            if (metricsCache.containsKey(index)) continue
            ensurePageMetrics(index)
            yield()
        }
    }

    /**
     * Clears cached bitmaps (for example under memory pressure) without closing the document.
     */
    fun trimMemoryCache(fractionToKeep: Float = 0f) {
        val clamped = fractionToKeep.coerceIn(0f, 1f)
        if (clamped <= 0f) {
            bitmapCache.evictAll()
        } else {
            bitmapCache.trimToSize((bitmapCache.maxSize() * clamped).roundToInt())
        }
    }

    // Selectively removes cached entries failing [keep] under memory pressure; only drops
    // LRU references (never Bitmap.recycle()); returns removed count; safe once closed.
    internal fun evictCachedBitmapsExcept(keep: (PageCacheKey) -> Boolean): Int {
        if (isClosed.get()) return 0
        var evicted = 0
        runCatching {
            val keys = bitmapCache.snapshot().keys.toList()
            for (key in keys) {
                if (!keep(key) && bitmapCache.remove(key) != null) evicted++
            }
        }
        return evicted
    }

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        bitmapCache.evictAll()
        try {
            executor.execute {
                runCatching { pdfRenderer.close() }
                runCatching { parcelFileDescriptor.close() }
            }
        } catch (_: Throwable) {
            // Executor may already be shutting down; ignore safely.
        } finally {
            executor.shutdown()
        }
    }

    private fun renderToWhiteBitmap(
        page: PdfRenderer.Page,
        width: Int,
        height: Int
    ): Bitmap? {
        val safeWidth = width.coerceIn(MIN_BITMAP_SIDE_PX, MAX_BITMAP_DIMENSION_PX)
        val safeHeight = height.coerceIn(MIN_BITMAP_SIDE_PX, MAX_BITMAP_DIMENSION_PX)
        return perfTrace("pdf.render_bitmap[${safeWidth}x${safeHeight}]") {
            try {
                val bitmap = Bitmap.createBitmap(safeWidth, safeHeight, Bitmap.Config.ARGB_8888)
                // Crucial: PDFs frequently have transparent backgrounds; always paint opaque white first.
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Throwable) {
                null
            }
        }
    }

    companion object {
        private const val MIN_CACHE_KB = 16 * 1024 // 16 MiB
        private const val MAX_CACHE_KB = 128 * 1024 // 128 MiB
        private const val MIN_BITMAP_SIDE_PX = PDF_MIN_BITMAP_SIDE_PX
        private const val MAX_BITMAP_DIMENSION_PX = PDF_MAX_BITMAP_DIMENSION_PX
        private const val MIN_VALID_PDF_BYTES = 8L

        /**
         * Opens [file] asynchronously on a dedicated single-threaded renderer executor.
         *
         * Page sizes are not probed here: the caller probes the restore/visible page first via
         * [probeInitialPageMetrics] and reports Ready afterwards. This keeps the open path free
         * of the old fixed cover-page scan (0..3), which delayed a deep restore by four
         * `openPage()` calls that the reader did not need.
         */
        suspend fun open(file: File, strings: AppStrings): Result<PdfPageRenderer> {
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "ZoteroPdfRenderer").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
            val dispatcher = executor.asCoroutineDispatcher()

            var createdRenderer: PdfPageRenderer? = null
            return try {
                val renderer = withContext(dispatcher) {
                    if (file.path.isBlank() || !file.exists() || !file.isFile) {
                        throw PdfOpenException.FileMissingException(file, strings)
                    }
                    if (!file.canRead()) {
                        throw PdfOpenException.CorruptedPdfException(
                            strings[R.string.reader_pdf_renderer_permission_denied]
                        )
                    }
                    val fileLen = runCatching { file.length() }.getOrDefault(0L)
                    if (fileLen <= 0L) {
                        throw PdfOpenException.EmptyFileException(file, strings)
                    }
                    if (fileLen < MIN_VALID_PDF_BYTES || !hasValidPdfHeader(file)) {
                        throw PdfOpenException.CorruptedPdfException(
                            strings[R.string.reader_pdf_renderer_invalid_format]
                        )
                    }

                    val pfd = try {
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    } catch (fnf: FileNotFoundException) {
                        throw PdfOpenException.FileMissingException(file, strings)
                    } catch (se: SecurityException) {
                        throw PdfOpenException.CorruptedPdfException(
                            strings[R.string.reader_pdf_renderer_permission_denied_open],
                            se
                        )
                    } catch (t: Throwable) {
                        throw PdfOpenException.CorruptedPdfException(
                            strings[R.string.reader_pdf_renderer_open_local_failed],
                            t
                        )
                    }

                    val nativeRenderer = try {
                        PdfRenderer(pfd)
                    } catch (se: SecurityException) {
                        runCatching { pfd.close() }
                        throw PdfOpenException.PasswordProtectedException(se, strings)
                    } catch (t: Throwable) {
                        runCatching { pfd.close() }
                        throw PdfOpenException.CorruptedPdfException(
                            strings[R.string.reader_pdf_renderer_parse_failed],
                            t
                        )
                    }

                    openPdfRendererDocument(
                        openDocument = { nativeRenderer },
                        readPageCount = { it.pageCount },
                        closeDocument = { native ->
                            runCatching { native.close() }
                            runCatching { pfd.close() }
                        },
                        pageCountFailure = { t ->
                            PdfOpenException.CorruptedPdfException(
                                strings[R.string.reader_pdf_renderer_page_count_failed],
                                t
                            )
                        },
                        emptyDocumentFailure = {
                            PdfOpenException.CorruptedPdfException(
                                strings[R.string.reader_pdf_renderer_no_pages]
                            )
                        },
                        createRenderer = { native, count ->
                            PdfPageRenderer(
                                file = file,
                                parcelFileDescriptor = pfd,
                                pdfRenderer = native,
                                executor = executor,
                                renderDispatcher = dispatcher,
                                pageCount = count
                            ).also { createdRenderer = it }
                        }
                    )
                }
                Result.success(renderer)
            } catch (ce: CancellationException) {
                createdRenderer?.close() ?: executor.shutdownNow()
                throw ce
            } catch (t: Throwable) {
                createdRenderer?.close() ?: executor.shutdownNow()
                Result.failure(t)
            }
        }

        private fun computeCacheCapacityKb(): Int {
            val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024L)
                .coerceAtLeast(MIN_CACHE_KB.toLong())
            return (maxMemoryKb / 6L)
                .coerceIn(MIN_CACHE_KB.toLong(), MAX_CACHE_KB.toLong())
                .toInt()
        }

        internal fun bucketWidth(widthPx: Int): Int = bucketPdfWidth(widthPx)

        internal fun computeTargetBitmapSize(
            baseWidthPx: Int,
            scaleMultiplier: Float,
            aspectRatio: Float
        ): Pair<Int, Int> = computePdfBitmapSize(baseWidthPx, scaleMultiplier, aspectRatio)

        private fun hasValidPdfHeader(file: File): Boolean {
            return try {
                val buffer = ByteArray(1024)
                val bytesRead = FileInputStream(file).use { it.read(buffer) }
                if (bytesRead < 5) return false
                val header = String(buffer, 0, bytesRead, Charsets.ISO_8859_1)
                header.contains("%PDF-")
            } catch (_: Throwable) {
                false
            }
        }
    }
}
