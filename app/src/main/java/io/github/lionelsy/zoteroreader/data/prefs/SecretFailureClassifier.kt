package io.github.lionelsy.zoteroreader.data.prefs

import android.annotation.SuppressLint
import android.os.Build
import java.security.GeneralSecurityException
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException

/** How an encrypted-credential failure should be treated. */
enum class SecretFailureKind {
    /** The container or its key can no longer be decrypted; deleting and rebuilding is justified. */
    CONFIRMED_CORRUPT,

    /** Might pass on its own (Keystore daemon restart, memory pressure); never a reason to delete. */
    POSSIBLY_TRANSIENT
}

/**
 * Permanently unusable master key signalled by the app itself: the alias holds something that is
 * not an AES key, or a key the app knows is missing for good. A key that is only temporarily
 * unavailable stays a plain [UnrecoverableKeyException]. [secretErrorTypeName] reports this
 * subclass as "UnrecoverableKeyException" so diagnostics never surface the internal class name.
 */
internal class SecretKeyPermanentlyUnusableException(message: String) :
    UnrecoverableKeyException(message)

/**
 * Fixed messages of the failures the credential store throws itself. None carries a credential key
 * name, value, path or raw Keystore text, and none is a user-visible string resource.
 */
internal object SecretFailureMessages {
    const val MASTER_KEY_UNAVAILABLE = "Secret master key is unavailable"
    const val LEGACY_MASTER_KEY_UNAVAILABLE = "Legacy secret master key is unavailable"
    const val MASTER_KEY_NOT_AES = "Secret master key alias does not hold an AES key"
    const val MASTER_KEY_MISSING = "Secret master key is missing"
    const val LEGACY_MASTER_KEY_NOT_AES = "Legacy secret master key is not an AES key"
    const val LEGACY_MASTER_KEY_MISSING = "Legacy secret master key is missing"
    const val AUTH_CREDENTIALS_CHANGED = "User changed or deleted their auth credentials"
    const val KEY_ALGORITHM_UNKNOWN = "Key algorithm unknown"
}

/**
 * Type name shown in diagnostics and `errorType` fields. The app's own permanent subclass keeps the
 * historical "UnrecoverableKeyException" label; a blank simple name falls back to "Exception".
 */
internal fun secretErrorTypeName(error: Throwable): String =
    if (error is SecretKeyPermanentlyUnusableException) {
        "UnrecoverableKeyException"
    } else {
        error.javaClass.simpleName.ifBlank { "Exception" }
    }

/** Single platform seam for the Android API level used by failure classification. */
internal object SecretFailurePlatform {
    fun currentSdkInt(): Int = Build.VERSION.SDK_INT
}

/**
 * Decides whether a failure from the encrypted credential store proves the container is lost.
 *
 * The whole cause chain is walked (at most 16 links; a `SecurityException` or `RuntimeException`
 * around the real error is common with `EncryptedSharedPreferences`), in two passes.
 *
 * Pass one looks for hard corruption, which wins over everything:
 *  - H1: [SecretKeyPermanentlyUnusableException], thrown only where the app itself knows the
 *    master key can never be used again;
 *  - H2: `javax.crypto.AEADBadTagException`,
 *    `android.security.keystore.KeyPermanentlyInvalidatedException` or
 *    `SecretContainerCorruptedException` anywhere in the class hierarchy, or Tink's shaded
 *    `InvalidProtocolBufferException` by simple name;
 *  - H3: `UnrecoverableKeyException` whose trimmed message is exactly
 *    "User changed or deleted their auth credentials" or "Key algorithm unknown" (the AOSP
 *    messages for a key invalidated by changed credentials or an unknown algorithm);
 *  - H4: an Android `android.security.KeyStoreException` (or subclass) carrying a permanent error
 *    code for the device's API level, as decided by [SecretFailureRules].
 *
 * The same pass notes transient Keystore evidence: any other `UnrecoverableKeyException`, a
 * `java.security.KeyStoreException`, a `ProviderException`, or an Android `KeyStoreException`
 * without a trusted permanent code. Such evidence means the failure may pass on its own, so the
 * weak message rules are not consulted (a wrapper's "Could not decrypt value." around a Keystore
 * service error must not be mistaken for a lost container).
 *
 * Pass two applies the weak, message-only evidence kept from earlier device observations, and only
 * when pass one found neither hard corruption nor transient Keystore evidence: a `SecurityException`
 * whose trimmed message starts with "Could not decrypt key." or "Could not decrypt value." (case
 * sensitive); a `GeneralSecurityException` whose trimmed message equals "decryption failed"
 * (ignoring case) or contains "cannot load the key" (ignoring case).
 *
 * Android `KeyStoreException` numeric codes are trusted only where they are documented: API 26-30
 * (keystore1) reads `getErrorCode()`, where 7 (KEY_NOT_FOUND), 8 (VALUE_CORRUPTED) and 17
 * (KEY_PERMANENTLY_INVALIDATED) are permanent; API 31-32 are not trusted at all (their numeric
 * domain is not verified); API 33 and later reads the public `getNumericErrorCode()`, where 6
 * (ERROR_KEY_DOES_NOT_EXIST) and 7 (ERROR_KEY_CORRUPTED) are permanent. Unknown, unreadable or
 * older-API values stay transient. Accessors are invoked by reflection (`getMethod`, not
 * `getDeclaredMethod`), every failure is caught and treated as no proof, and
 * `isTransientFailure()` / `getRetryPolicy()` are deliberately not consulted because `false` does
 * not prove corruption.
 *
 * API 26-28 limits, as recorded: those releases have no `KeyPermanentlyInvalidatedException`
 * translation and no keystore1 code 17. A truly permanent invalidation reported as code 7 or 8 is
 * still confirmed corrupt; anything else falls through to transient handling (retry, then the
 * existing reset path). On API 28-30 it is not verified whether an uninitialised Keystore can
 * surface as a cause-less `KeyPermanentlyInvalidatedException`; until verified, these releases are
 * not claimed to be fully protected from treating a temporary error as confirmed corruption.
 *
 * Unsure means transient: nothing is deleted on a possibly transient failure.
 */
