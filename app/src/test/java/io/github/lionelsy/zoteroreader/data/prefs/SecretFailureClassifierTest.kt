package io.github.lionelsy.zoteroreader.data.prefs

import android.security.keystore.KeyPermanentlyInvalidatedException
import io.github.lionelsy.zoteroreader.testutil.hiddenThrowableCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

    /** `UnrecoverableKeyException` has no `(String, Throwable)` constructor; attach the cause after. */
    private fun ureFailure(message: String, cause: Throwable): UnrecoverableKeyException =
        UnrecoverableKeyException(message).also { it.initCause(cause) }

    /** A subclass of the JDK KeyStoreException, not the Android one; the rule object must ignore it. */
    private class CustomKeyStoreException(message: String) : KeyStoreException(message)

    // Public accessors for the readIntMember reflection cases (nested classes are public by default).
    class IntCode {
        fun getErrorCode(): Int = 17
    }

    class NumericCode {
        fun getNumericErrorCode(): Int = 6
    }

    class WrongTypeCode {
        fun getErrorCode(): String = "x"
    }

    class ThrowingCode {
        fun getErrorCode(): Int = error("boom")
    }

    class NoCode

    open class CodeBase {
        fun getNumericErrorCode(): Int = 6
        fun getErrorCode(): Int = 7
    }

    class CodeChild : CodeBase()

    /**
     * A Throwable inheriting its public accessors from a base class. Keystore exceptions inherit
     * their code readers from a platform superclass, so this also reaches the production
     * SecretFailureRules.readIntMember through Class.getMethod's superclass lookup.
     */
    open class ThrowableCodeBase : RuntimeException() {
        fun getNumericErrorCode(): Int = 6
        fun getErrorCode(): Int = 7
    }

    class ThrowableCodeChild : ThrowableCodeBase()

    /** Throwable fail-safe fixtures: the production rule routes every Throwable target through here. */
    class ThrowableCodeOnly : RuntimeException() {
        fun getErrorCode(): Int = 17
    }

    class ThrowableWrongTypeCode : RuntimeException() {
        fun getErrorCode(): String = "x"
    }

    class ThrowableThrowingCode : RuntimeException() {
        fun getErrorCode(): Int = error("boom")
    }

    class ThrowableNoCode : RuntimeException()

    @Test
    fun confirmedCorruptionIsRecognised() {
        assertEquals(corrupt, SecretFailureClassifier.classify(AEADBadTagException("tag mismatch")))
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
        // A bare UnrecoverableKeyException with no permanent evidence is transient now; only an
        // explicit hard signal (AEAD bad tag, Tink protobuf, permanent Keystore signal) is corrupt.
        assertEquals(
            "a bare UnrecoverableKeyException behind wrappers must stay transient",
            transient,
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

    // ---- P1-10: precise UnrecoverableKeyException / Keystore failure classification ----

    @Test
    fun bareUnrecoverableKeyExceptionWithoutPermanentEvidenceIsTransient() {
        listOf(
            UnrecoverableKeyException("gone"),
            UnrecoverableKeyException("Failed to obtain information about key"),
            ureFailure("Failed to obtain information about key", KeyStoreException("System error")),
            UnrecoverableKeyException("Failed to load private key")
        ).forEach { error ->
            assertEquals("$error", transient, SecretFailureClassifier.classify(error))
        }
    }

    @Test
    fun aBareUnrecoverableKeyExceptionBehindWrappersIsTransient() {
        val chains = listOf(
            RuntimeException(
                "wrap",
                SecurityException("wrap", GeneralSecurityException("wrap", UnrecoverableKeyException("k")))
            ),
            SecurityException(
                "Could not decrypt value.",
                ureFailure("Failed to obtain information about key", KeyStoreException("x"))
            ),
            InvalidKeyException(
                "Keystore cannot load the key with ID: x",
                ureFailure("Failed to obtain information about key", ProviderException("p"))
            )
        )
        chains.forEach { error ->
            assertEquals("$error", transient, SecretFailureClassifier.classify(error))
        }
    }

    @Test
    fun permanentUnrecoverableKeyMessagesAreConfirmedCorruption() {
        listOf(
            UnrecoverableKeyException("User changed or deleted their auth credentials"),
            UnrecoverableKeyException(" \n User changed or deleted their auth credentials \t"),
            UnrecoverableKeyException("Key algorithm unknown"),
            UnrecoverableKeyException("  Key algorithm unknown\n")
        ).forEach { error ->
            assertEquals(
                "trimmed exact message must be permanent: $error",
                corrupt,
                SecretFailureClassifier.classify(error)
            )
        }
        listOf(
            UnrecoverableKeyException("user changed or deleted their auth credentials"),
            UnrecoverableKeyException("User changed or deleted their auth credentials."),
            UnrecoverableKeyException("User changed or deleted their auth credentials and then signed in again"),
            UnrecoverableKeyException("Key algorithm unknown because the vendor changed it"),
            UnrecoverableKeyException("Failed: Key algorithm unknown")
        ).forEach { error ->
            assertEquals(
                "near-miss message must stay transient: $error",
                transient,
                SecretFailureClassifier.classify(error)
            )
        }
    }

    @Test
    fun aKeyPermanentlyInvalidatedExceptionCauseIsConfirmedCorruptionAtEverySdk() {
        val wrapped = RuntimeException(
            "wrap",
            ureFailure("Failed to obtain information about key", KeyPermanentlyInvalidatedException())
        )
        val securityWrapped = SecurityException("wrap", KeyPermanentlyInvalidatedException())
        listOf(0, 31, 35).forEach { sdk ->
            assertEquals("wrapped KPIe cause at sdk $sdk", corrupt, KeystoreFailureBridge.classifyWithSdk(wrapped, sdk))
            assertEquals("wrapped KPIe cause at sdk $sdk", corrupt, KeystoreFailureBridge.classifyWithSdk(securityWrapped, sdk))
        }
        assertEquals("direct classify of wrapped KPIe", corrupt, SecretFailureClassifier.classify(wrapped))
        assertEquals("direct classify of security-wrapped KPIe", corrupt, SecretFailureClassifier.classify(securityWrapped))
    }

    @Test
    fun permanentSubclassIsConfirmedCorruptAtEverySdk() {
        val perm = KeystoreFailureBridge.newPermanentUnusableException("Secret master key is missing")
        assertTrue("the permanent signal must remain an UnrecoverableKeyException", perm is UnrecoverableKeyException)
        assertEquals("Secret master key is missing", perm.message)
        listOf(0, 26, 31, 35).forEach { sdk ->
            assertEquals("permanent subclass at sdk $sdk", corrupt, KeystoreFailureBridge.classifyWithSdk(perm, sdk))
        }
        assertEquals("direct classify of the permanent subclass", corrupt, SecretFailureClassifier.classify(perm))
        assertEquals("wrapped permanent subclass", corrupt, SecretFailureClassifier.classify(RuntimeException(perm)))
    }

    @Test
    fun tinkWeakMessagesStillConfirmCorruptionWithoutTransientEvidence() {
        listOf(
            InvalidKeyException("Keystore cannot load the key with ID: x"),
            GeneralSecurityException("Keystore cannot load the key"),
            GeneralSecurityException("decryption failed"),
            GeneralSecurityException("  DECRYPTION FAILED  "),
            SecurityException("Could not decrypt key. The key cannot be used"),
            SecurityException("  Could not decrypt value. Tink wrapper dropped the tag")
        ).forEach { error ->
            assertEquals("$error", corrupt, SecretFailureClassifier.classify(error))
        }
    }

    @Test
    fun weakMessageRulesKeepTheirCaseAndBoundary() {
        listOf(
            SecurityException("Could not decrypt value"),
            SecurityException("Could not decrypt key"),
            SecurityException("could not decrypt value. decryption failed"),
            SecurityException("prefix Could not decrypt value.")
        ).forEach { error ->
            assertEquals("$error must stay transient", transient, SecretFailureClassifier.classify(error))
        }
        listOf(
            GeneralSecurityException("CANNOT LOAD THE KEY"),
            GeneralSecurityException("keystore CANNOT load the key now")
        ).forEach { error ->
            assertEquals("$error must be confirmed corrupt", corrupt, SecretFailureClassifier.classify(error))
        }
    }

    @Test
    fun aTransientKeystoreEvidenceSuppressesWeakMessages() {
        val chains = listOf(
            SecurityException(
                "Could not decrypt value. decryption failed",
                GeneralSecurityException("decryption failed", KeyStoreException("busy"))
            ),
            SecurityException(
                "Could not decrypt value.",
                GeneralSecurityException(
                    "wrap",
                    ureFailure("Failed to obtain information about key", KeyStoreException("System error"))
                )
            ),
            SecurityException("Could not decrypt key. cannot load the key", ProviderException("service")),
            GeneralSecurityException("cannot load the key", KeyStoreException("busy")),
            GeneralSecurityException(
                "cannot load the key",
                ureFailure("Failed to obtain information about key", ProviderException("p"))
            )
        )
        chains.forEach { error ->
            assertEquals(
                "transient evidence must suppress weak messages: $error",
                transient,
                SecretFailureClassifier.classify(error)
            )
        }
    }

    @Test
    fun keyStoreErrorCodeTableIsConservativeAcrossSdkBoundaries() {
        listOf(-1, 0, 25).forEach { sdk ->
            listOf(0, 1, 5, 6, 7, 8, 9, 15, 17, 99).forEach { code ->
                assertFalse(
                    "sdk $sdk must never trust code $code",
                    KeystoreFailureBridge.isPermanentKeyStoreCode(sdk, code)
                )
            }
        }
        listOf(26, 27, 29, 30).forEach { sdk ->
            listOf(7, 8, 17).forEach { code ->
                assertTrue(
                    "sdk $sdk keystore1 code $code must be permanent",
                    KeystoreFailureBridge.isPermanentKeyStoreCode(sdk, code)
                )
            }
            listOf(0, 1, 5, 6, 9, 15, 16, 18, 99, -1).forEach { code ->
                assertFalse(
                    "sdk $sdk keystore1 code $code must stay transient",
                    KeystoreFailureBridge.isPermanentKeyStoreCode(sdk, code)
                )
            }
        }
        listOf(31, 32).forEach { sdk ->
            listOf(0, 1, 5, 6, 7, 8, 17, 99, -1).forEach { code ->
                assertFalse(
                    "sdk $sdk must not trust numeric code $code",
                    KeystoreFailureBridge.isPermanentKeyStoreCode(sdk, code)
                )
            }
        }
        listOf(33, 35, 36, 100).forEach { sdk ->
            listOf(6, 7).forEach { code ->
                assertTrue(
                    "sdk $sdk keystore2 code $code must be permanent",
                    KeystoreFailureBridge.isPermanentKeyStoreCode(sdk, code)
                )
            }
            listOf(0, 5, 8, 17, 99, -1).forEach { code ->
                assertFalse(
                    "sdk $sdk keystore2 code $code must stay transient",
                    KeystoreFailureBridge.isPermanentKeyStoreCode(sdk, code)
                )
            }
        }
    }

    @Test
    fun keyStoreCodeReaderUsesOnlyTheTrustedMethodPerSdk() {
        val requested = mutableListOf<String>()
        val alwaysSeven: (String) -> Int? = { method ->
            requested += method
            7
        }

        listOf(-1, 0, 25).forEach { sdk ->
            requested.clear()
            assertFalse(
                "sdk $sdk has no trusted numeric code reader",
                KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk, alwaysSeven)
            )
            assertTrue("sdk $sdk must not read any code method, saw $requested", requested.isEmpty())
        }
        listOf(31, 32).forEach { sdk ->
            requested.clear()
            assertFalse(
                "sdk $sdk must never trust a numeric code",
                KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk, alwaysSeven)
            )
            assertTrue("sdk $sdk must not read any code method, saw $requested", requested.isEmpty())
        }

        listOf(26, 30).forEach { sdk ->
            listOf(7, 8, 17).forEach { code ->
                requested.clear()
                val permanent = KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    code
                }
                assertTrue("sdk $sdk keystore1 code $code must be permanent", permanent)
                assertEquals("sdk $sdk must read only getErrorCode", listOf("getErrorCode"), requested)
            }
            listOf(0, 6, 15, 99).forEach { code ->
                requested.clear()
                val permanent = KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    code
                }
                assertFalse("sdk $sdk keystore1 code $code must not be permanent", permanent)
                assertEquals("sdk $sdk must read only getErrorCode", listOf("getErrorCode"), requested)
            }
            requested.clear()
            assertFalse(
                "a null code read must be conservative",
                KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    null
                }
            )
            assertEquals("sdk $sdk must read only getErrorCode", listOf("getErrorCode"), requested)
            requested.clear()
            assertFalse(
                "a throwing code reader must be conservative",
                KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    throw RuntimeException("hidden API blocked")
                }
            )
            assertEquals("sdk $sdk must read only getErrorCode", listOf("getErrorCode"), requested)
            requested.clear()
            assertFalse(
                "a missing accessor must be conservative",
                KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    throw NoSuchMethodError("getErrorCode")
                }
            )
            assertEquals("sdk $sdk must read only getErrorCode", listOf("getErrorCode"), requested)
        }

        listOf(33, 35).forEach { sdk ->
            listOf(6, 7).forEach { code ->
                requested.clear()
                val permanent = KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    code
                }
                assertTrue("sdk $sdk keystore2 code $code must be permanent", permanent)
                assertEquals("sdk $sdk must read only getNumericErrorCode", listOf("getNumericErrorCode"), requested)
            }
            listOf(8, 17, 5, 0).forEach { code ->
                requested.clear()
                val permanent = KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    code
                }
                assertFalse("sdk $sdk keystore2 code $code must not be permanent", permanent)
                assertEquals("sdk $sdk must read only getNumericErrorCode", listOf("getNumericErrorCode"), requested)
            }
            requested.clear()
            assertFalse(
                "a null getNumericErrorCode read must not fall back to getErrorCode",
                KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    if (method == "getNumericErrorCode") null else 7
                }
            )
            assertEquals("sdk $sdk must not fall back to getErrorCode", listOf("getNumericErrorCode"), requested)
            requested.clear()
            assertFalse(
                "a throwing getNumericErrorCode reader must be conservative",
                KeystoreFailureBridge.classifyKeyStoreErrorCode(sdk) { method ->
                    requested += method
                    throw RuntimeException("hidden API blocked")
                }
            )
            assertEquals("sdk $sdk must read only getNumericErrorCode", listOf("getNumericErrorCode"), requested)
        }
    }

    @Test
    fun classifyKeyStoreThrowableIgnoresNonKeyStoreThrowablesWithoutReading() {
        val errors = listOf(
            KeyStoreException("x"),
            CustomKeyStoreException("x"),
            RuntimeException("x"),
            UnrecoverableKeyException("x")
        )
        errors.forEach { error ->
            val reads = mutableListOf<String>()
            val classified = KeystoreFailureBridge.classifyKeyStoreThrowable(error, 33) { _, method ->
                reads += method
                7
            }
            assertFalse("${error.javaClass.name} is not an Android KeyStoreException", classified)
            assertTrue("a non-Android-Keystore throwable must not read any code, saw $reads", reads.isEmpty())
            assertFalse(
                "${error.javaClass.name} must not be recognised as android.security.KeyStoreException",
                KeystoreFailureBridge.isAndroidKeyStoreException(error)
            )
        }
    }

    @Test
    fun readIntMemberReflectsPublicIntAccessorsAndFailsSafe() {
        // Bridge mirror for non-Throwable targets: KeystoreFailureBridge mirrors the same
        // getMethod/invoke/catch logic for plain test classes.
        assertEquals(
            "the bridge mirror reads a public Int accessor directly",
            17,
            KeystoreFailureBridge.readIntMember(IntCode(), "getErrorCode")
        )
        assertEquals(
            "the bridge mirror reads the keystore2 numeric code accessor directly",
            6,
            KeystoreFailureBridge.readIntMember(NumericCode(), "getNumericErrorCode")
        )
        assertNull(
            "the bridge mirror rejects a String-returning accessor",
            KeystoreFailureBridge.readIntMember(WrongTypeCode(), "getErrorCode")
        )
        assertNull(
            "the bridge mirror maps a throwing accessor to null",
            KeystoreFailureBridge.readIntMember(ThrowingCode(), "getErrorCode")
        )
        assertNull(
            "the bridge mirror maps a missing accessor to null",
            KeystoreFailureBridge.readIntMember(NoCode(), "getErrorCode")
        )
        assertNull(
            "the bridge mirror maps an inaccessible class to null",
            // Arrays$ArrayList is a non-public JDK class in another package, so getMethod() finds
            // its public size() but invoke() is denied (IllegalAccessException -> fail safe null).
            KeystoreFailureBridge.readIntMember(java.util.Arrays.asList(1), "size")
        )
        assertEquals(
            "the bridge mirror finds an inherited numeric accessor",
            6,
            KeystoreFailureBridge.readIntMember(CodeChild(), "getNumericErrorCode")
        )
        assertEquals(
            "the bridge mirror finds an inherited error-code accessor",
            7,
            KeystoreFailureBridge.readIntMember(CodeChild(), "getErrorCode")
        )

        // Production SecretFailureRules.readIntMember(Throwable, String): every Throwable target
        // goes through the production reflection rule, not the bridge mirror.
        assertEquals(
            "production readIntMember reads a public Int accessor",
            17,
            KeystoreFailureBridge.readIntMember(ThrowableCodeOnly(), "getErrorCode")
        )
        assertEquals(
            "production readIntMember finds an inherited numeric accessor",
            6,
            KeystoreFailureBridge.readIntMember(ThrowableCodeChild(), "getNumericErrorCode")
        )
        assertEquals(
            "production readIntMember finds an inherited error-code accessor",
            7,
            KeystoreFailureBridge.readIntMember(ThrowableCodeChild(), "getErrorCode")
        )
        assertNull(
            "production readIntMember rejects a String-returning accessor",
            KeystoreFailureBridge.readIntMember(ThrowableWrongTypeCode(), "getErrorCode")
        )
        assertNull(
            "production readIntMember must catch a throwing accessor",
            KeystoreFailureBridge.readIntMember(ThrowableThrowingCode(), "getErrorCode")
        )
        assertNull(
            "production readIntMember must return null for a missing accessor",
            KeystoreFailureBridge.readIntMember(ThrowableNoCode(), "getErrorCode")
        )
        assertNull(
            "production readIntMember must catch an inaccessible throwable class",
            KeystoreFailureBridge.readIntMember(hiddenThrowableCode(), "getErrorCode")
        )
    }

    @Test
    fun classifyWithSdkHandlesHardTransientAndWeakEvidenceOnEverySdk() {
        val bareUnrecoverable = UnrecoverableKeyException("Failed to obtain information about key")
        val permanentMessage = UnrecoverableKeyException("User changed or deleted their auth credentials")
        val invalidatedCause = SecurityException(
            "wrap",
            ureFailure("Failed to obtain information about key", KeyPermanentlyInvalidatedException())
        )
        val weakRefusal = SecurityException("Could not decrypt value.")
        val suppressedRefusal = SecurityException(
            "Could not decrypt value.",
            UnrecoverableKeyException("Failed to obtain information about key")
        )
        val javaKeyStoreError = KeyStoreException("x")
        listOf(0, 26, 31, 35).forEach { sdk ->
            assertEquals("bare URE at sdk $sdk", transient, KeystoreFailureBridge.classifyWithSdk(bareUnrecoverable, sdk))
            assertEquals("permanent message at sdk $sdk", corrupt, KeystoreFailureBridge.classifyWithSdk(permanentMessage, sdk))
            assertEquals("KPIe cause at sdk $sdk", corrupt, KeystoreFailureBridge.classifyWithSdk(invalidatedCause, sdk))
            assertEquals("weak refusal at sdk $sdk", corrupt, KeystoreFailureBridge.classifyWithSdk(weakRefusal, sdk))
            assertEquals("suppressed refusal at sdk $sdk", transient, KeystoreFailureBridge.classifyWithSdk(suppressedRefusal, sdk))
            assertEquals("java KeyStoreException at sdk $sdk", transient, KeystoreFailureBridge.classifyWithSdk(javaKeyStoreError, sdk))
        }
    }

    @Test
    fun secretErrorTypeNameNormalisesPermanentSubclassToUnrecoverableKeyException() {
        assertEquals(
            "a plain UnrecoverableKeyException keeps its historical type name",
            "UnrecoverableKeyException",
            KeystoreFailureBridge.secretErrorTypeName(UnrecoverableKeyException("x"))
        )
        assertEquals("RuntimeException", KeystoreFailureBridge.secretErrorTypeName(RuntimeException("x")))
        assertEquals(
            "an anonymous exception has a blank simpleName, so it must fall back to Exception",
            "Exception",
            KeystoreFailureBridge.secretErrorTypeName(object : Exception() {})
        )
        val perm = KeystoreFailureBridge.newPermanentUnusableException("Secret master key is missing")
        assertEquals(
            "the permanent subclass must not surface as a new user-visible type name",
            "UnrecoverableKeyException",
            KeystoreFailureBridge.secretErrorTypeName(perm)
        )
    }

    @Test
    fun secretInitRetryRetriesUnrecoverableKeyServiceErrorUntilItRecovers() {
        val sleeps = mutableListOf<Long>()
        var calls = 0
        val outcome = runCatching {
            SecretInitRetry.run<String>(sleep = { sleeps += it }) {
                calls++
                if (calls == 2) {
                    "ok"
                } else {
                    throw ureFailure("Failed to obtain information about key", KeyStoreException("busy"))
                }
            }
        }
        assertTrue("a transient URE service error must be retried until it recovers, got $outcome", outcome.isSuccess)
        assertEquals("ok", outcome.getOrNull())
        assertEquals(2, calls)
        assertEquals(listOf(150L), sleeps)
    }

    @Test
    fun secretInitRetryExhaustsConfiguredRetriesOnUnrecoverableKeyServiceError() {
        val sleeps = mutableListOf<Long>()
        var calls = 0
        val thrown = mutableListOf<Throwable>()
        val outcome = runCatching {
            SecretInitRetry.run<String>(sleep = { sleeps += it }) {
                calls++
                val failure = ureFailure("Failed to obtain information about key", KeyStoreException("busy"))
                thrown += failure
                throw failure
            }
        }
        val error = outcome.exceptionOrNull()
        assertEquals("a persistent transient URE must exhaust all retries", 4, calls)
        assertEquals(listOf(150L, 400L, 1000L), sleeps)
        assertTrue("the exhausted retry must rethrow the last UnrecoverableKeyException", error is UnrecoverableKeyException)
        assertSame("the last failure is rethrown unchanged", thrown.last(), error)
        assertEquals("Failed to obtain information about key", error?.message)
    }

    @Test
    fun secretInitRetryDoesNotRetryPermanentUnrecoverableKeyMessage() {
        val sleeps = mutableListOf<Long>()
        var calls = 0
        val outcome = runCatching {
            SecretInitRetry.run<String>(sleep = { sleeps += it }) {
                calls++
                throw UnrecoverableKeyException("User changed or deleted their auth credentials")
            }
        }
        assertTrue("a permanent auth-credential message must not be retried", outcome.isFailure)
        assertEquals(1, calls)
        assertTrue("a permanent message must never sleep before giving up, saw $sleeps", sleeps.isEmpty())
    }
}
