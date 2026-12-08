package io.github.lionelsy.zoteroreader.ui.detail

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular
import io.github.lionelsy.zoteroreader.util.ExternalPdfOpener
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Security-hardened, book-grade Editorial Academic HTML Note WebView.
 *
 * Security & stability invariants:
 * - JavaScript is strictly disabled (`javaScriptEnabled = false`); no JS interface is ever exposed.
 * - All remote `http://` / `https://` subresources (tracking pixels, remote `<img>`, `<link>`,
 *   fonts, CSS `@import` / `url(...)`) are blocked at both sanitization and Chromium network layers
 *   (`blockNetworkLoads = true`, `blockNetworkImage = true`, `shouldInterceptRequest`, and CSP
 *   `default-src 'none'`). Only non-SVG `data:image/<type>` inline images and the synthetic main-frame
 *   base URL are permitted.
 * - File, content URI, cookie, DOM storage, cache, and geolocation access are strictly disabled
 *   (`allowFileAccess = false`, `allowContentAccess = false`, `cacheMode = LOAD_NO_CACHE`).
 * - Multi-pass HTML sanitization strips `<script>`, `<style>`, `<iframe>`, `<object>`, `<embed>`,
 *   `<form>`, `<meta>`, `<link>`, `<base>`, `<svg>`, inline event handlers, unsafe protocols, and
 *   non-whitelisted inline CSS rules (preventing CSS clickjacking while keeping highlight colors).
 * - Only explicit user-gesture (`request.hasGesture()`) `http://` / `https://` / validated
 *   `mailto:` link taps open externally; synthetic host `zoterood.local` and non-gesture
 *   navigations are always blocked.
 * - Accessibility/typography: the system font scale is forwarded to `WebSettings.textZoom` (so
 *   200% text reflows instead of being clipped), and `<html lang>` is derived from the note's
 *   script mix with the system locale as the fallback instead of a hard-coded `zh-CN`.
 * - WebView initialization errors (e.g. Android System WebView updating/missing) gracefully degrade
 *   to a pure-Compose plain-text reader; `onRelease` cancels pending runnables and destroys WebView.
 */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun NoteWebView(
    htmlContent: String,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    isCompactPreview: Boolean = false,
    usePaperBackground: Boolean = false,
    darkThemeOverride: Boolean? = null,
    onCompactOverflowChanged: ((Boolean) -> Unit)? = null,
    /**
     * System font scale (the same value as `Configuration.fontScale`), applied through
     * [WebSettings.textZoom]. `null` reads [LocalDensity] at composition time so every host
     * (full-screen note reader, PDF split-notes pane) follows the system setting without having
     * to pass it explicitly. The document itself stays in CSS px; text zoom keeps the layout
     * width and reflows instead of clipping text at 200% font scale.
     */
    fontScale: Float? = null
) {
    val isDark = darkThemeOverride ?: isSystemInDarkTheme()
    val effectiveFontScale = fontScale ?: LocalDensity.current.fontScale
    val textZoomPercent = noteWebViewTextZoomPercent(effectiveFontScale)
    val latestOpenUrl = rememberUpdatedState(onOpenExternalUrl)
    val latestOverflowCallback = rememberUpdatedState(onCompactOverflowChanged)
    val strings = rememberAppStrings()
    val styledDocument = remember(htmlContent, isDark, isCompactPreview, usePaperBackground, strings) {
        buildEditorialNoteHtml(
            rawHtml = htmlContent,
            isDarkTheme = isDark,
            isCompactPreview = isCompactPreview,
            usePaperBackground = usePaperBackground,
            strings = strings
        )
    }

    var webViewInitFailed by remember { mutableStateOf(false) }
    // Retries are capped so a renderer that dies on every rebuild cannot loop. The generation
    // counter is part of the AndroidView key: it makes a rebuild happen even when the failure
    // state and the document are unchanged.
    var retryAttemptsUsed by remember { mutableIntStateOf(0) }
    var rebuildGeneration by remember { mutableIntStateOf(0) }

    // For inline compact previews inside LazyColumn, auto-size tightly to rendered content height
    // (capped at 420dp) so short notes have zero dead whitespace and never trap outer scrolling.
    // The last measured height of each rendered document is cached so re-expanding a previously
    // read note starts at its real height instead of flashing a 180dp placeholder and then jumping.
    // Text zoom is part of the key: the measured height is only valid for the zoom it was taken at,
    // so a system font-scale change must not reuse the 100% height for 200% text.
    val documentCacheKey = remember(styledDocument, textZoomPercent) {
        notePreviewHeightCacheKey(
            documentHash = styledDocument.hashCode(),
            documentLength = styledDocument.length,
            textZoomPercent = textZoomPercent
        )
    }
    val cachedPreviewHeightDp = remember(documentCacheKey) {
        NotePreviewHeightCache.get(documentCacheKey)
    }
    var previewHeightDp by remember {
        mutableStateOf((cachedPreviewHeightDp ?: DEFAULT_COMPACT_PREVIEW_HEIGHT_DP).dp)
    }
    LaunchedEffect(documentCacheKey, isCompactPreview) {
        if (isCompactPreview) {
            previewHeightDp = (cachedPreviewHeightDp ?: DEFAULT_COMPACT_PREVIEW_HEIGHT_DP).dp
        }
    }

    if (webViewInitFailed) {
        NotePlainTextFallbackView(
            rawHtml = htmlContent,
            isCompactPreview = isCompactPreview,
            usePaperBackground = usePaperBackground,
            retryPlan = noteWebViewRetryPlan(retryAttemptsUsed),
            onRetry = {
                retryAttemptsUsed += 1
                rebuildGeneration += 1
                webViewInitFailed = false
            },
            modifier = modifier
        )
        return
    }

    val effectiveModifier = if (isCompactPreview) {
        modifier.height(previewHeightDp)
    } else {
        modifier
    }

    key(rebuildGeneration) {
        AndroidView(
            modifier = effectiveModifier,
            factory = { context ->
                try {
                    // Hard guarantee: remote WebView debugging is off before the very first WebView
                    // exists (debug builds default it to enabled). Idempotent; a no-op once warmed up.
                    (context.applicationContext as? ZoteroOdApplication)?.ensureWebViewHardening()
                    runCatching { CookieManager.getInstance().setAcceptCookie(false) }

                    val holder = NoteWebViewHolder()
                    val webView = if (isCompactPreview) PreviewOnlyWebView(context) else WebView(context)
                    webView.apply {
                        tag = holder
                        if (isCompactPreview) {
                            // A compact preview must be a passive bitmap-like surface. Focus/click
                            // handling is what made the first fling die: the WebView could take focus
                            // or call requestDisallowInterceptTouchEvent before the outer LazyColumn
                            // ever saw the gesture.
                            isClickable = false
                            isLongClickable = false
                            isFocusable = false
                            isFocusableInTouchMode = false
                        }
                        setBackgroundColor(AndroidColor.TRANSPARENT)
                        overScrollMode = if (isCompactPreview) {
                            WebView.OVER_SCROLL_NEVER
                        } else {
                            WebView.OVER_SCROLL_IF_CONTENT_SCROLLS
                        }
                        // Compact previews are intentionally non-scrollable. Letting a 420dp WebView
                        // consume vertical gestures inside the detail LazyColumn produced a dead zone:
                        // a fast fling scrolled the tiny inner document to its edge and the outer list
                        // never moved (there are no further MOVE events for the hand-off logic to see).
                        // The card's "全屏" entry is the reading surface for long notes.
                        isVerticalScrollBarEnabled = !isCompactPreview
                        isHorizontalScrollBarEnabled = false

                        @Suppress("DEPRECATION")
                        settings.apply {
                            javaScriptEnabled = false
                            allowFileAccess = false
                            allowContentAccess = false
                            allowFileAccessFromFileURLs = false
                            allowUniversalAccessFromFileURLs = false
                            blockNetworkLoads = true
                            blockNetworkImage = true
                            domStorageEnabled = false
                            databaseEnabled = false
                            cacheMode = WebSettings.LOAD_NO_CACHE
                            setGeolocationEnabled(false)
                            saveFormData = false
                            setSupportMultipleWindows(false)
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            // Allow comfortable pinch-to-zoom in full-screen / split note reader.
                            setSupportZoom(!isCompactPreview)
                            builtInZoomControls = !isCompactPreview
                            displayZoomControls = false
                            loadWithOverviewMode = true
                            useWideViewPort = false
                            defaultTextEncodingName = "UTF-8"
                            // Chromium otherwise derives text zoom from Configuration.fontScale on its
                            // own. Setting it explicitly makes the contract visible to tests and keeps
                            // it correct on WebView builds that do not follow the system setting, but
                            // it also opts this WebView out of Chromium's automatic update — the update
                            // block below therefore re-applies the current scale on every change.
                            textZoom = textZoomPercent
                        }
                        holder.lastTextZoomPercent = textZoomPercent

                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val urlString = request?.url?.toString()
                                val isMainFrame = request?.isForMainFrame == true
                                return if (shouldAllowNoteSubresource(urlString, isMainFrame)) {
                                    null
                                } else {
                                    blockedWebResourceResponse()
                                }
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val url = request?.url?.toString().orEmpty()
                                // Require an explicit user gesture so <meta http-equiv="refresh"> or any
                                // automated redirect can never silently launch the external browser.
                                if (shouldOpenNoteLinkExternally(request?.hasGesture() == true, url)) {
                                    latestOpenUrl.value(url)
                                }
                                // Never navigate away inside the note WebView.
                                return true
                            }

                            @Deprecated("Deprecated in Java")
                            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                                return true
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (isCompactPreview && view != null && !holder.isReleased) {
                                    holder.pendingMeasureRunnable?.let { view.removeCallbacks(it) }
                                    val measureHeight = Runnable {
                                        if (holder.isReleased) return@Runnable
                                        val contentH = runCatching { view.contentHeight }.getOrDefault(0)
                                        if (contentH > 0) {
                                            val overflow = compactPreviewOverflows(contentH)
                                            if (holder.lastOverflow != overflow) {
                                                holder.lastOverflow = overflow
                                                latestOverflowCallback.value?.invoke(overflow)
                                            }
                                            val measuredDp = (contentH + 8).coerceIn(
                                                MIN_COMPACT_PREVIEW_HEIGHT_DP,
                                                MAX_COMPACT_PREVIEW_HEIGHT_DP
                                            )
                                            previewHeightDp = measuredDp.dp
                                            NotePreviewHeightCache.put(holder.documentCacheKey, measuredDp)
                                        }
                                    }
                                    holder.pendingMeasureRunnable = measureHeight
                                    measureHeight.run()
                                    view.postDelayed(measureHeight, 80L)
                                }
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?
                            ): Boolean {
                                // The renderer crashed or was killed for memory. Returning false (or not
                                // overriding this callback) makes Android kill the whole app process;
                                // degrade to the plain-text reader instead. onRelease destroys the dead
                                // WebView once recomposition swaps in the fallback view.
                                SafeCrashRecorder.recordNonFatal(
                                    "note_webview_render_gone",
                                    IllegalStateException(
                                        "note renderer gone (crashed=${detail?.didCrash() == true})"
                                    )
                                )
                                holder.isReleased = true
                                holder.pendingMeasureRunnable?.let { runnable ->
                                    view?.removeCallbacks(runnable)
                                }
                                holder.pendingMeasureRunnable = null
                                webViewInitFailed = true
                                return true
                            }
                        }
                    }
                } catch (t: Throwable) {
                    SafeCrashRecorder.recordNonFatal("note_webview_init", t)
                    webViewInitFailed = true
                    View(context)
                }
            },
            update = { view ->
                val webView = view as? WebView ?: return@AndroidView
                val holder = webView.tag as? NoteWebViewHolder ?: return@AndroidView
                if (holder.isReleased) return@AndroidView

                if (holder.lastTextZoomPercent != textZoomPercent) {
                    holder.lastTextZoomPercent = textZoomPercent
                    runCatching { webView.settings.textZoom = textZoomPercent }
                    if (isCompactPreview) {
                        // A compact preview's measured height is the real content height at the old
                        // zoom. Force one document reload so onPageFinished re-measures at the new
                        // scale instead of clamping the 200% text into the 100% height.
                        holder.lastDocumentHash = 0
                        holder.lastDocumentLength = -1
                    }
                }

                val nextHash = styledDocument.hashCode()
                val nextLength = styledDocument.length
                if (holder.lastDocumentHash != nextHash || holder.lastDocumentLength != nextLength) {
                    holder.lastDocumentHash = nextHash
                    holder.lastDocumentLength = nextLength
                    holder.documentCacheKey = documentCacheKey
                    // The next onPageFinished measurement belongs to a new document; let the overflow
                    // callback fire again even when the boolean happens to match the previous note.
                    holder.lastOverflow = null
                    runCatching {
                        webView.loadDataWithBaseURL(
                            NOTE_BASE_URL,
                            styledDocument,
                            "text/html",
                            "UTF-8",
                            null
                        )
                    }.onFailure { t ->
                        SafeCrashRecorder.recordNonFatal("note_webview_load", t)
                        webViewInitFailed = true
                    }
                }
            },
            onRelease = { view ->
                val webView = view as? WebView ?: return@AndroidView
                val holder = webView.tag as? NoteWebViewHolder
                if (holder != null) {
                    holder.isReleased = true
                    holder.pendingMeasureRunnable?.let { webView.removeCallbacks(it) }
                    holder.pendingMeasureRunnable = null
                }
                runCatching {
                    webView.setOnTouchListener(null)
                    webView.webViewClient = WebViewClient()
                    webView.stopLoading()
                    webView.loadUrl("about:blank")
                    webView.clearHistory()
                    webView.clearCache(false)
                    webView.removeAllViews()
                    webView.destroy()
                }
            }
        )
    }
}

