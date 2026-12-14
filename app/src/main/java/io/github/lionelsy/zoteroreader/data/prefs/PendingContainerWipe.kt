package io.github.lionelsy.zoteroreader.data.prefs

import java.io.IOException

/**
 * The record that says "the encrypted credential container was to be destroyed, and that did not
 * finish". It lives in the regular preferences because it has to outlive the process that failed.
 *
 * The record is written before each attempt, not after: a process that is killed during the attempt
 * would otherwise leave nothing behind, and its next launch would open the container it had decided
 * to destroy. It goes once the master key is gone, which is when nothing on the container can be
 * read any more. `clearAllSecrets()` leaves it alone on purpose: a wipe whose destruction failed is
 * exactly the case the next launch has to finish.
 */
internal class PendingContainerWipe(
    private val generalStore: GeneralPrefsStore,
    private val delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    private val sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    private val onRetry: (Throwable) -> Unit = {}
) {
    val isRecorded: Boolean
        get() = generalStore.getBoolean(KEY, false)

    /**
     * Wraps one destruction attempt in the record: written first, and cleared when nothing on the
     * container can be read back any more.
     */
    fun recorded(delete: () -> ContainerDestruction): ContainerDestruction {
        val written = generalStore.putBooleanDurable(KEY, true)
        val outcome = delete()
        when {
            outcome.secretsGone -> generalStore.putBooleanDurable(KEY, false)
            // A disk that refused the record is the same disk that refused the removal. Destroying
            // the container deletes files, so there may be room for the record now.
            !written -> generalStore.putBooleanDurable(KEY, true)
        }
        return outcome
    }

    /**
     * Runs the destruction a recorded wipe asks for before the launch opens anything, with the
     * same bounded waits the encrypted store gets. Each attempt is [recorded], so the record goes
     * by itself once the container is gone. Null when there is nothing to finish or the
     * container is gone now; otherwise what the last attempt achieved, and the launch must keep off
     * the disk: opening the container would read back the deleted credential, and saving into it
     * would put new credentials where a later launch deletes them.
     */
    fun finishBeforeOpening(delete: () -> ContainerDestruction): ContainerDestruction? {
        if (!isRecorded) return null
        var last: ContainerDestruction? = null
        runCatching {
            SecretInitRetry.run(delaysMs = delaysMs, sleep = sleep, onRetry = onRetry) {
                val outcome = recorded(delete)
                last = outcome
                if (!outcome.secretsGone) throw IOException("Encrypted credential container is still readable")
            }
        }
        val outcome = last ?: ContainerDestruction(filesGone = false, keyDeleted = false)
        return outcome.takeIf { !it.secretsGone }
    }

    companion object {
        /** A boolean, never a key name: it says nothing about what the container held. */
        const val KEY = "secret_container_wipe_pending"
    }
}
