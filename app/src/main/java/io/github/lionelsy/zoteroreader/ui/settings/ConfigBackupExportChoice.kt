package io.github.lionelsy.zoteroreader.ui.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Dialog-local state of the export progress checkbox. It is not persisted: opening the export
 * dialog starts with the choice on again, and the choice captured at confirmation is kept until
 * the system document picker returns and the export runs from that callback.
 */
internal class ConfigBackupExportChoice(initialIncluded: Boolean = true) {
    private val _included = MutableStateFlow(initialIncluded)
    val includedFlow: StateFlow<Boolean> = _included.asStateFlow()
    val included: Boolean get() = _included.value
    private var pending: Boolean? = null

    fun resetOnOpen() {
        _included.value = true
        pending = null
    }

    fun toggle() {
        _included.value = !_included.value
    }

    fun setIncluded(value: Boolean) {
        _included.value = value
    }

    /** Captures the choice for the pending export before the system picker is launched. */
    fun capturePending() {
        pending = _included.value
    }

    /** Drops a captured pending export choice; the visible checkbox value is untouched. */
    fun clearPending() {
        pending = null
    }

    /** Returns the captured choice once; an export that never confirmed falls back to included. */
    fun consumePending(): Boolean {
        val value = pending ?: true
        pending = null
        return value
    }
}

/** Zero-fills a pending export passphrase buffer and returns null for null-safe state reset. */
internal fun discardPendingExportPassphrase(pending: CharArray?): CharArray? {
    pending?.fill(0.toChar())
    return null
}
