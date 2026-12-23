package io.github.lionelsy.zoteroreader.data.prefs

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
}
