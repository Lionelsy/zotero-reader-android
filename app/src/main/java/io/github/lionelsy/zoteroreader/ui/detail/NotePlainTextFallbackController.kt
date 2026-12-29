package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal const val NOTE_PLAIN_TEXT_FALLBACK_DEBOUNCE_MILLIS: Long = 80L
internal sealed interface NoteLegacyPlainTextBuildState {
    data object Idle : NoteLegacyPlainTextBuildState
    data object Pending : NoteLegacyPlainTextBuildState
    data class Ready(val text: String) : NoteLegacyPlainTextBuildState
    data object Failed : NoteLegacyPlainTextBuildState
}
internal sealed interface NotePlainTextFallbackViewState {
    data object Pending : NotePlainTextFallbackViewState
    data object Empty : NotePlainTextFallbackViewState
    data class PlainText(val text: String) : NotePlainTextFallbackViewState
    data class PartialPreview(val text: String) : NotePlainTextFallbackViewState
    data class LoadFailed(val canRetry: Boolean) : NotePlainTextFallbackViewState
}

internal suspend fun buildNotePlainTextFallbackForDisplay(
    rawHtml: String,
    strings: AppStrings,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    onOutOfMemory: () -> Unit = { recordNoteRenderOutOfMemory(NoteRenderDegradation.PLAIN_TEXT_FAILED) },
    buildPlainText: (rawHtml: String, strings: AppStrings, checkActive: () -> Unit) -> String =
        { html, strs, check -> htmlToSafePlainTextFallback(html, strs, check) }
): NoteDisplayRenderResult.PlainText {
    // withContext's stack-trace recovery hands the caller a copy of a throwable raised inside the
    // block; remember the original and rethrow it so cancellation and failures propagate unchanged.
    var thrown: Throwable? = null
    return try {
        withContext(dispatcher) {
            val activeContext = currentCoroutineContext()
            val checkActive: () -> Unit = { activeContext.ensureActive() }
            try {
                val text = buildPlainText(rawHtml, strings, checkActive)
                NoteDisplayRenderResult.PlainText(text = text, contentHash = text.hashCode(), failed = false)
            } catch (_: OutOfMemoryError) {
                activeContext.ensureActive()
                bestEffortPlainTextFailedDiagnostic(onOutOfMemory)
                NoteDisplayRenderResult.PlainText(text = "", contentHash = 0, failed = true)
            } catch (error: Throwable) {
                thrown = error
                throw error
            }
        }
    } catch (error: Throwable) {
        val original = thrown
        if (original != null && original !== error) throw original
        throw error
    }
}
private fun bestEffortPlainTextFailedDiagnostic(onOutOfMemory: () -> Unit) {
    try { onOutOfMemory() } catch (_: OutOfMemoryError) { /* best-effort diagnostic */ }
}
internal class NoteLegacyPlainTextBuildController(
    private val debounceMillis: Long = NOTE_PLAIN_TEXT_FALLBACK_DEBOUNCE_MILLIS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val buildPlainText: suspend (rawHtml: String, strings: AppStrings) -> NoteDisplayRenderResult.PlainText =
        { rawHtml, strings ->
            buildNotePlainTextFallbackForDisplay(
                rawHtml = rawHtml,
                strings = strings,
                dispatcher = dispatcher
            )
        }
) {
    private val _state = MutableStateFlow<NoteLegacyPlainTextBuildState>(NoteLegacyPlainTextBuildState.Idle)
    val state: StateFlow<NoteLegacyPlainTextBuildState> = _state.asStateFlow()
    private var activeNoteKey: String? = null
    private var activeJob: Job? = null
    private var generation: Long = 0L

    fun submit(scope: CoroutineScope, noteKey: String, rawHtml: String, strings: AppStrings) {
        activeNoteKey = noteKey
        val token = ++generation
        activeJob?.cancel()
        _state.value = NoteLegacyPlainTextBuildState.Pending
        activeJob = scope.launch {
            try {
                delay(debounceMillis)
                val result = buildPlainText(rawHtml, strings)
                if (token == generation) {
                    _state.value = if (result.failed) NoteLegacyPlainTextBuildState.Failed
                    else NoteLegacyPlainTextBuildState.Ready(result.text)
                }
            } catch (_: OutOfMemoryError) {
                if (token == generation) {
                    bestEffortPlainTextFailedDiagnostic {
                        recordNoteRenderOutOfMemory(NoteRenderDegradation.PLAIN_TEXT_FAILED)
                    }
                    _state.value = NoteLegacyPlainTextBuildState.Failed
                }
            }
        }
    }
    fun reset() {
        generation++
        activeNoteKey = null
        activeJob?.cancel()
        activeJob = null
        _state.value = NoteLegacyPlainTextBuildState.Idle
    }
}

