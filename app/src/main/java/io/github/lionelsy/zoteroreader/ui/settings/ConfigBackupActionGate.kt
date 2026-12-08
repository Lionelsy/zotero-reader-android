package io.github.lionelsy.zoteroreader.ui.settings

/**
 * Admits one config-backup action at a time.
 *
 * The card's own `working` state belongs to the Settings composition. An Activity rebuild (the
 * app language, dark mode or font size changing) discards that state while the action itself keeps
 * running in the ViewModel scope, so a rebuilt card would be free to start a second import or
 * export next to the one still restoring, and an export could then capture a half-written
 * configuration. The gate lives outside the composition and is what refuses the second action.
 *
 * Used from the main thread only; it is not synchronized.
 */
internal class ConfigBackupActionGate {
    private var taken = false

    /** Takes the gate for one action, or returns false while a previous action is still running. */
    fun enter(): Boolean {
        if (taken) return false
        taken = true
        return true
    }

    /** Frees the gate once the action has ended, whether it succeeded, failed or was cancelled. */
    fun leave() {
        taken = false
    }
}
