package io.github.lionelsy.zoteroreader.ui.pdf

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * State of the single note body the PDF split pane may hold at any moment.
 *
 * [noteKey] is the summary the user selected; [body] is non-null only after an explicit
 * [PdfSplitNoteBodyController.expand]. Browsing summaries therefore keeps the body count at 0.
 */
data class PdfSplitNoteBodyState<T>(
    val noteKey: String? = null,
    val body: T? = null,
    val isLoading: Boolean = false,
    val loadFailed: Boolean = false
)

/**
 * Owns the on-demand note-body read for the PDF split pane.
 *
 * Invariants requested by the reading-performance contract:
 * - selecting / browsing summaries never calls [loadNote] (0 body reads for a 75-note paper),
 * - [expand] reads exactly the selected note once and caches it in [state],
 * - [collapse] and [reset] (closing the split pane or switching attachments) drop the loaded
 *   body immediately, so at most one full note body is alive at a time,
 * - a late read for a note the user has left cannot overwrite the new selection.
 *
 * The controller is deliberately free of Compose/Android imports so the read-count behaviour can
 * be unit-tested on the JVM.
 */
class PdfSplitNoteBodyController<T>(
    private val loadNote: suspend (noteKey: String) -> T?
) {
    private val _state = MutableStateFlow(PdfSplitNoteBodyState<T>())
    val state: StateFlow<PdfSplitNoteBodyState<T>> = _state.asStateFlow()

    // Bumped by every selection/collapse/reset and every new read; a read may only publish its
    // result while its generation is still current. This also covers collapse -> re-expand of the
    // same note while the first slow read is still in flight.
    private var loadGeneration = 0L

    /** Selects a summary without reading its body; a previously loaded body is dropped. */
    fun select(noteKey: String) {
        if (_state.value.noteKey == noteKey) return
        loadGeneration++
        _state.value = PdfSplitNoteBodyState(noteKey = noteKey)
    }

    /**
     * Reads [noteKey]'s body once. Expanding an already-loaded note is a no-op, so re-tapping the
     * expand button does not queue a second SQLite read.
     */
    suspend fun expand(noteKey: String) {
        val current = _state.value
        // A click queued just before the user picked another note must not read the old body.
        if (current.noteKey != null && current.noteKey != noteKey) return
        if (current.noteKey == noteKey && (current.body != null || current.isLoading)) return

        val generation = ++loadGeneration
        _state.value = PdfSplitNoteBodyState(noteKey = noteKey, isLoading = true)
        val loaded = try {
            loadNote(noteKey)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

        // A collapse, another selection or a newer expand won the race while the read ran.
        if (loadGeneration != generation) return

        _state.value = PdfSplitNoteBodyState(
            noteKey = noteKey,
            body = loaded,
            loadFailed = loaded == null
        )
    }

    /** Drops the body while keeping the summary selected (the "收起正文" action). */
    fun collapse() {
        val current = _state.value
        if (current.body == null && !current.isLoading) return
        loadGeneration++
        _state.value = PdfSplitNoteBodyState(noteKey = current.noteKey)
    }

    /** Drops selection and body (split pane closed, attachment switched or reader closed). */
    fun reset() {
        loadGeneration++
        _state.value = PdfSplitNoteBodyState()
    }
}

/**
 * Owns the one fresh [PdfSplitNoteBodyController] for the split pane's current
 * (attachmentKey, selectedNoteKey, dateModified) key. A key change resets the previous controller
 * (releasing its loaded body) before creating the new one; disposing the pane resets the current
 * controller.
 */
internal class PdfSplitNoteBodySession<T>(
    private val createController: (
        attachmentKey: String,
        selectedNoteKey: String?,
        dateModified: String?
    ) -> PdfSplitNoteBodyController<T>
) {
    private data class Key(
        val attachmentKey: String,
        val selectedNoteKey: String?,
        val dateModified: String?
    )

    private var key: Key? = null
    private var controller: PdfSplitNoteBodyController<T>? = null

    fun controllerFor(
        attachmentKey: String,
        selectedNoteKey: String?,
        dateModified: String?
    ): PdfSplitNoteBodyController<T> {
        val nextKey = Key(attachmentKey, selectedNoteKey, dateModified)
        val current = controller
        if (current != null && key == nextKey) return current
        current?.reset()
        val created = createController(attachmentKey, selectedNoteKey, dateModified)
        key = nextKey
        controller = created
        return created
    }

    fun dispose() {
        controller?.reset()
        controller = null
        key = null
    }
}
