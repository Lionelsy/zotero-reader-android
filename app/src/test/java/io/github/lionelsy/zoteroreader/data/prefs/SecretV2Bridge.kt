package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.domain.AppStrings
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import javax.crypto.SecretKey

/**
 * Thin reflection bridge for the JVM behaviour tests of the new Keystore-backed secret store.
 *
 * The production types do not exist yet when these red tests are written, so the tests resolve
 * them at run time instead of failing to compile: today every test fails with an [AssertionError]
 * naming the missing type or behaviour, and once the implementation lands every call goes to the
 * real production classes. No production source text is read; the contract resolved here is the
 * one fixed by the task design:
 *
 *  - `SecretContainerFormat` object:
 *      `seal(entries: Map<String, SecretEntry>, key: SecretKey, cipher: GcmCipher = AndroidGcmCipher): ByteArray`
 *      `open(container: ByteArray, key: SecretKey, cipher: GcmCipher = AndroidGcmCipher): Map<String, SecretEntry>`
 *    `SecretEntry.Text(value: String)` and `SecretEntry.Number(value: Long)`
 *    `SecretContainerCorruptedException(message: String, cause: Throwable? = null) : IOException`
 *    `GcmCipher` (`seal(key, aad, plaintext): SealedPayload`, `open(key, nonce, aad, ciphertext): ByteArray`)
 *    `SealedPayload(nonce: ByteArray, ciphertext: ByteArray)` and object `AndroidGcmCipher`
 *  - `AtomicFileContainerStorage(file: File, tempFile: File = "${file.name}.tmp", ops: ContainerFileOps)`
 *    `ContainerFileOps(writeTemp, moveAtomically)`, `newSecretContainerFile(noBackupFilesDir)`,
 *    `NEW_SECRET_CONTAINER_FILE_NAME`
 *  - `KeystoreSecretStore(storage, keyProvider, strings, cipher, lock)` implementing [SecretStore]
 *    `SecretKeyProvider`, `SecretKeyHardwareStatus(insideSecureHardware, strongBoxBacked)`,
 *    `StrongBoxKeyPolicy.createKey(supportsStrongBox, generate)`,
 *    `destroySecretContainer(storage, keyProvider): ContainerDestruction`, `NEW_SECRET_KEY_ALIAS`
 */
internal object SecretV2 {
    private const val PKG = "io.github.lionelsy.zoteroreader.data.prefs"

    const val MAGIC = "ZRSC"
    const val FORMAT_VERSION: Byte = 1
    const val HEADER_SIZE = 17
    const val NONCE_OFFSET = 5
    const val NONCE_SIZE = 12
    const val TAG_SIZE = 16
    const val MAX_CONTAINER_BYTES = 4 * 1024 * 1024
    const val PAYLOAD_VERSION: Byte = 1
    const val TYPE_STRING: Byte = 1
    const val TYPE_LONG: Byte = 2
    const val AAD_DOMAIN = "io.github.lionelsy.zoteroreader.secret_container"
    const val OLD_MASTER_KEY_ALIAS = "_androidx_security_master_key_"
    const val NEW_SECRET_CONTAINER_FILE_NAME = "zotero_reader_secure_secrets_v2.bin"
    const val NEW_SECRET_KEY_ALIAS = "zoteroreader_secret_master_v2"

    fun canonicalAad(): ByteArray =
        AAD_DOMAIN.toByteArray(Charsets.UTF_8) +
            MAGIC.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(FORMAT_VERSION)

    private fun loadOrNull(simple: String): Class<*>? =
        try {
            Class.forName("$PKG.$simple")
        } catch (_: Throwable) {
            null
        }

    fun productionClass(simple: String): Class<*> =
        loadOrNull(simple) ?: throw AssertionError("Production type $simple is not implemented on this branch yet")

    private fun objectInstanceOrNull(cls: Class<*>): Any? {
        val field = cls.declaredFields.firstOrNull { it.name == "INSTANCE" && Modifier.isStatic(it.modifiers) }
            ?: return null
        field.isAccessible = true
        return field.get(null)
    }

