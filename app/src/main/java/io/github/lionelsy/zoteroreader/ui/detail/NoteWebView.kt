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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.ui.horizontalSafeDrawingPadding
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.theme.LocalDarkTheme
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.resolveNotePalette
import io.github.lionelsy.zoteroreader.ui.theme.tabular
import io.github.lionelsy.zoteroreader.util.ExternalPdfOpener
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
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
 *   `default-src 'none'`). Only validated non-SVG data:image bitmap inline images and the
 *   generated main-frame document URL are permitted.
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
    fontScale: Float? = null,
    /**
     * Optional local-only note image reader. When omitted, the application's [AppDependencies]
     * instance supplies it; tests and previews can inject a fake without touching production
     * wiring. The service is only ever asked for local bytes and never triggers a download.
     */
    noteImageService: NoteImageLocalService? = null,
    /**
     * Stable note identity for per-note degradation/retry state. `null` (tests, previews) falls
     * back to [htmlContent]; production calls pass the note key.
     */
    noteKey: String? = null
) {
    val isDark = resolveNoteDarkTheme(darkThemeOverride, LocalDarkTheme.current)
    val effectiveFontScale = fontScale ?: LocalDensity.current.fontScale
    val textZoomPercent = noteWebViewTextZoomPercent(effectiveFontScale)
    val latestOpenUrl = rememberUpdatedState(onOpenExternalUrl)
    val latestOverflowCallback = rememberUpdatedState(onCompactOverflowChanged)
    val strings = rememberAppStrings()
    val context = LocalContext.current
    val appDependencies = remember(context) {
        context.applicationContext as? AppDependencies
    }
    val rawHtmlMayReferenceImages = remember(htmlContent) { noteRawHtmlMayReferenceImages(htmlContent) }
    val effectiveImageService = noteImageService ?: if (rawHtmlMayReferenceImages) {
        appDependencies?.noteImages
    } else {
        null
    }
    val imageInvalidationSource = effectiveImageService as? NoteImageInvalidationSource
    val fallbackImageRevision = remember { MutableStateFlow(0L) }
    val imageRevisionFlow = imageInvalidationSource?.noteImageRevision ?: fallbackImageRevision
    val imageRevision by imageRevisionFlow.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshTick by remember { mutableStateOf(0L) }
    val latestHtmlContent = rememberUpdatedState(htmlContent)
    val latestHasImageService = rememberUpdatedState(effectiveImageService != null)
    DisposableEffect(lifecycleOwner) {
        var sawInitialResume = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (sawInitialResume) {
                    refreshTick = nextNoteImageRefreshTick(
                        currentTick = refreshTick,
                        rawHtml = latestHtmlContent.value,
                        hasImageService = latestHasImageService.value
                    )
                } else {
                    sawInitialResume = true
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    val imageStateIdentity = NoteImageStateIdentity(
        imageService = effectiveImageService,
        imageRevision = imageRevision,
        refreshTick = refreshTick
    )
    val effectiveNoteKey = effectiveNoteKeyFor(noteKey, htmlContent)
    var degradedPlainText by remember(effectiveNoteKey, htmlContent) { mutableStateOf<String?>(null) }
    var plainTextFailed by remember(effectiveNoteKey, htmlContent) { mutableStateOf(false) }
    var plainTextPending by remember(effectiveNoteKey, htmlContent) { mutableStateOf(false) }
    var renderEpoch by remember(effectiveNoteKey, htmlContent) { mutableIntStateOf(0) }
    var webViewInitFailed by remember(effectiveNoteKey, htmlContent) { mutableStateOf(false) }
    var retryState by remember(effectiveNoteKey, htmlContent) { mutableStateOf(NoteWebViewRetryState()) }
    var rebuildGeneration by remember(effectiveNoteKey, htmlContent) { mutableIntStateOf(0) }
    val legacyPlainTextController = remember(effectiveNoteKey, htmlContent) { NoteLegacyPlainTextBuildController() }
    val legacyPlainTextStateHolder = remember(effectiveNoteKey, htmlContent) {
        mutableStateOf<NoteLegacyPlainTextBuildState>(NoteLegacyPlainTextBuildState.Idle)
    }
    LaunchedEffect(legacyPlainTextController) {
        legacyPlainTextController.state.collect { legacyPlainTextStateHolder.value = it }
    }
    val legacyPlainTextState = legacyPlainTextStateHolder.value
    val showingOomPlainText = plainTextPending || degradedPlainText != null
    val degradationFlags = noteRenderDegradationFlags(
        webViewInitFailed, plainTextPending, degradedPlainText, plainTextFailed
    )
    val richRenderAllowed = noteRichRenderAllowed(degradationFlags)
    var resolvedInlineImages by remember(htmlContent, imageStateIdentity) {
        mutableStateOf(
            if (effectiveImageService == null || !rawHtmlMayReferenceImages) {
                NoteResolvedInlineImages.EMPTY
            } else {
                null
            }
        )
    }
    val session = remember { NoteRenderSession() }
    LaunchedEffect(htmlContent, imageStateIdentity, strings, degradationFlags) {
        if (resolvedInlineImages != null) return@LaunchedEffect
        val resolved = resolveNoteInlineImagesForView(
            htmlContent, rawHtmlMayReferenceImages, effectiveImageService, strings,
            degradationFlags, session, imageStateIdentity
        ) ?: return@LaunchedEffect
        resolvedInlineImages = resolved
    }
    val currentInlineImages = resolvedInlineImages
    val renderKey = currentInlineImages?.let { resolved ->
        noteRenderKeyFor(
            rawHtml = htmlContent,
            isDarkTheme = isDark,
            isCompactPreview = isCompactPreview,
            usePaperBackground = usePaperBackground,
            strings = strings,
            imageFingerprint = resolved.fingerprint
        )
    }
    val renderStart = remember(imageStateIdentity, renderKey, renderEpoch, richRenderAllowed) {
        if (!richRenderAllowed) null else renderKey?.let { session.beginRender(imageStateIdentity, it) }
    }
    var lastReadyDocument by remember(imageStateIdentity) { mutableStateOf<Ready?>(null) }
    var lastDisplayedDocument by remember(imageStateIdentity) { mutableStateOf<NoteDocumentSnapshot?>(null) }
    val loadingText = strings[R.string.reader_note_web_view_loading]
    val loadingPlaceholderDocument = remember(isDark, isCompactPreview, usePaperBackground, loadingText) {
        val html = buildNoteLoadingPlaceholderHtml(
            isDarkTheme = isDark,
            isCompactPreview = isCompactPreview,
            usePaperBackground = usePaperBackground,
            loadingText = loadingText
        )
        // The placeholder is a tiny shell; rendered note documents carry a hash computed off-main.
        NoteDocumentSnapshot(html = html, contentHash = html.hashCode())
    }
    val styledDocumentSnapshot = when (renderStart) {
        null -> lastDisplayedDocument ?: loadingPlaceholderDocument
        is Ready -> NoteDocumentSnapshot(renderStart.html, renderStart.contentHash)
        is Loading -> {
            val current = session.currentDocument(
                identity = imageStateIdentity,
                ready = lastReadyDocument,
                currentKey = renderStart.key
            )
            val currentReady = lastReadyDocument
            if (current != null && currentReady != null) {
                NoteDocumentSnapshot(current, currentReady.contentHash)
            } else {
                lastDisplayedDocument ?: loadingPlaceholderDocument
            }
        }
    }
    val styledDocument = styledDocumentSnapshot.html
    val styledDocumentContentHash = styledDocumentSnapshot.contentHash
    fun currentUiState() = NoteRenderUiState(
        lastReadyDocument = lastReadyDocument,
        lastDisplayedDocument = lastDisplayedDocument,
        degradedPlainText = degradedPlainText,
        plainTextFailed = plainTextFailed,
        plainTextPending = plainTextPending,
        renderEpoch = renderEpoch
    )
    fun applyPublication(publication: NoteRenderPublication) {
        if (publication !is NoteRenderPublication.Apply) return
        val next = publication.next
        lastReadyDocument = next.lastReadyDocument
        lastDisplayedDocument = next.lastDisplayedDocument
        degradedPlainText = next.degradedPlainText
        plainTextFailed = next.plainTextFailed
        plainTextPending = next.plainTextPending
        renderEpoch = next.renderEpoch
        if (publication.clearResolvedInlineImages) {
            resolvedInlineImages = NoteResolvedInlineImages.EMPTY
        }
    }
    fun applyRetryUiState(state: NoteRenderUiState) {
        lastReadyDocument = state.lastReadyDocument
        lastDisplayedDocument = state.lastDisplayedDocument
        degradedPlainText = state.degradedPlainText
        plainTextFailed = state.plainTextFailed
        plainTextPending = state.plainTextPending
        renderEpoch = state.renderEpoch
    }
    LaunchedEffect(
        imageStateIdentity,
        renderKey,
        renderStart,
        currentInlineImages,
        renderEpoch,
        plainTextPending,
        degradationFlags
    ) {
        if (!richRenderAllowed) return@LaunchedEffect
        if (plainTextPending || degradedPlainText != null) return@LaunchedEffect
        val key = renderKey ?: return@LaunchedEffect
        when (val start = renderStart) {
            null -> Unit
            is Ready -> {
                lastReadyDocument = start
                lastDisplayedDocument = NoteDocumentSnapshot(start.html, start.contentHash)
            }
            is Loading -> {
                val result = renderNoteDocumentForDisplay(
                    key = key,
                    inlineImages = currentInlineImages?.results ?: emptyMap(),
                    imageLimits = NoteImageInlineLimits()
                )
                applyPublication(
                    routeNoteRenderResult(
                        result = result,
                        session = session,
                        identity = imageStateIdentity,
                        token = start.token,
                        key = key,
                        current = currentUiState()
                    )
                )
            }
        }
    }
    LaunchedEffect(plainTextPending, effectiveNoteKey, htmlContent, strings, renderEpoch) {
        if (!plainTextPending) return@LaunchedEffect
        val key = noteRenderKeyFor(
            rawHtml = htmlContent,
            isDarkTheme = isDark,
            isCompactPreview = isCompactPreview,
            usePaperBackground = usePaperBackground,
            strings = strings,
            imageFingerprint = currentInlineImages?.fingerprint.orEmpty()
        )
        val result = buildNotePlainTextForLoadOutOfMemory(key = key)
        applyPublication(routeLoadOutOfMemoryPlainTextBuilt(currentUiState(), result))
    }

    LaunchedEffect(webViewInitFailed, showingOomPlainText, effectiveNoteKey, htmlContent, strings, legacyPlainTextController) {
        if (webViewInitFailed && !showingOomPlainText) {
            legacyPlainTextController.submit(this, effectiveNoteKey, htmlContent, strings)
        } else {
            legacyPlainTextController.reset()
        }
    }

    // For inline compact previews inside LazyColumn, auto-size tightly to rendered content height
    // (capped at 420dp) so short notes have zero dead whitespace and never trap outer scrolling.
    // The last measured height of each rendered document is cached so re-expanding a previously
    // read note starts at its real height instead of flashing a 180dp placeholder and then jumping.
    // Text zoom is part of the key: the measured height is only valid for the zoom it was taken at,
    // so a system font-scale change must not reuse the 100% height for 200% text.
    val documentCacheKey = remember(styledDocument, styledDocumentContentHash, textZoomPercent) {
        notePreviewHeightCacheKey(
            documentHash = styledDocumentContentHash,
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

    if (webViewInitFailed || showingOomPlainText || plainTextFailed) {
        NotePlainTextFallbackView(
            rawHtml = htmlContent,
            isCompactPreview = isCompactPreview,
            usePaperBackground = usePaperBackground,
            retryPlan = retryState.plan,
            onRetry = if (showingOomPlainText) {
                {
                    val outcome = requestPlainTextRetry(currentUiState(), retryState)
                    if (outcome.retryAccepted) {
                        retryState = outcome.retryState
                        applyRetryUiState(outcome.uiState)
                    }
                }
            } else {
                {
                    retryState = retryState.afterRetryRequested()
                    rebuildGeneration += 1
                    webViewInitFailed = false
                    legacyPlainTextController.reset()
                }
            },
            modifier = modifier,
            renderState = currentUiState(),
            legacyState = legacyPlainTextState,
            webViewInitFailed = webViewInitFailed
        )
        return
    }

    val effectiveModifier = if (isCompactPreview) {
        modifier.height(previewHeightDp)
    } else {
        modifier
    }

    key(effectiveNoteKey, htmlContent, rebuildGeneration) {
        AndroidView(
            modifier = effectiveModifier,
            factory = { context ->
                try {
                    // Hard guarantee: remote WebView debugging is off before the very first WebView
                    // exists (debug builds default it to enabled). Idempotent; a no-op once warmed up.
                    (context.applicationContext as? ZoteroOdApplication)?.ensureWebViewHardening()
                    runCatching { CookieManager.getInstance().setAcceptCookie(false) }

                    val holder = NoteWebViewHolder()
                    val webView = perfTrace("note.webview_create") {
                        if (isCompactPreview) PreviewOnlyWebView(context) else WebView(context)
                    }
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
                                return when (noteLinkNavigationFor(request?.hasGesture() == true, url)) {
                                    NoteLinkNavigation.ALLOW_IN_PAGE_ANCHOR -> false
                                    NoteLinkNavigation.OPEN_EXTERNAL -> {
                                        latestOpenUrl.value(url)
                                        true
                                    }
                                    NoteLinkNavigation.BLOCK -> true
                                }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                                return when (noteLinkNavigationFor(hasGesture = false, rawUrl = url)) {
                                    NoteLinkNavigation.ALLOW_IN_PAGE_ANCHOR -> false
                                    NoteLinkNavigation.OPEN_EXTERNAL,
                                    NoteLinkNavigation.BLOCK -> true
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                // A finished page clears the crash marker only; it must not
                                // restore the retry budget, or a renderer that finishes and then
                                // crashes on every rebuild could retry forever.
                                if (!holder.isReleased) {
                                    retryState = retryState.afterPageFinished()
                                }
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
                                retryState = retryState.afterRenderProcessGone()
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

                val nextHash = styledDocumentContentHash
                val nextLength = styledDocument.length
                if (holder.lastDocumentHash != nextHash || holder.lastDocumentLength != nextLength) {
                    holder.lastDocumentHash = nextHash
                    holder.lastDocumentLength = nextLength
                    holder.documentCacheKey = documentCacheKey
                    // The next onPageFinished measurement belongs to a new document; let the overflow
                    // callback fire again even when the boolean happens to match the previous note.
                    holder.lastOverflow = null
                    try {
                        webView.loadDataWithBaseURL(
                            NOTE_BASE_URL,
                            styledDocument,
                            "text/html",
                            "UTF-8",
                            null
                        )
                    } catch (_: OutOfMemoryError) {
                        // Fixed sanitized diagnostic, drop large references, build plain text off main.
                        applyPublication(
                            routeNoteLoadDataOutOfMemory(
                                current = currentUiState(),
                                onOutOfMemory = {
                                    recordNoteRenderOutOfMemory(NoteRenderDegradation.PLAIN_TEXT)
                                }
                            )
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Exception) {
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

/**
 * Resolves keyed note images off the main thread. Extracting keys runs a full sanitizer pass over
 * up to 1 MiB of note HTML and the render fingerprint hashes up to the inline byte budget, so the
 * whole resolution runs on [dispatcher] (default [Dispatchers.Default]). The local image service
 * still performs its own I/O on the dispatcher it configures.
 *
 * The outer try wraps [withContext], so an OOM thrown while dispatching (or escaping the inner
 * resolution) degrades to [NoteResolvedInlineImages.EMPTY] with one fixed diagnostic through the
 * best-effort [notifyImageResolveOutOfMemory] helper; cancellation and other errors propagate.
 */
internal suspend fun resolveNoteInlineImagesForRender(
    rawHtml: String,
    imageService: NoteImageLocalService?,
    strings: AppStrings,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    onOutOfMemory: () -> Unit = ::recordNoteImageResolveOutOfMemory
): NoteResolvedInlineImages = try {
    withContext(dispatcher) {
        resolveNoteInlineImages(
            rawHtml = rawHtml,
            imageService = imageService,
            strings = strings
        )
    }
} catch (ce: CancellationException) {
    throw ce
} catch (_: OutOfMemoryError) {
    currentCoroutineContext().ensureActive()
    notifyImageResolveOutOfMemory(onOutOfMemory)
    NoteResolvedInlineImages.EMPTY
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

/**
 * Retry state for one [NoteWebView] instance. Every retry spends the capped budget; a page that
 * finishes after a crash or init retry only clears the recovery marker, so a renderer that
 * finishes and then crashes on every rebuild still stops at the cap.
 */
internal data class NoteWebViewRetryState(
    val retryAttemptsUsed: Int = 0,
    val awaitingRenderRecovery: Boolean = false
) {
    val plan: NoteWebViewRetryPlan
        get() = noteWebViewRetryPlan(retryAttemptsUsed)

    fun afterRetryRequested(): NoteWebViewRetryState =
        copy(retryAttemptsUsed = retryAttemptsUsed.coerceAtLeast(0) + 1)

    fun afterRenderProcessGone(): NoteWebViewRetryState =
        copy(awaitingRenderRecovery = true)

    fun afterPageFinished(): NoteWebViewRetryState =
        if (awaitingRenderRecovery) copy(awaitingRenderRecovery = false) else this
}

@Composable
private fun NotePlainTextFallbackView(
    rawHtml: String,
    isCompactPreview: Boolean,
    usePaperBackground: Boolean,
    retryPlan: NoteWebViewRetryPlan,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    renderState: NoteRenderUiState = NoteRenderUiState(),
    legacyState: NoteLegacyPlainTextBuildState = NoteLegacyPlainTextBuildState.Idle,
    webViewInitFailed: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val emptyNoteText = stringResource(R.string.reader_note_web_view_empty_note)
    val loadFailedText = stringResource(R.string.reader_note_plain_text_load_failed)
    val strings = rememberAppStrings()
    val viewState = remember(
        rawHtml,
        webViewInitFailed,
        renderState.plainTextPending,
        renderState.plainTextFailed,
        renderState.degradedPlainText,
        legacyState,
        retryPlan,
        strings
    ) {
        classifyNotePlainTextFallback(rawHtml, webViewInitFailed, renderState, legacyState, retryPlan, strings)
    }
    val bodyText: String? = when (viewState) {
        NotePlainTextFallbackViewState.Pending,
        is NotePlainTextFallbackViewState.LoadFailed -> null
        NotePlainTextFallbackViewState.Empty -> emptyNoteText
        is NotePlainTextFallbackViewState.PlainText -> viewState.text
        is NotePlainTextFallbackViewState.PartialPreview -> viewState.text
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
        if (viewState !is NotePlainTextFallbackViewState.LoadFailed) {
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
        }
        if (viewState is NotePlainTextFallbackViewState.LoadFailed) {
            Text(
                text = loadFailedText,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface
            )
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
        if (bodyText != null) {
            SelectionContainer {
                Text(
                    text = bodyText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface
                )
            }
        }
    }
}

private const val NOTE_BASE_URL = "https://zoterood.local/"
private const val NOTE_SYNTHETIC_HOST = "zoterood.local"
private const val MAX_NOTE_LINK_URL_CHARS = 4096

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
    // Walk the markup instead of slicing then regex-stripping it: a large inlined image data URI
    // can span the sample boundary, and tags/attributes (including base64 payloads) are ASCII that
    // would otherwise count as Latin letters in an entirely Chinese note. Tags are skipped whole
    // and only up to the sample budget of visible text is read.
    val sample = StringBuilder(minOf(html.length, MAX_NOTE_LANGUAGE_SAMPLE_CHARS))
    var index = 0
    val length = html.length
    while (index < length && sample.length < MAX_NOTE_LANGUAGE_SAMPLE_CHARS) {
        val tagStart = html.indexOf('<', index)
        if (tagStart < 0) {
            appendBoundedLanguageText(sample, html, index, length)
            break
        }
        if (tagStart > index) {
            appendBoundedLanguageText(sample, html, index, tagStart)
            if (sample.length >= MAX_NOTE_LANGUAGE_SAMPLE_CHARS) break
        }
        val follower = html.getOrNull(tagStart + 1)
        val looksLikeTag = follower != null &&
            (follower == '/' ||
                follower == '!' ||
                follower == '?' ||
                follower in 'A'..'Z' ||
                follower in 'a'..'z')
        if (!looksLikeTag) {
            index = tagStart + 1
            continue
        }
        val tagEnd = html.indexOf('>', tagStart + 1)
        if (tagEnd < 0) break
        sample.append(' ')
        index = tagEnd + 1
    }
    // Decode entities so `&#20013;` still counts as Han.
    return decodeMinimalEntities(sample.toString())
}

private fun appendBoundedLanguageText(
    out: StringBuilder,
    source: String,
    start: Int,
    end: Int
) {
    val remaining = MAX_NOTE_LANGUAGE_SAMPLE_CHARS - out.length
    if (remaining <= 0) return
    out.append(source, start, minOf(end, start + remaining))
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
 * The main frame is limited to the app-generated note document forms only.
 */
internal fun shouldAllowNoteSubresource(urlString: String?, isForMainFrame: Boolean): Boolean {
    if (urlString.isNullOrBlank()) return false
    val trimmed = urlString.trim()
    // The main frame is the app-generated HTML itself, loaded via loadDataWithBaseURL. On some
    // Chromium/WebView builds the main-frame request surfaces as the internal `data:` URL rather
    // than the synthetic base URL, so an exact-match check here was returning 403 and rendering
    // `net::ERR_HTTP_RESPONSE_CODE_FAILURE` instead of the note. It must still stay restricted to
    // those two generated forms; every other URL is denied.
    if (isForMainFrame) return isAllowedNoteMainFrameUrl(trimmed)
    if (trimmed.startsWith("data:image/", ignoreCase = true) &&
        !trimmed.startsWith("data:image/svg", ignoreCase = true)
    ) {
        return true
    }
    return false
}

private const val NOTE_MAIN_FRAME_DATA_HTML_PREFIX = "data:text/html"

/**
 * Allowlist for the WebView's own main-frame document URL: exact `about:blank`, the internal
 * `data:text/html` form, or the synthetic `https://zoterood.local/` root origin (with an optional
 * same-document anchor fragment). Remote hosts, lookalike hosts, userinfo, ports, backslashes,
 * control characters, and file/content/javascript/svg URIs are all rejected.
 */
private fun isAllowedNoteMainFrameUrl(url: String): Boolean {
    if (url.isEmpty()) return false
    if (url.equals("about:blank", ignoreCase = true)) return true
    if (url.regionMatches(
            0,
            NOTE_MAIN_FRAME_DATA_HTML_PREFIX,
            0,
            NOTE_MAIN_FRAME_DATA_HTML_PREFIX.length,
            ignoreCase = true
        )
    ) {
        if (url.length == NOTE_MAIN_FRAME_DATA_HTML_PREFIX.length) return true
        val next = url[NOTE_MAIN_FRAME_DATA_HTML_PREFIX.length]
        return next == ';' || next == ','
    }
    if (!url.regionMatches(0, "https://", 0, 8, ignoreCase = true)) return false
    if (url.any { it.code < 0x20 || it.code == 0x7F || it == '\\' }) return false
    val rest = url.substring(8)
    val slash = rest.indexOf('/')
    if (slash <= 0) return false
    val authority = rest.substring(0, slash)
    if (!authority.equals(NOTE_SYNTHETIC_HOST, ignoreCase = true)) return false
    val pathAndFragment = rest.substring(slash)
    if (pathAndFragment == "/") return true
    return pathAndFragment.startsWith("/#") && noteInPageAnchorFragment(url) != null
}

/**
 * The gate for a link tapped inside a note: a real user gesture must have caused the navigation
 * (an automated `<meta refresh>` cannot), and the URL must pass [isSafeNoteExternalNavigationUrl].
 * Kept pure so both halves are testable on the JVM; the WebView callback itself needs a device.
 */
internal fun shouldOpenNoteLinkExternally(hasGesture: Boolean, rawUrl: String?): Boolean =
    hasGesture && isSafeNoteExternalNavigationUrl(rawUrl)

/** Action chosen for a navigation request originating from the note WebView. */
internal enum class NoteLinkNavigation {
    ALLOW_IN_PAGE_ANCHOR,
    OPEN_EXTERNAL,
    BLOCK
}

/**
 * Returns the normalized in-page fragment (`#name`) when [rawUrl] is either a raw fragment or the
 * exact same-origin absolute form `https://zoterood.local/#name`. Only the root path is accepted
 * and no query, userinfo, or port is permitted. Returns null for everything else.
 */
internal fun noteInPageAnchorFragment(rawUrl: String?): String? {
    val url = rawUrl ?: return null
    if (url.isEmpty() || url.length > MAX_NOTE_LINK_URL_CHARS) return null
    if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
    if (url.startsWith("#")) {
        return url.takeIf { isSafeNoteInPageAnchorFragment(it) }
    }
    if (!url.startsWith("https://", ignoreCase = true)) return null
    val rest = url.substring(8)
    val slash = rest.indexOf('/')
    if (slash <= 0) return null
    val authority = rest.substring(0, slash)
    if (!authority.equals(NOTE_SYNTHETIC_HOST, ignoreCase = true)) return null
    val pathAndFragment = rest.substring(slash)
    if (!pathAndFragment.startsWith("/#")) return null
    val fragment = pathAndFragment.substring(1)
    return fragment.takeIf { isSafeNoteInPageAnchorFragment(it) }
}

internal fun isSafeNoteInPageAnchorNavigation(url: String?): Boolean =
    noteInPageAnchorFragment(url) != null

/**
 * Chooses the WebView behavior for a link: same-document fragments stay inside the note without
 * requiring a gesture (they trigger no network); external links still need both a gesture and a
 * safe URL; everything else is blocked.
 */
internal fun noteLinkNavigationFor(hasGesture: Boolean, rawUrl: String?): NoteLinkNavigation = when {
    isSafeNoteInPageAnchorNavigation(rawUrl) -> NoteLinkNavigation.ALLOW_IN_PAGE_ANCHOR
    shouldOpenNoteLinkExternally(hasGesture, rawUrl) -> NoteLinkNavigation.OPEN_EXTERNAL
    else -> NoteLinkNavigation.BLOCK
}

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
 * Picks the note document theme: an explicit override wins (the PDF split-notes pane mirrors
 * its night-invert toggle), otherwise the note follows the app theme supplied by [LocalDarkTheme]
 * rather than querying the system configuration directly.
 */
internal fun resolveNoteDarkTheme(darkThemeOverride: Boolean?, appDarkTheme: Boolean): Boolean =
    darkThemeOverride ?: appDarkTheme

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
 * Full-screen loading placeholder shown from the tap on a note until its row is read and the
 * rich-text document is ready. It keeps the reader header (back button and parent item) so the
 * overlay is clearly the note reader rather than an empty screen, and exposes the loading state as
 * a polite live region for TalkBack.
 */
@Composable
fun FullScreenNoteLoading(
    parentItemTitle: String?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(extended.notePaperSurface)
            .statusBarsPadding()
            .navigationBarsPadding()
            // Protect the reader header and body from landscape cutouts on either side.
            .horizontalSafeDrawingPadding()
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
                    text = stringResource(R.string.reader_note_web_view_default_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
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
        }

        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            CircularProgressIndicator(
                color = colors.primary,
                strokeWidth = 3.dp,
                modifier = Modifier.size(30.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.reader_note_web_view_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant
            )
        }
    }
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
            // Protect the reader header and body from landscape cutouts on either side.
            .horizontalSafeDrawingPadding()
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
            noteKey = note.key,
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

internal fun htmlToSafePlainTextFallback(rawHtml: String, strings: AppStrings, checkActive: () -> Unit = {}): String {
    val visibleHtml = if (rawHtml.length > MAX_FALLBACK_PLAIN_CHARS) rawHtml.take(MAX_FALLBACK_PLAIN_CHARS) else rawHtml
    checkActive()
    val sanitized = sanitizeNoteHtmlWithImages(rawHtml = visibleHtml, strings = strings, emitImageFallbacks = true).html
    checkActive()
    val text = localizeNoteNotices(sanitized, strings, plainText = true)
        .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("""</(?:p|div|li|h[1-6]|blockquote|tr)>""", RegexOption.IGNORE_CASE), "\n")
        .let { stripped -> stripNoteHtmlTagsForPlainText(stripped) }
        .replace("&nbsp;", " ", ignoreCase = true).replace("&lt;", "<", ignoreCase = true)
        .replace("&gt;", ">", ignoreCase = true).replace("&quot;", "\"", ignoreCase = true)
        .replace("&#39;", "'", ignoreCase = true).replace("&amp;", "&", ignoreCase = true)
        .replace(Regex("""\n{3,}"""), "\n\n").trim()
    checkActive()
    val trailingNotices = noteNoticeSentencesMissedBy(text, visibleHtml, rawHtml, strings)
    val partialNotice = if (noteRawHtmlIsPartiallyPreviewed(rawHtml)) strings[R.string.reader_note_plain_text_partial_preview_notice] else null
    val notices = if (partialNotice != null) trailingNotices + partialNotice else trailingNotices
    if (notices.isEmpty()) return text
    return (listOf(text).filter { it.isNotEmpty() } + notices).joinToString("\n\n")
}
internal fun noteRawHtmlHasStoredTruncationNotice(rawHtml: String): Boolean {
    val framing = splitStoredNoticeBoundary(rawHtml)
    return framing.suffixKind == StoredNoteNoticeKind.TRUNCATED_END ||
        rawHtml.endsWith(NoteStoredNotice.TRUNCATED_END_MARKER) ||
        rawHtml.endsWith(LEGACY_NOTE_TRUNCATED_END_HTML)
}
internal fun noteRawHtmlIsPartiallyPreviewed(rawHtml: String): Boolean =
    rawHtml.length > MAX_FALLBACK_PLAIN_CHARS && !noteRawHtmlHasStoredTruncationNotice(rawHtml)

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
    displayedText: String,
    visiblePrefix: String,
    full: String,
    strings: AppStrings
): List<String> {
    if (full.length <= visiblePrefix.length) return emptyList()
    val framing = splitStoredNoticeBoundary(full)
    return STORED_NOTE_NOTICES
        .filter { notice ->
            val stored = framing.suffixKind == notice.kind ||
                full.endsWith(notice.marker) ||
                full.endsWith(notice.legacyHtml)
            val copy = noteNoticeCopy(notice.textResId, strings, plainText = true)
            stored && !displayedText.contains(copy)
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

/**
 * Streaming, write-only equivalent of [localizeNoteNotices] for the editorial HTML body: the
 * stored notice markers and legacy Chinese sentences are replaced with the current language copy
 * while characters flow through to [downstream]. At most one pattern length minus one character
 * is held back, so a match split across chunks is still replaced and no whole-body copy is made.
 */
internal class NoteNoticeLocalisingSink(
    private val downstream: NoteHtmlSink,
    strings: AppStrings
) : NoteHtmlSink {
    private val patterns: Array<String>
    private val replacements: Array<String>
    private val pending = StringBuilder(128)

    init {
        val builtPatterns = ArrayList<String>(4)
        val builtReplacements = ArrayList<String>(4)
        for (notice in STORED_NOTE_NOTICES) {
            val copy = noteNoticeCopy(notice.textResId, strings, plainText = false)
            builtPatterns.add(notice.marker)
            builtReplacements.add(copy)
            builtPatterns.add(notice.legacyHtml)
            builtReplacements.add(copy)
        }
        patterns = builtPatterns.toTypedArray()
        replacements = builtReplacements.toTypedArray()
    }

    private fun matchesPattern(pattern: String, start: Int, length: Int): Boolean {
        var k = 0
        while (k < length) {
            if (pending[start + k] != pattern[k]) return false
            k++
        }
        return true
    }

    private fun drain(flush: Boolean) {
        val available = pending.length
        var read = 0
        while (read < available) {
            val remaining = available - read
            // Pass 1: look for a complete match among all four patterns, in stored notice order.
            var matched = false
            var index = 0
            while (index < patterns.size) {
                val pattern = patterns[index]
                if (remaining >= pattern.length &&
                    matchesPattern(pattern, read, pattern.length)
                ) {
                    downstream.append(replacements[index])
                    read += pattern.length
                    matched = true
                    break
                }
                index++
            }
            if (matched) continue
            // Pass 2: unless flushing, hold back a proper prefix of any pattern.
            if (!flush) {
                var needsMore = false
                index = 0
                while (index < patterns.size) {
                    val pattern = patterns[index]
                    if (remaining < pattern.length &&
                        matchesPattern(pattern, read, remaining)
                    ) {
                        needsMore = true
                        break
                    }
                    index++
                }
                if (needsMore) break
            }
            downstream.append(pending[read])
            read++
        }
        pending.delete(0, read)
    }

    fun flush() {
        drain(flush = true)
    }

    private fun feedChar(c: Char) {
        pending.append(c)
        drain(flush = false)
    }

    private fun feedChars(chars: CharArray, start: Int, end: Int) {
        var i = start
        while (i < end) {
            val c = chars[i]
            if (pending.isEmpty() && c != '<') {
                var j = i + 1
                while (j < end && chars[j] != '<') j++
                downstream.append(chars, i, j)
                i = j
            } else {
                pending.append(c)
                drain(flush = false)
                i++
            }
        }
    }

    private fun feedSequence(text: CharSequence, start: Int, end: Int) {
        var i = start
        while (i < end) {
            val c = text[i]
            if (pending.isEmpty() && c != '<') {
                var j = i + 1
                while (j < end && text[j] != '<') j++
                downstream.append(text, i, j)
                i = j
            } else {
                pending.append(c)
                drain(flush = false)
                i++
            }
        }
    }

    override fun append(c: Char): NoteHtmlSink {
        if (pending.isEmpty() && c != '<') {
            downstream.append(c)
        } else {
            feedChar(c)
        }
        return this
    }

    override fun append(text: CharSequence): NoteHtmlSink {
        if (pending.isEmpty()) {
            var i = 0
            val end = text.length
            while (i < end && text[i] != '<') i++
            if (i == end) {
                downstream.append(text)
                return this
            }
        }
        feedSequence(text, 0, text.length)
        return this
    }

    override fun append(text: CharSequence, start: Int, end: Int): NoteHtmlSink {
        if (pending.isEmpty()) {
            var i = start
            while (i < end && text[i] != '<') i++
            if (i == end) {
                downstream.append(text, start, end)
                return this
            }
        }
        feedSequence(text, start, end)
        return this
    }

    override fun append(chars: CharArray, start: Int, end: Int): NoteHtmlSink {
        if (pending.isEmpty()) {
            var i = start
            while (i < end && chars[i] != '<') i++
            if (i == end) {
                downstream.append(chars, start, end)
                return this
            }
        }
        feedChars(chars, start, end)
        return this
    }

    override fun writeBase64(bytes: ByteArray): NoteHtmlSink {
        if (pending.isEmpty()) {
            downstream.writeBase64(bytes)
            return this
        }
        val buffer = CharArray(NOTE_BASE64_CHUNK_CHARS)
        encodeStandardBase64Chunks(bytes, buffer) { chars, len ->
            feedChars(chars, 0, len)
        }
        return this
    }
}

internal data class NoteEditorialBodyMeasure(val chars: Long, val hasNonWhitespace: Boolean)

/**
 * Zero-buffer exact counting pass for the editorial body: the same sanitizer, notice localizer,
 * fallback flag and limits as the write pass, but with [CountingNoteHtmlSink] so base64 payloads
 * are only counted (never encoded). The result's [NoteEditorialBodyMeasure.chars] equals the exact
 * number of characters the write pass emits for the localized body.
 */
internal fun measureEditorialBodyChars(
    rawHtml: String,
    darkTheme: Boolean,
    strings: AppStrings,
    inlineImages: Map<String, NoteImageLocalResult>,
    imageLimits: NoteImageInlineLimits
): NoteEditorialBodyMeasure {
    if (rawHtml.isEmpty()) return NoteEditorialBodyMeasure(0L, false)
    if (rawHtml.length > MAX_NOTE_HTML_SANITIZE_CHARS) {
        val fallback = oversizedNoteFallback(rawHtml, strings)
        return NoteEditorialBodyMeasure(
            fallback.length.toLong(),
            fallback.any { !it.isWhitespace() }
        )
    }
    val counter = CountingNoteHtmlSink()
    val localizer = NoteNoticeLocalisingSink(counter, strings)
    sanitizeNoteHtmlWithImagesInto(
        output = localizer,
        rawHtml = rawHtml,
        darkTheme = darkTheme,
        strings = strings,
        inlineImages = inlineImages,
        imageLimits = imageLimits,
        emitImageFallbacks = true
    )
    localizer.flush()
    return NoteEditorialBodyMeasure(counter.count, counter.hasNonWhitespace)
}

private fun saturatingAdd(a: Long, b: Long): Long {
    if (a < 0L || b < 0L) return Long.MAX_VALUE
    return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}

private fun isKotlinBlankRange(sb: StringBuilder, start: Int, end: Int): Boolean {
    var i = start
    while (i < end) {
        if (!sb[i].isWhitespace()) return false
        i++
    }
    return true
}

/**
 * In-place equivalent of Kotlin 2.1 `String.trimIndent()`: normalize CRLF/CR to LF, find the
 * minimum leading whitespace over non-blank lines, drop at most one leading and one trailing
 * blank line, copy every other line with `drop(min(minIndent, lineLength))` and join with `\n`.
 * Runs in three linear passes with O(1) extra memory.
 */
internal fun trimIndentInPlace(sb: StringBuilder) {
    // Phase 0: normalize CRLF/CR -> LF in place (write pointer w <= read pointer r).
    val rawLen = sb.length
    var w = 0
    var r = 0
    while (r < rawLen) {
        val ch = sb[r]
        if (ch == '\r') {
            sb[w++] = '\n'
            r += if (r + 1 < rawLen && sb[r + 1] == '\n') 2 else 1
        } else {
            sb[w++] = ch
            r += 1
        }
    }
    sb.setLength(w)
    val len = w
    if (len == 0) return

    // Phase 1: min indent over non-blank lines + first/last line blank flags.
    var minIndent = Int.MAX_VALUE
    var lineCount = 0
    var firstBlank = false
    var lastBlank = false
    var pos = 0
    while (true) {
        val lineStart = pos
        var lineEnd = lineStart
        while (lineEnd < len && sb[lineEnd] != '\n') lineEnd++
        var idx = lineStart
        while (idx < lineEnd && sb[idx].isWhitespace()) idx++
        val blank = idx == lineEnd
        if (lineCount == 0) firstBlank = blank
        lastBlank = blank
        if (!blank) {
            val indent = idx - lineStart
            if (indent < minIndent) minIndent = indent
        }
        lineCount++
        if (lineEnd >= len) break
        pos = lineEnd + 1
        if (pos == len) {          // trailing empty line after the final '\n'
            lastBlank = true
            lineCount++
            break
        }
    }
    if (minIndent == Int.MAX_VALUE) minIndent = 0
    val lastIndex = lineCount - 1

    // Phase 2: compact retained lines in place (w2 <= lineStart always).
    var w2 = 0
    var lineIndex = 0
    pos = 0
    var wroteAnyLine = false
    while (lineIndex < lineCount) {
        val lineStart = pos
        var lineEnd = lineStart
        while (lineEnd < len && sb[lineEnd] != '\n') lineEnd++
        val dropThis = (lineIndex == 0 && firstBlank) ||
            (lineIndex == lastIndex && lastBlank && lastIndex != 0)
        if (!dropThis) {
            if (wroteAnyLine) sb[w2++] = '\n'
            wroteAnyLine = true
            val from = lineStart + minOf(minIndent, lineEnd - lineStart)
            var k = from
            while (k < lineEnd) sb[w2++] = sb[k++]
        }
        lineIndex++
        if (lineEnd >= len) break
        pos = lineEnd + 1
    }
    sb.setLength(w2)
}

internal const val EDITORIAL_DOCUMENT_SUFFIX_RAW = "</div>\n        </body>\n        </html>\n    "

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
    strings: AppStrings,
    inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
    imageLimits: NoteImageInlineLimits = NoteImageInlineLimits()
): String {
    // Language: an explicit valid tag skips the S0 pre-scan; otherwise S0 is the sanitized note
    // without generated image markup or localized fallback copy (see noteLanguageSample).
    val languageTag = normalizeNoteLanguageTag(documentLanguage)
        ?: resolveNoteDocumentLanguage(
            sanitizeNoteHtml(rawHtml, darkTheme = isDarkTheme, strings = strings),
            systemLocale
        )

    val notePalette = resolveNotePalette(isDarkTheme)
    val bg = notePalette.backgroundColorCss(usePaperBackground)
    val textPrimary = notePalette.textPrimaryCss
    val textSecondary = notePalette.textSecondaryCss
    val accent = notePalette.accentCss
    val border = notePalette.borderCss
    val quoteBg = notePalette.quoteBackgroundCss
    val codeBg = notePalette.codeBackgroundCss
    val tableHeaderBg = notePalette.tableHeaderBackgroundCss
    val markBg = notePalette.markBackgroundCss
    val markColor = notePalette.markTextCss

    val baseFontSize = if (isCompactPreview) "14.5px" else "16px"
    val bodyPadding = if (isCompactPreview) "12px 14px 16px 14px" else "22px 22px 48px 22px"
    val maxWidthRule = if (isCompactPreview) "100%" else "720px"
    val viewportMeta = if (isCompactPreview) {
        "width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no"
    } else {
        "width=device-width, initial-scale=1.0, minimum-scale=0.8, maximum-scale=3.0, user-scalable=yes"
    }
    val prefix = editorialDocumentPrefixRaw(
        languageTag,
        viewportMeta,
        bg,
        textPrimary,
        textSecondary,
        accent,
        border,
        quoteBg,
        codeBg,
        tableHeaderBg,
        markBg,
        markColor,
        baseFontSize,
        bodyPadding,
        maxWidthRule
    )

    // Empty note fast path: no sanitize/localize passes, just the localized placeholder; the
    // language tag already came from "" + systemLocale above.
    if (rawHtml.isEmpty()) {
        val body = strings[R.string.reader_note_web_view_empty_note_html]
        val out = StringBuilder(prefix.length + body.length + EDITORIAL_DOCUMENT_SUFFIX_RAW.length)
        out.append(prefix).append(body).append(EDITORIAL_DOCUMENT_SUFFIX_RAW)
        trimIndentInPlace(out)
        return out.toString()
    }

    // Every non-empty note first runs an exact counting pass through the same sanitizer,
    // localizer, fallback flag and limits as the write pass below (no base64 encoding), so the
    // single write builder is allocated at the exact body character count.
    val measure = measureEditorialBodyChars(
        rawHtml = rawHtml,
        darkTheme = isDarkTheme,
        strings = strings,
        inlineImages = inlineImages,
        imageLimits = imageLimits
    )
    // Blank fast path: the counting pass already proved there is no visible body text, so write
    // the placeholder directly instead of materializing the whitespace body.
    val placeholderText: String? = if (!measure.hasNonWhitespace) {
        strings[R.string.reader_note_web_view_empty_note_html]
    } else {
        null
    }
    val bodyCapacity: Long = placeholderText?.length?.toLong() ?: measure.chars
    val total = saturatingAdd(
        prefix.length.toLong(),
        saturatingAdd(bodyCapacity, EDITORIAL_DOCUMENT_SUFFIX_RAW.length.toLong())
    ).coerceIn(16L, Int.MAX_VALUE - 8L)
    val out = StringBuilder(total.toInt())
    out.append(prefix)
    val bodyStart = out.length
    if (placeholderText != null) {
        out.append(placeholderText)
    } else {
        // Write pass: the only base64 encoding happens here; capacity comes from the exact
        // counting pass over the same sanitizer semantics (measure.chars == body write length).
        val localizer = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(out), strings)
        sanitizeNoteHtmlWithImagesInto(
            output = localizer,
            rawHtml = rawHtml,
            darkTheme = isDarkTheme,
            strings = strings,
            inlineImages = inlineImages,
            imageLimits = imageLimits,
            emitImageFallbacks = true
        )
        localizer.flush()
        // Defensive re-check of the legacy `ifBlank { placeholder }` semantics with the same
        // Kotlin whitespace set as String.isBlank().
        if (isKotlinBlankRange(out, bodyStart, out.length)) {
            out.setLength(bodyStart)
            out.append(strings[R.string.reader_note_web_view_empty_note_html])
        }
    }
    out.append(EDITORIAL_DOCUMENT_SUFFIX_RAW)
    trimIndentInPlace(out)
    return out.toString()
}

private fun editorialDocumentPrefixRaw(
    languageTag: String,
    viewportMeta: String,
    bg: String,
    textPrimary: String,
    textSecondary: String,
    accent: String,
    border: String,
    quoteBg: String,
    codeBg: String,
    tableHeaderBg: String,
    markBg: String,
    markColor: String,
    baseFontSize: String,
    bodyPadding: String,
    maxWidthRule: String
): String = """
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
                .zoterood-note-image-fallback {
                    display: inline-block;
                    max-width: 100%;
                    margin: 0.6em 0;
                    padding: 0.35em 0.65em;
                    border: 1px dashed $border;
                    border-radius: 8px;
                    background-color: $quoteBg;
                    color: $textSecondary;
                    font-size: 0.92em;
                    line-height: 1.5;
                    vertical-align: middle;
                    overflow-wrap: break-word;
                    word-break: break-word;
                }
                .zoterood-note-image-fallback > img {
                    display: none;
                }
                .zoterood-note-image-fallback-alt {
                    color: $textPrimary;
                    margin-right: 0.4em;
                }
                .zoterood-note-image-fallback-label {
                    color: $textSecondary;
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
            <div class="editorial-root">"""
