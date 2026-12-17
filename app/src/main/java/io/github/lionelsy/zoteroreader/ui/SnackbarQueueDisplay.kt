package io.github.lionelsy.zoteroreader.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/**
 * Shows the message that should be on screen now in [hostState], and reports it to [onShown] once
 * its display has run to its end (timed out, dismissed, or its action was tapped).
 *
 * Only the time on screen counts. The display runs while the host is at least started: when the
 * app goes to the background it is cancelled and nothing is reported, so the message stays first
 * in the queue and is shown again from the start on return. A recreated host picks up with the
 * message that was on screen for the same reason.
 *
 * [current] is [SnackbarQueue.current]. Collecting it with `collectLatest` ends a display that is
 * still running when the first message changes under it (a must-read report took its place, or
 * it was withdrawn).
 *
 * Each message is resolved and timed in [strings] when it is shown, and a change of [strings] (a
 * new configuration or app language) restarts the display so a waiting message follows it.
 */
@Composable
internal fun SnackbarQueueDisplay(
    current: Flow<QueuedSnackbar?>,
    hostState: SnackbarHostState,
    onShown: (Long) -> Unit,
    strings: AppStrings
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val reportShown by rememberUpdatedState(onShown)
    LaunchedEffect(current, hostState, lifecycleOwner, strings) {
        current.collectLatest { entry ->
            if (entry == null) return@collectLatest
            val message = entry.snackbar
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val presentation = snackbarPresentation(message, strings)
                val result = hostState.showSnackbar(
                    message = presentation.message,
                    actionLabel = message.actionLabel,
                    // A message that stays until dismissed needs the dismiss button to go away at all.
                    withDismissAction = message.actionLabel != null || message.persistent,
                    duration = when (presentation.timing) {
                        SnackbarTiming.SHORT -> SnackbarDuration.Short
                        SnackbarTiming.LONG -> SnackbarDuration.Long
                        SnackbarTiming.UNTIL_DISMISSED -> SnackbarDuration.Indefinite
                    }
                )
                reportShown(entry.id)
                if (result == SnackbarResult.ActionPerformed) {
                    message.action?.invoke()
                }
            }
        }
    }
}
