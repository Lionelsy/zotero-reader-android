package io.github.lionelsy.zoteroreader.data.onedrive

import androidx.annotation.StringRes
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Canonical comparison key for local-mirror paths. Only `trim()` and the `content://` scheme
 * case are normalized; authority, path, query and percent-encoding stay byte-exact so two
 * different OS SAF grants are never claimed to be the same tree. Comparison only: take/release
 * calls keep the trimmed original string (scheme case preserved).
 */
internal fun normalizeLocalMirrorPathForComparison(path: String): String {
    val trimmed = path.trim()
    return if (trimmed.startsWith("content://", ignoreCase = true)) {
        "content://" + trimmed.substring("content://".length)
    } else {
        trimmed
    }
}

/** True when both paths name the same folder under [normalizeLocalMirrorPathForComparison]. */
internal fun sameLocalMirrorPath(a: String, b: String): Boolean =
    normalizeLocalMirrorPathForComparison(a) == normalizeLocalMirrorPathForComparison(b)

/**
 * Pure classification for [OneDriveFileManager.checkLocalMirrorStatus]'s collected OS facts.
 *
 * A folder counts as connected only when the real probe succeeded: for a SAF tree the persisted
 * read grant must exist and the tree root must be queryable, and for a direct path the directory
 * must exist, be a directory and be readable. The Android layer only gathers those facts.
 */
internal fun classifyLocalMirrorStatus(
    mirrorPath: String,
    safUriParseOk: Boolean = false,
    safDisplayLabel: String? = null,
    hasPersistedReadGrant: Boolean = false,
    treeRootQueryable: Boolean = false,
    directExists: Boolean = false,
    directIsDirectory: Boolean = false,
    directCanRead: Boolean = false
): LocalMirrorStatus {
    val trimmed = mirrorPath.trim()
    if (trimmed.isEmpty()) return LocalMirrorStatus.Disabled
    if (trimmed.startsWith("content://", ignoreCase = true)) {
        if (!safUriParseOk) return LocalMirrorStatus.SafPermissionRevoked(trimmed)
        val displayLabel = safDisplayLabel ?: trimmed
        if (!hasPersistedReadGrant) {
            return LocalMirrorStatus.SafPermissionRevoked(displayLabel)
        }
        return if (treeRootQueryable) {
            LocalMirrorStatus.SafAccessible(displayLabel)
        } else {
            LocalMirrorStatus.SafUnavailable(displayLabel)
        }
    }
    return if (directExists && directIsDirectory && directCanRead) {
        LocalMirrorStatus.DirectAccessible(trimmed)
    } else {
        LocalMirrorStatus.DirectUnreadable(trimmed)
    }
}

/** Which snackbar (if any) a local-mirror update shows; only one line is ever emitted. */
internal sealed interface LocalMirrorUpdateSnackbar {
    data class Connected(@StringRes val messageRes: Int) : LocalMirrorUpdateSnackbar

    data class Rejected(
        val message: String,
        @StringRes val actionLabelRes: Int,
        val status: LocalMirrorStatus
    ) : LocalMirrorUpdateSnackbar

    data class Disabled(@StringRes val messageRes: Int) : LocalMirrorUpdateSnackbar
}

/**
 * What [MainViewModel.updateLocalMirrorPath] applies once a probe has been decided.
 *
 * Only a [LocalMirrorUpdateOutcome.Connected] may persist the trimmed path and show "已连接";
 * a rejected probe leaves the previous configuration in place and carries its recoverable
 * message. [releasePreviousPath] is set only when a changed SAF tree replaced an older granted
 * tree.
 */
internal data class LocalMirrorUpdatePlan(
    val persistedPath: String?,
    val releasePreviousPath: String?,
    val snackbar: LocalMirrorUpdateSnackbar
)

internal fun planLocalMirrorUpdate(
    outcome: LocalMirrorUpdateOutcome,
    requestedPath: String,
    previousPath: String
): LocalMirrorUpdatePlan {
    val trimmed = requestedPath.trim()
    return when (outcome) {
        is LocalMirrorUpdateOutcome.Connected -> LocalMirrorUpdatePlan(
            persistedPath = trimmed,
            releasePreviousPath = localMirrorGrantToTake(previousPath)?.takeIf {
                !sameLocalMirrorPath(it, trimmed)
            },
            snackbar = LocalMirrorUpdateSnackbar.Connected(R.string.viewmodel_local_folder_connected)
        )
        is LocalMirrorUpdateOutcome.Rejected -> LocalMirrorUpdatePlan(
            persistedPath = null,
            releasePreviousPath = null,
            snackbar = LocalMirrorUpdateSnackbar.Rejected(
                message = outcome.message,
                actionLabelRes = R.string.viewmodel_action_reselect_folder,
                status = outcome.status
            )
        )
        LocalMirrorUpdateOutcome.Disabled -> LocalMirrorUpdatePlan(
            persistedPath = "",
            releasePreviousPath = null,
            snackbar = LocalMirrorUpdateSnackbar.Disabled(R.string.viewmodel_local_folder_disabled_cleared)
        )
    }
}

