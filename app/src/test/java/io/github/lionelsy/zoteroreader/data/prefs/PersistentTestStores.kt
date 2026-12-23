package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.domain.AppStrings
import java.io.IOException

/**
 * Shared persistent test doubles for the P1-9 (C3) credential-persistence tests.
 *
 * [PersistentFakeSecretStore] behaves like a healthy on-disk secret store (or, with [persistent]
 * set to false, like a non-persistent one) and lets a test inject failures per key and per value,
 * so the production [ResilientSecretStore] wrapper can be driven through its real parking, replay
 * and downgrade paths without a Keystore. It deliberately does not implement [BatchSecretReader]:
 * [ResilientSecretStore.readFrom] then reads key by key through [getString] and [getLong], which is
 * what the snapshot and replay tests observe.
 *
 * Call logs record every delegate call attempt BEFORE an injected failure is thrown, so a test can
 * count retries that failed (for example four failed attempts of one parked null write, two inside
 * the setter and two inside its snapshot replay). [afterPutString] runs only after a write
 * succeeded, inside the fake's lock, and must only set flags or failure lambdas: it must never call
 * back into [AppPreferences] (that would re-enter the resilient lock from the wrong side).
 *
 * [TestGeneralPrefsStore] records every applied general-preference write in order and can refuse
 * chosen values, so the import rollback and pending-wipe-record tests can see exactly which
 * identity and preference fields an import (or its rollback) wrote, and in which order.
 *
 * [persistentPrefs] builds an [AppPreferences] whose active store is the production
 * [ResilientSecretStore] wrapping a [PersistentFakeSecretStore]; the fake alone would be reported
 * as non-persistent by the predicates under test.
 */
internal class PersistentFakeSecretStore(
    override val strings: AppStrings,
    var persistent: Boolean = true
) : SecretStore {

    private val lock = Any()
    private val stringsByKey = LinkedHashMap<String, String>()
    private val longsByKey = LinkedHashMap<String, Long>()

    /** Failure predicate for [putString]: return a throwable to fail that write, null to let it through. */
    var writeFailure: ((key: String, value: String?) -> Throwable?)? = null

    /** Failure predicate for [putLong]. */
    var longWriteFailure: ((key: String, value: Long) -> Throwable?)? = null

    /** Failure predicate for [getString] and [getLong]. */
    var getFailure: ((key: String) -> Throwable?)? = null

    /** Failure predicate for [removeKeys]; receives the keys of one call. */
    var removeFailure: ((keys: Collection<String>) -> Throwable?)? = null

    /** Failure predicate for [clearAll]. */
    var clearFailure: (() -> Throwable?)? = null

    /** Runs after a [putString] reached the map, inside the fake's lock. Keep it side-effect free. */
    var afterPutString: ((key: String, value: String?) -> Unit)? = null

    /** Every [getString] attempt, recorded before any injected failure is thrown. */
    val getStringCalls: MutableList<String> = mutableListOf()

    /** Every [putString] attempt as `(key, value)`, recorded before any injected failure is thrown. */
    val putStringCalls: MutableList<Pair<String, String?>> = mutableListOf()

    /** Every [putLong] attempt as `(key, value)`, recorded before any injected failure is thrown. */
    val putLongCalls: MutableList<Pair<String, Long>> = mutableListOf()

    /** Every [removeKeys] attempt as its key list, recorded before any injected failure is thrown. */
    val removeKeyCalls: MutableList<List<String>> = mutableListOf()

    /** Readable trace of the writes that reached the simulated disk. */
    val writeLog: MutableList<String> = mutableListOf()

    override val isHardwareBackedPersistent: Boolean
        get() = persistent

    override fun getString(key: String): String? = synchronized(lock) {
        getStringCalls.add(key)
        getFailure?.invoke(key)?.let { throw it }
        stringsByKey[key]
    }

    override fun putString(key: String, value: String?) {
        synchronized(lock) {
            putStringCalls.add(key to value)
            writeFailure?.invoke(key, value)?.let { throw it }
            if (value == null) {
                stringsByKey.remove(key)
            } else {
                stringsByKey[key] = value
            }
            writeLog.add("putString:$key=$value")
            afterPutString?.invoke(key, value)
        }
    }

    override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
        getFailure?.invoke(key)?.let { throw it }
        longsByKey[key] ?: defaultValue
    }

    override fun putLong(key: String, value: Long) {
        synchronized(lock) {
            putLongCalls.add(key to value)
            longWriteFailure?.invoke(key, value)?.let { throw it }
            longsByKey[key] = value
            writeLog.add("putLong:$key=$value")
        }
    }

    override fun removeKeys(vararg keys: String) {
        val requested = keys.toList()
        synchronized(lock) {
            removeKeyCalls.add(requested)
            removeFailure?.invoke(requested)?.let { throw it }
            requested.forEach {
                stringsByKey.remove(it)
                longsByKey.remove(it)
            }
            writeLog.add("removeKeys:${requested.joinToString(",")}")
        }
    }

    override fun clearAll() {
        synchronized(lock) {
            clearFailure?.invoke()?.let { throw it }
            stringsByKey.clear()
            longsByKey.clear()
            writeLog.add("clearAll")
        }
    }

    /** Seeds a value on the simulated disk without touching any call log. */
    fun seedString(key: String, value: String?) {
        synchronized(lock) {
            if (value == null) {
                stringsByKey.remove(key)
            } else {
                stringsByKey[key] = value
            }
        }
    }

    /** Seeds a long value on the simulated disk without touching any call log. */
    fun seedLong(key: String, value: Long) {
        synchronized(lock) {
            longsByKey[key] = value
        }
    }

    /** Reads the simulated disk directly, without replaying, logging or failing. */
    fun peekString(key: String): String? = synchronized(lock) { stringsByKey[key] }

    /** Clears every call list and [writeLog]; seeded values stay where they are. */
    fun clearLogs() {
        synchronized(lock) {
            getStringCalls.clear()
            putStringCalls.clear()
            putLongCalls.clear()
            removeKeyCalls.clear()
            writeLog.clear()
        }
    }

    /**
     * Convenience factory for a [writeFailure] predicate that fails only [key] written with [value].
     * Use as `fake.writeFailure = fake.writeFailureFor(SECRET_ZOTERO_API_KEY, "KEY_BOB")`.
     */
    fun writeFailureFor(
        key: String,
        value: String?,
        error: Throwable = IOException("write busy")
    ): (String, String?) -> Throwable? =
        { writtenKey, writtenValue ->
            if (writtenKey == key && writtenValue == value) error else null
        }
}

