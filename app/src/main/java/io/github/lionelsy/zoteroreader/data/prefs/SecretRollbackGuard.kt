package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/** Ordinary-preference long recording the highest container write epoch observed. */
internal const val SECRET_CONTAINER_WRITE_EPOCH_KEY = "secret_container_write_epoch"

/**
 * High-water mark for the monotonic write epoch carried and authenticated by store containers.
 * A container whose authenticated epoch is below the recorded floor is an older snapshot and is
 * rejected instead of being accepted as the current state.
 */
internal interface SecretRollbackGuard {
    fun floor(): Long?

    fun record(epoch: Long): Boolean
}

/**
 * Process-local guard used by tests and by callers that do not supply a persistent guard. When
 * [scope] identifies the container file, every store instance in this process shares its floor.
 */
internal class InProcessSecretRollbackGuard(private val scope: String? = null) : SecretRollbackGuard {
    private var localFloor: Long? = null

    override fun floor(): Long? =
        if (scope == null) localFloor else FLOORS[scope]

    override fun record(epoch: Long): Boolean {
        if (scope == null) {
            localFloor = maxOf(localFloor ?: Long.MIN_VALUE, epoch)
            return true
        }
        FLOORS.merge(scope, epoch) { old, new -> maxOf(old, new) }
        return true
    }

    private companion object {
        val FLOORS = ConcurrentHashMap<String, Long>()
    }
}

/** Production guard persisted durably in the ordinary preference file across launches. */
internal class SharedPrefsSecretRollbackGuard(context: Context) : SecretRollbackGuard {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(AppPreferences.GENERAL_PREFS_NAME, Context.MODE_PRIVATE)

    override fun floor(): Long? =
        if (prefs.contains(SECRET_CONTAINER_WRITE_EPOCH_KEY)) {
            prefs.getLong(SECRET_CONTAINER_WRITE_EPOCH_KEY, 0L)
        } else {
            null
        }

    override fun record(epoch: Long): Boolean {
        val current = floor()
        if (current != null && epoch <= current) return true
        return prefs.edit().putLong(SECRET_CONTAINER_WRITE_EPOCH_KEY, epoch).commit()
    }
}
