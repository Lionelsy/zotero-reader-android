package io.github.lionelsy.zoteroreader.ui.settings

/** Settings actions that must ask for a second confirmation before they run. */
enum class SettingsConfirmationAction {
    REFETCH_ALL,
    SIGN_OUT_ONEDRIVE
}

/**
 * Pending confirmation for the two settings actions that are easy to start by mistake. The state
 * is immutable so the decision can run on the JVM: [request] only opens the dialog, [cancel]
 * leaves without an action, and [confirmAndRun] clears the pending action before invoking exactly
 * the matching callback once. A blocked dialog (`enabled == false`, e.g. while a sync runs) stays
 * pending and invokes nothing.
 */
data class SettingsConfirmationState(
    val pending: SettingsConfirmationAction? = null
) {
    fun request(action: SettingsConfirmationAction): SettingsConfirmationState =
        copy(pending = action)

    fun cancel(): SettingsConfirmationState = copy(pending = null)

    fun confirmAndRun(
        enabled: Boolean,
        onRefetchAll: () -> Unit,
        onSignOutOneDrive: () -> Unit
    ): SettingsConfirmationState {
        val action = pending ?: return this
        if (!enabled) return this
        val next = copy(pending = null)
        when (action) {
            SettingsConfirmationAction.REFETCH_ALL -> onRefetchAll()
            SettingsConfirmationAction.SIGN_OUT_ONEDRIVE -> onSignOutOneDrive()
        }
        return next
    }
}
