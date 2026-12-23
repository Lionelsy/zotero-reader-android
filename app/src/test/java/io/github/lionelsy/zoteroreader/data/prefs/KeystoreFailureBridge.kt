package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Reflection bridge for the JVM behaviour tests of the P1-10 Keystore failure classification.
 *
 * The precise classifier, its rule object, the permanent-signal exception and the sdk-aware legacy
 * reader do not exist yet when the red tests are written, so the tests resolve them at run time
 * instead of failing to compile: while an implementation is missing, every call fails with an
 * [AssertionError] naming what is missing, and once it lands the same calls reach the real
 * production code. No production source text is read; the contract resolved here is the one fixed
 * by the task design (WAVE1-CONTRACT-v2 §2.3 / §5.2.1):
 *
 *  - `SecretFailureClassifier.classifyWithSdk(error: Throwable, sdkInt: Int): SecretFailureKind`
 *  - `SecretFailureRules` object: `isAndroidKeyStoreException`,
 *    `keyStoreCodeMethod`, `isPermanentKeyStoreCode`, `classifyKeyStoreErrorCode`,
 *    `classifyKeyStoreThrowable`, `readIntMember`
 *  - `SecretFailureClassifierKt.secretErrorTypeName(error: Throwable): String`
 *  - `SecretKeyPermanentlyUnusableException(message: String) : UnrecoverableKeyException`
 *  - `AndroidLegacySecretContainerReader(context: Context, sdkInt: Int)`
 *  - `SecretFailureMessages` constants (optional helper)
 *
 * Kotlin lambdas are handed to the reflective calls directly: a `(String) -> Int?` lambda is a
 * `kotlin.jvm.functions.Function1` instance and a `(Throwable, String) -> Int?` lambda is a
 * `Function2`, which is exactly the JVM parameter type of the production rule functions.
 */
internal object KeystoreFailureBridge {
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

    private fun findMethod(
        cls: Class<*>,
        name: String,
        args: Array<Any?>,
        requireStatic: Boolean? = null
    ): Method? = methodsOf(cls).firstOrNull { method ->
        !method.isSynthetic &&
            normalized(method.name) == name &&
            (requireStatic == null || Modifier.isStatic(method.modifiers) == requireStatic) &&
            accepts(method.parameterTypes, args)
    }

    private inline fun <T> unwrapInvocation(block: () -> T): T =
        try {
            block()
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }

    private fun objectInstanceOrNull(cls: Class<*>): Any? {
        val field = cls.declaredFields.firstOrNull { it.name == "INSTANCE" && Modifier.isStatic(it.modifiers) }
            ?: return null
        field.isAccessible = true
        return field.get(null)
    }

    private fun objectInstance(simple: String): Any {
        val cls = productionClass(simple)
        return objectInstanceOrNull(cls) ?: throw AssertionError("$simple is not a Kotlin object")
    }

    // ---- SecretFailureClassifier.classifyWithSdk ----

    fun classifyWithSdk(error: Throwable, sdkInt: Int): SecretFailureKind {
        val cls = productionClass("SecretFailureClassifier")
        val method = findMethod(cls, "classifyWithSdk", arrayOf<Any?>(error, sdkInt), requireStatic = false)
            ?: throw AssertionError(
                "SecretFailureClassifier.classifyWithSdk(Throwable, int) is not implemented on this branch yet"
            )
        method.isAccessible = true
        val instance = objectInstance("SecretFailureClassifier")
        val result = unwrapInvocation { method.invoke(instance, error, sdkInt) }
        return result as? SecretFailureKind
            ?: throw AssertionError("SecretFailureClassifier.classifyWithSdk did not return a SecretFailureKind")
    }

    // ---- SecretFailureRules ----

    private fun rulesClass(): Class<*> =
        loadOrNull("SecretFailureRules")
            ?: throw AssertionError("SecretFailureRules is not implemented on this branch yet")

    fun rulesObject(): Any {
        val cls = rulesClass()
        return objectInstanceOrNull(cls)
            ?: throw AssertionError("SecretFailureRules is not a Kotlin object on this branch yet")
    }

    private fun invokeRules(name: String, args: Array<Any?>, signature: String): Any? {
        val cls = rulesClass()
        val method = findMethod(cls, name, args, requireStatic = false)
            ?: throw AssertionError("SecretFailureRules.$signature is not implemented on this branch yet")
        method.isAccessible = true
        return unwrapInvocation { method.invoke(rulesObject(), *args) }
    }

    private fun booleanRule(name: String, args: Array<Any?>, signature: String): Boolean {
        val result = invokeRules(name, args, signature)
        return result as? Boolean
            ?: throw AssertionError("SecretFailureRules.$signature did not return a Boolean")
    }

    fun isPermanentKeyStoreCode(sdkInt: Int, code: Int): Boolean =
        booleanRule("isPermanentKeyStoreCode", arrayOf<Any?>(sdkInt, code), "isPermanentKeyStoreCode(int, int)")

    fun keyStoreCodeMethod(sdkInt: Int): String? {
        val result = invokeRules("keyStoreCodeMethod", arrayOf<Any?>(sdkInt), "keyStoreCodeMethod(int)")
        return when (result) {
            null -> null
            is String -> result
            else -> throw AssertionError("SecretFailureRules.keyStoreCodeMethod(int) did not return a String")
        }
    }

