package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.ui.theme.resolveNotePalette
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Complete input key for one rendered note document.
 *
 * Every input that can change [buildEditorialNoteHtml]'s output is part of the key: the full raw
 * HTML (no hash collisions), theme/preview/paper flags, explicit document language, the system
 * locale tag used for language fallback, the [AppStrings] instance whose language resources
 * localize the notice copy, and the fingerprint of locally resolved inline images. The cache is
 * scoped to one `NoteWebView` instance, so it never holds an old Activity's strings or Resources
 * after configuration changes.
 */
internal data class NoteRenderKey(
    val rawHtml: String,
    val isDarkTheme: Boolean,
    val isCompactPreview: Boolean,
    val usePaperBackground: Boolean,
    val documentLanguage: String?,
    val systemLocaleTag: String,
    val strings: AppStrings,
    val imageFingerprint: String = ""
)

internal fun noteRenderKeyFor(
    rawHtml: String,
    isDarkTheme: Boolean,
    isCompactPreview: Boolean,
    usePaperBackground: Boolean,
    documentLanguage: String? = null,
    systemLocale: Locale = Locale.getDefault(),
    strings: AppStrings,
    imageFingerprint: String = ""
): NoteRenderKey = NoteRenderKey(
    rawHtml = rawHtml,
    isDarkTheme = isDarkTheme,
    isCompactPreview = isCompactPreview,
    usePaperBackground = usePaperBackground,
    documentLanguage = documentLanguage,
    systemLocaleTag = systemLocale.toLanguageTag(),
    strings = strings,
    imageFingerprint = imageFingerprint
)

internal fun renderNoteDocument(
    key: NoteRenderKey,
    inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
    imageLimits: NoteImageInlineLimits = NoteImageInlineLimits()
): String =
    buildEditorialNoteHtml(
        rawHtml = key.rawHtml,
        isDarkTheme = key.isDarkTheme,
        isCompactPreview = key.isCompactPreview,
        usePaperBackground = key.usePaperBackground,
        documentLanguage = key.documentLanguage,
        systemLocale = Locale.forLanguageTag(key.systemLocaleTag),
        strings = key.strings,
        inlineImages = inlineImages,
        imageLimits = imageLimits
    )

/** A rendered note document together with its precomputed content hash. */
internal data class NoteDocumentSnapshot(
    val html: String,
    val contentHash: Int
) {
    /** UTF-16 worst-case estimate of the memory retained by [html]. */
    val estimatedBytes: Long get() = html.length.toLong() * 2L
}

/**
 * Renders the document and computes its content hash on [dispatcher] (default
 * [Dispatchers.Default]), degrading render OOM to an image-free document or plain text. Rendered
 * HTML can grow to tens of megabytes once base64 images are inlined, so callers must never scan
 * it with [String.hashCode] on the main thread.
 */
internal suspend fun renderNoteDocumentForDisplay(
    key: NoteRenderKey,
    inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
    imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
    stages: NoteRenderStages = NoteRenderStages(),
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): NoteDisplayRenderResult = withContext(dispatcher) {
    renderNoteDocumentWithFallback(
        key = key,
        inlineImages = inlineImages,
        imageLimits = imageLimits,
        stages = stages
    )
}

/** Default estimated-byte budget for cached rendered note documents (UTF-16 worst case). */
internal const val DEFAULT_NOTE_DOCUMENT_CACHE_MAX_BYTES: Long = 16L * 1024L * 1024L

/**
 * Bounded, access-ordered LRU cache for rendered note documents. Main thread only.
 *
 * Entries are bounded by both [maxEntries] and an estimated UTF-16 byte budget ([maxBytes]).
 * A single document larger than the whole byte budget is never cached and also removes any
 * stale entry for the same key; very large notes with inline images are still displayed once and
 * the coordinator may hand the just-committed snapshot back once to the composition that produced
 * it, without occupying the bounded cache. [clear] bumps [clearGeneration] so in-flight work
 * started before a wipe cannot repopulate the cache.
 */
