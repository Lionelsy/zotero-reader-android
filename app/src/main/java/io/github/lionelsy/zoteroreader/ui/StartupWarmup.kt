package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.BuildConfig
import io.github.lionelsy.zoteroreader.data.onedrive.OrphanPartSweeper
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.util.AndroidPerfTraceBackend
import io.github.lionelsy.zoteroreader.util.PerfTraceBackend
import io.github.lionelsy.zoteroreader.util.traceWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * A lazy preference holder whose one-time initialization runs inside the `app.warmup.prefs` trace
 * section. Wrapping the lazy itself, instead of only the warm-up coroutine, means whichever
 * cold-start path touches preferences first still records the real AppPreferences/Keystore
 * initialization time instead of a later near-zero cache hit.
 */
internal fun <T> tracedPrefsLazy(
    isDebugBuild: Boolean = BuildConfig.DEBUG,
    backend: PerfTraceBackend = AndroidPerfTraceBackend,
    initializer: () -> T
): Lazy<T> = lazy {
    traceWith("app.warmup.prefs", isDebugBuild, backend) { initializer() }
}

/**
 * Launches the startup `.part` sweep. The service provider is evaluated inside the launched
 * coroutine so the lazy service graph is never forced on the caller's thread before the launch.
 */
internal fun launchOrphanPartSweep(
    scope: CoroutineScope,
    files: () -> OneDriveFileService,
    onFailure: (Throwable) -> Unit
) {
    scope.launch {
        runCatching { (files() as? OrphanPartSweeper)?.sweepOrphanPartFiles() }
            .onFailure(onFailure)
    }
}
