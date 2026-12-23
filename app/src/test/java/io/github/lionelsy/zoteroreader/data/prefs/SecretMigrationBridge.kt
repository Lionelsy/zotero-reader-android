package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Proxy
import java.lang.reflect.WildcardType

/**
 * Reflection bridge for the JVM behaviour tests of the legacy-container migration.
 *
 * The production types do not exist yet when the red tests are written, so the tests resolve
 * them at run time: every missing type, constructor, constant, enum or property fails with an
 * [AssertionError] naming what is missing. Once the implementation lands the same calls go to
 * the production classes. No production source text is read; the contract resolved here is the
 * one fixed by the task design:
 *
 *  - `PendingContainerWipe(generalStore, delaysMs, sleep, onRetry, recordKey = KEY)` with
 *    `NEW_CONTAINER_WIPE_KEY` and `LEGACY_CLEANUP_KEY` beside `KEY`.
 *  - `SecretMigration.kt`:
 *      `LegacySecretContainerReader { exists(); readKnownEntries() }`
 *      `SecretMigrationTarget { exists(); readAllEntries(); writeEntriesAtomically(entries);
 *        deleteNewContainer() }`
 *      `LegacyMigrationStatus` and `LegacyMigrationResult(status, migratedEntryCount,
 *        legacyCleanup, legacyCleanupPending, errorType, rollbackSucceeded, verifiedMarkerSet)`
 *      `AndroidLegacySecretContainerReader(context)`
 *      `LegacySecretMigration(legacyReader, target, destroyLegacyContainer, legacyWipe,
 *        legacyCleanup, newActiveWipeRecorded, generalStore, delaysMs, sleep, onRetry,
 *        recordNonFatal)` with `migrate()` and `SECRET_STORE_V2_VERIFIED_KEY`
 *      `LegacySecretCleanupCoordinator` implementing `LegacySecretCleanupHook` with
 *        `LegacyCleanupAttempt(attempted, outcome, residualReadable, retryRecorded,
 *        destroyedReadableContainer)`
 *  - `ResilientSecretStore.legacyCleanupHook` property.
 */
internal object SecretMigrationBridge {
    private const val PKG = "io.github.lionelsy.zoteroreader.data.prefs"

    private fun loadOrNull(simple: String): Class<*>? =
        try {
            Class.forName("$PKG.$simple")
        } catch (_: Throwable) {
            null
        }

    fun productionClass(simple: String): Class<*> =
        loadOrNull(simple) ?: throw AssertionError("Production type $simple is not implemented on this branch yet")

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

    private fun methodsOf(cls: Class<*>): List<Method> {
        val result = ArrayList<Method>()
        var current: Class<*>? = cls
        while (current != null) {
            current.declaredMethods.forEach { result.add(it) }
            current = current.superclass
        }
        cls.interfaces.forEach { iface ->
            iface.declaredMethods.forEach { result.add(it) }
        }
        return result
    }

    private inline fun <T> unwrapInvocation(block: () -> T): T =
        try {
            block()
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }

    fun invoke(target: Any, name: String, vararg args: Any?): Any? {
        val method = methodsOf(target.javaClass).firstOrNull { method ->
            !method.isSynthetic &&
                normalized(method.name) == name &&
                !Modifier.isStatic(method.modifiers) &&
                accepts(method.parameterTypes, arrayOf(*args))
        } ?: throw AssertionError("Method $name not found on ${target.javaClass.name} with ${args.size} argument(s)")
        method.isAccessible = true
        return unwrapInvocation { method.invoke(target, *args) }
    }

    private fun invokeOn(target: Any, method: Method, args: Array<Any?>): Any? {
        method.isAccessible = true
        return unwrapInvocation { method.invoke(target, *args) }
    }

    // ---- constants ----

    private fun fieldMatches(actual: String, wanted: String): Boolean =
        actual == wanted || normalized(actual) == wanted

