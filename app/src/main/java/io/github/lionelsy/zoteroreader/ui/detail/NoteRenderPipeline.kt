package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.ui.theme.resolveNotePalette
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

/** Bounded, access-ordered LRU cache for rendered note documents. Main thread only. */
internal class NoteDocumentCache(maxEntries: Int = 4) {
    private val capacity = maxEntries.coerceAtLeast(1)
    private val entries = object : LinkedHashMap<NoteRenderKey, String>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<NoteRenderKey, String>?
        ): Boolean = size > capacity
    }

    fun get(key: NoteRenderKey): String? = entries[key]

    fun put(key: NoteRenderKey, value: String) {
        entries[key] = value
    }

    fun clear() {
        entries.clear()
    }

    val size: Int get() = entries.size
}

internal sealed interface NoteRenderStart
internal data class Ready(val key: NoteRenderKey, val html: String) : NoteRenderStart
internal data class Loading(val key: NoteRenderKey, val token: Long) : NoteRenderStart

/**
 * Coordinates asynchronous document rendering for one composition owner.
 *
 * Each [begin] invalidates older in-flight work by bumping [generation] and recording [activeKey].
 * A background result is only written back (and only then enters the cache) through [commit] when
 * both its token and key still match; late results from a fast note switch are discarded.
 */
internal class NoteRenderCoordinator(private val cache: NoteDocumentCache) {
    var generation: Long = 0L
        private set
    var activeKey: NoteRenderKey? = null
        private set

    fun begin(key: NoteRenderKey): NoteRenderStart {
        generation += 1
        activeKey = key
        val cached = cache.get(key)
        return if (cached != null) {
            Ready(key, cached)
        } else {
            Loading(key, generation)
        }
    }

    fun commit(token: Long, key: NoteRenderKey, html: String): Boolean {
        if (token != generation || key != activeKey) return false
        cache.put(key, html)
        return true
    }

    fun currentDocument(ready: NoteRenderStart?, currentKey: NoteRenderKey): String? {
        val readyState = ready as? Ready ?: return null
        return if (readyState.key == currentKey) readyState.html else null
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