internal class NoteDocumentCache(
    maxEntries: Int = 4,
    maxBytes: Long = DEFAULT_NOTE_DOCUMENT_CACHE_MAX_BYTES
) {
    private val capacity = maxEntries.coerceAtLeast(1)
    private val byteCapacity = maxBytes.coerceAtLeast(0L)
    private var totalBytes: Long = 0L
    private val entries = LinkedHashMap<NoteRenderKey, NoteDocumentSnapshot>(16, 0.75f, true)

    var clearGeneration: Long = 0L
        private set

    fun get(key: NoteRenderKey): String? = entries[key]?.html

    fun put(key: NoteRenderKey, value: String) {
        put(key, NoteDocumentSnapshot(html = value, contentHash = value.hashCode()))
    }

    fun put(key: NoteRenderKey, snapshot: NoteDocumentSnapshot) {
        val cost = snapshot.estimatedBytes
        entries.remove(key)?.let { previous -> totalBytes -= previous.estimatedBytes }
        if (cost > byteCapacity) return
        entries[key] = snapshot
        totalBytes += cost
        while (entries.size > capacity || totalBytes > byteCapacity) {
            val iterator = entries.entries.iterator()
            if (!iterator.hasNext()) break
            val eldest = iterator.next()
            iterator.remove()
            totalBytes -= eldest.value.estimatedBytes
        }
    }

    fun getSnapshot(key: NoteRenderKey): NoteDocumentSnapshot? = entries[key]

    fun clear() {
        entries.clear()
        totalBytes = 0L
        clearGeneration += 1L
    }

    val size: Int get() = entries.size
    val estimatedBytes: Long get() = totalBytes
}

internal sealed interface NoteRenderStart
internal data class Ready(
    val key: NoteRenderKey,
    val html: String,
    val contentHash: Int = html.hashCode()
) : NoteRenderStart
internal data class Loading(val key: NoteRenderKey, val token: Long) : NoteRenderStart

/**
 * Coordinates asynchronous document rendering for one composition owner.
 *
 * Each [begin] invalidates older in-flight work by bumping [generation] and recording [activeKey].
 * A background result is only written back (and only then enters the cache) through [commit] when
 * both its token and key still match and the cache has not been cleared since [begin]. [invalidate]
 * additionally drops the active key and clears the cache, so identity changes cannot leave stale
 * documents behind.
 *
 * A document that is too large for the bounded cache (an over-budget K2 from a level-one
 * degradation) is still handed back once by the next [begin] for the same key via a single
 * non-cached handoff slot, so recomposition reuses the just-built snapshot and never triggers a
 * third render. The slot holds only a reference to the snapshot the caller already owns, is
 * dropped by [invalidate], and is replaced as soon as another key begins or another snapshot
 * commits; it is not counted in [NoteDocumentCache.size] or [NoteDocumentCache.estimatedBytes].
 */
internal class NoteRenderCoordinator(private val cache: NoteDocumentCache) {
    var generation: Long = 0L
        private set
    var activeKey: NoteRenderKey? = null
        private set
    private var activeCacheGeneration: Long = 0L
    private var uncachedHandoff: Ready? = null

    fun begin(key: NoteRenderKey): NoteRenderStart {
        generation += 1
        activeKey = key
        activeCacheGeneration = cache.clearGeneration
        val cached = cache.getSnapshot(key)
        if (cached != null) {
            uncachedHandoff = null
            return Ready(key, cached.html, cached.contentHash)
        }
        val handoff = uncachedHandoff
        if (handoff != null && handoff.key == key) {
            return handoff
        }
        uncachedHandoff = null
        return Loading(key, generation)
    }

    fun isCurrent(token: Long, key: NoteRenderKey): Boolean =
        token == generation && key == activeKey && activeCacheGeneration == cache.clearGeneration

    fun commit(
        token: Long,
        key: NoteRenderKey,
        html: String,
        contentHash: Int = html.hashCode(),
        degradation: NoteRenderDegradation = NoteRenderDegradation.NONE
    ): Boolean {
        if (!isCurrent(token, key)) return false
        if (degradation == NoteRenderDegradation.NONE) {
            cache.put(key, NoteDocumentSnapshot(html = html, contentHash = contentHash))
            uncachedHandoff = if (cache.getSnapshot(key) != null) {
                null
            } else {
                Ready(key, html, contentHash)
            }
        } else {
            uncachedHandoff = null
        }
        return true
    }

    fun invalidate() {
        generation += 1
        activeKey = null
        uncachedHandoff = null
        cache.clear()
    }