private class NoteWebViewHolder(
    var lastDocumentHash: Int = 0,
    var lastDocumentLength: Int = -1,
    var lastTextZoomPercent: Int = -1,
    var documentCacheKey: Long = 0L,
    var pendingMeasureRunnable: Runnable? = null,
    var lastOverflow: Boolean? = null,
    @Volatile var isReleased: Boolean = false
)

/**
 * Compact-preview-only WebView that never consumes touch.
 *
 * The note preview lives inside the detail page's LazyColumn. A real WebView consumes vertical
 * drags and flings even when its content is only a few hundred dp tall; a fast fling reaches the
 * inner document edge after the finger is already up, so the outer list can never take over and
 * the page looks frozen. Returning false from touch handling keeps the rendered preview intact
 * while every vertical gesture scrolls the detail page. The card's "全屏" entry opens the
 * interactive reader where links, selection and scrolling work normally.
 */
@SuppressLint("ClickableViewAccessibility")
private class PreviewOnlyWebView(context: Context) : WebView(context) {
    /**
     * Return false before WebView's own dispatch/intercept pipeline runs. Overriding only
     * onTouchEvent was insufficient: WebView.dispatchTouchEvent can still intercept, focus or
     * call requestDisallowInterceptTouchEvent on the first DOWN, which makes the first fast fling
     * disappear while a later drag works.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean = false

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = false

    override fun onTouchEvent(event: MotionEvent): Boolean = false

    override fun onGenericMotionEvent(event: MotionEvent): Boolean = false

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // Never ask the detail LazyColumn to stop intercepting; it owns vertical scrolling.
        super.requestDisallowInterceptTouchEvent(false)
    }
}

/**
 * Cache key for one measured compact-preview height.
 *
 * The key includes the document identity and the WebView text zoom. Without the zoom component a
 * 420dp measurement taken at 100% would be reused after the system font scale changes to 200%,
 * pinning 200% text into a height that only fits half of it (the preview would look truncated
 * until the next document load re-measures it).
 */
internal fun notePreviewHeightCacheKey(
    documentHash: Int,
    documentLength: Int,
    textZoomPercent: Int
): Long {
    val documentKey = (documentHash.toLong() shl 32) xor documentLength.toLong()
    return (documentKey * 1_000_003L) xor textZoomPercent.toLong()
}

/**
 * Remembers the last measured compact-preview height per rendered document so a previously
 * expanded note re-opens at its real height. Bounded and main-thread confined (all access comes
 * from the WebView's composition / callback thread).
 */
private object NotePreviewHeightCache {
    private val heights = LruCache<Long, Int>(64)