    fun objectInstance(simple: String): Any {
        val cls = productionClass(simple)
        return objectInstanceOrNull(cls) ?: throw AssertionError("$simple is not a Kotlin object")
    }

    private fun normalized(name: String): String = name.substringBefore('$')

    private fun methodsOf(cls: Class<*>): List<Method> {
        val result = ArrayList<Method>()
        var current: Class<*>? = cls
        while (current != null) {
            current.declaredMethods.forEach { result.add(it) }
            current = current.superclass
        }
        return result
    }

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

    fun invoke(target: Any, name: String, vararg args: Any?): Any? {
        val cls = target.javaClass
        val method = findMethod(cls, name, arrayOf(*args), requireStatic = false)
            ?: throw AssertionError("Method $name not found on ${cls.name} with ${args.size} argument(s)")
        method.isAccessible = true
        return unwrapInvocation { method.invoke(target, *args) }
    }

    // ---- SecretEntry / SealedPayload / GcmCipher ----

    fun text(value: String): Any = newEntry("Text", value)

    fun number(value: Long): Any = newEntry("Number", value)

    private fun newEntry(nestedName: String, value: Any): Any {
        val entryInterface = productionClass("SecretEntry")
        val nested = entryInterface.declaredClasses.firstOrNull { it.simpleName == nestedName }
            ?: loadOrNull("SecretEntry\$$nestedName")
            ?: throw AssertionError("SecretEntry.$nestedName is not implemented on this branch yet")
        val constructor = nested.declaredConstructors.firstOrNull {
            !it.isSynthetic && accepts(it.parameterTypes, arrayOf(value))
        } ?: throw AssertionError("No constructor for SecretEntry.$nestedName taking one value")
        constructor.isAccessible = true
        return unwrapInvocation { constructor.newInstance(value) }
    }

    fun entryValue(entry: Any): Any =
        invoke(entry, "getValue") ?: throw AssertionError("SecretEntry value is null")

    fun isText(entry: Any): Boolean = entry.javaClass.simpleName == "Text"

    fun isNumber(entry: Any): Boolean = entry.javaClass.simpleName == "Number"

    fun sealedPayload(nonce: ByteArray, ciphertext: ByteArray): Any {
        val cls = productionClass("SealedPayload")
        val constructor = cls.declaredConstructors.firstOrNull {
            !it.isSynthetic && accepts(it.parameterTypes, arrayOf(nonce, ciphertext))
        } ?: throw AssertionError("SealedPayload(ByteArray, ByteArray) constructor not found")
        constructor.isAccessible = true
        return unwrapInvocation { constructor.newInstance(nonce, ciphertext) }
    }

    fun payloadNonce(payload: Any): ByteArray = invoke(payload, "getNonce") as ByteArray

    fun payloadCiphertext(payload: Any): ByteArray = invoke(payload, "getCiphertext") as ByteArray

    fun androidGcmCipher(): Any = objectInstance("AndroidGcmCipher")

    fun gcmSeal(cipher: Any, key: SecretKey, aad: ByteArray, plaintext: ByteArray): Any =
        invoke(cipher, "seal", key, aad, plaintext)
            ?: throw AssertionError("GcmCipher.seal returned null")

    fun gcmOpen(cipher: Any, key: SecretKey, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray =
        invoke(cipher, "open", key, nonce, aad, ciphertext) as ByteArray

    fun gcmCipher(
        seal: (SecretKey, ByteArray, ByteArray) -> Any,
        open: (SecretKey, ByteArray, ByteArray, ByteArray) -> ByteArray
    ): Any {
        val iface = productionClass("GcmCipher")
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, rawArgs ->
            val args = rawArgs ?: emptyArray<Any?>()
            when (normalized(method.name)) {
                "seal" -> seal(args[0] as SecretKey, args[1] as ByteArray, args[2] as ByteArray)
                "open" -> open(args[0] as SecretKey, args[1] as ByteArray, args[2] as ByteArray, args[3] as ByteArray)
                "toString" -> "TestGcmCipher"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected GcmCipher method ${method.name}")
            }
        }
    }

    // ---- SecretContainerFormat ----