    fun currentDocument(ready: NoteRenderStart?, currentKey: NoteRenderKey): String? {
        val readyState = ready as? Ready ?: return null
        return if (readyState.key == currentKey) readyState.html else null
    }
}

/**
 * Identity of the local image state a note resolution or render was produced for. Any change to
 * the image service instance, its invalidation revision or the foreground refresh tick changes
 * the identity and forces attached work to be discarded and resolved again from local sources.
 */
internal data class NoteImageStateIdentity(
    val imageService: NoteImageLocalService?,
    val imageRevision: Long,
    val refreshTick: Long
)

/**
 * Next foreground refresh tick for [NoteImageStateIdentity]. Resuming with a note body that has
 * no keyed image references (or without an available image service) keeps the identity unchanged,
 * so the render session is not cleared and an image-less note neither reloads nor loses its
 * WebView scroll position on every return to the foreground.
 */
internal fun nextNoteImageRefreshTick(
    currentTick: Long,
    rawHtml: String,
    hasImageService: Boolean
): Long = if (hasImageService && noteRawHtmlMayReferenceImages(rawHtml)) {
    currentTick + 1L
} else {
    currentTick
}

/**
 * Per-composition owner of note image resolution tokens, the bounded rendered-document cache and
 * render coordination.
 *
 * The session never caches image bytes across identities and never writes them to disk; resolved
 * bytes live only in the caller's current composition state and are dropped when [invalidate] or
 * a new identity discards them. Identity changes and [invalidate] bump both the image resolution
 * and render generations and clear the document cache, so late results from an older identity
 * cannot publish images or repopulate stale HTML.
 */
internal class NoteRenderSession(
    private val cache: NoteDocumentCache = NoteDocumentCache()
) {
    private val coordinator = NoteRenderCoordinator(cache)
    private var imageResolutionGeneration: Long = 0L
    private var currentIdentity: NoteImageStateIdentity? = null

    val cacheSize: Int get() = cache.size
    val cacheEstimatedBytes: Long get() = cache.estimatedBytes

    private fun adoptIdentity(identity: NoteImageStateIdentity) {
        if (identity == currentIdentity) return
        currentIdentity = identity
        imageResolutionGeneration += 1L
        coordinator.invalidate()
    }

    fun beginImageResolution(identity: NoteImageStateIdentity): Long {
        adoptIdentity(identity)
        imageResolutionGeneration += 1L
        return imageResolutionGeneration
    }

    fun isCurrentImageResolution(token: Long, identity: NoteImageStateIdentity): Boolean =
        token == imageResolutionGeneration && identity == currentIdentity

    fun beginRender(identity: NoteImageStateIdentity, key: NoteRenderKey): NoteRenderStart {
        adoptIdentity(identity)
        return coordinator.begin(key)
    }

    fun isCurrentRender(identity: NoteImageStateIdentity, token: Long, key: NoteRenderKey): Boolean {
        if (identity != currentIdentity) return false
        return coordinator.isCurrent(token, key)
    }

    fun commitRender(
        identity: NoteImageStateIdentity,
        token: Long,
        key: NoteRenderKey,
        snapshot: NoteDocumentSnapshot,
        degradation: NoteRenderDegradation = NoteRenderDegradation.NONE
    ): Boolean {
        if (identity != currentIdentity) return false
        return coordinator.commit(token, key, snapshot.html, snapshot.contentHash, degradation)
    }

    /**
     * Materializes the image-free view of a level-one degraded render: registers K2 =
     * `key.copy(imageFingerprint = "")` as a legitimate [NoteRenderDegradation.NONE] document and
     * returns [Ready] so the next composition reuses the cached snapshot, or the coordinator's
     * single non-cached handoff slot when the snapshot exceeds the cache byte budget, instead of
     * rendering a third time. Returns null without touching the cache when identity, token, key
     * or cache generation are stale. The caller must have validated the original K1 token first.
     */
    fun acceptImageFreeSnapshot(
        identity: NoteImageStateIdentity,
        token: Long,
        key: NoteRenderKey,
        snapshot: NoteDocumentSnapshot
    ): Ready? {
        if (identity != currentIdentity) return null
        if (!coordinator.isCurrent(token, key)) return null
        val k2 = key.copy(imageFingerprint = "")
        return when (val start = coordinator.begin(k2)) {
            is Ready -> start
            is Loading -> if (coordinator.commit(start.token, k2, snapshot.html, snapshot.contentHash)) {
                Ready(k2, snapshot.html, snapshot.contentHash)
            } else {
                null
            }
        }
    }

    fun currentDocument(
        identity: NoteImageStateIdentity,
        ready: NoteRenderStart?,
        currentKey: NoteRenderKey
    ): String? {
        if (identity != currentIdentity) return null
        return coordinator.currentDocument(ready, currentKey)
    }

    fun invalidate() {
        currentIdentity = null
        imageResolutionGeneration += 1L
        coordinator.invalidate()
    }
}