    private fun readStringField(owner: Class<*>, instance: Any?, name: String): String? {
        for (field in owner.declaredFields) {
            if (!fieldMatches(field.name, name)) continue
            if (instance == null && !Modifier.isStatic(field.modifiers)) continue
            if (instance != null && Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val value = field.get(instance)
            if (value is String) return value
        }
        return null
    }

    private fun findStringConstant(cls: Class<*>, name: String): String? {
        // const val in a companion object is a static field on the containing class.
        for (field in cls.declaredFields) {
            if (!Modifier.isStatic(field.modifiers)) continue
            if (!fieldMatches(field.name, name)) continue
            field.isAccessible = true
            val value = field.get(null)
            if (value is String) return value
        }
        val companionField = cls.declaredFields.firstOrNull {
            it.name == "Companion" && Modifier.isStatic(it.modifiers)
        }
        if (companionField != null) {
            companionField.isAccessible = true
            val companion = companionField.get(null)
            if (companion != null) {
                readStringField(companion.javaClass, companion, name)?.let { return it }
            }
        }
        val instanceField = cls.declaredFields.firstOrNull {
            it.name == "INSTANCE" && Modifier.isStatic(it.modifiers)
        }
        if (instanceField != null) {
            instanceField.isAccessible = true
            val instance = instanceField.get(null)
            if (instance != null) {
                readStringField(cls, instance, name)?.let { return it }
            }
        }
        return null
    }

    fun constantString(className: String, name: String): String {
        val cls = productionClass(className)
        return findStringConstant(cls, name)
            ?: throw AssertionError("Constant $className.$name is not implemented on this branch yet")
    }

    fun constantStringFrom(classNames: List<String>, name: String): String {
        var foundClass = false
        for (className in classNames) {
            val cls = loadOrNull(className) ?: continue
            foundClass = true
            findStringConstant(cls, name)?.let { return it }
        }
        if (!foundClass) {
            throw AssertionError("Production type ${classNames.first()} is not implemented on this branch yet")
        }
        throw AssertionError("Constant $name is not implemented on this branch yet")
    }

    fun keyConstant(): String = constantString("PendingContainerWipe", "KEY")

    fun newContainerWipeKey(): String =
        constantString("PendingContainerWipe", "NEW_CONTAINER_WIPE_KEY")

    fun legacyCleanupKey(): String =
        constantString("PendingContainerWipe", "LEGACY_CLEANUP_KEY")

    fun verifiedMarkerKey(): String =
        constantStringFrom(listOf("LegacySecretMigration", "SecretMigrationKt"), "SECRET_STORE_V2_VERIFIED_KEY")

    // ---- PendingContainerWipe with recordKey ----

    fun pendingWipe(
        generalStore: GeneralPrefsStore,
        recordKey: String? = null,
        delaysMs: List<Long> = listOf(150L, 400L, 1000L),
        sleep: (Long) -> Unit = {},
        onRetry: (Throwable) -> Unit = {}
    ): PendingContainerWipe {
        val resolvedKey = recordKey ?: keyConstant()
        val cls = PendingContainerWipe::class.java
        val args = arrayOf<Any?>(generalStore, delaysMs, sleep, onRetry, resolvedKey)
        val constructor = cls.declaredConstructors.firstOrNull { ctor ->
            !ctor.isSynthetic && accepts(ctor.parameterTypes, args)
        } ?: throw AssertionError(
            "PendingContainerWipe(generalStore, delaysMs, sleep, onRetry, recordKey) is not implemented on this branch yet"
        )
        constructor.isAccessible = true
        return unwrapInvocation { constructor.newInstance(*args) } as PendingContainerWipe
    }

    // ---- LegacySecretContainerReader / SecretMigrationTarget proxies ----

    internal fun legacyReaderProxy(
        exists: () -> Boolean,
        readKnownEntries: () -> Map<String, SecretEntry>,
        artifactsPresent: (() -> Boolean)? = null,
        readableArtifactsPresent: (() -> Boolean)? = null
    ): Any {
        val iface = productionClass("LegacySecretContainerReader")
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, rawArgs ->
            val args = rawArgs ?: emptyArray<Any?>()
            when (normalized(method.name)) {
                "exists" -> exists()
                "readKnownEntries" -> readKnownEntries()
                "artifactsPresent" -> (artifactsPresent ?: exists)()
                "readableArtifactsPresent" ->
                    (readableArtifactsPresent ?: artifactsPresent ?: exists)()
                "toString" -> "FakeLegacySecretContainerReader"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected LegacySecretContainerReader method ${method.name}")
            }
        }
    }

