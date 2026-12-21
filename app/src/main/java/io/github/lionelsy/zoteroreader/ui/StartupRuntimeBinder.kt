package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Starts one deferred startup bind without running [load] on the caller's thread. [start] returns
 * immediately; [load] runs on [ioDispatcher], and [onLoaded] is delivered back in [scope]'s
 * context so the ViewModel can publish its slots on the main dispatcher.
 */
internal class StartupRuntimeBinder<T>(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val load: () -> T,
    private val onLoaded: (Result<T>) -> Unit
) {
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            val result = withContext(ioDispatcher) { runCatching(load) }
            onLoaded(result)
        }
    }
}
