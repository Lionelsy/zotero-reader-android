package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.BuildConfig
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.AndroidPerfTraceBackend
import io.github.lionelsy.zoteroreader.util.PerfTraceBackend
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.traceWith

/** Independent trace section for credential-store readiness, including migration and retries. */
internal const val KEYSTORE_READY_TRACE = "keystore.ready"

/**
 * Result of the startup orchestration: the active store and what Settings needs to describe a
 * launch that could not open the disk store. Never carries credential names or values.
 */
internal data class SecretStoreStartupResult(
    val secretStore: SecretStore,
    val initFailure: AppPreferences.StoreInitFailure? = null,
    val error: String? = null,
    val migrationStatus: LegacyMigrationStatus? = null
)

/**
 * Orchestrates credential-store startup in one injectable place:
 *
 * 1. finish a recorded legacy container wipe ([PendingContainerWipe.KEY]) with the legacy
 *    destroyer, never migrating the old values;
 * 2. finish a recorded new-container wipe ([PendingContainerWipe.NEW_CONTAINER_WIPE_KEY]) with the
 *    new destroyer, before migration or opening anything;
 * 3. snapshot the verified-container marker and whether the legacy container exists before the
 *    migration writes anything (a refused durable commit can still change the in-process value),
 *    then run [LegacySecretMigration.migrate];
 * 4. open the new Android Keystore AES-256-GCM store: on failure reset only the new container file
 *    and its temp sibling (keeping the new master key alias) and try once more; only when both
 *    attempts fail fall back to volatile memory and destroy the new container;
 * 5. when migration did not finish and the legacy container may still be read, stay in memory
 *    with the legacy source intact so the next launch can retry and user clear/sign-out actions
 *    can destroy both containers.
 *
 * Every wait is bounded by [delaysMs] through [SecretInitRetry]; non-fatal diagnostics go through
 * [recordNonFatal] with sanitized throwables that carry only a fixed message and an exception type.
 * The whole startup is traced in [KEYSTORE_READY_TRACE] so Keystore initialization, migration and
 * retries are timed separately from general preference loading.
 */
