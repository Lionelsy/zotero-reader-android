package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure in-memory multi-select state for the library list. Lives beside [LibraryUiPointers] so
 * filter changes, account switches and clear-all reset it together with the other library pointers.
 */
class ListSelectionController {
    private val _selectionMode = MutableStateFlow(false)
    val selectionMode: StateFlow<Boolean> = _selectionMode.asStateFlow()

    private val _selectedItemKeys = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemKeys: StateFlow<Set<String>> = _selectedItemKeys.asStateFlow()

    fun enterSelection(initialItemKey: String? = null) {
        _selectionMode.value = true
        val initial = initialItemKey?.takeIf { it.isNotBlank() }
        _selectedItemKeys.value = if (initial != null) setOf(initial) else emptySet()
    }

    fun toggle(itemKey: String) {
        if (!_selectionMode.value || itemKey.isBlank()) return
        val current = _selectedItemKeys.value
        _selectedItemKeys.value = if (itemKey in current) current - itemKey else current + itemKey
    }

    /** Selects all visible rows unless every visible row is already selected, then deselects them. */
    fun toggleAllVisible(visibleItemKeys: Collection<String>) {
        if (!_selectionMode.value) return
        val visible = visibleItemKeys.filter { it.isNotBlank() }.toCollection(LinkedHashSet())
        if (visible.isEmpty()) return
        val current = _selectedItemKeys.value
        _selectedItemKeys.value = if (current.containsAll(visible)) {
            current - visible
        } else {
            current + visible
        }
    }

    fun selectAll(itemKeys: Collection<String>) {
        if (!_selectionMode.value) return
        _selectedItemKeys.value = itemKeys.filter { it.isNotBlank() }.toCollection(LinkedHashSet())
    }

    fun exit() {
        _selectionMode.value = false
        _selectedItemKeys.value = emptySet()
    }

    /** Filter/search/navigation changes clear the selection and leave selection mode. */
    fun clear() = exit()

    /** Account switch, clear-all and config import. */
    fun reset() = exit()
}
