package io.github.lionelsy.zoteroreader.ui.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class SettingsFocusScrollTarget { ZOTERO_KEY, ONEDRIVE }

internal data class SettingsFocusScroll(
    val target: SettingsFocusScrollTarget,
    val scrollIndex: Int
)

/**
 * Decides what the initial Settings focus request must do, or null when nothing should happen.
 *
 * The crash banner shifts every card index, so no scroll/focus may run before the crash report
 * has loaded. A consumed request (NONE) is no request at all.
 */
internal fun settingsFocusScroll(
    focus: SettingsFocus,
    crashReportLoaded: Boolean,
    hasCrashReport: Boolean
): SettingsFocusScroll? {
    if (!crashReportLoaded) return null
    return when (focus) {
        SettingsFocus.NONE -> null
        SettingsFocus.ZOTERO_KEY -> SettingsFocusScroll(
            target = SettingsFocusScrollTarget.ZOTERO_KEY,
            scrollIndex = if (hasCrashReport) 1 else 0
        )
        SettingsFocus.ONEDRIVE -> SettingsFocusScroll(
            target = SettingsFocusScrollTarget.ONEDRIVE,
            scrollIndex = if (hasCrashReport) 2 else 1
        )
    }
}

/**
 * State of the one-shot Settings focus request. Consuming clears it, so a rebuilt Settings screen
 * reads NONE and neither scrolls nor steals focus again.
 */
internal class SettingsFocusState {
    private val _focus = MutableStateFlow(SettingsFocus.NONE)
    val focus: StateFlow<SettingsFocus> = _focus.asStateFlow()

    fun openSettingsFor(focus: SettingsFocus) {
        _focus.value = focus
    }

    fun closeSettings() {
        _focus.value = SettingsFocus.NONE
    }

    fun consumeSettingsFocus() {
        _focus.value = SettingsFocus.NONE
    }
}