/** What clearing the configured path does: release the old SAF grant, persist empty, say so. */
internal data class LocalMirrorClearPlan(
    val persistedPath: String,
    val releaseSafPath: String?,
    @StringRes val snackbarRes: Int
)

internal fun planLocalMirrorClear(previousPath: String): LocalMirrorClearPlan =
    LocalMirrorClearPlan(
        persistedPath = "",
        releaseSafPath = previousPath.takeIf { it.startsWith("content://", ignoreCase = true) },
        snackbarRes = R.string.viewmodel_local_folder_disabled
    )

/**
 * Latest-probe token shared by [MainViewModel.updateLocalMirrorPath] and its status refresh.
 * A decision for an older pick is stale; a wipe during the probe aborts and releases the grant.
 * Each generation records the normalized path of the pick that started it; a no-arg [begin]
 * (status refresh / existing tests) advances the generation without protecting any URI.
 */
internal sealed interface LocalMirrorProbeDecision {
    data object Apply : LocalMirrorProbeDecision
    data object Stale : LocalMirrorProbeDecision
    data object AbortAndRelease : LocalMirrorProbeDecision
}

internal class LocalMirrorProbeGate {
    private data class State(val generation: Long, val requestPath: String?)

    private val state = AtomicReference(State(generation = 0L, requestPath = null))

    /** Advances the generation without registering a protected request path (status refresh). */
    fun begin(): Long = advance(null)

    /** Advances the generation and records the normalized path of this pick as the latest request. */
    fun begin(requestedPath: String): Long =
        advance(normalizeLocalMirrorPathForComparison(requestedPath))

    fun current(): Long = state.get().generation

    /** The normalized path of the latest generation, or null when it was a no-path generation. */
    fun latestRequestPath(): String? = state.get().requestPath

    /**
     * The newer generation's request path, or null when [updateId] is still the latest generation:
     * a probe that is still the latest request must never use itself to protect its own grant.
     */
    fun latestRequestPathIfNewerThan(updateId: Long): String? =
        state.get().let { snapshot ->
            if (snapshot.generation != updateId) snapshot.requestPath else null
        }

    private fun advance(requestPath: String?): Long {
        while (true) {
            val previous = state.get()
            val next = State(generation = previous.generation + 1L, requestPath = requestPath)
            if (state.compareAndSet(previous, next)) return next.generation
        }
    }

    fun applyDecision(updateId: Long, clearing: Boolean): LocalMirrorProbeDecision = when {
        state.get().generation != updateId -> LocalMirrorProbeDecision.Stale
        clearing -> LocalMirrorProbeDecision.AbortAndRelease
        else -> LocalMirrorProbeDecision.Apply
    }

    fun applyDecision(updateId: Long, clearing: () -> Boolean): LocalMirrorProbeDecision = when {
        state.get().generation != updateId -> LocalMirrorProbeDecision.Stale
        clearing() -> LocalMirrorProbeDecision.AbortAndRelease
        else -> LocalMirrorProbeDecision.Apply
    }
}

internal sealed interface LocalMirrorProbeOutcome {
    data object Superseded : LocalMirrorProbeOutcome
    data object AbortedForClear : LocalMirrorProbeOutcome
    data class Decided(val plan: LocalMirrorUpdatePlan) : LocalMirrorProbeOutcome
}

/**
 * The trimmed SAF tree path that needs a persistable read grant before probing, or null for a
 * blank path or a directly readable folder path.
 */
internal fun localMirrorGrantToTake(requestedPath: String): String? {
    val trimmed = requestedPath.trim()
    return trimmed.takeIf { it.startsWith("content://", ignoreCase = true) }
}

/**
 * The grant a rejected, superseded, failed or aborted pick gives back: the one just taken for
 * its SAF tree unless [previousPath], live [configuredPath], or a same-URI [newerRequestPath]
 * still owns it. A newer pick for a different URI does not protect the old grant; a direct or
 * blank path has none to release. Returns the trimmed original (scheme case preserved).
 */