/**
 * Tiny styled shell shown only before the first background render finishes. It carries the same
 * CSP and surface colors as the editorial document so the WebView never flashes an unstyled page.
 */
internal fun buildNoteLoadingPlaceholderHtml(
    isDarkTheme: Boolean,
    isCompactPreview: Boolean,
    usePaperBackground: Boolean,
    loadingText: String = ""
): String {
    val notePalette = resolveNotePalette(isDarkTheme)
    val background = notePalette.backgroundColorCss(usePaperBackground)
    val textSecondary = notePalette.textSecondaryCss
    val maxWidth = if (isCompactPreview) "100%" else "720px"
    val padding = if (isCompactPreview) "12px 14px 16px 14px" else "22px 22px 48px 22px"
    val body = if (loadingText.isEmpty()) {
        "<div style=\"max-width:$maxWidth;margin:0 auto;padding:$padding;min-height:1px;\"></div>"
    } else {
        val textTopPadding = if (isCompactPreview) "24px" else "120px"
        "<div style=\"max-width:$maxWidth;margin:0 auto;padding:$padding;min-height:1px;\">" +
            "<div style=\"padding-top:$textTopPadding;text-align:center;" +
            "font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;" +
            "font-size:14px;line-height:1.5;color:$textSecondary;\">" +
            escapeHtml(loadingText) +
            "</div></div>"
    }
    return "<!DOCTYPE html><html><head><meta charset=\"utf-8\" />" +
        "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; " +
        "img-src data:; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'; " +
        "frame-src 'none'; object-src 'none'\" />" +
        "<meta name=\"referrer\" content=\"no-referrer\" /></head>" +
        "<body style=\"margin:0;padding:0;background-color:$background;\">" +
        body +
        "</body></html>"
}

/** Degradation level reached by [renderNoteDocumentWithFallback]. */
internal enum class NoteRenderDegradation {
    /** Complete render; a full-document cache entry may be stored. */
    NONE,

    /** Level one: inline images dropped, document re-rendered with an empty image map. */
    IMAGES_DROPPED,

    /** Level two: HTML rendering failed; a localized plain-text fallback was built. */
    PLAIN_TEXT,

    /** Level two terminal state: building the plain-text fallback also ran out of memory. */
    PLAIN_TEXT_FAILED
}

/**
 * Result of displaying a note: a rendered [Document] (possibly degraded to an image-free variant)
 * or a [PlainText] fallback. Only OOM is degraded; cancellation and other errors propagate.
 */
internal sealed interface NoteDisplayRenderResult {
    val contentHash: Int

    /** Only valid on [Document]; [PlainText] fails fast instead of returning empty HTML. */
    val html: String

    data class Document(
        val snapshot: NoteDocumentSnapshot,
        val degradation: NoteRenderDegradation = NoteRenderDegradation.NONE
    ) : NoteDisplayRenderResult {
        override val contentHash: Int get() = snapshot.contentHash
        override val html: String get() = snapshot.html
    }

    data class PlainText(
        val text: String,
        override val contentHash: Int,
        val failed: Boolean = false
    ) : NoteDisplayRenderResult {
        override val html: String get() = error("plain-text render results have no HTML")
    }
}

/**
 * Injectable default stages for the render state machine. Production defaults wrap the existing
 * [renderNoteDocument] (with the `note.build_html` trace) and [htmlToSafePlainTextFallback].
 */