    fun get(key: Long): Int? = heights.get(key)

    fun put(key: Long, value: Int) {
        if (key != 0L) heights.put(key, value)
    }
}

private const val DEFAULT_COMPACT_PREVIEW_HEIGHT_DP = 180
private const val MIN_COMPACT_PREVIEW_HEIGHT_DP = 64
private const val MAX_COMPACT_PREVIEW_HEIGHT_DP = 420

/**
 * True when the rendered note is taller than the inline preview cap, i.e. the card must show the
 * "内容较长 · 点此全屏阅读" affordance because the preview clips the remaining content by design.
 */
internal fun compactPreviewOverflows(contentHeight: Int): Boolean =
    contentHeight > 0 && contentHeight + 8 > MAX_COMPACT_PREVIEW_HEIGHT_DP

/** Two rebuilds are enough for a transient WebView failure; more would just loop the crash. */
internal const val MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS = 2

/**
 * Whether the plain-text fallback still offers a retry, and which 1-based attempt a tap spends.
 * Once [MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS] rebuilds failed, the button is gone.
 */
internal data class NoteWebViewRetryPlan(
    val canRetry: Boolean,
    val attemptNumber: Int
)

internal fun noteWebViewRetryPlan(attemptsUsed: Int): NoteWebViewRetryPlan {
    val used = attemptsUsed.coerceAtLeast(0)
    return if (used < MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS) {
        NoteWebViewRetryPlan(canRetry = true, attemptNumber = used + 1)
    } else {
        NoteWebViewRetryPlan(
            canRetry = false,
            attemptNumber = MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS
        )
    }
}

@Composable
private fun NotePlainTextFallbackView(
    rawHtml: String,
    isCompactPreview: Boolean,
    usePaperBackground: Boolean,
    retryPlan: NoteWebViewRetryPlan,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val emptyNoteText = stringResource(R.string.reader_note_web_view_empty_note)
    val strings = rememberAppStrings()
    val plainText = remember(rawHtml, emptyNoteText, strings) {
        htmlToSafePlainTextFallback(rawHtml, strings).ifBlank { emptyNoteText }
    }
    val containerBg = if (usePaperBackground) extended.notePaperSurface else colors.surface
    val scrollState = rememberScrollState()

    Column(
        modifier = modifier
            .background(containerBg)
            .let { base ->
                if (isCompactPreview) {
                    // Same rule as the WebView preview: never nest a scrollable inside the detail
                    // LazyColumn. A short fallback card must let the outer list own the gesture.
                    base.height(220.dp)
                } else {
                    base.verticalScroll(scrollState)
                }
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.surfaceVariant.copy(alpha = 0.65f),
            border = BorderStroke(1.dp, extended.hairlineDivider),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = stringResource(R.string.reader_note_web_view_plain_text_fallback_notice),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
            }
        }
        if (retryPlan.canRetry) {
            // Retrying rebuilds the WebView with its rich layout. The 48dp minimum keeps the
            // action reachable at 200% font scale, where Material's default 40dp button is short.
            OutlinedButton(
                onClick = onRetry,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.reader_note_web_view_retry_rich_text),
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
        SelectionContainer {
            Text(
                text = plainText,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface
            )
        }
    }
}

private const val NOTE_BASE_URL = "https://zoterood.local/"
private const val NOTE_SYNTHETIC_HOST = "zoterood.local"
private const val MAX_NOTE_HTML_SANITIZE_CHARS = 1_048_576
private const val MAX_FALLBACK_PLAIN_CHARS = 200_000
private const val MAX_SANITIZE_PASSES = 6

/**
 * Bounds for [noteWebViewTextZoomPercent]. Android's accessibility font scale tops out at 2.0
 * (200%) on current releases, but some ROMs allow up to 3.0; anything outside this range is a
 * broken Configuration value, not a user preference, and is clamped to a readable page.
 */
internal const val MIN_NOTE_TEXT_ZOOM_PERCENT = 50
internal const val MAX_NOTE_TEXT_ZOOM_PERCENT = 300
internal const val DEFAULT_NOTE_TEXT_ZOOM_PERCENT = 100

/**
 * Clamps a system font scale into the range the note reader can render without destroying the
 * reading measure. `NaN`, zero and negative values (broken Density overrides in tests or custom
 * previews) fall back to 100%.
 */
internal fun normalizeNoteFontScale(raw: Float): Float {
    if (!raw.isFinite() || raw <= 0f) return DEFAULT_NOTE_TEXT_ZOOM_PERCENT / 100f
    return raw.coerceIn(
        MIN_NOTE_TEXT_ZOOM_PERCENT / 100f,
        MAX_NOTE_TEXT_ZOOM_PERCENT / 100f
    )
}

/**
 * Percent value for [WebSettings.setTextZoom].
 *
 * A 200% system font scale becomes `200`, i.e. exactly double text, while the CSS layout width
 * stays device-width so prose reflows instead of being clipped horizontally. Pure Kotlin: the JVM
 * unit tests assert the 1.0 / 2.0 / clamp mapping without instantiating a WebView.
 */
internal fun noteWebViewTextZoomPercent(fontScale: Float): Int =
    (normalizeNoteFontScale(fontScale) * 100f).roundToInt()

/** Fallback only when the system locale is unusable (`und`/`zxx`/blank). */
internal const val DEFAULT_NOTE_DOCUMENT_LANGUAGE = "zh-CN"

/** Only the first chunk of a note is needed to classify its script mix. */
internal const val MAX_NOTE_LANGUAGE_SAMPLE_CHARS = 40_000

private val NOTE_LANGUAGE_TAG_REGEX = Regex("^[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8})*$")

/**
 * Resolves the `<html lang>` of a rendered note.
 *
 * The note body is the primary signal — a Zotero library routinely mixes Chinese annotations with
 * English source titles — and the system locale is only the fallback for empty or script-neutral
 * content (numbers, formulas, symbols). Han-dominant text uses the system's Chinese variant
 * (`zh-Hant` on TW/HK/MO, `zh-CN` otherwise); kana marks Japanese, Hangul marks Korean, and
 * Latin-dominant text is labelled `en`. The result is always a validated BCP-47 tag and is never
 * interpolated unchecked into the document.
 */
internal fun resolveNoteDocumentLanguage(
    contentHtml: String?,
    systemLocale: Locale = Locale.getDefault()
): String {
    val counts = countNoteScripts(noteLanguageSample(contentHtml.orEmpty()))
    if (counts.totalLetters == 0) return systemNoteLanguageTag(systemLocale)

    // Kana is the unambiguous Japanese marker; Japanese prose also contains Han characters, so
    // this branch must run before the Han check.
    if (counts.kana >= 2 && counts.kana * 4 >= counts.han) return "ja"
    if (counts.hangul >= 2 && counts.hangul * 3 >= counts.totalLetters / 2) return "ko"
    if (counts.han >= 2 && counts.han * 2 >= counts.latin) {
        return chineseNoteLanguageTag(systemLocale)
    }
    if (counts.latin >= 2) return "en"
    return systemNoteLanguageTag(systemLocale)
}

/** Validates an explicitly supplied language tag (or a system tag) before it enters the HTML. */
internal fun normalizeNoteLanguageTag(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    return trimmed.takeIf { NOTE_LANGUAGE_TAG_REGEX.matches(it) }
}

private fun noteLanguageSample(html: String): String {
    if (html.isEmpty()) return ""
    val sample = if (html.length > MAX_NOTE_LANGUAGE_SAMPLE_CHARS) {
        html.take(MAX_NOTE_LANGUAGE_SAMPLE_CHARS)
    } else {
        html
    }
    // Tags and attributes are ASCII and would otherwise count as Latin letters in a note that is
    // entirely Chinese. Decode entities so `&#20013;` still counts as Han.
    return decodeMinimalEntities(sample.replace(HTML_TAG_STRIP_REGEX, " "))
}

private class NoteScriptCounts(
    var han: Int = 0,
    var kana: Int = 0,
    var hangul: Int = 0,
    var latin: Int = 0,
    var otherLetters: Int = 0
) {
    val totalLetters: Int get() = han + kana + hangul + latin + otherLetters
}

private fun countNoteScripts(text: String): NoteScriptCounts {
    val counts = NoteScriptCounts()
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        index += Character.charCount(codePoint)
        if (!Character.isLetter(codePoint)) continue
        when (Character.UnicodeScript.of(codePoint)) {
            Character.UnicodeScript.HAN -> counts.han++
            Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA -> counts.kana++
            Character.UnicodeScript.HANGUL -> counts.hangul++
            Character.UnicodeScript.LATIN -> counts.latin++
            else -> counts.otherLetters++
        }
    }
    return counts
}

