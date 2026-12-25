package io.github.lionelsy.zoteroreader.ui

import android.content.ActivityNotFoundException

/** Outcome of starting a system picker activity. Only absence of a handler is a UI state. */
internal sealed interface SystemPickerLaunchResult {
    data object Launched : SystemPickerLaunchResult
    data object NoPickerAvailable : SystemPickerLaunchResult
}

/**
 * Calls [launch] once. Only ActivityNotFoundException (no DocumentsUI/SAF handler) maps to
 * NoPickerAvailable; CancellationException, Error and every other RuntimeException propagate
 * unchanged (no runCatching).
 */
internal fun launchSystemPicker(launch: () -> Unit): SystemPickerLaunchResult =
    try {
        launch()
        SystemPickerLaunchResult.Launched
    } catch (_: ActivityNotFoundException) {
        SystemPickerLaunchResult.NoPickerAvailable
    }