internal class NoteRenderStages(
    val renderHtml: (NoteRenderKey, Map<String, NoteImageLocalResult>, NoteImageInlineLimits) -> String = { key, inlineImages, imageLimits ->
        perfTrace("note.build_html") {
            renderNoteDocument(key = key, inlineImages = inlineImages, imageLimits = imageLimits)
        }
    },
    val buildPlainText: (NoteRenderKey) -> String = { key ->
        htmlToSafePlainTextFallback(key.rawHtml, key.strings)
    },
    val onOutOfMemory: (NoteRenderDegradation) -> Unit = ::recordNoteRenderOutOfMemory
)

private sealed interface NoteHtmlAttempt {
    data class Rendered(val snapshot: NoteDocumentSnapshot) : NoteHtmlAttempt
    data object OutOfMemory : NoteHtmlAttempt
}

private fun attemptHtml(
    key: NoteRenderKey,
    inlineImages: Map<String, NoteImageLocalResult>,
    imageLimits: NoteImageInlineLimits,
    stages: NoteRenderStages
): NoteHtmlAttempt = try {
    val html = stages.renderHtml(key, inlineImages, imageLimits)
    NoteHtmlAttempt.Rendered(NoteDocumentSnapshot(html = html, contentHash = html.hashCode()))
} catch (_: OutOfMemoryError) {
    NoteHtmlAttempt.OutOfMemory
}

private fun notifyOutOfMemory(stages: NoteRenderStages, degradation: NoteRenderDegradation) {
    try {
        stages.onOutOfMemory(degradation)
    } catch (_: OutOfMemoryError) {
        // Diagnostic recording is best-effort; cancellation and other errors still propagate.
    }
}

/**
 * Pure two-level OOM degradation state machine (suspend only for [ensureActive] and the default
 * stage functions). With inline images, an OOM first retries with an empty image map and then
 * falls back to plain text; without images the image-free retry is skipped. Only
 * [OutOfMemoryError] is caught; cancellation is rethrown before any retry or diagnostic, and
 * other errors/exceptions propagate unchanged.
 */
internal suspend fun renderNoteDocumentWithFallback(
    key: NoteRenderKey,
    inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
    imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
    stages: NoteRenderStages = NoteRenderStages()
): NoteDisplayRenderResult {
    if (inlineImages.isNotEmpty()) {
        val full = attemptHtml(key, inlineImages, imageLimits, stages)
        if (full is NoteHtmlAttempt.Rendered) {
            return NoteDisplayRenderResult.Document(full.snapshot, NoteRenderDegradation.NONE)
        }
        currentCoroutineContext().ensureActive()
        notifyOutOfMemory(stages, NoteRenderDegradation.IMAGES_DROPPED)
        val noImages = attemptHtml(key, emptyMap(), imageLimits, stages)
        if (noImages is NoteHtmlAttempt.Rendered) {
            return NoteDisplayRenderResult.Document(
                noImages.snapshot,
                NoteRenderDegradation.IMAGES_DROPPED
            )
        }
        currentCoroutineContext().ensureActive()
        notifyOutOfMemory(stages, NoteRenderDegradation.PLAIN_TEXT)
    } else {
        val only = attemptHtml(key, emptyMap(), imageLimits, stages)
        if (only is NoteHtmlAttempt.Rendered) {
            return NoteDisplayRenderResult.Document(only.snapshot, NoteRenderDegradation.NONE)
        }
        currentCoroutineContext().ensureActive()
        notifyOutOfMemory(stages, NoteRenderDegradation.PLAIN_TEXT)
    }
    return try {
        val text = stages.buildPlainText(key)
        NoteDisplayRenderResult.PlainText(text = text, contentHash = text.hashCode(), failed = false)
    } catch (_: OutOfMemoryError) {
        currentCoroutineContext().ensureActive()
        notifyOutOfMemory(stages, NoteRenderDegradation.PLAIN_TEXT_FAILED)
        NoteDisplayRenderResult.PlainText(text = "", contentHash = 0, failed = true)
    }
}

/**
 * Builds the plain-text fallback on [dispatcher] after a `loadDataWithBaseURL` OOM, with the same
 * only-OOM catch and best-effort fixed diagnostic as the state machine's terminal level.
 */