private fun chineseNoteLanguageTag(systemLocale: Locale): String {
    if (systemLocale.language.equals("zh", ignoreCase = true)) {
        val region = systemLocale.country.uppercase(Locale.US)
        if (region == "TW" || region == "HK" || region == "MO") return "zh-Hant"
        return "zh-CN"
    }
    return DEFAULT_NOTE_DOCUMENT_LANGUAGE
}

private fun systemNoteLanguageTag(systemLocale: Locale): String {
    val language = systemLocale.language.lowercase(Locale.US)
    if (language.isBlank() || language == "und" || language == "zxx") {
        return DEFAULT_NOTE_DOCUMENT_LANGUAGE
    }
    val tag = runCatching { systemLocale.toLanguageTag() }.getOrDefault(language)
    val normalized = normalizeNoteLanguageTag(tag) ?: normalizeNoteLanguageTag(language)
    return normalized ?: DEFAULT_NOTE_DOCUMENT_LANGUAGE
}

/**
 * Font stacks that actually resolve on Android: Chromium ignores unregistered named families and
 * falls through to the generic family, so `sans-serif` / `serif` / `monospace` are the anchors.
 * Roboto, Droid Sans Fallback, Georgia (aliased to serif by AOSP) and Courier New are real Android
 * families; the CJK names stay as hints for ROMs that register them. Chinese headings remain serif
 * on AOSP because `serif` has a `zh-Hans` NotoSerifCJK fallback.
 */
internal const val NOTE_SANS_FONT_STACK =
    "Roboto, \"Noto Sans CJK SC\", \"Source Han Sans CN\", \"Droid Sans Fallback\", \"Helvetica Neue\", Arial, sans-serif"
internal const val NOTE_SERIF_FONT_STACK =
    "Georgia, \"Noto Serif\", \"Noto Serif CJK SC\", \"Source Han Serif SC\", \"Times New Roman\", serif"
internal const val NOTE_MONO_FONT_STACK =
    "\"Roboto Mono\", \"JetBrains Mono\", \"Droid Sans Mono\", \"Courier New\", monospace"
internal const val NOTE_MATH_FONT_STACK =
    "\"STIX Two Math\", \"Latin Modern Math\", \"Cambria Math\", \"Noto Sans Math\", $NOTE_SERIF_FONT_STACK"

/**
 * Network-layer allowlist for [NoteWebView]'s `shouldInterceptRequest`.
 * Blocks every remote `http://` / `https://` subresource (tracking pixels, external images,
 * stylesheets, fonts) as well as `file://`, `content://`, `javascript:`, and non-image `data:`.
 */
internal fun shouldAllowNoteSubresource(urlString: String?, isForMainFrame: Boolean): Boolean {
    if (urlString.isNullOrBlank()) return false
    val trimmed = urlString.trim()
    // The main frame is the app-generated HTML itself, loaded via loadDataWithBaseURL. On some
    // Chromium/WebView builds the main-frame request surfaces as the internal `data:` URL rather
    // than the synthetic base URL, so an exact-match check here was returning 403 and rendering
    // `net::ERR_HTTP_RESPONSE_CODE_FAILURE` instead of the note.
    if (isForMainFrame) return true
    if (trimmed.startsWith("data:image/", ignoreCase = true) &&
        !trimmed.startsWith("data:image/svg", ignoreCase = true)
    ) {
        return true
    }
    return false
}

/**
 * The gate for a link tapped inside a note: a real user gesture must have caused the navigation
 * (an automated `<meta refresh>` cannot), and the URL must pass [isSafeNoteExternalNavigationUrl].
 * Kept pure so both halves are testable on the JVM; the WebView callback itself needs a device.
 */
internal fun shouldOpenNoteLinkExternally(hasGesture: Boolean, rawUrl: String?): Boolean =
    hasGesture && isSafeNoteExternalNavigationUrl(rawUrl)

/**
 * Validates that a user-tapped link inside a note is a real external `http://` / `https://` URL
 * or a safe `mailto:` link (never the synthetic `zoterood.local` host, never embedded credentials,
 * never control characters). Any other scheme is still rejected, so the click gate and the
 * opener's validation agree.
 */
internal fun isSafeNoteExternalNavigationUrl(rawUrl: String?): Boolean {
    val url = rawUrl?.trim().orEmpty()
    if (url.isEmpty() || url.length > 4096) return false
    if (url.any { it.code < 0x20 || it.code == 0x7F }) return false
    val lower = url.lowercase(Locale.US)
    if (lower.startsWith("mailto:")) {
        return ExternalPdfOpener.normalizeSafeMailtoUrl(url) != null
    }
    val rest = when {
        lower.startsWith("https://") -> url.substring(8)
        lower.startsWith("http://") -> url.substring(7)
        else -> return false
    }
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || authority.contains('@')) return false
    val host = authority.substringBefore(':').lowercase(Locale.US)
    if (host.isEmpty() || host == NOTE_SYNTHETIC_HOST) return false
    return true
}

private fun blockedWebResourceResponse(): WebResourceResponse {
    return WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Blocked",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0))
    )
}

/**
 * Resolves safe HTML content for a Zotero note, falling back cleanly to escaped plain text
 * whenever HTML is empty, whitespace-only, or malformed.
 */
internal fun resolveSafeNoteHtml(htmlContent: String?, plainText: String?): String {
    val rawHtml = htmlContent.orEmpty()
    if (rawHtml.isNotBlank()) return rawHtml
    val rawPlain = plainText.orEmpty()
    if (rawPlain.isBlank()) return ""
    return "<p>${escapeHtml(rawPlain.take(MAX_FALLBACK_PLAIN_CHARS))}</p>"
}

