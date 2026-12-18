package io.github.lionelsy.zoteroreader.data.prefs

import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException

/** Pins the classification table in [SecretFailureClassifier] and the cold-start retry policy. */
class SecretFailureClassifierTest {

    private val corrupt = SecretFailureKind.CONFIRMED_CORRUPT
    private val transient = SecretFailureKind.POSSIBLY_TRANSIENT

    /** Same simple name as Tink's shaded protobuf exception, which is matched by name. */
    private class InvalidProtocolBufferException(message: String) : IOException(message)

    @Test
    fun confirmedCorruptionIsRecognised() {
        assertEquals(corrupt, SecretFailureClassifier.classify(AEADBadTagException("tag mismatch")))
        assertEquals(corrupt, SecretFailureClassifier.classify(UnrecoverableKeyException("gone")))
        assertEquals(corrupt, SecretFailureClassifier.classify(InvalidProtocolBufferException("bad tag")))
        assertEquals(
            corrupt,
            SecretFailureClassifier.classify(InvalidKeyException("Keystore cannot load the key with ID: _androidx_security_master_key_"))
        )
    }

    @Test
    fun anInvalidatedKeystoreKeyIsConfirmedCorruption() {
        // The Android class itself. The classifier matches by class name, and on the JVM the
        // platform stub is enough to hand it one.
        assertEquals(corrupt, SecretFailureClassifier.classify(KeyPermanentlyInvalidatedException()))
        assertEquals(
            corrupt,
            SecretFailureClassifier.classify(SecurityException("wrap", KeyPermanentlyInvalidatedException()))
        )
    }

    @Test
    fun corruptionBehindWrappersIsStillCorruption() {
        assertEquals(
            corrupt,
            SecretFailureClassifier.classify(SecurityException("Could not decrypt value", AEADBadTagException("x")))
        )
        assertEquals(
            corrupt,
            SecretFailureClassifier.classify(
                RuntimeException("wrap", SecurityException("wrap", GeneralSecurityException("wrap", UnrecoverableKeyException("k"))))
            )
        )
        assertEquals(
            corrupt,
            SecretFailureClassifier.classify(RuntimeException(IllegalStateException(InvalidProtocolBufferException("p"))))
        )
    }

    @Test
    fun aValueTheOpenContainerRefusesToDecryptIsConfirmedCorruption() {
        // Exactly what an API 35 emulator threw for a corrupted entry with
        // security-crypto 1.1.0-alpha06: Tink's wrapper drops the bad tag and its cause, so the
        // AEADBadTagException row of the table never gets a chance on a device.
        val tinkRefusal = GeneralSecurityException("decryption failed")
        assertEquals(
            corrupt,
            SecretFailureClassifier.classify(
                SecurityException("Could not decrypt value. decryption failed", tinkRefusal)
            )
        )
        // Either line on its own is proof as well, so a wording change in one library is not enough
        // to turn a corrupt container into a "temporarily unavailable" one.
        assertEquals(corrupt, SecretFailureClassifier.classify(SecurityException("Could not decrypt value. decryption failed")))
        assertEquals(corrupt, SecretFailureClassifier.classify(SecurityException("Could not decrypt key. decryption failed")))
        assertEquals(corrupt, SecretFailureClassifier.classify(tinkRefusal))
        assertEquals(
            corrupt,
            SecretFailureClassifier.classify(
                RuntimeException("wrap", SecurityException("Could not decrypt value. decryption failed"))
            )
        )
    }

    @Test
    fun otherSecurityExceptionsStayPossiblyTransient() {
        listOf(
            SecurityException(),
            SecurityException("keystore daemon not responding"),
            SecurityException("wrap", KeyStoreException("could not begin operation")),
            GeneralSecurityException("decryption failed because the daemon was busy"),
            IOException("Could not decrypt value. decryption failed")
        ).forEach { error ->
            assertEquals("$error", transient, SecretFailureClassifier.classify(error))
        }
    }

