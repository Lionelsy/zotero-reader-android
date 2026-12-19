package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.ui.theme.resolveNotePalette
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.Dispatchers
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
 * Renders the document and computes its content hash on [Dispatchers.Default]. Rendered HTML can
 * grow to tens of megabytes once base64 images are inlined, so callers must never scan it with
 * [String.hashCode] on the main thread.
 */
internal suspend fun renderNoteDocumentForDisplay(
    key: NoteRenderKey,
    inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
    imageLimits: NoteImageInlineLimits = NoteImageInlineLimits()
): NoteDocumentSnapshot = withContext(Dispatchers.Default) {
    val html = perfTrace("note.build_html") {
        renderNoteDocument(
            key = key,
            inlineImages = inlineImages,
            imageLimits = imageLimits
        )
    }
    NoteDocumentSnapshot(html = html, contentHash = html.hashCode())
}

/** Default estimated-byte budget for cached rendered note documents (UTF-16 worst case). */
internal const val DEFAULT_NOTE_DOCUMENT_CACHE_MAX_BYTES: Long = 16L * 1024L * 1024L

/**
 * Bounded, access-ordered LRU cache for rendered note documents. Main thread only.
 *
 * Entries are bounded by both [maxEntries] and an estimated UTF-16 byte budget ([maxBytes]).
 * A single document larger than the whole byte budget is never cached and also removes any
 * stale entry for the same key; very large notes with inline images are still displayed once,
 * they simply render again instead of staying in memory. [clear] bumps [clearGeneration] so
 * in-flight work started before a wipe cannot repopulate the cache.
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
 */
internal class NoteRenderCoordinator(private val cache: NoteDocumentCache) {
    var generation: Long = 0L
        private set
    var activeKey: NoteRenderKey? = null
        private set
    private var activeCacheGeneration: Long = 0L

    fun begin(key: NoteRenderKey): NoteRenderStart {
        generation += 1
        activeKey = key
        activeCacheGeneration = cache.clearGeneration
        val cached = cache.getSnapshot(key)
        return if (cached != null) {
            Ready(key, cached.html, cached.contentHash)
        } else {
            Loading(key, generation)
        }
    }

    fun commit(
        token: Long,
        key: NoteRenderKey,
        html: String,
        contentHash: Int = html.hashCode()
    ): Boolean {
        if (token != generation || key != activeKey) return false
        if (activeCacheGeneration != cache.clearGeneration) return false
        cache.put(key, NoteDocumentSnapshot(html = html, contentHash = contentHash))
        return true
    }

    fun invalidate() {
        generation += 1
        activeKey = null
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

    fun commitRender(
        identity: NoteImageStateIdentity,
        token: Long,
        key: NoteRenderKey,
        snapshot: NoteDocumentSnapshot
    ): Boolean {
        if (identity != currentIdentity) return false
        return coordinator.commit(token, key, snapshot.html, snapshot.contentHash)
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