/**
 * Full-screen distraction-free Editorial Academic note reader used from both
 * the Detail Pane and the "All Notes" library view.
 */
@Composable
fun FullScreenNoteReader(
    note: NoteEntity,
    parentItemTitle: String?,
    onClose: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    // Read once here so the full-screen reader has an explicit, testable hand-off to the WebView
    // (the PDF split-notes pane relies on NoteWebView's LocalDensity default for the same value).
    val fontScale = LocalDensity.current.fontScale
    val strings = rememberAppStrings()
    val defaultTitle = stringResource(R.string.reader_note_web_view_default_title)
    val displayTitle = remember(note.key, note.title, note.dateModified, defaultTitle) {
        note.title.trim().ifBlank {
            note.plainText.take(240).lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(60)
                ?: defaultTitle
        }
    }
    val modifiedDate = remember(note.dateModified, strings) {
        UiCopy.dateLabel(note.dateModified, strings = strings)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(extended.notePaperSurface)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.reader_note_web_view_back),
                    tint = colors.onSurface
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                    // Two lines: at 200% system font scale a one-line title ellipsizes most
                    // Zotero note titles into an unreadable fragment. The reader has its own
                    // scrolling body, so the header may grow instead of clipping the title.
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!parentItemTitle.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = parentItemTitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (modifiedDate.isNotEmpty()) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.reader_note_web_view_updated_at, modifiedDate),
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(end = 12.dp)
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

        NoteWebView(
            htmlContent = resolveSafeNoteHtml(note.htmlContent, note.plainText),
            onOpenExternalUrl = onOpenExternalUrl,
            isCompactPreview = false,
            usePaperBackground = true,
            fontScale = fontScale,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        )
    }
}