internal class SecretStoreStartup(
    private val strings: AppStrings,
    private val generalStore: GeneralPrefsStore,
    private val legacyReader: LegacySecretContainerReader,
    private val migrationTarget: SecretMigrationTarget,
    private val legacyDestroyer: () -> ContainerDestruction,
    private val newDestroyer: () -> ContainerDestruction,
    private val resetNewContainerFiles: () -> Boolean,
    private val openNewStore: () -> SecretStore,
    private val legacyArtifactsPresent: () -> Boolean,
    private val delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    private val sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    private val recordNonFatal: (String, Throwable) -> Unit = { label, error ->
        SafeCrashRecorder.recordNonFatal(label, error)
    }
) {

    fun start(): SecretStoreStartupResult =
        startWithTrace(BuildConfig.DEBUG, AndroidPerfTraceBackend)

    internal fun startWithTrace(
        isDebugBuild: Boolean,
        backend: PerfTraceBackend
    ): SecretStoreStartupResult =
        traceWith(KEYSTORE_READY_TRACE, isDebugBuild, backend) { startInternal() }

    private fun startInternal(): SecretStoreStartupResult {
        val retryReporter: (Throwable) -> Unit = { error ->
            recordNonFatal("secret_container_wipe_retry", sanitized(error))
        }
        val legacyWipe = PendingContainerWipe(
            generalStore = generalStore,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = retryReporter,
            recordKey = PendingContainerWipe.KEY
        )
        val newWipe = PendingContainerWipe(
            generalStore = generalStore,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = retryReporter,
            recordKey = PendingContainerWipe.NEW_CONTAINER_WIPE_KEY
        )
        val legacyCleanup = PendingContainerWipe(
            generalStore = generalStore,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = retryReporter,
            recordKey = PendingContainerWipe.LEGACY_CLEANUP_KEY
        )
        // 1. An old release's pending-wipe record belongs to the legacy container alone: destroy
        // it and never migrate what it held. Staying off disk until it is finished keeps the
        // signed-out legacy credentials from coming back. Once the key is gone, leftover files
        // are unreadable residue rather than a container to inspect or migrate.
        var legacyWipeFinished = false
        if (legacyWipe.isRecorded) {
            val legacyWipeUnfinished = legacyWipe.finishBeforeOpening(legacyDestroyer)
            if (legacyWipeUnfinished != null) {
                return pendingWipeFallback(
                    unfinished = legacyWipeUnfinished,
                    deleteDiskContainer = { legacyWipe.recorded(legacyDestroyer) },
                    hook = null,
                    coversActiveContainer = false
                )
            }
            legacyWipeFinished = true
        }
        val effectiveLegacyReader: LegacySecretContainerReader = if (legacyWipeFinished) {
            WipedLegacyReader(legacyReader)
        } else {
            legacyReader
        }
        val legacyReadableContainerPresent: () -> Boolean = {
            try {
                effectiveLegacyReader.readableArtifactsPresent()
            } catch (_: Throwable) {
                // Unknown readability is treated conservatively as a readable container.
                true
            }
        }
        val coordinator = LegacySecretCleanupCoordinator(
            generalStore = generalStore,
            destroyLegacyContainer = legacyDestroyer,
            legacyArtifactsPresent = legacyArtifactsPresent,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = retryReporter,
            legacyReadableContainerPresent = legacyReadableContainerPresent
        )

        // 2. A pending wipe of the new active container runs before migration reads anything and
        // before the new store is opened.
        val newWipeUnfinished = if (newWipe.isRecorded) {
            newWipe.finishBeforeOpening(newDestroyer)
        } else {
            null
        }
        if (newWipeUnfinished != null) {
            return pendingWipeFallback(
                unfinished = newWipeUnfinished,
                deleteDiskContainer = { newWipe.recorded(newDestroyer) },
                hook = coordinator,
                coversActiveContainer = true
            )
        }

        // 3. Snapshot before migrate() writes anything. SharedPreferences.commit() can change the
        // in-process value even when it returns false, so these two reads are the only basis for
        // deciding whether a failed migration may still open the new store.
        val committedMarkerBeforeMigration: Boolean? = try {
            generalStore.getBoolean(SECRET_STORE_V2_VERIFIED_KEY, false)
        } catch (error: Throwable) {
            recordNonFatal("secret_migration_marker_probe", sanitized(error))
            null
        }
        val legacyPresentBeforeMigration: Boolean? = try {
            effectiveLegacyReader.exists()
        } catch (error: Throwable) {
            recordNonFatal("secret_migration_legacy_probe", sanitized(error))
            null
        }

        val migration = LegacySecretMigration(
            legacyReader = effectiveLegacyReader,
            target = migrationTarget,
            destroyLegacyContainer = legacyDestroyer,
            legacyWipe = legacyWipe,
            legacyCleanup = legacyCleanup,
            newActiveWipeRecorded = { newWipe.isRecorded },
            generalStore = generalStore,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = { error -> recordNonFatal("secret_migration_retry", sanitized(error)) },
            recordNonFatal = { error -> recordNonFatal("secret_migration_failure", sanitized(error)) }
        )
        val migrationResult = migration.migrate()
        val status = migrationResult.status

        return when (status) {
            LegacyMigrationStatus.NO_LEGACY,
            LegacyMigrationStatus.MIGRATED,
            LegacyMigrationStatus.ALREADY_MIGRATED,
            LegacyMigrationStatus.LEGACY_CLEANUP_PENDING,
            LegacyMigrationStatus.LEGACY_CORRUPT ->
                openNewStorePath(migrationResult, newWipe, coordinator)

            LegacyMigrationStatus.NEW_CONTAINER_CORRUPT,
            LegacyMigrationStatus.TRANSIENT_FAILURE,
            LegacyMigrationStatus.VERIFICATION_FAILED -> {
                if (committedMarkerBeforeMigration == true || legacyPresentBeforeMigration == false) {
                    openNewStorePath(migrationResult, newWipe, coordinator)
                } else {
                    migrationPendingFallback(migrationResult, newWipe)
                }
            }

            LegacyMigrationStatus.LEGACY_WIPE_UNFINISHED -> {
                val unfinished = migrationResult.legacyCleanup
                    ?: ContainerDestruction(filesGone = false, keyDeleted = false)
                pendingWipeFallback(
                    unfinished = unfinished,
                    deleteDiskContainer = { legacyWipe.recorded(legacyDestroyer) },
                    hook = null,
                    migrationStatus = status,
                    coversActiveContainer = false
                )
            }

            LegacyMigrationStatus.BLOCKED_BY_PENDING_WIPE -> {
                val unfinished = ContainerDestruction(filesGone = false, keyDeleted = false)
                pendingWipeFallback(
                    unfinished = unfinished,
                    deleteDiskContainer = { newWipe.recorded(newDestroyer) },
                    hook = coordinator,
                    migrationStatus = status,
                    coversActiveContainer = true
                )
            }
        }
    }

    /**
     * Opens the new active store after migration. A confirmed-corrupt or exhausted transient
     * failure resets only the new container file and its temp sibling (the master key alias stays
     * so a corrupt header cannot cost a working key) and tries once more. Both attempts failing
     * destroy the new container and fall back to volatile memory.
     */
    private fun openNewStorePath(
        migrationResult: LegacyMigrationResult,
        newWipe: PendingContainerWipe,
        coordinator: LegacySecretCleanupHook
    ): SecretStoreStartupResult {
        val opened: SecretStore = try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { error -> recordNonFatal("keystore_init_retry", sanitized(error)) }
            ) { openNewStore() }
        } catch (firstError: Throwable) {
            recordNonFatal("keystore_init_first", sanitized(firstError))
            val resetSucceeded = try {
                resetNewContainerFiles()
            } catch (error: Throwable) {
                recordNonFatal("keystore_init_reset", sanitized(error))
                false
            }
            if (!resetSucceeded) {
                recordNonFatal(
                    "keystore_init_reset_failed",
                    IllegalStateException("Secret container files could not be reset")
                )
            }
            try {
                openNewStore()
            } catch (secondError: Throwable) {
                return initFallback(secondError, migrationResult, newWipe, coordinator)
            }
        }
        val store = ResilientSecretStore(
            delegate = opened,
            deleteDiskContainer = { newWipe.recorded(newDestroyer) },
            unfinishedDestruction = null
        )
        store.legacyCleanupHook = coordinator
        if (migrationResult.legacyCleanupPending) {
            store.seedLegacyCleanupOutcome(migrationResult.legacyCleanup)
        }
        return SecretStoreStartupResult(
            secretStore = store,
            initFailure = null,
            error = null,
            migrationStatus = migrationResult.status
        )
    }

    /**
     * Migration did not complete while the legacy container may still be readable: stay off the
     * disk, keep the legacy container for the next launch, and attach the legacy cleanup hook so a
     * user sign-out or clear-all destroys both the new and the legacy containers (with their
     * aliases) and reports any readable residual instead of claiming success.
     */
    private fun migrationPendingFallback(
        migrationResult: LegacyMigrationResult,
        newWipe: PendingContainerWipe
    ): SecretStoreStartupResult {
        val activeContainerMayBeReadable = try {
            migrationTarget.exists()
        } catch (error: Throwable) {
            recordNonFatal("secret_migration_target_probe", sanitized(error))
            true
        }
        val legacyReadableContainerPresent: () -> Boolean = {
            try {
                legacyReader.readableArtifactsPresent()
            } catch (_: Throwable) {
                // Unknown readability is treated conservatively as a readable container.
                true
            }
        }
        val legacyReadable = legacyReadableContainerPresent()
        val coordinator = LegacySecretCleanupCoordinator(
            generalStore = generalStore,
            destroyLegacyContainer = legacyDestroyer,
            legacyArtifactsPresent = { true },
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = { error -> recordNonFatal("secret_container_wipe_retry", sanitized(error)) },
            legacyReadableContainerPresent = legacyReadableContainerPresent
        )
        val store = ResilientSecretStore(
            delegate = InMemorySecretStore(strings),
            deleteDiskContainer = { newWipe.recorded(newDestroyer) },
            unfinishedDestruction = if (activeContainerMayBeReadable) {
                ContainerDestruction(filesGone = false, keyDeleted = false)
            } else {
                null
            }
        )
        store.legacyCleanupHook = coordinator
        if (legacyReadable) {
            store.seedLegacyCleanupOutcome(ContainerDestruction(filesGone = false, keyDeleted = false))
        }
        return SecretStoreStartupResult(
            secretStore = store,
            initFailure = AppPreferences.StoreInitFailure(
                pendingWipe = null,
                errorType = migrationResult.errorType ?: "Exception",
                migrationPending = true
            ),
            error = null,
            migrationStatus = migrationResult.status
        )
    }

    /**
     * A launch that stayed off the disk because a recorded destruction did not finish. The record
     * is left for the next launch unless the destruction itself succeeded; the returned store
     * retries the destruction on sign-out and clear-all.
     */
    private fun pendingWipeFallback(
        unfinished: ContainerDestruction,
        deleteDiskContainer: () -> ContainerDestruction,
        hook: LegacySecretCleanupHook?,
        migrationStatus: LegacyMigrationStatus? = null,
        coversActiveContainer: Boolean
    ): SecretStoreStartupResult {
        val recordStuck = unfinished.secretsGone
        recordNonFatal(
            if (recordStuck) "secret_container_wipe_record_stuck" else "secret_container_wipe_pending",
            IllegalStateException(
                if (recordStuck) {
                    "Encrypted container destroyed at launch, but the record of it could not be cleared"
                } else {
                    "Encrypted container still readable at launch (filesGone=${unfinished.filesGone})"
                }
            )
        )
        val store = ResilientSecretStore(
            delegate = InMemorySecretStore(strings),
            deleteDiskContainer = deleteDiskContainer,
            unfinishedDestruction = unfinished,
            clearAllCoversActiveContainer = coversActiveContainer
        )
        if (hook != null) store.legacyCleanupHook = hook
        return SecretStoreStartupResult(
            secretStore = store,
            initFailure = AppPreferences.StoreInitFailure(
                pendingWipe = if (recordStuck) {
                    AppPreferences.PendingWipe.RECORD_STUCK
                } else {
                    AppPreferences.PendingWipe.CONTAINER_STILL_READABLE
                },
                errorType = null
            ),
            error = null,
            migrationStatus = migrationStatus
        )
    }

    /**
     * Both attempts to open the new store failed: destroy the new container through the recorded
     * wipe path and keep credentials in volatile memory only.
     */
    private fun initFallback(
        secondError: Throwable,
        migrationResult: LegacyMigrationResult,
        newWipe: PendingContainerWipe,
        coordinator: LegacySecretCleanupHook
    ): SecretStoreStartupResult {
        recordNonFatal("keystore_init_fallback", sanitized(secondError))
        val deleteDiskContainer: () -> ContainerDestruction = { newWipe.recorded(newDestroyer) }
        val unfinished = runCatching { deleteDiskContainer() }.getOrElse { error ->
            recordNonFatal("keystore_init_container_wipe", sanitized(error))
            ContainerDestruction(filesGone = false, keyDeleted = false, record = WipeRecord.UNRECORDED)
        }
        if (!unfinished.secretsGone) {
            recordNonFatal(
                "keystore_init_container_wipe",
                IllegalStateException("Encrypted container could not be deleted")
            )
        }
        val store = ResilientSecretStore(
            delegate = InMemorySecretStore(strings),
            deleteDiskContainer = deleteDiskContainer,
            unfinishedDestruction = unfinished
        )
        store.legacyCleanupHook = coordinator
        if (migrationResult.legacyCleanupPending) {
            store.seedLegacyCleanupOutcome(migrationResult.legacyCleanup)
        }
        return SecretStoreStartupResult(
            secretStore = store,
            initFailure = AppPreferences.StoreInitFailure(
                pendingWipe = null,
                errorType = secretErrorTypeName(secondError),
                migrationPending = false
            ),
            error = null,
            migrationStatus = migrationResult.status
        )
    }

    /** Fixed message plus exception type only: never a key name, value, path or raw message. */
    private fun sanitized(error: Throwable): Throwable {
        val type = secretErrorTypeName(error)
        return IllegalStateException("Secret store startup failed ($type)")
    }
}

/**
 * Reader view after a recorded legacy wipe already deleted the legacy master key: no legacy
 * entries may be read or migrated, while leftover files or the alias remain discoverable for
 * cleanup. Anything left without the key is unreadable residue.
 */
private class WipedLegacyReader(
    private val delegate: LegacySecretContainerReader
) : LegacySecretContainerReader {
    override fun exists(): Boolean = false

    override fun readKnownEntries(): Map<String, SecretEntry> = emptyMap()

    override fun artifactsPresent(): Boolean = delegate.artifactsPresent()

    override fun readableArtifactsPresent(): Boolean = false
}