internal fun rejectedSafGrantToRelease(
    requestedPath: String,
    previousPath: String,
    configuredPath: String = previousPath,
    newerRequestPath: String? = null
): String? {
    val trimmed = requestedPath.trim()
    val normalized = normalizeLocalMirrorPathForComparison(trimmed)
    return trimmed.takeIf {
        trimmed.startsWith("content://", ignoreCase = true) &&
            normalized != normalizeLocalMirrorPathForComparison(previousPath) &&
            normalized != normalizeLocalMirrorPathForComparison(configuredPath) &&
            (newerRequestPath == null ||
                normalized != normalizeLocalMirrorPathForComparison(newerRequestPath))
    }
}

/**
 * Runs one local-mirror probe: probe readability, then stale/clearing guards before deciding.
 * A superseded pick or a wipe never produces a persistence plan; the caller takes the SAF grant
 * synchronously first, so a wipe cannot outrun it. A pick that does not become the configured
 * folder gives its just-taken grant back unless the shared URI is still owned by the configured
 * folder ([configuredPath], read live, defaulting to start-time [previousPath]) or by a newer
 * pick for the same tree ([LocalMirrorProbeGate.latestRequestPathIfNewerThan]); this covers
 * superseded, failed/cancelled and clearing-aborted probes. A rejected latest request passes
 * `newerRequestPath = null` so it cannot protect itself; configured-folder protection still applies.
 */
internal suspend fun probeLocalMirrorUpdate(
    gate: LocalMirrorProbeGate,
    updateId: Long,
    requestedPath: String,
    previousPath: String,
    probeStatus: suspend (String) -> LocalMirrorStatus,
    releaseSafGrant: suspend (String) -> Unit,
    isClearing: () -> Boolean,
    strings: AppStrings,
    configuredPath: () -> String = { previousPath }
): LocalMirrorProbeOutcome {
    val trimmed = requestedPath.trim()
    val status = try {
        probeStatus(trimmed)
    } catch (t: Throwable) {
        releaseChangedSafPick(
            requestedPath = trimmed,
            previousPath = previousPath,
            configuredPath = configuredPath(),
            newerRequestPath = gate.latestRequestPathIfNewerThan(updateId),
            releaseSafGrant = releaseSafGrant,
            onCancelled = t is CancellationException
        )
        throw t
    }
    // A newer pick/clear superseded this one while the probe was running; the gate checks that
    // before reading the clearing state, exactly as the original guard order did.
    val decision = gate.applyDecision(updateId, isClearing)
    return when (decision) {
        LocalMirrorProbeDecision.Stale -> {
            releaseChangedSafPick(
                requestedPath = trimmed,
                previousPath = previousPath,
                configuredPath = configuredPath(),
                newerRequestPath = gate.latestRequestPathIfNewerThan(updateId),
                releaseSafGrant = releaseSafGrant,
                onCancelled = false
            )
            LocalMirrorProbeOutcome.Superseded
        }
        LocalMirrorProbeDecision.AbortAndRelease -> {
            // A wipe must not release a URI that a newer pick or the current configuration owns;
            // the same ownership rule as the stale and rejected paths applies here.
            releaseChangedSafPick(
                requestedPath = trimmed,
                previousPath = previousPath,
                configuredPath = configuredPath(),
                newerRequestPath = gate.latestRequestPathIfNewerThan(updateId),
                releaseSafGrant = releaseSafGrant,
                onCancelled = false
            )
            LocalMirrorProbeOutcome.AbortedForClear
        }
        LocalMirrorProbeDecision.Apply -> {
            val outcome = decideLocalMirrorUpdate(trimmed, status, strings)
            if (outcome is LocalMirrorUpdateOutcome.Rejected) {
                // This probe is still the latest request and cannot protect itself through
                // `newerRequestPath`; only the configured folder keeps its live grant.
                rejectedSafGrantToRelease(
                    requestedPath = trimmed,
                    previousPath = previousPath,
                    configuredPath = configuredPath(),
                    newerRequestPath = null
                )?.let { releaseSafGrant(it) }
            }
            LocalMirrorProbeOutcome.Decided(
                planLocalMirrorUpdate(
                    outcome = outcome,
                    requestedPath = trimmed,
                    previousPath = previousPath
                )
            )
        }
    }
}

private suspend fun releaseChangedSafPick(
    requestedPath: String,
    previousPath: String,
    configuredPath: String,
    newerRequestPath: String?,
    releaseSafGrant: suspend (String) -> Unit,
    onCancelled: Boolean
) {
    val grant = rejectedSafGrantToRelease(
        requestedPath = requestedPath,
        previousPath = previousPath,
        configuredPath = configuredPath,
        newerRequestPath = newerRequestPath
    ) ?: return
    if (onCancelled) {
        withContext(NonCancellable) { releaseSafGrant(grant) }
    } else {
        releaseSafGrant(grant)
    }
}
