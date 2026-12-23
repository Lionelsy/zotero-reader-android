package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportEffects
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportStep
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Reflection bridge for the JVM behaviour tests of the P1-11 credential-resilience contract.
 *
 * The permanent-unusable signal, the type-name normalizer and the deletion-proof rule do not all
 * exist yet when the red tests are written, so the tests resolve them at run time instead of
 * failing to compile: while an implementation is missing, every call fails with an
 * [AssertionError] naming what is missing, and once it lands the same calls reach the real
 * production code. No production source text is read; the contract resolved here is the one fixed
 * by the task design (WAVE1-CONTRACT-v2 §2.1, §2.2, §3.2.1(5), §5.2.3):
 *
 *  - `isAliasDeletionProven(deleteReturnedNormally: Boolean, stillPresent: Boolean?, sdkInt: Int): Boolean`
 *    compiled as a static method on the `KeystoreSecretStoreKt` file facade.
 *  - `SecretKeyPermanentlyUnusableException(message: String) : UnrecoverableKeyException`
 *  - `SecretFailureClassifierKt.secretErrorTypeName(error: Throwable): String`
 *
 * The permanent-unusable helpers delegate to [KeystoreFailureBridge] from the P1-10 test support
 * so both test families share one reflection implementation.
 */
internal object CredentialResilienceBridge {
    private const val PKG = "io.github.lionelsy.zoteroreader.data.prefs"

    private fun loadOrNull(simple: String): Class<*>? =
        try {
            Class.forName("$PKG.$simple")
        } catch (_: Throwable) {
            null
        }

    private fun normalized(name: String): String = name.substringBefore('$')

