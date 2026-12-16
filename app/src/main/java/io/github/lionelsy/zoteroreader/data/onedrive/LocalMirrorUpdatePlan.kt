package io.github.lionelsy.zoteroreader.data.onedrive

import androidx.annotation.StringRes
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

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
            releasePreviousPath = previousPath.takeIf {
                it != trimmed && it.startsWith("content://", ignoreCase = true)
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
 */
internal sealed interface LocalMirrorProbeDecision {
    data object Apply : LocalMirrorProbeDecision
    data object Stale : LocalMirrorProbeDecision
    data object AbortAndRelease : LocalMirrorProbeDecision
}

internal class LocalMirrorProbeGate {
    private val latest = AtomicLong(0L)

    fun begin(): Long = latest.incrementAndGet()

    fun current(): Long = latest.get()

    fun applyDecision(updateId: Long, clearing: Boolean): LocalMirrorProbeDecision = when {
        latest.get() != updateId -> LocalMirrorProbeDecision.Stale
        clearing -> LocalMirrorProbeDecision.AbortAndRelease
        else -> LocalMirrorProbeDecision.Apply
    }

    fun applyDecision(updateId: Long, clearing: () -> Boolean): LocalMirrorProbeDecision = when {
        latest.get() != updateId -> LocalMirrorProbeDecision.Stale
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
 * The grant a rejected pick must give back: the one just taken for its SAF tree, unless the pick
 * is the folder already configured. Re-picking the configured folder keeps its live grant, and a
 * direct path has no grant to release.
 */
internal fun rejectedSafGrantToRelease(requestedPath: String, previousPath: String): String? {
    val trimmed = requestedPath.trim()
    return trimmed.takeIf {
        it != previousPath.trim() && it.startsWith("content://", ignoreCase = true)
    }
}

/**
 * Runs one local-mirror probe in the required order: probe readability, then check the
 * stale/clearing guards before deciding what to persist. A superseded pick or a wipe during the
 * probe never produces a persistence plan. The caller takes the SAF grant synchronously before
 * launching this probe, so a wipe cannot outrun the grant; any pick that does not become the
 * configured folder releases the grant just taken for it (unless it re-picked the configured
 * folder), including when it is superseded, cleared or fails while probing.
 */
internal suspend fun probeLocalMirrorUpdate(
    gate: LocalMirrorProbeGate,
    updateId: Long,
    requestedPath: String,
    previousPath: String,
    probeStatus: suspend (String) -> LocalMirrorStatus,
    releaseSafGrant: suspend (String) -> Unit,
    isClearing: () -> Boolean,
    strings: AppStrings
): LocalMirrorProbeOutcome {
    val trimmed = requestedPath.trim()
    val status = try {
        probeStatus(trimmed)
    } catch (t: Throwable) {
        releaseChangedSafPick(trimmed, previousPath, releaseSafGrant, onCancelled = t is CancellationException)
        throw t
    }
    // A newer pick/clear superseded this one while the probe was running; the gate checks that
    // before reading the clearing state, exactly as the original guard order did.
    val decision = gate.applyDecision(updateId, isClearing)
    return when (decision) {
        LocalMirrorProbeDecision.Stale -> {
            releaseChangedSafPick(trimmed, previousPath, releaseSafGrant, onCancelled = false)
            LocalMirrorProbeOutcome.Superseded
        }
        LocalMirrorProbeDecision.AbortAndRelease -> {
            releaseSafGrant(trimmed)
            LocalMirrorProbeOutcome.AbortedForClear
        }
        LocalMirrorProbeDecision.Apply -> {
            val outcome = decideLocalMirrorUpdate(trimmed, status, strings)
            if (outcome is LocalMirrorUpdateOutcome.Rejected) {
                rejectedSafGrantToRelease(trimmed, previousPath)?.let { releaseSafGrant(it) }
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
    releaseSafGrant: suspend (String) -> Unit,
    onCancelled: Boolean
) {
    val grant = rejectedSafGrantToRelease(requestedPath, previousPath) ?: return
    if (onCancelled) {
        withContext(NonCancellable) { releaseSafGrant(grant) }
    } else {
        releaseSafGrant(grant)
    }
}