internal suspend fun buildNotePlainTextForLoadOutOfMemory(
    key: NoteRenderKey,
    stages: NoteRenderStages = NoteRenderStages(),
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): NoteDisplayRenderResult.PlainText = withContext(dispatcher) {
    try {
        val text = stages.buildPlainText(key)
        NoteDisplayRenderResult.PlainText(text = text, contentHash = text.hashCode(), failed = false)
    } catch (_: OutOfMemoryError) {
        currentCoroutineContext().ensureActive()
        notifyOutOfMemory(stages, NoteRenderDegradation.PLAIN_TEXT_FAILED)
        NoteDisplayRenderResult.PlainText(text = "", contentHash = 0, failed = true)
    }
}

/** Records the fixed, sanitized D4 diagnostic for one render degradation level. */
internal fun recordNoteRenderOutOfMemory(degradation: NoteRenderDegradation) {
    val tag: String
    val message: String
    when (degradation) {
        NoteRenderDegradation.NONE -> return
        NoteRenderDegradation.IMAGES_DROPPED -> {
            tag = "note_render_oom_images"
            message = "note render degraded: inline images dropped"
        }
        NoteRenderDegradation.PLAIN_TEXT -> {
            tag = "note_render_oom_plain_text"
            message = "note render degraded: plain text fallback"
        }
        NoteRenderDegradation.PLAIN_TEXT_FAILED -> {
            tag = "note_render_oom_plain_text_failed"
            message = "note render degraded: plain text unavailable"
        }
    }
    SafeCrashRecorder.recordNonFatal(tag, OutOfMemoryError(message))
}

/** Records the fixed, sanitized diagnostic when inline image resolution degrades on OOM. */
internal fun recordNoteImageResolveOutOfMemory() {
    SafeCrashRecorder.recordNonFatal(
        "note_image_resolve_oom",
        OutOfMemoryError("note image resolution degraded: no inline images")
    )
}

/** Testable mirror of the NoteWebView render/degradation state used by the publication router. */
internal data class NoteRenderUiState(
    val lastReadyDocument: Ready? = null,
    val lastDisplayedDocument: NoteDocumentSnapshot? = null,
    val degradedPlainText: String? = null,
    val plainTextFailed: Boolean = false,
    val plainTextPending: Boolean = false,
    val renderEpoch: Int = 0
) {
    val showingPlainText: Boolean get() = plainTextPending || degradedPlainText != null
}

internal sealed interface NoteRenderPublication {
    /** Stale result or no-op: production writes no state, clears no images and keeps the epoch. */
    data object Ignored : NoteRenderPublication

    data class Apply(
        val next: NoteRenderUiState,
        val clearResolvedInlineImages: Boolean = false
    ) : NoteRenderPublication
}

/**
 * Routes one state-machine result into cache side effects and the next UI state. All session
 * freshness checks and cache writes happen here; production effects only apply the publication.
 */
internal fun routeNoteRenderResult(
    result: NoteDisplayRenderResult,
    session: NoteRenderSession,
    identity: NoteImageStateIdentity,
    token: Long,
    key: NoteRenderKey,
    current: NoteRenderUiState
): NoteRenderPublication {
    when (result) {
        is NoteDisplayRenderResult.Document -> when (result.degradation) {
            NoteRenderDegradation.NONE -> {
                if (!session.commitRender(identity, token, key, result.snapshot)) {
                    return NoteRenderPublication.Ignored
                }
                return NoteRenderPublication.Apply(
                    next = current.copy(
                        lastReadyDocument = Ready(key, result.snapshot.html, result.snapshot.contentHash),
                        lastDisplayedDocument = result.snapshot,
                        degradedPlainText = null,
                        plainTextFailed = false,
                        plainTextPending = false
                    ),
                    clearResolvedInlineImages = false
                )
            }
            NoteRenderDegradation.IMAGES_DROPPED -> {
                if (!session.commitRender(
                        identity,
                        token,
                        key,
                        result.snapshot,
                        degradation = NoteRenderDegradation.IMAGES_DROPPED
                    )
                ) {
                    return NoteRenderPublication.Ignored
                }
                val readyK2 = session.acceptImageFreeSnapshot(identity, token, key, result.snapshot)
                    ?: return NoteRenderPublication.Ignored
                return NoteRenderPublication.Apply(
                    next = current.copy(
                        lastReadyDocument = readyK2,
                        lastDisplayedDocument = result.snapshot,
                        degradedPlainText = null,
                        plainTextFailed = false,
                        plainTextPending = false,
                        renderEpoch = current.renderEpoch + 1
                    ),
                    clearResolvedInlineImages = true
                )
            }
            NoteRenderDegradation.PLAIN_TEXT,
            NoteRenderDegradation.PLAIN_TEXT_FAILED -> return NoteRenderPublication.Ignored
        }
        is NoteDisplayRenderResult.PlainText -> {
            if (!session.isCurrentRender(identity, token, key)) {
                return NoteRenderPublication.Ignored
            }
            return NoteRenderPublication.Apply(
                next = current.copy(
                    lastReadyDocument = null,
                    lastDisplayedDocument = null,
                    degradedPlainText = result.text,
                    plainTextFailed = result.failed,
                    plainTextPending = false
                ),
                clearResolvedInlineImages = true
            )
        }
    }
}