    fun formatSeal(entries: Map<String, Any>, key: SecretKey, cipher: Any? = null): ByteArray =
        invoke(objectInstance("SecretContainerFormat"), "seal", entries, key, cipher ?: androidGcmCipher()) as ByteArray

    fun formatOpen(container: ByteArray, key: SecretKey, cipher: Any? = null): Map<String, Any> {
        val result = invoke(
            objectInstance("SecretContainerFormat"),
            "open",
            container,
            key,
            cipher ?: androidGcmCipher()
        ) as Map<*, *>
        return copyEntries(result)
    }

    fun formatSealDefault(entries: Map<String, Any>, key: SecretKey): ByteArray {
        val formatClass = productionClass("SecretContainerFormat")
        val format = objectInstance("SecretContainerFormat")
        val defaultMethod = methodsOf(formatClass).firstOrNull { method ->
            method.name.endsWith("\$default") &&
                normalized(method.name) == "seal" &&
                accepts(method.parameterTypes, arrayOf(format, entries, key, null, 4, null))
        }
        if (defaultMethod != null) {
            defaultMethod.isAccessible = true
            return unwrapInvocation { defaultMethod.invoke(null, format, entries, key, null, 4, null) as ByteArray }
        }
        return formatSeal(entries, key)
    }

    fun formatOpenDefault(container: ByteArray, key: SecretKey): Map<String, Any> {
        val formatClass = productionClass("SecretContainerFormat")
        val format = objectInstance("SecretContainerFormat")
        val defaultMethod = methodsOf(formatClass).firstOrNull { method ->
            method.name.endsWith("\$default") &&
                normalized(method.name) == "open" &&
                accepts(method.parameterTypes, arrayOf(format, container, key, null, 4, null))
        }
        if (defaultMethod != null) {
            defaultMethod.isAccessible = true
            val result = unwrapInvocation {
                defaultMethod.invoke(null, format, container, key, null, 4, null) as Map<*, *>
            }
            return copyEntries(result)
        }
        return formatOpen(container, key)
    }

    private fun copyEntries(source: Map<*, *>): Map<String, Any> {
        val mapping = LinkedHashMap<String, Any>()
        source.forEach { (rawKey, rawEntry) ->
            mapping[rawKey as String] =
                rawEntry ?: throw AssertionError("SecretContainerFormat.open returned a null entry")
        }
        return mapping
    }

    fun corruption(message: String = "corrupted secret container", cause: Throwable? = null): Throwable {
        val cls = productionClass("SecretContainerCorruptedException")
        val twoArg = cls.declaredConstructors.firstOrNull {
            !it.isSynthetic && accepts(it.parameterTypes, arrayOf(message, cause))
        }
        if (twoArg != null) {
            twoArg.isAccessible = true
            return unwrapInvocation { twoArg.newInstance(message, cause) as Throwable }
        }
        val oneArg = cls.declaredConstructors.firstOrNull {
            !it.isSynthetic && accepts(it.parameterTypes, arrayOf(message))
        } ?: throw AssertionError("SecretContainerCorruptedException constructor not found")
        oneArg.isAccessible = true
        return unwrapInvocation {
            val result = oneArg.newInstance(message) as Throwable
            if (cause != null) result.initCause(cause)
            result
        }
    }

    fun isCorruption(error: Throwable): Boolean {
        val cls = loadOrNull("SecretContainerCorruptedException") ?: return false
        var current: Class<*>? = error.javaClass
        while (current != null) {
            if (current == cls) return true
            current = current.superclass
        }
        return false
    }

    // ---- SecretContainerStorage ----

    fun defaultTempFile(file: File): File = File(file.parentFile, file.name + ".tmp")

