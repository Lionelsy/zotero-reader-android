package io.github.lionelsy.zoteroreader.sync.transfer

/**
 * Decides when [AutoSyncCoordinator] hears that the app came back to or left the foreground.
 *
 * The coordinator is created lazily and building it touches preferences, Keystore and the sync
 * graph, so it must stay untouched until startup has armed auto-sync. Before that it cannot own a
 * pending trigger, so there is nothing to cancel when the app leaves the foreground. The state
 * machine used to live inline in the application class; it is free of Android and coroutine types
 * so the transitions can be unit-tested on the JVM.
 *
 * All methods are called from the main thread only.
 */
internal class AutoSyncForegroundLifecycle(
    private val onAppForegrounded: () -> Unit,
    private val cancelPendingAutoSync: () -> Unit
) {
    /**
     * Starts true. A start that is not a configuration change turns it false when it takes the
     * started-activity count from 0 to 1, and a stop that is not a configuration change turns it
     * back to true when it takes the count to 0. Nothing else moves it: through a configuration
     * change it keeps its value between the old activity stopping and the new one starting.
     */
    var appInBackground: Boolean = true
        private set
    private var startedActivityCount = 0
    private var autoSyncArmed = false
    private var pendingForegroundTrigger = false

    fun onActivityStarted(isChangingConfigurations: Boolean) {
        startedActivityCount++
        if (startedActivityCount == 1 && appInBackground && !isChangingConfigurations) {
            appInBackground = false
            triggerAutoSyncOnForeground()
        }
    }

    fun onActivityStopped(isChangingConfigurations: Boolean) {
        if (startedActivityCount > 0) startedActivityCount--
        if (startedActivityCount == 0 && !appInBackground && !isChangingConfigurations) {
            appInBackground = true
            pendingForegroundTrigger = false
            // Only an armed coordinator can own a pending trigger, and only an armed one may be
            // built: reading it before startup is ready would drag its whole dependency graph
            // onto the main thread while the app is going to the background.
            if (autoSyncArmed) cancelPendingAutoSync()
        }
    }

    /**
     * Called once the startup runtime and settings snapshot are ready; releases a deferred
     * first-foreground auto-sync trigger.
     */
    fun onAppStartupReadyForAutoSync() {
        autoSyncArmed = true
        if (pendingForegroundTrigger && !appInBackground) {
            pendingForegroundTrigger = false
            onAppForegrounded()
        }
    }

    private fun triggerAutoSyncOnForeground() {
        if (!autoSyncArmed) {
            pendingForegroundTrigger = true
            return
        }
        onAppForegrounded()
    }
}