    @Test
    fun everythingElseIsPossiblyTransient() {
        listOf(
            KeyStoreException("daemon died"),
            ProviderException("provider"),
            IOException("io"),
            IllegalStateException("state"),
            GeneralSecurityException("plain"),
            SecurityException("plain"),
            RuntimeException("unknown"),
            OutOfMemoryError("memory pressure"),
            SecurityException("outer", KeyStoreException("inner")),
            RuntimeException(SecurityException(ProviderException("deep")))
        ).forEach { error ->
            assertEquals("$error", transient, SecretFailureClassifier.classify(error))
        }
    }

    @Test
    fun aCyclicCauseChainTerminates() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertEquals(transient, SecretFailureClassifier.classify(a))
    }

    // ---- cold-start decision ----

    @Test
    fun transientInitFailureThenSuccess_retriesWithoutGivingUp() {
        val sleeps = mutableListOf<Long>()
        var calls = 0
        val result = SecretInitRetry.run(sleep = { sleeps += it }) {
            calls++
            if (calls == 2) "container" else throw ProviderException("daemon restarting")
        }
        assertEquals("container", result)
        assertEquals(2, calls)
        assertEquals(listOf(150L), sleeps)
    }

    @Test
    fun transientInitFailureEveryTime_givesUpAfterThreeRetriesWithinTheBudget() {
        val sleeps = mutableListOf<Long>()
        var calls = 0
        var thrown: Throwable? = null
        try {
            SecretInitRetry.run<String>(sleep = { sleeps += it }) {
                calls++
                throw KeyStoreException("still down #$calls")
            }
        } catch (t: Throwable) {
            thrown = t
        }
        assertEquals(4, calls)
        assertEquals(listOf(150L, 400L, 1000L), sleeps)
        assertTrue(sleeps.sum() <= 1_600L)
        assertEquals("the last failure goes to the existing rebuild path", "still down #4", thrown?.message)
    }

    @Test
    fun corruptInitFailure_isNotRetried() {
        val sleeps = mutableListOf<Long>()
        var calls = 0
        try {
            SecretInitRetry.run<String>(sleep = { sleeps += it }) {
                calls++
                throw SecurityException("wrapped", AEADBadTagException("x"))
            }
        } catch (expected: SecurityException) {
        }
        assertEquals(1, calls)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun failureTurningCorruptStopsTheRetries() {
        var calls = 0
        try {
            SecretInitRetry.run<String>(sleep = {}) {
                calls++
                if (calls == 1) throw ProviderException("transient") else throw AEADBadTagException("now corrupt")
            }
        } catch (expected: AEADBadTagException) {
        }
        assertEquals(2, calls)
    }

    @Test
    fun healthyInitNeverSleeps() {
        var slept = false
        assertEquals(7, SecretInitRetry.run(sleep = { slept = true }) { 7 })
        assertFalse(slept)
    }

    // ---- new encrypted container format ----

    @Test
    fun secretContainerCorruptionIsConfirmedCorruption() {
        val direct = SecretV2.corruption("corrupted secret container")
        assertEquals(corrupt, SecretFailureClassifier.classify(direct))
        assertEquals(corrupt, SecretFailureClassifier.classify(RuntimeException("wrap", direct)))
        assertEquals(corrupt, SecretFailureClassifier.classify(SecurityException("wrap", direct)))
        val wrapped = SecretV2.corruption("bad container version")
        assertEquals(
            corrupt,
            SecretFailureClassifier.classify(RuntimeException("outer", SecurityException("inner", wrapped)))
        )
    }

    @Test
    fun plainIoExceptionWithoutContainerCorruptionStaysPossiblyTransient() {
        assertEquals(transient, SecretFailureClassifier.classify(IOException("disk full")))
        assertEquals(transient, SecretFailureClassifier.classify(IOException("write failed", RuntimeException("io"))))
    }
}
