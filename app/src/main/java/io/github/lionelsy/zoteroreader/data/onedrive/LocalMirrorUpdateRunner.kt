package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Writer-registry name of one in-flight local-folder probe (clear-all diagnostics/tests). */
internal const val LOCAL_MIRROR_PROBE_WRITER_NAME = "local-mirror-probe"

/**
 * Pure-Kotlin orchestration behind `MainViewModel.updateLocalMirrorPath`.
 *
 * The Android layer only supplies the effect lambdas; the order below is the tested contract:
 *  1. capture [currentEpoch] and [configuredPath], take a probe generation from [gate] before any
 *     suspension;
 *  2. blank path: release the old SAF grant synchronously on the caller's thread ([releaseSafGrantNow]),
 *     persist empty, show disabled, refresh — the synchronous clear branch it replaces;
 *  3. non-blank: take the persistable SAF grant synchronously ([takeSafGrant]) unless the staged
 *     replay already took it ([grantAlreadyTaken]), then register the probe coroutine through
 *     [launchWriter] (production: `launchClearableWriter`, so `ClearAllWriters.stopAll` cancels and
 *     joins it before the wipe);
 *  4. probe through `probeLocalMirrorUpdate`, which owns the updateId/clearing decision and every
 *     ownership-protected grant release for superseded, aborted, rejected and failed picks;
 *  5. guard a decided plan before persisting it (epoch moved or clear running ⇒ silent drop), and
 *     guard again after the previous grant's suspend release and before the snackbar/refresh.
 *
 * A dropped `Connected` plan releases the just-taken grant under the same ownership rule
 * (`rejectedSafGrantToRelease`: never the previous path, the live configured path, or a newer
 * active pick). A dropped `Rejected` plan was already released by the probe under that rule.
 */
internal class LocalMirrorUpdateRunner(
    private val gate: LocalMirrorProbeGate,
    private val currentEpoch: () -> Long,
    private val isStaleEpoch: (Long) -> Boolean,
    private val isClearing: () -> Boolean,
    private val launchWriter: (String, suspend () -> Unit) -> Job,
    private val configuredPath: () -> String,
    private val takeSafGrant: (String) -> Unit,
    private val persistPath: (String) -> Unit,
    private val releasePreviousPath: suspend (String) -> Unit,
    private val releaseSafGrant: suspend (String) -> Unit,
    private val releaseSafGrantNow: (String) -> Unit,
    private val probeStatus: suspend (String) -> LocalMirrorStatus,
    private val emitSnackbar: (LocalMirrorUpdateSnackbar) -> Unit,
    private val refreshStatus: () -> Unit,
    private val strings: AppStrings
) {

    /**
     * Applies a picked folder, or clears the configuration for a blank path. [grantAlreadyTaken]
     * is true only for the start-up replay that took the SAF grant when the pick was staged.
     */
    fun update(mirrorPathOrTreeUri: String, grantAlreadyTaken: Boolean = false) {
        val startedEpoch = currentEpoch()
        val trimmed = mirrorPathOrTreeUri.trim()
        val previous = configuredPath()
        val updateId = gate.begin(trimmed)

        if (trimmed.isEmpty()) {
            val clear = planLocalMirrorClear(previous)
            clear.releaseSafPath?.let(releaseSafGrantNow)
            persistPath(clear.persistedPath)
            emitSnackbar(LocalMirrorUpdateSnackbar.Disabled(clear.snackbarRes))
            refreshStatus()
            return
        }

        if (!grantAlreadyTaken) {
            localMirrorGrantToTake(trimmed)?.let(takeSafGrant)
        }

        launchWriter(LOCAL_MIRROR_PROBE_WRITER_NAME) {
            runProbe(startedEpoch = startedEpoch, updateId = updateId, trimmed = trimmed, previous = previous)
        }
    }

    private suspend fun runProbe(startedEpoch: Long, updateId: Long, trimmed: String, previous: String) {
        val outcome = probeLocalMirrorUpdate(
            gate = gate,
            updateId = updateId,
            requestedPath = trimmed,
            previousPath = previous,
            probeStatus = probeStatus,
            releaseSafGrant = releaseSafGrant,
            isClearing = isClearing,
            strings = strings,
            configuredPath = configuredPath
        )
        when (outcome) {
            LocalMirrorProbeOutcome.Superseded,
            LocalMirrorProbeOutcome.AbortedForClear -> Unit
            is LocalMirrorProbeOutcome.Decided -> {
                val plan = outcome.plan
                if (isStaleEpoch(startedEpoch) || isClearing()) {
                    releaseDetachedPick(plan, trimmed, previous, updateId)
                    return
                }
                plan.persistedPath?.let(persistPath)
                plan.releasePreviousPath?.let { path -> releasePreviousPath(path) }
                // The release above is the only suspension between persisting and announcing:
                // a clear that ran across it must not be followed by "已连接" or a refresh.
                if (isStaleEpoch(startedEpoch) || isClearing()) return
                emitSnackbar(plan.snackbar)
                refreshStatus()
            }
        }
    }

    /**
     * Gives back the grant of a decided Connected plan dropped by the clear/epoch guard. The probe
     * released nothing for it; a Rejected plan already released under the same rule.
     */
    private suspend fun releaseDetachedPick(
        plan: LocalMirrorUpdatePlan,
        requestedPath: String,
        previousPath: String,
        updateId: Long
    ) {
        if (plan.snackbar is LocalMirrorUpdateSnackbar.Rejected) return
        val grant = rejectedSafGrantToRelease(
            requestedPath = requestedPath,
            previousPath = previousPath,
            configuredPath = configuredPath(),
            newerRequestPath = gate.latestRequestPathIfNewerThan(updateId)
        ) ?: return
        withContext(NonCancellable) { releaseSafGrant(grant) }
    }
}