object SecretFailureClassifier {
    private const val MAX_CHAIN_DEPTH = 16

    private val CORRUPT_CLASS_NAMES = setOf(
        "javax.crypto.AEADBadTagException",
        "android.security.keystore.KeyPermanentlyInvalidatedException",
        "io.github.lionelsy.zoteroreader.data.prefs.SecretContainerCorruptedException"
    )
    private const val TINK_PROTOBUF_SIMPLE_NAME = "InvalidProtocolBufferException"
    private const val MASTER_KEY_MISSING_MESSAGE = "cannot load the key"
    private val PERMANENT_UNRECOVERABLE_MESSAGES = setOf(
        SecretFailureMessages.AUTH_CREDENTIALS_CHANGED,
        SecretFailureMessages.KEY_ALGORITHM_UNKNOWN
    )

    /** What `EncryptedSharedPreferences` reports when it cannot decrypt a key or a value. */
    private val CONTAINER_REFUSED_DECRYPT_PREFIXES = listOf("Could not decrypt key.", "Could not decrypt value.")

    /** What Tink's AEAD wrapper reports instead of the underlying bad tag. */
    private const val TINK_DECRYPTION_REFUSED = "decryption failed"

    fun classify(error: Throwable): SecretFailureKind =
        classifyWithSdk(error, SecretFailurePlatform.currentSdkInt())

    internal fun classifyWithSdk(error: Throwable, sdkInt: Int): SecretFailureKind {
        val nodes = causeChain(error)
        var transientEvidence = false
        for (node in nodes) {
            if (isHardCorruption(node, sdkInt)) return SecretFailureKind.CONFIRMED_CORRUPT
            if (isTransientEvidence(node)) transientEvidence = true
        }
        if (transientEvidence) return SecretFailureKind.POSSIBLY_TRANSIENT
        for (node in nodes) {
            if (weakMessageIsCorruption(node)) return SecretFailureKind.CONFIRMED_CORRUPT
        }
        return SecretFailureKind.POSSIBLY_TRANSIENT
    }

    private fun causeChain(error: Throwable): List<Throwable> {
        val nodes = ArrayList<Throwable>(MAX_CHAIN_DEPTH)
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CHAIN_DEPTH) {
            nodes += current
            val next = current.cause
            current = if (next === current) null else next
            depth++
        }
        return nodes
    }

    /** H1-H4: any match proves the key or container is gone for good. */
    private fun isHardCorruption(node: Throwable, sdkInt: Int): Boolean {
        if (node is SecretKeyPermanentlyUnusableException) return true
        if (hasHardClassName(node)) return true
        if (isPermanentUnrecoverableMessage(node)) return true
        return SecretFailureRules.classifyKeyStoreThrowable(
            node,
            sdkInt,
            SecretFailureRules::readIntMember
        )
    }

    private fun hasHardClassName(node: Throwable): Boolean {
        var type: Class<*>? = node.javaClass
        while (type != null) {
            if (type.name in CORRUPT_CLASS_NAMES || type.simpleName == TINK_PROTOBUF_SIMPLE_NAME) return true
            type = type.superclass
        }
        return false
    }

    private fun isPermanentUnrecoverableMessage(node: Throwable): Boolean {
        if (node !is UnrecoverableKeyException) return false
        val message = node.message?.trim() ?: return false
        return message in PERMANENT_UNRECOVERABLE_MESSAGES
    }

    /** T1-T3: Keystore service or wrapper errors that suppress the weak message rules. */
    private fun isTransientEvidence(node: Throwable): Boolean {
        if (node is UnrecoverableKeyException) return true
        if (hasClassName(node, KeyStoreException::class.java.name)) return true
        if (hasClassName(node, "java.security.ProviderException")) return true
        return SecretFailureRules.isAndroidKeyStoreException(node)
    }

    /** W1-W3: message-only evidence observed on devices; checked only without transient evidence. */
    private fun weakMessageIsCorruption(node: Throwable): Boolean {
        val message = node.message ?: return false
        return when (node) {
            is SecurityException -> {
                val trimmed = message.trim()
                CONTAINER_REFUSED_DECRYPT_PREFIXES.any { trimmed.startsWith(it) }
            }
            is GeneralSecurityException ->
                message.trim().equals(TINK_DECRYPTION_REFUSED, ignoreCase = true) ||
                    message.contains(MASTER_KEY_MISSING_MESSAGE, ignoreCase = true)
            else -> false
        }
    }
}

