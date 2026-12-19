package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.domain.AppStrings
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Reflection bridge for the JVM behaviour tests of the app startup secret-store orchestration.
 *
 * The production types `SecretStoreStartup` and `SecretStoreStartupResult` do not exist yet when
 * the red tests are written, so the tests resolve them at run time: every missing type, constructor
 * or property fails with an [AssertionError] naming what is missing. Once the implementation lands
 * the same calls go to the production classes. No production source text is read.
 *
 * Contract resolved here (fixed by the task design):
 *  - `SecretStoreStartup` has a 12-parameter constructor, in this fixed order:
 *      0. `strings: AppStrings`
 *      1. `generalStore: GeneralPrefsStore`
 *      2. `legacyReader: LegacySecretContainerReader`
 *      3. `migrationTarget: SecretMigrationTarget`
 *      4. `legacyDestroyer: () -> ContainerDestruction`
 *      5. `newDestroyer: () -> ContainerDestruction`
 *      6. `resetNewContainerFiles: () -> Boolean`
 *      7. `openNewStore: () -> SecretStore`
 *      8. `legacyArtifactsPresent: () -> Boolean`
 *      9. `delaysMs: List<Long>`
 *     10. `sleep: (Long) -> Unit`
 *     11. `recordNonFatal: (String, Throwable) -> Unit`
 *    (five Function0 parameters at indexes 4..8).
 *  - `SecretStoreStartup.start(): SecretStoreStartupResult`
 *  - `SecretStoreStartupResult(secretStore, initFailure, error, migrationStatus)`
 *  - `AppPreferences.StoreInitFailure.migrationPending: Boolean`
 */
internal object SecretStartupBridge {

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
        return result
    }

    private inline fun <T> unwrapInvocation(block: () -> T): T =
        try {
            block()
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }

    private fun startupShapeMatches(types: Array<Class<*>>): Boolean {
        if (types.size != 12) return false
        val function0 = Class.forName("kotlin.jvm.functions.Function0")
        val function1 = Class.forName("kotlin.jvm.functions.Function1")
        val function2 = Class.forName("kotlin.jvm.functions.Function2")
        val expected: List<Class<*>> = listOf(
            AppStrings::class.java,
            GeneralPrefsStore::class.java,
            LegacySecretContainerReader::class.java,
            SecretMigrationTarget::class.java,
            function0,
            function0,
            function0,
            function0,
            function0,
            java.util.List::class.java,
            function1,
            function2
        )
        return expected.indices.all { boxed(types[it]) == boxed(expected[it]) }
    }

    fun createStartup(
        strings: AppStrings,
        generalStore: GeneralPrefsStore,
        legacyReader: LegacySecretContainerReader,
        migrationTarget: SecretMigrationTarget,
        legacyDestroyer: () -> ContainerDestruction,
        newDestroyer: () -> ContainerDestruction,
        resetNewContainerFiles: () -> Boolean,
        openNewStore: () -> SecretStore,
        legacyArtifactsPresent: () -> Boolean,
        delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
        sleep: (Long) -> Unit = {},
        recordNonFatal: (String, Throwable) -> Unit = { _, _ -> }
    ): Any {
        val cls = productionClass("SecretStoreStartup")
        val args = arrayOf<Any?>(
            strings,
            generalStore,
            legacyReader,
            migrationTarget,
            legacyDestroyer,
            newDestroyer,
            resetNewContainerFiles,
            openNewStore,
            legacyArtifactsPresent,
            delaysMs,
            sleep,
            recordNonFatal
        )
        val constructor = cls.declaredConstructors.firstOrNull { ctor ->
            !ctor.isSynthetic &&
                ctor.parameterCount == 12 &&
                startupShapeMatches(ctor.parameterTypes) &&
                accepts(ctor.parameterTypes, args)
        } ?: throw AssertionError(
            "SecretStoreStartup 12-parameter constructor (AppStrings, GeneralPrefsStore, " +
                "LegacySecretContainerReader, SecretMigrationTarget, legacyDestroyer, newDestroyer, " +
                "resetNewContainerFiles, openNewStore, legacyArtifactsPresent, delaysMs, sleep, " +
                "recordNonFatal) is not implemented on this branch yet"
        )
        constructor.isAccessible = true
        return unwrapInvocation { constructor.newInstance(*args) }
    }

    fun start(startup: Any): Any {
        val method = methodsOf(startup.javaClass).firstOrNull { method ->
            !method.isSynthetic &&
                normalized(method.name) == "start" &&
                !Modifier.isStatic(method.modifiers) &&
                method.parameterCount == 0
        } ?: throw AssertionError("SecretStoreStartup.start() is not implemented on this branch yet")
        method.isAccessible = true
        return unwrapInvocation { method.invoke(startup) }
            ?: throw AssertionError("SecretStoreStartup.start() returned null")
    }

    private fun readProperty(target: Any, fieldName: String): Any? {
        val getterName = "get" + fieldName.replaceFirstChar { it.uppercaseChar() }
        val method = methodsOf(target.javaClass).firstOrNull { method ->
            !method.isSynthetic &&
                method.parameterCount == 0 &&
                !Modifier.isStatic(method.modifiers) &&
                (normalized(method.name) == getterName || normalized(method.name) == fieldName)
        }
        if (method != null) {
            method.isAccessible = true
            return unwrapInvocation { method.invoke(target) }
        }
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            val field = cls.declaredFields.firstOrNull { it.name == fieldName }
            if (field != null) {
                field.isAccessible = true
                return field.get(target)
            }
            cls = cls.superclass
        }
        throw AssertionError(
            "Property $fieldName is not implemented on ${target.javaClass.name} on this branch yet"
        )
    }

    fun resultSecretStore(result: Any): SecretStore {
        val value = readProperty(result, "secretStore")
            ?: throw AssertionError("SecretStoreStartupResult.secretStore is null")
        return value as? SecretStore
            ?: throw AssertionError("SecretStoreStartupResult.secretStore must implement SecretStore")
    }

    fun resultInitFailure(result: Any): Any? = readProperty(result, "initFailure")

    fun resultError(result: Any): String? {
        val value = readProperty(result, "error")
        if (value != null && value !is String) {
            throw AssertionError("SecretStoreStartupResult.error must be a String or null")
        }
        return value as String?
    }

    fun resultMigrationStatus(result: Any): LegacyMigrationStatus? {
        val value = readProperty(result, "migrationStatus") ?: return null
        return value as? LegacyMigrationStatus
            ?: throw AssertionError("SecretStoreStartupResult.migrationStatus must be a LegacyMigrationStatus or null")
    }

    fun initFailureMigrationPending(initFailure: Any): Boolean {
        val value = readProperty(initFailure, "migrationPending")
        return value as? Boolean
            ?: throw AssertionError(
                "AppPreferences.StoreInitFailure.migrationPending is not implemented as a Boolean on this branch yet"
            )
    }

    fun initFailurePendingWipe(initFailure: Any): String? {
        val value = readProperty(initFailure, "pendingWipe") ?: return null
        return (value as? Enum<*>)?.name
            ?: throw AssertionError("AppPreferences.StoreInitFailure.pendingWipe must be a PendingWipe or null")
    }

    fun initFailureErrorType(initFailure: Any): String? {
        val value = readProperty(initFailure, "errorType")
        if (value != null && value !is String) {
            throw AssertionError("AppPreferences.StoreInitFailure.errorType must be a String or null")
        }
        return value as String?
    }
}
