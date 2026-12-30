package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.onedrive.localMirrorGrantToTake
import io.github.lionelsy.zoteroreader.data.onedrive.rejectedSafGrantToRelease
import io.github.lionelsy.zoteroreader.domain.AppStrings

/**
 * Main-thread snapshot for the cold-start staging machine; never reads AppPreferences (unbound:
 * startup-seed path from settings.value.localStorageMirrorPath; bound: live value). [currentEpoch]
 * is MainViewModel.libraryEpoch() ((clearAllEpoch shl 32) | zoteroAccountEpoch); [clearEpoch] is
 * clearAllEpoch alone, separating a clear-all generation change from an account switch. Every
 * drop returns the staged grant through the same configured/newer protection rule.
 */
internal data class LocalMirrorStartupSnapshot(
    val deferred: Boolean,
    val settingsLoaded: Boolean,
    val startupState: StartupRuntimeState,
    val isClearing: Boolean,
    val configBackupBusy: Boolean,
    val currentEpoch: Long,
    val clearEpoch: Long,
    val configuredPath: String,
    val pendingNoteUnresolved: Boolean,
    val startupResumePresent: Boolean
)

internal enum class LocalMirrorStartupDropReason {
    CLEARING, STARTUP_RESUME_CLEAR, CLEAR_EPOCH_CHANGED, ACCOUNT_EPOCH_CHANGED, STARTUP_FAILED
}

internal sealed interface LocalMirrorStartupDecision {
    data class Stage(val path: String, val takeSafGrant: Boolean, val releaseAbandonedPath: String?) : LocalMirrorStartupDecision
    data class Proceed(val path: String, val releaseAbandonedPath: String? = null) : LocalMirrorStartupDecision
    data class Reject(val reason: String, val releaseAbandonedPath: String? = null) : LocalMirrorStartupDecision
    data class DropAndRelease(val droppedPath: String, val releaseSafPath: String?, val reason: LocalMirrorStartupDropReason) : LocalMirrorStartupDecision
    data class Replay(val path: String, val grantTaken: Boolean, val epoch: Long) : LocalMirrorStartupDecision
}

/**
 * Pure state machine for the one cold-start local-mirror pick that may arrive before the deferred
 * startup runtime is bound (the root OpenDocumentTree launcher replays its result on frame one).
 * Main-thread confined, pure Kotlin; every branch is a JVM behaviour test.
 *
 * Entry keeps StartupGatePolicy.writeBlockReason as the single priority source: clearing, an
 * unresolved clear note, config backup busy and FAILED still reject with the exact existing
 * wording. Only when the sole block is deferred && !settingsLoaded (state LOADING or READY, not
 * clearing/pending/backing up) is a non-empty content:// tree URI staged; blank/direct paths keep
 * the preparing reply. A staged entry is dropped (never replayed) on startup failure, observed
 * clearing / owed clear note / active startup-resume clear, clear-epoch change and account-epoch
 * change, in that priority order; every drop returns the staged grant through the same
 * configured/newer protection rule, so a grant taken after a wipe snapshot is never leaked. Only
 * an untainted entry replays once settingsLoaded is true and no config-backup runs (LOADING is
 * legal); a completed startup-resume clear no longer blocks a later pick.
 */
internal class LocalMirrorStartupStaging(private val strings: AppStrings) {
    private var stagedPath: String? = null
    private var stagedEpoch: Long = 0L
    private var stagedClearEpoch: Long = 0L
    private var grantTaken: Boolean = false
    private var clearObserved: Boolean = false

    /** Latest staged URI, or null. */
    internal val pendingPath: String? get() = stagedPath

    /** True when the most recent staged entry observed a clear-all before it was dropped. */
    internal val observedClear: Boolean get() = clearObserved

