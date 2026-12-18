package io.github.lionelsy.zoteroreader.data.prefs

/** How an encrypted-credential failure should be treated. */
enum class SecretFailureKind {
    /** The container or its key can no longer be decrypted; deleting and rebuilding is justified. */
    CONFIRMED_CORRUPT,

    /** Might pass on its own (Keystore daemon restart, memory pressure); never a reason to delete. */
    POSSIBLY_TRANSIENT
}

/**
 * Decides whether a failure from the encrypted credential store proves the container is lost.
 *
 * The whole cause chain is walked (a `SecurityException` or `RuntimeException` around the real
 * error is common with `EncryptedSharedPreferences`); one confirmed-corrupt link makes the whole
 * failure corrupt. Matching is by class name along the superclass chain, so the function needs no
 * Android runtime and the shaded Tink package name does not matter.
 *
 * | Link in the cause chain                                                         | Result            |
 * |---------------------------------------------------------------------------------|-------------------|
 * | `javax.crypto.AEADBadTagException` (ciphertext does not authenticate)           | CONFIRMED_CORRUPT |
 * | The open container refuses to decrypt: `SecurityException` "Could not decrypt   | CONFIRMED_CORRUPT |
 * | key." / "Could not decrypt value.", or the `GeneralSecurityException`           |                   |
 * | "decryption failed" it wraps (see [SecretFailureClassifier])                    |                   |
 * | Tink (shaded) `InvalidProtocolBufferException` (keyset/value is garbage)        | CONFIRMED_CORRUPT |
 * | `android.security.keystore.KeyPermanentlyInvalidatedException`                  | CONFIRMED_CORRUPT |
 * | `java.security.UnrecoverableKeyException`                                       | CONFIRMED_CORRUPT |
 * | `SecretContainerCorruptedException` (new container header/version/length/type)  | CONFIRMED_CORRUPT |
 * | Master key missing: Tink's "Keystore cannot load the key with ID ..." error     | CONFIRMED_CORRUPT |
 * | `KeyStoreException`, `ProviderException`, `IOException`, `IllegalStateException`| POSSIBLY_TRANSIENT |
 * | Anything else, including a bare `SecurityException` / `GeneralSecurityException`| POSSIBLY_TRANSIENT |
 *
 * Unsure means transient. On API 33+ `android.security.KeyStoreException.isTransientFailure()`
 * could refine this, but a `false` answer does not prove corruption and the default already is
 * transient, so it is deliberately not consulted.
 */
object SecretFailureClassifier {
    private const val MAX_CHAIN_DEPTH = 16

    private val CORRUPT_CLASS_NAMES = setOf(
        "javax.crypto.AEADBadTagException",
        "android.security.keystore.KeyPermanentlyInvalidatedException",
        "java.security.UnrecoverableKeyException",
        "io.github.lionelsy.zoteroreader.data.prefs.SecretContainerCorruptedException"
    )
    private const val TINK_PROTOBUF_SIMPLE_NAME = "InvalidProtocolBufferException"
    private const val MASTER_KEY_MISSING_MESSAGE = "cannot load the key"

    /** What `EncryptedSharedPreferences` reports when it cannot decrypt a key or a value. */
    private val CONTAINER_REFUSED_DECRYPT_PREFIXES = listOf("Could not decrypt key.", "Could not decrypt value.")

    /** What Tink's AEAD wrapper reports instead of the underlying bad tag. */
    private const val TINK_DECRYPTION_REFUSED = "decryption failed"

    fun classify(error: Throwable): SecretFailureKind {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CHAIN_DEPTH) {
            if (isConfirmedCorrupt(current)) return SecretFailureKind.CONFIRMED_CORRUPT
            val next = current.cause
            current = if (next === current) null else next
            depth++
        }
        return SecretFailureKind.POSSIBLY_TRANSIENT
    }

    private fun isConfirmedCorrupt(error: Throwable): Boolean {
        var type: Class<*>? = error.javaClass
        while (type != null) {
            if (type.name in CORRUPT_CLASS_NAMES || type.simpleName == TINK_PROTOBUF_SIMPLE_NAME) return true
            type = type.superclass
        }
        if (refusedToDecrypt(error)) return true
        return error is java.security.GeneralSecurityException &&
            error.message?.contains(MASTER_KEY_MISSING_MESSAGE, ignoreCase = true) == true
    }

    /**
     * A key or value the open container could not authenticate. Tink's AEAD wrapper hides the
     * bad tag behind a plain "decryption failed" and drops the cause, so on a device the
     * `AEADBadTagException` row of the table above never shows up (chains recorded on an API 35
     * emulator with security-crypto 1.1.0-alpha06); `EncryptedSharedPreferences` then puts its own
     * line in front. Either line alone is proof: decrypting a value runs on keys that are already
     * unwrapped in memory, so nothing about it passes on a second try.
     */
    private fun refusedToDecrypt(error: Throwable): Boolean {
        val message = error.message?.trim() ?: return false
        return when (error) {
            is SecurityException -> CONTAINER_REFUSED_DECRYPT_PREFIXES.any { message.startsWith(it) }
            is java.security.GeneralSecurityException -> message.equals(TINK_DECRYPTION_REFUSED, ignoreCase = true)
            else -> false
        }
    }
}

/**
 * Cold-start policy: confirmed corruption is returned to the caller at once; a possibly transient
 * failure is retried with bounded waits and nothing is deleted in between. Only the failure path
 * pays the wait, and the total is capped at about 1.5 s because the secret store is created inside
 * a `lazy` that the UI thread may be blocked on.
 *
 * A launch that first has to finish a recorded container destruction
 * ([PendingContainerWipe.finishBeforeOpening]) runs a second round of these waits before the store
 * is created, about 3 s in all. That only happens while such a destruction keeps failing, and the
 * app warms its preferences up on a background thread at startup, so the UI thread waits for what
 * is left of it at most.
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