    fun atomicStorage(file: File, tempFile: File? = null, ops: Any? = null): Any {
        val cls = productionClass("AtomicFileContainerStorage")
        val constructors = cls.declaredConstructors
        if (ops != null) {
            val expectedTemp = tempFile ?: defaultTempFile(file)
            val constructor = constructors.firstOrNull {
                !it.isSynthetic && accepts(it.parameterTypes, arrayOf(file, expectedTemp, ops))
            } ?: throw AssertionError("AtomicFileContainerStorage(File, File, ContainerFileOps) constructor not found")
            constructor.isAccessible = true
            return unwrapInvocation { constructor.newInstance(file, expectedTemp, ops) }
        }
        if (tempFile != null) {
            val twoArg = constructors.firstOrNull {
                !it.isSynthetic && accepts(it.parameterTypes, arrayOf(file, tempFile))
            }
            if (twoArg != null) {
                twoArg.isAccessible = true
                return unwrapInvocation { twoArg.newInstance(file, tempFile) }
            }
        } else {
            val oneArg = constructors.firstOrNull {
                !it.isSynthetic && accepts(it.parameterTypes, arrayOf(file))
            }
            if (oneArg != null) {
                oneArg.isAccessible = true
                return unwrapInvocation { oneArg.newInstance(file) }
            }
        }
        val synthetic = constructors.firstOrNull {
            it.parameterTypes.lastOrNull()?.simpleName == "DefaultConstructorMarker"
        } ?: throw AssertionError("AtomicFileContainerStorage default constructor not found")
        val params = synthetic.parameterTypes
        val primaryCount = params.size - 2
        if (primaryCount < 1) throw AssertionError("Unexpected AtomicFileContainerStorage constructor shape")
        val values = arrayOfNulls<Any?>(params.size)
        var mask = 0
        val supplied = ArrayList<Any?>()
        supplied += file
        if (primaryCount >= 2) supplied += tempFile
        if (primaryCount >= 3) supplied += null
        for (index in 0 until primaryCount) {
            val candidate = if (index < supplied.size) supplied[index] else null
            if (candidate != null && boxed(params[index]).isInstance(candidate)) {
                values[index] = candidate
            } else {
                values[index] = null
                mask = mask or (1 shl index)
            }
        }
        values[primaryCount] = mask
        values[primaryCount + 1] = null
        synthetic.isAccessible = true
        return unwrapInvocation { synthetic.newInstance(*values) }
    }

    fun storageExists(storage: Any): Boolean = invoke(storage, "exists") as Boolean

    fun storageRead(storage: Any): ByteArray? = invoke(storage, "read") as ByteArray?

    fun storageWrite(storage: Any, bytes: ByteArray) {
        invoke(storage, "writeAtomically", bytes)
    }

    fun storageDelete(storage: Any): Boolean = invoke(storage, "delete") as Boolean