    fun onPick(rawPath: String, snapshot: LocalMirrorStartupSnapshot): LocalMirrorStartupDecision {
        val trimmed = rawPath.trim()
        val blocked = StartupGatePolicy.writeBlockReason(
            deferred = snapshot.deferred,
            settingsLoaded = snapshot.settingsLoaded,
            state = snapshot.startupState,
            isClearing = snapshot.isClearing,
            configBackupBusy = snapshot.configBackupBusy,
            strings = strings,
            clearAllNoteUnresolved = snapshot.pendingNoteUnresolved
        )
        if (blocked == null) {
            return LocalMirrorStartupDecision.Proceed(
                path = trimmed,
                releaseAbandonedPath = abandonStaged(
                    newerRequestPath = trimmed.takeIf { it.isNotEmpty() },
                    snapshot = snapshot
                )
            )
        }
        val stageable = snapshot.deferred && !snapshot.settingsLoaded &&
            snapshot.startupState != StartupRuntimeState.FAILED &&
            !snapshot.isClearing && !snapshot.configBackupBusy &&
            !snapshot.pendingNoteUnresolved && !snapshot.startupResumePresent &&
            localMirrorGrantToTake(trimmed) != null
        if (stageable) {
            val releaseOld = stagedPath?.let { old ->
                rejectedSafGrantToRelease(
                    requestedPath = old,
                    previousPath = snapshot.configuredPath,
                    configuredPath = snapshot.configuredPath,
                    newerRequestPath = trimmed
                )
            }
            stagedPath = trimmed
            stagedEpoch = snapshot.currentEpoch
            stagedClearEpoch = snapshot.clearEpoch
            grantTaken = localMirrorGrantToTake(trimmed) != null
            clearObserved = false
            return LocalMirrorStartupDecision.Stage(
                path = trimmed,
                takeSafGrant = grantTaken,
                releaseAbandonedPath = releaseOld
            )
        }
        return LocalMirrorStartupDecision.Reject(
            reason = blocked,
            releaseAbandonedPath = dropTaintedStagedForRejection(snapshot)
        )
    }

    fun onLifecycle(snapshot: LocalMirrorStartupSnapshot): LocalMirrorStartupDecision? {
        val path = stagedPath ?: return null
        val reason = dropReason(snapshot)
        if (reason != null) {
            stagedPath = null
            grantTaken = false
            if (reason.isClearRelated) clearObserved = true
            return LocalMirrorStartupDecision.DropAndRelease(
                droppedPath = path,
                releaseSafPath = releaseOnDrop(path, snapshot),
                reason = reason
            )
        }
        if (snapshot.settingsLoaded && !snapshot.configBackupBusy && !clearObserved) {
            val replayEpoch = snapshot.currentEpoch
            val replayGrantTaken = grantTaken
            stagedPath = null
            grantTaken = false
            return LocalMirrorStartupDecision.Replay(
                path = path,
                grantTaken = replayGrantTaken,
                epoch = replayEpoch
            )
        }
        return null
    }

    private fun dropReason(snapshot: LocalMirrorStartupSnapshot): LocalMirrorStartupDropReason? = when {
        snapshot.isClearing -> LocalMirrorStartupDropReason.CLEARING
        snapshot.startupResumePresent -> LocalMirrorStartupDropReason.STARTUP_RESUME_CLEAR
        snapshot.pendingNoteUnresolved -> LocalMirrorStartupDropReason.CLEARING
        snapshot.clearEpoch != stagedClearEpoch -> LocalMirrorStartupDropReason.CLEAR_EPOCH_CHANGED
        snapshot.currentEpoch != stagedEpoch -> LocalMirrorStartupDropReason.ACCOUNT_EPOCH_CHANGED
        snapshot.startupState == StartupRuntimeState.FAILED -> LocalMirrorStartupDropReason.STARTUP_FAILED
        else -> null
    }