private fun notifyOutOfMemoryCallback(onOutOfMemory: () -> Unit) {
    try {
        onOutOfMemory()
    } catch (_: OutOfMemoryError) {
        // Diagnostic recording is best-effort; cancellation and other errors still propagate.
    }
}

/**
 * State transition for a `loadDataWithBaseURL` OOM: fixed diagnostic (best-effort), drop the
 * large document/image references and request the off-main plain-text build.
 */
internal fun routeNoteLoadDataOutOfMemory(
    current: NoteRenderUiState,
    onOutOfMemory: () -> Unit = { recordNoteRenderOutOfMemory(NoteRenderDegradation.PLAIN_TEXT) }
): NoteRenderPublication.Apply {
    notifyOutOfMemoryCallback(onOutOfMemory)
    return NoteRenderPublication.Apply(
        next = current.copy(
            lastReadyDocument = null,
            lastDisplayedDocument = null,
            degradedPlainText = null,
            plainTextFailed = false,
            plainTextPending = true
        ),
        clearResolvedInlineImages = true
    )
}

/** Publishes the plain-text result built off main only while the state is still pending. */
internal fun routeLoadOutOfMemoryPlainTextBuilt(
    current: NoteRenderUiState,
    result: NoteDisplayRenderResult.PlainText
): NoteRenderPublication {
    if (!current.plainTextPending) return NoteRenderPublication.Ignored
    return NoteRenderPublication.Apply(
        next = current.copy(
            plainTextPending = false,
            degradedPlainText = result.text,
            plainTextFailed = result.failed
        ),
        clearResolvedInlineImages = false
    )
}

internal data class NotePlainTextRetryOutcome(
    val uiState: NoteRenderUiState,
    val retryState: NoteWebViewRetryState,
    val retryAccepted: Boolean
)

/**
 * Pure state transition for the retry button on the OOM plain-text path: spends the shared retry
 * budget, clears the plain-text state and bumps [NoteRenderUiState.renderEpoch] so recomposition
 * starts a fresh render. Rejected with zero change outside plain-text state or once the shared
 * [MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS] budget is exhausted.
 */
internal fun requestPlainTextRetry(
    current: NoteRenderUiState,
    retryState: NoteWebViewRetryState
): NotePlainTextRetryOutcome {
    val showingPlainText = current.plainTextPending || current.degradedPlainText != null
    if (!showingPlainText || !retryState.plan.canRetry) {
        return NotePlainTextRetryOutcome(current, retryState, retryAccepted = false)
    }
    return NotePlainTextRetryOutcome(
        uiState = current.copy(
            lastReadyDocument = null,
            lastDisplayedDocument = null,
            degradedPlainText = null,
            plainTextFailed = false,
            plainTextPending = false,
            renderEpoch = current.renderEpoch + 1
        ),
        retryState = retryState.afterRetryRequested(),
        retryAccepted = true
    )
}

/**
 * Chooses the body of NotePlainTextFallbackView: pending builds show nothing, an explicit
 * override (including the failed empty string) never recomputes legacy HTML, and only the
 * legacy `webViewInitFailed` path calls [computeLegacy].
 */
internal fun resolveNotePlainTextBody(
    plainTextOverride: String?,
    plainTextPending: Boolean,
    emptyNoteText: String,
    computeLegacy: () -> String
): String? = when {
    plainTextPending -> null
    plainTextOverride != null -> plainTextOverride.ifBlank { emptyNoteText }
    else -> computeLegacy().ifBlank { emptyNoteText }
}