internal data class NoteRenderDegradationFlags(
    val webViewInitFailed: Boolean = false,
    val plainTextPending: Boolean = false,
    val degradedPlainText: String? = null,
    val plainTextFailed: Boolean = false
) {
    val isDegraded: Boolean
        get() = webViewInitFailed || plainTextPending || degradedPlainText != null || plainTextFailed
}

internal fun noteRenderDegradationFlags(
    webViewInitFailed: Boolean,
    plainTextPending: Boolean,
    degradedPlainText: String?,
    plainTextFailed: Boolean
): NoteRenderDegradationFlags = NoteRenderDegradationFlags(
    webViewInitFailed = webViewInitFailed,
    plainTextPending = plainTextPending,
    degradedPlainText = degradedPlainText,
    plainTextFailed = plainTextFailed
)

internal fun noteRenderDegradationFlags(
    renderState: NoteRenderUiState,
    webViewInitFailed: Boolean
): NoteRenderDegradationFlags = noteRenderDegradationFlags(
    webViewInitFailed = webViewInitFailed,
    plainTextPending = renderState.plainTextPending,
    degradedPlainText = renderState.degradedPlainText,
    plainTextFailed = renderState.plainTextFailed
)

internal fun noteRichRenderAllowed(flags: NoteRenderDegradationFlags): Boolean = !flags.isDegraded
internal fun noteImageResolutionAllowed(
    rawMayReferenceImages: Boolean,
    hasImageService: Boolean,
    flags: NoteRenderDegradationFlags
): Boolean = !flags.isDegraded && hasImageService && rawMayReferenceImages

internal suspend fun resolveNoteInlineImagesForView(
    rawHtml: String,
    rawMayReferenceImages: Boolean,
    imageService: NoteImageLocalService?,
    strings: AppStrings,
    flags: NoteRenderDegradationFlags,
    session: NoteRenderSession,
    identity: NoteImageStateIdentity,
    resolver: suspend (String, NoteImageLocalService?, AppStrings) -> NoteResolvedInlineImages =
        { raw, service, strs -> resolveNoteInlineImagesForRender(rawHtml = raw, imageService = service, strings = strs) }
): NoteResolvedInlineImages? {
    if (!noteImageResolutionAllowed(rawMayReferenceImages, imageService != null, flags)) return null
    val resolutionToken = session.beginImageResolution(identity)
    val resolved = resolver(rawHtml, imageService, strings)
    return if (session.isCurrentImageResolution(resolutionToken, identity)) resolved else null
}

internal fun effectiveNoteKeyFor(noteKey: String?, rawHtml: String): String =
    noteKey?.takeIf { it.isNotBlank() } ?: rawHtml

internal fun classifyNotePlainTextFallback(
    rawHtml: String,
    webViewInitFailed: Boolean,
    renderState: NoteRenderUiState,
    legacyState: NoteLegacyPlainTextBuildState,
    retryPlan: NoteWebViewRetryPlan,
    strings: AppStrings
): NotePlainTextFallbackViewState {
    if (renderState.showingPlainText || renderState.plainTextFailed) {
        return when {
            renderState.plainTextPending -> NotePlainTextFallbackViewState.Pending
            renderState.plainTextFailed -> NotePlainTextFallbackViewState.LoadFailed(canRetry = retryPlan.canRetry)
            renderState.degradedPlainText != null ->
                classifyNotePlainTextFallbackBody(rawHtml, renderState.degradedPlainText, strings)
            else -> NotePlainTextFallbackViewState.Pending
        }
    }
    if (webViewInitFailed) {
        return when (legacyState) {
            NoteLegacyPlainTextBuildState.Idle,
            NoteLegacyPlainTextBuildState.Pending -> NotePlainTextFallbackViewState.Pending
            NoteLegacyPlainTextBuildState.Failed ->
                NotePlainTextFallbackViewState.LoadFailed(canRetry = retryPlan.canRetry)
            is NoteLegacyPlainTextBuildState.Ready ->
                classifyNotePlainTextFallbackBody(rawHtml, legacyState.text, strings)
        }
    }
    return NotePlainTextFallbackViewState.Pending
}

internal fun classifyNotePlainTextFallbackBody(
    rawHtml: String,
    plainText: String,
    strings: AppStrings
): NotePlainTextFallbackViewState {
    val partial = noteRawHtmlIsPartiallyPreviewed(rawHtml)
    if (plainText.isBlank() && !partial) return NotePlainTextFallbackViewState.Empty
    if (!partial) return NotePlainTextFallbackViewState.PlainText(plainText)
    val notice = strings[R.string.reader_note_plain_text_partial_preview_notice]
    val text = when {
        plainText.isBlank() -> notice
        plainText.contains(notice) -> plainText
        else -> plainText + "\n\n" + notice
    }
    return NotePlainTextFallbackViewState.PartialPreview(text)
}