    private fun releaseOnDrop(
        path: String,
        snapshot: LocalMirrorStartupSnapshot
    ): String? = rejectedSafGrantToRelease(
        requestedPath = path,
        previousPath = snapshot.configuredPath,
        configuredPath = snapshot.configuredPath,
        newerRequestPath = null
    )

    private fun abandonStaged(newerRequestPath: String?, snapshot: LocalMirrorStartupSnapshot): String? {
        val old = stagedPath ?: return null
        stagedPath = null
        grantTaken = false
        return rejectedSafGrantToRelease(
            requestedPath = old,
            previousPath = snapshot.configuredPath,
            configuredPath = snapshot.configuredPath,
            newerRequestPath = newerRequestPath
        )
    }

    private fun dropTaintedStagedForRejection(snapshot: LocalMirrorStartupSnapshot): String? {
        val path = stagedPath ?: return null
        val reason = dropReason(snapshot) ?: return null
        stagedPath = null
        grantTaken = false
        if (reason.isClearRelated) clearObserved = true
        return releaseOnDrop(path, snapshot)
    }
}

private val LocalMirrorStartupDropReason.isClearRelated: Boolean
    get() = this == LocalMirrorStartupDropReason.CLEARING ||
        this == LocalMirrorStartupDropReason.STARTUP_RESUME_CLEAR ||
        this == LocalMirrorStartupDropReason.CLEAR_EPOCH_CHANGED

/**
 * Applies [LocalMirrorStartupStaging]'s decisions through injected effects so MainViewModel stays
 * thin wiring and the whole entry/replay orchestration is JVM-testable. Effect order: Stage =
 * register the staged URI as the latest probe generation (localFolderProbe.begin(path)), take
 * the new grant, then release the replaced fallback; Proceed = release abandoned
 * then launch standard pick; Reject = release abandoned then emit the exact gate wording;
 * DropAndRelease = release only when the decision carries one (silent); Replay = launch the
 * standard pick with grantAlreadyTaken=true (silent, no take, no message). Main thread only.
 */
internal class LocalMirrorStartupCoordinator(
    strings: AppStrings,
    private val registerSafRequest: (String) -> Unit,
    private val takeSafGrant: (String) -> Unit,
    private val releaseSafGrant: (String) -> Unit,
    private val launchPick: (requestedPath: String, grantAlreadyTaken: Boolean) -> Unit,
    private val emitReject: (String) -> Unit
) {
    private val staging = LocalMirrorStartupStaging(strings)
    internal val pendingPath: String? get() = staging.pendingPath
    internal val observedClear: Boolean get() = staging.observedClear

    fun onPick(rawPath: String, snapshot: LocalMirrorStartupSnapshot): LocalMirrorStartupDecision {
        val decision = staging.onPick(rawPath, snapshot)
        apply(decision)
        return decision
    }

    fun onLifecycle(snapshot: LocalMirrorStartupSnapshot): LocalMirrorStartupDecision? {
        val decision = staging.onLifecycle(snapshot) ?: return null
        apply(decision)
        return decision
    }

    private fun apply(decision: LocalMirrorStartupDecision) {
        when (decision) {
            is LocalMirrorStartupDecision.Stage -> {
                registerSafRequest(decision.path)
                if (decision.takeSafGrant) takeSafGrant(decision.path)
                decision.releaseAbandonedPath?.let(releaseSafGrant)
            }
            is LocalMirrorStartupDecision.Proceed -> {
                decision.releaseAbandonedPath?.let(releaseSafGrant)
                launchPick(decision.path, false)
            }
            is LocalMirrorStartupDecision.Reject -> {
                decision.releaseAbandonedPath?.let(releaseSafGrant)
                emitReject(decision.reason)
            }
            is LocalMirrorStartupDecision.DropAndRelease -> {
                decision.releaseSafPath?.let(releaseSafGrant)
            }
            is LocalMirrorStartupDecision.Replay -> {
                launchPick(decision.path, decision.grantTaken)
            }
        }
    }
}