    private fun boxed(type: Class<*>): Class<*> = when (type) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        else -> type
    }

    private fun accepts(parameters: Array<Class<*>>, args: Array<Any?>): Boolean {
        if (parameters.size != args.size) return false
        for (index in parameters.indices) {
            val parameter = parameters[index]
            val arg = args[index]
            if (arg == null) {
                if (parameter.isPrimitive) return false
            } else if (!boxed(parameter).isInstance(arg)) {
                return false
            }
        }
        return true
    }

    /** Declared methods of [cls], its superclasses and every implemented interface. */
    private fun methodsOf(cls: Class<*>): List<Method> {
        val result = ArrayList<Method>()
        val visited = HashSet<Class<*>>()
        val pending = ArrayList<Class<*>>()
        pending.add(cls)
        while (pending.isNotEmpty()) {
            val type = pending.removeAt(pending.size - 1)
            if (!visited.add(type)) continue
            type.declaredMethods.forEach { result.add(it) }
            type.superclass?.let { pending.add(it) }
            type.interfaces.forEach { pending.add(it) }
        }
        return result
    }

    private inline fun <T> unwrapInvocation(block: () -> T): T =
        try {
            block()
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }

    // ---- permanent-unusable signal (delegates to the P1-10 bridge) ----

    /** True only when [error] is an instance of the permanent-unusable subclass; false while absent. */
    fun isPermanentlyUnusable(error: Throwable): Boolean =
        KeystoreFailureBridge.isPermanentUnusableException(error)

    /** Constructs the permanent-unusable subclass; fails with the P1-10 bridge AssertionError while absent. */
    fun newPermanentlyUnusable(message: String): Throwable =
        KeystoreFailureBridge.newPermanentUnusableException(message)

    /** Normalizes an exception to the user-visible type name; fails with the bridge AssertionError while absent. */
    fun secretErrorTypeName(error: Throwable): String =
        KeystoreFailureBridge.secretErrorTypeName(error)

    // ---- isAliasDeletionProven ----

    /**
     * Calls the top-level `isAliasDeletionProven(deleteReturnedNormally, stillPresent, sdkInt)`
     * compiled into `KeystoreSecretStoreKt`. `stillPresent` is a nullable `Boolean` (boxed
     * `java.lang.Boolean`) and `sdkInt` an `int`. The function only exists once the P1-11 deletion
     * proof rule landed; on the baseline the lookup fails and this throws an [AssertionError]
     * naming the missing contract.
     */
    fun isAliasDeletionProven(deleteReturnedNormally: Boolean, stillPresent: Boolean?, sdkInt: Int): Boolean {
        val facade = loadOrNull("KeystoreSecretStoreKt")
            ?: throw AssertionError("isAliasDeletionProven(Boolean, Boolean?, Int) is not implemented yet")
        val args = arrayOf<Any?>(deleteReturnedNormally, stillPresent, sdkInt)
        val method = methodsOf(facade).firstOrNull { method ->
            !method.isSynthetic &&
                normalized(method.name) == "isAliasDeletionProven" &&
                Modifier.isStatic(method.modifiers) &&
                accepts(method.parameterTypes, args)
        } ?: throw AssertionError("isAliasDeletionProven(Boolean, Boolean?, Int) is not implemented yet")
        method.isAccessible = true
        val result = unwrapInvocation { method.invoke(null, *args) }
        return result as? Boolean
            ?: throw AssertionError("isAliasDeletionProven(Boolean, Boolean?, Int) did not return a Boolean")
    }

    // ---- C3 (P1-9): persistence predicates, key state, snapshot, gate, step and storage-lost ----

    private const val BACKUP_PKG = "io.github.lionelsy.zoteroreader.data.backup"
    private const val UI_PKG = "io.github.lionelsy.zoteroreader.ui"
    private const val APP_PKG = "io.github.lionelsy.zoteroreader"
    private const val FUNCTION0_NAME = "kotlin.jvm.functions.Function0"

    private fun fieldsOf(cls: Class<*>): List<Field> {
        val result = ArrayList<Field>()
        val visited = HashSet<Class<*>>()
        val pending = ArrayList<Class<*>>()
        pending.add(cls)
        while (pending.isNotEmpty()) {
            val type = pending.removeAt(pending.size - 1)
            if (!visited.add(type)) continue
            type.declaredFields.forEach { result.add(it) }
            type.superclass?.let { pending.add(it) }
        }
        return result
    }

    private fun findField(cls: Class<*>, name: String): Field? =
        fieldsOf(cls).firstOrNull { field ->
            !field.isSynthetic && !Modifier.isStatic(field.modifiers) && normalized(field.name) == name
        }

    private fun readableField(cls: Class<*>, name: String, missing: String): Field {
        val field = findField(cls, name) ?: throw AssertionError(missing)
        try {
            field.isAccessible = true
        } catch (error: Throwable) {
            throw AssertionError(missing)
        }
        return field
    }

    private fun findMethod(cls: Class<*>, name: String, args: Array<Any?>): Method? =
        methodsOf(cls).firstOrNull { method ->
            !method.isSynthetic && normalized(method.name) == name && accepts(method.parameterTypes, args)
        }

    private fun invokeMethod(method: Method, target: Any?, args: Array<Any?>, missing: String): Any? {
        try {
            method.isAccessible = true
        } catch (error: Throwable) {
            throw AssertionError(missing)
        }
        return try {
            unwrapInvocation { method.invoke(target, *args) }
        } catch (error: AssertionError) {
            throw error
        } catch (error: Throwable) {
            throw AssertionError("$missing (${error.javaClass.simpleName})")
        }
    }

    private fun newInstance(constructor: Constructor<*>, args: Array<Any?>, missing: String): Any {
        try {
            constructor.isAccessible = true
        } catch (error: Throwable) {
            throw AssertionError(missing)
        }
        return try {
            val value = unwrapInvocation { constructor.newInstance(*args) }
            value ?: throw AssertionError(missing)
        } catch (error: AssertionError) {
            throw error
        } catch (error: Throwable) {
            throw AssertionError("$missing (${error.javaClass.simpleName})")
        }
    }

    private fun booleanGetter(prefs: AppPreferences, getter: String, api: String): Boolean {
        val method = findMethod(AppPreferences::class.java, getter, emptyArray<Any?>())
            ?: throw AssertionError("$api is not implemented yet")
        val value = invokeMethod(method, prefs, emptyArray<Any?>(), "$api is not implemented yet")
        return value as? Boolean ?: throw AssertionError("$api did not return a Boolean")
    }

    /** AppPreferences.canPersistCredentials (write-time predicate; lock-free). */
    fun canPersistCredentials(prefs: AppPreferences): Boolean =
        booleanGetter(prefs, "getCanPersistCredentials", "AppPreferences.canPersistCredentials")

    /** AppPreferences.allCredentialWritesPersisted (post-write predicate; ignores transient errors). */
    fun allCredentialWritesPersisted(prefs: AppPreferences): Boolean =
        booleanGetter(prefs, "getAllCredentialWritesPersisted", "AppPreferences.allCredentialWritesPersisted")

    private fun resilientBoolean(prefs: AppPreferences, methodName: String, api: String): Boolean {
        val store = resilientStore(prefs)
        val method = findMethod(ResilientSecretStore::class.java, methodName, emptyArray<Any?>())
            ?: throw AssertionError("$api is not implemented yet")
        val value = invokeMethod(method, store, emptyArray<Any?>(), "$api is not implemented yet")
        return value as? Boolean ?: throw AssertionError("$api did not return a Boolean")
    }

    /** ResilientSecretStore.canPersistWritesNow() called directly on the wrapper. */
    fun resilientCanPersistWritesNow(prefs: AppPreferences): Boolean =
        resilientBoolean(prefs, "canPersistWritesNow", "ResilientSecretStore.canPersistWritesNow")

    /** ResilientSecretStore.allWritesPersisted() called directly on the wrapper. */
    fun resilientAllWritesPersisted(prefs: AppPreferences): Boolean =
        resilientBoolean(prefs, "allWritesPersisted", "ResilientSecretStore.allWritesPersisted")

    /** AppPreferences.credentialWriteState(key) as the enum name (PERSISTED/PARKED/MEMORY_ONLY/NOT_PERSISTENT). */
    fun credentialWriteState(prefs: AppPreferences, key: String): String {
        val api = "AppPreferences.credentialWriteState"
        val args = arrayOf<Any?>(key)
        val method = findMethod(AppPreferences::class.java, "credentialWriteState", args)
            ?: throw AssertionError("$api is not implemented yet")
        val value = invokeMethod(method, prefs, args, "$api is not implemented yet")
        return when (value) {
            is Enum<*> -> value.name
            else -> throw AssertionError("$api did not return a CredentialWriteState")
        }
    }

    /** AppPreferences.discardParkedCredentialWrite(key). */
    fun discardParkedCredentialWrite(prefs: AppPreferences, key: String): Boolean {
        val api = "AppPreferences.discardParkedCredentialWrite"
        val args = arrayOf<Any?>(key)
        val method = findMethod(AppPreferences::class.java, "discardParkedCredentialWrite", args)
            ?: throw AssertionError("$api is not implemented yet")
        val value = invokeMethod(method, prefs, args, "$api is not implemented yet")
        return value as? Boolean ?: throw AssertionError("$api did not return a Boolean")
    }

    /** AppPreferences.readImportCredentialSnapshot(); the returned data class is kept as Any. */
    fun readImportCredentialSnapshot(prefs: AppPreferences): Any {
        val api = "AppPreferences.readImportCredentialSnapshot"
        val method = findMethod(AppPreferences::class.java, "readImportCredentialSnapshot", emptyArray<Any?>())
            ?: throw AssertionError("$api is not implemented yet")
        val value = invokeMethod(method, prefs, emptyArray<Any?>(), "$api is not implemented yet")
        return value ?: throw AssertionError("$api returned null")
    }

    /** ImportCredentialSnapshot.complete (the getComplete() getter). */
    fun snapshotComplete(snapshot: Any): Boolean {
        val api = "ImportCredentialSnapshot.complete"
        val method = findMethod(snapshot.javaClass, "getComplete", emptyArray<Any?>())
            ?: throw AssertionError("$api is not implemented yet")
        val value = invokeMethod(method, snapshot, emptyArray<Any?>(), "$api is not implemented yet")
        return value as? Boolean ?: throw AssertionError("$api did not return a Boolean")
    }

    /** A property of ImportCredentialSnapshot through its get<Capitalized>() getter; null stays null. */
    fun snapshotProperty(snapshot: Any, name: String): Any? {
        val api = "ImportCredentialSnapshot.$name"
        val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
        val method = findMethod(snapshot.javaClass, getter, emptyArray<Any?>())
            ?: throw AssertionError("$api is not implemented yet")
        return invokeMethod(method, snapshot, emptyArray<Any?>(), "$api is not implemented yet")
    }

    /** True when t is a ConfigBackupStorageLostException; false while the class does not exist. */
    fun isStorageLost(t: Throwable?): Boolean {
        if (t == null) return false
        val cls = try {
            Class.forName("$BACKUP_PKG.ConfigBackupStorageLostException")
        } catch (_: Throwable) {
            return false
        }
        return cls.isInstance(t)
    }

    /** Instantiates ConfigBackupStorageLostException(message) for Step tests. */
    fun storageLost(message: String): Throwable {
        val api = "ConfigBackupStorageLostException"
        val cls = try {
            Class.forName("$BACKUP_PKG.ConfigBackupStorageLostException")
        } catch (_: Throwable) {
            throw AssertionError("$api is not implemented yet")
        }
        val constructor = cls.declaredConstructors.firstOrNull { candidate ->
            !candidate.isSynthetic &&
                candidate.parameterTypes.size == 1 &&
                candidate.parameterTypes[0] == String::class.java
        } ?: throw AssertionError("$api(message: String) is not implemented yet")
        val value = newInstance(constructor, arrayOf<Any?>(message), "$api is not implemented yet")
        return value as? Throwable ?: throw AssertionError("$api is not a Throwable")
    }

    /** The ResilientSecretStore held by the private activeSecretStore field of prefs. */
    fun resilientStore(prefs: AppPreferences): ResilientSecretStore {
        val missing = "AppPreferences.activeSecretStore is not implemented yet"
        val field = readableField(AppPreferences::class.java, "activeSecretStore", missing)
        val store = try {
            field.get(prefs)
        } catch (error: Throwable) {
            throw AssertionError(missing)
        }
        return store as? ResilientSecretStore
            ?: throw AssertionError("AppPreferences.activeSecretStore does not hold a ResilientSecretStore")
    }

    /** The @Volatile parkedWriteCount mirror read straight from the wrapper field. */
    fun parkedWriteCount(prefs: AppPreferences): Int {
        val missing = "ResilientSecretStore.parkedWriteCount is not implemented yet"
        val store = resilientStore(prefs)
        val field = readableField(ResilientSecretStore::class.java, "parkedWriteCount", missing)
        return try {
            field.getInt(store)
        } catch (error: Throwable) {
            throw AssertionError(missing)
        }
    }

    /** R.string.<name> resolved through strings[id] without compiling against the new key. */
    fun resourceString(strings: AppStrings, name: String): String {
        val api = "R.string.$name"
        val r = try {
            Class.forName("$APP_PKG.R\$string")
        } catch (_: Throwable) {
            throw AssertionError("$api is not implemented yet")
        }
        val id = try {
            r.getField(name).getInt(null)
        } catch (_: Throwable) {
            throw AssertionError("$api is not implemented yet")
        }
        return try {
            strings[id]
        } catch (error: Throwable) {
            throw AssertionError("$api has no string resource entry (${error.javaClass.simpleName})")
        }
    }

    /** The seven-argument ConfigImportGate.blockReason with the trailing lazy predicate. */
    fun blockReasonWithCredentialsPersistable(
        isClearing: Boolean,
        syncRunning: Boolean,
        keyValidation: ZoteroKeyValidationUiState,
        oneDriveSignInPending: Boolean,
        strings: AppStrings,
        oneDriveSignInBuilding: Boolean,
        credentialsPersistable: () -> Boolean
    ): String? {
        val missing = "ConfigImportGate.blockReason with credentialsPersistable is not implemented yet"
        val gate = try {
            Class.forName("$UI_PKG.ConfigImportGate")
        } catch (_: Throwable) {
            throw AssertionError(missing)
        }
        val rawInstance = try {
            gate.getField("INSTANCE").get(null)
        } catch (_: Throwable) {
            throw AssertionError(missing)
        }
        val instance = rawInstance ?: throw AssertionError(missing)
        val args = arrayOf<Any?>(
            isClearing,
            syncRunning,
            keyValidation,
            oneDriveSignInPending,
            strings,
            oneDriveSignInBuilding,
            credentialsPersistable
        )
        val method = methodsOf(gate).firstOrNull { candidate ->
            !candidate.isSynthetic &&
                normalized(candidate.name) == "blockReason" &&
                candidate.parameterTypes.size == 7 &&
                candidate.parameterTypes[6].name == FUNCTION0_NAME &&
                accepts(candidate.parameterTypes, args)
        } ?: throw AssertionError(missing)
        val result = invokeMethod(method, instance, args, missing)
        if (result == null) return null
        return result as? String ?: throw AssertionError("ConfigImportGate.blockReason did not return a String?")
    }

    /** ConfigBackupImportStep built with the explicit six-argument constructor (two predicates injected). */
    fun stepWithGates(
        currentUserId: () -> String?,
        currentUsername: () -> String?,
        effects: ConfigBackupImportEffects,
        strings: AppStrings,
        canPersist: () -> Boolean,
        allCredentialWritesPersisted: () -> Boolean
    ): ConfigBackupImportStep {
        val missing = "ConfigBackupImportStep with predicates constructor is not implemented yet"
        val args = arrayOf<Any?>(
            currentUserId,
            currentUsername,
            effects,
            strings,
            canPersist,
            allCredentialWritesPersisted
        )
        val constructor = ConfigBackupImportStep::class.java.declaredConstructors.firstOrNull { candidate ->
            !candidate.isSynthetic &&
                candidate.parameterTypes.size == 6 &&
                candidate.parameterTypes[0].name == FUNCTION0_NAME &&
                candidate.parameterTypes[1].name == FUNCTION0_NAME &&
                candidate.parameterTypes[2] == ConfigBackupImportEffects::class.java &&
                candidate.parameterTypes[3] == AppStrings::class.java &&
                candidate.parameterTypes[4].name == FUNCTION0_NAME &&
                candidate.parameterTypes[5].name == FUNCTION0_NAME &&
                accepts(candidate.parameterTypes, args)
        } ?: throw AssertionError(missing)
        val value = newInstance(constructor, args, missing)
        return value as? ConfigBackupImportStep
            ?: throw AssertionError("ConfigBackupImportStep constructor did not return a ConfigBackupImportStep")
    }

    /**
     * ConfigBackupImportStep built with canPersist but the default trailing
     * allCredentialWritesPersisted = { false }, through the synthetic default-arguments
     * constructor (..., Function0, Function0, int mask, DefaultConstructorMarker). The mask bit
     * 1 shl 5 selects the default for the sixth parameter.
     */
    fun stepWithDefaultAll(
        currentUserId: () -> String?,
        currentUsername: () -> String?,
        effects: ConfigBackupImportEffects,
        strings: AppStrings,
        canPersist: () -> Boolean
    ): ConfigBackupImportStep {
        val missing = "ConfigBackupImportStep default-tail constructor is not implemented yet"
        val constructor = ConfigBackupImportStep::class.java.declaredConstructors.firstOrNull { candidate ->
            candidate.parameterTypes.size == 8 &&
                candidate.parameterTypes[0].name == FUNCTION0_NAME &&
                candidate.parameterTypes[1].name == FUNCTION0_NAME &&
                candidate.parameterTypes[2] == ConfigBackupImportEffects::class.java &&
                candidate.parameterTypes[3] == AppStrings::class.java &&
                candidate.parameterTypes[4].name == FUNCTION0_NAME &&
                candidate.parameterTypes[5].name == FUNCTION0_NAME &&
                candidate.parameterTypes[6].name == "int" &&
                candidate.parameterTypes[7].name == "kotlin.jvm.internal.DefaultConstructorMarker"
        } ?: throw AssertionError(missing)
        val args = arrayOf<Any?>(
            currentUserId,
            currentUsername,
            effects,
            strings,
            canPersist,
            null,
            1 shl 5,
            null
        )
        val value = newInstance(constructor, args, missing)
        return value as? ConfigBackupImportStep
            ?: throw AssertionError("ConfigBackupImportStep default-tail constructor did not return a ConfigBackupImportStep")
    }

    /** Whether the general preferences carry PendingContainerWipe.NEW_CONTAINER_WIPE_KEY == true. */
    fun pendingContainerWipeRecorded(prefs: AppPreferences): Boolean {
        val missing = "AppPreferences.generalStore is not implemented yet"
        val field = readableField(AppPreferences::class.java, "generalStore", missing)
        val store = try {
            field.get(prefs)
        } catch (error: Throwable) {
            throw AssertionError(missing)
        }
        val key = PendingContainerWipe.NEW_CONTAINER_WIPE_KEY
        if (store is GeneralPrefsStore) {
            val recorded = try {
                store.getBoolean(key, false)
            } catch (_: Throwable) {
                null
            }
            if (recorded != null) return recorded
        }
        if (store is TestGeneralPrefsStore) {
            return store.booleanWrites.lastOrNull { it.first == key }?.second == true
        }
        return false
    }

    /** Calls AppPreferences.recordPendingImportRollbackWipe() and returns its Boolean result. */
    fun recordPendingImportRollbackWipe(prefs: AppPreferences): Boolean {
        val api = "AppPreferences.recordPendingImportRollbackWipe"
        val method = findMethod(AppPreferences::class.java, "recordPendingImportRollbackWipe", emptyArray<Any?>())
            ?: throw AssertionError("$api is not implemented yet")
        val value = invokeMethod(method, prefs, emptyArray<Any?>(), "$api is not implemented yet")
        return value as? Boolean ?: throw AssertionError("$api did not return a Boolean")
    }

    /**
     * Replaces ResilientSecretStore.pending with a LinkedHashMap whose remove(stuckKey) returns
     * null and whose containsKey(stuckKey) is always true, while every other operation stays
     * ordinary. C20 uses this to make a parked credential write impossible to discard.
     */
    fun makeParkedWriteUnremovable(prefs: AppPreferences, key: String) {
        replacePending(prefs, UnremovablePending(key))
    }

    /**
     * Replaces pending with a map whose remove(key) really drops the parked op, runs [onDrained]
     * (simulating a concurrent replay that landed the value on disk) and still returns null, so
     * the caller sees NOT_PARKED exactly as it does after a concurrent drain.
     */
    fun makeParkedWriteConcurrentlyDrained(
        prefs: AppPreferences,
        key: String,
        onDrained: () -> Unit
    ) {
        replacePending(prefs, DrainingPending(key, onDrained))
    }

    /**
     * Replaces pending with a map whose first [nullRemoves] remove(key) calls return null while
     * keeping the op parked; the following call removes it normally and returns the op, so a
     * bounded discard retry loop succeeds only after the requested number of attempts.
     */
    fun makeParkedWriteRemovableAfterNullRemoves(
        prefs: AppPreferences,
        key: String,
        nullRemoves: Int
    ) {
        replacePending(prefs, RetryRemovablePending(key, nullRemoves))
    }

    /** Replaces pending with a map that runs [onClear] before its entries are cleared. */
    fun makePendingObserveClear(prefs: AppPreferences, onClear: () -> Unit) {
        replacePending(prefs, ClearObservingPending(onClear))
    }

    /** True while the in-process import pending-wipe flag is set, read straight from the field. */
    fun pendingImportRollbackWipeFlag(prefs: AppPreferences): Boolean {
        val missing = "AppPreferences.pendingImportRollbackWipe is not implemented yet"
        val field = readableField(AppPreferences::class.java, "pendingImportRollbackWipe", missing)
        return try {
            field.getBoolean(prefs)
        } catch (error: Throwable) {
            throw AssertionError("$missing (${error.javaClass.simpleName})")
        }
    }

    /** ResilientSecretStore.hasDegradedFallback read straight from the wrapper. */
    fun resilientHasDegradedFallback(prefs: AppPreferences): Boolean =
        resilientStore(prefs).hasDegradedFallback

    private fun replacePending(prefs: AppPreferences, replacement: LinkedHashMap<String, Any?>) {
        val missing = "ResilientSecretStore.pending is not implemented yet"
        val store = resilientStore(prefs)
        val field = readableField(ResilientSecretStore::class.java, "pending", missing)
        val current = try {
            field.get(store)
        } catch (error: Throwable) {
            throw AssertionError(missing)
        }
        if (current is Map<*, *>) {
            for ((existingKey, existingValue) in current) {
                if (existingKey is String) replacement[existingKey] = existingValue
            }
        }
        try {
            field.set(store, replacement)
        } catch (error: Throwable) {
            throw AssertionError("ResilientSecretStore.pending could not be replaced (${error.javaClass.simpleName})")
        }
    }

    private class UnremovablePending(private val stuckKey: String) : LinkedHashMap<String, Any?>() {
        override fun remove(key: String): Any? =
            if (key == stuckKey) null else super.remove(key)

        override fun containsKey(key: String): Boolean =
            key == stuckKey || super.containsKey(key)
    }

    private class DrainingPending(
        private val drainedKey: String,
        private val onDrained: () -> Unit
    ) : LinkedHashMap<String, Any?>() {
        override fun remove(key: String): Any? {
            if (key != drainedKey) return super.remove(key)
            val removed = super.remove(key)
            if (removed != null) onDrained()
            return null
        }
    }

    private class RetryRemovablePending(
        private val keyToRemove: String,
        private var nullRemovesLeft: Int
    ) : LinkedHashMap<String, Any?>() {
        override fun remove(key: String): Any? {
            if (key == keyToRemove && nullRemovesLeft > 0) {
                nullRemovesLeft--
                return null
            }
            return super.remove(key)
        }
    }

    private class ClearObservingPending(
        private val onClear: () -> Unit
    ) : LinkedHashMap<String, Any?>() {
        override fun clear() {
            onClear()
            super.clear()
        }
    }
}
