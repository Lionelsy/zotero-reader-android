package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.io.IOException

/**
 * The record that says "the encrypted credential container was to be destroyed, and that did not
 * finish". It lives in the regular preferences because it has to outlive the process that failed.
 *
 * The record is written before each attempt, not after: a process that is killed during the attempt
 * would otherwise leave nothing behind, and its next launch would open the container it had decided
 * to destroy. It goes once the master key is gone, which is when nothing on the container can be
 * read any more. It has to be gone for real: a record the disk will not drop keeps the next launch
 * off the disk as well, because that launch would destroy whatever was saved into the container it
 * opens. `clearAllSecrets()` leaves the record of an unfinished destruction alone on purpose: that
 * is exactly the case the next launch has to finish. Only a complete successful clear-all that
 * covers the active new container withdraws the import pending-wipe marker; a failed withdrawal
 * keeps this process fail-closed.
 */
internal class PendingContainerWipe(
    private val generalStore: GeneralPrefsStore,
    private val delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    private val sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    private val onRetry: (Throwable) -> Unit = {},
    private val recordKey: String = PendingContainerWipe.KEY
) {
    val isRecorded: Boolean
        get() = generalStore.getBoolean(recordKey, false)

    /**
     * Wraps one destruction attempt in the record: written first, and cleared when nothing on the
     * container can be read back any more. [ContainerDestruction.record] says whether the disk
     * agrees with what the attempt achieved.
     */
    fun recorded(delete: () -> ContainerDestruction): ContainerDestruction {
        val written = generalStore.putBooleanDurable(recordKey, true)
        val outcome = runCatching { delete() }.getOrElse { error ->
            // Not known, so assumed: whatever was on the container may still be read. The record has
            // to be right even for an attempt that did not get to its end.
            SafeCrashRecorder.recordNonFatal("secret_container_wipe", error)
            ContainerDestruction(filesGone = false, keyDeleted = false)
        }
        if (!outcome.secretsGone) {
            // A disk that refused the record is the same disk that refused the removal. Destroying
            // the container deletes files, so there may be room for the record now.
            val onDisk = written || generalStore.putBooleanDurable(recordKey, true)
            if (!onDisk) {
                // The one state nothing gets out of by itself: the container can still be read and no
                // launch knows it has to destroy it. Said in the diagnostics, not only in this record.
                SafeCrashRecorder.recordNonFatal(
                    "secret_container_wipe_unrecorded",
                    IllegalStateException("The record of an unfinished container destruction could not be written")
                )
            }
            return if (onDisk) outcome else outcome.copy(record = WipeRecord.UNRECORDED)
        }
        // Nothing is left to finish, so the record must go. One that stayed would have the next
        // launch destroy the container this launch goes on to fill.
        val cleared = generalStore.putBooleanDurable(recordKey, false)
        return if (cleared) outcome else outcome.copy(record = WipeRecord.STALE)
    }

    /**
     * Runs the destruction a recorded wipe asks for before the launch opens anything, with the
     * same bounded waits the encrypted store gets. Each attempt is [recorded], so the record goes
     * by itself once the container is gone. Null when there is nothing to finish or the wipe is
     * [finished][ContainerDestruction.finished]; otherwise what the last attempt achieved, and the
     * launch must keep off the disk: opening the container would read back the deleted credential,
     * and saving into it would put new credentials where a later launch deletes them.
     */
    fun finishBeforeOpening(delete: () -> ContainerDestruction): ContainerDestruction? {
        if (!isRecorded) return null
        var last: ContainerDestruction? = null
        runCatching {
            SecretInitRetry.run(delaysMs = delaysMs, sleep = sleep, onRetry = onRetry) {
                val outcome = recorded(delete)
                last = outcome
                if (!outcome.finished) {
                    throw IOException("Encrypted credential container is still readable or still recorded")
                }
            }
        }
        // An attempt that did not even get to report is one that achieved nothing. The record was
        // read from the disk before the first attempt, so it is what the disk still says.
        val outcome = last ?: ContainerDestruction(filesGone = false, keyDeleted = false)
        return outcome.takeIf { !it.finished }
    }

    companion object {
        /**
         * A boolean, never a key name: it says nothing about what the container held. It belongs
         * to the legacy container alone: an old release wrote it before a sign-out or clear-all
         * destruction, and the new active container has its own record key below.
         */
        const val KEY = "secret_container_wipe_pending"

        /** Pending-wipe record for the new active container, kept apart from the legacy [KEY]. */
        const val NEW_CONTAINER_WIPE_KEY = "secret_v2_container_wipe_pending"

        /** Cleanup record for the legacy source container after a verified migration. */
        const val LEGACY_CLEANUP_KEY = "secret_legacy_container_cleanup_pending"
    }
}