    fun classifyKeyStoreErrorCode(sdkInt: Int, readInt: (String) -> Int?): Boolean =
        booleanRule(
            "classifyKeyStoreErrorCode",
            arrayOf<Any?>(sdkInt, readInt),
            "classifyKeyStoreErrorCode(int, (String) -> Int?)"
        )

    fun classifyKeyStoreThrowable(
        error: Throwable,
        sdkInt: Int,
        readInt: (Throwable, String) -> Int?
    ): Boolean =
        booleanRule(
            "classifyKeyStoreThrowable",
            arrayOf<Any?>(error, sdkInt, readInt),
            "classifyKeyStoreThrowable(Throwable, int, (Throwable, String) -> Int?)"
        )

    fun isAndroidKeyStoreException(error: Throwable): Boolean =
        booleanRule("isAndroidKeyStoreException", arrayOf<Any?>(error), "isAndroidKeyStoreException(Throwable)")

    /**
     * Reads a public no-argument Int accessor by name, returning null on any missing member,
     * wrong return type or failure. `Class.getMethod` is deliberate: an inherited accessor must be
     * found (platform code readers are inherited), which `getDeclaredMethod` would not do.
     *
     * Throwable targets are routed through `SecretFailureRules.readIntMember` so the test pins the
     * production reflection logic; plain test classes (the inherited `CodeChild` case) have the
     * same lookup mirrored here because the production rule is declared for Throwable only.
     */
    fun readIntMember(target: Any?, name: String): Int? {
        val cls = rulesClass()
        if (target == null) return null
        if (target is Throwable) {
            val production = findMethod(cls, "readIntMember", arrayOf<Any?>(target, name), requireStatic = false)
                ?: throw AssertionError(
                    "SecretFailureRules.readIntMember(Throwable, String) is not implemented on this branch yet"
                )
            production.isAccessible = true
            return unwrapInvocation { production.invoke(rulesObject(), target, name) } as? Int
        }
        return try {
            target.javaClass.getMethod(name).invoke(target) as? Int
        } catch (_: Throwable) {
            null
        }
    }

    // ---- top-level helpers ----

    fun secretErrorTypeName(error: Throwable): String {
        val cls = loadOrNull("SecretFailureClassifierKt")
            ?: throw AssertionError("Internal function secretErrorTypeName is not implemented on this branch yet")
        val method = findMethod(cls, "secretErrorTypeName", arrayOf<Any?>(error), requireStatic = true)
            ?: throw AssertionError("Internal function secretErrorTypeName is not implemented on this branch yet")
        method.isAccessible = true
        val result = unwrapInvocation { method.invoke(null, error) }
        return result as? String
            ?: throw AssertionError("secretErrorTypeName(Throwable) did not return a String")
    }

    fun newPermanentUnusableException(message: String): Throwable {
        val cls = loadOrNull("SecretKeyPermanentlyUnusableException")
            ?: throw AssertionError("SecretKeyPermanentlyUnusableException is not implemented on this branch yet")
        val constructor = cls.declaredConstructors.firstOrNull { constructor ->
            !constructor.isSynthetic && accepts(constructor.parameterTypes, arrayOf<Any?>(message))
        } ?: throw AssertionError(
            "SecretKeyPermanentlyUnusableException(String) constructor is not implemented on this branch yet"
        )
        constructor.isAccessible = true
        val result = unwrapInvocation { constructor.newInstance(message) }
        return result as? Throwable
            ?: throw AssertionError("SecretKeyPermanentlyUnusableException must extend Throwable")
    }

    fun isPermanentUnusableException(error: Throwable): Boolean =
        loadOrNull("SecretKeyPermanentlyUnusableException")?.isInstance(error) == true

    fun permanentMessageConstants(): Map<String, String> {
        val cls = loadOrNull("SecretFailureMessages")
            ?: throw AssertionError("SecretFailureMessages is not implemented on this branch yet")
        val constants = LinkedHashMap<String, String>()
        for (field in cls.declaredFields) {
            if (!Modifier.isStatic(field.modifiers)) continue
            if (field.type != String::class.java) continue
            field.isAccessible = true
            val value = field.get(null) as? String ?: continue
            constants[field.name] = value
        }
        if (constants.isEmpty()) {
            throw AssertionError("SecretFailureMessages constants are not implemented on this branch yet")
        }
        return constants
    }

    // ---- AndroidLegacySecretContainerReader ----

    fun androidLegacyReader(context: Context, sdkInt: Int): LegacySecretContainerReader {
        val cls = loadOrNull("AndroidLegacySecretContainerReader")
            ?: throw AssertionError(
                "AndroidLegacySecretContainerReader(Context, int) constructor is not implemented on this branch yet"
            )
        val constructor = cls.declaredConstructors.firstOrNull { constructor ->
            !constructor.isSynthetic &&
                constructor.parameterCount == 2 &&
                constructor.parameterTypes[0].isInstance(context) &&
                constructor.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: throw AssertionError(
            "AndroidLegacySecretContainerReader(Context, int) constructor is not implemented on this branch yet"
        )
        constructor.isAccessible = true
        val result = unwrapInvocation { constructor.newInstance(context, sdkInt) }
        return result as? LegacySecretContainerReader
            ?: throw AssertionError("AndroidLegacySecretContainerReader must implement LegacySecretContainerReader")
    }
}