/**
 * Pure rules for Android `KeyStoreException` numeric errors, kept separate so the API boundaries
 * and the reflection seam can be tested on the JVM, where the platform exception cannot be built.
 */
internal object SecretFailureRules {
    private const val ANDROID_KEY_STORE_EXCEPTION = "android.security.KeyStoreException"

    internal fun isAndroidKeyStoreException(error: Throwable): Boolean =
        hasClassName(error, ANDROID_KEY_STORE_EXCEPTION)

    internal fun keyStoreCodeMethod(sdkInt: Int): String? = when {
        sdkInt in 26..30 -> "getErrorCode"
        sdkInt >= 33 -> "getNumericErrorCode"
        else -> null
    }

    internal fun isPermanentKeyStoreCode(sdkInt: Int, code: Int): Boolean = when {
        sdkInt in 26..30 -> code == 7 || code == 8 || code == 17
        sdkInt >= 33 -> code == 6 || code == 7
        else -> false
    }

    internal fun classifyKeyStoreErrorCode(sdkInt: Int, readInt: (String) -> Int?): Boolean {
        val method = keyStoreCodeMethod(sdkInt) ?: return false
        val code = try {
            readInt(method)
        } catch (_: Throwable) {
            null
        } ?: return false
        return isPermanentKeyStoreCode(sdkInt, code)
    }

    internal fun classifyKeyStoreThrowable(
        error: Throwable,
        sdkInt: Int,
        readInt: (Throwable, String) -> Int?
    ): Boolean {
        if (!isAndroidKeyStoreException(error)) return false
        return classifyKeyStoreErrorCode(sdkInt) { method -> readInt(error, method) }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    internal fun readIntMember(error: Throwable, name: String): Int? =
        try {
            error.javaClass.getMethod(name).invoke(error) as? Int
        } catch (_: Throwable) {
            null
        }
}

private fun hasClassName(node: Throwable, fqn: String): Boolean {
    var type: Class<*>? = node.javaClass
    while (type != null) {
        if (type.name == fqn) return true
        type = type.superclass
    }
    return false
}

/**
 * Cold-start policy: confirmed corruption is returned to the caller at once; a possibly transient
 * failure is retried with bounded waits and nothing is deleted in between. Only the failure path
 * pays the wait; one round waits 150/400/1000 ms (about 1.55 s) because the secret store is created
 * inside a `lazy` that the UI thread may be blocked on.
 *
 * A launch that first has to finish a recorded container destruction
 * ([PendingContainerWipe.finishBeforeOpening]), read the legacy container for migration and open
 * the new store can pass through about three such rounds one after another (each 150/400/1000 ms,
 * about 1.55 s; about 4.65 s in all). That total is typical and not a strict upper bound: the
 * migration write/readback/cleanup and the pending-container wipe record/readback each run under
 * their own [SecretInitRetry] wrapper and add up according to the phases actually reached. It only
 * happens while destruction or migration keeps failing, the app warms its preferences up on a
 * background thread at startup, so the UI thread waits for what is left of it at most.
 */
internal object SecretInitRetry {
    val DEFAULT_DELAYS_MS: List<Long> = listOf(150L, 400L, 1000L)

    /**
     * Runs [attempt]; on a possibly transient failure sleeps through each of [delaysMs] and tries
     * again. Throws the last failure when the attempts run out or a failure is confirmed corrupt,
     * so the caller applies the existing delete-and-rebuild path to exactly those cases.
     */
    fun <T> run(
        delaysMs: List<Long> = DEFAULT_DELAYS_MS,
        sleep: (Long) -> Unit = ::sleepKeepingInterrupt,
        onRetry: (Throwable) -> Unit = {},
        attempt: () -> T
    ): T {
        var retries = 0
        while (true) {
            try {
                return attempt()
            } catch (t: Throwable) {
                if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) throw t
                if (retries >= delaysMs.size) throw t
                onRetry(t)
                sleep(delaysMs[retries])
                retries++
            }
        }
    }

    fun sleepKeepingInterrupt(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (ignored: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