/**
 * General-preference store that records every applied write in order and can refuse chosen values.
 *
 * Log entries use the format `putString:<key>=<value>`, `putLong:<key>=<value>`,
 * `putBoolean:<key>=<value>` and `removeKeys:<k1>,<k2>`; only writes that were applied are logged.
 * [putBooleanDurable] keeps the interface default, which delegates to [putBoolean], so a durable
 * record such as `PendingContainerWipe.NEW_CONTAINER_WIPE_KEY` lands in [booleanWrites] and
 * [writeLog] like any other boolean write. [durableBooleanResult] can intercept that durable call
 * before the default runs, to simulate a disk that refuses or throws on the record write.
 */
internal class TestGeneralPrefsStore(
    private val base: InMemoryGeneralPrefsStore = InMemoryGeneralPrefsStore(),
    private val failOnPutStringValues: Set<String> = emptySet(),
    private val failOnPutLongValues: Set<Long> = emptySet(),
    private val failOnPutBooleanValues: Set<Boolean> = emptySet(),
    private val afterPutString: ((key: String, value: String?) -> Unit)? = null,
    private val afterPutLong: ((key: String, value: Long) -> Unit)? = null,
    private val afterPutBoolean: ((key: String, value: Boolean) -> Unit)? = null,
    private val durableBooleanResult: ((key: String, value: Boolean) -> Boolean?)? = null
) : GeneralPrefsStore {

    val stringWrites: MutableList<Pair<String, String?>> = mutableListOf()
    val longWrites: MutableList<Pair<String, Long>> = mutableListOf()
    val booleanWrites: MutableList<Pair<String, Boolean>> = mutableListOf()
    val writeLog: MutableList<String> = mutableListOf()

    override fun getString(key: String): String? = base.getString(key)

    override fun putString(key: String, value: String?) {
        if (value != null && value in failOnPutStringValues) {
            throw IllegalStateException("refusing to persist $value")
        }
        base.putString(key, value)
        stringWrites.add(key to value)
        writeLog.add("putString:$key=$value")
        afterPutString?.invoke(key, value)
    }

    override fun getLong(key: String, defaultValue: Long): Long = base.getLong(key, defaultValue)

    override fun putLong(key: String, value: Long) {
        if (value in failOnPutLongValues) {
            throw IllegalStateException("refusing to persist $value")
        }
        base.putLong(key, value)
        longWrites.add(key to value)
        writeLog.add("putLong:$key=$value")
        afterPutLong?.invoke(key, value)
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        base.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        if (value in failOnPutBooleanValues) {
            throw IllegalStateException("refusing to persist $value")
        }
        base.putBoolean(key, value)
        booleanWrites.add(key to value)
        writeLog.add("putBoolean:$key=$value")
        afterPutBoolean?.invoke(key, value)
    }

    override fun putBooleanDurable(key: String, value: Boolean): Boolean {
        durableBooleanResult?.invoke(key, value)?.let { return it }
        return super.putBooleanDurable(key, value)
    }

    override fun removeKeys(vararg keys: String) {
        base.removeKeys(*keys)
        writeLog.add("removeKeys:${keys.joinToString(",")}")
    }
}

/**
 * [AppPreferences] over a [PersistentFakeSecretStore] (wrapped by the production
 * [ResilientSecretStore] inside [AppPreferences.createForTesting]) and a [TestGeneralPrefsStore].
 */
internal fun persistentPrefs(
    strings: AppStrings,
    fake: PersistentFakeSecretStore = PersistentFakeSecretStore(strings),
    general: TestGeneralPrefsStore = TestGeneralPrefsStore()
): AppPreferences = AppPreferences.createForTesting(
    secretStore = fake,
    generalStore = general,
    strings = strings
)
