package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/** Identity deciding continue-reading validity; page/title/edition/timestamp deliberately excluded. */
internal data class ContinueReadingTarget(
    val itemKey: String,
    val attachmentKey: String
)

internal fun ContinueReadingSession.continueReadingTarget(): ContinueReadingTarget =
    ContinueReadingTarget(itemKey = itemKey, attachmentKey = attachmentKey)

/** Whether a `false` for [resultTarget] may clear [currentSession]: identity only, never page/timestamp. */
internal fun shouldClearContinueReadingValidity(
    resultTarget: ContinueReadingTarget?,
    currentSession: ContinueReadingSession?
): Boolean {
    if (resultTarget == null || currentSession == null) return false
    return currentSession.itemKey == resultTarget.itemKey &&
        currentSession.attachmentKey == resultTarget.attachmentKey
}

/**
 * Maps records to [ContinueReadingTarget], keeps identity changes only, and observes the latest
 * target. A null session is its own `null to true` state (never filtered out): it cancels the
 * active observation, and a target that returns afterwards is observed from scratch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun continueReadingValidityEvents(
    sessions: Flow<ContinueReadingSession?>,
    observeLive: (ContinueReadingTarget) -> Flow<Boolean>
): Flow<Pair<ContinueReadingTarget?, Boolean>> =
    sessions
        .map { it?.continueReadingTarget() }
        .distinctUntilChanged()
        .flatMapLatest { target ->
            val liveFlow: Flow<Boolean> = if (target == null) {
                flowOf(true)
            } else {
                observeLive(target)
            }
            liveFlow.map { live -> target to live }
        }

/**
 * Clears via [onClear] only for a `false` matching the current identity. Collect on the main
 * dispatcher without `flowOn`/`buffer`/coalescing so the check and clear are one atomic step.
 */
internal fun continueReadingValidityPipeline(
    sessions: Flow<ContinueReadingSession?>,
    observeLive: (ContinueReadingTarget) -> Flow<Boolean>,
    currentSession: () -> ContinueReadingSession?,
    onClear: (ContinueReadingTarget) -> Unit
): Flow<Unit> =
    continueReadingValidityEvents(sessions, observeLive)
        .onEach { (target, live) ->
            if (!live && target != null &&
                shouldClearContinueReadingValidity(target, currentSession())
            ) {
                onClear(target)
            }
        }
        .map { Unit }

/** Production wiring: liveness comes from the lightweight `EXISTS` query, never full core details. */
internal fun continueReadingValidityUpdates(
    dao: LibraryDao,
    sessions: Flow<ContinueReadingSession?>,
    currentSession: () -> ContinueReadingSession?,
    onClear: (ContinueReadingTarget) -> Unit
): Flow<Unit> = continueReadingValidityPipeline(
    sessions = sessions,
    observeLive = { target ->
        dao.observeContinueReadingTargetLive(target.itemKey, target.attachmentKey)
    },
    currentSession = currentSession,
    onClear = onClear
)