private val HTML_COMMENT_REGEX = Regex("""<!--[\s\S]*?-->""")
private val DANGEROUS_BLOCK_REGEX = Regex(
    """<(script|style|iframe|object|embed|applet|frame|frameset|noscript|template|svg|math|title|head|canvas|video|audio|dialog|textarea|select|option|optgroup|button)\b[^>]*>[\s\S]*?</\1\s*>""",
    RegexOption.IGNORE_CASE
)
private val DANGEROUS_TAG_REGEX = Regex(
    """</?(script|style|iframe|object|embed|applet|frame|frameset|form|input|button|textarea|select|option|optgroup|meta|link|base|noscript|template|svg|math|title|head|canvas|video|audio|source|track|dialog|map|area|param)\b[^>]*>""",
    RegexOption.IGNORE_CASE
)
private val UNCLOSED_DANGEROUS_TAG_REGEX = Regex(
    """<(script|style|iframe|object|embed|form|meta|link|base|svg)\b[^<>]*$""",
    RegexOption.IGNORE_CASE
)
private val CSS_IMPORT_REGEX = Regex("""@import\b[^;]*;?""", RegexOption.IGNORE_CASE)
private val CSS_REMOTE_URL_REGEX = Regex("""url\(\s*['"]?\s*(?:https?:|//|file:|content:|javascript:)[^)]*\)""", RegexOption.IGNORE_CASE)
private val INLINE_EVENT_REGEX = Regex("""(?<=[\s/])on[a-z0-9_-]+\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""", RegexOption.IGNORE_CASE)
private val DANGEROUS_ATTR_REGEX = Regex(
    """(?<=[\s/])(?:srcdoc|formaction|xlink:href|action|background|poster|ping|dynsrc|lowsrc|srcset)\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""",
    RegexOption.IGNORE_CASE
)
private val HREF_ATTR_REGEX = Regex(
    """(?<=[\s/])href\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
    RegexOption.IGNORE_CASE
)
private val SRC_ATTR_REGEX = Regex(
    """(?<=[\s/])src\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
    RegexOption.IGNORE_CASE
)
private val STYLE_ATTR_REGEX = Regex(
    """(?<=[\s/])style\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
    RegexOption.IGNORE_CASE
)
private val SAFE_CSS_VALUE_REGEX = Regex("""^[A-Za-z0-9#%.,()\s-]+$""")
private val UNSAFE_CSS_TOKEN_REGEX = Regex("""(?:url|expression|import|behavior|javascript|vbscript)""", RegexOption.IGNORE_CASE)
private val ALLOWED_INLINE_STYLE_PROPERTIES = setOf(
    "color",
    "background-color",
    "font-weight",
    "font-style",
    "text-decoration",
    "text-decoration-line",
    "text-align",
    "font-size",
    "vertical-align",
    // Table / block fidelity: these are inert layout declarations (no positioning, no external
    // resources). Zotero table cells frequently carry border/padding/white-space inline styles.
    "border",
    "border-collapse",
    "border-color",
    "border-style",
    "border-width",
    "padding",
    "padding-left",
    "padding-right",
    "padding-top",
    "padding-bottom",
    "margin",
    "margin-left",
    "margin-right",
    "margin-top",
    "margin-bottom",
    "white-space",
    "word-break",
    "line-height",
    "text-indent"
)
private const val MAX_INLINE_STYLE_VALUE_CHARS = 80

// A real tag segment; quoted attribute values may themselves contain `>`. Text such as
// "a < b and action = c > d" is deliberately left alone (see isRealHtmlTag).
private val HTML_TAG_SEGMENT_REGEX = Regex("""<(?:[^>"']|"[^"]*"|'[^']*')*>""")
private val RGB_COLOR_REGEX = Regex(
    """rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*(?:0|1|0?\.\d+)\s*)?\)""",
    RegexOption.IGNORE_CASE
)
private val HEX_COLOR_REGEX = Regex("""#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})""")

private const val DARK_THEME_MIN_READABLE_TEXT_LUMINANCE = 0.32
private const val DARK_THEME_LIGHT_BACKGROUND_LUMINANCE = 0.55
private const val DARK_THEME_NEUTRAL_BACKGROUND_LUMINANCE = 0.78
private const val DARK_THEME_MAX_NEUTRAL_CHROMA = 0.08
private const val DARK_THEME_DARK_BACKGROUND_LUMINANCE = 0.22
private const val DARK_THEME_FORCED_TEXT_COLOR = "#181A1F"
private const val DARK_THEME_FORCED_LIGHT_TEXT_COLOR = "#F5F7FA"

private val HTML_TAG_STRIP_REGEX = Regex("""<[^>]+>""")
private val NUMERIC_CHAR_ENTITY_REGEX = Regex("""&#(?:x([0-9a-fA-F]+)|(\d+));?""")

/**
 * Filters an inline `style="..."` value against a strict property & syntax allowlist so Zotero
 * highlights (`color`, `background-color`, `font-weight`, table borders/padding, etc.) remain
 * intact while CSS tracking (`url(...)`), `expression(...)`, and clickjacking (`position:fixed`,
 * `z-index`, `opacity`) are stripped.
 *
 * When [darkTheme] is true, near-black author text is dropped (it would be invisible on the dark
 * note surface) and light backgrounds keep their tint but force dark text, so Zotero highlight
 * colors survive instead of turning into blank-looking prose.
 */
internal fun filterSafeInlineStyle(rawStyle: String, darkTheme: Boolean = false): String {
    if (rawStyle.isBlank()) return ""
    val decoded = decodeMinimalEntities(rawStyle)
        .replace("\u0000", "")
        .replace(CSS_IMPORT_REGEX, "")
        .replace(CSS_REMOTE_URL_REGEX, "none")
    val kept = LinkedHashMap<String, String>()
    for (declaration in decoded.split(';')) {
        val colonIdx = declaration.indexOf(':')
        if (colonIdx <= 0) continue
        val prop = declaration.substring(0, colonIdx).trim().lowercase(Locale.US)
        if (prop !in ALLOWED_INLINE_STYLE_PROPERTIES) continue
        val value = declaration.substring(colonIdx + 1).trim()
        if (value.isEmpty() || value.length > MAX_INLINE_STYLE_VALUE_CHARS) continue
        if (!SAFE_CSS_VALUE_REGEX.matches(value)) continue
        if (UNSAFE_CSS_TOKEN_REGEX.containsMatchIn(value)) continue
        kept[prop] = value
    }
    if (darkTheme) applyDarkThemeContrast(kept)
    if (kept.isEmpty()) return ""
    return kept.entries.joinToString(";") { "${it.key}:${it.value}" }
}

private data class CssRgb(val red: Int, val green: Int, val blue: Int) {
    /** Perceived luminance in 0..1 (sRGB-weighted, sufficient for contrast decisions). */
    val luminance: Double
        get() = (0.299 * red + 0.587 * green + 0.114 * blue) / 255.0

    /** Max-minus-min channel spread; near 0 for white/grey/black. */
    val chroma: Double
        get() = (maxOf(red, green, blue) - minOf(red, green, blue)) / 255.0
}

private fun parseCssColor(raw: String): CssRgb? {
    val value = raw.trim()
    RGB_COLOR_REGEX.matchEntire(value)?.let { match ->
        val red = match.groupValues[1].toIntOrNull() ?: return null
        val green = match.groupValues[2].toIntOrNull() ?: return null
        val blue = match.groupValues[3].toIntOrNull() ?: return null
        return if (red in 0..255 && green in 0..255 && blue in 0..255) {
            CssRgb(red, green, blue)
        } else {
            null
        }
    }
    HEX_COLOR_REGEX.matchEntire(value)?.let { match ->
        val hex = match.groupValues[1]
        return when (hex.length) {
            3 -> CssRgb(
                red = hex[0].digitToInt(16) * 17,
                green = hex[1].digitToInt(16) * 17,
                blue = hex[2].digitToInt(16) * 17
            )
            6 -> CssRgb(
                red = hex.substring(0, 2).toIntOrNull(16) ?: return null,
                green = hex.substring(2, 4).toIntOrNull(16) ?: return null,
                blue = hex.substring(4, 6).toIntOrNull(16) ?: return null
            )
            else -> null
        }
    }
    return when (value.lowercase(Locale.US)) {
        "white" -> CssRgb(255, 255, 255)
        "black" -> CssRgb(0, 0, 0)
        "yellow" -> CssRgb(255, 212, 0)
        else -> null
    }
}

/**
 * Repairs author colors that only make sense on a white page:
 * - pale/neutral backgrounds (white, light grey) are dropped so the dark surface shows through;
 * - colored pale highlights (Zotero yellow/pink/green) are kept with forced dark text;
 * - near-black text without a light background is dropped so the theme text color applies;
 * - near-black text on a near-black background is flipped to light text.
 */
private fun applyDarkThemeContrast(declarations: MutableMap<String, String>) {
    val background = declarations["background-color"]?.let(::parseCssColor)
    val foreground = declarations["color"]?.let(::parseCssColor)
    when {
        background != null && background.luminance >= DARK_THEME_LIGHT_BACKGROUND_LUMINANCE -> {
            val isNeutralLight = background.chroma <= DARK_THEME_MAX_NEUTRAL_CHROMA &&
                background.luminance >= DARK_THEME_NEUTRAL_BACKGROUND_LUMINANCE
            if (isNeutralLight) {
                declarations.remove("background-color")
                if (foreground != null &&
                    foreground.luminance < DARK_THEME_MIN_READABLE_TEXT_LUMINANCE
                ) {
                    declarations.remove("color")
                }
            } else {
                declarations["color"] = DARK_THEME_FORCED_TEXT_COLOR
            }
        }
        background != null &&
            background.luminance <= DARK_THEME_DARK_BACKGROUND_LUMINANCE &&
            foreground != null &&
            foreground.luminance < DARK_THEME_MIN_READABLE_TEXT_LUMINANCE -> {
            declarations["color"] = DARK_THEME_FORCED_LIGHT_TEXT_COLOR
        }
        foreground != null && foreground.luminance < DARK_THEME_MIN_READABLE_TEXT_LUMINANCE -> {
            declarations.remove("color")
        }
    }
}

/**
 * Multi-pass convergent HTML sanitizer for Zotero academic notes.
 * Converges up to [MAX_SANITIZE_PASSES] iterations so nested obfuscations such as
 * `<scr<script></script>ipt>` or `<me<script></script>ta http-equiv="refresh">` cannot reassemble.
 *
 * Attribute-level filtering runs only inside real tag segments; text nodes are never rewritten, so
 * prose such as `action = verify` or `background = none` is not mistaken for markup. When
 * [darkTheme] is true, inline colors are additionally contrast-checked for the dark note surface.
 */
internal fun sanitizeNoteHtml(
    rawHtml: String,
    darkTheme: Boolean = false,
    strings: AppStrings
): String {
    if (rawHtml.isEmpty()) return ""
    if (rawHtml.length > MAX_NOTE_HTML_SANITIZE_CHARS) {
        val snippet = rawHtml.take(MAX_FALLBACK_PLAIN_CHARS)
        return strings.format(
            R.string.reader_note_web_view_oversized_plain_text_html,
            escapeHtml(snippet)
        )
    }

    var current = rawHtml.replace("\u0000", "")
    repeat(MAX_SANITIZE_PASSES) {
        val next = current
            .replace(HTML_COMMENT_REGEX, "")
            .replace(DANGEROUS_BLOCK_REGEX, "")
            .replace(DANGEROUS_TAG_REGEX, "")
            .replace(UNCLOSED_DANGEROUS_TAG_REGEX, "")
            .let { sanitizeTagAttributes(it, darkTheme) }

        if (next == current) return current
        current = next
    }
    return current
}

/**
 * Applies attribute, URL and inline-CSS filtering to tag segments only. Text between tags is
 * copied verbatim (Zotero notes routinely contain formulas, code and prose that resemble markup).
 */
internal fun sanitizeTagAttributes(html: String, darkTheme: Boolean): String {
    if (html.indexOf('<') < 0) return html
    val output = StringBuilder(html.length)
    var cursor = 0
    for (match in HTML_TAG_SEGMENT_REGEX.findAll(html)) {
        if (match.range.first > cursor) {
            output.append(html, cursor, match.range.first)
        }
        val segment = match.value
        output.append(if (isRealHtmlTag(segment)) sanitizeTagSegment(segment, darkTheme) else segment)
        cursor = match.range.last + 1
    }
    if (cursor < html.length) {
        output.append(html, cursor, html.length)
    }
    return output.toString()
}

private fun isRealHtmlTag(segment: String): Boolean {
    if (segment.length < 3 || segment[0] != '<') return false
    var index = 1
    if (segment[index] == '/') index++
    if (index >= segment.length) return false
    val first = segment[index]
    return (first in 'a'..'z') || (first in 'A'..'Z')
}

private fun sanitizeTagSegment(tag: String, darkTheme: Boolean): String {
    return tag
        .replace(INLINE_EVENT_REGEX, "")
        .replace(DANGEROUS_ATTR_REGEX, "")
        .replace(HREF_ATTR_REGEX) { match ->
            val rawHref = match.groupValues[1].ifEmpty {
                match.groupValues[2].ifEmpty { match.groupValues[3] }
            }
            val safeHref = normalizedAllowedNoteHref(rawHref)
            if (safeHref != null) {
                "href=\"${escapeAttrValue(safeHref)}\""
            } else {
                ""
            }
        }
        .replace(SRC_ATTR_REGEX) { match ->
            val rawSrc = match.groupValues[1].ifEmpty {
                match.groupValues[2].ifEmpty { match.groupValues[3] }
            }
            if (isAllowedInlineImageSrc(rawSrc)) {
                "src=\"${escapeAttrValue(rawSrc.trim())}\""
            } else {
                ""
            }
        }
        .replace(STYLE_ATTR_REGEX) { match ->
            val rawStyle = match.groupValues[1].ifEmpty {
                match.groupValues[2].ifEmpty { match.groupValues[3] }
            }
            val filtered = filterSafeInlineStyle(rawStyle, darkTheme)
            if (filtered.isNotEmpty()) "style=\"$filtered\"" else ""
        }
}

/**
 * Returns the href to store for [rawHref], or null when the click gate would reject it.
 *
 * The stored value is the normalized one, not the raw attribute: whitespace is removed before
 * validation, and writing the raw value would leave a link that passed here but that
 * [isSafeNoteExternalNavigationUrl] rejects when tapped. A `mailto:` is returned as the opener's
 * normalized form, so what the note displays is exactly what the mail intent receives.
 */
private fun normalizedAllowedNoteHref(rawHref: String): String? {
    val normalized = decodeMinimalEntities(rawHref)
        .filterNot { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
    if (normalized.isEmpty() || normalized.length > 4096) return null
    val lower = normalized.lowercase(Locale.US)
    return when {
        lower.startsWith("https://") || lower.startsWith("http://") ->
            normalized.takeIf { isSafeNoteExternalNavigationUrl(it) }
        lower.startsWith("mailto:") -> ExternalPdfOpener.normalizeSafeMailtoUrl(normalized)
        else -> null
    }
}

private fun isAllowedInlineImageSrc(rawSrc: String): Boolean {
    val normalized = decodeMinimalEntities(rawSrc)
        .filterNot { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
    if (normalized.isEmpty()) return false
    val lower = normalized.lowercase(Locale.US)
    if (!lower.startsWith("data:image/")) return false
    if (lower.startsWith("data:image/svg")) return false
    return true
}

private fun decodeMinimalEntities(input: String): String {
    if (!input.contains('&')) return input
    val withNamed = input
        .replace("&colon;", ":", ignoreCase = true)
        .replace("&tab;", "\t", ignoreCase = true)
        .replace("&newline;", "\n", ignoreCase = true)
        .replace("&amp;", "&", ignoreCase = true)
        .replace("&quot;", "\"", ignoreCase = true)
        .replace("&#39;", "'", ignoreCase = true)
        .replace("&apos;", "'", ignoreCase = true)
    return NUMERIC_CHAR_ENTITY_REGEX.replace(withNamed) { match ->
        val hex = match.groupValues[1]
        val dec = match.groupValues[2]
        val codePoint = when {
            hex.isNotEmpty() -> hex.toIntOrNull(16)
            dec.isNotEmpty() -> dec.toIntOrNull(10)
            else -> null
        }
        if (codePoint != null && codePoint in 1..0x10FFFF && Character.isValidCodePoint(codePoint)) {
            String(Character.toChars(codePoint))
        } else {
            ""
        }
    }
}

private fun escapeAttrValue(value: String): String {
    return value
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}

internal fun htmlToSafePlainTextFallback(rawHtml: String, strings: AppStrings): String {
    val visibleHtml = rawHtml.take(MAX_FALLBACK_PLAIN_CHARS)
    val sanitized = sanitizeNoteHtml(visibleHtml, strings = strings)
    val text = localizeNoteNotices(sanitized, strings, plainText = true)
        .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("""</(?:p|div|li|h[1-6]|blockquote|tr)>""", RegexOption.IGNORE_CASE), "\n")
        .replace(HTML_TAG_STRIP_REGEX, "")
        .replace("&nbsp;", " ", ignoreCase = true)
        .replace("&lt;", "<", ignoreCase = true)
        .replace("&gt;", ">", ignoreCase = true)
        .replace("&quot;", "\"", ignoreCase = true)
        .replace("&#39;", "'", ignoreCase = true)
        .replace("&amp;", "&", ignoreCase = true)
        .replace(Regex("""\n{3,}"""), "\n\n")
        .trim()
    // The parser appends the truncation notice to the very end of the stored note, which on a
    // large note lies beyond this fallback's bounded prefix. Keep that sentence instead of
    // dropping it with the tail; there is nothing to append when the prefix already showed it.
    val trailingNotices = noteNoticeSentencesMissedBy(visibleHtml, rawHtml, strings)
    if (trailingNotices.isEmpty()) return text
    return (listOf(text).filter { it.isNotEmpty() } + trailingNotices).joinToString("\n\n")
}

// Older versions stored these Chinese sentences inside NoteEntity.htmlContent. They are matched
// only to replace them with the current UI language on display; no new row ever contains them.
private const val LEGACY_OVERSIZED_INLINE_IMAGES_HTML =
    "<p><em>（部分超大内嵌图片已省略以保障移动端稳定显示）</em></p>" // not-ui-text: 只用于识别旧版本存库的提示，显示文案来自字符串资源
private const val LEGACY_NOTE_TRUNCATED_END_HTML =
    "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>" // not-ui-text: 只用于识别旧版本存库的提示，显示文案来自字符串资源

/** One notice the parser may store in `htmlContent`, with its older Chinese form and copy. */
private class StoredNoteNotice(
    val marker: String,
    val legacyHtml: String,
    val textResId: Int
)

private val STORED_NOTE_NOTICES = listOf(
    StoredNoteNotice(
        NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER,
        LEGACY_OVERSIZED_INLINE_IMAGES_HTML,
        R.string.reader_note_oversized_inline_images_notice
    ),
    StoredNoteNotice(
        NoteStoredNotice.TRUNCATED_END_MARKER,
        LEGACY_NOTE_TRUNCATED_END_HTML,
        R.string.reader_note_oversized_truncated_notice
    )
)

/**
 * Replaces the language-neutral markers stored in [NoteEntity.htmlContent] — and the Chinese
 * sentences older versions stored in their place — with copy in the current UI language.
 *
 * Both display paths run this after sanitization: [buildEditorialNoteHtml] asks for a paragraph,
 * [htmlToSafePlainTextFallback] asks for the bare sentence (its later tag stripping would remove
 * any markup) and appends the notices its bounded prefix leaves out. Author text that happens to
 * equal a legacy sentence is localized too; that is a harmless rewording, and it keeps a
 * genuinely stored notice from ever being shown in the wrong language.
 */
internal fun localizeNoteNotices(
    html: String,
    strings: AppStrings,
    plainText: Boolean = false
): String {
    if (html.isEmpty()) return html
    var localized = html
    for (notice in STORED_NOTE_NOTICES) {
        val copy = noteNoticeCopy(notice.textResId, strings, plainText)
        localized = localized
            .replace(notice.marker, copy)
            .replace(notice.legacyHtml, copy)
    }
    return localized
}

/**
 * Sentences for the notices [full] holds but [visiblePrefix] does not. Only notices stored after
 * the plain-text fallback's character bound can be in that position, so the prefix is never
 * shown twice.
 */
private fun noteNoticeSentencesMissedBy(
    visiblePrefix: String,
    full: String,
    strings: AppStrings
): List<String> {
    if (full.length <= visiblePrefix.length) return emptyList()
    return STORED_NOTE_NOTICES
        .filter { notice ->
            val stored = full.contains(notice.marker) || full.contains(notice.legacyHtml)
            val shown = visiblePrefix.contains(notice.marker) ||
                visiblePrefix.contains(notice.legacyHtml)
            stored && !shown
        }
        .map { noteNoticeCopy(it.textResId, strings, plainText = true) }
}

private fun noteNoticeCopy(resId: Int, strings: AppStrings, plainText: Boolean): String {
    val text = strings[resId]
    return if (plainText) text else "<p><em>${escapeHtml(text)}</em></p>"
}

internal fun escapeHtml(plain: String): String {
    return plain
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
        .replace("\n", "<br/>")
}

internal fun buildEditorialNoteHtml(
    rawHtml: String,
    isDarkTheme: Boolean,
    isCompactPreview: Boolean,
    usePaperBackground: Boolean,
    /**
     * Optional explicit `<html lang>`. When null the language is derived from [rawHtml]'s script
     * mix, falling back to [systemLocale]. Invalid/blank values are ignored so a bad caller cannot
     * inject markup into the attribute.
     */
    documentLanguage: String? = null,
    systemLocale: Locale = Locale.getDefault(),
    strings: AppStrings
): String {
    val sanitizedContent = sanitizeNoteHtml(rawHtml, darkTheme = isDarkTheme, strings = strings)
    val sanitized = localizeNoteNotices(sanitizedContent, strings).ifBlank {
        strings[R.string.reader_note_web_view_empty_note_html]
    }
    // Resolve from the sanitized author content, never from the Chinese "（空笔记）" placeholder:
    // an empty note on an English device must not become lang="zh-CN" just because the placeholder
    // is CJK. Sanitized (not raw) HTML also keeps stripped <script>/<style> bodies from deciding
    // the language.
    val languageTag = normalizeNoteLanguageTag(documentLanguage)
        ?: resolveNoteDocumentLanguage(sanitizedContent, systemLocale)

    val bg = when {
        isDarkTheme && usePaperBackground -> "#15181E"
        isDarkTheme -> "#171A20"
        usePaperBackground -> "#FFFEFB"
        else -> "#FFFFFF"
    }
    val textPrimary = if (isDarkTheme) "#E7EAF0" else "#181A1F"
    val textSecondary = if (isDarkTheme) "#949CA9" else "#5D6470"
    val accent = if (isDarkTheme) "#6B9BFF" else "#1E40AF"
    val border = if (isDarkTheme) "#2B303B" else "#E6E2D8"
    val quoteBg = if (isDarkTheme) "#1C2028" else "#F6F4EE"
    val codeBg = if (isDarkTheme) "#20242C" else "#F3F1EC"
    val tableHeaderBg = if (isDarkTheme) "#1F242E" else "#F4F2EC"
    val markBg = if (isDarkTheme) "#423415" else "#FEF3C7"
    val markColor = if (isDarkTheme) "#FDE68A" else "#78350F"

    val baseFontSize = if (isCompactPreview) "14.5px" else "16px"
    val bodyPadding = if (isCompactPreview) "12px 14px 16px 14px" else "22px 22px 48px 22px"
    val maxWidthRule = if (isCompactPreview) "100%" else "720px"
    val viewportMeta = if (isCompactPreview) {
        "width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no"
    } else {
        "width=device-width, initial-scale=1.0, minimum-scale=0.8, maximum-scale=3.0, user-scalable=yes"
    }

    return """
        <!DOCTYPE html>
        <html lang="$languageTag">
        <head>
            <meta charset="utf-8" />
            <meta name="viewport" content="$viewportMeta" />
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'; frame-src 'none'; object-src 'none'" />
            <meta name="referrer" content="no-referrer" />
            <style>
                * { box-sizing: border-box; }
                html, body {
                    margin: 0;
                    padding: 0;
                    background-color: $bg;
                    color: $textPrimary;
                    font-family: $NOTE_SANS_FONT_STACK;
                    font-size: $baseFontSize;
                    line-height: 1.78;
                    -webkit-font-smoothing: antialiased;
                    word-wrap: break-word;
                    overflow-wrap: break-word;
                }
                .editorial-root {
                    max-width: $maxWidthRule;
                    margin: 0 auto;
                    padding: $bodyPadding;
                }
                h1, h2, h3, h4 {
                    font-family: $NOTE_SERIF_FONT_STACK;
                    color: $textPrimary;
                    font-weight: 600;
                    line-height: 1.38;
                    margin-top: 1.35em;
                    margin-bottom: 0.55em;
                    letter-spacing: -0.01em;
                }
                h1 {
                    font-size: 1.38em;
                    padding-bottom: 0.32em;
                    border-bottom: 1px solid $border;
                }
                h2 {
                    font-size: 1.18em;
                    padding-bottom: 0.24em;
                    border-bottom: 1px solid $border;
                }
                h3 { font-size: 1.06em; }
                h1:first-child, h2:first-child, h3:first-child, p:first-child {
                    margin-top: 0;
                }
                p {
                    margin: 0.65em 0;
                }
                a {
                    color: $accent;
                    text-decoration: none;
                    border-bottom: 1px solid ${accent}55;
                    word-break: break-word;
                }
                blockquote {
                    margin: 0.9em 0;
                    padding: 0.65em 1em;
                    border-left: 3px solid $accent;
                    background-color: $quoteBg;
                    border-radius: 0 8px 8px 0;
                    color: $textSecondary;
                }
                blockquote p { margin: 0.35em 0; }
                ul, ol {
                    margin: 0.65em 0;
                    padding-left: 1.45em;
                }
                li {
                    margin: 0.28em 0;
                }
                code {
                    font-family: $NOTE_MONO_FONT_STACK;
                    font-size: 0.88em;
                    background-color: $codeBg;
                    padding: 0.14em 0.4em;
                    border-radius: 5px;
                    border: 1px solid $border;
                    word-break: break-word;
                }
                pre {
                    margin: 0.9em 0;
                    padding: 0.85em 1em;
                    background-color: $codeBg;
                    border: 1px solid $border;
                    border-radius: 9px;
                    overflow-x: auto;
                    -webkit-overflow-scrolling: touch;
                    line-height: 1.55;
                    tab-size: 4;
                }
                pre code {
                    background: transparent;
                    border: none;
                    padding: 0;
                }
                table {
                    width: 100%;
                    border-collapse: collapse;
                    margin: 1em 0;
                    font-size: 0.92em;
                    display: block;
                    overflow-x: auto;
                    -webkit-overflow-scrolling: touch;
                }
                th, td {
                    border: 1px solid $border;
                    padding: 0.5em 0.72em;
                    text-align: left;
                    vertical-align: top;
                    word-break: break-word;
                }
                th {
                    background-color: $tableHeaderBg;
                    font-weight: 600;
                }
                caption {
                    color: $textSecondary;
                    font-size: 0.92em;
                    padding-bottom: 0.4em;
                    text-align: left;
                }
                hr {
                    border: none;
                    border-top: 1px solid $border;
                    margin: 1.35em 0;
                }
                img {
                    max-width: 100%;
                    height: auto;
                    border-radius: 8px;
                    margin: 0.6em 0;
                }
                mark {
                    background-color: $markBg;
                    color: $markColor;
                    padding: 0.05em 0.25em;
                    border-radius: 3px;
                }
                .citation {
                    color: $textSecondary;
                    font-size: 0.92em;
                }
                span.math {
                    font-family: $NOTE_MATH_FONT_STACK;
                    font-size: 0.98em;
                    background-color: $codeBg;
                    border-radius: 4px;
                    padding: 0 0.22em;
                }
                pre.math {
                    font-family: $NOTE_MATH_FONT_STACK;
                    text-align: center;
                    background-color: $quoteBg;
                    color: $textPrimary;
                    border: 1px solid $border;
                    white-space: pre-wrap;
                }
            </style>
        </head>
        <body>
            <div class="editorial-root">$sanitized</div>
        </body>
        </html>
    """.trimIndent()
}