    internal fun migrationTargetProxy(
        exists: () -> Boolean,
        readAllEntries: () -> Map<String, SecretEntry>,
        writeEntriesAtomically: (Map<String, SecretEntry>) -> Unit,
        deleteNewContainer: () -> Boolean
    ): Any {
        val iface = productionClass("SecretMigrationTarget")
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, rawArgs ->
            val args = rawArgs ?: emptyArray<Any?>()
            when (normalized(method.name)) {
                "exists" -> exists()
                "readAllEntries" -> readAllEntries()
                "writeEntriesAtomically" -> {
                    @Suppress("UNCHECKED_CAST")
                    writeEntriesAtomically(args[0] as Map<String, SecretEntry>)
                    null
                }
                "deleteNewContainer" -> deleteNewContainer()
                "toString" -> "FakeSecretMigrationTarget"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected SecretMigrationTarget method ${method.name}")
            }
        }
    }

    // ---- LegacySecretMigration ----

    private fun genericText(ctor: Constructor<*>, index: Int): String {
        val type = ctor.genericParameterTypes.getOrNull(index) ?: return ""
        return describeGeneric(type)
    }

    private fun describeGeneric(type: java.lang.reflect.Type): String = when (type) {
        is Class<*> -> type.name
        is ParameterizedType -> {
            val owner = (type.rawType as? Class<*>)?.name ?: type.rawType.typeName
            val args = type.actualTypeArguments.joinToString(",") { describeGeneric(it) }
            "$owner<$args>"
        }
        is WildcardType -> {
            val upper = type.upperBounds.joinToString(",") { describeGeneric(it) }
            "? extends $upper"
        }
        else -> type.typeName
    }

    private fun isFunction0(param: Class<*>): Boolean =
        param.name == "kotlin.jvm.functions.Function0"

    private fun isFunction1(param: Class<*>): Boolean =
        param.name == "kotlin.jvm.functions.Function1"

    private fun isFunction2(param: Class<*>): Boolean =
        param.name == "kotlin.jvm.functions.Function2"

    fun createMigration(
        legacyReader: Any,
        target: Any,
        destroyLegacyContainer: () -> ContainerDestruction,
        legacyWipe: PendingContainerWipe,
        legacyCleanup: PendingContainerWipe,
        newActiveWipeRecorded: () -> Boolean,
        generalStore: GeneralPrefsStore,
        delaysMs: List<Long> = listOf(150L, 400L, 1000L),
        sleep: (Long) -> Unit = {},
        onRetry: (Throwable) -> Unit = {},
        recordNonFatal: (Throwable) -> Unit = {}
    ): Any {
        val cls = productionClass("LegacySecretMigration")
        val readerIface = productionClass("LegacySecretContainerReader")
        val targetIface = productionClass("SecretMigrationTarget")
        val recordNonFatalTwoArg: (String, Throwable) -> Unit = { _, error -> recordNonFatal(error) }
        val constructors = cls.declaredConstructors
            .filter { !it.isSynthetic && it.parameterTypes.none { p -> p.simpleName == "DefaultConstructorMarker" } }
            .sortedByDescending { it.parameterCount }
        for (ctor in constructors) {
            val params = ctor.parameterTypes
            if (params.isEmpty()) continue
            var wipeIndex = 0
            var function0Index = 0
            var throwableFunctionIndex = 0
            var function1Index = 0
            val args = arrayOfNulls<Any?>(params.size)
            var matched = true
            for (index in params.indices) {
                val param = params[index]
                val generic = genericText(ctor, index).lowercase()
                when {
                    readerIface.isAssignableFrom(param) || param.isAssignableFrom(readerIface) ->
                        args[index] = legacyReader
                    targetIface.isAssignableFrom(param) || param.isAssignableFrom(targetIface) ->
                        args[index] = target
                    param == PendingContainerWipe::class.java -> {
                        args[index] = if (wipeIndex == 0) legacyWipe else legacyCleanup
                        wipeIndex++
                    }
                    param == GeneralPrefsStore::class.java -> args[index] = generalStore
                    java.util.List::class.java.isAssignableFrom(param) -> args[index] = delaysMs
                    isFunction0(param) -> {
                        val isDestroy = generic.contains("containerdestruction") ||
                            (!generic.contains("boolean") && function0Index == 0)
                        args[index] = if (isDestroy) destroyLegacyContainer else newActiveWipeRecorded
                        function0Index++
                    }
                    isFunction1(param) -> {
                        val occurrence = function1Index++
                        args[index] = when {
                            generic.contains("long") -> sleep
                            generic.contains("throwable") || generic.contains("exception") ->
                                if (throwableFunctionIndex++ == 0) {
                                    onRetry
                                } else {
                                    val fn: (Throwable) -> Unit = recordNonFatal
                                    fn
                                }
                            else -> when (occurrence) {
                                0 -> sleep
                                1 -> onRetry
                                else -> {
                                    val fn: (Throwable) -> Unit = recordNonFatal
                                    fn
                                }
                            }
                        }
                    }
                    isFunction2(param) -> args[index] = recordNonFatalTwoArg
                    else -> {
                        matched = false
                        break
                    }
                }
            }
            if (!matched) continue
            if (wipeIndex < 2 || function0Index < 1) continue
            ctor.isAccessible = true
            return unwrapInvocation { ctor.newInstance(*args) }
        }
        throw AssertionError(
            "LegacySecretMigration constructor (legacyReader, target, destroyLegacyContainer, " +
                "legacyWipe, legacyCleanup, newActiveWipeRecorded, generalStore, delaysMs, sleep, " +
                "onRetry, recordNonFatal) is not implemented on this branch yet"
        )
    }

    fun migrate(migration: Any): Any =
        invoke(migration, "migrate")
            ?: throw AssertionError("LegacySecretMigration.migrate() returned null")

    private fun readProperty(target: Any, fieldName: String): Any? {
        val getterName = "get" + fieldName.replaceFirstChar { it.uppercaseChar() }
        val method = methodsOf(target.javaClass).firstOrNull { method ->
            !method.isSynthetic &&
                method.parameterCount == 0 &&
                !Modifier.isStatic(method.modifiers) &&
                (normalized(method.name) == getterName || normalized(method.name) == fieldName)
        }
        if (method != null) return invokeOn(target, method, emptyArray())
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            val field = cls.declaredFields.firstOrNull { it.name == fieldName }
            if (field != null) {
                field.isAccessible = true
                return field.get(target)
            }
            cls = cls.superclass
        }
        throw AssertionError("Property $fieldName is not implemented on ${target.javaClass.name} yet")
    }

    fun statusName(result: Any): String {
        val status = readProperty(result, "status")
            ?: throw AssertionError("LegacyMigrationResult.status is null")
        val enumClass = productionClass("LegacyMigrationStatus")
        if (!enumClass.isInstance(status)) {
            throw AssertionError("LegacyMigrationResult.status is not a LegacyMigrationStatus")
        }
        return (status as Enum<*>).name
    }

    fun migratedEntryCount(result: Any): Int =
        readProperty(result, "migratedEntryCount") as? Int
            ?: throw AssertionError("LegacyMigrationResult.migratedEntryCount is not an Int")

    fun legacyCleanup(result: Any): ContainerDestruction? =
        readProperty(result, "legacyCleanup") as? ContainerDestruction

    fun legacyCleanupPending(result: Any): Boolean =
        readProperty(result, "legacyCleanupPending") as? Boolean
            ?: throw AssertionError("LegacyMigrationResult.legacyCleanupPending is not a Boolean")

    fun errorType(result: Any): String? = readProperty(result, "errorType") as? String

    fun rollbackSucceeded(result: Any): Boolean =
        readProperty(result, "rollbackSucceeded") as? Boolean
            ?: throw AssertionError("LegacyMigrationResult.rollbackSucceeded is not a Boolean")

    fun verifiedMarkerSet(result: Any): Boolean =
        readProperty(result, "verifiedMarkerSet") as? Boolean
            ?: throw AssertionError("LegacyMigrationResult.verifiedMarkerSet is not a Boolean")

    // ---- AndroidLegacySecretContainerReader ----

    fun androidLegacyReader(context: Context): Any {
        val cls = productionClass("AndroidLegacySecretContainerReader")
        val constructor = cls.declaredConstructors.firstOrNull { ctor ->
            !ctor.isSynthetic && ctor.parameterCount == 1 &&
                ctor.parameterTypes[0].isInstance(context)
        } ?: throw AssertionError("AndroidLegacySecretContainerReader(Context) constructor is not implemented yet")
        constructor.isAccessible = true
        return unwrapInvocation { constructor.newInstance(context) }
    }

    /**
     * Two-argument reader used by tests that pin the API-level branching (`sdkInt <= 30` is a
     * transient missing key, `sdkInt >= 31` is permanent). The production constructor is
     * `@JvmOverloads (Context, sdkInt: Int = ...)`, so the explicit two-argument constructor exists
     * without a default marker; on the baseline only the one-argument constructor exists and this
     * throws an [AssertionError] naming the missing contract.
     */
    fun androidLegacyReaderWithSdk(context: Context, sdkInt: Int): LegacySecretContainerReader {
        val cls = productionClass("AndroidLegacySecretContainerReader")
        val constructor = cls.declaredConstructors.firstOrNull { ctor ->
            !ctor.isSynthetic && ctor.parameterCount == 2 &&
                ctor.parameterTypes[0].isInstance(context) &&
                ctor.parameterTypes[1] == java.lang.Integer.TYPE
        } ?: throw AssertionError(
            "AndroidLegacySecretContainerReader(Context, int) constructor is not implemented yet"
        )
        constructor.isAccessible = true
        return unwrapInvocation { constructor.newInstance(context, sdkInt) } as LegacySecretContainerReader
    }

    fun readerExists(reader: Any): Boolean =
        invoke(reader, "exists") as? Boolean
            ?: throw AssertionError("LegacySecretContainerReader.exists() did not return a Boolean")

    @Suppress("UNCHECKED_CAST")
    fun readerReadKnownEntries(reader: Any): Map<String, SecretEntry> =
        invoke(reader, "readKnownEntries") as? Map<String, SecretEntry>
            ?: throw AssertionError("LegacySecretContainerReader.readKnownEntries() did not return a Map")

    // ---- destroyLegacySecretContainer with an explicit sdkInt ----

    /**
     * Calls the top-level `destroyLegacySecretContainer(context, sdkInt)` compiled into
     * `SecretMigrationKt`. The explicit two-argument static method exists only once the production
     * function gained the `sdkInt` parameter; on the baseline it is missing and this throws an
     * [AssertionError] naming the missing contract.
     */
    fun destroyLegacySecretContainer(context: Context, sdkInt: Int): ContainerDestruction {
        val facade = loadOrNull("SecretMigrationKt")
            ?: throw AssertionError("SecretMigrationKt is not implemented on this branch yet")
        val args = arrayOf<Any?>(context, sdkInt)
        val method = methodsOf(facade).firstOrNull { method ->
            !method.isSynthetic &&
                normalized(method.name) == "destroyLegacySecretContainer" &&
                Modifier.isStatic(method.modifiers) &&
                accepts(method.parameterTypes, args)
        } ?: throw AssertionError("destroyLegacySecretContainer with sdkInt is not implemented yet")
        method.isAccessible = true
        val result = unwrapInvocation { method.invoke(null, *args) }
        return result as? ContainerDestruction
            ?: throw AssertionError("destroyLegacySecretContainer must return ContainerDestruction")
    }

    // ---- ResilientSecretStore legacy cleanup hook ----

    fun legacyCleanupAttempt(
        attempted: Boolean,
        outcome: ContainerDestruction?,
        residualReadable: Boolean,
        retryRecorded: Boolean,
        destroyedReadableContainer: Boolean =
            attempted && !residualReadable && outcome?.secretsGone == true
    ): Any {
        val cls = productionClass("LegacyCleanupAttempt")
        val args = arrayOf<Any?>(
            attempted,
            outcome,
            residualReadable,
            retryRecorded,
            destroyedReadableContainer
        )
        val constructor = cls.declaredConstructors.firstOrNull { ctor ->
            !ctor.isSynthetic && accepts(ctor.parameterTypes, args)
        } ?: throw AssertionError(
            "LegacyCleanupAttempt(attempted, outcome, residualReadable, retryRecorded, " +
                "destroyedReadableContainer) constructor is not implemented yet"
        )
        constructor.isAccessible = true
        return unwrapInvocation { constructor.newInstance(*args) }
    }

    fun legacyCleanupHook(retryForUserAction: () -> Any): Any {
        val iface = productionClass("LegacySecretCleanupHook")
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, rawArgs ->
            val args = rawArgs ?: emptyArray<Any?>()
            when (normalized(method.name)) {
                "retryForUserAction" -> retryForUserAction()
                "toString" -> "FakeLegacySecretCleanupHook"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected LegacySecretCleanupHook method ${method.name}")
            }
        }
    }

    fun attachLegacyCleanupHook(store: ResilientSecretStore, hook: Any?) {
        val setter = methodsOf(store.javaClass).firstOrNull { method ->
            !method.isSynthetic &&
                normalized(method.name) == "setLegacyCleanupHook" &&
                method.parameterTypes.size == 1
        }
        if (setter != null) {
            invokeOn(store, setter, arrayOf(hook))
            return
        }
        var cls: Class<*>? = store.javaClass
        while (cls != null) {
            val field = cls.declaredFields.firstOrNull { it.name == "legacyCleanupHook" }
            if (field != null) {
                field.isAccessible = true
                field.set(store, hook)
                return
            }
            cls = cls.superclass
        }
        throw AssertionError("ResilientSecretStore.legacyCleanupHook is not implemented on this branch yet")
    }

    fun attemptAttempted(attempt: Any): Boolean =
        readProperty(attempt, "attempted") as? Boolean
            ?: throw AssertionError("LegacyCleanupAttempt.attempted is not a Boolean")

    fun attemptOutcome(attempt: Any): ContainerDestruction? =
        readProperty(attempt, "outcome") as? ContainerDestruction

    fun attemptResidualReadable(attempt: Any): Boolean =
        readProperty(attempt, "residualReadable") as? Boolean
            ?: throw AssertionError("LegacyCleanupAttempt.residualReadable is not a Boolean")

    fun attemptRetryRecorded(attempt: Any): Boolean =
        readProperty(attempt, "retryRecorded") as? Boolean
            ?: throw AssertionError("LegacyCleanupAttempt.retryRecorded is not a Boolean")

    fun attemptDestroyedReadableContainer(attempt: Any): Boolean =
        readProperty(attempt, "destroyedReadableContainer") as? Boolean
            ?: throw AssertionError("LegacyCleanupAttempt.destroyedReadableContainer is not a Boolean")

    // ---- LegacySecretCleanupCoordinator ----

    fun createCoordinator(
        generalStore: GeneralPrefsStore,
        destroyLegacyContainer: () -> ContainerDestruction,
        legacyArtifactsPresent: () -> Boolean,
        delaysMs: List<Long> = listOf(150L, 400L, 1000L),
        sleep: (Long) -> Unit = {},
        onRetry: (Throwable) -> Unit = {},
        legacyReadableContainerPresent: (() -> Boolean)? = null
    ): Any {
        val cls = productionClass("LegacySecretCleanupCoordinator")
        val hookIface = productionClass("LegacySecretCleanupHook")
        val cleanupWipe = pendingWipe(
            generalStore = generalStore,
            recordKey = legacyCleanupKey(),
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = onRetry
        )
        val readableContainerPresent = legacyReadableContainerPresent ?: legacyArtifactsPresent
        val constructors = cls.declaredConstructors
            .filter { !it.isSynthetic && it.parameterTypes.none { p -> p.simpleName == "DefaultConstructorMarker" } }
            .sortedByDescending { it.parameterCount }
        for (ctor in constructors) {
            val params = ctor.parameterTypes
            val args = arrayOfNulls<Any?>(params.size)
            var function0Index = 0
            var function1Index = 0
            var hasStoreOrWipe = false
            var hasDestroy = false
            var hasArtifacts = false
            var matched = true
            for (index in params.indices) {
                val param = params[index]
                val generic = genericText(ctor, index)
                when {
                    param == GeneralPrefsStore::class.java -> {
                        args[index] = generalStore
                        hasStoreOrWipe = true
                    }
                    param == PendingContainerWipe::class.java -> {
                        args[index] = cleanupWipe
                        hasStoreOrWipe = true
                    }
                    java.util.List::class.java.isAssignableFrom(param) -> args[index] = delaysMs
                    isFunction0(param) -> {
                        val destroy = generic.contains("ContainerDestruction") ||
                            (!generic.contains("Boolean") && (generic.isEmpty() || function0Index == 0))
                        if (destroy) {
                            args[index] = destroyLegacyContainer
                            hasDestroy = true
                        } else if (!hasArtifacts) {
                            args[index] = legacyArtifactsPresent
                            hasArtifacts = true
                        } else {
                            args[index] = readableContainerPresent
                        }
                        function0Index++
                    }
                    isFunction1(param) -> {
                        val lower = generic.lowercase()
                        args[index] = when {
                            lower.contains("long") -> sleep
                            lower.contains("throwable") || lower.contains("exception") -> onRetry
                            function1Index == 0 -> sleep
                            else -> onRetry
                        }
                        function1Index++
                    }
                    else -> {
                        matched = false
                        break
                    }
                }
            }
            if (!matched || !hasStoreOrWipe || !hasDestroy || !hasArtifacts) continue
            ctor.isAccessible = true
            val instance = unwrapInvocation { ctor.newInstance(*args) }
            if (!hookIface.isInstance(instance)) {
                throw AssertionError("LegacySecretCleanupCoordinator must implement LegacySecretCleanupHook")
            }
            return instance
        }
        throw AssertionError(
            "LegacySecretCleanupCoordinator(generalStore, destroyLegacyContainer, " +
                "legacyArtifactsPresent, delaysMs, sleep, onRetry) is not implemented on this branch yet"
        )
    }

    fun retryForUserAction(coordinator: Any): Any =
        invoke(coordinator, "retryForUserAction")
            ?: throw AssertionError("LegacySecretCleanupCoordinator.retryForUserAction() returned null")
}
