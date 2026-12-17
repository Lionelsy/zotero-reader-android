package io.github.lionelsy.zoteroreader.ui.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Runs one configuration-backup action in a host-owned scope while publishing whether it is busy.
 * The gate admits only one action at a time and is released however the action ends.
 */
internal class ConfigBackupActionRunner(
    private val scope: CoroutineScope,
    private val gate: ConfigBackupActionGate = ConfigBackupActionGate()
) {
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun launch(action: suspend () -> Unit) {
        scope.launch {
            if (!gate.enter()) return@launch
            _busy.value = true
            try {
                action()
            } finally {
                gate.leave()
                _busy.value = false
            }
        }
    }
}