    fun fileOps(
        writeTemp: (File, ByteArray) -> Unit,
        moveAtomically: (File, File) -> Unit
    ): Any {
        val iface = productionClass("ContainerFileOps")
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, rawArgs ->
            val args = rawArgs ?: emptyArray<Any?>()
            when (normalized(method.name)) {
                "writeTemp" -> {
                    writeTemp(args[0] as File, args[1] as ByteArray)
                    null
                }
                "moveAtomically" -> {
                    moveAtomically(args[0] as File, args[1] as File)
                    null
                }
                "toString" -> "TestContainerFileOps"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected ContainerFileOps method ${method.name}")
            }
        }
    }

    // ---- SecretKeyProvider / KeystoreSecretStore ----

    fun hardwareStatus(insideSecureHardware: Boolean, strongBoxBacked: Boolean): Any {
        val cls = productionClass("SecretKeyHardwareStatus")
        val constructor = cls.declaredConstructors.firstOrNull {
            !it.isSynthetic && accepts(it.parameterTypes, arrayOf(insideSecureHardware, strongBoxBacked))
        } ?: throw AssertionError("SecretKeyHardwareStatus(Boolean, Boolean) constructor not found")
        constructor.isAccessible = true
        return unwrapInvocation { constructor.newInstance(insideSecureHardware, strongBoxBacked) }
    }

    fun hardwareStatusValues(status: Any): Pair<Boolean, Boolean> {
        fun read(getterName: String, fieldName: String): Boolean {
            val getter = try {
                invoke(status, getterName)
            } catch (_: AssertionError) {
                null
            }
            if (getter is Boolean) return getter
            var cls: Class<*>? = status.javaClass
            while (cls != null) {
                val field = cls.declaredFields.firstOrNull { it.name == fieldName }
                if (field != null) {
                    field.isAccessible = true
                    val value = field.get(status)
                    if (value is Boolean) return value
                }
                cls = cls.superclass
            }
            throw AssertionError("Cannot read SecretKeyHardwareStatus.$fieldName")
        }
        return read("getInsideSecureHardware", "insideSecureHardware") to
            read("getStrongBoxBacked", "strongBoxBacked")
    }

    fun keyProvider(
        loadOrCreateKey: () -> SecretKey,
        deleteKey: () -> Boolean,
        containsKey: () -> Boolean,
        hardwareStatus: () -> Any,
        loadExistingKey: (() -> SecretKey?)? = null
    ): Any {
        val iface = productionClass("SecretKeyProvider")
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, rawArgs ->
            val args = rawArgs ?: emptyArray<Any?>()
            when (normalized(method.name)) {
                "loadOrCreateKey" -> loadOrCreateKey()
                "deleteKey" -> deleteKey()
                "containsKey" -> containsKey()
                "hardwareStatus" -> hardwareStatus()
                "loadExistingKey" ->
                    (loadExistingKey ?: { if (containsKey()) loadOrCreateKey() else null })()
                "toString" -> "TestSecretKeyProvider"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected SecretKeyProvider method ${method.name}")
            }
        }
    }

    fun store(storage: Any, keyProvider: Any, strings: AppStrings, cipher: Any? = null): SecretStore {
        val cls = productionClass("KeystoreSecretStore")
        val usedCipher = cipher ?: androidGcmCipher()
        val lock = Any()
        val full = arrayOf<Any?>(storage, keyProvider, strings, usedCipher, lock)
        val constructors = cls.declaredConstructors.filter { !it.isSynthetic }
        val constructor = constructors.firstOrNull { accepts(it.parameterTypes, full) }
            ?: constructors.firstOrNull { accepts(it.parameterTypes, full.copyOfRange(0, 4)) }
            ?: constructors.firstOrNull { accepts(it.parameterTypes, full.copyOfRange(0, 3)) }
            ?: throw AssertionError("KeystoreSecretStore(storage, keyProvider, strings, cipher, lock) constructor not found")
        constructor.isAccessible = true
        val args: Array<Any?> = when (constructor.parameterCount) {
            5 -> full
            4 -> full.copyOfRange(0, 4)
            3 -> full.copyOfRange(0, 3)
            else -> throw AssertionError("Unexpected KeystoreSecretStore constructor arity ${constructor.parameterCount}")
        }
        val instance = unwrapInvocation { constructor.newInstance(*args) }
        return instance as? SecretStore
            ?: throw AssertionError("KeystoreSecretStore must implement SecretStore")
    }

    fun strongBoxCreateKey(supportsStrongBox: Boolean, generate: (Boolean) -> SecretKey): SecretKey {
        val generateFn: kotlin.jvm.functions.Function1<Boolean, SecretKey> =
            object : kotlin.jvm.functions.Function1<Boolean, SecretKey> {
                override fun invoke(p1: Boolean): SecretKey = generate(p1)
            }
        val policyClass = loadOrNull("StrongBoxKeyPolicy")
        if (policyClass != null) {
            val instance = objectInstanceOrNull(policyClass)
            if (instance != null) {
                val method = findMethod(
                    policyClass,
                    "createKey",
                    arrayOf(supportsStrongBox, generateFn),
                    requireStatic = false
                )
                if (method != null) {
                    method.isAccessible = true
                    return unwrapInvocation { method.invoke(instance, supportsStrongBox, generateFn) } as SecretKey
                }
            }
        }
        for (cls in fileFacades() + listOfNotNull(loadOrNull("StrongBoxKeyPolicyKt"))) {
            val method = findMethod(cls, "createKey", arrayOf(supportsStrongBox, generateFn), requireStatic = true)
            if (method == null) continue
            method.isAccessible = true
            return unwrapInvocation { method.invoke(null, supportsStrongBox, generateFn) } as SecretKey
        }
        throw AssertionError("StrongBoxKeyPolicy.createKey(supportsStrongBox, generate) is not implemented yet")
    }

    // ---- Container destruction and file/alias constants ----

    private fun fileFacades(): List<Class<*>> = listOf(
        "SecretContainerFormatKt",
        "SecretContainerStorageKt",
        "KeystoreSecretStoreKt",
        "SecretContainerFilesKt",
        "SecretContainerPathsKt",
        "SecretStoreContainerKt",
        "SecretContainerDestructionKt",
        "StrongBoxKeyPolicyKt"
    ).mapNotNull { loadOrNull(it) }

    fun destroySecretContainer(storage: Any, keyProvider: Any): ContainerDestruction {
        val candidates = ArrayList<Class<*>>()
        candidates += fileFacades()
        candidates += listOfNotNull(loadOrNull("SecretContainerStorage"), loadOrNull("KeystoreSecretStore"))
        for (cls in candidates) {
            val method = findMethod(cls, "destroySecretContainer", arrayOf(storage, keyProvider))
            if (method == null) continue
            method.isAccessible = true
            val target = if (Modifier.isStatic(method.modifiers)) null else objectInstanceOrNull(cls)
            val result = unwrapInvocation { method.invoke(target, storage, keyProvider) }
            return result as? ContainerDestruction
                ?: throw AssertionError("destroySecretContainer must return ContainerDestruction")
        }
        throw AssertionError("destroySecretContainer(storage, keyProvider) is not implemented yet")
    }

    fun newSecretContainerFile(noBackupDir: File): File {
        for (cls in fileFacades()) {
            val method = findMethod(cls, "newSecretContainerFile", arrayOf(noBackupDir), requireStatic = true)
            if (method == null) continue
            method.isAccessible = true
            return unwrapInvocation { method.invoke(null, noBackupDir) } as File
        }
        for (name in listOf("SecretContainerPaths", "SecretContainerStorage")) {
            val cls = loadOrNull(name) ?: continue
            val method = findMethod(cls, "newSecretContainerFile", arrayOf(noBackupDir))
            if (method == null) continue
            method.isAccessible = true
            val target = objectInstanceOrNull(cls)
            return unwrapInvocation { method.invoke(target, noBackupDir) } as File
        }
        throw AssertionError("newSecretContainerFile(noBackupFilesDir) is not implemented yet")
    }

    private fun fieldMatches(actual: String, wanted: String): Boolean =
        actual == wanted || normalized(actual) == wanted

    fun constantString(name: String): String {
        val candidates = ArrayList<Class<*>>()
        candidates += fileFacades()
        listOf(
            "SecretContainerStorage",
            "KeystoreSecretStore",
            "AndroidKeystoreSecretKeyProvider",
            "SecretContainerFormat",
            "StrongBoxKeyPolicy",
            "SecretContainerPaths"
        ).mapNotNull { loadOrNull(it) }.forEach { cls ->
            candidates += cls
            candidates += cls.declaredClasses.toList()
        }
        for (cls in candidates) {
            for (field in cls.declaredFields) {
                if (!Modifier.isStatic(field.modifiers) || !fieldMatches(field.name, name)) continue
                field.isAccessible = true
                val value = field.get(null)
                if (value is String) return value
            }
            val companion = cls.declaredFields
                .firstOrNull { it.name == "Companion" && Modifier.isStatic(it.modifiers) }
                ?.let { field ->
                    field.isAccessible = true
                    field.get(null)
                }
            if (companion != null) {
                for (field in companion.javaClass.declaredFields) {
                    if (!fieldMatches(field.name, name)) continue
                    field.isAccessible = true
                    val value = field.get(companion)
                    if (value is String) return value
                }
            }
            val instance = objectInstanceOrNull(cls)
            if (instance != null) {
                for (field in cls.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || !fieldMatches(field.name, name)) continue
                    field.isAccessible = true
                    val value = field.get(instance)
                    if (value is String) return value
                }
            }
        }
        throw AssertionError("Constant $name is not implemented on this branch yet")
    }
}
