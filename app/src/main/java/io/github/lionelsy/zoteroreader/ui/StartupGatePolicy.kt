package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings

internal const val STARTUP_FAILURE_TOPIC = "startup-runtime-failure"
internal enum class StartupSettingsDecision { OPEN, WAIT, SHOW_FAILURE }

internal object StartupGatePolicy {
    fun settingsDecision(deferred: Boolean, settingsLoaded: Boolean, state: StartupRuntimeState): StartupSettingsDecision =
        when {
            state == StartupRuntimeState.FAILED -> StartupSettingsDecision.SHOW_FAILURE
            !deferred || settingsLoaded -> StartupSettingsDecision.OPEN
            else -> StartupSettingsDecision.WAIT
        }

    fun writeBlockReason(
        deferred: Boolean,
        settingsLoaded: Boolean,
        state: StartupRuntimeState,
        isClearing: Boolean,
        configBackupBusy: Boolean,
        strings: AppStrings,
        clearAllNoteUnresolved: Boolean = false
    ): String? = WriteOperationGate.blockReason(
        isClearing = isClearing,
        configBackupBusy = configBackupBusy,
        strings = strings,
        clearAllNoteUnresolved = clearAllNoteUnresolved
    ) ?: when {
        state == StartupRuntimeState.FAILED -> strings[R.string.viewmodel_startup_load_failed]
        deferred && !settingsLoaded -> strings[R.string.startup_ui_preparing]
        else -> null
    }

    fun canMarkSettingsLoaded(settingsArrived: Boolean, ownerBound: Boolean, accountArrived: Boolean,
        isClearing: Boolean, registrationComplete: Boolean, state: StartupRuntimeState): Boolean =
        settingsArrived && ownerBound && accountArrived && !isClearing &&
            registrationComplete && state != StartupRuntimeState.FAILED

    fun startupFailureNotice(message: String, retryLabel: String, onRetry: () -> Unit,
        topic: String = STARTUP_FAILURE_TOPIC): UiSnackbar = UiSnackbar(
        message = message, actionLabel = retryLabel, action = onRetry,
        persistent = true, mustRead = true, topic = topic
    )

    fun canRetryStartup(deferred: Boolean, state: StartupRuntimeState): Boolean =
        deferred && state == StartupRuntimeState.FAILED
}
